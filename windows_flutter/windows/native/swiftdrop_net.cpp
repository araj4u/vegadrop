#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#define SECURITY_WIN32
#define SCHANNEL_USE_BLACKLISTS

#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <winternl.h>
#include <wincrypt.h>
#include <bcrypt.h>
#include <security.h>
#include <schannel.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "Secur32.lib")
#pragma comment(lib, "Crypt32.lib")
#pragma comment(lib, "Bcrypt.lib")

namespace {

constexpr DWORD kChunkSize = 2 * 1024 * 1024; // 2 MB page-aligned buffer
constexpr int kSocketBufSize = 4 * 1024 * 1024; // 4 MB SO_SNDBUF

std::once_flag g_wsa_once;
int g_wsa_err = 0;

void EnsureWsaInit() {
  std::call_once(g_wsa_once, []() {
    WSADATA wsa{};
    g_wsa_err = WSAStartup(MAKEWORD(2, 2), &wsa);
  });
}

bool SendAll(SOCKET sock, const char* data, int len, volatile int32_t* cancelFlag,
             volatile int32_t* pauseFlag, volatile int64_t* bytesSentOut,
             bool trackProgress) {
  int sentTotal = 0;
  while (sentTotal < len) {
    while (pauseFlag && *pauseFlag != 0) {
      if (cancelFlag && *cancelFlag != 0) {
        return false;
      }
      Sleep(50);
    }
    if (cancelFlag && *cancelFlag != 0) {
      return false;
    }
    int sent = send(sock, data + sentTotal, len - sentTotal, 0);
    if (sent == SOCKET_ERROR || sent == 0) {
      return false;
    }
    sentTotal += sent;
    if (trackProgress && bytesSentOut) {
      InterlockedExchangeAdd64(const_cast<LONG64*>(bytesSentOut), static_cast<LONG64>(sent));
    }
  }
  return true;
}

}  // namespace

extern "C" __declspec(dllexport) int __cdecl swiftdrop_send_range(
    const wchar_t* filePath,
    const char* host,
    int port,
    const char* headers,
    int64_t offset,
    int64_t length,
    volatile int64_t* bytesSentOut,
    volatile int32_t* cancelFlag,
    volatile int32_t* pauseFlag) {
  if (!filePath || !host || !headers || length < 0) {
    return -1;
  }
  EnsureWsaInit();
  if (g_wsa_err != 0) {
    return -2;
  }

  char portStr[16]{};
  std::snprintf(portStr, sizeof(portStr), "%d", port);

  addrinfo hints{};
  hints.ai_family = AF_UNSPEC;
  hints.ai_socktype = SOCK_STREAM;
  hints.ai_protocol = IPPROTO_TCP;

  addrinfo* res = nullptr;
  if (getaddrinfo(host, portStr, &hints, &res) != 0 || !res) {
    return -3;
  }

  SOCKET sock = INVALID_SOCKET;
  for (addrinfo* ptr = res; ptr != nullptr; ptr = ptr->ai_next) {
    sock = socket(ptr->ai_family, ptr->ai_socktype, ptr->ai_protocol);
    if (sock == INVALID_SOCKET) {
      continue;
    }

    int nodelay = 1;
    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY,
               reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));

    int sndbuf = kSocketBufSize;
    setsockopt(sock, SOL_SOCKET, SO_SNDBUF,
               reinterpret_cast<const char*>(&sndbuf), sizeof(sndbuf));

    DWORD timeoutMs = 120000;
    setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO,
               reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO,
               reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));

    if (connect(sock, ptr->ai_addr, static_cast<int>(ptr->ai_addrlen)) == 0) {
      break;
    }
    closesocket(sock);
    sock = INVALID_SOCKET;
  }
  freeaddrinfo(res);

  if (sock == INVALID_SOCKET) {
    return -4;
  }

  HANDLE hFile = CreateFileW(
      filePath,
      GENERIC_READ,
      FILE_SHARE_READ | FILE_SHARE_WRITE,
      nullptr,
      OPEN_EXISTING,
      FILE_ATTRIBUTE_NORMAL | FILE_FLAG_SEQUENTIAL_SCAN,
      nullptr);
  if (hFile == INVALID_HANDLE_VALUE) {
    closesocket(sock);
    return -5;
  }

  LARGE_INTEGER liOffset{};
  liOffset.QuadPart = offset;
  if (!SetFilePointerEx(hFile, liOffset, nullptr, FILE_BEGIN)) {
    CloseHandle(hFile);
    closesocket(sock);
    return -6;
  }

  char* buf = static_cast<char*>(
      VirtualAlloc(nullptr, kChunkSize, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE));
  if (!buf) {
    CloseHandle(hFile);
    closesocket(sock);
    return -7;
  }

  int result = 0;
  int headerLen = static_cast<int>(std::strlen(headers));
  if (!SendAll(sock, headers, headerLen, cancelFlag, pauseFlag, nullptr, false)) {
    result = -8;
  } else {
    int64_t remaining = length;
    while (remaining > 0) {
      while (pauseFlag && *pauseFlag != 0) {
        if (cancelFlag && *cancelFlag != 0) {
          break;
        }
        Sleep(50);
      }
      if (cancelFlag && *cancelFlag != 0) {
        result = -9;
        break;
      }
      DWORD toRead = static_cast<DWORD>(std::min<int64_t>(kChunkSize, remaining));
      DWORD bytesRead = 0;
      if (!ReadFile(hFile, buf, toRead, &bytesRead, nullptr)) {
        result = -10;
        break;
      }
      if (bytesRead == 0) {
        break;
      }
      if (!SendAll(sock, buf, static_cast<int>(bytesRead), cancelFlag, pauseFlag,
                   bytesSentOut, true)) {
        result = -11;
        break;
      }
      remaining -= static_cast<int64_t>(bytesRead);
    }
  }

  if (result == 0) {
    char respBuf[512]{};
    int r = recv(sock, respBuf, sizeof(respBuf) - 1, 0);
    if (r <= 0) {
      result = -12;
    } else {
      respBuf[r] = '\0';
      int statusCode = 0;
      if (std::sscanf(respBuf, "HTTP/%*d.%*d %d", &statusCode) == 1) {
        if (statusCode < 200 || statusCode >= 300) {
          result = -statusCode;
        }
      } else {
        result = -13;
      }
    }
  }

  VirtualFree(buf, 0, MEM_RELEASE);
  CloseHandle(hFile);
  closesocket(sock);
  return result;
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_schannel_nettest(
    const char* host,
    int port,
    int64_t totalBytes,
    int forceTls12,
    uint32_t* outProtocol,
    uint32_t* outCipherAlg,
    uint32_t* outCipherBits) {
  if (!host || totalBytes <= 0) {
    return -1;
  }
  EnsureWsaInit();
  if (g_wsa_err != 0) {
    return -2;
  }

  char portStr[16]{};
  std::snprintf(portStr, sizeof(portStr), "%d", port);
  addrinfo hints{};
  hints.ai_family = AF_UNSPEC;
  hints.ai_socktype = SOCK_STREAM;
  hints.ai_protocol = IPPROTO_TCP;
  addrinfo* res = nullptr;
  if (getaddrinfo(host, portStr, &hints, &res) != 0 || !res) {
    return -3;
  }

  SOCKET sock = INVALID_SOCKET;
  for (addrinfo* ptr = res; ptr != nullptr; ptr = ptr->ai_next) {
    sock = socket(ptr->ai_family, ptr->ai_socktype, ptr->ai_protocol);
    if (sock == INVALID_SOCKET) continue;
    int nodelay = 1;
    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
    int sndbuf = kSocketBufSize;
    setsockopt(sock, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&sndbuf), sizeof(sndbuf));
    int rcvbuf = kSocketBufSize;
    setsockopt(sock, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&rcvbuf), sizeof(rcvbuf));
    DWORD timeoutMs = 60000;
    setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    if (connect(sock, ptr->ai_addr, static_cast<int>(ptr->ai_addrlen)) == 0) break;
    closesocket(sock);
    sock = INVALID_SOCKET;
  }
  freeaddrinfo(res);
  if (sock == INVALID_SOCKET) {
    return -4;
  }

  TLS_PARAMETERS tlsParams{};
  tlsParams.grbitDisabledProtocols = forceTls12
      ? static_cast<DWORD>(~SP_PROT_TLS1_2_CLIENT)
      : static_cast<DWORD>(~SP_PROT_TLS1_3_CLIENT);

  SCH_CREDENTIALS schCred{};
  schCred.dwVersion = SCH_CREDENTIALS_VERSION;
  schCred.dwFlags = SCH_CRED_NO_DEFAULT_CREDS | SCH_CRED_MANUAL_CRED_VALIDATION | SCH_USE_STRONG_CRYPTO;
  schCred.cTlsParameters = 1;
  schCred.pTlsParameters = &tlsParams;

  CredHandle hCred{};
  TimeStamp tsExpiry{};
  SECURITY_STATUS ss = AcquireCredentialsHandleW(
      nullptr,
      const_cast<LPWSTR>(UNISP_NAME_W),
      SECPKG_CRED_OUTBOUND,
      nullptr,
      &schCred,
      nullptr,
      nullptr,
      &hCred,
      &tsExpiry);
  if (ss != SEC_E_OK) {
    closesocket(sock);
    return -10;
  }

  CtxtHandle hCtx{};
  bool hasCtx = false;
  DWORD ctxFlags = ISC_REQ_SEQUENCE_DETECT | ISC_REQ_REPLAY_DETECT |
                   ISC_REQ_CONFIDENTIALITY | ISC_REQ_ALLOCATE_MEMORY |
                   ISC_REQ_STREAM | ISC_REQ_MANUAL_CRED_VALIDATION;
  DWORD outFlags = 0;

  std::vector<char> inBuf(128 * 1024);
  int inLen = 0;

  // Initial client hello
  SecBuffer outSecBuf{};
  outSecBuf.BufferType = SECBUFFER_TOKEN;
  SecBufferDesc outDesc{SECBUFFER_VERSION, 1, &outSecBuf};
  ss = InitializeSecurityContextW(
      &hCred, nullptr, nullptr, ctxFlags, 0, 0, nullptr, 0,
      &hCtx, &outDesc, &outFlags, &tsExpiry);
  if (ss != SEC_I_CONTINUE_NEEDED && ss != SEC_E_OK) {
    FreeCredentialsHandle(&hCred);
    closesocket(sock);
    return -11;
  }
  hasCtx = true;
  if (outSecBuf.cbBuffer > 0 && outSecBuf.pvBuffer) {
    bool ok = SendAll(sock, static_cast<const char*>(outSecBuf.pvBuffer),
                      static_cast<int>(outSecBuf.cbBuffer), nullptr, nullptr, nullptr, false);
    FreeContextBuffer(outSecBuf.pvBuffer);
    if (!ok) {
      DeleteSecurityContext(&hCtx);
      FreeCredentialsHandle(&hCred);
      closesocket(sock);
      return -12;
    }
  }

  while (ss == SEC_I_CONTINUE_NEEDED || ss == SEC_E_INCOMPLETE_MESSAGE) {
    if (inLen == 0 || ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (inLen >= static_cast<int>(inBuf.size())) {
        inBuf.resize(inBuf.size() * 2);
      }
      int r = recv(sock, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
      if (r <= 0) {
        ss = SEC_E_INTERNAL_ERROR;
        break;
      }
      inLen += r;
    }

    SecBuffer inSegs[2]{};
    inSegs[0].pvBuffer = inBuf.data();
    inSegs[0].cbBuffer = static_cast<unsigned long>(inLen);
    inSegs[0].BufferType = SECBUFFER_TOKEN;
    inSegs[1].BufferType = SECBUFFER_EMPTY;
    SecBufferDesc inDesc{SECBUFFER_VERSION, 2, inSegs};

    SecBuffer outSeg{};
    outSeg.BufferType = SECBUFFER_TOKEN;
    SecBufferDesc oDesc{SECBUFFER_VERSION, 1, &outSeg};

    ss = InitializeSecurityContextW(
        &hCred, &hCtx, nullptr, ctxFlags, 0, 0, &inDesc, 0,
        &hCtx, &oDesc, &outFlags, &tsExpiry);

    if (ss == SEC_E_OK || ss == SEC_I_CONTINUE_NEEDED) {
      if (outSeg.cbBuffer > 0 && outSeg.pvBuffer) {
        bool ok = SendAll(sock, static_cast<const char*>(outSeg.pvBuffer),
                          static_cast<int>(outSeg.cbBuffer), nullptr, nullptr, nullptr, false);
        FreeContextBuffer(outSeg.pvBuffer);
        if (!ok) {
          ss = SEC_E_INTERNAL_ERROR;
          break;
        }
      }
      if (inSegs[1].BufferType == SECBUFFER_EXTRA && inSegs[1].cbBuffer > 0) {
        int extra = static_cast<int>(inSegs[1].cbBuffer);
        std::memmove(inBuf.data(), inBuf.data() + (inLen - extra), extra);
        inLen = extra;
      } else {
        inLen = 0;
      }
    } else if (ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      continue;
    } else {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      break;
    }
  }

  if (ss != SEC_E_OK) {
    if (hasCtx) DeleteSecurityContext(&hCtx);
    FreeCredentialsHandle(&hCred);
    closesocket(sock);
    return -13;
  }

  SecPkgContext_StreamSizes sizes{};
  if (QueryContextAttributesW(&hCtx, SECPKG_ATTR_STREAM_SIZES, &sizes) != SEC_E_OK) {
    DeleteSecurityContext(&hCtx);
    FreeCredentialsHandle(&hCred);
    closesocket(sock);
    return -14;
  }

  SecPkgContext_ConnectionInfo connInfo{};
  if (QueryContextAttributesW(&hCtx, SECPKG_ATTR_CONNECTION_INFO, &connInfo) == SEC_E_OK) {
    if (outProtocol) *outProtocol = connInfo.dwProtocol;
    if (outCipherAlg) *outCipherAlg = connInfo.aiCipher;
    if (outCipherBits) *outCipherBits = connInfo.dwCipherStrength;
  }

  auto encryptAndSend = [&](const char* src, int len, std::vector<char>& ioBuf) -> bool {
    int off = 0;
    while (off < len) {
      int chunk = std::min<int>(len - off, static_cast<int>(sizes.cbMaximumMessage));
      std::memcpy(ioBuf.data() + sizes.cbHeader, src + off, chunk);
      SecBuffer sb[4]{};
      sb[0].BufferType = SECBUFFER_STREAM_HEADER;
      sb[0].cbBuffer = sizes.cbHeader;
      sb[0].pvBuffer = ioBuf.data();
      sb[1].BufferType = SECBUFFER_DATA;
      sb[1].cbBuffer = static_cast<unsigned long>(chunk);
      sb[1].pvBuffer = ioBuf.data() + sizes.cbHeader;
      sb[2].BufferType = SECBUFFER_STREAM_TRAILER;
      sb[2].cbBuffer = sizes.cbTrailer;
      sb[2].pvBuffer = ioBuf.data() + sizes.cbHeader + chunk;
      sb[3].BufferType = SECBUFFER_EMPTY;
      SecBufferDesc desc{SECBUFFER_VERSION, 4, sb};
      if (EncryptMessage(&hCtx, 0, &desc, 0) != SEC_E_OK) {
        return false;
      }
      int totalOut = static_cast<int>(sb[0].cbBuffer + sb[1].cbBuffer + sb[2].cbBuffer);
      if (!SendAll(sock, ioBuf.data(), totalOut, nullptr, nullptr, nullptr, false)) {
        return false;
      }
      off += chunk;
    }
    return true;
  };

  std::vector<char> recordBuf(sizes.cbHeader + sizes.cbMaximumMessage + sizes.cbTrailer);
  char hdr[512]{};
  int hdrLen = std::snprintf(
      hdr, sizeof(hdr),
      "POST /nettest HTTP/1.1\r\nHost: %s:%d\r\nContent-Type: application/octet-stream\r\nContent-Length: %lld\r\nConnection: close\r\n\r\n",
      host, port, static_cast<long long>(totalBytes));

  int rc = 0;
  if (!encryptAndSend(hdr, hdrLen, recordBuf)) {
    rc = -15;
  } else {
    std::vector<char> payload(sizes.cbMaximumMessage, 'A');
    int64_t rem = totalBytes;
    while (rem > 0) {
      int chunk = static_cast<int>(std::min<int64_t>(rem, static_cast<int64_t>(sizes.cbMaximumMessage)));
      std::memcpy(recordBuf.data() + sizes.cbHeader, payload.data(), chunk);
      SecBuffer sb[4]{};
      sb[0].BufferType = SECBUFFER_STREAM_HEADER;
      sb[0].cbBuffer = sizes.cbHeader;
      sb[0].pvBuffer = recordBuf.data();
      sb[1].BufferType = SECBUFFER_DATA;
      sb[1].cbBuffer = static_cast<unsigned long>(chunk);
      sb[1].pvBuffer = recordBuf.data() + sizes.cbHeader;
      sb[2].BufferType = SECBUFFER_STREAM_TRAILER;
      sb[2].cbBuffer = sizes.cbTrailer;
      sb[2].pvBuffer = recordBuf.data() + sizes.cbHeader + chunk;
      sb[3].BufferType = SECBUFFER_EMPTY;
      SecBufferDesc desc{SECBUFFER_VERSION, 4, sb};
      if (EncryptMessage(&hCtx, 0, &desc, 0) != SEC_E_OK) {
        rc = -16;
        break;
      }
      int totalOut = static_cast<int>(sb[0].cbBuffer + sb[1].cbBuffer + sb[2].cbBuffer);
      if (!SendAll(sock, recordBuf.data(), totalOut, nullptr, nullptr, nullptr, false)) {
        rc = -17;
        break;
      }
      rem -= chunk;
    }
  }

  // Drain encrypted HTTP response
  if (rc == 0) {
    for (int iter = 0; iter < 16; ++iter) {
      if (inLen == 0) {
        int r = recv(sock, inBuf.data(), static_cast<int>(inBuf.size()), 0);
        if (r <= 0) break;
        inLen = r;
      }
      SecBuffer db[4]{};
      db[0].BufferType = SECBUFFER_DATA;
      db[0].pvBuffer = inBuf.data();
      db[0].cbBuffer = static_cast<unsigned long>(inLen);
      db[1].BufferType = SECBUFFER_EMPTY;
      db[2].BufferType = SECBUFFER_EMPTY;
      db[3].BufferType = SECBUFFER_EMPTY;
      SecBufferDesc desc{SECBUFFER_VERSION, 4, db};
      SECURITY_STATUS ds = DecryptMessage(&hCtx, &desc, 0, nullptr);
      if (ds == SEC_E_OK) {
        for (int i = 0; i < 4; ++i) {
          if (db[i].BufferType == SECBUFFER_DATA && db[i].cbBuffer > 0) {
            // Received decrypted response
            iter = 16;
            break;
          }
        }
        break;
      } else if (ds == SEC_E_INCOMPLETE_MESSAGE) {
        int r = recv(sock, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
        if (r <= 0) break;
        inLen += r;
      } else {
        break;
      }
    }
  }

  DeleteSecurityContext(&hCtx);
  FreeCredentialsHandle(&hCred);
  closesocket(sock);
  return rc;
}

namespace {

std::atomic<long> g_last_sspi_err{0};
std::atomic<int> g_last_srv_stage{0};
std::atomic<long> g_last_cli_ds{0};
std::mutex g_cred_mutex;

bool LoadPfxIdentity(const uint8_t* pfxData, int pfxLen, const wchar_t* pass,
                     HCERTSTORE* outStore, PCCERT_CONTEXT* outCert) {
  if (!pfxData || pfxLen <= 0 || !outStore || !outCert) return false;
  *outStore = nullptr;
  *outCert = nullptr;
  CRYPT_DATA_BLOB blob{};
  blob.cbData = static_cast<DWORD>(pfxLen);
  blob.pbData = const_cast<BYTE*>(pfxData);

  HCERTSTORE store = PFXImportCertStore(&blob, pass, PKCS12_PREFER_CNG_KSP | CRYPT_USER_KEYSET);
  if (!store) {
    store = PFXImportCertStore(&blob, pass, CRYPT_USER_KEYSET);
  }
  if (!store) {
    g_last_sspi_err = static_cast<long>(GetLastError());
    return false;
  }

  PCCERT_CONTEXT chosen = nullptr;
  PCCERT_CONTEXT cur = nullptr;
  while ((cur = CertEnumCertificatesInStore(store, cur)) != nullptr) {
    DWORD cb = 0;
    if (CertGetCertificateContextProperty(cur, CERT_KEY_PROV_INFO_PROP_ID, nullptr, &cb) ||
        CertGetCertificateContextProperty(cur, CERT_NCRYPT_KEY_HANDLE_PROP_ID, nullptr, &cb)) {
      chosen = CertDuplicateCertificateContext(cur);
      CertFreeCertificateContext(cur);
      break;
    }
  }
  if (!chosen) {
    CertCloseStore(store, 0);
    g_last_sspi_err = -2001;
    return false;
  }
  *outStore = store;
  *outCert = chosen;
  return true;
}

bool Sha256Bytes(const uint8_t* data, size_t len, uint8_t out32[32]) {
  BCRYPT_ALG_HANDLE hAlg = nullptr;
  if (BCryptOpenAlgorithmProvider(&hAlg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) != 0) {
    return false;
  }
  NTSTATUS st = BCryptHash(hAlg, nullptr, 0, const_cast<PUCHAR>(data),
                           static_cast<ULONG>(len), out32, 32);
  BCryptCloseAlgorithmProvider(hAlg, 0);
  return st == 0;
}

bool VerifyRemotePeerCertSha256(CtxtHandle* hCtx, const uint8_t* expected32) {
  if (!expected32) return true;
  PCCERT_CONTEXT remoteCert = nullptr;
  SECURITY_STATUS ss = QueryContextAttributesW(
      hCtx, SECPKG_ATTR_REMOTE_CERT_CONTEXT, &remoteCert);
  if (ss != SEC_E_OK || !remoteCert) {
    g_last_sspi_err = ss;
    if (remoteCert) CertFreeCertificateContext(remoteCert);
    return false;
  }
  uint8_t actual[32]{};
  bool hashed = Sha256Bytes(remoteCert->pbCertEncoded, remoteCert->cbCertEncoded, actual);
  CertFreeCertificateContext(remoteCert);
  if (!hashed) return false;
  uint8_t diff = 0;
  for (int i = 0; i < 32; ++i) {
    diff |= static_cast<uint8_t>(actual[i] ^ expected32[i]);
  }
  if (diff != 0) {
    g_last_sspi_err = -2002;
    return false;
  }
  return true;
}

bool EncryptAndSendSchannel(SOCKET sock, CtxtHandle* hCtx,
                            const SecPkgContext_StreamSizes& sizes,
                            const char* data, size_t len,
                            std::vector<char>& ioBuf) {
  size_t off = 0;
  while (off < len) {
    int chunk = static_cast<int>(std::min<size_t>(len - off, sizes.cbMaximumMessage));
    std::memcpy(ioBuf.data() + sizes.cbHeader, data + off, chunk);
    SecBuffer sb[4]{};
    sb[0].BufferType = SECBUFFER_STREAM_HEADER;
    sb[0].cbBuffer = sizes.cbHeader;
    sb[0].pvBuffer = ioBuf.data();
    sb[1].BufferType = SECBUFFER_DATA;
    sb[1].cbBuffer = static_cast<unsigned long>(chunk);
    sb[1].pvBuffer = ioBuf.data() + sizes.cbHeader;
    sb[2].BufferType = SECBUFFER_STREAM_TRAILER;
    sb[2].cbBuffer = sizes.cbTrailer;
    sb[2].pvBuffer = ioBuf.data() + sizes.cbHeader + chunk;
    sb[3].BufferType = SECBUFFER_EMPTY;
    SecBufferDesc desc{SECBUFFER_VERSION, 4, sb};
    if (EncryptMessage(hCtx, 0, &desc, 0) != SEC_E_OK) {
      return false;
    }
    int totalOut = static_cast<int>(sb[0].cbBuffer + sb[1].cbBuffer + sb[2].cbBuffer);
    if (!SendAll(sock, ioBuf.data(), totalOut, nullptr, nullptr, nullptr, false)) {
      return false;
    }
    off += static_cast<size_t>(chunk);
  }
  return true;
}

int64_t ParseContentLength(const std::string& hdr) {
  std::string lower = hdr;
  for (char& ch : lower) {
    ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
  }
  size_t pos = lower.find("content-length:");
  if (pos == std::string::npos) return 0;
  pos += 15;
  while (pos < lower.size() && (lower[pos] == ' ' || lower[pos] == '\t')) ++pos;
  int64_t val = 0;
  while (pos < lower.size() && std::isdigit(static_cast<unsigned char>(lower[pos]))) {
    val = val * 10 + (lower[pos] - '0');
    ++pos;
  }
  return val;
}

struct SchannelServerState {
  SOCKET listenSock = INVALID_SOCKET;
  int port = 0;
  int mode = 0;  // 0 = Layout A (full native /nettest), 1 = Layout B (proxy -> 127.0.0.1:backendPort)
  int backendPort = 0;
  std::string sessionSecret;
  HCERTSTORE store = nullptr;
  PCCERT_CONTEXT cert = nullptr;
  CredHandle hCred{};
  bool hasCred = false;
  uint8_t expectedClientSha256[32]{};
  bool checkClientSha = false;
  std::atomic<bool> running{false};
  std::thread acceptThread;
};

void HandleServerClient(SchannelServerState* srv, SOCKET client) {
  int nodelay = 1;
  setsockopt(client, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
  int bufSz = kSocketBufSize;
  setsockopt(client, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));
  setsockopt(client, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));
  DWORD timeoutMs = 60000;
  setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
  setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));

  CtxtHandle hCtx{};
  bool hasCtx = false;
  DWORD ctxReq = ASC_REQ_SEQUENCE_DETECT | ASC_REQ_REPLAY_DETECT |
                 ASC_REQ_CONFIDENTIALITY | ASC_REQ_ALLOCATE_MEMORY |
                 ASC_REQ_STREAM | ASC_REQ_MUTUAL_AUTH;
  DWORD outAttr = 0;
  TimeStamp tsExpiry{};

  std::vector<char> inBuf(256 * 1024);
  int inLen = 0;
  SECURITY_STATUS ss = SEC_E_INCOMPLETE_MESSAGE;

  while (true) {
    if (inLen == 0 || ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (inLen >= static_cast<int>(inBuf.size())) {
        inBuf.resize(inBuf.size() * 2);
      }
      int r = recv(client, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
      if (r <= 0) {
        ss = SEC_E_INTERNAL_ERROR;
        break;
      }
      inLen += r;
    }

    SecBuffer inSegs[2]{};
    inSegs[0].pvBuffer = inBuf.data();
    inSegs[0].cbBuffer = static_cast<unsigned long>(inLen);
    inSegs[0].BufferType = SECBUFFER_TOKEN;
    inSegs[1].BufferType = SECBUFFER_EMPTY;
    SecBufferDesc inDesc{SECBUFFER_VERSION, 2, inSegs};

    SecBuffer outSeg{};
    outSeg.BufferType = SECBUFFER_TOKEN;
    SecBufferDesc outDesc{SECBUFFER_VERSION, 1, &outSeg};

    ss = AcceptSecurityContext(
        &srv->hCred,
        hasCtx ? &hCtx : nullptr,
        &inDesc,
        ctxReq,
        SECURITY_NATIVE_DREP,
        &hCtx,
        &outDesc,
        &outAttr,
        &tsExpiry);
    if (ss == SEC_E_OK || ss == SEC_I_CONTINUE_NEEDED) {
      hasCtx = true;
    }
    if (outSeg.cbBuffer > 0 && outSeg.pvBuffer) {
      bool sent = SendAll(client, static_cast<const char*>(outSeg.pvBuffer),
                          static_cast<int>(outSeg.cbBuffer), nullptr, nullptr, nullptr, false);
      FreeContextBuffer(outSeg.pvBuffer);
      if (!sent) {
        ss = SEC_E_INTERNAL_ERROR;
        break;
      }
    }
    if (ss == SEC_E_INCOMPLETE_MESSAGE) {
      continue;
    }
    if (inSegs[1].BufferType == SECBUFFER_EXTRA && inSegs[1].cbBuffer > 0) {
      int extra = static_cast<int>(inSegs[1].cbBuffer);
      std::memmove(inBuf.data(), inBuf.data() + (inLen - extra), extra);
      inLen = extra;
    } else {
      inLen = 0;
    }
    if (ss == SEC_E_OK || ss != SEC_I_CONTINUE_NEEDED) {
      break;
    }
  }

  if (ss != SEC_E_OK || !hasCtx) {
    g_last_sspi_err = ss;
    g_last_srv_stage = 1;
    std::fprintf(stderr, "[SRV] accept fail ss=0x%lx hasCtx=%d\n", static_cast<unsigned long>(ss), hasCtx ? 1 : 0);
    if (hasCtx) DeleteSecurityContext(&hCtx);
    closesocket(client);
    return;
  }

  if (srv->checkClientSha && !VerifyRemotePeerCertSha256(&hCtx, srv->expectedClientSha256)) {
    g_last_srv_stage = 2;
    std::fprintf(stderr, "[SRV] pin fail err=%ld\n", g_last_sspi_err.load());
    DeleteSecurityContext(&hCtx);
    closesocket(client);
    return;
  }

  SecPkgContext_StreamSizes sizes{};
  if (QueryContextAttributesW(&hCtx, SECPKG_ATTR_STREAM_SIZES, &sizes) != SEC_E_OK) {
    g_last_srv_stage = 3;
    DeleteSecurityContext(&hCtx);
    closesocket(client);
    return;
  }

  // Ensure inBuf is large enough for full TLS records + streaming reads (1 MB)
  if (inBuf.size() < 1048576) {
    inBuf.resize(1048576);
  }

  std::string hdrAcc;
  bool headersDone = false;
  int64_t contentLength = 0;
  int64_t bodyRead = 0;
  LARGE_INTEGER freq{}, tStart{}, tEnd{};
  QueryPerformanceFrequency(&freq);
  SOCKET backendSock = INVALID_SOCKET;

  auto openBackend = [&]() -> bool {
    SOCKET bs = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (bs == INVALID_SOCKET) return false;
    int nd = 1;
    setsockopt(bs, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nd), sizeof(nd));
    setsockopt(bs, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));
    setsockopt(bs, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<u_short>(srv->backendPort));
    inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr);
    if (connect(bs, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
      closesocket(bs);
      return false;
    }
    backendSock = bs;
    return true;
  };

  bool ioError = false;
  bool peerClosed = false;

  while (!ioError && !peerClosed && (!headersDone || bodyRead < contentLength)) {
    // Try decrypting all buffered records first
    while (inLen > 0) {
      SecBuffer db[4]{};
      db[0].BufferType = SECBUFFER_DATA;
      db[0].pvBuffer = inBuf.data();
      db[0].cbBuffer = static_cast<unsigned long>(inLen);
      db[1].BufferType = SECBUFFER_EMPTY;
      db[2].BufferType = SECBUFFER_EMPTY;
      db[3].BufferType = SECBUFFER_EMPTY;
      SecBufferDesc desc{SECBUFFER_VERSION, 4, db};
      SECURITY_STATUS ds = DecryptMessage(&hCtx, &desc, 0, nullptr);
      if (ds == SEC_E_OK) {
        const char* plainPtr = nullptr;
        int plainLen = 0;
        const char* extraPtr = nullptr;
        int extraLen = 0;
        for (int i = 0; i < 4; ++i) {
          if (db[i].BufferType == SECBUFFER_DATA && db[i].cbBuffer > 0) {
            plainPtr = static_cast<const char*>(db[i].pvBuffer);
            plainLen = static_cast<int>(db[i].cbBuffer);
          } else if (db[i].BufferType == SECBUFFER_EXTRA && db[i].cbBuffer > 0) {
            extraPtr = static_cast<const char*>(db[i].pvBuffer);
            extraLen = static_cast<int>(db[i].cbBuffer);
          }
        }
        if (plainLen > 0 && plainPtr) {
          if (!headersDone) {
            hdrAcc.append(plainPtr, static_cast<size_t>(plainLen));
            size_t hdrEndPos = hdrAcc.find("\r\n\r\n");
            if (hdrEndPos != std::string::npos) {
              headersDone = true;
              QueryPerformanceCounter(&tStart);
              std::string hdrOnly = hdrAcc.substr(0, hdrEndPos);
              contentLength = ParseContentLength(hdrOnly);
              std::string leftover = hdrAcc.substr(hdrEndPos + 4);
              bodyRead += static_cast<int64_t>(leftover.size());
              if (srv->mode == 1) {
                if (!openBackend()) {
                  ioError = true;
                  break;
                }
                std::string forwarded = hdrOnly + "\r\nX-SwiftDrop-Local-Auth: " +
                                        srv->sessionSecret + "\r\n\r\n" + leftover;
                if (!SendAll(backendSock, forwarded.data(),
                             static_cast<int>(forwarded.size()), nullptr, nullptr, nullptr, false)) {
                  ioError = true;
                  break;
                }
              }
              hdrAcc.clear();
            }
          } else {
            bodyRead += plainLen;
            if (srv->mode == 1) {
              if (!SendAll(backendSock, plainPtr, plainLen, nullptr, nullptr, nullptr, false)) {
                ioError = true;
                break;
              }
            }
          }
        }
        if (extraLen > 0 && extraPtr) {
          std::memmove(inBuf.data(), extraPtr, static_cast<size_t>(extraLen));
          inLen = extraLen;
        } else {
          inLen = 0;
        }
        if (headersDone && bodyRead >= contentLength) break;
      } else if (ds == SEC_E_INCOMPLETE_MESSAGE) {
        break;
      } else if (ds == SEC_I_RENEGOTIATE) {
        bool shifted = false;
        for (int i = 0; i < 4; ++i) {
          if (db[i].BufferType == SECBUFFER_EXTRA && db[i].cbBuffer > 0) {
            std::memmove(inBuf.data(), db[i].pvBuffer, db[i].cbBuffer);
            inLen = static_cast<int>(db[i].cbBuffer);
            shifted = true;
          }
        }
        if (!shifted) inLen = 0;
        continue;
      } else if (ds == SEC_I_CONTEXT_EXPIRED) {
        g_last_srv_stage = 4;
        peerClosed = true;
        break;
      } else {
        g_last_sspi_err = ds;
        g_last_srv_stage = 5;
        ioError = true;
        break;
      }
    }

    if (ioError || peerClosed || (headersDone && bodyRead >= contentLength)) break;
    if (inLen >= static_cast<int>(inBuf.size())) {
      inBuf.resize(inBuf.size() * 2);
    }
    int r = recv(client, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
    if (r <= 0) break;
    inLen += r;
  }

  std::vector<char> encIoBuf(sizes.cbHeader + sizes.cbMaximumMessage + sizes.cbTrailer);
  if (!ioError && headersDone) {
    if (srv->mode == 0) {
      QueryPerformanceCounter(&tEnd);
      long long ms = std::max<long long>(1LL, ((tEnd.QuadPart - tStart.QuadPart) * 1000LL) / freq.QuadPart);
      SecPkgContext_ConnectionInfo ci{};
      QueryContextAttributesW(&hCtx, SECPKG_ATTR_CONNECTION_INFO, &ci);
      char bodyJson[256]{};
      int bLen = std::snprintf(
          bodyJson, sizeof(bodyJson),
          "{\"bytes\":%lld,\"ms\":%lld,\"layout\":\"A_native\",\"proto\":\"0x%x\",\"alg\":\"0x%x\",\"bits\":%u}",
          static_cast<long long>(bodyRead), ms, ci.dwProtocol, ci.aiCipher, ci.dwCipherStrength);
      char respAll[512]{};
      int rLen = std::snprintf(
          respAll, sizeof(respAll),
          "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s",
          bLen, bodyJson);
      bool okSend = EncryptAndSendSchannel(client, &hCtx, sizes, respAll, static_cast<size_t>(rLen), encIoBuf);
      g_last_srv_stage = okSend ? 99 : 98;
    } else if (srv->mode == 1 && backendSock != INVALID_SOCKET) {
      std::string respAcc;
      char rbuf[8192]{};
      while (true) {
        int r = recv(backendSock, rbuf, sizeof(rbuf), 0);
        if (r <= 0) break;
        respAcc.append(rbuf, static_cast<size_t>(r));
      }
      if (!respAcc.empty()) {
        EncryptAndSendSchannel(client, &hCtx, sizes, respAcc.data(), respAcc.size(), encIoBuf);
      }
    }
  }

  if (backendSock != INVALID_SOCKET) closesocket(backendSock);
  DeleteSecurityContext(&hCtx);
  closesocket(client);
}

}  // namespace

extern "C" __declspec(dllexport) long __cdecl swiftdrop_schannel_last_error() {
  return g_last_sspi_err.load();
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_schannel_last_stage() {
  return g_last_srv_stage.load();
}

extern "C" __declspec(dllexport) long __cdecl swiftdrop_schannel_last_cli_ds() {
  return g_last_cli_ds.load();
}

extern "C" __declspec(dllexport) int __cdecl swiftdrop_schannel_mtls_nettest(
    const char* host,
    int port,
    int64_t totalBytes,
    const uint8_t* clientPfxBytes,
    int clientPfxLen,
    const uint8_t* expectedServerSha256,
    uint32_t* outProtocol,
    uint32_t* outCipherAlg,
    uint32_t* outCipherBits) {
  if (!host || totalBytes <= 0 || !clientPfxBytes || clientPfxLen <= 0 || !expectedServerSha256) {
    return -1;
  }
  EnsureWsaInit();
  if (g_wsa_err != 0) return -2;

  HCERTSTORE store = nullptr;
  PCCERT_CONTEXT clientCert = nullptr;
  CredHandle hCred{};
  TimeStamp tsExpiry{};
  SECURITY_STATUS ss = SEC_E_INTERNAL_ERROR;
  {
    std::lock_guard<std::mutex> lock(g_cred_mutex);
    if (!LoadPfxIdentity(clientPfxBytes, clientPfxLen, L"swiftdrop", &store, &clientCert)) {
      return -3;
    }

    TLS_PARAMETERS tlsParams{};
    tlsParams.grbitDisabledProtocols = static_cast<DWORD>(~SP_PROT_TLS1_3_CLIENT);

    SCH_CREDENTIALS schCred{};
    schCred.dwVersion = SCH_CREDENTIALS_VERSION;
    schCred.cCreds = 1;
    schCred.paCred = &clientCert;
    schCred.dwFlags = SCH_CRED_NO_DEFAULT_CREDS | SCH_CRED_MANUAL_CRED_VALIDATION | SCH_USE_STRONG_CRYPTO;
    schCred.cTlsParameters = 1;
    schCred.pTlsParameters = &tlsParams;

    ss = AcquireCredentialsHandleW(
        nullptr, const_cast<LPWSTR>(UNISP_NAME_W), SECPKG_CRED_OUTBOUND,
        nullptr, &schCred, nullptr, nullptr, &hCred, &tsExpiry);
    if (ss != SEC_E_OK) {
      g_last_sspi_err = ss;
      CertFreeCertificateContext(clientCert);
      CertCloseStore(store, 0);
      return -10;
    }
  }

  char portStr[16]{};
  std::snprintf(portStr, sizeof(portStr), "%d", port);
  addrinfo hints{};
  hints.ai_family = AF_UNSPEC;
  hints.ai_socktype = SOCK_STREAM;
  hints.ai_protocol = IPPROTO_TCP;
  addrinfo* res = nullptr;
  if (getaddrinfo(host, portStr, &hints, &res) != 0 || !res) {
    std::lock_guard<std::mutex> lock(g_cred_mutex);
    FreeCredentialsHandle(&hCred);
    CertFreeCertificateContext(clientCert);
    CertCloseStore(store, 0);
    return -4;
  }

  SOCKET sock = INVALID_SOCKET;
  for (addrinfo* ptr = res; ptr != nullptr; ptr = ptr->ai_next) {
    sock = socket(ptr->ai_family, ptr->ai_socktype, ptr->ai_protocol);
    if (sock == INVALID_SOCKET) continue;
    int nodelay = 1;
    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
    int bufSz = kSocketBufSize;
    setsockopt(sock, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));
    setsockopt(sock, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));
    DWORD timeoutMs = 60000;
    setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
    if (connect(sock, ptr->ai_addr, static_cast<int>(ptr->ai_addrlen)) == 0) break;
    closesocket(sock);
    sock = INVALID_SOCKET;
  }
  freeaddrinfo(res);
  if (sock == INVALID_SOCKET) {
    std::lock_guard<std::mutex> lock(g_cred_mutex);
    FreeCredentialsHandle(&hCred);
    CertFreeCertificateContext(clientCert);
    CertCloseStore(store, 0);
    return -5;
  }

  CtxtHandle hCtx{};
  bool hasCtx = false;
  DWORD ctxFlags = ISC_REQ_SEQUENCE_DETECT | ISC_REQ_REPLAY_DETECT |
                   ISC_REQ_CONFIDENTIALITY | ISC_REQ_ALLOCATE_MEMORY |
                   ISC_REQ_STREAM | ISC_REQ_MANUAL_CRED_VALIDATION;
  DWORD outFlags = 0;
  std::vector<char> inBuf(128 * 1024);
  int inLen = 0;

  SecBuffer outSecBuf{};
  outSecBuf.BufferType = SECBUFFER_TOKEN;
  SecBufferDesc outDesc{SECBUFFER_VERSION, 1, &outSecBuf};
  ss = InitializeSecurityContextW(
      &hCred, nullptr, nullptr, ctxFlags, 0, 0, nullptr, 0,
      &hCtx, &outDesc, &outFlags, &tsExpiry);
  if (ss != SEC_I_CONTINUE_NEEDED && ss != SEC_E_OK) {
    g_last_sspi_err = ss;
    FreeCredentialsHandle(&hCred);
    closesocket(sock);
    CertFreeCertificateContext(clientCert);
    CertCloseStore(store, 0);
    return -11;
  }
  hasCtx = true;
  if (outSecBuf.cbBuffer > 0 && outSecBuf.pvBuffer) {
    bool ok = SendAll(sock, static_cast<const char*>(outSecBuf.pvBuffer),
                      static_cast<int>(outSecBuf.cbBuffer), nullptr, nullptr, nullptr, false);
    FreeContextBuffer(outSecBuf.pvBuffer);
    if (!ok) {
      DeleteSecurityContext(&hCtx);
      FreeCredentialsHandle(&hCred);
      closesocket(sock);
      CertFreeCertificateContext(clientCert);
      CertCloseStore(store, 0);
      return -12;
    }
  }

  while (ss == SEC_I_CONTINUE_NEEDED || ss == SEC_E_INCOMPLETE_MESSAGE) {
    if (inLen == 0 || ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (inLen >= static_cast<int>(inBuf.size())) inBuf.resize(inBuf.size() * 2);
      int r = recv(sock, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
      if (r <= 0) {
        ss = SEC_E_INTERNAL_ERROR;
        break;
      }
      inLen += r;
    }
    SecBuffer inSegs[2]{};
    inSegs[0].pvBuffer = inBuf.data();
    inSegs[0].cbBuffer = static_cast<unsigned long>(inLen);
    inSegs[0].BufferType = SECBUFFER_TOKEN;
    inSegs[1].BufferType = SECBUFFER_EMPTY;
    SecBufferDesc inDesc{SECBUFFER_VERSION, 2, inSegs};
    SecBuffer outSeg{};
    outSeg.BufferType = SECBUFFER_TOKEN;
    SecBufferDesc oDesc{SECBUFFER_VERSION, 1, &outSeg};

    ss = InitializeSecurityContextW(
        &hCred, &hCtx, nullptr, ctxFlags, 0, 0, &inDesc, 0,
        &hCtx, &oDesc, &outFlags, &tsExpiry);
    if (ss == SEC_E_OK || ss == SEC_I_CONTINUE_NEEDED) {
      if (outSeg.cbBuffer > 0 && outSeg.pvBuffer) {
        bool ok = SendAll(sock, static_cast<const char*>(outSeg.pvBuffer),
                          static_cast<int>(outSeg.cbBuffer), nullptr, nullptr, nullptr, false);
        FreeContextBuffer(outSeg.pvBuffer);
        if (!ok) {
          ss = SEC_E_INTERNAL_ERROR;
          break;
        }
      }
      if (inSegs[1].BufferType == SECBUFFER_EXTRA && inSegs[1].cbBuffer > 0) {
        int extra = static_cast<int>(inSegs[1].cbBuffer);
        std::memmove(inBuf.data(), inBuf.data() + (inLen - extra), extra);
        inLen = extra;
      } else {
        inLen = 0;
      }
    } else if (ss == SEC_E_INCOMPLETE_MESSAGE) {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      continue;
    } else {
      if (outSeg.pvBuffer) FreeContextBuffer(outSeg.pvBuffer);
      break;
    }
  }

  int rc = 0;
  if (ss != SEC_E_OK) {
    g_last_sspi_err = ss;
    rc = -13;
  } else if (!VerifyRemotePeerCertSha256(&hCtx, expectedServerSha256)) {
    rc = -20;
  } else {
    SecPkgContext_StreamSizes sizes{};
    if (QueryContextAttributesW(&hCtx, SECPKG_ATTR_STREAM_SIZES, &sizes) != SEC_E_OK) {
      rc = -14;
    } else {
      SecPkgContext_ConnectionInfo connInfo{};
      if (QueryContextAttributesW(&hCtx, SECPKG_ATTR_CONNECTION_INFO, &connInfo) == SEC_E_OK) {
        if (outProtocol) *outProtocol = connInfo.dwProtocol;
        if (outCipherAlg) *outCipherAlg = connInfo.aiCipher;
        if (outCipherBits) *outCipherBits = connInfo.dwCipherStrength;
      }
      std::vector<char> ioBuf(sizes.cbHeader + sizes.cbMaximumMessage + sizes.cbTrailer);
      char hdr[512]{};
      int hdrLen = std::snprintf(
          hdr, sizeof(hdr),
          "POST /nettest HTTP/1.1\r\nHost: %s:%d\r\nContent-Type: application/octet-stream\r\nContent-Length: %lld\r\nConnection: close\r\n\r\n",
          host, port, static_cast<long long>(totalBytes));
      if (!EncryptAndSendSchannel(sock, &hCtx, sizes, hdr, static_cast<size_t>(hdrLen), ioBuf)) {
        rc = -15;
      } else {
        std::vector<char> payload(sizes.cbMaximumMessage, 'A');
        int64_t rem = totalBytes;
        while (rem > 0) {
          int chunk = static_cast<int>(std::min<int64_t>(rem, static_cast<int64_t>(sizes.cbMaximumMessage)));
          if (!EncryptAndSendSchannel(sock, &hCtx, sizes, payload.data(), static_cast<size_t>(chunk), ioBuf)) {
            rc = -16;
            break;
          }
          rem -= chunk;
        }
      }
      if (rc == 0) {
        bool gotResp = false;
        for (int iter = 0; iter < 32 && !gotResp; ++iter) {
          if (inLen == 0) {
            int r = recv(sock, inBuf.data(), static_cast<int>(inBuf.size()), 0);
            if (r <= 0) break;
            inLen = r;
          }
          SecBuffer db[4]{};
          db[0].BufferType = SECBUFFER_DATA;
          db[0].pvBuffer = inBuf.data();
          db[0].cbBuffer = static_cast<unsigned long>(inLen);
          db[1].BufferType = SECBUFFER_EMPTY;
          db[2].BufferType = SECBUFFER_EMPTY;
          db[3].BufferType = SECBUFFER_EMPTY;
          SecBufferDesc desc{SECBUFFER_VERSION, 4, db};
          SECURITY_STATUS ds = DecryptMessage(&hCtx, &desc, 0, nullptr);
          g_last_cli_ds = ds;
          if (ds == SEC_E_OK) {
            for (int i = 0; i < 4; ++i) {
              if (db[i].BufferType == SECBUFFER_DATA && db[i].cbBuffer > 0) {
                std::string respStr(static_cast<const char*>(db[i].pvBuffer), db[i].cbBuffer);
                if (respStr.find("200") != std::string::npos) {
                  gotResp = true;
                }
              }
            }
            if (!gotResp) {
              bool shifted = false;
              for (int i = 0; i < 4; ++i) {
                if (db[i].BufferType == SECBUFFER_EXTRA && db[i].cbBuffer > 0) {
                  std::memmove(inBuf.data(), db[i].pvBuffer, db[i].cbBuffer);
                  inLen = static_cast<int>(db[i].cbBuffer);
                  shifted = true;
                }
              }
              if (!shifted) inLen = 0;
            }
          } else if (ds == SEC_I_RENEGOTIATE) {
            // Pass SECBUFFER_EXTRA (if any) back to InitializeSecurityContextW to finish post-handshake step
            std::vector<char> extraCopy;
            for (int i = 0; i < 4; ++i) {
              if (db[i].BufferType == SECBUFFER_EXTRA && db[i].cbBuffer > 0) {
                extraCopy.assign(static_cast<const char*>(db[i].pvBuffer),
                                 static_cast<const char*>(db[i].pvBuffer) + db[i].cbBuffer);
              }
            }
            inLen = 0;
            SecBuffer rIn[2]{};
            rIn[0].BufferType = SECBUFFER_TOKEN;
            rIn[0].pvBuffer = extraCopy.empty() ? nullptr : extraCopy.data();
            rIn[0].cbBuffer = static_cast<unsigned long>(extraCopy.size());
            rIn[1].BufferType = SECBUFFER_EMPTY;
            SecBufferDesc rInDesc{SECBUFFER_VERSION, 2, rIn};
            SecBuffer rOut{};
            rOut.BufferType = SECBUFFER_TOKEN;
            SecBufferDesc rOutDesc{SECBUFFER_VERSION, 1, &rOut};
            DWORD rFlags = 0;
            TimeStamp rTs{};
            SECURITY_STATUS rs = InitializeSecurityContextW(
                &hCred, &hCtx, nullptr, ctxFlags, 0, 0,
                extraCopy.empty() ? nullptr : &rInDesc, 0,
                &hCtx, &rOutDesc, &rFlags, &rTs);
            if (rOut.cbBuffer > 0 && rOut.pvBuffer) {
              SendAll(sock, static_cast<const char*>(rOut.pvBuffer),
                      static_cast<int>(rOut.cbBuffer), nullptr, nullptr, nullptr, false);
              FreeContextBuffer(rOut.pvBuffer);
            }
            if (rs == SEC_E_OK && rIn[1].BufferType == SECBUFFER_EXTRA && rIn[1].cbBuffer > 0) {
              std::memmove(inBuf.data(), rIn[1].pvBuffer, rIn[1].cbBuffer);
              inLen = static_cast<int>(rIn[1].cbBuffer);
            } else if (rs == SEC_I_CONTINUE_NEEDED || rs == SEC_E_INCOMPLETE_MESSAGE) {
              // Complete post-handshake exchange if needed
              ss = rs;
              while (ss == SEC_I_CONTINUE_NEEDED || ss == SEC_E_INCOMPLETE_MESSAGE) {
                if (inLen == 0 || ss == SEC_E_INCOMPLETE_MESSAGE) {
                  int r = recv(sock, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
                  if (r <= 0) break;
                  inLen += r;
                }
                SecBuffer sIn[2]{};
                sIn[0].pvBuffer = inBuf.data();
                sIn[0].cbBuffer = static_cast<unsigned long>(inLen);
                sIn[0].BufferType = SECBUFFER_TOKEN;
                sIn[1].BufferType = SECBUFFER_EMPTY;
                SecBufferDesc sInDesc{SECBUFFER_VERSION, 2, sIn};
                SecBuffer sOut{}; sOut.BufferType = SECBUFFER_TOKEN;
                SecBufferDesc sOutDesc{SECBUFFER_VERSION, 1, &sOut};
                ss = InitializeSecurityContextW(&hCred, &hCtx, nullptr, ctxFlags, 0, 0, &sInDesc, 0, &hCtx, &sOutDesc, &rFlags, &rTs);
                if (sOut.cbBuffer > 0 && sOut.pvBuffer) {
                  SendAll(sock, static_cast<const char*>(sOut.pvBuffer), static_cast<int>(sOut.cbBuffer), nullptr, nullptr, nullptr, false);
                  FreeContextBuffer(sOut.pvBuffer);
                }
                if (sIn[1].BufferType == SECBUFFER_EXTRA && sIn[1].cbBuffer > 0) {
                  int ex = static_cast<int>(sIn[1].cbBuffer);
                  std::memmove(inBuf.data(), inBuf.data() + (inLen - ex), ex);
                  inLen = ex;
                } else if (ss != SEC_E_INCOMPLETE_MESSAGE) {
                  inLen = 0;
                }
              }
            }
          } else if (ds == SEC_E_INCOMPLETE_MESSAGE) {
            int r = recv(sock, inBuf.data() + inLen, static_cast<int>(inBuf.size()) - inLen, 0);
            if (r <= 0) break;
            inLen += r;
          } else {
            break;
          }
        }
        if (!gotResp) rc = -18;
      }
    }
  }

  if (hasCtx) DeleteSecurityContext(&hCtx);
  closesocket(sock);
  {
    std::lock_guard<std::mutex> lock(g_cred_mutex);
    FreeCredentialsHandle(&hCred);
    CertFreeCertificateContext(clientCert);
    CertCloseStore(store, 0);
  }
  return rc;
}

extern "C" __declspec(dllexport) int64_t __cdecl swiftdrop_schannel_server_start(
    const uint8_t* pfxBytes,
    int pfxLen,
    const uint8_t* expectedClientSha256,
    int requestedPort,
    int mode,
    int backendPort,
    const char* sessionSecret,
    int* outBoundPort) {
  EnsureWsaInit();
  if (g_wsa_err != 0 || !pfxBytes || pfxLen <= 0) return 0;

  auto* srv = new SchannelServerState();
  srv->mode = mode;
  srv->backendPort = backendPort;
  if (sessionSecret) srv->sessionSecret = sessionSecret;
  if (expectedClientSha256) {
    std::memcpy(srv->expectedClientSha256, expectedClientSha256, 32);
    srv->checkClientSha = true;
  }

  if (!LoadPfxIdentity(pfxBytes, pfxLen, L"swiftdrop", &srv->store, &srv->cert)) {
    delete srv;
    return 0;
  }

  TLS_PARAMETERS tlsParams{};
  tlsParams.grbitDisabledProtocols = static_cast<DWORD>(~SP_PROT_TLS1_3_SERVER);

  SCH_CREDENTIALS schCred{};
  schCred.dwVersion = SCH_CREDENTIALS_VERSION;
  schCred.cCreds = 1;
  schCred.paCred = &srv->cert;
  schCred.hRootStore = nullptr;
  schCred.dwFlags = SCH_CRED_NO_DEFAULT_CREDS | SCH_CRED_MANUAL_CRED_VALIDATION |
                    SCH_USE_STRONG_CRYPTO | SCH_CRED_NO_SYSTEM_MAPPER;
  schCred.cTlsParameters = 1;
  schCred.pTlsParameters = &tlsParams;

  TimeStamp tsExpiry{};
  SECURITY_STATUS ss = AcquireCredentialsHandleW(
      nullptr, const_cast<LPWSTR>(UNISP_NAME_W), SECPKG_CRED_INBOUND,
      nullptr, &schCred, nullptr, nullptr, &srv->hCred, &tsExpiry);
  if (ss != SEC_E_OK) {
    g_last_sspi_err = ss;
    CertFreeCertificateContext(srv->cert);
    CertCloseStore(srv->store, 0);
    delete srv;
    return 0;
  }
  srv->hasCred = true;

  SOCKET ls = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (ls == INVALID_SOCKET) {
    FreeCredentialsHandle(&srv->hCred);
    CertFreeCertificateContext(srv->cert);
    CertCloseStore(srv->store, 0);
    delete srv;
    return 0;
  }
  int reuse = 1;
  setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));
  int bufSz = kSocketBufSize;
  setsockopt(ls, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&bufSz), sizeof(bufSz));

  sockaddr_in addr{};
  addr.sin_family = AF_INET;
  addr.sin_addr.s_addr = INADDR_ANY;
  addr.sin_port = htons(static_cast<u_short>(requestedPort > 0 ? requestedPort : 0));
  if (bind(ls, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || listen(ls, 64) != 0) {
    closesocket(ls);
    FreeCredentialsHandle(&srv->hCred);
    CertFreeCertificateContext(srv->cert);
    CertCloseStore(srv->store, 0);
    delete srv;
    return 0;
  }
  int namelen = sizeof(addr);
  getsockname(ls, reinterpret_cast<sockaddr*>(&addr), &namelen);
  srv->listenSock = ls;
  srv->port = ntohs(addr.sin_port);
  if (outBoundPort) *outBoundPort = srv->port;

  srv->running = true;
  srv->acceptThread = std::thread([srv]() {
    while (srv->running) {
      SOCKET c = accept(srv->listenSock, nullptr, nullptr);
      if (c == INVALID_SOCKET) break;
      std::thread(HandleServerClient, srv, c).detach();
    }
  });
  return reinterpret_cast<int64_t>(srv);
}

extern "C" __declspec(dllexport) void __cdecl swiftdrop_schannel_server_stop(int64_t handle) {
  if (!handle) return;
  auto* srv = reinterpret_cast<SchannelServerState*>(handle);
  srv->running = false;
  if (srv->listenSock != INVALID_SOCKET) {
    closesocket(srv->listenSock);
    srv->listenSock = INVALID_SOCKET;
  }
  if (srv->acceptThread.joinable()) {
    srv->acceptThread.join();
  }
  if (srv->hasCred) FreeCredentialsHandle(&srv->hCred);
  if (srv->cert) CertFreeCertificateContext(srv->cert);
  if (srv->store) CertCloseStore(srv->store, 0);
  delete srv;
}
