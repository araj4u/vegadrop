import 'dart:convert';
import 'dart:io';

import 'package:path/path.dart' as p;

class WindowsIntegration {
  static const int ipcPort = 53339;
  static ServerSocket? _ipcServer;

  static List<String> expandFileArgs(List<String> args) {
    final out = <String>[];
    for (final raw in args) {
      if (raw.isEmpty) continue;
      final type = FileSystemEntity.typeSync(raw);
      if (type == FileSystemEntityType.file) {
        out.add(raw);
      } else if (type == FileSystemEntityType.directory) {
        try {
          for (final ent in Directory(raw).listSync(recursive: true)) {
            if (ent is File) out.add(ent.path);
          }
        } catch (_) {}
      }
    }
    return out;
  }

  static Future<bool> tryForwardToExistingInstance(List<String> paths) async {
    if (paths.isEmpty) return false;
    try {
      final sock = await Socket.connect(
        InternetAddress.loopbackIPv4,
        ipcPort,
        timeout: const Duration(milliseconds: 350),
      );
      sock.write('${jsonEncode(paths)}\n');
      await sock.flush();
      await sock.close();
      return true;
    } catch (_) {
      return false;
    }
  }

  static Future<void> startIpcServer(void Function(List<String> paths) onFiles) async {
    if (_ipcServer != null) return;
    try {
      _ipcServer = await ServerSocket.bind(InternetAddress.loopbackIPv4, ipcPort);
      _ipcServer!.listen((client) async {
        try {
          final text = await utf8.decoder.bind(client).join();
          final decoded = jsonDecode(text.trim());
          if (decoded is List) {
            final paths = decoded.map((e) => e.toString()).where((s) => s.isNotEmpty).toList();
            if (paths.isNotEmpty) onFiles(paths);
          }
        } catch (_) {
        } finally {
          await client.close();
        }
      });
    } catch (_) {}
  }

  static Future<void> stopIpcServer() async {
    await _ipcServer?.close();
    _ipcServer = null;
  }

  /// Registers "Send with VegaDrop" in HKCU Explorer right-click menu and SendTo folder (no admin needed).
  static Future<void> registerShellIntegration() async {
    if (!Platform.isWindows) return;
    final exe = Platform.resolvedExecutable;
    final cmdVal = '"$exe" "%1"';
    final iconVal = '$exe,0';

    for (final base in [
      r'HKCU\Software\Classes\*\shell\SendWithVegaDrop',
      r'HKCU\Software\Classes\Directory\shell\SendWithVegaDrop',
    ]) {
      await Process.run('reg', ['add', base, '/ve', '/d', 'Send with VegaDrop', '/f']);
      await Process.run('reg', ['add', base, '/v', 'Icon', '/d', iconVal, '/f']);
      await Process.run('reg', ['add', '$base\\command', '/ve', '/d', cmdVal, '/f']);
    }

    final appData = Platform.environment['APPDATA'];
    if (appData != null && appData.isNotEmpty) {
      final sendToLnk = p.join(appData, 'Microsoft', 'Windows', 'SendTo', 'VegaDrop.lnk');
      final escLnk = sendToLnk.replaceAll("'", "''");
      final escExe = exe.replaceAll("'", "''");
      final ps = "\$s=(New-Object -COM WScript.Shell).CreateShortcut('$escLnk');"
          "\$s.TargetPath='$escExe';\$s.IconLocation='$escExe,0';\$s.Save()";
      await Process.run('powershell', ['-NoProfile', '-NonInteractive', '-Command', ps]);
    }
  }
}
