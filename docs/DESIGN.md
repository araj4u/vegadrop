# SwiftDrop Mutual TLS 1.3 & Upload Hardening Design (Phase 2)

> **Status:** Draft for User Approval (Phase 2). No Phase 3 implementation starts until approved.  
> **Scope:** `FileTransfer-tls` only (`feature/tls` branch). Original `FileTransfer` remains untouched.  
> **Approved Receiver Architecture:** **Layout A** (full native `swiftdrop_net.dll` Schannel TLS 1.3 receiver on Windows; `SSLEngine` TLS 1.3 receiver/sender on Android, `minSdk = 29`).

---

## 1. Goals & Non-Goals

### Goals
- Encrypt and mutually authenticate **all** transfer and control traffic (`/upload`, `/role`, `/pause`, `/cancel`, `/nettest`, `/transfer/offer`) across **Wi-Fi**, **USB/ADB (`127.0.0.1`)**, and **Fusion** (Wi-Fi + USB).
- Enforce **TLS 1.3 only** with **pinned SHA-256 leaf certificates** (no CA chain trust, no hostname verification, no silent downgrade).
- Preserve throughput within **3%** of the unencrypted baseline using keep-alive mTLS sockets and native **Layout A** on Windows.
- Harden `/upload` against path traversal, reserved filenames, offset/size spoofing, disk exhaustion, `X-Transfer-Id` hijacking, and connection floods.

### Non-Goals
- No custom cryptography or handshakes.
- No release signing/packaging changes (dev build only).
- No plaintext or TLS < 1.2 fallback when `tlsEnabled = true` and `allowUnencryptedLegacy = false`.

---

## 2. Libraries & Platform APIs (Zero New Third-Party Dependencies)

| Platform | Component | API / Library Used | Purpose |
| :--- | :--- | :--- | :--- |
| **Android** (`minSdk = 29`) | Keypair & Storage | `AndroidKeyStore` (`KeyGenParameterSpec`, `EC` `secp256r1`, `PURPOSE_SIGN`, `DIGEST_SHA256`) | Hardware/keystore-backed ECDSA P-256 private key (never leaves device) |
| **Android** | Self-Signed X.509 | `java.security.Signature` (`SHA256withECDSA`) + minimal ASN.1 DER X.509 v3 encoder | Generate self-signed X.509 v3 leaf cert without adding BouncyCastle |
| **Android** | TLS 1.3 Engine | `javax.net.ssl.SSLEngine` / `SSLContext("TLSv1.3")` + `SocketChannel` | Non-blocking / direct-buffer mTLS 1.3 server & client |
| **Android** | Fingerprints & SAS | `java.security.MessageDigest("SHA-256")` | Leaf cert SHA-256 fingerprint & pairing verification code |
| **Windows** (Win 11 22000+) | Keypair & Storage | Windows CNG (`NCrypt` / `BCrypt`) + `CertCreateSelfSignCertificate` + DPAPI (`CryptProtectData` / `CryptUnprotectData` in `Crypt32.lib`) | ECDSA P-256 keypair + self-signed cert sealed at rest with user DPAPI |
| **Windows** | TLS 1.3 Engine | Schannel (`Secur32.lib`, `SCH_CREDENTIALS`, `SP_PROT_TLS1_3_SERVER` / `_CLIENT`, `ASC_REQ_MUTUAL_AUTH`) | Native Layout A mTLS 1.3 server & sender in `swiftdrop_net.dll` |
| **Windows** | Cert Pinning | `CertGetCertificateContextProperty` / `SECPKG_ATTR_REMOTE_CERT_CONTEXT` + `BCryptHash` (`BCRYPT_SHA256_ALGORITHM`) | Extract peer leaf cert DER & verify SHA-256 fingerprint |

---

## 3. Device Identity & Key Storage

1. **First-Launch Provisioning:**
   - **Android:** Generate an ECDSA P-256 (`secp256r1`) keypair inside `AndroidKeyStore` under alias `swiftdrop_device_identity_v1`. Sign a self-signed X.509 v3 certificate (validity 10 years, `CN=SwiftDrop-<shortId>`) using `Signature.getInstance("SHA256withECDSA")` and save the DER certificate to `context.filesDir/swiftdrop_cert.der`. The private key never leaves `AndroidKeyStore`.
   - **Windows:** Generate an ECDSA P-256 keypair and self-signed X.509 v3 certificate via `CertCreateSelfSignCertificate` (CNG key provider), export to an in-memory PKCS#12 blob protected by a random per-install password, and seal it with DPAPI (`CryptProtectData`, `CRYPTPROTECT_UI_FORBIDDEN`) to `%APPDATA%\SwiftDrop\identity.dpapi`. At runtime, `swiftdrop_net.dll` unseals it in memory into a temporary `HCERTSTORE` (`CERT_STORE_PROV_MEMORY`) and wipes the unsealed buffer immediately (`SecureZeroMemory`).
2. **Fingerprint:**
   - `certSha256 = lowercase hex(SHA-256(X509_DER_bytes))` (64 hex characters).
3. **Never Logged:** Private keys, DPAPI blobs, and unsealed PKCS#12 buffers are never logged or exported.

---

## 4. Mutual TLS 1.3 & Transport Architecture (Layout A)

### 4.1 Port Layout (Wi-Fi & USB/ADB)
To keep `/info` unauthenticated while ensuring **zero plaintext or unauthenticated access** to any control/transfer endpoint:

- **Discovery / Info Port (`infoPort`):**
  - Wi-Fi: existing ephemeral `wifiPort` (advertised via mDNS & UDP beacon).
  - USB/ADB: `127.0.0.1:53317` (Android) / `127.0.0.1:53318` (Windows).
  - **When `tlsEnabled = true` and `allowUnencryptedLegacy = false`:** `infoPort` serves **ONLY `GET /info`**. Every other path (`/upload`, `/role`, `/pause`, `/cancel`, `/nettest`, `/pair/*`) returns `426 Upgrade Required` and closes the socket.
  - `/info` exposes **only** non-sensitive metadata:
    ```json
    {
      "id": "<deviceId>",
      "name": "<deviceName>",
      "platform": "android|windows",
      "protocolVersion": 2,
      "tlsEnabled": true,
      "tlsPort": 54321,
      "adbTlsPort": 53327,
      "allowLegacy": false
    }
    ```
- **Mutual TLS 1.3 Port (`tlsPort` / `adbTlsPort`):**
  - Wi-Fi: ephemeral `tlsPort` bound to `0.0.0.0`.
  - USB/ADB: `127.0.0.1:53327` (Android, `adb forward tcp:53327 tcp:53327`) and `127.0.0.1:53328` (Windows, `adb reverse tcp:53328 tcp:53328`).
  - **Strict TLS 1.3 mTLS:**
    - Android `SSLEngine`: `enabledProtocols = ["TLSv1.3"]`, `needClientAuth = true`, cipher preference `TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`, `TLS_CHACHA20_POLY1305_SHA256`.
    - Windows Schannel (`swiftdrop_net.dll`): `SCH_CREDENTIALS` with `grbitEnabledProtocols = SP_PROT_TLS1_3_SERVER` (server) / `SP_PROT_TLS1_3_CLIENT` (client), `ASC_REQ_MUTUAL_AUTH`, `ISC_REQ_MANUAL_CRED_VALIDATION`.
  - Any plaintext HTTP request or TLS < 1.3 ClientHello on `tlsPort` / `adbTlsPort` fails the handshake and drops the connection.

### 4.2 Certificate Pinning & Access Control
1. After the TLS 1.3 handshake completes, both client and server extract the peer's leaf X.509 certificate and compute its `SHA-256` fingerprint (`peerFp`).
2. **If `peerFp` is missing (no client cert):** immediately abort and close socket.
3. **If `peerFp` is in the local Pinned Peers Store:**
   - Check if `deviceId` (from pairing) matches; if a known `deviceId` presents a **different** fingerprint, **block immediately** and trigger a **Certificate Changed Security Warning** (never auto-trust).
   - Grant access to all authenticated endpoints: `/upload`, `/role`, `/pause`, `/cancel`, `/nettest`, `/transfer/offer`.
4. **If `peerFp` is NOT pinned:**
   - Connection is marked `UNPAIRED`.
   - **ONLY** `/pair/start`, `/pair/confirm`, and `/pair/status` are reachable.
   - Any request to `/upload`, `/role`, `/pause`, `/cancel`, `/nettest`, `/transfer/offer` returns `403 Forbidden` and closes the socket. This also blocks any other local app on `127.0.0.1` from hitting USB/ADB ports.

---

## 5. Pairing & Verification Flow

1. **Short Authentication String (SAS):**
   - Given the two leaf certificate fingerprints `fpA` and `fpB` (sorted lexicographically so both sides compute the identical input):
     `sasHash = SHA-256("SwiftDrop-Pair-v1:" + min(fpA, fpB) + ":" + max(fpA, fpB))`
   - Display a **6-digit code** (`uint32(sasHash[0..3]) % 1_000_000`, zero-padded `XXX-XXX`) on **both** devices (plus an optional QR code encoding `{id, certSha256, sas}`).
2. **Two-Sided Confirmation:**
   - Initiator sends `POST /pair/start` (over mTLS with `peerFp`) with `{deviceId, deviceName}`.
   - Both Android and Windows display the **same** `XXX-XXX` code and ask the user: *"Does this code match the other device?"* with **Confirm** / **Cancel**.
   - A plain "Accept" without showing/matching the code is not used.
   - Only after **both** sides confirm (`POST /pair/confirm`) is `{deviceId, deviceName, certSha256, pairedAt, autoAccept: false}` persisted to the Pinned Peers Store.
3. **Unpair & Key-Change Protection:**
   - Users can **Unpair** any device from the UI (removes its pinned fingerprint immediately and closes active sessions).
   - If a previously paired `deviceId` connects or is discovered with a **changed** `certSha256`, the UI displays a high-visibility warning and blocks transfers until the user explicitly unpairs and re-pairs.

---

## 6. Transfer Approval (Accept / Decline) & Legacy Mode

1. **Per-Transfer Accept/Decline:**
   - Before streaming chunks to `/upload`, the sender calls `POST /transfer/offer` (authenticated mTLS) with `{transferId, fileCount, totalBytes, files: [{name, size}]}`.
   - If the paired peer has `autoAccept == true`, the receiver immediately returns `{accepted: true, sessionToken}`.
   - Otherwise (`autoAccept == false`, default), the receiver prompts the user with **Accept** / **Decline** (plus a checkbox/toggle *"Always auto-accept from this device"*). Declining returns `{accepted: false}` and rejects subsequent `/upload` for that `transferId`.
2. **Legacy Mode Gate (`Allow unencrypted (legacy)`):**
   - Settings UI has two clear toggles:
     - `tlsEnabled` (**Encrypt transfers with TLS 1.3**, default `ON` once Phase 3 ships; currently `OFF` during spike).
     - `allowUnencryptedLegacy` (**Allow unencrypted (legacy)**, default `OFF`, clearly labeled as insecure).
   - When `tlsEnabled = true` and `allowUnencryptedLegacy = false`: plaintext transfers and TLS < 1.2 (in fact < 1.3) are strictly refused.

---

## 7. `/upload` Security Hardening (Android & Windows)

1. **`X-File-Name` Sanitization:**
   - URL-decode once; reject if empty, `.` or `..`, or contains NUL (`\0`) or control characters (`< 0x20`).
   - Strip any directory components (`/` and `\`) — sender never chooses the destination folder.
   - Reject `..` segments anywhere in the raw or decoded header.
   - Reject Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9`, `LPT1`–`LPT9`, case-insensitive, both bare and before `.` such as `CON.txt`).
   - Trim trailing dots/spaces on Windows; enforce max filename length (`<= 255` UTF-8 bytes).
2. **Offset & Size Validation:**
   - Parse `X-Chunk-Offset` (`>= 0`), `X-File-Size` (`>= 0`), and `X-Total-Size` (`>= 0`).
   - Reject (`400 Bad Request`) if `X-Chunk-Offset + X-File-Size > X-Total-Size` (using overflow-safe 64-bit arithmetic) or if `Content-Length != X-File-Size`.
3. **Free Disk Space Check:**
   - Before creating/preallocating the destination file, check available space (`StatFs.availableBytes` on Android; `GetDiskFreeSpaceExW` on Windows). Reject with `507 Insufficient Storage` if `freeBytes < X-Total-Size + 16 MiB`.
4. **`X-Transfer-Id` Binding:**
   - Bind each `X-Transfer-Id` to `{peerFp, sanitizedFileName, totalSize, accepted}`.
   - Reject (`409 Conflict` / `403 Forbidden`) if another `peerFp` attempts to write to that `X-Transfer-Id`, or if `X-File-Name` or `X-Total-Size` differs from the accepted offer.
5. **Rate Limiting Failed Connections:**
   - Track failed TLS handshakes, unpinned-cert rejections on non-pairing endpoints, and malformed/auth-failed requests per source IP.
   - After 10 failures within 30s, apply temporary backoff/drop (e.g., 30s cooldown) for that IP.

---

## 8. Performance Plan (Within 3% of Baseline)

- **Keep-Alive mTLS Sockets:** Each parallel stream (6 on Wi-Fi, 1 on USB, 6+1 on Fusion) performs **one** TLS 1.3 handshake at transfer start and reuses the socket with `HTTP/1.1` `Connection: keep-alive` across all chunks.
- **Native Layout A on Windows (`swiftdrop_net.dll`):**
  - Receiver runs C++ worker threads directly on Winsock2 + Schannel `DecryptMessage`, writing decrypted payload directly to preallocated `HANDLE` via `WriteFile` (no Dart `shelf` or `127.0.0.1` hop).
  - Control/pairing requests (`/role`, `/pause`, `/cancel`, `/pair/*`, `/transfer/offer`) are parsed in `swiftdrop_net.dll` and forwarded to Dart UI state via a lightweight native-to-Dart FFI callback/polling queue.
- **Android `SSLEngine` Direct Buffers:**
  - Reuse pooled `ByteBuffer.allocateDirect(...)` network and application buffers per stream worker; pipe decrypted chunks directly into `FileChannel` / `ParcelFileDescriptor` on IO threads.
- **No Unnecessary Copies or UI-Thread Crypto:** All encryption/decryption and SHA-256 hashing run on background IO threads. Session resumption is deferred unless Phase 5 profiling shows handshake overhead > 1%.

---

## 9. Planned File Changes (Phase 3 Preview)

- **Android (`android_kotlin/`):**
  - `crypto/DeviceIdentityManager.kt` (new): `AndroidKeyStore` ECDSA P-256 + ASN.1 DER self-signed X.509 + pinned peers store + SAS calculation.
  - `server/TlsTransferServer.kt` (new, replacing throwaway `TlsSpikeServer.kt`): mTLS 1.3 `SSLEngine` server for `/upload`, `/role`, `/pause`, `/cancel`, `/nettest`, `/pair/*`, `/transfer/offer` + upload hardening.
  - `server/HttpTransferServer.kt`: keep `/info` + legacy gate (`426 Upgrade Required` when `tlsEnabled && !allowUnencryptedLegacy`).
  - `transfer/FileSender.kt`: persistent keep-alive mTLS 1.3 `SSLEngine` client + cert pinning + `/transfer/offer`.
  - `discovery/DualDiscoveryManager.kt`: parse `tlsPort`/`adbTlsPort`, manage `53327`/`53328` ADB forwards.
  - `ui/SwiftDropScreen.kt` & `MainActivity.kt`: Pairing SAS dialog, key-change warning, Accept/Decline transfer prompt + auto-accept toggle, `tlsEnabled` & `Allow unencrypted (legacy)` settings.
- **Windows (`windows_flutter/`):**
  - `windows/native/swiftdrop_net.cpp`: CNG + DPAPI identity store, Layout A mTLS 1.3 server (`/upload`, `/nettest`, `/pair/*`, `/role`, `/pause`, `/cancel`, `/transfer/offer`), keep-alive mTLS 1.3 sender, upload hardening, rate limiter.
  - `lib/services/http_transfer_server.dart`, `lib/services/file_sender.dart`, `lib/services/dual_discovery_manager.dart`: FFI bindings to `swiftdrop_net.dll`, `/info`-only legacy gate, ADB `53327`/`53328` tunnel setup, pinned peers store.
  - `lib/ui/swift_drop_home.dart`: Pairing SAS dialog, unpair/key-change warning, Accept/Decline transfer dialog + auto-accept toggle, `tlsEnabled` & `Allow unencrypted (legacy)` settings.
