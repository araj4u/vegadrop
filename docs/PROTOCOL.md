# QuickDrop High-Speed File Transfer Protocol Specification (v1.0)

## 1. Overview & Principles

QuickDrop is an AirDrop-style protocol designed for peer-to-peer, high-throughput file transfers between Android and Windows devices over direct wireless links (Wi-Fi Direct / Hotspot / LAN).

### Core Design Rules
1. **Zero Out-of-Band Dependency**: No internet, no DNS server, no external broker.
2. **Separation of Planes**:
   - **Discovery Plane**: BLE (Bluetooth Low Energy) & mDNS for advertising presence.
   - **Control Plane**: Single encrypted TCP socket for handshake, key exchange, authorization, and metadata exchange.
   - **Data Plane**: 1 to 4 parallel raw TCP sockets streaming chunked, encrypted file segments directly to/from disk.
3. **Hardware-Accelerated Security**: Ephemeral X25519 ECDH + HKDF-SHA256 key derivation + AES-256-GCM authenticated chunk streaming.
4. **Streamlined Throughput**:
   - Default chunk size: **512 KB** (or **1 MB** on 5 GHz links).
   - Zero copy via memory-mapped file slices and socket DMA where available.
   - Sockets run with `TCP_NODELAY = true` and tuned socket buffers (1 MB - 2 MB send/receive buffers).

---

## 2. Discovery Plane

### 2.1 BLE Advertising Format (Primary Zero-Config Discovery)
Devices advertise using Bluetooth 4.2+ Low Energy advertising packets.

#### Primary Advertisement Packet (Max 31 bytes)
| Offset | Length | Field | Description / Value |
|:---|:---|:---|:---|
| 0 | 3 bytes | Flags | `0x02, 0x01, 0x06` (LE General Discoverable + BR/EDR Not Supported) |
| 3 | 4 bytes | Service UUID16 | `0x03, 0x03, 0x70, 0xFD` (Standardized custom 16-bit UUID `0xFD70`) |
| 7 | 18 bytes | Service Data | Encapsulated discovery beacon: |
| - | 1 byte | Protocol Version | `0x01` |
| - | 6 bytes | Device ID | Truncated unique hardware hash (6 bytes) |
| - | 1 byte | Device Type | `0x01` = Windows PC, `0x02` = Android Phone |
| - | 1 byte | Visibility / State | `0x00` = Off, `0x01` = Paired Only, `0x02` = Everyone |
| - | 2 bytes | Control Port | Little-endian port (Default: `52400` -> `0xCC, 0x50`) |
| - | 7 bytes | Reserved | Capability flags (5GHz support, Wi-Fi Direct GO ready) |

#### Scan Response Packet (Max 31 bytes)
| Offset | Length | Field | Description / Value |
|:---|:---|:---|:---|
| 0 | 1 byte | Length | Variable (Length of UTF-8 name + 1) |
| 1 | 1 byte | Type | `0x09` (Complete Local Name) |
| 2 | N bytes | Device Name | UTF-8 Device Name (e.g., "Alok's Legion", "Pixel 8 Pro") |

### 2.2 mDNS LAN Fallback Format
When both devices share an existing Wi-Fi network, mDNS service is registered:
- **Service Type**: `_quickdrop._tcp.local.`
- **Port**: `52400`
- **TXT Records**:
  - `v=1`
  - `dev_id=<hex_device_id>`
  - `dev_name=<utf8_name>`
  - `platform=win|android`

---

## 3. Wire Protocol (Frame Structure)

All frames sent over Control and Data TCP sockets follow a deterministic binary format with Big-Endian (Network Byte Order) integer encoding.

### 3.1 Generic Frame Header (12 Bytes)
```
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|          Magic (2B)           |  Version (1B) |   Type (1B)   |
|         ('Q' 'D' / 0x5144)    |    (0x01)     |               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                      Sequence Number (4B)                     |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                      Payload Length (4B)                      |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                       Payload Data (...)                      |
|           (If encrypted: 12-byte IV + Ciphertext + 16-byte Tag)|
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

### 3.2 Message Types (`Type` Field)
| Type Code | Name | Channel | Description |
|:---|:---|:---|:---|
| `0x01` | `HANDSHAKE_INIT` | Control | Client sends ephemeral X25519 public key & salt |
| `0x02` | `HANDSHAKE_RESP` | Control | Server sends ephemeral X25519 public key & salt |
| `0x03` | `TRANSFER_REQUEST` | Control | Sender submits file metadata list (JSON) |
| `0x04` | `TRANSFER_RESPONSE` | Control | Receiver accepts/rejects with options |
| `0x05` | `DATA_CHUNK` | Data | Carries 512 KB/1 MB chunk with file index & offset |
| `0x06` | `CHUNK_ACK` | Data / Control| Acknowledgement of chunk receipt or batch window |
| `0x07` | `TRANSFER_COMPLETE`| Control | Final integrity verification status & completion ack |
| `0x08` | `TRANSFER_CANCEL` | Both | Aborts active transfer immediately |
| `0x09` | `HEARTBEAT` | Both | Keepalive ping/pong (every 3 seconds) |

---

## 4. Cryptographic Handshake & Key Derivation

Every transfer session uses a forward-secret, authenticated channel to prevent eavesdropping and MITM attacks on untrusted Wi-Fi Direct or public LAN connections.

### 4.1 Ephemeral Key Exchange (X25519)
1. **Client** generates ephemeral keypair `(priv_c, pub_c)` and random 32-byte `salt_c`.
2. **Client** sends `HANDSHAKE_INIT`:
   ```
   [32-byte pub_c] || [32-byte salt_c]
   ```
3. **Server** generates ephemeral keypair `(priv_s, pub_s)` and random 32-byte `salt_s`.
4. **Server** computes shared ECDH point:
   $$\text{shared\_secret} = \text{X25519}(priv_s, pub_c)$$
5. **Server** sends `HANDSHAKE_RESP`:
   ```
   [32-byte pub_s] || [32-byte salt_s]
   ```
6. **Client** computes shared ECDH point:
   $$\text{shared\_secret} = \text{X25519}(priv_c, pub_s)$$

### 4.2 Key Derivation (HKDF-SHA256)
Both endpoints derive session keys:
- **Salt**: `salt = SHA256(salt_c || salt_s)`
- **PRK**: `HKDF-Extract(salt, shared_secret)`
- **Key Client -> Server**: `K_cs = HKDF-Expand(PRK, "QuickDrop-C2S-AES-GCM", 32)`
- **Key Server -> Client**: `K_sc = HKDF-Expand(PRK, "QuickDrop-S2C-AES-GCM", 32)`
- **SAS Verification Code**: `SAS_Secret = HKDF-Expand(PRK, "QuickDrop-SAS-Auth", 4)`
  $$\text{SAS\_Code} = (\text{BigEndianUInt32}(SAS\_Secret) \pmod{10000})$$
  *(Rendered as a 4-digit code e.g., `8341` on both screens for visual confirmation).*

### 4.3 AES-256-GCM Framing
All payloads following the handshake are encrypted using AES-256-GCM:
- **Nonce/IV (12 bytes)**: Composed of `[4-byte Stream ID] || [8-byte Monotonic Counter]`.
- **Additional Authenticated Data (AAD)**: 12-byte generic frame header.
- **Ciphertext**: Variable length up to payload limit.
- **Tag (16 bytes)**: GCM authentication tag.

---

## 5. Metadata Exchange & Consent Flow

### 5.1 Transfer Request Payload (`0x03`)
Sent by the Sender over the Control socket (encrypted):
```json
{
  "transferId": "4a7f29b0-4f9e-4a61-9c1a-7b3b64f9ef30",
  "senderName": "Pixel 8 Pro",
  "totalFiles": 2,
  "totalBytes": 1073741824,
  "files": [
    {
      "index": 0,
      "path": "DCIM/Camera/VID_20261110.mp4",
      "size": 1048576000,
      "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    },
    {
      "index": 1,
      "path": "Documents/Contract.pdf",
      "size": 25165824,
      "sha256": "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    }
  ],
  "supportedStreams": 4
}
```

### 5.2 Transfer Response Payload (`0x04`)
Sent by the Receiver after user interaction:
```json
{
  "transferId": "4a7f29b0-4f9e-4a61-9c1a-7b3b64f9ef30",
  "decision": "ACCEPT", // or "REJECT", "BUSY"
  "allocatedStreams": 2,
  "streamPorts": [52401, 52402],
  "chunkSize": 524288,
  "resumeOffsets": [0, 0] // File index offset if resuming partial transfer
}
```

---

## 6. High-Speed Multi-Stream Parallel Data Transfer

To saturate 5 GHz Wi-Fi links (30–80+ MB/s) without single-stream TCP sliding-window bottlenecks, transfers larger than 16 MB utilize up to 4 parallel data sockets.

### 6.1 Data Chunk Payload (`0x05`)
Each chunk frame sent over any data stream:
```
+-----------------------------------------------------------------+
| File Index (2B) | Reserved (2B) | File Offset (8B, Big-Endian)  |
+-----------------------------------------------------------------+
| Payload Length (4B)             | 32-bit Chunk CRC32-C (4B)     |
+-----------------------------------------------------------------+
| Encrypted Data Chunk Payload (Length bytes: 512KB / 1MB)       |
| + 16-Byte AES-GCM Tag                                           |
+-----------------------------------------------------------------+
```

### 6.2 Chunk Scheduling & Reassembly
1. **Sender Pool**: A thread-safe work queue distributes consecutive chunk segments `[0..512KB], [512KB..1MB], ...` round-robin across the active data stream sockets.
2. **Receiver Disk Reassembly**:
   - The Receiver pre-allocates file size using `SetFileInformationByHandle` / `SetFileValidData` (Windows) or `fallocate()` / `RandomAccessFile.setLength()` (Android) to avoid runtime filesystem fragmentation.
   - Incoming chunks are written directly to their target offset using positional disk writes (`WriteFileGather` / `PWrite` / `FileChannel.write(buffer, offset)`).
   - Once all chunks for a file are received, the file is flushed and checked against the master SHA-256 hash.

---

## 7. Completion and Teardown

1. When all files pass integrity checks, the Receiver sends:
   ```json
   {
     "transferId": "4a7f29b0-4f9e-4a61-9c1a-7b3b64f9ef30",
     "status": "SUCCESS",
     "receivedFiles": 2,
     "totalBytesReceived": 1073741824
   }
   ```
2. Both endpoints gracefully shut down data sockets (`TCP FIN`), close the control channel, and release Wi-Fi Direct or wake locks.
