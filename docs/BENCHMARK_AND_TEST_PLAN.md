# QuickDrop: Benchmark & Verification Test Plan

## 1. Test Matrix Overview

This test suite rigorously measures file transfer speed, latency, resource consumption, and reliability across varying file sizes (from 1 MB to 10 GB) and network conditions.

| Test ID | Payload Category | Total Payload Size | Composition | Link Type | Target Speed | Max Latency to Start |
|:---|:---|:---|:---|:---|:---|:---|
| **T-01** | Small Image / Doc | 1 MB | 1 single file | Wi-Fi Direct (5 GHz) | > 25 MB/s | < 400 ms |
| **T-02** | Album of Photos | 50 MB | 15 JPEG / RAW files | Wi-Fi Direct (5 GHz) | 40–60 MB/s | < 500 ms |
| **T-03** | Medium Video Clip | 500 MB | 1 MP4 4K clip | Wi-Fi Direct (5 GHz) | 55–75 MB/s | < 600 ms |
| **T-04** | Large Archive | 2 GB | 1 ZIP archive | Wi-Fi Direct (5 GHz) | 65–85 MB/s | < 600 ms |
| **T-05** | Extreme Payload | 10 GB | 1 ISO disk image | Wi-Fi Direct (5 GHz) | 70–90 MB/s | < 800 ms |
| **T-06** | LAN Fallback | 1 GB | 1 large video file | Same 5 GHz Router LAN | 50–70 MB/s | < 500 ms |
| **T-07** | Hotspot Fallback | 500 MB | 1 file | Android SoftAP (5 GHz)| 45–65 MB/s | < 900 ms |

---

## 2. Test Execution Methodology

### 2.1 Test Payload Generation Commands
To produce deterministic random binary files without filesystem caching artifacts:

**On Windows (PowerShell):**
```powershell
# 1 MB File
$f = [IO.File]::Create("test_1mb.bin"); $f.SetLength(1MB); $f.Close()

# 500 MB File
$f = [IO.File]::Create("test_500mb.bin"); $f.SetLength(500MB); $f.Close()

# 2 GB File
$f = [IO.File]::Create("test_2gb.bin"); $f.SetLength(2GB); $f.Close()

# 10 GB File
$f = [IO.File]::Create("test_10gb.bin"); $f.SetLength(10GB); $f.Close()
```

**On Android (via ADB Shell):**
```bash
# Generate 1 GB test file in /sdcard/Download
adb shell fallocate -l 1073741824 /sdcard/Download/test_1gb.bin
```

---

## 3. Metrics Collection Protocol

During each test run, collect the following four metrics:

1. **Effective Throughput (MB/s)**:
   $$\text{Throughput} = \frac{\text{Total Payload Bytes}}{1024 \times 1024 \times (\text{End Time} - \text{Start Time})}$$
   *Timing begins when receiver sends `MSG_TRANSFER_RESPONSE (ACCEPT)` and ends when receiver emits `MSG_TRANSFER_COMPLETE`.*

2. **Handshake & Discovery Latency (ms)**:
   - Time from BLE beacon detection to displaying device icon on radar screen.
   - Time from user tapping "Send" to prompt appearing on receiver screen.

3. **Memory Working Set (MB)**:
   - Measured via Windows Task Manager / Performance Profiler (`WorkingSet64`).
   - Threshold: Must remain **< 50 MB** during idle, and **< 90 MB** during active 80 MB/s multi-stream transfer.

4. **SHA-256 Bit-for-Bit Integrity Verification**:
   ```powershell
   Get-FileHash -Algorithm SHA256 .\test_2gb.bin
   ```
   Must match the source file hash identically.

---

## 4. Edge Cases & Resilience Tests

### 4.1 Screen-Off Endurance Test (Android Doze)
- Start a 5 GB transfer.
- Immediately turn off the Android phone screen (press power button).
- **Pass Criteria**: Transfer must continue uninterrupted at sustained speed (>50 MB/s) inside the foreground service without socket timeout.

### 4.2 Drop and Resume Test
- Start transferring a 2 GB file.
- At 50%, temporarily toggle Wi-Fi off and back on.
- Initiate transfer again.
- **Pass Criteria**: Receiver reports resume offset `1,073,741,824` in `TRANSFER_RESPONSE`; transfer resumes immediately without transferring previous bytes.

### 4.3 Low Storage Guard
- Attempt sending a 10 GB file to a device with only 2 GB free disk space.
- **Pass Criteria**: Receiver checks available disk space before accepting, returns `REJECT` with error `"INSUFFICIENT_STORAGE"` instead of crashing mid-transfer.
