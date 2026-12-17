#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#define SECURITY_WIN32
#define SCHANNEL_USE_BLACKLISTS

#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <winternl.h>
#include <wincrypt.h>
#include <ncrypt.h>
#include <bcrypt.h>
#include <security.h>
#include <schannel.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

#ifndef PKCS12_NO_PERSIST_KEY
#define PKCS12_NO_PERSIST_KEY 0x00008000
#endif

namespace {

constexpr int kTlsSocketBufSize = 4 * 1024 * 1024;
constexpr int kTlsChunkBuf = 1024 * 1024;
constexpr uint64_t kFreeSpaceMargin = 16ULL * 1024ULL * 1024ULL;
constexpr const wchar_t* kPfxPass = L"swiftdrop_dpapi_v1";

std::once_flag g_tls_wsa_once;
int g_tls_wsa_err = 0;
std::atomic<long> g_tls_last_sspi_err{0};
std::atomic<int> g_tls_last_stage{0};

void EnsureTlsWsaInit() {
  std::call_once(g_tls_wsa_once, []() {
    WSADATA wsa{};
    g_tls_wsa_err = WSAStartup(MAKEWORD(2, 2), &wsa);
  });
}

std::string ToLowerAscii(std::string s) {
  for (char& c : s) {
    c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
  }
  return s;
}

std::string ToUpperAscii(std::string s) {
  for (char& c : s) {
    c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));
  }
  return s;
}

std::string BytesToHexLower(const uint8_t* data, size_t len) {
  static const char kHex[] = "0123456789abcdef";
  std::string out(len * 2, '0');
  for (size_t i = 0; i < len; ++i) {
    out[i * 2] = kHex[(data[i] >> 4) & 0xF];
    out[i * 2 + 1] = kHex[data[i] & 0xF];
  }
  return out;
}

bool Sha256Bytes(const uint8_t* data, size_t len, uint8_t out32[32]) {
  BCRYPT_ALG_HANDLE hAlg = nullptr;
  if (BCryptOpenAlgorithmProvider(&hAlg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) != 0) {
    return false;
  }
  BCRYPT_HASH_HANDLE hHash = nullptr;
  DWORD hashObjLen = 0, cbData = 0;
  BCryptGetProperty(hAlg, BCRYPT_OBJECT_LENGTH, reinterpret_cast<PUCHAR>(&hashObjLen),
                    sizeof(DWORD), &cbData, 0);
  std::vector<uint8_t> hashObj(hashObjLen);
  bool ok = false;
  if (BCryptCreateHash(hAlg, &hHash, hashObj.data(), hashObjLen, nullptr, 0, 0) == 0) {
    if (BCryptHashData(hHash, const_cast<PUCHAR>(data), static_cast<ULONG>(len), 0) == 0 &&
        BCryptFinishHash(hHash, out32, 32, 0) == 0) {
      ok = true;
    }
    BCryptDestroyHash(hHash);
  }
  BCryptCloseAlgorithmProvider(hAlg, 0);
  return ok;
}

std::string ComputeCertSha256Hex(PCCERT_CONTEXT cert) {
  if (!cert || !cert->pbCertEncoded || cert->cbCertEncoded == 0) return "";
  uint8_t digest[32]{};
  if (!Sha256Bytes(cert->pbCertEncoded, cert->cbCertEncoded, digest)) return "";
  return BytesToHexLower(digest, 32);
}

std::string ComputeSas(const std::string& fpA, const std::string& fpB) {
  std::string a = ToLowerAscii(fpA);
  std::string b = ToLowerAscii(fpB);
  std::string first = (a <= b) ? a : b;
  std::string second = (a <= b) ? b : a;
  std::string msg = "SwiftDrop-Pair-v1:" + first + ":" + second;
  uint8_t digest[32]{};
  if (!Sha256Bytes(reinterpret_cast<const uint8_t*>(msg.data()), msg.size(), digest)) {
    return "000-000";
  }
  uint32_t v = (static_cast<uint32_t>(digest[0]) << 24) |
               (static_cast<uint32_t>(digest[1]) << 16) |
               (static_cast<uint32_t>(digest[2]) << 8) |
               static_cast<uint32_t>(digest[3]);
  uint32_t code = v % 1000000U;
  char buf[16]{};
  std::snprintf(buf, sizeof(buf), "%03u-%03u", code / 1000U, code % 1000U);
  return std::string(buf);
}

std::wstring Utf8ToWide(const std::string& s) {
  if (s.empty()) return L"";
  int needed = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
  if (needed <= 0) return L"";
  std::wstring out(static_cast<size_t>(needed), L'\0');
  MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), &out[0], needed);
  return out;
}

std::string WideToUtf8(const std::wstring& w) {
  if (w.empty()) return "";
  int needed = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
  if (needed <= 0) return "";
  std::string out(static_cast<size_t>(needed), '\0');
  WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), &out[0], needed, nullptr, nullptr);
  return out;
}

std::string JsonEscape(const std::string& s) {
  std::string out;
  out.reserve(s.size() + 8);
  for (unsigned char c : s) {
    if (c == '"') out += "\\\"";
    else if (c == '\\') out += "\\\\";
    else if (c == '\n') out += "\\n";
    else if (c == '\r') out += "\\r";
    else if (c == '\t') out += "\\t";
    else if (c < 0x20) {
      char tmp[8]{};
      std::snprintf(tmp, sizeof(tmp), "\\u%04x", c);
      out += tmp;
    } else {
      out.push_back(static_cast<char>(c));
    }
  }
  return out;
}

bool ExtractJsonString(const std::string& json, const char* key, std::string& out) {
  std::string needle = std::string("\"") + key + "\"";
  size_t pos = json.find(needle);
  if (pos == std::string::npos) return false;
  pos = json.find(':', pos + needle.size());
  if (pos == std::string::npos) return false;
  pos = json.find('"', pos + 1);
  if (pos == std::string::npos) return false;
  ++pos;
  std::string val;
  while (pos < json.size()) {
    char c = json[pos++];
    if (c == '\\' && pos < json.size()) {
      char esc = json[pos++];
      if (esc == '"' || esc == '\\' || esc == '/') val.push_back(esc);
      else if (esc == 'n') val.push_back('\n');
      else if (esc == 'r') val.push_back('\r');
      else if (esc == 't') val.push_back('\t');
      else val.push_back(esc);
    } else if (c == '"') {
      out = val;
      return true;
    } else {
      val.push_back(c);
    }
  }
  return false;
}

bool ExtractJsonInt64(const std::string& json, const char* key, int64_t& out) {
  std::string needle = std::string("\"") + key + "\"";
  size_t pos = json.find(needle);
  if (pos == std::string::npos) return false;
  pos = json.find(':', pos + needle.size());
  if (pos == std::string::npos) return false;
  ++pos;
  while (pos < json.size() && std::isspace(static_cast<unsigned char>(json[pos]))) ++pos;
  if (pos >= json.size()) return false;
  char* endPtr = nullptr;
  long long v = std::strtoll(json.c_str() + pos, &endPtr, 10);
  if (endPtr == json.c_str() + pos) return false;
  out = static_cast<int64_t>(v);
  return true;
}

std::string UrlDecodeOnce(const std::string& in) {
  std::string out;
  out.reserve(in.size());
  for (size_t i = 0; i < in.size(); ++i) {
    if (in[i] == '%' && i + 2 < in.size() &&
        std::isxdigit(static_cast<unsigned char>(in[i + 1])) &&
        std::isxdigit(static_cast<unsigned char>(in[i + 2]))) {
      char hex[3]{in[i + 1], in[i + 2], '\0'};
      out.push_back(static_cast<char>(std::strtol(hex, nullptr, 16)));
      i += 2;
    } else {
      out.push_back(in[i]);
    }
  }
  return out;
}

bool SanitizeFileName(const std::string& rawHeader, std::string& outName) {
  if (rawHeader.empty()) return false;
  if (rawHeader.find('\0') != std::string::npos || rawHeader.find("..") != std::string::npos) {
    return false;
  }
  std::string decoded = UrlDecodeOnce(rawHeader);
  if (decoded.empty() || decoded.find('\0') != std::string::npos ||
      decoded.find("..") != std::string::npos) {
    return false;
  }
  for (unsigned char c : decoded) {
    if (c < 0x20 || c == 0x7F) return false;
  }
  size_t slash = decoded.find_last_of("/\\");
  std::string base = (slash == std::string::npos) ? decoded : decoded.substr(slash + 1);
  while (!base.empty() && (base.front() == ' ' || base.front() == '\t')) base.erase(base.begin());
  while (!base.empty() && (base.back() == ' ' || base.back() == '.')) base.pop_back();
  if (base.empty() || base == "." || base == ".." || base.size() > 255) return false;

  static const char* kReserved[] = {
      "CON", "PRN", "AUX", "NUL",
      "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
      "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
  };
  size_t dot = base.find('.');
  std::string stem = ToUpperAscii(dot == std::string::npos ? base : base.substr(0, dot));
  for (const char* r : kReserved) {
    if (stem == r) return false;
  }
  for (char& c : base) {
    if (c == '<' || c == '>' || c == ':' || c == '"' || c == '|' || c == '?' || c == '*') {
      c = '_';
    }
  }
  outName = base;
  return true;
}

bool ValidateChunkBounds(int64_t offset, int64_t partLen, int64_t totalSize) {
  if (offset < 0 || partLen < 0 || totalSize < 0) return false;
  if (offset > totalSize) return false;
  if (partLen > totalSize - offset) return false;
  return true;
}

bool HasEnoughDiskSpace(const std::wstring& dir, uint64_t requiredBytes) {
  ULARGE_INTEGER freeAvail{};
  if (!GetDiskFreeSpaceExW(dir.c_str(), &freeAvail, nullptr, nullptr)) {
    return true;
  }
  return freeAvail.QuadPart >= requiredBytes + kFreeSpaceMargin;
}

std::wstring BuildUniqueFilePath(const std::wstring& dir, const std::string& fileNameUtf8) {
  std::wstring wideName = Utf8ToWide(fileNameUtf8);
  std::wstring candidate = dir + L"\\" + wideName;
  if (GetFileAttributesW(candidate.c_str()) == INVALID_FILE_ATTRIBUTES) {
    return candidate;
  }
  size_t dot = wideName.find_last_of(L'.');
  std::wstring base = (dot == std::wstring::npos) ? wideName : wideName.substr(0, dot);
  std::wstring ext = (dot == std::wstring::npos) ? L"" : wideName.substr(dot);
  for (int i = 1; i < 10000; ++i) {
    std::wstring alt = dir + L"\\" + base + L" (" + std::to_wstring(i) + L")" + ext;
    if (GetFileAttributesW(alt.c_str()) == INVALID_FILE_ATTRIBUTES) {
      return alt;
    }
  }
  return candidate;
}

// --- Device Identity (CNG ECDSA P-256 + DPAPI) ---

std::mutex g_id_mutex;
HCERTSTORE g_id_store = nullptr;
PCCERT_CONTEXT g_id_cert = nullptr;
std::string g_id_fp_hex;

bool CreateAndSaveDpapiIdentity(const std::wstring& dpapiPath) {
  std::wstring keyName = L"SwiftDropTempKey_" + std::to_wstring(GetTickCount64());
  NCRYPT_PROV_HANDLE hProv = 0;
  NCRYPT_KEY_HANDLE hKey = 0;
  if (NCryptOpenStorageProvider(&hProv, MS_KEY_STORAGE_PROVIDER, 0) != ERROR_SUCCESS) {
    return false;
  }
  if (NCryptCreatePersistedKey(hProv, &hKey, BCRYPT_ECDSA_P256_ALGORITHM,
                               keyName.c_str(), 0, NCRYPT_OVERWRITE_KEY_FLAG) != ERROR_SUCCESS) {
    NCryptFreeObject(hProv);
    return false;
  }
  DWORD exportPolicy = NCRYPT_ALLOW_EXPORT_FLAG | NCRYPT_ALLOW_PLAINTEXT_EXPORT_FLAG;
  NCryptSetProperty(hKey, NCRYPT_EXPORT_POLICY_PROPERTY,
                    reinterpret_cast<PBYTE>(&exportPolicy), sizeof(exportPolicy), 0);
  if (NCryptFinalizeKey(hKey, 0) != ERROR_SUCCESS) {
    NCryptDeleteKey(hKey, 0);
    NCryptFreeObject(hProv);
    return false;
  }

  BYTE subjName[256]{};
  DWORD subjSize = sizeof(subjName);
  CertStrToNameW(X509_ASN_ENCODING, L"CN=SwiftDrop", CERT_X500_NAME_STR,
                 nullptr, subjName, &subjSize, nullptr);
  CERT_NAME_BLOB subjBlob{subjSize, subjName};

  CRYPT_KEY_PROV_INFO kpi{};
  kpi.pwszContainerName = const_cast<LPWSTR>(keyName.c_str());
  kpi.pwszProvName = const_cast<LPWSTR>(MS_KEY_STORAGE_PROVIDER);
  kpi.dwProvType = 0;
  kpi.dwKeySpec = 0;

  CRYPT_ALGORITHM_IDENTIFIER sigAlg{};
  sigAlg.pszObjId = const_cast<LPSTR>(szOID_ECDSA_SHA256);

  SYSTEMTIME stNow{}, stEnd{};
  GetSystemTime(&stNow);
  stEnd = stNow;
  stEnd.wYear = static_cast<WORD>(stEnd.wYear + 10);

  LPCSTR ekuOids[2] = {szOID_PKIX_KP_SERVER_AUTH, szOID_PKIX_KP_CLIENT_AUTH};
  CERT_ENHKEY_USAGE eku{2, const_cast<LPSTR*>(ekuOids)};
  std::vector<BYTE> ekuEncoded(256);
  DWORD ekuLen = static_cast<DWORD>(ekuEncoded.size());
  CryptEncodeObjectEx(X509_ASN_ENCODING, szOID_ENHANCED_KEY_USAGE, &eku, 0, nullptr, ekuEncoded.data(), &ekuLen);

  CERT_EXTENSION exts[1]{};
  exts[0].pszObjId = const_cast<LPSTR>(szOID_ENHANCED_KEY_USAGE);
  exts[0].fCritical = FALSE;
  exts[0].Value.cbData = ekuLen;
  exts[0].Value.pbData = ekuEncoded.data();
  CERT_EXTENSIONS extList{1, exts};

  PCCERT_CONTEXT created = CertCreateSelfSignCertificate(
      0, &subjBlob, 0, &kpi, &sigAlg, &stNow, &stEnd, &extList);

  bool ok = false;
  if (created) {
    HCERTSTORE memStore = CertOpenStore(CERT_STORE_PROV_MEMORY, 0, 0, 0, nullptr);
    if (memStore) {
      CertAddCertificateContextToStore(memStore, created, CERT_STORE_ADD_REPLACE_EXISTING, nullptr);
      CRYPT_DATA_BLOB pfxBlob{};
      if (PFXExportCertStoreEx(memStore, &pfxBlob, kPfxPass, nullptr,
                               EXPORT_PRIVATE_KEYS | REPORT_NO_PRIVATE_KEY | REPORT_NOT_ABLE_TO_EXPORT_PRIVATE_KEY) &&
          pfxBlob.cbData > 0) {
        std::vector<BYTE> pfxBuf(pfxBlob.cbData);
        pfxBlob.pbData = pfxBuf.data();
        if (PFXExportCertStoreEx(memStore, &pfxBlob, kPfxPass, nullptr,
                                 EXPORT_PRIVATE_KEYS | REPORT_NO_PRIVATE_KEY | REPORT_NOT_ABLE_TO_EXPORT_PRIVATE_KEY)) {
          DATA_BLOB inBlob{pfxBlob.cbData, pfxBuf.data()};
          DATA_BLOB outBlob{};
          if (CryptProtectData(&inBlob, L"SwiftDropIdentity", nullptr, nullptr, nullptr,
                               CRYPTPROTECT_UI_FORBIDDEN, &outBlob)) {
            HANDLE hFile = CreateFileW(dpapiPath.c_str(), GENERIC_WRITE, 0, nullptr,
                                       CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
            if (hFile != INVALID_HANDLE_VALUE) {
              DWORD written = 0;
              ok = WriteFile(hFile, outBlob.pbData, outBlob.cbData, &written, nullptr) != FALSE &&
                   written == outBlob.cbData;
              CloseHandle(hFile);
            }
            LocalFree(outBlob.pbData);
          }
        }
        SecureZeroMemory(pfxBuf.data(), pfxBuf.size());
      }
      CertCloseStore(memStore, 0);
    }
    CertFreeCertificateContext(created);
  }

  NCryptDeleteKey(hKey, 0);
  NCryptFreeObject(hProv);
  return ok;
}

bool LoadDpapiIdentity(const std::wstring& dpapiPath) {
  HANDLE hFile = CreateFileW(dpapiPath.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr,
                             OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
  if (hFile == INVALID_HANDLE_VALUE) return false;
  LARGE_INTEGER sz{};
  if (!GetFileSizeEx(hFile, &sz) || sz.QuadPart <= 0 || sz.QuadPart > 1024 * 1024) {
    CloseHandle(hFile);
    return false;
  }
  std::vector<BYTE> sealed(static_cast<size_t>(sz.QuadPart));
  DWORD readBytes = 0;
  BOOL readOk = ReadFile(hFile, sealed.data(), static_cast<DWORD>(sealed.size()), &readBytes, nullptr);
  CloseHandle(hFile);
  if (!readOk || readBytes != sealed.size()) return false;

  DATA_BLOB inBlob{static_cast<DWORD>(sealed.size()), sealed.data()};
  DATA_BLOB outBlob{};
  if (!CryptUnprotectData(&inBlob, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &outBlob)) {
    return false;
  }

  CRYPT_DATA_BLOB pfx{outBlob.cbData, outBlob.pbData};
  HCERTSTORE store = PFXImportCertStore(&pfx, kPfxPass, PKCS12_PREFER_CNG_KSP | CRYPT_USER_KEYSET);
  if (!store) {
    store = PFXImportCertStore(&pfx, kPfxPass, CRYPT_USER_KEYSET);
  }
  SecureZeroMemory(outBlob.pbData, outBlob.cbData);
  LocalFree(outBlob.pbData);
  if (!store) return false;

  PCCERT_CONTEXT cert = nullptr;
  PCCERT_CONTEXT cur = nullptr;
  while ((cur = CertEnumCertificatesInStore(store, cur)) != nullptr) {
    DWORD cb = 0;
    if (CertGetCertificateContextProperty(cur, CERT_KEY_PROV_INFO_PROP_ID, nullptr, &cb) ||
        CertGetCertificateContextProperty(cur, CERT_NCRYPT_KEY_HANDLE_PROP_ID, nullptr, &cb)) {
      cert = cur;
      break;
    }
  }
  if (!cert) {
    CertCloseStore(store, 0);
    return false;
  }

  if (g_id_cert) CertFreeCertificateContext(g_id_cert);
  if (g_id_store) CertCloseStore(g_id_store, 0);
  g_id_store = store;
  g_id_cert = cert;
  g_id_fp_hex = ComputeCertSha256Hex(cert);
  return !g_id_fp_hex.empty();
}

// --- Pinned Peers & Rate Limiter ---

struct PinnedPeer {
  std::string deviceId;
  std::string deviceName;
  std::string certSha256;
  bool autoAccept = false;
};

std::mutex g_peers_mutex;
std::map<std::string, PinnedPeer> g_pinned_by_fp;
std::map<std::string, std::string> g_fp_by_device_id;
std::atomic<bool> g_auto_accept_all{false};

struct RateEntry {
  ULONGLONG windowStart = 0;
  int count = 0;
  ULONGLONG blockedUntil = 0;
};
std::mutex g_rate_mutex;
std::map<std::string, RateEntry> g_rate_map;

bool IsIpBlocked(const std::string& ip) {
  if (ip.empty()) return false;
  std::lock_guard<std::mutex> lock(g_rate_mutex);
  auto it = g_rate_map.find(ip);
  if (it == g_rate_map.end()) return false;
  return GetTickCount64() < it->second.blockedUntil;
}

void RecordIpFailure(const std::string& ip) {
  if (ip.empty()) return;
  std::lock_guard<std::mutex> lock(g_rate_mutex);
  ULONGLONG now = GetTickCount64();
  auto& e = g_rate_map[ip];
  if (e.windowStart == 0 || (now - e.windowStart) > 30000ULL) {
    e.windowStart = now;
    e.count = 1;
  } else {
    e.count += 1;
  }
  if (e.count >= 10) {
    e.blockedUntil = now + 30000ULL;
  }
}

void RecordIpSuccess(const std::string& ip) {
  if (ip.empty()) return;
  std::lock_guard<std::mutex> lock(g_rate_mutex);
  g_rate_map.erase(ip);
}

// --- Low-level Socket & Schannel Helpers ---

bool SendRawAll(SOCKET s, const char* data, int len) {
  int off = 0;
  while (off < len) {
    int n = send(s, data + off, len - off, 0);
    if (n == SOCKET_ERROR || n == 0) return false;
    off += n;
  }
  return true;
}

struct SchannelConn {
  bool isServer = false;
  SOCKET sock = INVALID_SOCKET;
  CredHandle hCred{};
  bool hasCred = false;
  CtxtHandle hCtx{};
  bool hasCtx = false;
  SecPkgContext_StreamSizes sizes{};
  std::string peerFpHex;
  std::vector<char> encIn;
  int encLen = 0;
  std::vector<char> decIn;
  size_t decPos = 0;
  std::vector<char> recOut;
  std::vector<char> sendIoBuf;

  ~SchannelConn() {
    if (hasCtx) DeleteSecurityContext(&hCtx);
    if (hasCred) FreeCredentialsHandle(&hCred);
    if (sock != INVALID_SOCKET) closesocket(sock);
  }

  bool EncryptAndSend(const char* data, int len, volatile int64_t* bytesOut = nullptr,
                      volatile int32_t* cancelFlag = nullptr, volatile int32_t* pauseFlag = nullptr) {
    const size_t maxRecSize = static_cast<size_t>(sizes.cbHeader) +
                              static_cast<size_t>(sizes.cbMaximumMessage) +
                              static_cast<size_t>(sizes.cbTrailer);
    const size_t batchCap = std::max<size_t>(maxRecSize, 512 * 1024);
    if (recOut.size() < batchCap) {
      recOut.resize(batchCap);
    }
    int off = 0;
    size_t batchOutPos = 0;
    int64_t batchPlain = 0;
    while (off < len) {
      while (pauseFlag && *pauseFlag != 0) {
        if (cancelFlag && *cancelFlag != 0) return false;
        Sleep(50);
      }
      if (cancelFlag && *cancelFlag != 0) return false;

      int chunk = std::min<int>(len - off, static_cast<int>(sizes.cbMaximumMessage));
      if (batchOutPos + maxRecSize > recOut.size() && batchOutPos > 0) {
        if (!SendRawAll(sock, recOut.data(), static_cast<int>(batchOutPos))) return false;
        if (bytesOut && batchPlain > 0) {
          InterlockedExchangeAdd64(const_cast<LONG64*>(bytesOut), static_cast<LONG64>(batchPlain));
        }
        batchOutPos = 0;
        batchPlain = 0;
      }
      char* recPtr = recOut.data() + batchOutPos;
      std::memcpy(recPtr + sizes.cbHeader, data + off, static_cast<size_t>(chunk));
      SecBuffer sb[4]{};
      sb[0].BufferType = SECBUFFER_STREAM_HEADER;
      sb[0].cbBuffer = sizes.cbHeader;
      sb[0].pvBuffer = recPtr;
      sb[1].BufferType = SECBUFFER_DATA;
      sb[1].cbBuffer = static_cast<unsigned long>(chunk);
      sb[1].pvBuffer = recPtr + sizes.cbHeader;
      sb[2].BufferType = SECBUFFER_STREAM_TRAILER;
      sb[2].cbBuffer = sizes.cbTrailer;
      sb[2].pvBuffer = recPtr + sizes.cbHeader + chunk;
      sb[3].BufferType = SECBUFFER_EMPTY;
      SecBufferDesc desc{SECBUFFER_VERSION, 4, sb};
      if (EncryptMessage(&hCtx, 0, &desc, 0) != SEC_E_OK) return false;
      int totalOut = static_cast<int>(sb[0].cbBuffer + sb[1].cbBuffer + sb[2].cbBuffer);
      batchOutPos += static_cast<size_t>(totalOut);
      batchPlain += static_cast<int64_t>(chunk);
      off += chunk;
    }
    if (batchOutPos > 0) {
      if (!SendRawAll(sock, recOut.data(), static_cast<int>(batchOutPos))) return false;
      if (bytesOut && batchPlain > 0) {
        InterlockedExchangeAdd64(const_cast<LONG64*>(bytesOut), static_cast<LONG64>(batchPlain));
      }
    }
    return true;
  }

  bool SendHttpResponse(int code, const char* status, const char* contentType,
                        const std::string& body, bool keepAlive) {
    char hdr[512]{};
    int hdrLen = std::snprintf(
        hdr, sizeof(hdr),
        "HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %zu\r\nConnection: %s\r\n\r\n",
        code, status, contentType, body.size(), keepAlive ? "keep-alive" : "close");
    if (!EncryptAndSend(hdr, hdrLen)) return false;
    if (!body.empty()) {
      return EncryptAndSend(body.data(), static_cast<int>(body.size()));
    }
    return true;
  }

  // Decrypts at least one chunk into decIn (starting at decPos). Returns false on EOF/error.
  bool FillDecrypted() {
    if (decPos < decIn.size()) return true;
    decIn.clear();
    decPos = 0;
    if (encIn.size() < static_cast<size_t>(kTlsChunkBuf)) encIn.resize(kTlsChunkBuf);
    if (decIn.capacity() < static_cast<size_t>(kTlsChunkBuf) + 65536) {
      decIn.reserve(static_cast<size_t>(kTlsChunkBuf) + 65536);
    }

    while (true) {
      int parseOff = 0;
      bool needMore = false;
      bool renegotiate = false;
      while (parseOff < encLen) {
        SecBuffer db[4]{};
        db[0].BufferType = SECBUFFER_DATA;
        db[0].pvBuffer = encIn.data() + parseOff;
        db[0].cbBuffer = static_cast<unsigned long>(encLen - parseOff);
        db[1].BufferType = SECBUFFER_EMPTY;
        db[2].BufferType = SECBUFFER_EMPTY;
        db[3].BufferType = SECBUFFER_EMPTY;
        SecBufferDesc desc{SECBUFFER_VERSION, 4, db};
        SECURITY_STATUS ds = DecryptMessage(&hCtx, &desc, 0, nullptr);
        if (ds == SEC_E_OK) {
          for (int i = 0; i < 4; ++i) {
            if (db[i].BufferType == SECBUFFER_DATA && db[i].cbBuffer > 0) {
              const char* p = static_cast<const char*>(db[i].pvBuffer);
              decIn.insert(decIn.end(), p, p + db[i].cbBuffer);
            }
          }
          int extra = 0;
          for (int i = 0; i < 4; ++i) {
            if (db[i].BufferType == SECBUFFER_EXTRA && db[i].cbBuffer > 0) {
              extra = static_cast<int>(db[i].cbBuffer);
              break;
            }
          }
          parseOff = (extra > 0) ? (encLen - extra) : encLen;
          if (decIn.size() >= static_cast<size_t>(kTlsChunkBuf)) {
            break;
          }
          continue;
        } else if (ds == SEC_E_INCOMPLETE_MESSAGE) {
          needMore = true;
          break;
        } else if (ds == SEC_I_RENEGOTIATE) {
          if (parseOff > 0) {
            std::memmove(encIn.data(), encIn.data() + parseOff, static_cast<size_t>(encLen - parseOff));
            encLen -= parseOff;
          }
          int extra = 0;
          for (int i = 0; i < 4; ++i) {
            if (db[i].BufferType == SECBUFFER_EXTRA && db[i].cbBuffer > 0) {
              extra = static_cast<int>(db[i].cbBuffer);
              break;
            }
          }
          if (extra > 0) {
            std::memmove(encIn.data(), encIn.data() + (encLen - extra), static_cast<size_t>(extra));
            encLen = extra;
          } else {
            encLen = 0;
          }
          SECURITY_STATUS rss = SEC_I_CONTINUE_NEEDED;
          while (rss == SEC_I_CONTINUE_NEEDED || rss == SEC_E_INCOMPLETE_MESSAGE) {
            if (rss == SEC_E_INCOMPLETE_MESSAGE) {
              int r = recv(sock, encIn.data() + encLen, static_cast<int>(encIn.size()) - encLen, 0);
              if (r <= 0) return false;
              encLen += r;
            }
            SecBuffer inS[2]{};
            inS[0].BufferType = SECBUFFER_TOKEN;
            inS[0].pvBuffer = encIn.data();
            inS[0].cbBuffer = static_cast<unsigned long>(encLen);
            inS[1].BufferType = SECBUFFER_EMPTY;
            SecBufferDesc inD{SECBUFFER_VERSION, 2, inS};
            SecBuffer outS{0, SECBUFFER_TOKEN, nullptr};
            SecBufferDesc outD{SECBUFFER_VERSION, 1, &outS};
            DWORD outA = 0;
            TimeStamp ts{};
            if (isServer) {
              DWORD req = ASC_REQ_SEQUENCE_DETECT | ASC_REQ_REPLAY_DETECT |
                          ASC_REQ_CONFIDENTIALITY | ASC_REQ_ALLOCATE_MEMORY |
                          ASC_REQ_STREAM | ASC_REQ_MUTUAL_AUTH;
              rss = AcceptSecurityContext(&hCred, &hCtx, &inD, req, 0, nullptr, &outD, &outA, &ts);
            } else {
              DWORD req = ISC_REQ_SEQUENCE_DETECT | ISC_REQ_REPLAY_DETECT |
                          ISC_REQ_CONFIDENTIALITY | ISC_REQ_ALLOCATE_MEMORY |
                          ISC_REQ_STREAM | ISC_REQ_MANUAL_CRED_VALIDATION;
              rss = InitializeSecurityContextW(&hCred, &hCtx, nullptr, req, 0, 0, &inD, 0, nullptr, &outD, &outA, &ts);
            }
            if (outS.cbBuffer > 0 && outS.pvBuffer) {
              bool ok = SendRawAll(sock, static_cast<const char*>(outS.pvBuffer), static_cast<int>(outS.cbBuffer));
              FreeContextBuffer(outS.pvBuffer);
              if (!ok) return false;
            }
            if (rss == SEC_E_OK || rss == SEC_I_CONTINUE_NEEDED) {
              int ex = (inS[1].BufferType == SECBUFFER_EXTRA && inS[1].cbBuffer > 0) ? static_cast<int>(inS[1].cbBuffer) : 0;
              if (ex > 0) {
                std::memmove(encIn.data(), encIn.data() + (encLen - ex), static_cast<size_t>(ex));
                encLen = ex;
              } else {
                encLen = 0;
              }
            } else if (rss != SEC_E_INCOMPLETE_MESSAGE) {
              return false;
            }
          }
          renegotiate = true;
          break;
        } else {
          return false;
        }
      }
      if (renegotiate) continue;
      if (parseOff > 0) {
        if (parseOff < encLen) {
          std::memmove(encIn.data(), encIn.data() + parseOff, static_cast<size_t>(encLen - parseOff));
          encLen -= parseOff;
        } else {
          encLen = 0;
        }
      }
      if (!decIn.empty()) return true;
      (void)needMore;

      if (encLen >= static_cast<int>(encIn.size())) {
        encIn.resize(encIn.size() * 2);
      }
      int r = recv(sock, encIn.data() + encLen, static_cast<int>(encIn.size()) - encLen, 0);
      if (r <= 0) return false;
      encLen += r;
    }
  }

  int ReadDecrypted(char* dst, int maxBytes) {
    if (!FillDecrypted()) return -1;
    int avail = static_cast<int>(decIn.size() - decPos);
    int take = std::min(avail, maxBytes);
    std::memcpy(dst, decIn.data() + decPos, static_cast<size_t>(take));
    decPos += static_cast<size_t>(take);
    return take;
  }

  bool ReadHttpHeaders(std::string& outHeaderBlock) {
    std::string acc;
    acc.reserve(1024);
    while (acc.size() < 32768) {
      if (!FillDecrypted()) return false;
      while (decPos < decIn.size() && acc.size() < 32768) {
        acc.push_back(decIn[decPos++]);
        if (acc.size() >= 4 && acc.compare(acc.size() - 4, 4, "\r\n\r\n") == 0) {
          outHeaderBlock.swap(acc);
          return true;
        }
      }
    }
    return false;
  }

  bool ReadExactBytes(int64_t len, std::string& out) {
    out.clear();
    if (len <= 0) return true;
    out.reserve(static_cast<size_t>(len));
    char tmp[16384];
    int64_t rem = len;
    while (rem > 0) {
      int want = static_cast<int>(std::min<int64_t>(rem, sizeof(tmp)));
      int n = ReadDecrypted(tmp, want);
      if (n <= 0) return false;
      out.append(tmp, static_cast<size_t>(n));
      rem -= n;
    }
    return true;
  }
};

bool HandshakeSchannelServer(SchannelConn& conn) {
  conn.isServer = true;
  {
    std::lock_guard<std::mutex> lock(g_id_mutex);
    if (!g_id_cert) return false;
    TLS_PARAMETERS tlsParams{};
    tlsParams.grbitDisabledProtocols = static_cast<DWORD>(~SP_PROT_TLS1_3_SERVER);

    SCH_CREDENTIALS schCred{};
    schCred.dwVersion = SCH_CREDENTIALS_VERSION;
    schCred.cCreds = 1;
    schCred.paCred = &g_id_cert;
    schCred.dwFlags = SCH_CRED_NO_DEFAULT_CREDS | SCH_CRED_MANUAL_CRED_VALIDATION | SCH_USE_STRONG_CRYPTO;
    schCred.cTlsParameters = 1;
    schCred.pTlsParameters = &tlsParams;

    TimeStamp ts{};
    if (AcquireCredentialsHandleW(nullptr, const_cast<LPWSTR>(UNISP_NAME_W), SECPKG_CRED_INBOUND,
                                  nullptr, &schCred, nullptr, nullptr, &conn.hCred, &ts) != SEC_E_OK) {
      return false;
    }
    conn.hasCred = true;
  }

  conn.encIn.resize(65536);
  bool first = true;
  SECURITY_STATUS ss = SEC_I_CONTINUE_NEEDED;

  while (ss == SEC_I_CONTINUE_NEEDED || ss == SEC_E_INCOMPLETE_MESSAGE) {
    if (conn.encLen == 0 || ss == SEC_E_INCOMPLETE_MESSAGE) {
      int r = recv(conn.sock, conn.encIn.data() + conn.encLen,
                   static_cast<int>(conn.encIn.size()) - conn.encLen, 0);
      if (r <= 0) return false;
      conn.encLen += r;
    }
    SecBuffer inSegs[2]{};
    inSegs[0].BufferType = SECBUFFER_TOKEN;
    inSegs[0].pvBuffer = conn.encIn.data();
    inSegs[0].cbBuffer = static_cast<unsigned long>(conn.encLen);
    inSegs[1].BufferType = SECBUFFER_EMPTY;
    SecBufferDesc inDesc{SECBUFFER_VERSION, 2, inSegs};

    SecBuffer outSeg{0, SECBUFFER_TOKEN, nullptr};
    SecBufferDesc outDesc{SECBUFFER_VERSION, 1, &outSeg};

    DWORD ctxReq = ASC_REQ_SEQUENCE_DETECT | ASC_REQ_REPLAY_DETECT |
                   ASC_REQ_CONFIDENTIALITY | ASC_REQ_ALLOCATE_MEMORY |
                   ASC_REQ_STREAM | ASC_REQ_MUTUAL_AUTH;
    DWORD ctxAttr = 0;
    TimeStamp ts{};
    ss = AcceptSecurityContext(
        &conn.hCred,
        first ? nullptr : &conn.hCtx,
        &inDesc,
        ctxReq,
        0,
        &conn.hCtx,
        &outDesc,
        &ctxAttr,
        &ts);
    first = false;
    conn.hasCtx = true;

    if (ss == SEC_E_OK || ss == SEC_I_CONTINUE_NEEDED) {
      if (outSeg.cbBuffer > 0 && outSeg.pvBuffer) {
        bool sent = SendRawAll(conn.sock, static_cast<const char*>(outSeg.pvBuffer),
                               static_cast<int>(outSeg.cbBuffer));
        FreeContextBuffer(outSeg.pvBuffer);
        if (!sent) return false;
      }
      if (inSegs[1].BufferType == SECBUFFER_EXTRA && inSegs[1].cbBuffer > 0) {
        int extra = static_cast<int>(inSegs[1].cbBuffer);
        std::memmove(conn.encIn.data(), conn.encIn.data() + (conn.encLen - extra), static_cast<size_t>(extra));
        conn.encLen = extra;
      } else {
        conn.encLen = 0;
      }
    } else if (ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      continue;
    } else {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      g_tls_last_sspi_err = ss;
      g_tls_last_stage = 4;
      return false;
    }
  }

  if (ss != SEC_E_OK) {
    g_tls_last_sspi_err = ss;
    g_tls_last_stage = 5;
    return false;
  }
  if (QueryContextAttributesW(&conn.hCtx, SECPKG_ATTR_STREAM_SIZES, &conn.sizes) != SEC_E_OK) {
    return false;
  }

  PCCERT_CONTEXT remoteCert = nullptr;
  if (QueryContextAttributesW(&conn.hCtx, SECPKG_ATTR_REMOTE_CERT_CONTEXT, &remoteCert) != SEC_E_OK || !remoteCert) {
    return false;
  }
  conn.peerFpHex = ComputeCertSha256Hex(remoteCert);
  CertFreeCertificateContext(remoteCert);
  return !conn.peerFpHex.empty();
}

bool HandshakeSchannelClient(SchannelConn& conn, const char* host, int port) {
  {
    std::lock_guard<std::mutex> lock(g_id_mutex);
    if (!g_id_cert) return false;
    TLS_PARAMETERS tlsParams{};
    tlsParams.grbitDisabledProtocols = static_cast<DWORD>(~SP_PROT_TLS1_3_CLIENT);

    SCH_CREDENTIALS schCred{};
    schCred.dwVersion = SCH_CREDENTIALS_VERSION;
    schCred.cCreds = 1;
    schCred.paCred = &g_id_cert;
    schCred.dwFlags = SCH_CRED_NO_DEFAULT_CREDS | SCH_CRED_MANUAL_CRED_VALIDATION | SCH_USE_STRONG_CRYPTO;
    schCred.cTlsParameters = 1;
    schCred.pTlsParameters = &tlsParams;

    TimeStamp ts{};
    if (AcquireCredentialsHandleW(nullptr, const_cast<LPWSTR>(UNISP_NAME_W), SECPKG_CRED_OUTBOUND,
                                  nullptr, &schCred, nullptr, nullptr, &conn.hCred, &ts) != SEC_E_OK) {
      return false;
    }
    conn.hasCred = true;
  }

  char portStr[16]{};
  std::snprintf(portStr, sizeof(portStr), "%d", port);
  addrinfo hints{};
  hints.ai_family = AF_UNSPEC;
  hints.ai_socktype = SOCK_STREAM;
  hints.ai_protocol = IPPROTO_TCP;
  addrinfo* res = nullptr;
  if (getaddrinfo(host, portStr, &hints, &res) != 0 || !res) return false;

  SOCKET sock = INVALID_SOCKET;
  for (addrinfo* p = res; p != nullptr; p = p->ai_next) {
    sock = socket(p->ai_family, p->ai_socktype, p->ai_protocol);
    if (sock == INVALID_SOCKET) continue;
    int nodelay = 1;
    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
    setsockopt(sock, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&kTlsSocketBufSize), sizeof(kTlsSocketBufSize));
    setsockopt(sock, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&kTlsSocketBufSize), sizeof(kTlsSocketBufSize));
    DWORD timeoutMs = 10000;
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    if (connect(sock, p->ai_addr, static_cast<int>(p->ai_addrlen)) == 0) break;
    closesocket(sock);
    sock = INVALID_SOCKET;
  }
  freeaddrinfo(res);
  if (sock == INVALID_SOCKET) return false;
  conn.sock = sock;
  conn.encIn.resize(65536);

  DWORD sspiFlags = ISC_REQ_SEQUENCE_DETECT | ISC_REQ_REPLAY_DETECT |
                    ISC_REQ_CONFIDENTIALITY | ISC_REQ_ALLOCATE_MEMORY |
                    ISC_REQ_STREAM | ISC_REQ_MANUAL_CRED_VALIDATION;
  SecBuffer outInit{0, SECBUFFER_TOKEN, nullptr};
  SecBufferDesc outInitDesc{SECBUFFER_VERSION, 1, &outInit};
  DWORD outAttr = 0;
  TimeStamp ts{};
  SECURITY_STATUS ss = InitializeSecurityContextW(
      &conn.hCred, nullptr, nullptr, sspiFlags, 0, 0, nullptr, 0,
      &conn.hCtx, &outInitDesc, &outAttr, &ts);
  if (ss != SEC_I_CONTINUE_NEEDED && ss != SEC_E_OK) {
    g_tls_last_sspi_err = ss;
    g_tls_last_stage = 1;
    return false;
  }
  conn.hasCtx = true;
  if (outInit.cbBuffer > 0 && outInit.pvBuffer) {
    bool sent = SendRawAll(conn.sock, static_cast<const char*>(outInit.pvBuffer),
                           static_cast<int>(outInit.cbBuffer));
    FreeContextBuffer(outInit.pvBuffer);
    if (!sent) {
      g_tls_last_stage = 2;
      return false;
    }
  }

  while (ss == SEC_I_CONTINUE_NEEDED || ss == SEC_E_INCOMPLETE_MESSAGE) {
    if (conn.encLen == 0 || ss == SEC_E_INCOMPLETE_MESSAGE) {
      int r = recv(conn.sock, conn.encIn.data() + conn.encLen,
                   static_cast<int>(conn.encIn.size()) - conn.encLen, 0);
      if (r <= 0) {
        g_tls_last_sspi_err = WSAGetLastError();
        g_tls_last_stage = 3;
        return false;
      }
      conn.encLen += r;
    }
    SecBuffer inSegs[2]{};
    inSegs[0].BufferType = SECBUFFER_TOKEN;
    inSegs[0].pvBuffer = conn.encIn.data();
    inSegs[0].cbBuffer = static_cast<unsigned long>(conn.encLen);
    inSegs[1].BufferType = SECBUFFER_EMPTY;
    SecBufferDesc inDesc{SECBUFFER_VERSION, 2, inSegs};

    SecBuffer outSeg{0, SECBUFFER_TOKEN, nullptr};
    SecBufferDesc outDesc{SECBUFFER_VERSION, 1, &outSeg};
    ss = InitializeSecurityContextW(
        &conn.hCred, &conn.hCtx, nullptr, sspiFlags, 0, 0, &inDesc, 0,
        nullptr, &outDesc, &outAttr, &ts);

    if (ss == SEC_E_OK || ss == SEC_I_CONTINUE_NEEDED) {
      if (outSeg.cbBuffer > 0 && outSeg.pvBuffer) {
        bool sent = SendRawAll(conn.sock, static_cast<const char*>(outSeg.pvBuffer),
                               static_cast<int>(outSeg.cbBuffer));
        FreeContextBuffer(outSeg.pvBuffer);
        if (!sent) return false;
      }
      if (inSegs[1].BufferType == SECBUFFER_EXTRA && inSegs[1].cbBuffer > 0) {
        int extra = static_cast<int>(inSegs[1].cbBuffer);
        std::memmove(conn.encIn.data(), conn.encIn.data() + (conn.encLen - extra), static_cast<size_t>(extra));
        conn.encLen = extra;
      } else {
        conn.encLen = 0;
      }
    } else if (ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      continue;
    } else {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      g_tls_last_sspi_err = ss;
      g_tls_last_stage = 4;
      return false;
    }
  }

  if (ss != SEC_E_OK) {
    g_tls_last_sspi_err = ss;
    g_tls_last_stage = 5;
    return false;
  }
  if (QueryContextAttributesW(&conn.hCtx, SECPKG_ATTR_STREAM_SIZES, &conn.sizes) != SEC_E_OK) {
    return false;
  }

  PCCERT_CONTEXT remoteCert = nullptr;
  if (QueryContextAttributesW(&conn.hCtx, SECPKG_ATTR_REMOTE_CERT_CONTEXT, &remoteCert) != SEC_E_OK || !remoteCert) {
    return false;
  }
  conn.peerFpHex = ComputeCertSha256Hex(remoteCert);
  CertFreeCertificateContext(remoteCert);
  return !conn.peerFpHex.empty();
}

// --- Server State, Event Queue, Pairing/Offer Waiters, Striped Sessions ---

struct StripedFileSession {
  std::mutex writeMutex;
  HANDLE hFile = INVALID_HANDLE_VALUE;
  std::wstring filePath;
  std::string fileName;
  std::string peerFp;
  int64_t totalSize = 0;
  std::atomic<int64_t> bytesReceived{0};
  std::atomic<int64_t> usbBytes{0};
  std::atomic<int64_t> wifiBytes{0};
  std::atomic<bool> finalized{false};
  std::atomic<bool> deleteOnClose{false};
  bool hasWifi = false;
  bool hasUsb = false;

  ~StripedFileSession() {
    if (hFile != INVALID_HANDLE_VALUE) {
      CloseHandle(hFile);
      hFile = INVALID_HANDLE_VALUE;
    }
    if (deleteOnClose.load() && !filePath.empty()) {
      DeleteFileW(filePath.c_str());
    }
  }
};

struct AcceptedOffer {
  std::string peerFp;
  int64_t totalBytes = 0;
};

struct TlsServerState {
  std::atomic<bool> running{false};
  SOCKET adbListenSock = INVALID_SOCKET;
  SOCKET wifiListenSock = INVALID_SOCKET;
  int wifiPort = 0;
  std::wstring saveDir;
  std::string localDeviceId;
  std::string localDeviceName;
  std::thread adbThread;
  std::thread wifiThread;

  std::mutex evMutex;
  std::deque<std::string> events;

  std::mutex waitMutex;
  std::condition_variable waitCv;
  std::map<std::string, int> pairDecisions;  // peerFp -> 1 accept, -1 decline
  std::map<std::string, int> offerDecisions; // transferId -> 1 accept, -1 decline

  std::mutex sessionMutex;
  std::map<std::string, AcceptedOffer> acceptedOffers;
  std::map<std::string, std::shared_ptr<StripedFileSession>> stripedSessions;
  std::set<std::string> cancelledTransferIds;
  std::set<SOCKET> activeUploadSocks;

  std::atomic<bool> incomingPaused{false};
  std::atomic<bool> incomingCancelled{false};
  std::mutex progressMutex;
  std::string activeFileName;
  int64_t activeBytesReceived = 0;
  int64_t activeUsbBytes = 0;
  int64_t activeWifiBytes = 0;
  int64_t activeTotalBytes = 0;
  int activeStatus = 0; // 0=hidden, 1=receiving, 2=completed, 3=cancelled, 4=failed
  std::string activeSavedPath;
  std::string activeError;
  bool activeHasWifi = false;
  bool activeHasUsb = false;
  std::string remoteCtrlHost;
  int remoteCtrlPort = 0;
  std::string remoteCtrlFp;

  void PushEvent(const std::string& json) {
    std::lock_guard<std::mutex> lock(evMutex);
    events.push_back(json);
  }
};

std::mutex g_srv_mutex;
TlsServerState* g_server = nullptr;

bool ParseHttpHeaders(const std::string& raw, std::string& outMethod, std::string& outPath,
                      std::string& outQuery, std::map<std::string, std::string>& outHeaders) {
  size_t lineEnd = raw.find("\r\n");
  if (lineEnd == std::string::npos) return false;
  std::string reqLine = raw.substr(0, lineEnd);
  size_t sp1 = reqLine.find(' ');
  if (sp1 == std::string::npos) return false;
  size_t sp2 = reqLine.find(' ', sp1 + 1);
  if (sp2 == std::string::npos) sp2 = reqLine.size();
  outMethod = ToUpperAscii(reqLine.substr(0, sp1));
  std::string fullPath = reqLine.substr(sp1 + 1, sp2 - sp1 - 1);
  size_t qpos = fullPath.find('?');
  if (qpos == std::string::npos) {
    outPath = fullPath;
    outQuery = "";
  } else {
    outPath = fullPath.substr(0, qpos);
    outQuery = fullPath.substr(qpos + 1);
  }

  size_t pos = lineEnd + 2;
  while (pos < raw.size()) {
    size_t next = raw.find("\r\n", pos);
    if (next == std::string::npos || next == pos) break;
    std::string line = raw.substr(pos, next - pos);
    size_t colon = line.find(':');
    if (colon != std::string::npos) {
      std::string k = ToLowerAscii(line.substr(0, colon));
      std::string v = line.substr(colon + 1);
      while (!v.empty() && (v.front() == ' ' || v.front() == '\t')) v.erase(v.begin());
      while (!v.empty() && (v.back() == ' ' || v.back() == '\t')) v.pop_back();
      outHeaders[k] = v;
    }
    pos = next + 2;
  }
  return true;
}

void HandleTlsServerClient(TlsServerState* srv, SOCKET clientSock, std::string remoteIp, bool isUsb) {
  if (IsIpBlocked(remoteIp)) {
    closesocket(clientSock);
    return;
  }

  int nodelay = 1;
  setsockopt(clientSock, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
  setsockopt(clientSock, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&kTlsSocketBufSize), sizeof(kTlsSocketBufSize));
  setsockopt(clientSock, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&kTlsSocketBufSize), sizeof(kTlsSocketBufSize));
  DWORD timeoutMs = 300000;
  setsockopt(clientSock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));

  SchannelConn conn;
  conn.sock = clientSock;
  if (!HandshakeSchannelServer(conn)) {
    RecordIpFailure(remoteIp);
    return;
  }
  RecordIpSuccess(remoteIp);

  bool keepAlive = true;
  while (keepAlive && srv->running.load()) {
    std::string rawHdr;
    if (!conn.ReadHttpHeaders(rawHdr)) break;

    std::string method, path, query;
    std::map<std::string, std::string> headers;
    if (!ParseHttpHeaders(rawHdr, method, path, query, headers)) break;
    if (ToLowerAscii(headers["connection"]) == "close") keepAlive = false;

    bool isPinned = false;
    bool autoAccept = false;
    {
      std::lock_guard<std::mutex> lock(g_peers_mutex);
      auto it = g_pinned_by_fp.find(conn.peerFpHex);
      if (it != g_pinned_by_fp.end()) {
        isPinned = true;
        autoAccept = it->second.autoAccept;
      }
    }

    bool isPairEndpoint = (path.rfind("/pair/", 0) == 0);
    if (!isPinned && !isPairEndpoint) {
      RecordIpFailure(remoteIp);
      conn.SendHttpResponse(403, "Forbidden", "application/json", "{\"error\":\"unpaired_certificate\"}", false);
      break;
    }

    int64_t contentLen = 0;
    if (headers.count("content-length")) {
      contentLen = std::strtoll(headers["content-length"].c_str(), nullptr, 10);
    }

    if (method == "POST" && path == "/pair/start") {
      if (contentLen < 0 || contentLen > 16384) {
        conn.SendHttpResponse(400, "Bad Request", "application/json", "{\"error\":\"bad_length\"}", false);
        break;
      }
      std::string body;
      if (!conn.ReadExactBytes(contentLen, body)) break;
      std::string peerId, peerName;
      ExtractJsonString(body, "deviceId", peerId);
      ExtractJsonString(body, "deviceName", peerName);
      if (peerName.empty()) peerName = "Device";

      bool keyChanged = false;
      {
        std::lock_guard<std::mutex> lock(g_peers_mutex);
        auto it = g_fp_by_device_id.find(peerId);
        if (it != g_fp_by_device_id.end() && it->second != conn.peerFpHex) {
          keyChanged = true;
        }
      }
      if (keyChanged) {
        RecordIpFailure(remoteIp);
        srv->PushEvent("{\"type\":\"key_changed\",\"deviceId\":\"" + JsonEscape(peerId) +
                       "\",\"deviceName\":\"" + JsonEscape(peerName) +
                       "\",\"actualFp\":\"" + JsonEscape(conn.peerFpHex) + "\"}");
        conn.SendHttpResponse(409, "Conflict", "application/json", "{\"error\":\"certificate_changed\"}", false);
        break;
      }

      std::string sas = ComputeSas(g_id_fp_hex, conn.peerFpHex);
      {
        std::lock_guard<std::mutex> lock(srv->waitMutex);
        srv->pairDecisions.erase(conn.peerFpHex);
      }
      srv->PushEvent("{\"type\":\"pair_request\",\"deviceId\":\"" + JsonEscape(peerId) +
                     "\",\"deviceName\":\"" + JsonEscape(peerName) +
                     "\",\"peerFp\":\"" + JsonEscape(conn.peerFpHex) +
                     "\",\"sas\":\"" + JsonEscape(sas) + "\"}");
      std::string resp = "{\"status\":\"pending\",\"sas\":\"" + JsonEscape(sas) +
                         "\",\"deviceId\":\"" + JsonEscape(srv->localDeviceId) +
                         "\",\"deviceName\":\"" + JsonEscape(srv->localDeviceName) +
                         "\",\"certSha256\":\"" + JsonEscape(g_id_fp_hex) + "\"}";
      conn.SendHttpResponse(200, "OK", "application/json", resp, keepAlive);
      continue;
    }

    if (method == "POST" && path == "/pair/confirm") {
      if (contentLen < 0 || contentLen > 16384) break;
      std::string body;
      if (!conn.ReadExactBytes(contentLen, body)) break;
      std::string peerId, peerName;
      ExtractJsonString(body, "deviceId", peerId);
      ExtractJsonString(body, "deviceName", peerName);
      if (peerName.empty()) peerName = "Device";

      int decision = 0;
      {
        std::unique_lock<std::mutex> lock(srv->waitMutex);
        srv->waitCv.wait_for(lock, std::chrono::seconds(60), [&]() {
          return srv->pairDecisions.count(conn.peerFpHex) > 0 || !srv->running.load();
        });
        auto it = srv->pairDecisions.find(conn.peerFpHex);
        if (it != srv->pairDecisions.end()) {
          decision = it->second;
          srv->pairDecisions.erase(it);
        }
      }
      if (decision == 1 && !peerId.empty()) {
        {
          std::lock_guard<std::mutex> lock(g_peers_mutex);
          PinnedPeer p{peerId, peerName, conn.peerFpHex, false};
          g_pinned_by_fp[conn.peerFpHex] = p;
          g_fp_by_device_id[peerId] = conn.peerFpHex;
        }
        srv->PushEvent("{\"type\":\"paired\",\"deviceId\":\"" + JsonEscape(peerId) +
                       "\",\"deviceName\":\"" + JsonEscape(peerName) +
                       "\",\"peerFp\":\"" + JsonEscape(conn.peerFpHex) + "\"}");
        conn.SendHttpResponse(200, "OK", "application/json", "{\"status\":\"paired\"}", keepAlive);
      } else {
        conn.SendHttpResponse(403, "Forbidden", "application/json", "{\"status\":\"declined\"}", keepAlive);
      }
      continue;
    }

    if (method == "GET" && path == "/pair/status") {
      std::string resp = isPinned ? "{\"paired\":true}" : "{\"paired\":false}";
      conn.SendHttpResponse(200, "OK", "application/json", resp, keepAlive);
      continue;
    }

    if (method == "POST" && path == "/transfer/offer") {
      if (contentLen < 0 || contentLen > 65536) break;
      std::string body;
      if (!conn.ReadExactBytes(contentLen, body)) break;
      std::string transferId, primaryName, rawName;
      int64_t totalBytes = -1, fileCount = 1;
      ExtractJsonString(body, "transferId", transferId);
      ExtractJsonString(body, "name", rawName);
      ExtractJsonInt64(body, "totalBytes", totalBytes);
      ExtractJsonInt64(body, "fileCount", fileCount);
      if (transferId.empty() || totalBytes < 0 || !SanitizeFileName(rawName, primaryName)) {
        RecordIpFailure(remoteIp);
        conn.SendHttpResponse(400, "Bad Request", "application/json", "{\"accepted\":false,\"error\":\"invalid_offer\"}", keepAlive);
        continue;
      }
      if (!HasEnoughDiskSpace(srv->saveDir, static_cast<uint64_t>(totalBytes))) {
        conn.SendHttpResponse(507, "Insufficient Storage", "application/json", "{\"accepted\":false,\"error\":\"insufficient_space\"}", keepAlive);
        continue;
      }

      int decision = (autoAccept || g_auto_accept_all.load()) ? 1 : 0;
      if (decision == 0) {
        PinnedPeer peerInfo{};
        {
          std::lock_guard<std::mutex> lock(g_peers_mutex);
          auto it = g_pinned_by_fp.find(conn.peerFpHex);
          if (it != g_pinned_by_fp.end()) peerInfo = it->second;
        }
        {
          std::lock_guard<std::mutex> lock(srv->waitMutex);
          srv->offerDecisions.erase(transferId);
        }
        char evBuf[1024]{};
        std::snprintf(evBuf, sizeof(evBuf),
                      "{\"type\":\"transfer_offer\",\"transferId\":\"%s\",\"deviceId\":\"%s\",\"deviceName\":\"%s\",\"peerFp\":\"%s\",\"fileCount\":%lld,\"totalBytes\":%lld,\"primaryFileName\":\"%s\"}",
                      JsonEscape(transferId).c_str(),
                      JsonEscape(peerInfo.deviceId).c_str(),
                      JsonEscape(peerInfo.deviceName).c_str(),
                      JsonEscape(conn.peerFpHex).c_str(),
                      static_cast<long long>(fileCount),
                      static_cast<long long>(totalBytes),
                      JsonEscape(primaryName).c_str());
        srv->PushEvent(evBuf);

        std::unique_lock<std::mutex> lock(srv->waitMutex);
        srv->waitCv.wait_for(lock, std::chrono::seconds(60), [&]() {
          return srv->offerDecisions.count(transferId) > 0 || !srv->running.load();
        });
        auto it = srv->offerDecisions.find(transferId);
        if (it != srv->offerDecisions.end()) {
          decision = it->second;
          srv->offerDecisions.erase(it);
        }
      }

      if (decision == 1) {
        std::lock_guard<std::mutex> lock(srv->sessionMutex);
        srv->acceptedOffers[transferId] = AcceptedOffer{conn.peerFpHex, totalBytes};
        conn.SendHttpResponse(200, "OK", "application/json", "{\"accepted\":true}", keepAlive);
      } else {
        conn.SendHttpResponse(403, "Forbidden", "application/json", "{\"accepted\":false}", keepAlive);
      }
      continue;
    }

    if (method == "POST" && path == "/role") {
      std::string mode = (query.find("mode=receive") != std::string::npos) ? "receive" : "send";
      srv->PushEvent("{\"type\":\"role\",\"mode\":\"" + mode + "\"}");
      conn.SendHttpResponse(200, "OK", "application/json", "{\"status\":\"ok\"}", keepAlive);
      continue;
    }

    if (method == "POST" && path == "/clipboard") {
      if (contentLen <= 0 || contentLen > 1048576) {
        conn.SendHttpResponse(400, "Bad Request", "text/plain", "Invalid clipboard size", false);
        break;
      }
      std::string clipText;
      if (!conn.ReadExactBytes(contentLen, clipText)) {
        break;
      }
      srv->PushEvent("{\"type\":\"clipboard\",\"text\":\"" + JsonEscape(clipText) + "\"}");
      conn.SendHttpResponse(200, "OK", "application/json", "{\"status\":\"ok\"}", keepAlive);
      continue;
    }

    if (method == "POST" && path == "/pause") {
      bool paused = (query.find("paused=1") != std::string::npos || query.find("paused=true") != std::string::npos);
      srv->incomingPaused.store(paused);
      srv->PushEvent(std::string("{\"type\":\"pause\",\"paused\":") + (paused ? "true}" : "false}"));
      conn.SendHttpResponse(200, "OK", "application/json", "{\"status\":\"ok\"}", keepAlive);
      continue;
    }

    if (method == "POST" && path == "/cancel") {
      srv->incomingCancelled.store(true);
      srv->incomingPaused.store(false);
      {
        std::lock_guard<std::mutex> lock(srv->sessionMutex);
        for (SOCKET s : srv->activeUploadSocks) {
          shutdown(s, SD_BOTH);
        }
      }
      {
        std::lock_guard<std::mutex> pl(srv->progressMutex);
        if (srv->activeStatus == 1) srv->activeStatus = 3;
      }
      srv->PushEvent("{\"type\":\"cancel\"}");
      conn.SendHttpResponse(200, "OK", "application/json", "{\"status\":\"cancelled\"}", keepAlive);
      continue;
    }

    if (method == "POST" && path == "/nettest") {
      std::vector<char> sink(kTlsChunkBuf);
      int64_t received = 0;
      LARGE_INTEGER freq{}, t0{}, t1{};
      QueryPerformanceFrequency(&freq);
      QueryPerformanceCounter(&t0);
      while (received < contentLen) {
        int want = static_cast<int>(std::min<int64_t>(contentLen - received, static_cast<int64_t>(sink.size())));
        int n = conn.ReadDecrypted(sink.data(), want);
        if (n <= 0) break;
        received += n;
      }
      QueryPerformanceCounter(&t1);
      long long ms = std::max<long long>(1LL, ((t1.QuadPart - t0.QuadPart) * 1000LL) / freq.QuadPart);
      char resp[128]{};
      std::snprintf(resp, sizeof(resp), "{\"bytes\":%lld,\"ms\":%lld}",
                    static_cast<long long>(received), ms);
      conn.SendHttpResponse(200, "OK", "application/json", resp, keepAlive);
      continue;
    }

    if (method == "POST" && path == "/upload") {
      std::string cleanName;
      if (!SanitizeFileName(headers["x-file-name"], cleanName)) {
        RecordIpFailure(remoteIp);
        conn.SendHttpResponse(400, "Bad Request", "text/plain", "Invalid X-File-Name", false);
        break;
      }
      int64_t fileSizeHdr = headers.count("x-file-size") ? std::strtoll(headers["x-file-size"].c_str(), nullptr, 10) : contentLen;
      if (contentLen < 0 || fileSizeHdr < 0 || fileSizeHdr != contentLen) {
        RecordIpFailure(remoteIp);
        conn.SendHttpResponse(400, "Bad Request", "text/plain", "Invalid size headers", false);
        break;
      }

      std::string transferId = headers["x-transfer-id"];
      int64_t chunkOffset = headers.count("x-chunk-offset") ? std::strtoll(headers["x-chunk-offset"].c_str(), nullptr, 10) : 0;
      int64_t totalSize = headers.count("x-total-size") ? std::strtoll(headers["x-total-size"].c_str(), nullptr, 10) : contentLen;

      if (!ValidateChunkBounds(chunkOffset, contentLen, totalSize)) {
        RecordIpFailure(remoteIp);
        conn.SendHttpResponse(400, "Bad Request", "text/plain", "Invalid chunk bounds", false);
        break;
      }
      if (!HasEnoughDiskSpace(srv->saveDir, static_cast<uint64_t>(totalSize))) {
        conn.SendHttpResponse(507, "Insufficient Storage", "text/plain", "Insufficient disk space", false);
        break;
      }

      if (!transferId.empty()) {
        std::lock_guard<std::mutex> lock(srv->sessionMutex);
        if (srv->cancelledTransferIds.count(transferId) > 0) {
          conn.SendHttpResponse(499, "Cancelled", "text/plain", "Cancelled", false);
          break;
        }
        auto offerIt = srv->acceptedOffers.find(transferId);
        if (offerIt == srv->acceptedOffers.end() || offerIt->second.peerFp != conn.peerFpHex) {
          RecordIpFailure(remoteIp);
          conn.SendHttpResponse(403, "Forbidden", "text/plain", "Transfer not accepted", false);
          break;
        }
      }

      srv->incomingCancelled.store(false);

      std::string sessionKey = transferId.empty() ? ("single_" + std::to_string(GetTickCount64())) : transferId;
      std::shared_ptr<StripedFileSession> session;
      bool createdNew = false;
      const bool chunkIsUsb =
          isUsb || (headers.count("x-transport-link") && ToLowerAscii(headers["x-transport-link"]) == "usb");
      {
        std::lock_guard<std::mutex> lock(srv->sessionMutex);
        auto it = srv->stripedSessions.find(sessionKey);
        if (it != srv->stripedSessions.end()) {
          session = it->second;
          if (session->peerFp != conn.peerFpHex || session->fileName != cleanName || session->totalSize != totalSize) {
            RecordIpFailure(remoteIp);
            conn.SendHttpResponse(409, "Conflict", "text/plain", "Conflicting X-Transfer-Id", false);
            break;
          }
        } else {
          std::wstring destPath = BuildUniqueFilePath(srv->saveDir, cleanName);
          HANDLE hFile = CreateFileW(destPath.c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE,
                                     nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
          if (hFile == INVALID_HANDLE_VALUE) {
            conn.SendHttpResponse(500, "Internal Server Error", "text/plain", "Failed to create file", false);
            break;
          }
          if (totalSize > 0) {
            LARGE_INTEGER li{};
            li.QuadPart = totalSize;
            SetFilePointerEx(hFile, li, nullptr, FILE_BEGIN);
            SetEndOfFile(hFile);
          }
          session = std::make_shared<StripedFileSession>();
          session->hFile = hFile;
          session->filePath = destPath;
          session->fileName = cleanName;
          session->peerFp = conn.peerFpHex;
          session->totalSize = totalSize;
          srv->stripedSessions[sessionKey] = session;
          createdNew = true;
        }
        if (chunkIsUsb) session->hasUsb = true; else session->hasWifi = true;
      }

      if (createdNew) {
        srv->incomingPaused.store(false);
        std::lock_guard<std::mutex> pl(srv->progressMutex);
        srv->activeFileName = cleanName;
        srv->activeBytesReceived = 0;
        srv->activeUsbBytes = 0;
        srv->activeWifiBytes = 0;
        srv->activeTotalBytes = totalSize;
        srv->activeStatus = 1;
        srv->activeSavedPath.clear();
        srv->activeError.clear();
        srv->activeHasWifi = session->hasWifi;
        srv->activeHasUsb = session->hasUsb;
      } else {
        std::lock_guard<std::mutex> pl(srv->progressMutex);
        srv->activeHasWifi = srv->activeHasWifi || session->hasWifi;
        srv->activeHasUsb = srv->activeHasUsb || session->hasUsb;
      }
      {
        int hdrCtrlPort = headers.count("x-control-port") ? std::atoi(headers["x-control-port"].c_str()) : 0;
        std::lock_guard<std::mutex> pl(srv->progressMutex);
        if (!remoteIp.empty()) srv->remoteCtrlHost = remoteIp;
        if (hdrCtrlPort > 0) srv->remoteCtrlPort = hdrCtrlPort;
        srv->remoteCtrlFp = conn.peerFpHex;
      }

      std::vector<char> ioBuf(kTlsChunkBuf);
      constexpr size_t kWriteCoalesceBytes = 2 * 1024 * 1024;
      std::vector<char> writeBuf;
      writeBuf.reserve(kWriteCoalesceBytes);
      int64_t remaining = contentLen;
      int64_t writePos = chunkOffset;
      int64_t partRead = 0;
      bool ioError = false;

      auto flushWriteBuf = [&]() -> bool {
        if (writeBuf.empty()) return true;
        std::lock_guard<std::mutex> wl(session->writeMutex);
        LARGE_INTEGER li{};
        li.QuadPart = writePos;
        if (!SetFilePointerEx(session->hFile, li, nullptr, FILE_BEGIN)) {
          return false;
        }
        DWORD written = 0;
        const DWORD wantWrite = static_cast<DWORD>(writeBuf.size());
        if (!WriteFile(session->hFile, writeBuf.data(), wantWrite, &written, nullptr) ||
            written != wantWrite) {
          return false;
        }
        writePos += static_cast<int64_t>(wantWrite);
        writeBuf.clear();
        return true;
      };

      {
        std::lock_guard<std::mutex> lock(srv->sessionMutex);
        srv->activeUploadSocks.insert(conn.sock);
      }
      while (remaining > 0 && !srv->incomingCancelled.load()) {
        while (srv->incomingPaused.load() && !srv->incomingCancelled.load()) {
          Sleep(50);
        }
        if (srv->incomingCancelled.load()) break;
        int want = static_cast<int>(std::min<int64_t>(remaining, static_cast<int64_t>(ioBuf.size())));
        int n = conn.ReadDecrypted(ioBuf.data(), want);
        if (n <= 0) {
          ioError = true;
          break;
        }
        writeBuf.insert(writeBuf.end(), ioBuf.data(), ioBuf.data() + n);
        partRead += n;
        remaining -= n;
        int64_t curTotal = session->bytesReceived.fetch_add(n) + n;
        int64_t curUsb = chunkIsUsb ? (session->usbBytes.fetch_add(n) + n) : session->usbBytes.load();
        int64_t curWifi = chunkIsUsb ? session->wifiBytes.load() : (session->wifiBytes.fetch_add(n) + n);
        {
          std::lock_guard<std::mutex> pl(srv->progressMutex);
          srv->activeBytesReceived = curTotal;
          srv->activeUsbBytes = curUsb;
          srv->activeWifiBytes = curWifi;
          srv->activeHasWifi = session->hasWifi;
          srv->activeHasUsb = session->hasUsb;
        }
        if (writeBuf.size() >= kWriteCoalesceBytes || remaining == 0) {
          if (!flushWriteBuf()) {
            ioError = true;
            break;
          }
        }
      }
      if (!ioError && !writeBuf.empty() && !srv->incomingCancelled.load()) {
        if (!flushWriteBuf()) ioError = true;
      }
      {
        std::lock_guard<std::mutex> lock(srv->sessionMutex);
        srv->activeUploadSocks.erase(conn.sock);
      }

      if (srv->incomingCancelled.load()) {
        {
          std::lock_guard<std::mutex> lock(srv->sessionMutex);
          session->deleteOnClose.store(true);
          srv->stripedSessions.erase(sessionKey);
        }
        {
          std::lock_guard<std::mutex> pl(srv->progressMutex);
          srv->activeStatus = 3;
          srv->activeError = "Cancelled";
        }
        conn.SendHttpResponse(499, "Error", "text/plain", "Aborted", false);
        break;
      }

      if (ioError || partRead < contentLen) {
        if (partRead > 0) {
          int64_t prev = session->bytesReceived.fetch_sub(partRead);
          int64_t next = std::max<int64_t>(0, prev - partRead);
          std::lock_guard<std::mutex> pl(srv->progressMutex);
          srv->activeBytesReceived = next;
        }
        conn.SendHttpResponse(500, "Error", "text/plain", "Chunk interrupted", false);
        break;
      }

      if (session->bytesReceived.load() >= session->totalSize && !session->finalized.exchange(true)) {
        std::wstring saved = session->filePath;
        {
          std::lock_guard<std::mutex> wl(session->writeMutex);
          if (session->hFile != INVALID_HANDLE_VALUE) {
            FlushFileBuffers(session->hFile);
            CloseHandle(session->hFile);
            session->hFile = INVALID_HANDLE_VALUE;
          }
        }
        {
          std::lock_guard<std::mutex> lock(srv->sessionMutex);
          srv->stripedSessions.erase(sessionKey);
          if (!transferId.empty()) srv->acceptedOffers.erase(transferId);
        }
        {
          std::lock_guard<std::mutex> pl(srv->progressMutex);
          srv->activeStatus = 2;
          srv->activeBytesReceived = totalSize;
          srv->activeSavedPath = WideToUtf8(saved);
        }
        srv->PushEvent("{\"type\":\"completed\",\"fileName\":\"" + JsonEscape(cleanName) +
                       "\",\"bytes\":" + std::to_string(totalSize) +
                       ",\"path\":\"" + JsonEscape(WideToUtf8(saved)) + "\"}");
      }

      char okResp[128]{};
      std::snprintf(okResp, sizeof(okResp), "{\"status\":\"ok\",\"bytes\":%lld}", static_cast<long long>(partRead));
      conn.SendHttpResponse(200, "OK", "application/json", okResp, keepAlive);
      continue;
    }

    conn.SendHttpResponse(404, "Not Found", "text/plain", "Not Found", keepAlive);
  }
}

void AcceptTlsServerLoop(TlsServerState* srv, SOCKET listenSock, bool isUsb) {
  while (srv->running.load()) {
    sockaddr_storage addr{};
    int addrLen = sizeof(addr);
    SOCKET client = accept(listenSock, reinterpret_cast<sockaddr*>(&addr), &addrLen);
    if (client == INVALID_SOCKET) break;
    char ipBuf[64]{};
    if (addr.ss_family == AF_INET) {
      inet_ntop(AF_INET, &reinterpret_cast<sockaddr_in*>(&addr)->sin_addr, ipBuf, sizeof(ipBuf));
    } else if (addr.ss_family == AF_INET6) {
      inet_ntop(AF_INET6, &reinterpret_cast<sockaddr_in6*>(&addr)->sin6_addr, ipBuf, sizeof(ipBuf));
    }
    std::thread(HandleTlsServerClient, srv, client, std::string(ipBuf), isUsb).detach();
  }
}

}  // namespace

extern "C" __declspec(dllexport) long __cdecl swiftdrop_tls_last_error() {
  return g_tls_last_sspi_err.load();
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_last_stage() {
  return g_tls_last_stage.load();
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_identity_init(
    const wchar_t* dpapiFilePath,
    char* outFpHex65) {
  if (!dpapiFilePath || !outFpHex65) return -1;
  std::lock_guard<std::mutex> lock(g_id_mutex);
  if (g_id_cert && !g_id_fp_hex.empty()) {
    std::snprintf(outFpHex65, 65, "%s", g_id_fp_hex.c_str());
    return 0;
  }
  std::wstring path(dpapiFilePath);
  if (!LoadDpapiIdentity(path)) {
    if (!CreateAndSaveDpapiIdentity(path) || !LoadDpapiIdentity(path)) {
      return -2;
    }
  }
  std::snprintf(outFpHex65, 65, "%s", g_id_fp_hex.c_str());
  return 0;
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_compute_sas(
    const char* fpA,
    const char* fpB,
    char* outSas16) {
  if (!fpA || !fpB || !outSas16) return -1;
  std::string sas = ComputeSas(fpA, fpB);
  std::snprintf(outSas16, 16, "%s", sas.c_str());
  return 0;
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_set_auto_accept_all(int enabled) {
  g_auto_accept_all.store(enabled != 0);
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_clear_pinned_peers() {
  std::lock_guard<std::mutex> lock(g_peers_mutex);
  g_pinned_by_fp.clear();
  g_fp_by_device_id.clear();
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_add_pinned_peer(
    const char* deviceId,
    const char* deviceName,
    const char* certSha256Hex,
    int autoAccept) {
  if (!deviceId || !certSha256Hex) return;
  std::string fp = ToLowerAscii(certSha256Hex);
  std::lock_guard<std::mutex> lock(g_peers_mutex);
  g_pinned_by_fp[fp] = PinnedPeer{deviceId, deviceName ? deviceName : "Device", fp, autoAccept != 0};
  g_fp_by_device_id[deviceId] = fp;
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_server_start(
    const wchar_t* saveDir,
    const char* localDeviceId,
    const char* localDeviceName,
    int adbTlsPort,
    int* outWifiTlsPort) {
  if (!saveDir || !localDeviceId || !outWifiTlsPort) return -1;
  EnsureTlsWsaInit();
  if (g_tls_wsa_err != 0) return -2;

  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (g_server) return -3;

  auto* srv = new TlsServerState();
  srv->saveDir = saveDir;
  srv->localDeviceId = localDeviceId;
  srv->localDeviceName = localDeviceName ? localDeviceName : "Windows PC";
  srv->running.store(true);

  auto bindTcp = [](const char* ip, int port, int& outPort) -> SOCKET {
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return INVALID_SOCKET;
    int reuse = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));
    setsockopt(s, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&kTlsSocketBufSize), sizeof(kTlsSocketBufSize));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<u_short>(port));
    inet_pton(AF_INET, ip, &addr.sin_addr);
    if (bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || listen(s, 32) != 0) {
      closesocket(s);
      return INVALID_SOCKET;
    }
    int len = sizeof(addr);
    getsockname(s, reinterpret_cast<sockaddr*>(&addr), &len);
    outPort = ntohs(addr.sin_port);
    return s;
  };

  int dummyAdbPort = 0;
  srv->adbListenSock = bindTcp("127.0.0.1", adbTlsPort, dummyAdbPort);
  srv->wifiListenSock = bindTcp("0.0.0.0", 0, srv->wifiPort);
  if (srv->wifiListenSock == INVALID_SOCKET) {
    if (srv->adbListenSock != INVALID_SOCKET) closesocket(srv->adbListenSock);
    delete srv;
    return -4;
  }

  *outWifiTlsPort = srv->wifiPort;
  g_server = srv;
  if (srv->adbListenSock != INVALID_SOCKET) {
    srv->adbThread = std::thread(AcceptTlsServerLoop, srv, srv->adbListenSock, true);
  }
  srv->wifiThread = std::thread(AcceptTlsServerLoop, srv, srv->wifiListenSock, false);
  return 0;
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_server_stop() {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server) return;
  TlsServerState* srv = g_server;
  g_server = nullptr;
  srv->running.store(false);
  srv->waitCv.notify_all();
  if (srv->adbListenSock != INVALID_SOCKET) closesocket(srv->adbListenSock);
  if (srv->wifiListenSock != INVALID_SOCKET) closesocket(srv->wifiListenSock);
  if (srv->adbThread.joinable()) srv->adbThread.join();
  if (srv->wifiThread.joinable()) srv->wifiThread.join();
  delete srv;
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_poll_event(char* outBuf, int bufCap) {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server || !outBuf || bufCap <= 0) return 0;
  std::lock_guard<std::mutex> lock(g_server->evMutex);
  if (g_server->events.empty()) return 0;
  std::string ev = g_server->events.front();
  g_server->events.pop_front();
  int copyLen = std::min<int>(static_cast<int>(ev.size()), bufCap - 1);
  std::memcpy(outBuf, ev.data(), static_cast<size_t>(copyLen));
  outBuf[copyLen] = '\0';
  return copyLen;
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_respond_pair(const char* peerFpHex, int accept) {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server || !peerFpHex) return;
  std::lock_guard<std::mutex> lock(g_server->waitMutex);
  g_server->pairDecisions[ToLowerAscii(peerFpHex)] = (accept != 0) ? 1 : -1;
  g_server->waitCv.notify_all();
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_respond_offer(const char* transferId, int accept) {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server || !transferId) return;
  std::lock_guard<std::mutex> lock(g_server->waitMutex);
  g_server->offerDecisions[transferId] = (accept != 0) ? 1 : -1;
  g_server->waitCv.notify_all();
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_set_paused(int paused) {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server) return;
  g_server->incomingPaused.store(paused != 0);
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_cancel_incoming() {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server) return;
  g_server->incomingCancelled.store(true);
  g_server->incomingPaused.store(false);
  {
    std::lock_guard<std::mutex> lock(g_server->sessionMutex);
    for (SOCKET s : g_server->activeUploadSocks) {
      shutdown(s, SD_BOTH);
    }
  }
  {
    std::lock_guard<std::mutex> pl(g_server->progressMutex);
    if (g_server->activeStatus == 1) g_server->activeStatus = 3;
  }
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_get_progress(
    int* outStatus,
    int64_t* outBytes,
    int64_t* outTotal,
    int* outHasWifi,
    int* outHasUsb,
    char* outFileName,
    int fileNameCap) {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server) return -1;
  std::lock_guard<std::mutex> pl(g_server->progressMutex);
  if (outStatus) *outStatus = g_server->activeStatus;
  if (outBytes) *outBytes = g_server->activeBytesReceived;
  if (outTotal) *outTotal = g_server->activeTotalBytes;
  if (outHasWifi) *outHasWifi = g_server->activeHasWifi ? 1 : 0;
  if (outHasUsb) *outHasUsb = g_server->activeHasUsb ? 1 : 0;
  if (outFileName && fileNameCap > 0) {
    int n = std::min<int>(static_cast<int>(g_server->activeFileName.size()), fileNameCap - 1);
    std::memcpy(outFileName, g_server->activeFileName.data(), static_cast<size_t>(n));
    outFileName[n] = '\0';
  }
  return 0;
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_get_channel_stats(
    int64_t* outUsbBytes,
    int64_t* outWifiBytes,
    int* outPaused) {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server) return -1;
  if (outPaused) *outPaused = g_server->incomingPaused.load() ? 1 : 0;
  std::lock_guard<std::mutex> pl(g_server->progressMutex);
  if (outUsbBytes) *outUsbBytes = g_server->activeUsbBytes;
  if (outWifiBytes) *outWifiBytes = g_server->activeWifiBytes;
  return 0;
}

extern "C" __declspec(dllexport) int64_t __cdecl swiftdrop_tls_client_open(
    const char* host, int port, const char* expectedPeerFpHex, char* outActualPeerFp65);
extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_client_request(
    int64_t handle, const char* headers, const uint8_t* body, int bodyLen,
    int* outStatusCode, char* outRespBody, int outRespCap);
extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_client_close(int64_t handle);

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_send_remote_control(const char* path) {
  if (!path) return -1;
  std::string host;
  int port = 0;
  std::string fp;
  {
    std::lock_guard<std::mutex> srvLock(g_srv_mutex);
    if (!g_server) return -1;
    std::lock_guard<std::mutex> pl(g_server->progressMutex);
    host = g_server->remoteCtrlHost;
    port = g_server->remoteCtrlPort;
    fp = g_server->remoteCtrlFp;
  }
  if (host.empty() || port <= 0 || fp.empty()) return -2;
  char dummyFp[65]{};
  int64_t h = swiftdrop_tls_client_open(host.c_str(), port, fp.c_str(), dummyFp);
  if (h <= 0) return -3;
  std::string req = std::string("POST ") + path + " HTTP/1.1\r\nHost: " + host + ":" + std::to_string(port) +
                    "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
  char resp[256]{};
  int rc = swiftdrop_tls_client_request(h, req.c_str(), nullptr, 0, nullptr, resp, sizeof(resp));
  swiftdrop_tls_client_close(h);
  return rc;
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_dismiss_incoming() {
  std::lock_guard<std::mutex> srvLock(g_srv_mutex);
  if (!g_server) return;
  std::lock_guard<std::mutex> pl(g_server->progressMutex);
  g_server->activeStatus = 0;
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_set_floating_window(int enabled) {
  HWND hwnd = FindWindowW(nullptr, L"VegaDrop");
  if (!hwnd) return;
  if (enabled) {
    RECT wa{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &wa, 0);
    int w = 240;
    int h = 240;
    int x = wa.right - w - 24;
    int y = wa.bottom - h - 24;
    SetWindowPos(hwnd, HWND_TOPMOST, x, y, w, h, SWP_SHOWWINDOW);
  } else {
    SetWindowPos(hwnd, HWND_NOTOPMOST, 120, 16, 580, 960, SWP_SHOWWINDOW);
  }
}

// --- Keep-Alive mTLS 1.3 Client ---

extern "C" __declspec(dllexport) int64_t __cdecl swiftdrop_tls_client_open(
    const char* host,
    int port,
    const char* expectedPeerFpHex,
    char* outActualPeerFp65) {
  if (!host || port <= 0) return 0;
  EnsureTlsWsaInit();
  if (g_tls_wsa_err != 0) return 0;

  auto* conn = new SchannelConn();
  if (!HandshakeSchannelClient(*conn, host, port)) {
    delete conn;
    return 0;
  }
  if (outActualPeerFp65) {
    std::snprintf(outActualPeerFp65, 65, "%s", conn->peerFpHex.c_str());
  }
  if (expectedPeerFpHex && expectedPeerFpHex[0] != '\0') {
    std::string exp = ToLowerAscii(expectedPeerFpHex);
    if (conn->peerFpHex != exp) {
      delete conn;
      return -2; // Certificate changed / pinned mismatch
    }
  }
  return reinterpret_cast<int64_t>(conn);
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_tls_client_close(int64_t handle) {
  if (handle > 0) {
    delete reinterpret_cast<SchannelConn*>(handle);
  }
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_client_request(
    int64_t handle,
    const char* headers,
    const uint8_t* body,
    int bodyLen,
    int* outStatusCode,
    char* outRespBody,
    int respBodyCap) {
  if (handle <= 0 || !headers) return -1;
  auto* conn = reinterpret_cast<SchannelConn*>(handle);
  if (!conn->EncryptAndSend(headers, static_cast<int>(std::strlen(headers)))) return -2;
  if (body && bodyLen > 0 && !conn->EncryptAndSend(reinterpret_cast<const char*>(body), bodyLen)) return -3;

  std::string rawResp;
  if (!conn->ReadHttpHeaders(rawResp)) return -4;
  size_t sp1 = rawResp.find(' ');
  int code = (sp1 != std::string::npos) ? std::atoi(rawResp.c_str() + sp1 + 1) : 0;
  if (outStatusCode) *outStatusCode = code;

  std::string methodDummy, pathDummy, queryDummy;
  std::map<std::string, std::string> hdrs;
  ParseHttpHeaders("GET / HTTP/1.1\r\n" + rawResp.substr(rawResp.find("\r\n") + 2),
                   methodDummy, pathDummy, queryDummy, hdrs);
  int64_t respLen = hdrs.count("content-length") ? std::strtoll(hdrs["content-length"].c_str(), nullptr, 10) : 0;
  std::string respBody;
  if (respLen > 0 && respLen <= 65536) {
    if (!conn->ReadExactBytes(respLen, respBody)) return -5;
  }
  if (outRespBody && respBodyCap > 0) {
    int n = std::min<int>(static_cast<int>(respBody.size()), respBodyCap - 1);
    std::memcpy(outRespBody, respBody.data(), static_cast<size_t>(n));
    outRespBody[n] = '\0';
  }
  return 0;
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_tls_client_send_range(
    int64_t handle,
    const wchar_t* filePath,
    const char* headers,
    int64_t offset,
    int64_t length,
    volatile int64_t* bytesSentOut,
    volatile int32_t* cancelFlag,
    volatile int32_t* pauseFlag) {
  if (handle <= 0 || !filePath || !headers || length < 0) return -1;
  auto* conn = reinterpret_cast<SchannelConn*>(handle);
  if (!conn->EncryptAndSend(headers, static_cast<int>(std::strlen(headers)), nullptr, cancelFlag, pauseFlag)) {
    return -2;
  }

  HANDLE hFile = CreateFileW(filePath, GENERIC_READ, FILE_SHARE_READ, nullptr,
                             OPEN_EXISTING, FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
  if (hFile == INVALID_HANDLE_VALUE) return -3;
  LARGE_INTEGER li{};
  li.QuadPart = offset;
  if (!SetFilePointerEx(hFile, li, nullptr, FILE_BEGIN)) {
    CloseHandle(hFile);
    return -4;
  }

  if (conn->sendIoBuf.size() < static_cast<size_t>(kTlsChunkBuf)) {
    conn->sendIoBuf.resize(kTlsChunkBuf);
  }
  auto& buf = conn->sendIoBuf;
  int64_t rem = length;
  int rc = 0;
  while (rem > 0) {
    while (pauseFlag && *pauseFlag != 0) {
      if (cancelFlag && *cancelFlag != 0) {
        rc = -5;
        break;
      }
      Sleep(50);
    }
    if (rc != 0 || (cancelFlag && *cancelFlag != 0)) {
      rc = -5;
      break;
    }
    DWORD toRead = static_cast<DWORD>(std::min<int64_t>(rem, static_cast<int64_t>(buf.size())));
    DWORD readBytes = 0;
    if (!ReadFile(hFile, buf.data(), toRead, &readBytes, nullptr) || readBytes == 0) {
      rc = -6;
      break;
    }
    if (!conn->EncryptAndSend(buf.data(), static_cast<int>(readBytes), bytesSentOut, cancelFlag, pauseFlag)) {
      rc = -7;
      break;
    }
    rem -= static_cast<int64_t>(readBytes);
  }
  CloseHandle(hFile);
  if (rc != 0) return rc;

  std::string rawResp;
  if (!conn->ReadHttpHeaders(rawResp)) return -8;
  size_t sp1 = rawResp.find(' ');
  int code = (sp1 != std::string::npos) ? std::atoi(rawResp.c_str() + sp1 + 1) : 0;

  std::string m, p, q;
  std::map<std::string, std::string> hdrs;
  ParseHttpHeaders("GET / HTTP/1.1\r\n" + rawResp.substr(rawResp.find("\r\n") + 2), m, p, q, hdrs);
  int64_t respLen = hdrs.count("content-length") ? std::strtoll(hdrs["content-length"].c_str(), nullptr, 10) : 0;
  if (respLen > 0 && respLen <= 65536) {
    std::string drain;
    conn->ReadExactBytes(respLen, drain);
  }
  return (code >= 200 && code < 300) ? 0 : -9;
}
