import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;
import 'dart:ui';

import 'package:desktop_drop/desktop_drop.dart';
import 'package:file_picker/file_picker.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:uuid/uuid.dart';

import '../main.dart' show appThemeMode;
import '../models/peer_device.dart';
import '../services/dual_discovery_manager.dart';
import '../services/file_sender.dart';
import '../services/http_transfer_server.dart';
import '../services/tls_native_bridge.dart';
import '../services/windows_integration.dart';
import 'about_screen.dart';
import 'glass_theme.dart';

class SwiftDropHome extends StatefulWidget {
  const SwiftDropHome({super.key, this.initialFiles = const []});

  final List<String> initialFiles;

  @override
  State<SwiftDropHome> createState() => _SwiftDropHomeState();
}

class _SwiftDropHomeState extends State<SwiftDropHome>
    with TickerProviderStateMixin {
  late final String _deviceId;
  String _deviceName = Platform.localHostname;
  String? _saveDir;
  bool _initialized = false;

  late final HttpTransferServer _server;
  late final DualDiscoveryManager _discovery;
  final TlsNativeBridge _tlsBridge = TlsNativeBridge();
  final FileSender _sender = FileSender();

  late final AnimationController _radarController;
  late final AnimationController _orbRingController;

  bool _editingName = false;
  bool _firewallNeedsAllow = false;
  bool _fixingFirewall = false;
  bool _refreshingConnections = false;
  bool _isReceiveMode = false;
  bool _perfTuning = true;
  int _wifiStreamCount = 6;
  int _bufferSizeMb = 2;
  bool _autoAcceptAll = false;
  bool _pairDialogOpen = false;
  bool _offerDialogOpen = false;
  bool _certAlertOpen = false;
  List<_TransferHistoryItem> _history = [];
  String? _lastRecordedIncomingPath;
  int? _incomingStartMs;
  String _lastIncomingMode = 'Wi-Fi';
  List<String> _pendingSendPaths = [];
  bool _floatingMode = false;
  late final TextEditingController _nameController;

  @override
  void initState() {
    super.initState();
    _nameController = TextEditingController(text: _deviceName);
    _radarController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 2400),
    )..repeat();
    _orbRingController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 2800),
    )..repeat();
    _bootstrap();
  }

  Future<void> _bootstrap() async {
    final prefs = await SharedPreferences.getInstance();
    var id = prefs.getString('device_id');
    if (id == null || id.isEmpty) {
      id = const Uuid().v4();
      await prefs.setString('device_id', id);
    }
    final savedName = prefs.getString('device_name');
    final savedDir = prefs.getString('save_dir');
    _perfTuning = true;
    _sender.perfTuningEnabled = true;
    _wifiStreamCount = 6;
    _sender.wifiStreamCount = 6;
    _bufferSizeMb = 2;
    _autoAcceptAll = prefs.getBool('auto_accept_all') ?? false;
    _sender.tlsBridge = _tlsBridge;
    _sender.tlsEnabled = true;
    _sender.allowUnencryptedLegacy = false;
    _deviceId = id;
    if (savedName != null && savedName.isNotEmpty) {
      _deviceName = savedName;
      _nameController.text = savedName;
    }
    if (savedDir != null && savedDir.isNotEmpty) {
      _saveDir = savedDir;
    }
    final rawHistory = prefs.getString('transfer_history');
    if (rawHistory != null && rawHistory.isNotEmpty) {
      try {
        final decoded = jsonDecode(rawHistory) as List<dynamic>;
        _history = decoded
            .whereType<Map<String, dynamic>>()
            .map(_TransferHistoryItem.fromJson)
            .toList();
      } catch (_) {}
    }

    _discovery = DualDiscoveryManager(
      deviceId: _deviceId,
      deviceNameProvider: () => _deviceName,
    )..onTransportEvent = (message) {
        if (!mounted) return;
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(
            SnackBar(
              content: Text(message),
              behavior: SnackBarBehavior.floating,
              duration: const Duration(seconds: 2),
            ),
          );
      };
    _server = HttpTransferServer(
      deviceId: _deviceId,
      deviceNameProvider: () => _deviceName,
      isReceiveModeProvider: () => _isReceiveMode,
      saveDirProvider: () => _saveDir,
      tlsBridge: _tlsBridge,
      onRemoteCancel: _sender.cancel,
      onRemotePause: (paused) => _sender.setPaused(paused, notifyRemote: false),
      onRemoteRoleChanged: (isReceive) {
        if (mounted && _isReceiveMode != isReceive) {
          setState(() => _isReceiveMode = isReceive);
        }
      },
      onRemoteClipboard: (text) async {
        await Clipboard.setData(ClipboardData(text: text));
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(
              content: Text('Clipboard received & copied'),
              behavior: SnackBarBehavior.floating,
              duration: Duration(seconds: 2),
            ),
          );
        }
      },
      isUsbRemoteIp: (ip) => _discovery.isUsbRemoteIp(ip),
    );
    _server.perfTuningEnabled = _perfTuning;
    _server.bufferSizeMb = _bufferSizeMb;
    _server.tlsEnabled = true;
    _server.allowUnencryptedLegacy = false;
    _tlsBridge.setAutoAcceptAll(_autoAcceptAll);
    _server.incomingState.addListener(_onIncomingStateChanged);
    _server.pendingPairing.addListener(_onPendingPairingChanged);
    _server.pendingTransferOffer.addListener(_onPendingOfferChanged);
    _tlsBridge.certChangeAlert.addListener(_onCertChangeAlert);
    _discovery.peers.addListener(_onPeersChangedForInitialRoleSync);
    _sender.controlPortProvider = () => _server.wifiPort;
    _sender.controlTlsPortProvider = () => _server.tlsWifiPort;

    if (widget.initialFiles.isNotEmpty) {
      _pendingSendPaths = List<String>.from(widget.initialFiles);
    }
    final wifiPort = await _server.start();
    await _discovery.start(wifiPort);
    unawaited(WindowsIntegration.registerShellIntegration());
    unawaited(WindowsIntegration.startIpcServer((paths) {
      if (!mounted) return;
      setState(() {
        _pendingSendPaths = [..._pendingSendPaths, ...paths];
        if (_isReceiveMode) _isReceiveMode = false;
      });
    }));
    if (mounted) {
      setState(() => _initialized = true);
    }
    _checkFirewall();
  }

  Future<void> _checkFirewall() async {
    try {
      final exe = Platform.resolvedExecutable.replaceAll("'", "''");
      final script =
          "\$rules = Get-NetFirewallApplicationFilter -Program '$exe' -ErrorAction SilentlyContinue | "
          "Get-NetFirewallRule -ErrorAction SilentlyContinue | "
          "Where-Object { \$_.Enabled -eq 'True' -and \$_.Direction -eq 'Inbound' -and \$_.Action -eq 'Allow' }; "
          "\$priv = \$rules | Where-Object { \$_.Profile -match 'Private' -or \$_.Profile -match 'Any' }; "
          "\$pub = \$rules | Where-Object { \$_.Profile -match 'Public' -or \$_.Profile -match 'Any' }; "
          "if (\$priv -and \$pub) { 'OK' } else { 'MISSING' }";
      final res = await Process.run(
        'powershell',
        ['-NoProfile', '-Command', script],
        runInShell: false,
      );
      final needs = res.stdout.toString().trim() == 'MISSING';
      if (mounted && needs != _firewallNeedsAllow) {
        setState(() => _firewallNeedsAllow = needs);
      }
    } catch (_) {}
  }

  Future<void> _allowFirewallAccess() async {
    if (_fixingFirewall) return;
    setState(() => _fixingFirewall = true);
    try {
      final exe = Platform.resolvedExecutable.replaceAll("'", "''");
      final inner =
          "New-NetFirewallRule -DisplayName 'VegaDrop (All Networks)' -Direction Inbound -Program '$exe' -Action Allow -Profile Any -Enabled True";
      final escapedInner = inner.replaceAll('"', '\\"');
      final cmd =
          "Start-Process powershell -Verb RunAs -Wait -ArgumentList '-NoProfile','-Command',\"$escapedInner\"";
      await Process.run(
        'powershell',
        ['-NoProfile', '-Command', cmd],
        runInShell: false,
      );
      await _checkFirewall();
      if (mounted && !_firewallNeedsAllow) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('Wi-Fi & USB firewall access enabled'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    } catch (_) {
    } finally {
      if (mounted) {
        setState(() => _fixingFirewall = false);
      }
    }
  }

  Future<void> _refreshConnections() async {
    if (_refreshingConnections) return;
    setState(() => _refreshingConnections = true);
    try {
      await _discovery.refreshNow();
      await _checkFirewall();
    } finally {
      if (mounted) {
        setState(() => _refreshingConnections = false);
      }
    }
  }

  void _toggleFloatingMode() {
    final next = !_floatingMode;
    setState(() => _floatingMode = next);
    _tlsBridge.setFloatingWindow(next);
  }

  @override
  void dispose() {
    unawaited(WindowsIntegration.stopIpcServer());
    _radarController.dispose();
    _orbRingController.dispose();
    _nameController.dispose();
    if (_initialized) {
      _server.incomingState.removeListener(_onIncomingStateChanged);
      _discovery.stop();
      _server.stop();
    }
    super.dispose();
  }

  void _playTapFeedback() {
    HapticFeedback.selectionClick();
    SystemSound.play(SystemSoundType.click);
  }

  Future<void> _setThemeMode(ThemeMode next) async {
    _playTapFeedback();
    appThemeMode.value = next;
    final prefs = await SharedPreferences.getInstance();
    final str = switch (next) {
      ThemeMode.light => 'light',
      ThemeMode.dark => 'dark',
      ThemeMode.system => 'auto',
    };
    await prefs.setString('theme_mode', str);
  }

  Future<void> _showGlassHamburgerMenu(
    BuildContext buttonContext,
    GlassPalette palette,
  ) async {
    _playTapFeedback();
    final box = buttonContext.findRenderObject() as RenderBox?;
    final overlay =
        Overlay.of(buttonContext).context.findRenderObject() as RenderBox?;
    if (box == null || overlay == null) return;
    final topLeft = box.localToGlobal(Offset.zero, ancestor: overlay);
    final rightOffset = (overlay.size.width - (topLeft.dx + box.size.width))
        .clamp(12.0, overlay.size.width);
    final topOffset = (topLeft.dy + box.size.height + 8).clamp(
      12.0,
      overlay.size.height - 260,
    );

    String section = 'main';
    await showGeneralDialog<void>(
      context: buttonContext,
      barrierDismissible: true,
      barrierLabel: 'Menu',
      barrierColor: Colors.black.withValues(alpha: 0.12),
      transitionDuration: const Duration(milliseconds: 240),
      pageBuilder: (dialogCtx, _, __) {
        return StatefulBuilder(
          builder: (ctx, setMenuState) {
            final currentMode = appThemeMode.value;
            final themeLabel = switch (currentMode) {
              ThemeMode.system => 'Device',
              ThemeMode.light => 'Light',
              ThemeMode.dark => 'Dark',
            };

            Widget menuRow({
              required IconData icon,
              required String label,
              IconData? trailingIcon,
              bool selected = false,
              bool indented = false,
              required VoidCallback onTap,
            }) {
              return InkWell(
                borderRadius: BorderRadius.circular(14),
                onTap: () {
                  _playTapFeedback();
                  onTap();
                },
                child: Padding(
                  padding: EdgeInsets.fromLTRB(
                    indented ? 28 : 12,
                    8,
                    12,
                    8,
                  ),
                  child: Row(
                    children: [
                      Icon(
                        icon,
                        size: indented ? 15 : 16,
                        color: selected ? palette.accent : palette.textPrimary,
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Text(
                          label,
                          style: TextStyle(
                            color: palette.textPrimary,
                            fontSize: indented ? 12.5 : 13,
                            fontWeight:
                                selected ? FontWeight.w700 : FontWeight.w500,
                          ),
                        ),
                      ),
                      if (trailingIcon != null)
                        Icon(
                          trailingIcon,
                          size: 17,
                          color: selected
                              ? palette.accent
                              : palette.textSecondary,
                        ),
                    ],
                  ),
                ),
              );
            }

            return Stack(
              children: [
                Positioned(
                  top: topOffset,
                  right: rightOffset,
                  child: Material(
                    color: Colors.transparent,
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(22),
                      child: BackdropFilter(
                        filter: ImageFilter.blur(sigmaX: 24, sigmaY: 24),
                        child: Container(
                          width: 224,
                          padding: const EdgeInsets.all(6),
                          decoration: BoxDecoration(
                            gradient: LinearGradient(
                              begin: Alignment.topLeft,
                              end: Alignment.bottomRight,
                              colors: palette.isDark
                                  ? [
                                      const Color(0xD925262C),
                                      const Color(0xE618191E),
                                    ]
                                  : [
                                      const Color(0xECFFFFFF),
                                      const Color(0xE0F3F5FA),
                                    ],
                            ),
                            borderRadius: BorderRadius.circular(22),
                            border: Border.all(
                              color: palette.isDark
                                  ? Colors.white.withValues(alpha: 0.24)
                                  : Colors.white,
                              width: 1.0,
                            ),
                            boxShadow: [
                              BoxShadow(
                                color: palette.accent.withValues(
                                  alpha: palette.isDark ? 0.14 : 0.10,
                                ),
                                blurRadius: 20,
                              ),
                              BoxShadow(
                                color: Colors.black.withValues(
                                  alpha: palette.isDark ? 0.42 : 0.14,
                                ),
                                blurRadius: 18,
                                offset: const Offset(0, 8),
                              ),
                            ],
                          ),
                          child: AnimatedSize(
                            duration: const Duration(milliseconds: 200),
                            curve: Curves.easeOutCubic,
                            alignment: Alignment.topCenter,
                            child: Column(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                menuRow(
                                  icon: Icons.history_rounded,
                                  label: _history.isNotEmpty
                                      ? 'History (${_history.length})'
                                      : 'History',
                                  onTap: () {
                                    Navigator.of(dialogCtx).pop();
                                    _showHistoryDialog();
                                  },
                                ),
                                if (!_isReceiveMode) ...[
                                  menuRow(
                                    icon: Icons.speed_rounded,
                                    label: 'Benchmark',
                                    trailingIcon: section == 'benchmark'
                                        ? Icons.expand_less_rounded
                                        : Icons.expand_more_rounded,
                                    onTap: () => setMenuState(() {
                                      section = section == 'benchmark'
                                          ? 'main'
                                          : 'benchmark';
                                    }),
                                  ),
                                  if (section == 'benchmark')
                                    for (final mb in const [64, 128, 256])
                                      menuRow(
                                        icon: Icons.bolt_rounded,
                                        label: '$mb MB',
                                        indented: true,
                                        onTap: () {
                                          Navigator.of(dialogCtx).pop();
                                          _runNetworkBenchmark(mb);
                                        },
                                      ),
                                ],
                                menuRow(
                                  icon: switch (currentMode) {
                                    ThemeMode.system =>
                                      Icons.brightness_auto_rounded,
                                    ThemeMode.light => Icons.light_mode_rounded,
                                    ThemeMode.dark => Icons.dark_mode_rounded,
                                  },
                                  label: 'Theme: $themeLabel',
                                  trailingIcon: section == 'theme'
                                      ? Icons.expand_less_rounded
                                      : Icons.expand_more_rounded,
                                  onTap: () => setMenuState(() {
                                    section =
                                        section == 'theme' ? 'main' : 'theme';
                                  }),
                                ),
                                if (section == 'theme') ...[
                                  menuRow(
                                    icon: Icons.brightness_auto_rounded,
                                    label: 'Device',
                                    indented: true,
                                    selected: currentMode == ThemeMode.system,
                                    trailingIcon:
                                        currentMode == ThemeMode.system
                                            ? Icons.check_rounded
                                            : null,
                                    onTap: () {
                                      Navigator.of(dialogCtx).pop();
                                      _setThemeMode(ThemeMode.system);
                                    },
                                  ),
                                  menuRow(
                                    icon: Icons.light_mode_rounded,
                                    label: 'Light',
                                    indented: true,
                                    selected: currentMode == ThemeMode.light,
                                    trailingIcon: currentMode == ThemeMode.light
                                        ? Icons.check_rounded
                                        : null,
                                    onTap: () {
                                      Navigator.of(dialogCtx).pop();
                                      _setThemeMode(ThemeMode.light);
                                    },
                                  ),
                                  menuRow(
                                    icon: Icons.dark_mode_rounded,
                                    label: 'Dark',
                                    indented: true,
                                    selected: currentMode == ThemeMode.dark,
                                    trailingIcon: currentMode == ThemeMode.dark
                                        ? Icons.check_rounded
                                        : null,
                                    onTap: () {
                                      Navigator.of(dialogCtx).pop();
                                      _setThemeMode(ThemeMode.dark);
                                    },
                                  ),
                                ],
                                const Divider(height: 12),
                                menuRow(
                                  icon: Icons.download_done_rounded,
                                  label: 'Auto-Save: ${_autoAcceptAll ? "ON" : "OFF"}',
                                  selected: _autoAcceptAll,
                                  trailingIcon: _autoAcceptAll ? Icons.check_rounded : null,
                                  onTap: () async {
                                    Navigator.of(dialogCtx).pop();
                                    await _setAutoAcceptAll(!_autoAcceptAll);
                                  },
                                ),
                                menuRow(
                                  icon: Icons.picture_in_picture_alt_rounded,
                                  label: 'Floating Drop Zone',
                                  selected: _floatingMode,
                                  trailingIcon: _floatingMode ? Icons.check_rounded : null,
                                  onTap: () {
                                    Navigator.of(dialogCtx).pop();
                                    _toggleFloatingMode();
                                  },
                                ),
                                menuRow(
                                  icon: Icons.verified_user_rounded,
                                  label: 'Trusted Devices (${_tlsBridge.trustedPeers.value.length})',
                                  onTap: () {
                                    Navigator.of(dialogCtx).pop();
                                    _showTrustedDevicesDialog();
                                  },
                                ),
                                const Divider(height: 12),
                                menuRow(
                                  icon: Icons.info_outline_rounded,
                                  label: 'About VegaDrop',
                                  onTap: () {
                                    Navigator.of(dialogCtx).pop();
                                    Navigator.of(context).push(
                                      MaterialPageRoute<void>(
                                        builder: (_) => const AboutScreen(),
                                      ),
                                    );
                                  },
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            );
          },
        );
      },
      transitionBuilder: (ctx, anim, _, child) {
        final curved = CurvedAnimation(
          parent: anim,
          curve: Curves.easeOutQuart,
          reverseCurve: Curves.easeInCubic,
        );
        return FadeTransition(
          opacity: curved,
          child: SlideTransition(
            position: Tween<Offset>(
              begin: const Offset(0.0, -0.04),
              end: Offset.zero,
            ).animate(curved),
            child: ScaleTransition(
              scale: Tween<double>(begin: 0.88, end: 1.0).animate(curved),
              alignment: Alignment.topRight,
              child: child,
            ),
          ),
        );
      },
    );
  }

  final Set<String> _initialRoleSyncedPeers = {};

  void _onPeersChangedForInitialRoleSync() {
    final list = _discovery.peers.value;
    final currentIds = list.map((p) => p.id).toSet();
    _initialRoleSyncedPeers.removeWhere((id) => !currentIds.contains(id));
    for (final peer in list) {
      if (!_initialRoleSyncedPeers.contains(peer.id) &&
          _tlsBridge.findPeerByDeviceId(peer.id) != null) {
        _initialRoleSyncedPeers.add(peer.id);
        if (peer.isReceiveMode == _isReceiveMode && _deviceId.compareTo(peer.id) < 0) {
          _notifyPeersRole(peerIsReceive: !_isReceiveMode);
        }
      }
    }
  }

  Future<void> _notifyPeersRole({required bool peerIsReceive}) async {
    final targets = <String, PeerDevice>{};
    for (final peer in _discovery.peers.value) {
      targets['${peer.host}:${peer.port}'] = peer;
      final (usbPeer, wifiPeer) = _discovery.getTransports(peer.id);
      if (usbPeer != null) targets['${usbPeer.host}:${usbPeer.port}'] = usbPeer;
      if (wifiPeer != null) targets['${wifiPeer.host}:${wifiPeer.port}'] = wifiPeer;
    }
    await Future.wait(targets.values.map((target) => _sender.sendRoleSignal(target, peerIsReceive)));
  }

  Future<void> _saveDeviceName(String value) async {
    final trimmed = value.trim();
    if (trimmed.isEmpty) return;
    setState(() {
      _deviceName = trimmed;
      _editingName = false;
    });
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString('device_name', trimmed);
    await _discovery.updateDeviceName(_server.wifiPort);
  }

  Future<void> _chooseSaveLocation() async {
    final selected = await FilePicker.platform.getDirectoryPath(
      dialogTitle: 'Choose Save Location for Received Files',
      initialDirectory: _saveDir,
    );
    if (selected == null || selected.isEmpty) return;
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString('save_dir', selected);
    if (mounted) {
      setState(() => _saveDir = selected);
    }
  }

  String get _saveFolderLabel {
    if (_saveDir == null || _saveDir!.isEmpty) return 'Downloads';
    final name = p.basename(_saveDir!);
    return name.isEmpty ? _saveDir! : name;
  }

  Future<void> _setAutoAcceptAll(bool enabled) async {
    setState(() => _autoAcceptAll = enabled);
    _tlsBridge.setAutoAcceptAll(enabled);
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool('auto_accept_all', enabled);
  }

  Widget _buildGlassDialogCard({required BuildContext context, required Widget child}) {
    final p = GlassPalette.of(context);
    final isDark = Theme.of(context).brightness == Brightness.dark;
    return Dialog(
      backgroundColor: Colors.transparent,
      insetPadding: const EdgeInsets.symmetric(horizontal: 24, vertical: 24),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(26),
        child: BackdropFilter(
          filter: ImageFilter.blur(sigmaX: 24, sigmaY: 24),
          child: Container(
            width: 380,
            padding: const EdgeInsets.all(22),
            decoration: BoxDecoration(
              color: isDark ? const Color(0xEB1A1C24) : const Color(0xF5FFFFFF),
              borderRadius: BorderRadius.circular(26),
              border: Border.all(
                color: isDark ? Colors.white.withOpacity(0.22) : Colors.black.withOpacity(0.08),
              ),
              boxShadow: [
                BoxShadow(
                  color: Colors.black.withOpacity(isDark ? 0.45 : 0.14),
                  blurRadius: 28,
                  offset: const Offset(0, 12),
                ),
              ],
            ),
            child: DefaultTextStyle.merge(
              style: TextStyle(color: p.textPrimary),
              child: child,
            ),
          ),
        ),
      ),
    );
  }

  void _onPendingPairingChanged() {
    final p = _server.pendingPairing.value;
    if (p == null || _pairDialogOpen || !mounted) return;
    _pairDialogOpen = true;
    showDialog<void>(
      context: context,
      barrierDismissible: false,
      builder: (ctx) {
        final gp = GlassPalette.of(ctx);
        return _buildGlassDialogCard(
          context: ctx,
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                width: 48,
                height: 48,
                decoration: BoxDecoration(
                  color: gp.accent.withOpacity(0.16),
                  shape: BoxShape.circle,
                ),
                child: Icon(Icons.lock_rounded, color: gp.accent, size: 24),
              ),
              const SizedBox(height: 12),
              Text('Verify Pairing Code', style: TextStyle(fontSize: 19, fontWeight: FontWeight.bold, color: gp.textPrimary)),
              const SizedBox(height: 6),
              Text(
                'Confirm that ${p.deviceName} displays this exact 6-digit code:',
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 13, color: gp.textSecondary),
              ),
              const SizedBox(height: 14),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 12),
                decoration: BoxDecoration(
                  color: gp.accent.withOpacity(0.12),
                  borderRadius: BorderRadius.circular(16),
                  border: Border.all(color: gp.accent.withOpacity(0.35)),
                ),
                child: Text(
                  p.sasCode,
                  style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800, letterSpacing: 3, color: gp.accent),
                ),
              ),
              const SizedBox(height: 10),
              Text(
                'Cert SHA-256: ${p.peerCertSha256.substring(0, 8)}...${p.peerCertSha256.substring(p.peerCertSha256.length - 8)}',
                style: TextStyle(fontSize: 11, color: gp.textSecondary),
              ),
              const SizedBox(height: 18),
              Row(
                children: [
                  Expanded(
                    child: SizedBox(
                      height: 48,
                      child: OutlinedButton(
                        style: OutlinedButton.styleFrom(
                          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                        ),
                        onPressed: () {
                          Navigator.of(ctx).pop();
                          _server.confirmPairing(p.peerCertSha256, false);
                        },
                        child: const Text('Cancel', style: TextStyle(fontWeight: FontWeight.w600)),
                      ),
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: SizedBox(
                      height: 48,
                      child: FilledButton(
                        style: FilledButton.styleFrom(
                          backgroundColor: gp.accent,
                          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                        ),
                        onPressed: () {
                          Navigator.of(ctx).pop();
                          _server.confirmPairing(p.peerCertSha256, true);
                        },
                        child: const Text('Pair', style: TextStyle(fontWeight: FontWeight.bold)),
                      ),
                    ),
                  ),
                ],
              ),
            ],
          ),
        );
      },
    ).whenComplete(() => _pairDialogOpen = false);
  }

  void _onPendingOfferChanged() {
    final offer = _server.pendingTransferOffer.value;
    if (offer == null || _offerDialogOpen || !mounted) return;
    _offerDialogOpen = true;
    var alwaysAutoAccept = false;
    final sizeStr = offer.totalBytes >= 1024 * 1024
        ? '${(offer.totalBytes / (1024.0 * 1024.0)).toStringAsFixed(2)} MB'
        : '${(offer.totalBytes / 1024.0).toStringAsFixed(1)} KB';
    showDialog<void>(
      context: context,
      barrierDismissible: false,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setDlgState) {
          final gp = GlassPalette.of(ctx);
          final isDark = Theme.of(ctx).brightness == Brightness.dark;
          return _buildGlassDialogCard(
            context: ctx,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Container(
                      width: 46,
                      height: 46,
                      decoration: BoxDecoration(
                        color: gp.accent.withOpacity(0.16),
                        shape: BoxShape.circle,
                      ),
                      child: Icon(Icons.download_rounded, color: gp.accent, size: 24),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text('Incoming Transfer', style: TextStyle(fontSize: 18, fontWeight: FontWeight.bold, color: gp.textPrimary)),
                          Text('From ${offer.peerDeviceName} • TLS 1.3', style: TextStyle(fontSize: 12, color: gp.textSecondary)),
                        ],
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 14),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.all(14),
                  decoration: BoxDecoration(
                    color: isDark ? Colors.white.withOpacity(0.06) : Colors.black.withOpacity(0.04),
                    borderRadius: BorderRadius.circular(16),
                    border: Border.all(
                      color: isDark ? Colors.white.withOpacity(0.12) : Colors.black.withOpacity(0.06),
                    ),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        offer.primaryFileName,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: gp.textPrimary),
                      ),
                      const SizedBox(height: 4),
                      Text(
                        '$sizeStr • ${offer.fileCount} file${offer.fileCount > 1 ? "s" : ""}',
                        style: TextStyle(fontSize: 12, color: gp.textSecondary),
                      ),
                    ],
                  ),
                ),
                const SizedBox(height: 12),
                InkWell(
                  borderRadius: BorderRadius.circular(16),
                  onTap: () => setDlgState(() => alwaysAutoAccept = !alwaysAutoAccept),
                  child: Container(
                    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
                    decoration: BoxDecoration(
                      color: alwaysAutoAccept
                          ? gp.accent.withOpacity(0.14)
                          : (isDark ? Colors.white.withOpacity(0.05) : Colors.black.withOpacity(0.03)),
                      borderRadius: BorderRadius.circular(16),
                      border: Border.all(
                        color: alwaysAutoAccept
                            ? gp.accent.withOpacity(0.45)
                            : (isDark ? Colors.white.withOpacity(0.12) : Colors.black.withOpacity(0.07)),
                      ),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                'Auto-Save from ${offer.peerDeviceName}',
                                style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600, color: gp.textPrimary),
                              ),
                              Text(
                                'Save future files without asking',
                                style: TextStyle(fontSize: 11, color: gp.textSecondary),
                              ),
                            ],
                          ),
                        ),
                        Switch(
                          value: alwaysAutoAccept,
                          onChanged: (v) => setDlgState(() => alwaysAutoAccept = v),
                        ),
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 18),
                Row(
                  children: [
                    Expanded(
                      child: SizedBox(
                        height: 50,
                        child: OutlinedButton(
                          style: OutlinedButton.styleFrom(
                            side: BorderSide(color: Colors.red.withOpacity(0.55), width: 1.2),
                            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                          ),
                          onPressed: () {
                            Navigator.of(ctx).pop();
                            _server.respondTransferOffer(offer.transferId, false);
                          },
                          child: const Text('Cancel', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: Colors.red)),
                        ),
                      ),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: SizedBox(
                        height: 50,
                        child: FilledButton(
                          style: FilledButton.styleFrom(
                            backgroundColor: gp.accent,
                            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                          ),
                          onPressed: () {
                            Navigator.of(ctx).pop();
                            _server.respondTransferOffer(offer.transferId, true, alwaysAutoAccept: alwaysAutoAccept);
                          },
                          child: const Text('Accept', style: TextStyle(fontSize: 15, fontWeight: FontWeight.bold)),
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          );
        },
      ),
    ).whenComplete(() => _offerDialogOpen = false);
  }

  void _onCertChangeAlert() {
    final alert = _tlsBridge.certChangeAlert.value;
    if (alert == null || _certAlertOpen || !mounted) return;
    _certAlertOpen = true;
    showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Security Warning: Certificate Changed', style: TextStyle(color: Colors.red)),
        content: Text(
          '${alert.deviceName} presented a different certificate than the pinned one.\n\n'
          'Expected: ${alert.expectedSha256}\n'
          'Received: ${alert.actualSha256}\n\n'
          'Transfers are blocked until you unpair and re-pair.',
        ),
        actions: [
          TextButton(
            onPressed: () {
              Navigator.of(ctx).pop();
              _tlsBridge.certChangeAlert.value = null;
            },
            child: const Text('Dismiss'),
          ),
          TextButton(
            onPressed: () async {
              Navigator.of(ctx).pop();
              await _tlsBridge.unpairPeer(alert.deviceId);
            },
            child: const Text('Unpair Device', style: TextStyle(color: Colors.red)),
          ),
        ],
      ),
    ).whenComplete(() => _certAlertOpen = false);
  }

  void _showTrustedDevicesDialog() {
    showDialog<void>(
      context: context,
      builder: (ctx) => ValueListenableBuilder<List<TrustedPeer>>(
        valueListenable: _tlsBridge.trustedPeers,
        builder: (ctx, list, _) {
          final palette = GlassPalette.of(ctx);
          return Dialog(
            backgroundColor: Colors.transparent,
            child: Container(
              width: 420,
              constraints: const BoxConstraints(maxHeight: 480),
              padding: const EdgeInsets.all(20),
              decoration: BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                  colors: palette.isDark
                      ? const [Color(0xFF28292F), Color(0xFF1A1B1F)]
                      : const [Color(0xFFFFFFFF), Color(0xFFF3F4F8)],
                ),
                borderRadius: BorderRadius.circular(24),
                border: Border.all(
                  color: palette.isDark
                      ? Colors.white.withValues(alpha: 0.24)
                      : Colors.white,
                  width: 0.9,
                ),
                boxShadow: [
                  BoxShadow(
                    color: Colors.black.withValues(alpha: 0.35),
                    blurRadius: 28,
                    offset: const Offset(0, 10),
                  ),
                ],
              ),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Row(
                    children: [
                      Container(
                        width: 34,
                        height: 34,
                        decoration: BoxDecoration(
                          color: palette.accent.withValues(alpha: 0.16),
                          shape: BoxShape.circle,
                        ),
                        child: Icon(Icons.verified_user_rounded,
                            size: 18, color: palette.accent),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Text(
                          'Trusted Devices (${list.length})',
                          style: TextStyle(
                            color: palette.textPrimary,
                            fontSize: 16,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                      ),
                      IconButton(
                        onPressed: () => Navigator.of(ctx).pop(),
                        icon: Icon(Icons.close_rounded,
                            color: palette.textSecondary, size: 20),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  if (list.isEmpty)
                    Padding(
                      padding: const EdgeInsets.symmetric(vertical: 28),
                      child: Text(
                        'No paired devices yet.\nClick a nearby device to pair securely.',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          color: palette.textSecondary,
                          fontSize: 13,
                        ),
                      ),
                    )
                  else
                    Flexible(
                      child: ListView.separated(
                        shrinkWrap: true,
                        itemCount: list.length,
                        separatorBuilder: (_, __) => const SizedBox(height: 8),
                        itemBuilder: (_, idx) {
                          final tp = list[idx];
                          final shortFp = tp.certSha256.length > 16
                              ? '${tp.certSha256.substring(0, 8)}…${tp.certSha256.substring(tp.certSha256.length - 8)}'
                              : tp.certSha256;
                          return Container(
                            padding: const EdgeInsets.symmetric(
                                horizontal: 12, vertical: 10),
                            decoration: BoxDecoration(
                              color: palette.isDark
                                  ? const Color(0xFF1F2025)
                                  : Colors.white,
                              borderRadius: BorderRadius.circular(14),
                              border: Border.all(
                                color: palette.isDark
                                    ? Colors.white.withValues(alpha: 0.12)
                                    : Colors.black.withValues(alpha: 0.06),
                              ),
                            ),
                            child: Row(
                              children: [
                                Expanded(
                                  child: Column(
                                    crossAxisAlignment: CrossAxisAlignment.start,
                                    children: [
                                      Text(
                                        tp.deviceName,
                                        maxLines: 1,
                                        overflow: TextOverflow.ellipsis,
                                        style: TextStyle(
                                          color: palette.textPrimary,
                                          fontSize: 14,
                                          fontWeight: FontWeight.w600,
                                        ),
                                      ),
                                      const SizedBox(height: 2),
                                      Text(
                                        shortFp,
                                        style: TextStyle(
                                          color: palette.textSecondary,
                                          fontSize: 11,
                                        ),
                                      ),
                                      const SizedBox(height: 6),
                                      InkWell(
                                        borderRadius: BorderRadius.circular(99),
                                        onTap: () => _tlsBridge.setAutoAccept(
                                            tp.deviceId, !tp.autoAccept),
                                        child: Container(
                                          padding: const EdgeInsets.symmetric(
                                              horizontal: 9, vertical: 3.5),
                                          decoration: BoxDecoration(
                                            color: tp.autoAccept
                                                ? palette.successTint
                                                    .withValues(alpha: 0.16)
                                                : (palette.isDark
                                                    ? Colors.white
                                                        .withValues(alpha: 0.08)
                                                    : Colors.black
                                                        .withValues(alpha: 0.05)),
                                            borderRadius:
                                                BorderRadius.circular(99),
                                            border: Border.all(
                                              color: tp.autoAccept
                                                  ? palette.successTint
                                                      .withValues(alpha: 0.50)
                                                  : palette.textSecondary
                                                      .withValues(alpha: 0.25),
                                              width: 0.85,
                                            ),
                                          ),
                                          child: Text(
                                            tp.autoAccept
                                                ? 'Auto-accept ON'
                                                : 'Auto-accept OFF',
                                            style: TextStyle(
                                              color: tp.autoAccept
                                                  ? palette.successTint
                                                  : palette.textSecondary,
                                              fontSize: 10.5,
                                              fontWeight: FontWeight.w700,
                                            ),
                                          ),
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                const SizedBox(width: 8),
                                InkWell(
                                  borderRadius: BorderRadius.circular(99),
                                  onTap: () =>
                                      _tlsBridge.unpairPeer(tp.deviceId),
                                  child: Container(
                                    padding: const EdgeInsets.symmetric(
                                        horizontal: 10, vertical: 6),
                                    decoration: BoxDecoration(
                                      color: const Color(0xFFFF453A)
                                          .withValues(alpha: 0.14),
                                      borderRadius: BorderRadius.circular(99),
                                      border: Border.all(
                                        color: const Color(0xFFFF453A)
                                            .withValues(alpha: 0.42),
                                        width: 0.85,
                                      ),
                                    ),
                                    child: const Text(
                                      'Unpair',
                                      style: TextStyle(
                                        color: Color(0xFFFF453A),
                                        fontSize: 11.5,
                                        fontWeight: FontWeight.w700,
                                      ),
                                    ),
                                  ),
                                ),
                              ],
                            ),
                          );
                        },
                      ),
                    ),
                ],
              ),
            ),
          );
        },
      ),
    );
  }

  Future<void> _startOutgoingPairing(PeerDevice peer) async {
    try {
      final info = await _sender.startPairing(peer, _deviceId, _deviceName);
      if (!mounted) return;
      final confirm = await showDialog<bool>(
        context: context,
        barrierDismissible: false,
        builder: (ctx) {
          final gp = GlassPalette.of(ctx);
          return _buildGlassDialogCard(
            context: ctx,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  width: 48,
                  height: 48,
                  decoration: BoxDecoration(
                    color: gp.accent.withOpacity(0.16),
                    shape: BoxShape.circle,
                  ),
                  child: Icon(Icons.lock_rounded, color: gp.accent, size: 24),
                ),
                const SizedBox(height: 12),
                Text('Verify Pairing Code', style: TextStyle(fontSize: 19, fontWeight: FontWeight.bold, color: gp.textPrimary)),
                const SizedBox(height: 6),
                Text(
                  'Confirm that ${peer.name} displays this exact 6-digit code:',
                  textAlign: TextAlign.center,
                  style: TextStyle(fontSize: 13, color: gp.textSecondary),
                ),
                const SizedBox(height: 14),
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 12),
                  decoration: BoxDecoration(
                    color: gp.accent.withOpacity(0.12),
                    borderRadius: BorderRadius.circular(16),
                    border: Border.all(color: gp.accent.withOpacity(0.35)),
                  ),
                  child: Text(
                    info.sasCode,
                    style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800, letterSpacing: 3, color: gp.accent),
                  ),
                ),
                const SizedBox(height: 18),
                Row(
                  children: [
                    Expanded(
                      child: SizedBox(
                        height: 48,
                        child: OutlinedButton(
                          style: OutlinedButton.styleFrom(
                            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                          ),
                          onPressed: () => Navigator.of(ctx).pop(false),
                          child: const Text('Cancel', style: TextStyle(fontWeight: FontWeight.w600)),
                        ),
                      ),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: SizedBox(
                        height: 48,
                        child: FilledButton(
                          style: FilledButton.styleFrom(
                            backgroundColor: gp.accent,
                            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                          ),
                          onPressed: () => Navigator.of(ctx).pop(true),
                          child: const Text('Pair', style: TextStyle(fontWeight: FontWeight.bold)),
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          );
        },
      );
      if (confirm == true) {
        await _sender.confirmPairing(peer, info.peerCertSha256, _deviceId, _deviceName);
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('Paired with ${peer.name}')));
        }
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('Pairing error: $e')));
      }
    }
  }

  Future<void> _pickAndSend(PeerDevice peer) async {
    if (_tlsBridge.findPeerByDeviceId(peer.id) == null) {
      await _startOutgoingPairing(peer);
      return;
    }
    if (!mounted) return;
    final choice = await showDialog<String>(
      context: context,
      builder: (ctx) {
        final palette = GlassPalette.of(ctx);
        return Dialog(
          backgroundColor: Colors.transparent,
          child: Container(
            width: 340,
            padding: const EdgeInsets.all(20),
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                colors: palette.isDark
                    ? const [Color(0xFF28292F), Color(0xFF1A1B1F)]
                    : const [Color(0xFFFFFFFF), Color(0xFFF3F4F8)],
              ),
              borderRadius: BorderRadius.circular(24),
              border: Border.all(
                color: palette.isDark
                    ? Colors.white.withValues(alpha: 0.24)
                    : Colors.white,
                width: 0.9,
              ),
              boxShadow: [
                BoxShadow(
                  color: Colors.black.withValues(alpha: 0.35),
                  blurRadius: 28,
                  offset: const Offset(0, 10),
                ),
              ],
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Row(
                  children: [
                    Container(
                      width: 34,
                      height: 34,
                      decoration: BoxDecoration(
                        color: palette.accent.withValues(alpha: 0.16),
                        shape: BoxShape.circle,
                      ),
                      child: Icon(Icons.arrow_upward_rounded,
                          size: 18, color: palette.accent),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'Send to ${peer.name}',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              color: palette.textPrimary,
                              fontSize: 15.5,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          Text(
                            'Choose what to share',
                            style: TextStyle(
                              color: palette.textSecondary,
                              fontSize: 11.5,
                            ),
                          ),
                        ],
                      ),
                    ),
                    IconButton(
                      onPressed: () => Navigator.of(ctx).pop(),
                      icon: Icon(Icons.close_rounded,
                          color: palette.textSecondary, size: 20),
                    ),
                  ],
                ),
                const SizedBox(height: 16),
                Row(
                  children: [
                    Expanded(
                      child: InkWell(
                        borderRadius: BorderRadius.circular(18),
                        onTap: () => Navigator.of(ctx).pop('files'),
                        child: Container(
                          padding: const EdgeInsets.symmetric(vertical: 18),
                          decoration: BoxDecoration(
                            color: palette.isDark
                                ? const Color(0xFF1F2025)
                                : Colors.white,
                            borderRadius: BorderRadius.circular(18),
                            border: Border.all(
                              color: palette.isDark
                                  ? Colors.white.withValues(alpha: 0.14)
                                  : Colors.black.withValues(alpha: 0.06),
                            ),
                          ),
                          child: Column(
                            children: [
                              Container(
                                width: 44,
                                height: 44,
                                decoration: BoxDecoration(
                                  color: const Color(0xFF30D158)
                                      .withValues(alpha: 0.16),
                                  shape: BoxShape.circle,
                                ),
                                child: const Icon(
                                  Icons.insert_drive_file_rounded,
                                  color: Color(0xFF30D158),
                                  size: 22,
                                ),
                              ),
                              const SizedBox(height: 8),
                              Text(
                                'Files',
                                style: TextStyle(
                                  color: palette.textPrimary,
                                  fontSize: 13.5,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: InkWell(
                        borderRadius: BorderRadius.circular(18),
                        onTap: () => Navigator.of(ctx).pop('paste'),
                        child: Container(
                          padding: const EdgeInsets.symmetric(vertical: 18),
                          decoration: BoxDecoration(
                            color: palette.isDark
                                ? const Color(0xFF1F2025)
                                : Colors.white,
                            borderRadius: BorderRadius.circular(18),
                            border: Border.all(
                              color: palette.isDark
                                  ? Colors.white.withValues(alpha: 0.14)
                                  : Colors.black.withValues(alpha: 0.06),
                            ),
                          ),
                          child: Column(
                            children: [
                              Container(
                                width: 44,
                                height: 44,
                                decoration: BoxDecoration(
                                  color: const Color(0xFFBF5AF2)
                                      .withValues(alpha: 0.16),
                                  shape: BoxShape.circle,
                                ),
                                child: const Icon(
                                  Icons.content_paste_go_rounded,
                                  color: Color(0xFFBF5AF2),
                                  size: 22,
                                ),
                              ),
                              const SizedBox(height: 8),
                              Text(
                                'Paste',
                                style: TextStyle(
                                  color: palette.textPrimary,
                                  fontSize: 13.5,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        );
      },
    );
    if (choice == 'files') {
      final result = await FilePicker.platform.pickFiles(allowMultiple: true);
      if (result == null) return;
      final paths = result.paths.whereType<String>().toList();
      if (paths.isEmpty) return;
      await _sendPaths(peer, paths);
    } else if (choice == 'paste') {
      await _sendClipboard();
    }
  }

  void _onIncomingStateChanged() {
    final state = _server.incomingState.value;
    if (state is IncomingReceiving) {
      _incomingStartMs ??= DateTime.now().millisecondsSinceEpoch;
      _lastIncomingMode = (state.hasUsb && state.hasWifi)
          ? 'Dual'
          : (state.hasUsb ? 'USB' : 'Wi-Fi');
      return;
    }
    if (state is IncomingCompleted &&
        state.filePath != _lastRecordedIncomingPath) {
      _lastRecordedIncomingPath = state.filePath;
      final nowMs = DateTime.now().millisecondsSinceEpoch;
      final durMs = _incomingStartMs != null ? (nowMs - _incomingStartMs!).clamp(1, 86400000) : null;
      _incomingStartMs = null;
      final mbps = (durMs != null && state.totalBytes > 0)
          ? (state.totalBytes / (1024 * 1024)) / (durMs / 1000.0)
          : null;
      final senderName = _discovery.peers.value.isNotEmpty
          ? _discovery.peers.value.first.name
          : 'Device';
      _recordHistory(
        _TransferHistoryItem(
          fileName: state.fileName,
          sizeBytes: state.totalBytes,
          isOutgoing: false,
          peerName: senderName,
          timestampMillis: nowMs,
          filePath: state.filePath,
          durationMs: durMs,
          speedMBps: mbps,
          details: _lastIncomingMode,
        ),
      );
      if (state.fileName.startsWith('swiftdrop_clipboard_') &&
          state.fileName.endsWith('.txt')) {
        _copyIncomingClipboardFile(state.filePath);
      }
    } else if (state is! IncomingReceiving) {
      _incomingStartMs = null;
    }
  }

  Future<void> _copyIncomingClipboardFile(String filePath) async {
    try {
      final file = File(filePath);
      if (!await file.exists()) return;
      final len = await file.length();
      if (len > 262144) return;
      final text = await file.readAsString();
      if (text.isEmpty) return;
      await Clipboard.setData(ClipboardData(text: text));
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('Clipboard text received & copied'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    } catch (_) {}
  }

  Future<void> _recordHistory(_TransferHistoryItem item) async {
    final updated = [item, ..._history].take(30).toList();
    if (mounted) {
      setState(() => _history = updated);
    } else {
      _history = updated;
    }
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString(
        'transfer_history',
        jsonEncode(updated.map((e) => e.toJson()).toList()),
      );
    } catch (_) {}
  }

  Future<void> _clearHistory() async {
    setState(() => _history = []);
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.remove('transfer_history');
    } catch (_) {}
  }

  Future<void> _sendClipboard() async {
    _playTapFeedback();
    final data = await Clipboard.getData(Clipboard.kTextPlain);
    final text = data?.text ?? '';
    if (text.trim().isEmpty) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('Clipboard is empty'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
      return;
    }
    final peers = _discovery.peers.value;
    if (peers.isEmpty) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('No nearby device connected'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
      return;
    }
    final target = peers.first;
    try {
      await _sender.sendClipboard(target, text);
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Clipboard sent to ${target.name}'),
            behavior: SnackBarBehavior.floating,
            duration: const Duration(seconds: 2),
          ),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Clipboard send failed: $e'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    }
  }

  void _showHistoryDialog() {
    _playTapFeedback();
    showDialog<void>(
      context: context,
      builder: (ctx) {
        final palette = GlassPalette.of(ctx);
        return Dialog(
          backgroundColor: Colors.transparent,
          child: Container(
            width: 440,
            constraints: const BoxConstraints(maxHeight: 500),
            padding: const EdgeInsets.all(20),
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                colors: palette.isDark
                    ? const [Color(0xFF28292F), Color(0xFF1A1B1F)]
                    : const [Color(0xFFFFFFFF), Color(0xFFF3F4F8)],
              ),
              borderRadius: BorderRadius.circular(24),
              border: Border.all(
                color: palette.isDark
                    ? Colors.white.withValues(alpha: 0.24)
                    : Colors.white,
                width: 0.9,
              ),
              boxShadow: [
                BoxShadow(
                  color: Colors.black.withValues(alpha: 0.35),
                  blurRadius: 28,
                  offset: const Offset(0, 10),
                ),
              ],
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Row(
                  children: [
                    Icon(Icons.history_rounded,
                        size: 20, color: palette.accent),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        'Transfer History',
                        style: TextStyle(
                          color: palette.textPrimary,
                          fontSize: 16,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                    if (_history.isNotEmpty)
                      TextButton(
                        onPressed: () {
                          _clearHistory();
                          Navigator.of(ctx).pop();
                        },
                        child: Text(
                          'Clear',
                          style: TextStyle(
                            color: Color(0xFFFF453A),
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                    IconButton(
                      onPressed: () => Navigator.of(ctx).pop(),
                      icon: Icon(Icons.close_rounded,
                          color: palette.textSecondary, size: 20),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                if (_history.isEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 36),
                    child: Text(
                      'No transfers recorded yet',
                      style: TextStyle(
                        color: palette.textSecondary,
                        fontSize: 13,
                      ),
                    ),
                  )
                else
                  Flexible(
                    child: ListView.separated(
                      shrinkWrap: true,
                      itemCount: _history.length,
                      separatorBuilder: (_, __) => const SizedBox(height: 8),
                      itemBuilder: (_, index) {
                        final item = _history[index];
                        final color = item.isOutgoing
                            ? palette.accent
                            : const Color(0xFF34C759);
                        return InkWell(
                          borderRadius: BorderRadius.circular(14),
                          onTap: item.filePath != null &&
                                  File(item.filePath!).existsSync()
                              ? () => _openReceivedFile(item.filePath!)
                              : null,
                          child: Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 12,
                              vertical: 10,
                            ),
                            decoration: BoxDecoration(
                              color: palette.isDark
                                  ? const Color(0xFF1F2025)
                                  : Colors.white,
                              borderRadius: BorderRadius.circular(14),
                              border: Border.all(
                                color: palette.isDark
                                    ? Colors.white.withValues(alpha: 0.12)
                                    : Colors.black.withValues(alpha: 0.06),
                              ),
                            ),
                            child: Row(
                              children: [
                                Container(
                                  width: 32,
                                  height: 32,
                                  decoration: BoxDecoration(
                                    color: color.withValues(alpha: 0.14),
                                    shape: BoxShape.circle,
                                  ),
                                  child: Icon(
                                    item.isOutgoing
                                        ? Icons.arrow_upward_rounded
                                        : Icons.arrow_downward_rounded,
                                    size: 16,
                                    color: color,
                                  ),
                                ),
                                const SizedBox(width: 10),
                                Expanded(
                                  child: Column(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.start,
                                    children: [
                                      Row(
                                        children: [
                                          Expanded(
                                            child: Text(
                                              item.fileName,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(
                                                color: palette.textPrimary,
                                                fontSize: 13,
                                                fontWeight: FontWeight.w600,
                                              ),
                                            ),
                                          ),
                                          if (item.details != null && item.details!.isNotEmpty) ...[
                                            const SizedBox(width: 6),
                                            Container(
                                              padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                                              decoration: BoxDecoration(
                                                color: palette.accent.withValues(alpha: 0.14),
                                                borderRadius: BorderRadius.circular(99),
                                              ),
                                              child: Text(
                                                item.details!,
                                                style: TextStyle(
                                                  color: palette.accent,
                                                  fontSize: 10,
                                                  fontWeight: FontWeight.w700,
                                                ),
                                              ),
                                            ),
                                          ],
                                        ],
                                      ),
                                      const SizedBox(height: 3),
                                      Text(
                                        '${item.isOutgoing ? "To" : "From"} ${item.peerName} · ${_formatBytesShort(item.sizeBytes)}${item.speedMBps != null ? " · ${item.speedMBps!.toStringAsFixed(1)} MB/s" : ""}${item.durationMs != null ? " · ${_formatDurationShort(item.durationMs!)}" : ""}',
                                        maxLines: 1,
                                        overflow: TextOverflow.ellipsis,
                                        style: TextStyle(
                                          color: palette.textSecondary,
                                          fontSize: 11,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                if (item.filePath != null &&
                                    File(item.filePath!).existsSync())
                                  Icon(
                                    Icons.folder_open_rounded,
                                    size: 16,
                                    color: palette.textSecondary,
                                  ),
                              ],
                            ),
                          ),
                        );
                      },
                    ),
                  ),
              ],
            ),
          ),
        );
      },
    );
  }

  Future<void> _togglePerfTuning() async {
    _playTapFeedback();
    final next = !_perfTuning;
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool('perf_tuning', next);
    if (mounted) {
      setState(() => _perfTuning = next);
      _sender.perfTuningEnabled = next;
      _server.perfTuningEnabled = next;
    }
  }

  Future<void> _setWifiStreamCount(int count) async {
    _playTapFeedback();
    final clamped = count.clamp(1, 8);
    final prefs = await SharedPreferences.getInstance();
    await prefs.setInt('wifi_stream_count', clamped);
    if (mounted) {
      setState(() => _wifiStreamCount = clamped);
      _sender.wifiStreamCount = clamped;
    }
  }

  Future<void> _setBufferSizeMb(int mb) async {
    _playTapFeedback();
    final clamped = mb.clamp(1, 4);
    final prefs = await SharedPreferences.getInstance();
    await prefs.setInt('buffer_size_mb', clamped);
    if (mounted) {
      setState(() => _bufferSizeMb = clamped);
      _server.bufferSizeMb = clamped;
    }
  }

  Future<void> _runNetworkBenchmark(int sizeMb) async {
    _playTapFeedback();
    final peers = _discovery.peers.value;
    if (peers.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text('Connect a device first to run Network Test'),
          behavior: SnackBarBehavior.floating,
        ),
      );
      return;
    }
    final target = peers.first;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          'Running Network Test (1-stream, $_wifiStreamCount-stream, & $sizeMb MB file)...',
        ),
        behavior: SnackBarBehavior.floating,
      ),
    );
    try {
      final m1 = await _sender.runNetworkTest(target, streams: 1);
      final mN =
          await _sender.runNetworkTest(target, streams: _wifiStreamCount);
      final tempDir = await getTemporaryDirectory();
      final benchFile =
          File(p.join(tempDir.path, 'swiftdrop_net_bench_${sizeMb}mb.bin'));
      double fileMbps = 0.0;
      int benchElapsedMs = 0;
      try {
        final sink = benchFile.openWrite();
        final block = Uint8List(1024 * 1024);
        for (var i = 0; i < sizeMb; i++) {
          sink.add(block);
        }
        await sink.close();
        final sw = Stopwatch()..start();
        await _sendPaths(target, [benchFile.path]);
        sw.stop();
        benchElapsedMs = sw.elapsedMilliseconds;
        final sec =
            (benchElapsedMs / 1000.0).clamp(0.001, double.infinity);
        fileMbps = sizeMb / sec;
      } finally {
        if (await benchFile.exists()) await benchFile.delete();
      }
      final summary =
          '1S=${m1.toStringAsFixed(1)} | ${_wifiStreamCount}S=${mN.toStringAsFixed(1)} | ${sizeMb}MB=${fileMbps.toStringAsFixed(1)} MB/s';
      await _recordHistory(
        _TransferHistoryItem(
          fileName: 'Network Test ($sizeMb MB)',
          sizeBytes: sizeMb * 1024 * 1024,
          isOutgoing: true,
          peerName: '${target.name} (${target.transport.badgeLabel})',
          timestampMillis: DateTime.now().millisecondsSinceEpoch,
          durationMs: benchElapsedMs,
          speedMBps: fileMbps,
          details: '$summary · ${_perfTuning ? "PERF" : "STD"}',
        ),
      );
      if (mounted) {
        showDialog<void>(
          context: context,
          builder: (ctx) => AlertDialog(
            title: Text('Network Test (${target.transport.badgeLabel})'),
            content: Text(
              '1-Stream: ${m1.toStringAsFixed(1)} MB/s\n'
              '$_wifiStreamCount-Stream: ${mN.toStringAsFixed(1)} MB/s\n'
              '$sizeMb MB File: ${fileMbps.toStringAsFixed(1)} MB/s (${(benchElapsedMs / 1000.0).toStringAsFixed(1)}s)\n\n'
              'Saved to Transfer History.',
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.of(ctx).pop(),
                child: const Text('OK'),
              ),
            ],
          ),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Network Test failed: $e'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    }
  }

  Future<void> _sendPaths(PeerDevice peer, List<String> paths) async {
    try {
      final pref = _discovery.transportPreference.value;
      final (usbPeer, wifiPeer) = _discovery.getTransports(peer.id);
      final sw = Stopwatch()..start();
      if (pref == TransportPreference.dual && usbPeer != null && wifiPeer != null) {
        await _sender.sendFilesDual(usbPeer, wifiPeer, paths);
      } else {
        await _sender.sendFiles(peer, paths);
      }
      sw.stop();
      if (!_sender.wasCancelled) {
        final durMs = sw.elapsedMilliseconds.clamp(1, 86400000);
        int totalBytes = 0;
        final sizes = <int>[];
        for (final path in paths) {
          final f = File(path);
          final size = await f.exists() ? await f.length() : 0;
          sizes.add(size);
          totalBytes += size;
        }
        final mbps = totalBytes > 0
            ? (totalBytes / (1024 * 1024)) / (durMs / 1000.0)
            : null;
        final modeTag = (pref == TransportPreference.dual && usbPeer != null && wifiPeer != null)
            ? 'Dual'
            : (peer.transport == TransportType.usbAdb ? 'USB' : 'Wi-Fi');
        for (var i = 0; i < paths.length; i++) {
          final path = paths[i];
          await _recordHistory(
            _TransferHistoryItem(
              fileName: p.basename(path),
              sizeBytes: sizes[i],
              isOutgoing: true,
              peerName: peer.name,
              timestampMillis: DateTime.now().millisecondsSinceEpoch,
              filePath: path,
              durationMs: durMs,
              speedMBps: mbps,
              details: modeTag,
            ),
          );
        }
      }
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              _sender.wasCancelled
                  ? 'File transfer cancelled'
                  : 'Sent ${paths.length} file(s) to ${peer.name}',
            ),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Transfer failed: $e'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    }
  }

  Future<void> _openReceivedFile(String filePath) async {
    await Process.run('explorer.exe', ['/select,', filePath]);
  }

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);

    if (_floatingMode) {
      return _buildFloatingDropZone(palette);
    }

    return Scaffold(
      backgroundColor: palette.backgroundBase,
      body: Stack(
        children: [
          // Static RepaintBoundary ambient glow so BackdropFilter never re-blurs background
          RepaintBoundary(
            child: CustomPaint(
              painter: _StaticAmbientPainter(palette: palette),
              size: Size.infinite,
            ),
          ),
          SafeArea(
            child: LayoutBuilder(
              builder: (context, constraints) {
                final horizontalPadding =
                    constraints.maxWidth > 760 ? 32.0 : 20.0;
                return Center(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 720),
                    child: Padding(
                      padding: EdgeInsets.symmetric(
                        horizontal: horizontalPadding,
                        vertical: 18,
                      ),
                      child: !_initialized
                          ? const Center(child: CircularProgressIndicator())
                          : Column(
                              children: [
                                _buildTopControlSection(palette),
                                if (_firewallNeedsAllow) ...[
                                  const SizedBox(height: 10),
                                  _buildFirewallBanner(palette),
                                ],
                                if (_pendingSendPaths.isNotEmpty) ...[
                                  const SizedBox(height: 10),
                                  Container(
                                    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                                    decoration: BoxDecoration(
                                      color: palette.accent.withValues(alpha: 0.14),
                                      borderRadius: BorderRadius.circular(14),
                                      border: Border.all(
                                        color: palette.accent.withValues(alpha: 0.45),
                                        width: 0.85,
                                      ),
                                    ),
                                    child: Row(
                                      children: [
                                        Icon(Icons.attach_file_rounded, size: 16, color: palette.accent),
                                        const SizedBox(width: 8),
                                        Expanded(
                                          child: Text(
                                            'Ready to send ${_pendingSendPaths.length} file(s) — tap a device below',
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: TextStyle(
                                              color: palette.textPrimary,
                                              fontSize: 12,
                                              fontWeight: FontWeight.w600,
                                            ),
                                          ),
                                        ),
                                        TextButton(
                                          onPressed: () => setState(() => _pendingSendPaths = []),
                                          child: const Text('Clear', style: TextStyle(fontSize: 12)),
                                        ),
                                      ],
                                    ),
                                  ),
                                ],
                                const SizedBox(height: 16),
                                Expanded(child: _buildPeerStage(palette)),
                                ValueListenableBuilder<OutgoingTransfer?>(
                                  valueListenable: _sender.outgoing,
                                  builder: (context, outgoing, _) =>
                                      ValueListenableBuilder<IncomingState>(
                                    valueListenable: _server.incomingState,
                                    builder: (context, incoming, _) {
                                      final transferring = outgoing != null ||
                                          incoming is IncomingReceiving;
                                      return AnimatedSize(
                                        duration:
                                            const Duration(milliseconds: 220),
                                        curve: Curves.easeOutCubic,
                                        child: transferring
                                            ? const SizedBox.shrink()
                                            : Padding(
                                                padding: const EdgeInsets.only(
                                                    top: 10),
                                                child: _buildSendReceiveToggle(
                                                    palette),
                                              ),
                                      );
                                    },
                                  ),
                                ),
                                ValueListenableBuilder<IncomingState>(
                                  valueListenable: _server.incomingState,
                                  builder: (context, state, _) {
                                    if (state is IncomingHidden ||
                                        state is IncomingReceiving) {
                                      return const SizedBox.shrink();
                                    }
                                    return Padding(
                                      padding: const EdgeInsets.only(top: 12),
                                      child: _buildIncomingToast(palette, state),
                                    );
                                  },
                                ),
                              ],
                            ),
                    ),
                  ),
                );
              },
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildFirewallBanner(GlassPalette palette) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
      decoration: BoxDecoration(
        color: const Color(0xFFFF9F0A).withValues(alpha: 0.16),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(
          color: const Color(0xFFFF9F0A).withValues(alpha: 0.45),
          width: 1.0,
        ),
      ),
      child: Row(
        children: [
          const Icon(
            Icons.shield_outlined,
            size: 18,
            color: Color(0xFFFFD60A),
          ),
          const SizedBox(width: 10),
          const Expanded(
            child: Text(
              'Windows Firewall may block incoming Wi-Fi / USB transfers',
              style: TextStyle(
                color: Colors.white,
                fontSize: 12.5,
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
          const SizedBox(width: 10),
          TextButton(
            onPressed: _fixingFirewall ? null : _allowFirewallAccess,
            style: TextButton.styleFrom(
              backgroundColor: const Color(0xFFFF9F0A),
              foregroundColor: Colors.black,
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
              minimumSize: Size.zero,
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(99),
              ),
            ),
            child: Text(
              _fixingFirewall ? 'Allowing…' : 'Allow Access',
              style: const TextStyle(
                fontSize: 12,
                fontWeight: FontWeight.w700,
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildFloatingDropZone(GlassPalette palette) {
    return Scaffold(
      backgroundColor: palette.backgroundBase,
      body: ValueListenableBuilder<List<PeerDevice>>(
        valueListenable: _discovery.peers,
        builder: (context, peers, _) {
          final target = peers.isNotEmpty ? peers.first : null;
          return ValueListenableBuilder<OutgoingTransfer?>(
            valueListenable: _sender.outgoing,
            builder: (context, outgoing, _) {
              return DropTarget(
                onDragDone: (details) {
                  if (target != null && details.files.isNotEmpty) {
                    if (_isReceiveMode) setState(() => _isReceiveMode = false);
                    _sendPaths(target, details.files.map((f) => f.path).toList());
                  }
                },
                child: Container(
                  width: double.infinity,
                  height: double.infinity,
                  padding: const EdgeInsets.all(14),
                  decoration: BoxDecoration(
                    gradient: LinearGradient(
                      begin: Alignment.topLeft,
                      end: Alignment.bottomRight,
                      colors: palette.isDark
                          ? const [Color(0xFF1F2128), Color(0xFF131418)]
                          : const [Color(0xFFFFFFFF), Color(0xFFEDF0F7)],
                    ),
                    border: Border.all(
                      color: palette.accent.withValues(alpha: 0.45),
                      width: 1.2,
                    ),
                  ),
                  child: Column(
                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                    children: [
                      Row(
                        children: [
                          Icon(Icons.bolt_rounded, size: 16, color: palette.accent),
                          const SizedBox(width: 4),
                          Expanded(
                            child: Text(
                              target != null ? target.name : 'VegaDrop',
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                color: palette.textPrimary,
                                fontSize: 12,
                                fontWeight: FontWeight.w700,
                              ),
                            ),
                          ),
                          InkWell(
                            borderRadius: BorderRadius.circular(99),
                            onTap: _toggleFloatingMode,
                            child: Padding(
                              padding: const EdgeInsets.all(4),
                              child: Icon(
                                Icons.open_in_full_rounded,
                                size: 15,
                                color: palette.textSecondary,
                              ),
                            ),
                          ),
                        ],
                      ),
                      if (outgoing != null)
                        Column(
                          children: [
                            Text(
                              '${(outgoing.progress * 100).toInt()}% • ${outgoing.speedMBps.toStringAsFixed(1)} MB/s',
                              style: TextStyle(
                                color: palette.accent,
                                fontSize: 14,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                            const SizedBox(height: 6),
                            ClipRRect(
                              borderRadius: BorderRadius.circular(99),
                              child: LinearProgressIndicator(
                                value: outgoing.progress,
                                minHeight: 7,
                                color: palette.accent,
                                backgroundColor: palette.accent.withValues(alpha: 0.18),
                              ),
                            ),
                          ],
                        )
                      else
                        Column(
                          children: [
                            Container(
                              width: 52,
                              height: 52,
                              decoration: BoxDecoration(
                                color: palette.accent.withValues(alpha: 0.16),
                                shape: BoxShape.circle,
                              ),
                              child: Icon(
                                Icons.file_upload_rounded,
                                size: 26,
                                color: palette.accent,
                              ),
                            ),
                            const SizedBox(height: 8),
                            Text(
                              target != null ? 'Drop files to send' : 'Waiting for device…',
                              style: TextStyle(
                                color: palette.textPrimary,
                                fontSize: 12.5,
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                          ],
                        ),
                      Text(
                        target != null ? target.transport.badgeLabel : 'Offline',
                        style: TextStyle(
                          color: target != null ? palette.successTint : palette.textSecondary,
                          fontSize: 11,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ],
                  ),
                ),
              );
            },
          );
        },
      ),
    );
  }

  Widget _buildTopControlSection(GlassPalette palette) {
    return _FrostedGlassCard(
      palette: palette,
      radius: 32,
      padding: const EdgeInsets.fromLTRB(20, 12, 18, 20),
      child: Column(
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.center,
            children: [
              Expanded(
                child: Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    if (!_isReceiveMode)
                      Tooltip(
                        message: 'Send Clipboard Text',
                        child: InkWell(
                          borderRadius: BorderRadius.circular(99),
                          onTap: _sendClipboard,
                          child: Container(
                            width: 28,
                            height: 28,
                            alignment: Alignment.center,
                            decoration: BoxDecoration(
                              gradient: LinearGradient(
                                begin: Alignment.topCenter,
                                end: Alignment.bottomCenter,
                                colors: palette.isDark
                                    ? const [Color(0xFF28292F), Color(0xFF1D1E22)]
                                    : const [Color(0xFFFFFFFF), Color(0xFFF1F2F6)],
                              ),
                              borderRadius: BorderRadius.circular(99),
                              border: Border.all(
                                color: palette.isDark
                                    ? Colors.white.withValues(alpha: 0.24)
                                    : Colors.white,
                                width: 0.8,
                              ),
                            ),
                            child: Icon(
                              Icons.content_paste_go_rounded,
                              size: 13.5,
                              color: palette.textPrimary,
                            ),
                          ),
                        ),
                      ),
                    Tooltip(
                      message: _autoAcceptAll ? 'Auto-Save: ON' : 'Auto-Save: OFF',
                      child: InkWell(
                        borderRadius: BorderRadius.circular(99),
                        onTap: () => _setAutoAcceptAll(!_autoAcceptAll),
                        child: Container(
                          height: 28,
                          padding: const EdgeInsets.symmetric(horizontal: 9),
                          decoration: BoxDecoration(
                            gradient: LinearGradient(
                              begin: Alignment.topCenter,
                              end: Alignment.bottomCenter,
                              colors: _autoAcceptAll
                                  ? [
                                      palette.successTint.withValues(alpha: 0.24),
                                      palette.successTint.withValues(alpha: 0.14),
                                    ]
                                  : (palette.isDark
                                      ? const [Color(0xFF28292F), Color(0xFF1D1E22)]
                                      : const [Color(0xFFFFFFFF), Color(0xFFF1F2F6)]),
                            ),
                            borderRadius: BorderRadius.circular(99),
                            border: Border.all(
                              color: _autoAcceptAll
                                  ? palette.successTint.withValues(alpha: 0.65)
                                  : (palette.isDark
                                      ? Colors.white.withValues(alpha: 0.20)
                                      : Colors.black.withValues(alpha: 0.10)),
                              width: 0.85,
                            ),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Container(
                                width: 6.5,
                                height: 6.5,
                                decoration: BoxDecoration(
                                  color: _autoAcceptAll
                                      ? palette.successTint
                                      : palette.textSecondary.withValues(alpha: 0.55),
                                  shape: BoxShape.circle,
                                ),
                              ),
                              const SizedBox(width: 5),
                              Text(
                                'Auto-Save',
                                style: TextStyle(
                                  color: _autoAcceptAll
                                      ? palette.successTint
                                      : palette.textSecondary,
                                  fontSize: 11,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              Tooltip(
                message: _saveDir ?? 'Downloads (click to change)',
                child: InkWell(
                  borderRadius: BorderRadius.circular(99),
                  onTap: _chooseSaveLocation,
                  child: Container(
                    height: 28,
                    padding: const EdgeInsets.symmetric(horizontal: 10),
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        begin: Alignment.topCenter,
                        end: Alignment.bottomCenter,
                        colors: palette.isDark
                            ? const [Color(0xFF28292F), Color(0xFF1D1E22)]
                            : const [Color(0xFFFFFFFF), Color(0xFFF1F2F6)],
                      ),
                      borderRadius: BorderRadius.circular(99),
                      border: Border.all(
                        color: palette.isDark
                            ? Colors.white.withValues(alpha: 0.24)
                            : Colors.white,
                        width: 0.8,
                      ),
                      boxShadow: [
                        BoxShadow(
                          color: palette.accent.withValues(
                              alpha: palette.isDark ? 0.14 : 0.08),
                          blurRadius: 12,
                        ),
                        BoxShadow(
                          color: Colors.black.withValues(
                              alpha: palette.isDark ? 0.30 : 0.08),
                          blurRadius: 8,
                          offset: const Offset(0, 3),
                        ),
                      ],
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(
                          Icons.folder_rounded,
                          size: 13.5,
                          color: palette.textPrimary,
                        ),
                        const SizedBox(width: 5),
                        ConstrainedBox(
                          constraints: const BoxConstraints(maxWidth: 100),
                          child: Text(
                            _saveFolderLabel,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              color: palette.textPrimary,
                              fontSize: 11.5,
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 6),
              Builder(
                builder: (btnCtx) => Tooltip(
                  message: 'Menu',
                  child: InkWell(
                    borderRadius: BorderRadius.circular(99),
                    onTap: () => _showGlassHamburgerMenu(btnCtx, palette),
                    child: Container(
                      height: 28,
                      padding: const EdgeInsets.symmetric(horizontal: 9),
                      alignment: Alignment.center,
                      decoration: BoxDecoration(
                        gradient: LinearGradient(
                          begin: Alignment.topCenter,
                          end: Alignment.bottomCenter,
                          colors: palette.isDark
                              ? const [Color(0xFF28292F), Color(0xFF1D1E22)]
                              : const [Color(0xFFFFFFFF), Color(0xFFF1F2F6)],
                        ),
                        borderRadius: BorderRadius.circular(99),
                        border: Border.all(
                          color: palette.isDark
                              ? Colors.white.withValues(alpha: 0.24)
                              : Colors.white,
                          width: 0.8,
                        ),
                      ),
                      child: Icon(
                        Icons.menu_rounded,
                        size: 13.5,
                        color: palette.textPrimary,
                      ),
                    ),
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),
          _editingName
                    ? Row(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          const Icon(
                            Icons.laptop_mac_rounded,
                            size: 26,
                            color: Colors.white,
                          ),
                          const SizedBox(width: 10),
                          Expanded(
                            child: TextField(
                              controller: _nameController,
                              autofocus: true,
                              textAlign: TextAlign.center,
                              style: TextStyle(
                                color: palette.textPrimary,
                                fontSize: 22,
                                fontWeight: FontWeight.w700,
                                letterSpacing: -0.4,
                              ),
                              decoration: const InputDecoration(
                                isDense: true,
                                border: InputBorder.none,
                              ),
                              onSubmitted: _saveDeviceName,
                            ),
                          ),
                          IconButton(
                            icon: const Icon(Icons.check_circle_rounded,
                                color: Colors.white),
                            onPressed: () =>
                                _saveDeviceName(_nameController.text),
                          ),
                        ],
                      )
                    : InkWell(
                        borderRadius: BorderRadius.circular(14),
                        onTap: () {
                          _nameController.text = _deviceName;
                          setState(() => _editingName = true);
                        },
                        child: Padding(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 14,
                            vertical: 4,
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            mainAxisAlignment: MainAxisAlignment.center,
                            children: [
                              Container(
                                width: 40,
                                height: 40,
                                decoration: BoxDecoration(
                                  color: palette.isDark
                                      ? Colors.white.withValues(alpha: 0.16)
                                      : const Color(0xFF111114),
                                  borderRadius: BorderRadius.circular(12),
                                  border: Border.all(
                                    color: palette.glassBorder,
                                    width: 1.0,
                                  ),
                                ),
                                child: const Icon(
                                  Icons.laptop_mac_rounded,
                                  size: 22,
                                  color: Colors.white,
                                ),
                              ),
                              const SizedBox(width: 12),
                              Flexible(
                                child: Text(
                                  _deviceName,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    color: palette.textPrimary,
                                    fontSize: 23,
                                    fontWeight: FontWeight.w700,
                                    letterSpacing: -0.5,
                                  ),
                                ),
                              ),
                              const SizedBox(width: 8),
                              Icon(
                                Icons.edit_rounded,
                                size: 15,
                                color: palette.textSecondary,
                              ),
                            ],
                          ),
                        ),
                      ),

          const SizedBox(height: 18),

          Row(
            children: [
              Expanded(
                child: ValueListenableBuilder<bool>(
                  valueListenable: _discovery.wifiReady,
                  builder: (context, ready, _) => _ControlCenterStatusTile(
                    label: ready ? 'Wi-Fi Ready' : 'Wi-Fi Offline',
                    active: ready,
                    activeColor: palette.successTint,
                    icon: Icons.wifi_rounded,
                    palette: palette,
                    onTap: _refreshConnections,
                    onInfoTap: () =>
                        _showTransportInfoDialog(TransportInfoKind.wifi),
                  ),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: ValueListenableBuilder<bool>(
                  valueListenable: _discovery.adbConnected,
                  builder: (context, connected, _) => _ControlCenterStatusTile(
                    label: connected ? 'USB Ready' : 'USB Waiting',
                    active: connected,
                    activeColor: palette.successTint,
                    icon: Icons.usb_rounded,
                    palette: palette,
                    onTap: _refreshConnections,
                    onInfoTap: () =>
                        _showTransportInfoDialog(TransportInfoKind.usb),
                  ),
                ),
              ),
            ],
          ),

          AnimatedSize(
            duration: const Duration(milliseconds: 220),
            curve: Curves.easeOutCubic,
            child: _isReceiveMode
                ? const SizedBox.shrink()
                : Padding(
                    padding: const EdgeInsets.only(top: 14),
                    child: ValueListenableBuilder<TransportPreference>(
                      valueListenable: _discovery.transportPreference,
                      builder: (context, pref, _) {
                        final options = [
                          (TransportPreference.dual, Icons.bolt_rounded),
                          (TransportPreference.wifiOnly, Icons.wifi_rounded),
                          (TransportPreference.usbOnly, Icons.usb_rounded),
                        ];
                        final selectedIdx =
                            options.indexWhere((e) => e.$1 == pref).clamp(0, 2);
                        return Container(
                          height: 48,
                          padding: const EdgeInsets.all(4),
                          decoration: BoxDecoration(
                            color: palette.isDark
                                ? const Color(0xFF191A1E)
                                : const Color(0xFFE5E7EB),
                            borderRadius: BorderRadius.circular(24),
                            border: Border.all(
                              color: palette.isDark
                                  ? Colors.white.withValues(alpha: 0.20)
                                  : Colors.white.withValues(alpha: 0.85),
                              width: 0.8,
                            ),
                            boxShadow: [
                              BoxShadow(
                                color: palette.accent.withValues(
                                    alpha: palette.isDark ? 0.10 : 0.06),
                                blurRadius: 12,
                              ),
                            ],
                          ),
                          child: LayoutBuilder(
                            builder: (context, constraints) {
                              final itemW =
                                  constraints.maxWidth / options.length;
                              return Stack(
                                children: [
                                  AnimatedPositioned(
                                    duration: const Duration(milliseconds: 240),
                                    curve: Curves.easeOutCubic,
                                    left: selectedIdx * itemW,
                                    top: 0,
                                    bottom: 0,
                                    width: itemW,
                                    child: Container(
                                      decoration: BoxDecoration(
                                        gradient: const LinearGradient(
                                          begin: Alignment.topCenter,
                                          end: Alignment.bottomCenter,
                                          colors: [
                                            Color(0xFFFF8533),
                                            Color(0xFFFF6B1A),
                                          ],
                                        ),
                                        borderRadius: BorderRadius.circular(20),
                                        border: Border.all(
                                          color: Colors.white.withValues(alpha: 0.36),
                                          width: 0.8,
                                        ),
                                        boxShadow: [
                                          BoxShadow(
                                            color: palette.accent.withValues(alpha: 0.40),
                                            blurRadius: 14,
                                          ),
                                          BoxShadow(
                                            color: Colors.black.withValues(
                                                alpha: palette.isDark ? 0.35 : 0.12),
                                            blurRadius: 8,
                                            offset: const Offset(0, 3),
                                          ),
                                        ],
                                      ),
                                    ),
                                  ),
                                  Row(
                                    children: options.map((entry) {
                                      final option = entry.$1;
                                      final icon = entry.$2;
                                      final selected = option == pref;
                                      return Expanded(
                                        child: InkWell(
                                          borderRadius:
                                              BorderRadius.circular(20),
                                          onTap: () {
                                            _playTapFeedback();
                                            _discovery
                                                .setTransportPreference(option);
                                          },
                                          child: Center(
                                            child: Row(
                                              mainAxisAlignment:
                                                  MainAxisAlignment.center,
                                              children: [
                                                Icon(
                                                  icon,
                                                  size: 17,
                                                  color: selected
                                                      ? Colors.white
                                                      : palette.textSecondary,
                                                ),
                                                const SizedBox(width: 6),
                                                Flexible(
                                                  child: Text(
                                                    option.label,
                                                    maxLines: 1,
                                                    overflow:
                                                        TextOverflow.ellipsis,
                                                    style: TextStyle(
                                                      color: selected
                                                          ? Colors.white
                                                          : palette
                                                              .textSecondary,
                                                      fontSize: 14.5,
                                                      fontWeight: selected
                                                          ? FontWeight.w700
                                                          : FontWeight.w600,
                                                      letterSpacing: -0.2,
                                                    ),
                                                  ),
                                                ),
                                                if (option ==
                                                    TransportPreference
                                                        .dual) ...[
                                                  const SizedBox(width: 6),
                                                  InkWell(
                                                    borderRadius:
                                                        BorderRadius.circular(
                                                            99),
                                                    onTap: () =>
                                                        _showTransportInfoDialog(
                                                            TransportInfoKind
                                                                .fusion),
                                                    child: Container(
                                                      width: 19,
                                                      height: 19,
                                                      decoration: BoxDecoration(
                                                        color: selected
                                                            ? Colors.white
                                                                .withValues(
                                                                    alpha: 0.22)
                                                            : (palette.isDark
                                                                ? Colors.white
                                                                    .withValues(
                                                                        alpha:
                                                                            0.10)
                                                                : Colors.black
                                                                    .withValues(
                                                                        alpha:
                                                                            0.06)),
                                                        shape: BoxShape.circle,
                                                      ),
                                                      child: Icon(
                                                        Icons
                                                            .info_outline_rounded,
                                                        size: 12,
                                                        color: selected
                                                            ? Colors.white
                                                            : palette
                                                                .textSecondary,
                                                      ),
                                                    ),
                                                  ),
                                                ],
                                              ],
                                            ),
                                          ),
                                        ),
                                      );
                                    }).toList(),
                                  ),
                                ],
                              );
                            },
                          ),
                        );
                      },
                    ),
                  ),
          ),
          const SizedBox(height: 10),
          Tooltip(
            message: 'Refresh USB & Wi-Fi devices',
            child: InkWell(
              borderRadius: BorderRadius.circular(99),
              onTap: _refreshingConnections ? null : _refreshConnections,
              child: Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 16,
                  vertical: 7,
                ),
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: palette.isDark
                        ? const [Color(0xFF28292F), Color(0xFF1D1E22)]
                        : const [Color(0xFFFFFFFF), Color(0xFFF1F2F6)],
                  ),
                  borderRadius: BorderRadius.circular(99),
                  border: Border.all(
                    color: palette.isDark
                        ? Colors.white.withValues(alpha: 0.24)
                        : Colors.white,
                    width: 0.8,
                  ),
                  boxShadow: [
                    BoxShadow(
                      color: palette.accent.withValues(
                          alpha: palette.isDark ? 0.14 : 0.08),
                      blurRadius: 12,
                    ),
                    BoxShadow(
                      color: Colors.black
                          .withValues(alpha: palette.isDark ? 0.28 : 0.08),
                      blurRadius: 8,
                      offset: const Offset(0, 3),
                    ),
                  ],
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(
                      Icons.refresh_rounded,
                      size: 15,
                      color: _refreshingConnections
                          ? palette.textSecondary
                          : palette.textPrimary,
                    ),
                    const SizedBox(width: 6),
                    Text(
                      _refreshingConnections ? 'Scanning…' : 'Refresh',
                      style: TextStyle(
                        color: palette.textPrimary,
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  void _showTransportInfoDialog(TransportInfoKind kind) {
    _playTapFeedback();
    final palette = GlassPalette.of(context);
    showDialog<void>(
      context: context,
      builder: (ctx) => Dialog(
        backgroundColor:
            palette.isDark ? const Color(0xFF1C1D22) : Colors.white,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(24),
          side: BorderSide(
            color: palette.isDark
                ? Colors.white.withValues(alpha: 0.16)
                : Colors.black.withValues(alpha: 0.08),
            width: 0.9,
          ),
        ),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 460),
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(20, 20, 20, 16),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                TransportModeExplanationContent(
                  kind: kind,
                  showHeader: true,
                ),
                const SizedBox(height: 14),
                Align(
                  alignment: Alignment.centerRight,
                  child: TextButton(
                    onPressed: () => Navigator.of(ctx).pop(),
                    child: Text(
                      'Got it',
                      style: TextStyle(
                        color: palette.accent,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildSendReceiveToggle(GlassPalette palette) {
    final modes = [
      (false, 'Send', Icons.arrow_upward_rounded),
      (true, 'Receive', Icons.arrow_downward_rounded),
    ];
    final selectedIdx = _isReceiveMode ? 1 : 0;
    return Center(
      child: Container(
        width: 236,
        height: 48,
        padding: const EdgeInsets.all(4),
        decoration: BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: palette.isDark
                ? const [Color(0xFF1D1E23), Color(0xFF15161A)]
                : const [Color(0xFFE5E7EB), Color(0xFFDCDFE5)],
          ),
          borderRadius: BorderRadius.circular(99),
          border: Border.all(
            color: palette.isDark
                ? Colors.white.withValues(alpha: 0.22)
                : Colors.white.withValues(alpha: 0.85),
            width: 0.8,
          ),
          boxShadow: [
            BoxShadow(
              color: palette.accent.withValues(alpha: palette.isDark ? 0.12 : 0.08),
              blurRadius: 14,
            ),
            BoxShadow(
              color: Colors.black.withValues(alpha: palette.isDark ? 0.45 : 0.10),
              blurRadius: 14,
              offset: const Offset(0, 6),
            ),
          ],
        ),
        child: LayoutBuilder(
          builder: (context, constraints) {
            final itemW = constraints.maxWidth / modes.length;
            return Stack(
              children: [
                AnimatedPositioned(
                  duration: const Duration(milliseconds: 240),
                  curve: Curves.easeOutCubic,
                  left: selectedIdx * itemW,
                  top: 0,
                  bottom: 0,
                  width: itemW,
                  child: Container(
                    decoration: BoxDecoration(
                      gradient: const LinearGradient(
                        begin: Alignment.topCenter,
                        end: Alignment.bottomCenter,
                        colors: [
                          Color(0xFFFF8533),
                          Color(0xFFFF6B1A),
                        ],
                      ),
                      borderRadius: BorderRadius.circular(99),
                      border: Border.all(
                        color: Colors.white.withValues(alpha: 0.38),
                        width: 0.8,
                      ),
                      boxShadow: [
                        BoxShadow(
                          color: palette.accent.withValues(alpha: 0.42),
                          blurRadius: 14,
                        ),
                        BoxShadow(
                          color: Colors.black
                              .withValues(alpha: palette.isDark ? 0.35 : 0.12),
                          blurRadius: 8,
                          offset: const Offset(0, 3),
                        ),
                      ],
                    ),
                  ),
                ),
                Row(
                  children: modes.map((entry) {
                    final isReceive = entry.$1;
                    final label = entry.$2;
                    final icon = entry.$3;
                    final selected = _isReceiveMode == isReceive;
                    return Expanded(
                      child: InkWell(
                        borderRadius: BorderRadius.circular(99),
                        onTap: () {
                          _playTapFeedback();
                          if (_isReceiveMode != isReceive) {
                            setState(() => _isReceiveMode = isReceive);
                            _notifyPeersRole(peerIsReceive: !isReceive);
                          }
                        },
                        child: Center(
                          child: Row(
                            mainAxisAlignment: MainAxisAlignment.center,
                            children: [
                              Icon(
                                icon,
                                size: 17,
                                color: selected
                                    ? Colors.white
                                    : palette.textSecondary,
                              ),
                              const SizedBox(width: 6),
                              Text(
                                label,
                                style: TextStyle(
                                  color: selected
                                      ? Colors.white
                                      : palette.textSecondary,
                                  fontSize: 14.5,
                                  fontWeight: selected
                                      ? FontWeight.w700
                                      : FontWeight.w600,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    );
                  }).toList(),
                ),
              ],
            );
          },
        ),
      ),
    );
  }

  Widget _buildPeerStage(GlassPalette palette) {
    return ValueListenableBuilder<IncomingState>(
      valueListenable: _server.incomingState,
      builder: (context, incoming, _) {
        if (incoming is IncomingReceiving) {
          return _buildCenteredReceivingStage(palette, incoming);
        }
        return ValueListenableBuilder<OutgoingTransfer?>(
          valueListenable: _sender.outgoing,
          builder: (context, outgoing, _) {
            return ValueListenableBuilder<List<PeerDevice>>(
              valueListenable: _discovery.peers,
              builder: (context, peers, _) {
                if (peers.isEmpty) {
                  return Center(
                    child: FittedBox(
                      fit: BoxFit.scaleDown,
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          RepaintBoundary(
                            child: SizedBox(
                              width: 170,
                              height: 170,
                              child: AnimatedBuilder(
                                animation: _radarController,
                                builder: (context, _) => CustomPaint(
                                  painter: _RadarPainter(
                                    progress: _radarController.value,
                                    color: _isReceiveMode
                                        ? palette.successTint
                                        : palette.textPrimary,
                                  ),
                                ),
                              ),
                            ),
                          ),
                          const SizedBox(height: 16),
                          Text(
                            _isReceiveMode
                                ? 'Ready to Receive'
                                : 'Scanning for nearby devices…',
                            style: TextStyle(
                              color: palette.textPrimary,
                              fontSize: 18,
                              fontWeight: FontWeight.w700,
                              letterSpacing: -0.3,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Text(
                            _isReceiveMode
                                ? 'Waiting for incoming files over Wi-Fi or USB'
                                : 'Connect via USB cable or the same Wi-Fi',
                            style: TextStyle(
                              color: palette.textSecondary,
                              fontSize: 13.5,
                              fontWeight: FontWeight.w500,
                            ),
                          ),
                        ],
                      ),
                    ),
                  );
                }

                return Center(
                  child: FittedBox(
                    fit: BoxFit.scaleDown,
                    child: Wrap(
                      alignment: WrapAlignment.center,
                      runAlignment: WrapAlignment.center,
                      spacing: 24,
                      runSpacing: 20,
                      children: peers.map((peer) {
                        final activeTransfer =
                            outgoing != null && outgoing.peerId == peer.id
                                ? outgoing
                                : null;
                        return _Peer3DCircularOrb(
                          peer: peer,
                          transfer: activeTransfer,
                          palette: palette,
                          ringAnimation: _orbRingController,
                          isReceiveMode: _isReceiveMode,
                          onTap: () {
                            _playTapFeedback();
                            if (!_isReceiveMode) {
                              if (_pendingSendPaths.isNotEmpty) {
                                final queued = List<String>.from(_pendingSendPaths);
                                setState(() => _pendingSendPaths = []);
                                _sendPaths(peer, queued);
                              } else {
                                _pickAndSend(peer);
                              }
                            }
                          },
                          onDropFiles: (paths) {
                            if (!_isReceiveMode) _sendPaths(peer, paths);
                          },
                          onTogglePause: () {
                            _playTapFeedback();
                            _sender.togglePause();
                          },
                          onCancel: () {
                            _playTapFeedback();
                            _sender.cancel();
                          },
                        );
                      }).toList(),
                    ),
                  ),
                );
              },
            );
          },
        );
      },
    );
  }

  Widget _buildCenteredReceivingStage(
    GlassPalette palette,
    IncomingReceiving state,
  ) {
    final accent =
        state.isPaused ? const Color(0xFFFFD60A) : palette.successTint;
    final badgeLabel = (state.hasWifi && state.hasUsb)
        ? 'USB + Wi-Fi'
        : (state.hasUsb ? 'USB Cable' : 'Wi-Fi');

    return Center(
      child: FittedBox(
        fit: BoxFit.scaleDown,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            SizedBox(
              width: 248,
              height: 248,
              child: Stack(
                alignment: Alignment.center,
                children: [
                  RepaintBoundary(
                    child: SizedBox(
                      width: 248,
                      height: 248,
                      child: AnimatedBuilder(
                        animation: _orbRingController,
                        builder: (context, _) => CustomPaint(
                          painter: _OrbPulseRingPainter(
                            progress:
                                state.isPaused ? 0.0 : _orbRingController.value,
                            color: accent,
                            transferProgress: state.progress,
                            isPaused: state.isPaused,
                          ),
                        ),
                      ),
                    ),
                  ),
                  Container(
                    width: 198,
                    height: 198,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      gradient: RadialGradient(
                        center: const Alignment(-0.32, -0.36),
                        radius: 0.95,
                        colors: [
                          Colors.white.withValues(alpha: 0.28),
                          Colors.white.withValues(alpha: 0.12),
                          const Color(0xFF111114),
                        ],
                        stops: const [0.0, 0.55, 1.0],
                      ),
                      border: Border.all(
                        color: Colors.white.withValues(alpha: 0.36),
                        width: 1.6,
                      ),
                      boxShadow: [
                        BoxShadow(
                          color: accent.withValues(alpha: 0.32),
                          blurRadius: 28,
                          offset: const Offset(0, 8),
                        ),
                      ],
                    ),
                    child: Stack(
                      alignment: Alignment.center,
                      children: [
                        ClipOval(
                          child: RepaintBoundary(
                            child: SizedBox(
                              width: 194,
                              height: 194,
                              child: AnimatedBuilder(
                                animation: _orbRingController,
                                builder: (context, _) => CustomPaint(
                                  painter: _LiquidWavePainter(
                                    phase: state.isPaused
                                        ? 0.0
                                        : _orbRingController.value,
                                    fillFraction: state.progress,
                                    color: accent,
                                  ),
                                ),
                              ),
                            ),
                          ),
                        ),
                        Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 14),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(
                                Icons.downloading_rounded,
                                size: 32,
                                color: accent,
                              ),
                              const SizedBox(height: 4),
                              Text(
                                'Receiving',
                                style: TextStyle(
                                  color: Colors.white,
                                  fontSize: 15,
                                  fontWeight: FontWeight.w800,
                                ),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                state.isPaused
                                    ? 'Paused'
                                    : '${state.speedMBps.toStringAsFixed(1)} MB/s',
                                style: TextStyle(
                                  color: state.isPaused
                                      ? const Color(0xFFFFD60A)
                                      : Colors.white,
                                  fontSize: 19,
                                  fontWeight: FontWeight.w800,
                                  fontFeatures: const [
                                    FontFeature.tabularFigures(),
                                  ],
                                ),
                              ),
                              const SizedBox(height: 7),
                              Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 10,
                                  vertical: 3.5,
                                ),
                                decoration: BoxDecoration(
                                  color: accent,
                                  borderRadius: BorderRadius.circular(99),
                                ),
                                child: Text(
                                  badgeLabel,
                                  style: const TextStyle(
                                    color: Colors.black,
                                    fontSize: 10.5,
                                    fontWeight: FontWeight.w800,
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(height: 4),
            ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 340),
              child: Text(
                'Receiving ${state.fileName}',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                textAlign: TextAlign.center,
                style: TextStyle(
                  color: palette.textPrimary,
                  fontSize: 18,
                  fontWeight: FontWeight.w700,
                  letterSpacing: -0.3,
                ),
              ),
            ),
            const SizedBox(height: 10),
            Builder(
              builder: (context) {
                final remBytes = (state.totalBytes - state.bytesReceived).clamp(0, 1 << 60);
                final rightLabel = state.totalBytes > 0
                    ? '${_formatBytesShort(state.bytesReceived)} / ${_formatBytesShort(state.totalBytes)}'
                    : '';
                final centerLabel = _formatEta(remBytes, state.speedMBps, state.isPaused);
                return _LiquidCapsuleProgressBar(
                  progress: state.progress,
                  label: rightLabel,
                  centerLabel: centerLabel,
                  accentColor: accent,
                  isPaused: state.isPaused,
                );
              },
            ),
            const SizedBox(height: 12),
            _ChannelSpeedSplitRow(
              hasWifi: state.hasWifi,
              hasUsb: state.hasUsb,
              wifiMBps: state.wifiSpeedMBps,
              usbMBps: state.usbSpeedMBps,
              isPaused: state.isPaused,
              palette: palette,
            ),
            const SizedBox(height: 8),
            _DataFlowBridge(
              animation: _orbRingController,
              hasWifi: state.hasWifi,
              hasUsb: state.hasUsb,
              isReceiving: true,
              isPaused: state.isPaused,
              accentColor: accent,
            ),
            const SizedBox(height: 14),
            Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                _TransferActionCircleButton(
                  icon: state.isPaused
                      ? Icons.play_arrow_rounded
                      : Icons.pause_rounded,
                  tooltip:
                      state.isPaused ? 'Resume receiving' : 'Pause receiving',
                  onTap: _server.togglePauseIncoming,
                  size: 48,
                  iconSize: 23,
                ),
                const SizedBox(width: 22),
                _TransferActionCircleButton(
                  icon: Icons.close_rounded,
                  tooltip: 'Cancel receiving',
                  onTap: _server.cancelIncoming,
                  isDestructive: true,
                  size: 48,
                  iconSize: 23,
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildIncomingToast(GlassPalette palette, IncomingState state) {
    return _FrostedGlassCard(
      palette: palette,
      elevated: true,
      radius: 20,
      padding: const EdgeInsets.all(16),
      child: switch (state) {
        IncomingReceiving() => Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      'Receiving ${state.fileName}',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        color: palette.textPrimary,
                        fontSize: 14,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Text(
                    state.isPaused
                        ? '${(state.progress * 100).toInt()}% • Paused'
                        : '${(state.progress * 100).toInt()}% • ${state.speedMBps.toStringAsFixed(1)} MB/s',
                    style: TextStyle(
                      color: state.isPaused
                          ? const Color(0xFFFFD60A)
                          : palette.successTint,
                      fontSize: 13,
                      fontWeight: FontWeight.w700,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              _DataFlowBridge(
                animation: _orbRingController,
                hasWifi: state.hasWifi,
                hasUsb: state.hasUsb,
                isReceiving: true,
                isPaused: state.isPaused,
                accentColor: state.isPaused
                    ? const Color(0xFFFFD60A)
                    : palette.successTint,
              ),
              const SizedBox(height: 10),
              ClipRRect(
                borderRadius: BorderRadius.circular(99),
                child: LinearProgressIndicator(
                  value: state.progress,
                  minHeight: 6,
                  color: state.isPaused
                      ? const Color(0xFFFFD60A)
                      : palette.successTint,
                  backgroundColor: Colors.white.withValues(alpha: 0.16),
                ),
              ),
              const SizedBox(height: 12),
              Row(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  _TransferActionCircleButton(
                    icon: state.isPaused
                        ? Icons.play_arrow_rounded
                        : Icons.pause_rounded,
                    tooltip: state.isPaused
                        ? 'Resume receiving'
                        : 'Pause receiving',
                    onTap: _server.togglePauseIncoming,
                    size: 40,
                    iconSize: 20,
                  ),
                  const SizedBox(width: 16),
                  _TransferActionCircleButton(
                    icon: Icons.close_rounded,
                    tooltip: 'Cancel receiving',
                    onTap: _server.cancelIncoming,
                    isDestructive: true,
                    size: 40,
                    iconSize: 20,
                  ),
                ],
              ),
            ],
          ),
        IncomingCompleted() => Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      state.fileName,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        color: palette.textPrimary,
                        fontSize: 14,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    Text(
                      'Saved to $_saveFolderLabel • ${_formatBytes(state.totalBytes)}',
                      style: TextStyle(
                        color: palette.successTint,
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 10),
              FilledButton.icon(
                onPressed: () => _openReceivedFile(state.filePath),
                style: FilledButton.styleFrom(
                  backgroundColor: Colors.white,
                  foregroundColor: Colors.black,
                  shape: const StadiumBorder(),
                ),
                icon: const Icon(Icons.open_in_new_rounded, size: 16),
                label: const Text('Open'),
              ),
              IconButton(
                onPressed: _server.dismissIncoming,
                icon: Icon(Icons.close_rounded,
                    color: palette.textSecondary, size: 18),
              ),
            ],
          ),
        IncomingFailed() => Row(
            children: [
              Expanded(
                child: Text(
                  'Failed: ${state.fileName} — ${state.error}',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: palette.errorTint, fontSize: 13),
                ),
              ),
              IconButton(
                onPressed: _server.dismissIncoming,
                icon: Icon(Icons.close_rounded,
                    color: palette.textSecondary, size: 18),
              ),
            ],
          ),
        IncomingCancelled() => Row(
            children: [
              Icon(Icons.cancel_rounded, color: palette.errorTint, size: 18),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  'File transfer cancelled • ${state.fileName}',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    color: palette.textPrimary,
                    fontSize: 13.5,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
              IconButton(
                onPressed: _server.dismissIncoming,
                icon: Icon(Icons.close_rounded,
                    color: palette.textSecondary, size: 18),
              ),
            ],
          ),
        IncomingHidden() => const SizedBox.shrink(),
      },
    );
  }

  String _formatBytes(int bytes) {
    if (bytes < 1024) return '$bytes B';
    final kb = bytes / 1024.0;
    if (kb < 1024) return '${kb.toStringAsFixed(1)} KB';
    final mb = kb / 1024.0;
    if (mb < 1024) return '${mb.toStringAsFixed(1)} MB';
    return '${(mb / 1024.0).toStringAsFixed(2)} GB';
  }
}

class _ControlCenterStatusTile extends StatelessWidget {
  const _ControlCenterStatusTile({
    required this.label,
    required this.active,
    required this.activeColor,
    required this.icon,
    required this.palette,
    this.onTap,
    this.onInfoTap,
  });

  final String label;
  final bool active;
  final Color activeColor;
  final IconData icon;
  final GlassPalette palette;
  final VoidCallback? onTap;
  final VoidCallback? onInfoTap;

  @override
  Widget build(BuildContext context) {
    final bg = active
        ? Colors.white.withValues(alpha: 0.15)
        : Colors.white.withValues(alpha: 0.06);
    final borderColor = active
        ? activeColor.withValues(alpha: 0.65)
        : palette.glassBorder;
    final iconBg = active
        ? activeColor
        : (palette.isDark
            ? Colors.white.withValues(alpha: 0.16)
            : Colors.black.withValues(alpha: 0.10));
    final textColor = active ? palette.textPrimary : palette.textSecondary;

    return InkWell(
      borderRadius: BorderRadius.circular(22),
      onTap: onTap,
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 200),
        curve: Curves.easeOutCubic,
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 11),
        decoration: BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: active
                ? (palette.isDark
                    ? const [Color(0xFF282F2B), Color(0xFF1D221F)]
                    : const [Color(0xFFFFFFFF), Color(0xFFEAFBF0)])
                : (palette.isDark
                    ? const [Color(0xFF26272C), Color(0xFF1C1D21)]
                    : const [Color(0xFFFFFFFF), Color(0xFFF1F2F6)]),
          ),
          borderRadius: BorderRadius.circular(22),
          border: Border.all(
            color: active
                ? activeColor.withValues(alpha: 0.45)
                : (palette.isDark
                    ? Colors.white.withValues(alpha: 0.20)
                    : Colors.white),
            width: 0.8,
          ),
          boxShadow: [
            BoxShadow(
              color: active
                  ? activeColor.withValues(alpha: 0.28)
                  : palette.accent.withValues(alpha: palette.isDark ? 0.10 : 0.06),
              blurRadius: active ? 16 : 12,
            ),
            BoxShadow(
              color: Colors.black.withValues(alpha: palette.isDark ? 0.35 : 0.08),
              blurRadius: 8,
              offset: const Offset(0, 4),
            ),
          ],
        ),
        child: Row(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Container(
              width: 26,
              height: 26,
              decoration: BoxDecoration(
                color: iconBg,
                shape: BoxShape.circle,
              ),
              child: Icon(
                icon,
                size: 15,
                color: active ? Colors.white : palette.textPrimary,
              ),
            ),
            const SizedBox(width: 7),
            Flexible(
              child: Text(
                label,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  color: textColor,
                  fontSize: 13,
                  fontWeight: FontWeight.w700,
                  letterSpacing: -0.2,
                ),
              ),
            ),
            if (onInfoTap != null) ...[
              const SizedBox(width: 5),
              InkWell(
                borderRadius: BorderRadius.circular(99),
                onTap: onInfoTap,
                child: Container(
                  width: 20,
                  height: 20,
                  decoration: BoxDecoration(
                    color: palette.isDark
                        ? Colors.white.withValues(alpha: 0.08)
                        : Colors.black.withValues(alpha: 0.05),
                    shape: BoxShape.circle,
                  ),
                  child: Icon(
                    Icons.info_outline_rounded,
                    size: 12,
                    color: palette.textSecondary,
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _ChannelSpeedSplitRow extends StatelessWidget {
  const _ChannelSpeedSplitRow({
    required this.hasWifi,
    required this.hasUsb,
    required this.wifiMBps,
    required this.usbMBps,
    required this.isPaused,
    required this.palette,
  });

  final bool hasWifi;
  final bool hasUsb;
  final double wifiMBps;
  final double usbMBps;
  final bool isPaused;
  final GlassPalette palette;

  @override
  Widget build(BuildContext context) {
    if (!(hasWifi && hasUsb) && wifiMBps <= 0.05 && usbMBps <= 0.05) {
      return const SizedBox.shrink();
    }
    return Padding(
      padding: const EdgeInsets.only(top: 2),
      child: Wrap(
        spacing: 8,
        runSpacing: 6,
        alignment: WrapAlignment.center,
        children: [
          if (hasWifi || wifiMBps > 0.05)
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3.5),
              decoration: BoxDecoration(
                color: palette.wifiTint.withValues(alpha: 0.16),
                borderRadius: BorderRadius.circular(99),
                border: Border.all(
                  color: palette.wifiTint.withValues(alpha: 0.50),
                  width: 0.9,
                ),
              ),
              child: Text(
                isPaused
                    ? 'Wi-Fi Paused'
                    : 'Wi-Fi ${wifiMBps.toStringAsFixed(1)} MB/s',
                style: TextStyle(
                  color: palette.isDark
                      ? const Color(0xFF9CD9FF)
                      : palette.wifiTint,
                  fontSize: 11.5,
                  fontWeight: FontWeight.w700,
                  fontFeatures: const [FontFeature.tabularFigures()],
                ),
              ),
            ),
          if (hasUsb || usbMBps > 0.05)
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3.5),
              decoration: BoxDecoration(
                color: palette.adbTint.withValues(alpha: 0.16),
                borderRadius: BorderRadius.circular(99),
                border: Border.all(
                  color: palette.adbTint.withValues(alpha: 0.50),
                  width: 0.9,
                ),
              ),
              child: Text(
                isPaused
                    ? 'USB Paused'
                    : 'USB ${usbMBps.toStringAsFixed(1)} MB/s',
                style: TextStyle(
                  color: palette.isDark
                      ? const Color(0xFF88F0AA)
                      : palette.adbTint,
                  fontSize: 11.5,
                  fontWeight: FontWeight.w700,
                  fontFeatures: const [FontFeature.tabularFigures()],
                ),
              ),
            ),
        ],
      ),
    );
  }
}

class _Peer3DCircularOrb extends StatefulWidget {
  const _Peer3DCircularOrb({
    required this.peer,
    required this.transfer,
    required this.palette,
    required this.ringAnimation,
    this.isReceiveMode = false,
    required this.onTap,
    required this.onDropFiles,
    required this.onTogglePause,
    required this.onCancel,
  });

  final PeerDevice peer;
  final OutgoingTransfer? transfer;
  final GlassPalette palette;
  final Animation<double> ringAnimation;
  final bool isReceiveMode;
  final VoidCallback onTap;
  final ValueChanged<List<String>> onDropFiles;
  final VoidCallback onTogglePause;
  final VoidCallback onCancel;

  @override
  State<_Peer3DCircularOrb> createState() => _Peer3DCircularOrbState();
}

class _Peer3DCircularOrbState extends State<_Peer3DCircularOrb> {
  bool _dragging = false;
  bool _hovered = false;

  @override
  Widget build(BuildContext context) {
    final isAdb = widget.peer.transport == TransportType.usbAdb;
    final isDual = widget.peer.transport == TransportType.dual;
    final accentColor = isDual
        ? const Color(0xFF30D158)
        : (isAdb ? widget.palette.adbTint : widget.palette.wifiTint);
    final isWindows = widget.peer.platform.toLowerCase() == 'windows';

    return DropTarget(
      onDragEntered: (_) => setState(() => _dragging = true),
      onDragExited: (_) => setState(() => _dragging = false),
      onDragDone: (details) {
        setState(() => _dragging = false);
        final paths = details.files.map((f) => f.path).toList();
        if (paths.isNotEmpty) {
          widget.onDropFiles(paths);
        }
      },
      child: MouseRegion(
        onEnter: (_) => setState(() => _hovered = true),
        onExit: (_) => setState(() => _hovered = false),
        cursor: SystemMouseCursors.click,
        child: GestureDetector(
          onTap: widget.transfer == null ? widget.onTap : null,
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              SizedBox(
                width: 248,
                height: 248,
                child: Stack(
                  alignment: Alignment.center,
                  children: [
                    // 60fps RepaintBoundary AirDrop-style & Orbital transfer rings
                    RepaintBoundary(
                      child: SizedBox(
                        width: 248,
                        height: 248,
                        child: AnimatedBuilder(
                          animation: widget.ringAnimation,
                          builder: (context, _) {
                            final activeTransfer = widget.transfer;
                            final isPaused = activeTransfer?.isPaused ?? false;
                            final animProgress = isPaused
                                ? 0.0
                                : widget.ringAnimation.value;
                            return CustomPaint(
                              painter: _OrbPulseRingPainter(
                                progress: animProgress,
                                color: isPaused
                                    ? const Color(0xFFFFD60A)
                                    : accentColor,
                                transferProgress: activeTransfer?.progress,
                                isPaused: isPaused,
                              ),
                            );
                          },
                        ),
                      ),
                    ),
                    // Crisp 3D Glass Sphere with Liquid Wave fill during transfer
                    AnimatedScale(
                      scale: _dragging ? 1.06 : (_hovered ? 1.03 : 1.0),
                      duration: const Duration(milliseconds: 180),
                      curve: Curves.easeOutCubic,
                      child: Container(
                        width: 198,
                        height: 198,
                        decoration: BoxDecoration(
                          shape: BoxShape.circle,
                          gradient: RadialGradient(
                            center: const Alignment(-0.32, -0.36),
                            radius: 0.95,
                            colors: widget.palette.isDark
                                ? [
                                    Colors.white.withValues(alpha: 0.28),
                                    Colors.white.withValues(alpha: 0.12),
                                    const Color(0xFF111114),
                                  ]
                                : [
                                    Colors.white,
                                    const Color(0xFFF4F4F8),
                                    const Color(0xFFE4E4EC),
                                  ],
                            stops: const [0.0, 0.55, 1.0],
                          ),
                          border: Border.all(
                            color: _dragging
                                ? accentColor
                                : (widget.palette.isDark
                                    ? Colors.white.withValues(alpha: 0.36)
                                    : Colors.white),
                            width: _dragging ? 2.4 : 1.6,
                          ),
                          boxShadow: [
                            BoxShadow(
                              color: accentColor.withValues(
                                alpha: widget.transfer != null
                                    ? 0.34
                                    : (_dragging ? 0.38 : 0.18),
                              ),
                              blurRadius:
                                  widget.transfer != null || _dragging ? 28 : 22,
                              offset: const Offset(0, 8),
                            ),
                          ],
                        ),
                        child: Stack(
                          alignment: Alignment.center,
                          children: [
                            if (widget.transfer != null)
                              ClipOval(
                                child: RepaintBoundary(
                                  child: SizedBox(
                                    width: 194,
                                    height: 194,
                                    child: AnimatedBuilder(
                                      animation: widget.ringAnimation,
                                      builder: (context, _) {
                                        final t = widget.transfer!;
                                        final waveColor = t.isPaused
                                            ? const Color(0xFFFFD60A)
                                            : accentColor;
                                        return CustomPaint(
                                          painter: _LiquidWavePainter(
                                            phase: t.isPaused
                                                ? 0.0
                                                : widget.ringAnimation.value,
                                            fillFraction: t.progress,
                                            color: waveColor,
                                          ),
                                        );
                                      },
                                    ),
                                  ),
                                ),
                              ),
                            if (widget.transfer != null)
                              Padding(
                                padding:
                                    const EdgeInsets.symmetric(horizontal: 14),
                                child: Column(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Icon(
                                      isWindows
                                          ? Icons.laptop_mac_rounded
                                          : Icons.smartphone_rounded,
                                      size: 30,
                                      color: widget.palette.isDark
                                          ? Colors.white
                                          : accentColor,
                                    ),
                                    const SizedBox(height: 4),
                                    Text(
                                      'Sending',
                                      style: TextStyle(
                                        color: widget.palette.isDark
                                            ? Colors.white
                                            : widget.palette.textPrimary,
                                        fontSize: 15,
                                        fontWeight: FontWeight.w800,
                                      ),
                                    ),
                                    const SizedBox(height: 2),
                                    Text(
                                      widget.transfer!.isPaused
                                          ? 'Paused'
                                          : '${widget.transfer!.speedMBps.toStringAsFixed(1)} MB/s',
                                      style: TextStyle(
                                        color: widget.transfer!.isPaused
                                            ? const Color(0xFFFFD60A)
                                            : (widget.palette.isDark
                                                ? Colors.white
                                                : widget.palette.textPrimary),
                                        fontSize: 19,
                                        fontWeight: FontWeight.w800,
                                        fontFeatures: const [
                                          FontFeature.tabularFigures(),
                                        ],
                                      ),
                                    ),
                                    const SizedBox(height: 7),
                                    Container(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 10,
                                        vertical: 3.5,
                                      ),
                                      decoration: BoxDecoration(
                                        color: accentColor,
                                        borderRadius: BorderRadius.circular(99),
                                      ),
                                      child: Text(
                                        widget.peer.transport.badgeLabel,
                                        style: const TextStyle(
                                          color: Colors.white,
                                          fontSize: 10.5,
                                          fontWeight: FontWeight.w700,
                                        ),
                                      ),
                                    ),
                                  ],
                                ),
                              )
                            else
                              Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Container(
                                    width: 60,
                                    height: 60,
                                    decoration: BoxDecoration(
                                      gradient: LinearGradient(
                                        begin: Alignment.topLeft,
                                        end: Alignment.bottomRight,
                                        colors: [
                                          accentColor.withValues(alpha: 0.30),
                                          accentColor.withValues(alpha: 0.14),
                                        ],
                                      ),
                                      borderRadius: BorderRadius.circular(18),
                                      border: Border.all(
                                        color: accentColor.withValues(alpha: 0.65),
                                        width: 0.9,
                                      ),
                                      boxShadow: [
                                        BoxShadow(
                                          color: accentColor.withValues(alpha: 0.36),
                                          blurRadius: 16,
                                        ),
                                      ],
                                    ),
                                    child: Icon(
                                      isWindows
                                          ? Icons.laptop_mac_rounded
                                          : Icons.smartphone_rounded,
                                      size: 34,
                                      color: widget.palette.isDark
                                          ? Colors.white
                                          : accentColor,
                                    ),
                                  ),
                                  const SizedBox(height: 12),
                                  Container(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 12,
                                      vertical: 4.5,
                                    ),
                                    decoration: BoxDecoration(
                                      color: accentColor,
                                      borderRadius: BorderRadius.circular(99),
                                      boxShadow: [
                                        BoxShadow(
                                          color: accentColor.withValues(alpha: 0.42),
                                          blurRadius: 10,
                                        ),
                                      ],
                                    ),
                                    child: Text(
                                      widget.peer.transport.badgeLabel,
                                      style: const TextStyle(
                                        color: Colors.white,
                                        fontSize: 11,
                                        fontWeight: FontWeight.w700,
                                        letterSpacing: 0.1,
                                      ),
                                    ),
                                  ),
                                ],
                              ),
                          ],
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              Text(
                widget.peer.name,
                style: TextStyle(
                  color: widget.palette.textPrimary,
                  fontSize: 19,
                  fontWeight: FontWeight.w700,
                  letterSpacing: -0.4,
                ),
              ),
              const SizedBox(height: 4),
              if (widget.transfer == null)
                Text(
                  widget.isReceiveMode
                      ? 'Ready to receive from ${widget.peer.name}'
                      : (_dragging
                          ? 'Drop to send immediately'
                          : 'Drop files or click to send'),
                  textAlign: TextAlign.center,
                  style: TextStyle(
                    color: widget.isReceiveMode
                        ? widget.palette.successTint
                        : (_dragging
                            ? accentColor
                            : widget.palette.textSecondary),
                    fontSize: 13,
                    fontWeight: FontWeight.w600,
                  ),
                )
              else ...[
                const SizedBox(height: 6),
                Builder(
                  builder: (context) {
                    final t = widget.transfer!;
                    final remBytes = (t.totalBytes - t.bytesSent).clamp(0, 1 << 60);
                    final rightLabel = t.totalBytes > 0
                        ? '${_formatBytesShort(t.bytesSent)} / ${_formatBytesShort(t.totalBytes)}'
                        : '';
                    final centerLabel = _formatEta(remBytes, t.speedMBps, t.isPaused);
                    return _LiquidCapsuleProgressBar(
                      progress: t.progress,
                      label: rightLabel,
                      centerLabel: centerLabel,
                      accentColor: t.isPaused
                          ? const Color(0xFFFFD60A)
                          : accentColor,
                      isPaused: t.isPaused,
                    );
                  },
                ),
                const SizedBox(height: 10),
                _ChannelSpeedSplitRow(
                  hasWifi: widget.peer.transport == TransportType.wifiMdns ||
                      widget.peer.transport == TransportType.dual,
                  hasUsb: widget.peer.transport == TransportType.usbAdb ||
                      widget.peer.transport == TransportType.dual,
                  wifiMBps: widget.transfer!.wifiSpeedMBps,
                  usbMBps: widget.transfer!.usbSpeedMBps,
                  isPaused: widget.transfer!.isPaused,
                  palette: widget.palette,
                ),
                const SizedBox(height: 8),
                _DataFlowBridge(
                  animation: widget.ringAnimation,
                  hasWifi: widget.peer.transport == TransportType.wifiMdns ||
                      widget.peer.transport == TransportType.dual,
                  hasUsb: widget.peer.transport == TransportType.usbAdb ||
                      widget.peer.transport == TransportType.dual,
                  isReceiving: false,
                  isPaused: widget.transfer!.isPaused,
                  accentColor: widget.transfer!.isPaused
                      ? const Color(0xFFFFD60A)
                      : accentColor,
                ),
                const SizedBox(height: 12),
                Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    _TransferActionCircleButton(
                      icon: widget.transfer!.isPaused
                          ? Icons.play_arrow_rounded
                          : Icons.pause_rounded,
                      tooltip: widget.transfer!.isPaused
                          ? 'Resume transfer'
                          : 'Pause transfer',
                      onTap: widget.onTogglePause,
                      size: 48,
                      iconSize: 23,
                    ),
                    const SizedBox(width: 22),
                    _TransferActionCircleButton(
                      icon: Icons.close_rounded,
                      tooltip: 'Cancel transfer',
                      onTap: widget.onCancel,
                      isDestructive: true,
                      size: 48,
                      iconSize: 23,
                    ),
                  ],
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

class _SmartphoneGraphic extends StatelessWidget {
  const _SmartphoneGraphic({required this.accentColor});

  final Color accentColor;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: 44,
      height: 70,
      padding: const EdgeInsets.all(3),
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(12),
        gradient: const LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: [Color(0xFF52525B), Color(0xFF18181B)],
        ),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withValues(alpha: 0.35),
            blurRadius: 10,
            offset: const Offset(0, 4),
          ),
        ],
        border: Border.all(
          color: Colors.white.withValues(alpha: 0.42),
          width: 1.0,
        ),
      ),
      child: Container(
        decoration: BoxDecoration(
          borderRadius: BorderRadius.circular(8.5),
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [
              accentColor.withValues(alpha: 0.90),
              const Color(0xFF18181B),
            ],
          ),
        ),
        child: Stack(
          alignment: Alignment.center,
          children: [
            Positioned(
              top: 4,
              child: Container(
                width: 14,
                height: 3.5,
                decoration: BoxDecoration(
                  color: Colors.black.withValues(alpha: 0.85),
                  borderRadius: BorderRadius.circular(99),
                ),
              ),
            ),
            const Icon(
              Icons.arrow_upward_rounded,
              size: 18,
              color: Colors.white,
            ),
          ],
        ),
      ),
    );
  }
}

class _LiquidCapsuleProgressBar extends StatelessWidget {
  const _LiquidCapsuleProgressBar({
    required this.progress,
    required this.label,
    required this.accentColor,
    this.centerLabel = '',
    this.isPaused = false,
  });

  final double progress;
  final String label;
  final String centerLabel;
  final Color accentColor;
  final bool isPaused;

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);
    final pct = (progress.clamp(0.0, 1.0) * 100).toInt();

    return Container(
      width: 380,
      height: 44,
      padding: const EdgeInsets.all(3),
      decoration: BoxDecoration(
        color: palette.isDark
            ? const Color(0x991C1D21)
            : Colors.white.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(99),
        border: Border.all(
          color: palette.isDark
              ? Colors.white.withValues(alpha: 0.22)
              : Colors.black.withValues(alpha: 0.08),
          width: 1.0,
        ),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withValues(alpha: palette.isDark ? 0.35 : 0.08),
            blurRadius: 12,
            offset: const Offset(0, 4),
          ),
        ],
      ),
      child: Stack(
        alignment: Alignment.centerLeft,
        children: [
          FractionallySizedBox(
            widthFactor: progress.clamp(0.06, 1.0),
            heightFactor: 1.0,
            child: Container(
              decoration: BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topLeft,
                  end: Alignment.bottomRight,
                  colors: [
                    accentColor.withValues(alpha: 0.88),
                    accentColor.withValues(alpha: 0.56),
                  ],
                ),
                borderRadius: BorderRadius.circular(99),
                boxShadow: [
                  BoxShadow(
                    color: accentColor.withValues(alpha: 0.35),
                    blurRadius: 10,
                  ),
                ],
              ),
            ),
          ),
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 14),
            child: Stack(
              alignment: Alignment.center,
              children: [
                Align(
                  alignment: Alignment.centerLeft,
                  child: Text(
                    '$pct%',
                    style: TextStyle(
                      color: palette.isDark ? Colors.white : palette.textPrimary,
                      fontSize: 13.5,
                      fontWeight: FontWeight.w800,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ),
                if (centerLabel.isNotEmpty)
                  Align(
                    alignment: Alignment.center,
                    child: Text(
                      centerLabel,
                      style: TextStyle(
                        color: palette.isDark ? Colors.white : palette.textPrimary,
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                        fontFeatures: const [FontFeature.tabularFigures()],
                      ),
                    ),
                  ),
                if (label.isNotEmpty)
                  Align(
                    alignment: Alignment.centerRight,
                    child: Text(
                      label,
                      style: TextStyle(
                        color: palette.isDark ? Colors.white : palette.textPrimary,
                        fontSize: 12,
                        fontWeight: FontWeight.w600,
                        fontFeatures: const [FontFeature.tabularFigures()],
                      ),
                    ),
                  ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _FrostedGlassCard extends StatelessWidget {
  const _FrostedGlassCard({
    required this.palette,
    required this.child,
    this.radius = 20,
    this.padding = EdgeInsets.zero,
    this.elevated = false,
  });

  final GlassPalette palette;
  final Widget child;
  final double radius;
  final EdgeInsetsGeometry padding;
  final bool elevated;

  @override
  Widget build(BuildContext context) {
    return Container(
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(radius),
        boxShadow: [
          BoxShadow(
            color: palette.accent.withValues(alpha: palette.isDark ? 0.14 : 0.10),
            blurRadius: 28,
            spreadRadius: 1,
          ),
          BoxShadow(
            color: Colors.black.withValues(alpha: palette.isDark ? 0.42 : 0.08),
            blurRadius: 18,
            offset: const Offset(0, 8),
          ),
        ],
      ),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(radius),
        child: BackdropFilter(
          filter: ImageFilter.blur(sigmaX: 22.0, sigmaY: 22.0),
          child: CustomPaint(
            painter: _SpecularRimPainter(
              radius: radius,
              isDark: palette.isDark,
              accent: palette.accent,
            ),
            child: Container(
              padding: padding,
              decoration: BoxDecoration(
                color: elevated
                    ? palette.glassSurfaceElevated
                    : palette.glassSurface,
                borderRadius: BorderRadius.circular(radius),
              ),
              child: child,
            ),
          ),
        ),
      ),
    );
  }
}

class _SpecularRimPainter extends CustomPainter {
  const _SpecularRimPainter({
    required this.radius,
    required this.isDark,
    required this.accent,
  });

  final double radius;
  final bool isDark;
  final Color accent;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    final rrect = RRect.fromRectAndRadius(rect, Radius.circular(radius));
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 0.85
      ..shader = LinearGradient(
        begin: Alignment.topLeft,
        end: Alignment.bottomRight,
        colors: isDark
            ? [
                Colors.white.withValues(alpha: 0.42),
                accent.withValues(alpha: 0.24),
                Colors.white.withValues(alpha: 0.24),
              ]
            : [
                Colors.white,
                accent.withValues(alpha: 0.18),
                Colors.white.withValues(alpha: 0.72),
              ],
      ).createShader(rect);
    canvas.drawRRect(rrect, paint);
  }

  @override
  bool shouldRepaint(_SpecularRimPainter oldDelegate) =>
      oldDelegate.radius != radius ||
      oldDelegate.isDark != isDark ||
      oldDelegate.accent != accent;
}

class _StaticAmbientPainter extends CustomPainter {
  const _StaticAmbientPainter({required this.palette});

  final GlassPalette palette;

  @override
  void paint(Canvas canvas, Size size) {
    void drawBlob(Offset center, double radius, Color color) {
      final paint = Paint()
        ..shader = RadialGradient(
          colors: [color, Colors.transparent],
        ).createShader(Rect.fromCircle(center: center, radius: radius));
      canvas.drawCircle(center, radius, paint);
    }

    final w = size.width;
    final h = size.height;
    drawBlob(Offset(w * 0.22, h * 0.18), w * 0.55, palette.blobPrimary);
    drawBlob(Offset(w * 0.82, h * 0.36), w * 0.50, palette.blobSecondary);
    drawBlob(Offset(w * 0.48, h * 0.84), w * 0.55, palette.blobTertiary);
  }

  @override
  bool shouldRepaint(_StaticAmbientPainter oldDelegate) => false;
}

class _DataFlowBridge extends StatelessWidget {
  const _DataFlowBridge({
    required this.animation,
    required this.hasWifi,
    required this.hasUsb,
    required this.isReceiving,
    required this.isPaused,
    required this.accentColor,
  });

  final Animation<double> animation;
  final bool hasWifi;
  final bool hasUsb;
  final bool isReceiving;
  final bool isPaused;
  final Color accentColor;

  @override
  Widget build(BuildContext context) {
    final showWifi = hasWifi || !hasUsb;
    final showUsb = hasUsb;
    final leftIcon = isReceiving
        ? Icons.smartphone_rounded
        : Icons.laptop_mac_rounded;
    final rightIcon = isReceiving
        ? Icons.laptop_mac_rounded
        : Icons.smartphone_rounded;

    return Container(
      width: 340,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 11),
      decoration: BoxDecoration(
        color: Colors.white.withValues(alpha: 0.08),
        borderRadius: BorderRadius.circular(22),
        border: Border.all(
          color: Colors.white.withValues(alpha: 0.18),
          width: 1.1,
        ),
      ),
      child: Row(
        children: [
          _BridgeNodeIcon(icon: leftIcon, active: !isReceiving, color: accentColor),
          Expanded(
            child: SizedBox(
              height: showWifi && showUsb ? 68 : 44,
              child: RepaintBoundary(
                child: AnimatedBuilder(
                  animation: animation,
                  builder: (context, _) => CustomPaint(
                    painter: _DataFlowBridgePainter(
                      progress: isPaused ? 0.0 : animation.value,
                      hasWifi: showWifi,
                      hasUsb: showUsb,
                      isPaused: isPaused,
                      color: accentColor,
                    ),
                    child: Column(
                      mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                      children: [
                        if (showWifi)
                          _LaneLabelPill(
                            icon: Icons.wifi_rounded,
                            label: 'Wi-Fi',
                            color: isPaused
                                ? const Color(0xFFFFD60A)
                                : const Color(0xFF0A84FF),
                          ),
                        if (showUsb)
                          _LaneLabelPill(
                            icon: Icons.usb_rounded,
                            label: 'USB Cable',
                            color: isPaused
                                ? const Color(0xFFFFD60A)
                                : const Color(0xFF30D158),
                          ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
          _BridgeNodeIcon(icon: rightIcon, active: isReceiving, color: accentColor),
        ],
      ),
    );
  }
}

class _BridgeNodeIcon extends StatelessWidget {
  const _BridgeNodeIcon({
    required this.icon,
    required this.active,
    required this.color,
  });

  final IconData icon;
  final bool active;
  final Color color;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: 38,
      height: 38,
      decoration: BoxDecoration(
        color: active
            ? color.withValues(alpha: 0.24)
            : Colors.white.withValues(alpha: 0.11),
        shape: BoxShape.circle,
        border: Border.all(
          color: active
              ? color.withValues(alpha: 0.70)
              : Colors.white.withValues(alpha: 0.25),
        ),
      ),
      child: Icon(icon, size: 20, color: Colors.white),
    );
  }
}

class _LaneLabelPill extends StatelessWidget {
  const _LaneLabelPill({
    required this.icon,
    required this.label,
    required this.color,
  });

  final IconData icon;
  final String label;
  final Color color;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 3),
      decoration: BoxDecoration(
        color: const Color(0xFF0D0D10).withValues(alpha: 0.90),
        borderRadius: BorderRadius.circular(99),
        border: Border.all(color: color.withValues(alpha: 0.70), width: 1.1),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(icon, size: 13, color: color),
          const SizedBox(width: 5),
          Text(
            label,
            style: const TextStyle(
              color: Colors.white,
              fontSize: 11.5,
              fontWeight: FontWeight.w700,
            ),
          ),
        ],
      ),
    );
  }
}

class _DataFlowBridgePainter extends CustomPainter {
  const _DataFlowBridgePainter({
    required this.progress,
    required this.hasWifi,
    required this.hasUsb,
    required this.isPaused,
    required this.color,
  });

  final double progress;
  final bool hasWifi;
  final bool hasUsb;
  final bool isPaused;
  final Color color;

  void _drawLane(Canvas canvas, Size size, double y, double curveOffset, Color laneColor) {
    final path = Path()
      ..moveTo(4, size.height / 2)
      ..quadraticBezierTo(size.width / 2, y + curveOffset, size.width - 4, size.height / 2);

    canvas.drawPath(
      path,
      Paint()
        ..color = laneColor.withValues(alpha: isPaused ? 0.25 : 0.45)
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2.0,
    );

    if (isPaused) return;
    final metrics = path.computeMetrics().toList();
    if (metrics.isEmpty) return;
    final metric = metrics.first;
    const bitCount = 9;
    final slowProgress = progress;
    for (int i = 0; i < bitCount; i++) {
      final t = (slowProgress + i / bitCount) % 1.0;
      final pos = metric.getTangentForOffset(metric.length * t)?.position;
      if (pos != null) {
        final bitChar = (i % 2 == 0) ? '1' : '0';
        canvas.drawCircle(
          pos,
          7.5,
          Paint()..color = laneColor.withValues(alpha: 0.28),
        );
        final tp = TextPainter(
          text: TextSpan(
            text: bitChar,
            style: const TextStyle(
              color: Colors.white,
              fontSize: 11,
              fontWeight: FontWeight.w800,
              fontFamily: 'Consolas',
            ),
          ),
          textDirection: TextDirection.ltr,
        )..layout();
        tp.paint(canvas, Offset(pos.dx - tp.width / 2, pos.dy - tp.height / 2));
      }
    }
  }

  @override
  void paint(Canvas canvas, Size size) {
    final laneColor = isPaused ? const Color(0xFFFFD60A) : color;
    if (hasWifi && hasUsb) {
      _drawLane(canvas, size, size.height * 0.22, -10, const Color(0xFF0A84FF));
      _drawLane(canvas, size, size.height * 0.78, 10, const Color(0xFF30D158));
    } else if (hasWifi) {
      _drawLane(canvas, size, size.height * 0.5, -12, laneColor);
    } else if (hasUsb) {
      _drawLane(canvas, size, size.height * 0.5, 12, const Color(0xFF30D158));
    }
  }

  @override
  bool shouldRepaint(_DataFlowBridgePainter oldDelegate) =>
      oldDelegate.progress != progress ||
      oldDelegate.hasWifi != hasWifi ||
      oldDelegate.hasUsb != hasUsb ||
      oldDelegate.isPaused != isPaused ||
      oldDelegate.color != color;
}

class _TransferActionCircleButton extends StatelessWidget {
  const _TransferActionCircleButton({
    required this.icon,
    required this.tooltip,
    required this.onTap,
    this.isDestructive = false,
    this.size = 44,
    this.iconSize = 22,
  });

  final IconData icon;
  final String tooltip;
  final VoidCallback onTap;
  final bool isDestructive;
  final double size;
  final double iconSize;

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);
    final fg = isDestructive ? const Color(0xFFFF453A) : palette.textPrimary;

    return Tooltip(
      message: tooltip,
      child: InkWell(
        borderRadius: BorderRadius.circular(99),
        onTap: onTap,
        child: Container(
          width: size,
          height: size,
          decoration: BoxDecoration(
            gradient: LinearGradient(
              begin: Alignment.topCenter,
              end: Alignment.bottomCenter,
              colors: isDestructive
                  ? (palette.isDark
                      ? const [Color(0xFF471B1E), Color(0xFF2B1113)]
                      : const [Color(0xFFFFE5E4), Color(0xFFFCD2CF)])
                  : (palette.isDark
                      ? const [Color(0xFF34353B), Color(0xFF222327)]
                      : const [Color(0xFFFFFFFF), Color(0xFFE5E7EB)]),
            ),
            shape: BoxShape.circle,
            border: Border.all(
              color: isDestructive
                  ? const Color(0xFFFF453A).withValues(alpha: 0.45)
                  : (palette.isDark
                      ? Colors.white.withValues(alpha: 0.28)
                      : Colors.white),
              width: 0.8,
            ),
            boxShadow: [
              BoxShadow(
                color: isDestructive
                    ? const Color(0xFFFF453A).withValues(alpha: 0.26)
                    : palette.accent.withValues(alpha: palette.isDark ? 0.18 : 0.10),
                blurRadius: 14,
              ),
              BoxShadow(
                color: Colors.black.withValues(alpha: palette.isDark ? 0.38 : 0.12),
                blurRadius: 10,
                offset: const Offset(0, 4),
              ),
            ],
          ),
          child: Icon(icon, size: iconSize, color: fg),
        ),
      ),
    );
  }
}

class _LiquidWavePainter extends CustomPainter {
  const _LiquidWavePainter({
    required this.phase,
    required this.fillFraction,
    required this.color,
  });

  final double phase;
  final double fillFraction;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final level = fillFraction.clamp(0.03, 1.0);
    final baseY = size.height * (1.0 - level);

    void drawWave(double amp, double speedMul, double phaseShift, double alpha) {
      final path = Path()..moveTo(0, size.height);
      final shift = phase * math.pi * 2 * speedMul + phaseShift;
      for (double x = 0; x <= size.width; x += 3) {
        final y = baseY +
            math.sin((x / size.width) * math.pi * 2 + shift) * amp;
        path.lineTo(x, y);
      }
      path.lineTo(size.width, size.height);
      path.close();
      canvas.drawPath(
        path,
        Paint()..color = color.withValues(alpha: alpha),
      );
    }

    drawWave(6.5, 1.0, 0.0, 0.24);
    drawWave(5.0, -1.0, 1.8, 0.34);
  }

  @override
  bool shouldRepaint(_LiquidWavePainter oldDelegate) =>
      oldDelegate.phase != phase ||
      oldDelegate.fillFraction != fillFraction ||
      oldDelegate.color != color;
}

class _OrbPulseRingPainter extends CustomPainter {
  const _OrbPulseRingPainter({
    required this.progress,
    required this.color,
    this.transferProgress,
    this.isPaused = false,
  });

  final double progress;
  final Color color;
  final double? transferProgress;
  final bool isPaused;

  @override
  void paint(Canvas canvas, Size size) {
    final center = Offset(size.width / 2, size.height / 2);
    final minR = 88.0;
    final maxR = size.shortestSide / 2;

    // Prominent ColorOS 17 radial contour glow halo behind the 3D sphere
    final haloRadius = size.shortestSide * 0.50;
    canvas.drawCircle(
      center,
      haloRadius,
      Paint()
        ..shader = RadialGradient(
          colors: [
            color.withValues(alpha: transferProgress != null ? 0.42 : 0.28),
            Colors.transparent,
          ],
        ).createShader(Rect.fromCircle(center: center, radius: haloRadius)),
    );

    if (transferProgress != null) {
      final tp = transferProgress!.clamp(0.0, 1.0);
      final angle = progress * math.pi * 2;

      // Track ring
      canvas.drawCircle(
        center,
        94.0,
        Paint()
          ..color = Colors.white.withValues(alpha: 0.12)
          ..style = PaintingStyle.stroke
          ..strokeWidth = 3.5,
      );

      // Active progress arc
      final rect = Rect.fromCircle(center: center, radius: 94.0);
      canvas.drawArc(
        rect,
        -math.pi / 2,
        tp * math.pi * 2,
        false,
        Paint()
          ..color = color
          ..style = PaintingStyle.stroke
          ..strokeCap = StrokeCap.round
          ..strokeWidth = 4.5,
      );

      // Outer counter-rotating orbital segments + data packet dots
      final outerRect = Rect.fromCircle(center: center, radius: 105.0);
      final arcPaint = Paint()
        ..color = color.withValues(alpha: isPaused ? 0.35 : 0.65)
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round
        ..strokeWidth = 2.0;
      for (int i = 0; i < 3; i++) {
        final start = angle + i * (math.pi * 2 / 3);
        canvas.drawArc(outerRect, start, 0.65, false, arcPaint);
        final dotX = center.dx + 105.0 * math.cos(start);
        final dotY = center.dy + 105.0 * math.sin(start);
        canvas.drawCircle(
          Offset(dotX, dotY),
          3.2,
          Paint()..color = Colors.white.withValues(alpha: isPaused ? 0.5 : 0.95),
        );
      }

      // Inner reverse orbital ring
      final innerRect = Rect.fromCircle(center: center, radius: 112.0);
      final innerPaint = Paint()
        ..color = color.withValues(alpha: isPaused ? 0.18 : 0.32)
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round
        ..strokeWidth = 1.5;
      for (int i = 0; i < 2; i++) {
        canvas.drawArc(innerRect, -angle + i * math.pi, 0.95, false, innerPaint);
      }
      return;
    }

    for (final offset in [0.0, 0.5]) {
      final p = Curves.easeOut.transform((progress + offset) % 1.0);
      final r = minR + (maxR - minR) * p;
      final paint = Paint()
        ..color = color.withValues(alpha: (1.0 - p) * 0.32)
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.6;
      canvas.drawCircle(center, r, paint);
    }
  }

  @override
  bool shouldRepaint(_OrbPulseRingPainter oldDelegate) =>
      oldDelegate.progress != progress ||
      oldDelegate.color != color ||
      oldDelegate.transferProgress != transferProgress ||
      oldDelegate.isPaused != isPaused;
}

class _RadarPainter extends CustomPainter {
  const _RadarPainter({required this.progress, required this.color});

  final double progress;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final center = Offset(size.width / 2, size.height / 2);
    final maxR = size.shortestSide / 2;

    for (final offset in [0.0, 0.5]) {
      final p = (progress + offset) % 1.0;
      final r = maxR * (0.28 + 0.72 * p);
      final paint = Paint()
        ..color = color.withValues(alpha: (1.0 - p) * 0.40)
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2.0;
      canvas.drawCircle(center, r, paint);
    }

    canvas.drawCircle(
      center,
      maxR * 0.25,
      Paint()..color = color.withValues(alpha: 0.18),
    );
    canvas.drawCircle(
      center,
      maxR * 0.11,
      Paint()..color = color,
    );
  }

  @override
  bool shouldRepaint(_RadarPainter oldDelegate) =>
      oldDelegate.progress != progress || oldDelegate.color != color;
}

class _TransferHistoryItem {
  final String fileName;
  final int sizeBytes;
  final bool isOutgoing;
  final String peerName;
  final int timestampMillis;
  final String? filePath;
  final int? durationMs;
  final double? speedMBps;
  final String? details;

  const _TransferHistoryItem({
    required this.fileName,
    required this.sizeBytes,
    required this.isOutgoing,
    required this.peerName,
    required this.timestampMillis,
    this.filePath,
    this.durationMs,
    this.speedMBps,
    this.details,
  });

  Map<String, dynamic> toJson() => {
        'fileName': fileName,
        'sizeBytes': sizeBytes,
        'isOutgoing': isOutgoing,
        'peerName': peerName,
        'timestampMillis': timestampMillis,
        'filePath': filePath,
        if (durationMs != null) 'durationMs': durationMs,
        if (speedMBps != null) 'speedMBps': speedMBps,
        if (details != null) 'details': details,
      };

  factory _TransferHistoryItem.fromJson(Map<String, dynamic> json) =>
      _TransferHistoryItem(
        fileName: json['fileName'] as String? ?? 'File',
        sizeBytes: (json['sizeBytes'] as num?)?.toInt() ?? 0,
        isOutgoing: json['isOutgoing'] as bool? ?? false,
        peerName: json['peerName'] as String? ?? 'Device',
        timestampMillis: (json['timestampMillis'] as num?)?.toInt() ?? 0,
        filePath: json['filePath'] as String?,
        durationMs: (json['durationMs'] as num?)?.toInt(),
        speedMBps: (json['speedMBps'] as num?)?.toDouble(),
        details: json['details'] as String?,
      );
}

String _formatBytesShort(int bytes) {
  if (bytes < 1024) return '$bytes B';
  if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KB';
  if (bytes < 1024 * 1024 * 1024) {
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MB';
  }
  return '${(bytes / (1024 * 1024 * 1024)).toStringAsFixed(2)} GB';
}

String _formatDurationShort(int ms) {
  final totalSec = ms / 1000.0;
  if (totalSec < 60) return '${totalSec.toStringAsFixed(1)}s';
  final mins = (totalSec ~/ 60);
  final secs = (totalSec % 60).round();
  return '${mins}m ${secs}s';
}

String _formatEta(int remainingBytes, double speedMBps, bool isPaused) {
  if (isPaused) return 'Paused';
  if (speedMBps <= 0.05 || remainingBytes <= 0) return '--';
  final sec = (remainingBytes / (speedMBps * 1024 * 1024)).round().clamp(1, 864000);
  if (sec < 60) return '${sec}s left';
  if (sec < 3600) return '${sec ~/ 60}m ${sec % 60}s left';
  return '${sec ~/ 3600}h ${(sec % 3600) ~/ 60}m left';
}
