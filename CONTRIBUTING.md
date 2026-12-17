# Contributing to VegaDrop

Contributions, bug reports, and pull requests are welcome! VegaDrop is open-source under the [GNU GPLv3](LICENSE) license.

## Getting Started

1. **Fork** the repository on GitHub and clone your fork:
   ```powershell
   git clone https://github.com/<your-username>/vegadrop.git
   cd vegadrop
   ```
2. **Create a branch** for your change:
   ```powershell
   git checkout -b fix/your-change-name
   ```

## Building & Testing

### Android (`android_kotlin/`)
- **Requirements:** JDK 17+, Android SDK (API 35+, minSdk 29).
- **Build debug APK:**
  ```powershell
  cd android_kotlin
  .\gradlew.bat assembleDebug
  ```

### Windows (`windows_flutter/`)
- **Requirements:** Flutter SDK (Dart `>=3.3.0 <4.0.0`) and Visual Studio 2022 Build Tools (*Desktop development with C++*).
- **Analyze & build debug:**
  ```powershell
  cd windows_flutter
  flutter pub get
  flutter analyze
  flutter build windows --debug
  ```

## Pull Request Guidelines

- Keep changes focused and well-scoped; avoid unrelated edits.
- Verify that both `android_kotlin` and `windows_flutter` compile cleanly if your change touches shared protocol, discovery, or transfer behavior.
- Never commit private keys, keystores (`.jks`), or device credentials.
- Open a Pull Request against `main` with a clear description of what changed and how you tested it.

## Reporting Bugs

Found a bug in the beta? Please [open an issue](https://github.com/araj4u/vegadrop/issues/new?labels=bug&title=Bug+Report) with your device/OS versions, transport mode (`Fusion`, `Wi-Fi`, or `USB`), and steps to reproduce.
