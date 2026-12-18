# VegaDrop

[![Latest Release](https://img.shields.io/github/v/release/araj4u/vegadrop?label=Release&color=blue)](https://github.com/araj4u/vegadrop/releases/tag/v1.0.0)
[![Platforms](https://img.shields.io/badge/Platforms-Android%2010%2B%20%7C%20Windows%2010%2F11%20x64-brightgreen)](https://github.com/araj4u/vegadrop/releases)
[![License](https://img.shields.io/badge/License-GPLv3-blue)](https://github.com/araj4u/vegadrop/blob/main/LICENSE)

**VegaDrop** is a high-speed, zero-cloud, peer-to-peer file and folder transfer application for **Android** and **Windows**. It combines **Wi-Fi (LAN / Hotspot)**, **USB (ADB & USB Tethering)**, and **Fusion Mode (simultaneous USB + Wi-Fi chunk splitting)** over an end-to-end encrypted **mutual TLS 1.3** channel.

> **⚠️ Beta Status:** VegaDrop is currently in **Beta (`v1.0.0-beta`)** and under active testing — you may encounter bugs. Please report any issues on [GitHub Issues](https://github.com/araj4u/vegadrop/issues/new?labels=bug&title=Bug+Report).

---

## Demo Video

[![Watch VegaDrop Fusion Mode Demo on YouTube](https://img.youtube.com/vi/aulM3OsZ6rg/maxresdefault.jpg)](https://youtu.be/aulM3OsZ6rg)

- [▶ Watch on YouTube](https://youtu.be/aulM3OsZ6rg) • [▶ Watch Short Clip on GitHub](docs/demo/fusion-demo-clip.mp4)

## Screenshots

| Android Dashboard | How Fusion Mode Works |
| :---: | :---: |
| <img src="docs/screenshots/android-dashboard.jpg" width="260" alt="Android Dashboard" /> | <img src="docs/screenshots/android-fusion-info.jpg" width="260" alt="How Fusion Mode Works" /> |

| Windows Dashboard | Fusion Transfer (`USB 2.0 + 5 GHz Hotspot — 120+ MB/s`) |
| :---: | :---: |
| <img src="docs/screenshots/windows-dashboard.png" width="280" alt="Windows Dashboard" /> | <img src="docs/screenshots/fusion-speed-test.png" width="440" alt="Fusion Mode 120+ MB/s Combined Transfer" /> |

---

## Key Features

- **⚡ Fusion Mode (USB + Wi-Fi Combined):** Splits file chunks across both USB and Wi-Fi links simultaneously for maximum throughput, with automatic failover if either link disconnects.
- **🔌 Multiple Transport Modes:**
  - **Wi-Fi / Mobile Hotspot:** Zero-config local discovery over the same Wi-Fi network or phone hotspot.
  - **USB Cable (ADB Bridge & USB Tethering):** High-speed wired transfers over `adb forward` (`53317`) / `adb reverse` (`53318`) or USB tethering.
  - **Selectable Preference:** Switch between **Fusion**, **USB**, and **Wi-Fi** modes anytime.
- **🔒 End-to-End Encrypted (Mutual TLS 1.3):**
  - Ephemeral/persisted ECDSA P-256 device identities (`DeviceIdentityManager` on Android, Windows CNG + DPAPI in `swiftdrop_tls.cpp` on Windows).
  - First-time **TOFU (Trust On First Use)** pairing with SHA-256 certificate fingerprint pinning so subsequent transfers are mutually authenticated.
- **📁 Files & Folders:** Send single files, batches of files, or entire directories with preserved relative folder structure.
- **🖥️ Native OS Integration:**
  - **Windows:** Drag-and-drop support, Explorer context menu (`"Send with VegaDrop"`), and `SendTo` shortcut integration (registered in `HKCU`, no admin required).
  - **Android:** Jetpack Compose Material 3 UI, Foreground Service (`PerfTransferService`) for reliable background transfers, and a Quick Settings tile (`VegaDropTileService`).
- **🌐 100% Offline & Local:** No internet connection, cloud servers, accounts, or file size limits.

---

## How It Works

1. **Peer Discovery (`DualDiscoveryManager`):**
   - **Wi-Fi:** Advertises and discovers peers via mDNS (`_swiftdrop._tcp`) and UDP discovery beacons on port `53319`.
   - **USB:** Polls `adb devices` and sets up local port forwarding (`53317` -> Android server, `53318` -> Windows server) to query peer metadata over `127.0.0.1`.
   - Deduplicates peers by device ID and tracks available transports (`USB + Wi-Fi`, `USB Cable`, or `Wi-Fi`).
2. **Pairing & Trust (TOFU + mTLS 1.3):**
   - On first connection, both devices perform a TLS 1.3 handshake and pin each other's leaf certificate SHA-256 fingerprint after pairing confirmation.
   - All subsequent control and data transfers require mutual TLS 1.3 (`TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`, `TLS_CHACHA20_POLY1305_SHA256`).
3. **Transfer Engine (`HttpTransferServer` & `FileSender`):**
   - Streams files and directory trees over parallel HTTP/1.1 chunked connections inside the mTLS 1.3 tunnel (using Java NIO `SocketChannel` + `SSLEngine` on Android and native C++ FFI `swiftdrop_net.dll` on Windows).
   - In **Fusion Mode**, chunks are dynamically scheduled across both USB and Wi-Fi links concurrently.

---

## Installation & Setup

Download the latest `v1.0.0` binaries from the [Releases](https://github.com/araj4u/vegadrop/releases/tag/v1.0.0) page.

### Android (`VegaDrop-v1.0.0-Android.apk`)
- Requires **Android 10 (API 29)** or higher.
- Download `VegaDrop-v1.0.0-Android.apk` on your phone, tap it, and allow **"Install unknown apps"** if prompted.

### Windows Setup Installer (`VegaDrop-v1.0.0-Windows-x64-Setup.exe`) *(Recommended)*
- Requires **Windows 10 or Windows 11 (64-bit)**.
- **Automatic Firewall Configuration:** The installer automatically adds a Windows Defender Firewall inbound rule (`VegaDrop (Inbound)`) for both **Private** and **Public** (mobile hotspot) profiles, and removes it cleanly on uninstall.
- **Windows SmartScreen Note:** Because this release is not signed with a paid Microsoft Authenticode EV certificate, Windows SmartScreen may show *"Windows protected your PC"*. Click **More info** -> **Run anyway** to launch the installer.

### Windows Portable (`VegaDrop-v1.0.0-Windows-x64-Portable.zip`)
- Extract all files (keeping `vegadrop_windows.exe`, all `.dll` files, and the `data/` folder together) and run `vegadrop_windows.exe`.
- **Firewall Note:** When Windows Defender Firewall prompts on first launch, allow access on **both Private and Public networks** so Wi-Fi and mobile hotspot discovery/transfers are not blocked.
- **SmartScreen Note:** If prompted by SmartScreen, click **More info** -> **Run anyway**.

---

## How to Use

1. **Connect Both Devices:** Put your Android phone and Windows PC on the same Wi-Fi network or mobile hotspot (and optionally plug in a USB cable with USB Debugging / USB Tethering enabled for **Fusion Mode**).
2. **Pair Once:** Open VegaDrop on both devices, select the discovered peer, and accept the pairing prompt.
3. **Send Files or Folders:** Pick files or folders (or drag-and-drop / right-click **Send with VegaDrop** on Windows) and hit **Send**.

---

## Building from Source

### Android (`android_kotlin/`)
Requires **JDK 17+** and **Android SDK (API 35)**.

```powershell
cd android_kotlin
.\gradlew.bat assembleRelease bundleRelease
```

### Windows (`windows_flutter/`)
Requires **Flutter SDK (Dart `>=3.3.0 <4.0.0`)** and **Visual Studio 2022 Build Tools** (Desktop development with C++).

```powershell
cd windows_flutter
flutter pub get
flutter build windows --release
```

The compiled output is generated in `windows_flutter/build/windows/x64/runner/Release/`.

---

## Architecture Docs

See [DESIGN.md](DESIGN.md) for the mTLS 1.3 and transport architecture.

---

## Contributing

Contributions are welcome! See [CONTRIBUTING.md](CONTRIBUTING.md) for setup instructions, build commands, and PR guidelines. Licensed under [GNU GPLv3](LICENSE).

Additional technical notes and protocol design documents are available in [docs/](docs/).
