import 'dart:async';
import 'dart:convert';
import 'dart:ffi' as ffi;
import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:shelf/shelf.dart';
import 'package:shelf/shelf_io.dart' as shelf_io;
import 'package:shelf_router/shelf_router.dart';

import '../models/peer_device.dart';
import 'tls_native_bridge.dart';

typedef _CSchannelServerStart = ffi.Int64 Function(
  ffi.Pointer<ffi.Uint8> pfxBytes,
  ffi.Int32 pfxLen,
  ffi.Pointer<ffi.Uint8> expectedClientSha256,
  ffi.Int32 requestedPort,
  ffi.Int32 mode,
  ffi.Int32 backendPort,
  ffi.Pointer<Utf8> sessionSecret,
  ffi.Pointer<ffi.Int32> outBoundPort,
);
typedef _DartSchannelServerStart = int Function(
  ffi.Pointer<ffi.Uint8> pfxBytes,
  int pfxLen,
  ffi.Pointer<ffi.Uint8> expectedClientSha256,
  int requestedPort,
  int mode,
  int backendPort,
  ffi.Pointer<Utf8> sessionSecret,
  ffi.Pointer<ffi.Int32> outBoundPort,
);
typedef _CSchannelServerStop = ffi.Void Function(ffi.Int64 handle);
typedef _DartSchannelServerStop = void Function(int handle);
typedef _CSchannelLastErr = ffi.Int32 Function();
typedef _DartSchannelLastErr = int Function();

/// Embedded HTTP streaming server using shelf + shelf_router.
/// Binds fixed port 53318 for ADB reverse tunnel and a dynamic port for Wi-Fi.
class HttpTransferServer {
  HttpTransferServer({
    required this.deviceId,
    required this.deviceNameProvider,
    this.isReceiveModeProvider,
    this.saveDirProvider,
    this.tlsBridge,
    this.onRemoteCancel,
    this.onRemotePause,
    this.onRemoteRoleChanged,
    this.onRemoteClipboard,
    this.isUsbRemoteIp,
  });

  static const int adbPort = 53318;
  static const int adbTlsPort = 53328;
  static const int protocolVersion = 2;

  final String deviceId;
  final String Function() deviceNameProvider;
  final bool Function()? isReceiveModeProvider;
  final String? Function()? saveDirProvider;
  final TlsNativeBridge? tlsBridge;
  final VoidCallback? onRemoteCancel;
  final void Function(bool paused)? onRemotePause;
  final void Function(bool isReceive)? onRemoteRoleChanged;
  final void Function(String text)? onRemoteClipboard;
  final bool Function(String ip)? isUsbRemoteIp;

  final ValueNotifier<IncomingState> incomingState =
      ValueNotifier<IncomingState>(const IncomingHidden());
  final ValueNotifier<PendingPairing?> pendingPairing =
      ValueNotifier<PendingPairing?>(null);
  final ValueNotifier<PendingTransferOffer?> pendingTransferOffer =
      ValueNotifier<PendingTransferOffer?>(null);

  bool perfTuningEnabled = true;
  int bufferSizeMb = 2;
  bool tlsEnabled = true;
  bool allowUnencryptedLegacy = false;
  int tlsWifiPort = 0;

  HttpServer? _adbServer;
  HttpServer? _wifiServer;
  Timer? _tlsPollTimer;
  int _lastTlsBytes = 0;
  int _lastTlsUsbBytes = 0;
  int _lastTlsWifiBytes = 0;
  double _smoothTlsSpeed = 0.0;
  double _smoothTlsUsbSpeed = 0.0;
  double _smoothTlsWifiSpeed = 0.0;
  DateTime _lastTlsSample = DateTime.now();
  bool _incomingCancelled = false;
  bool _incomingPaused = false;
  String? _activeRemoteHost;
  int _activeRemoteControlPort = 0;
  Timer? _cancelledDismissTimer;
  StreamSubscription<List<int>>? _activeIncomingSub;
  File? _activeIncomingFile;
  IOSink? _activeSink;
  final Map<String, _StripedSession> _stripedSessions = {};
  final Map<String, Future<_StripedSession>> _stripedSessionFutures = {};
  final Set<String> _cancelledTransferIds = {};

  void _emitCancelled(String fileName) {
    _cancelledDismissTimer?.cancel();
    incomingState.value = IncomingCancelled(fileName: fileName);
    _cancelledDismissTimer = Timer(const Duration(seconds: 3), () {
      if (incomingState.value is IncomingCancelled) {
        incomingState.value = const IncomingHidden();
      }
    });
  }

  void togglePauseIncoming() {
    setIncomingPaused(!_incomingPaused, notifyRemote: true);
  }

  void setIncomingPaused(bool value, {bool notifyRemote = false}) {
    _incomingPaused = value;
    tlsBridge?.setPaused(_incomingPaused);
    if (_incomingPaused) {
      _activeIncomingSub?.pause();
    } else {
      _lastTlsSample = DateTime.now();
      _activeIncomingSub?.resume();
    }
    if (notifyRemote) {
      final pFlag = _incomingPaused ? 1 : 0;
      tlsBridge?.sendRemoteControl('/pause?paused=$pFlag');
      if (_activeRemoteHost != null && _activeRemoteControlPort > 0) {
        unawaited(_notifyRemotePause(
          _activeRemoteHost!,
          _activeRemoteControlPort,
          _incomingPaused,
        ));
      }
    }
    final cur = incomingState.value;
    if (cur is IncomingReceiving) {
      incomingState.value = IncomingReceiving(
        fileName: cur.fileName,
        bytesReceived: cur.bytesReceived,
        totalBytes: cur.totalBytes,
        speedMBps: _incomingPaused ? 0.0 : cur.speedMBps,
        isPaused: _incomingPaused,
        hasWifi: cur.hasWifi,
        hasUsb: cur.hasUsb,
        usbSpeedMBps: _incomingPaused ? 0.0 : cur.usbSpeedMBps,
        wifiSpeedMBps: _incomingPaused ? 0.0 : cur.wifiSpeedMBps,
      );
    }
  }

  Future<void> _notifyRemotePause(String host, int port, bool paused) async {
    try {
      final client = HttpClient()..connectionTimeout = const Duration(milliseconds: 600);
      final req = await client.post(host, port, '/pause?paused=${paused ? 1 : 0}');
      await req.close().timeout(const Duration(milliseconds: 600));
      client.close(force: true);
    } catch (_) {}
  }

  Future<void> cancelIncoming() async {
    _incomingCancelled = true;
    _incomingPaused = false;
    await _activeIncomingSub?.cancel();
    _activeIncomingSub = null;
    try {
      await _activeSink?.close();
    } catch (_) {}
    _activeSink = null;
    for (final id in _stripedSessions.keys) {
      _cancelledTransferIds.add(id);
    }
    for (final session in _stripedSessions.values) {
      session.cancelled = true;
      session.watchdogTimer?.cancel();
      try {
        await session.raf.close();
      } catch (_) {}
      try {
        if (await session.file.exists()) await session.file.delete();
      } catch (_) {}
    }
    _stripedSessions.clear();
    _stripedSessionFutures.clear();
    try {
      if (_activeIncomingFile != null && await _activeIncomingFile!.exists()) {
        await _activeIncomingFile!.delete();
      }
    } catch (_) {}
    final curName = switch (incomingState.value) {
      IncomingReceiving(:final fileName) => fileName,
      _ => 'File',
    };
    _activeIncomingFile = null;
    tlsBridge?.cancelIncoming();
    _emitCancelled(curName);
  }

  int get wifiPort => _wifiServer?.port ?? 0;

  Future<int> start() async {
    await stop();

    final router = Router()
      ..get('/info', _handleInfo)
      ..post('/upload', _handleUpload)
      ..post('/cancel', _handleCancelSignal)
      ..post('/pause', _handlePauseSignal)
      ..post('/role', _handleRoleSignal)
      ..post('/nettest', _handleNetTest);

    final handler = const Pipeline().addMiddleware((inner) {
      return (Request req) {
        if (tlsEnabled && !allowUnencryptedLegacy && req.url.path != 'info') {
          return Response(
            426,
            body: jsonEncode({'error': 'tls_required'}),
            headers: {'content-type': 'application/json'},
          );
        }
        return inner(req);
      };
    }).addHandler(router.call);

    try {
      _adbServer = await shelf_io.serve(
        handler,
        InternetAddress.anyIPv4,
        adbPort,
        shared: true,
      );
    } catch (_) {
      // Port 53318 may already be bound; continue with Wi-Fi server.
    }

    _wifiServer = await shelf_io.serve(
      handler,
      InternetAddress.anyIPv4,
      0,
      shared: true,
    );

    if (tlsBridge != null) {
      await tlsBridge!.ensureInitialized();
      final saveDir = await _resolveDownloadsDir();
      tlsWifiPort = tlsBridge!.startTlsServer(
        saveDir.path,
        deviceId,
        deviceNameProvider(),
        adbTlsPort,
      );
      _startTlsPolling();
    }

    return _wifiServer!.port;
  }

  void _startTlsPolling() {
    _tlsPollTimer?.cancel();
    _lastTlsBytes = 0;
    _lastTlsSample = DateTime.now();
    _tlsPollTimer = Timer.periodic(const Duration(milliseconds: 150), (_) {
      final bridge = tlsBridge;
      if (bridge == null) return;
      while (true) {
        final ev = bridge.pollEvent();
        if (ev == null) break;
        final type = ev['type'] as String?;
        switch (type) {
          case 'pair_request':
            pendingPairing.value = PendingPairing(
              deviceId: (ev['deviceId'] ?? '').toString(),
              deviceName: (ev['deviceName'] ?? 'Device').toString(),
              peerCertSha256: (ev['peerFp'] ?? '').toString(),
              sasCode: (ev['sas'] ?? '000-000').toString(),
            );
          case 'paired':
            bridge.pairPeer(
              (ev['deviceId'] ?? '').toString(),
              (ev['deviceName'] ?? 'Device').toString(),
              (ev['peerFp'] ?? '').toString(),
            );
            pendingPairing.value = null;
          case 'key_changed':
            final devId = (ev['deviceId'] ?? '').toString();
            final devName = (ev['deviceName'] ?? 'Device').toString();
            final actualFp = (ev['actualFp'] ?? '').toString();
            final expected = bridge.findPeerByDeviceId(devId)?.certSha256 ?? '';
            bridge.reportKeyChanged(devId, devName, expected, actualFp);
          case 'transfer_offer':
            pendingTransferOffer.value = PendingTransferOffer(
              transferId: (ev['transferId'] ?? '').toString(),
              peerDeviceId: (ev['deviceId'] ?? '').toString(),
              peerDeviceName: (ev['deviceName'] ?? 'Device').toString(),
              peerCertSha256: (ev['peerFp'] ?? '').toString(),
              fileCount: (ev['fileCount'] as num?)?.toInt() ?? 1,
              totalBytes: (ev['totalBytes'] as num?)?.toInt() ?? 0,
              primaryFileName: (ev['primaryFileName'] ?? 'file').toString(),
            );
          case 'role':
            final mode = ev['mode']?.toString();
            if (mode == 'receive' || mode == 'send') {
              onRemoteRoleChanged?.call(mode == 'receive');
            }
          case 'clipboard':
            final text = ev['text']?.toString() ?? '';
            if (text.isNotEmpty) {
              onRemoteClipboard?.call(text);
            }
          case 'pause':
            final p = ev['paused'] == true;
            onRemotePause?.call(p);
            if (incomingState.value is IncomingReceiving) {
              setIncomingPaused(p, notifyRemote: false);
            }
          case 'cancel':
            onRemoteCancel?.call();
            if (incomingState.value is IncomingReceiving) {
              unawaited(cancelIncoming());
            }
          case 'completed':
            final fn = (ev['fileName'] ?? 'file').toString();
            final bytes = (ev['bytes'] as num?)?.toInt() ?? 0;
            final path = (ev['path'] ?? '').toString();
            _lastTlsBytes = 0;
            incomingState.value = IncomingCompleted(
              fileName: fn,
              totalBytes: bytes,
              filePath: path,
            );
        }
      }

      final prog = bridge.getProgress();
      if (prog != null && prog.status == 1) {
        final stats = bridge.getChannelStats();
        if (stats != null && stats.isPaused != _incomingPaused) {
          _incomingPaused = stats.isPaused;
          if (!_incomingPaused) {
            _lastTlsSample = DateTime.now();
            _lastTlsBytes = prog.bytes;
            _lastTlsUsbBytes = stats.usbBytes;
            _lastTlsWifiBytes = stats.wifiBytes;
          }
        }
        final now = DateTime.now();
        final curUsb = stats?.usbBytes ?? 0;
        final curWifi = stats?.wifiBytes ?? 0;
        if (_incomingPaused) {
          _lastTlsBytes = prog.bytes;
          _lastTlsUsbBytes = curUsb;
          _lastTlsWifiBytes = curWifi;
          _lastTlsSample = now;
          _smoothTlsSpeed = 0.0;
          _smoothTlsUsbSpeed = 0.0;
          _smoothTlsWifiSpeed = 0.0;
        } else {
          final dtSec = now.difference(_lastTlsSample).inMilliseconds / 1000.0;
          if (dtSec >= 0.25) {
            if (prog.bytes >= _lastTlsBytes) {
              final inst = ((prog.bytes - _lastTlsBytes) / (1024.0 * 1024.0)) / dtSec;
              _smoothTlsSpeed = _smoothTlsSpeed <= 0.0 ? inst : (_smoothTlsSpeed * 0.70 + inst * 0.30);
            }
            if (curUsb >= _lastTlsUsbBytes) {
              final instU = ((curUsb - _lastTlsUsbBytes) / (1024.0 * 1024.0)) / dtSec;
              _smoothTlsUsbSpeed = _smoothTlsUsbSpeed <= 0.0 ? instU : (_smoothTlsUsbSpeed * 0.70 + instU * 0.30);
            }
            if (curWifi >= _lastTlsWifiBytes) {
              final instW = ((curWifi - _lastTlsWifiBytes) / (1024.0 * 1024.0)) / dtSec;
              _smoothTlsWifiSpeed = _smoothTlsWifiSpeed <= 0.0 ? instW : (_smoothTlsWifiSpeed * 0.70 + instW * 0.30);
            }
            _lastTlsBytes = prog.bytes;
            _lastTlsUsbBytes = curUsb;
            _lastTlsWifiBytes = curWifi;
            _lastTlsSample = now;
          }
        }
        incomingState.value = IncomingReceiving(
          fileName: prog.fileName,
          bytesReceived: prog.bytes,
          totalBytes: prog.total,
          speedMBps: _incomingPaused ? 0.0 : _smoothTlsSpeed,
          isPaused: _incomingPaused,
          hasWifi: prog.hasWifi,
          hasUsb: prog.hasUsb,
          usbSpeedMBps: _incomingPaused ? 0.0 : _smoothTlsUsbSpeed,
          wifiSpeedMBps: _incomingPaused ? 0.0 : _smoothTlsWifiSpeed,
        );
      } else if (prog != null && prog.status == 3) {
        _lastTlsBytes = 0;
        _emitCancelled(prog.fileName);
        bridge.dismissIncoming();
      } else if (prog != null && prog.status == 4) {
        _lastTlsBytes = 0;
        incomingState.value = IncomingFailed(
          fileName: prog.fileName,
          error: 'Encrypted transfer interrupted',
        );
        bridge.dismissIncoming();
      }
    });
  }

  void confirmPairing(String peerFp, bool accept) {
    tlsBridge?.respondPair(peerFp, accept);
    if (pendingPairing.value?.peerCertSha256 == peerFp) {
      pendingPairing.value = null;
    }
  }

  Future<void> respondTransferOffer(String transferId, bool accept, {bool alwaysAutoAccept = false}) async {
    final offer = pendingTransferOffer.value;
    if (accept && alwaysAutoAccept && offer != null && offer.transferId == transferId) {
      await tlsBridge?.setAutoAccept(offer.peerDeviceId, true);
    }
    tlsBridge?.respondOffer(transferId, accept);
    if (offer?.transferId == transferId) {
      pendingTransferOffer.value = null;
    }
  }

  void dismissIncoming() {
    incomingState.value = const IncomingHidden();
    tlsBridge?.dismissIncoming();
  }

  Future<void> stop() async {
    _tlsPollTimer?.cancel();
    _tlsPollTimer = null;
    tlsBridge?.stopTlsServer();
    tlsWifiPort = 0;
    await _adbServer?.close(force: true);
    await _wifiServer?.close(force: true);
    _adbServer = null;
    _wifiServer = null;
  }

  Future<Response> _handleRoleSignal(Request request) async {
    final mode = request.requestedUri.queryParameters['mode'];
    if (mode == 'receive' || mode == 'send') {
      onRemoteRoleChanged?.call(mode == 'receive');
    }
    return Response.ok(
      jsonEncode({'status': 'ok', 'mode': mode}),
      headers: {'content-type': 'application/json'},
    );
  }

  Future<Response> _handlePauseSignal(Request request) async {
    final pausedParam = request.requestedUri.queryParameters['paused'];
    final paused = pausedParam == '1' || pausedParam == 'true';
    onRemotePause?.call(paused);
    if (incomingState.value is IncomingReceiving) {
      setIncomingPaused(paused, notifyRemote: false);
    }
    return Response.ok(
      jsonEncode({'status': 'ok', 'paused': paused}),
      headers: {'content-type': 'application/json'},
    );
  }

  Future<Response> _handleCancelSignal(Request request) async {
    onRemoteCancel?.call();
    if (incomingState.value is IncomingReceiving) {
      await cancelIncoming();
    }
    return Response.ok(
      jsonEncode({'status': 'cancelled'}),
      headers: {'content-type': 'application/json'},
    );
  }

  Future<Response> _handleNetTest(Request request) async {
    final sw = Stopwatch()..start();
    var received = 0;
    await for (final chunk in request.read()) {
      received += chunk.length;
    }
    sw.stop();
    return Response.ok(
      jsonEncode({'bytes': received, 'ms': sw.elapsedMilliseconds}),
      headers: {'content-type': 'application/json'},
    );
  }

  Response _handleInfo(Request request) {
    final payload = jsonEncode({
      'id': deviceId,
      'name': deviceNameProvider(),
      'platform': 'windows',
      'protocolVersion': protocolVersion,
      'tlsEnabled': tlsEnabled,
      'tlsPort': tlsWifiPort,
      'adbTlsPort': adbTlsPort,
      'allowLegacy': allowUnencryptedLegacy,
      'isReceive': isReceiveModeProvider?.call() ?? false,
    });
    return Response.ok(
      payload,
      headers: {'content-type': 'application/json'},
    );
  }

  Future<Response> _handleUpload(Request request) async {
    final rawName = request.headers['x-file-name'] ??
        'received_file_${DateTime.now().millisecondsSinceEpoch}';
    var decodedName = rawName;
    try {
      decodedName = Uri.decodeComponent(rawName);
    } catch (_) {}
    decodedName = p.basename(decodedName).trim();
    if (decodedName.isEmpty) {
      decodedName = 'received_file_${DateTime.now().millisecondsSinceEpoch}';
    }

    final totalBytes = int.tryParse(request.headers['x-file-size'] ?? '') ??
        int.tryParse(request.headers['content-length'] ?? '') ??
        -1;

    final remoteInfo = request.context['shelf.io.connection_info'] as HttpConnectionInfo?;
    final remoteIp = remoteInfo?.remoteAddress.address ?? '';
    final isUsbRequest = request.requestedUri.port == adbPort ||
        remoteIp == '127.0.0.1' ||
        remoteIp == '::1' ||
        (isUsbRemoteIp?.call(remoteIp) ?? false);
    final ctrlPort = int.tryParse(request.headers['x-control-port'] ?? '') ?? 0;
    if (remoteIp.isNotEmpty) {
      _activeRemoteHost = remoteIp;
    }
    if (ctrlPort > 0) {
      _activeRemoteControlPort = ctrlPort;
    } else if (isUsbRequest) {
      _activeRemoteHost = '127.0.0.1';
      _activeRemoteControlPort = 53317;
    }

    final transferId = request.headers['x-transfer-id'];
    final chunkOffset = int.tryParse(request.headers['x-chunk-offset'] ?? '');
    final totalSize = int.tryParse(request.headers['x-total-size'] ?? '') ?? totalBytes;
    if (transferId != null &&
        transferId.isNotEmpty &&
        chunkOffset != null &&
        totalSize > 0) {
      return _handleStripedUpload(
        request: request,
        transferId: transferId,
        offset: chunkOffset,
        totalSize: totalSize,
        fileName: decodedName,
        isUsb: isUsbRequest,
      );
    }

    _cancelledDismissTimer?.cancel();
    _incomingCancelled = false;
    _incomingPaused = false;
    try {
      final downloadsDir = await _resolveDownloadsDir();
      final targetFile = _uniqueFile(downloadsDir, decodedName);
      _activeIncomingFile = targetFile;
      final sink = targetFile.openWrite();
      _activeSink = sink;

      final stopwatch = Stopwatch()..start();
      var received = 0;
      var lastEmitMs = 0;
      var lastActivityMs = 0;

      incomingState.value = IncomingReceiving(
        fileName: decodedName,
        bytesReceived: 0,
        totalBytes: totalBytes,
        speedMBps: 0.0,
        hasWifi: !isUsbRequest,
        hasUsb: isUsbRequest,
      );

      final completer = Completer<void>();
      final singleWatchdog = Timer.periodic(const Duration(seconds: 2), (t) {
        if (completer.isCompleted) {
          t.cancel();
          return;
        }
        if (_incomingPaused) {
          lastActivityMs = stopwatch.elapsedMilliseconds;
          return;
        }
        if (stopwatch.elapsedMilliseconds - lastActivityMs >= 4000) {
          t.cancel();
          _incomingCancelled = true;
          _activeIncomingSub?.cancel();
          if (!completer.isCompleted) completer.complete();
        }
      });

      _activeIncomingSub = request.read().listen(
        (chunk) {
          if (_incomingCancelled) return;
          sink.add(chunk);
          received += chunk.length;
          lastActivityMs = stopwatch.elapsedMilliseconds;

          final nowMs = stopwatch.elapsedMilliseconds;
          if (nowMs - lastEmitMs >= 160) {
            lastEmitMs = nowMs;
            final elapsedSec = (nowMs / 1000.0).clamp(0.001, double.infinity);
            final speed = _incomingPaused
                ? 0.0
                : (received / (1024.0 * 1024.0)) / elapsedSec;
            incomingState.value = IncomingReceiving(
              fileName: decodedName,
              bytesReceived: received,
              totalBytes: totalBytes,
              speedMBps: speed,
              isPaused: _incomingPaused,
              hasWifi: !isUsbRequest,
              hasUsb: isUsbRequest,
            );
          }
        },
        onDone: () {
          singleWatchdog.cancel();
          if (!completer.isCompleted) completer.complete();
        },
        onError: (Object err, StackTrace st) {
          singleWatchdog.cancel();
          if (!completer.isCompleted) completer.completeError(err, st);
        },
        cancelOnError: true,
      );

      try {
        await completer.future;
      } catch (e) {
        singleWatchdog.cancel();
        _activeIncomingSub = null;
        try {
          await sink.close();
          if (await targetFile.exists()) await targetFile.delete();
        } catch (_) {}
        _activeSink = null;
        _activeIncomingFile = null;
        if (_incomingCancelled || (totalBytes > 0 && received < totalBytes)) {
          _emitCancelled(decodedName);
          return Response(499, body: 'Cancelled');
        }
        rethrow;
      }
      singleWatchdog.cancel();
      _activeIncomingSub = null;

      if (_incomingCancelled || (totalBytes > 0 && received < totalBytes)) {
        try {
          await sink.close();
          if (await targetFile.exists()) await targetFile.delete();
        } catch (_) {}
        _emitCancelled(decodedName);
        return Response(499, body: 'Cancelled');
      }

      await sink.flush();
      await sink.close();
      _activeSink = null;
      _activeIncomingFile = null;

      incomingState.value = IncomingCompleted(
        fileName: decodedName,
        totalBytes: received,
        filePath: targetFile.path,
      );

      return Response.ok(
        jsonEncode({'status': 'ok', 'bytes': received, 'path': targetFile.path}),
        headers: {'content-type': 'application/json'},
      );
    } catch (e) {
      incomingState.value = IncomingFailed(
        fileName: decodedName,
        error: e.toString(),
      );
      return Response.internalServerError(body: e.toString());
    }
  }

  Future<Response> _handleStripedUpload({
    required Request request,
    required String transferId,
    required int offset,
    required int totalSize,
    required String fileName,
    required bool isUsb,
  }) async {
    if (_cancelledTransferIds.contains(transferId)) {
      return Response(499, body: 'Cancelled');
    }
    _cancelledDismissTimer?.cancel();
    _incomingCancelled = false;
    _incomingPaused = false;
    final session = await _stripedSessionFutures.putIfAbsent(transferId, () async {
      final downloadsDir = await _resolveDownloadsDir();
      final targetFile = _uniqueFile(downloadsDir, fileName);
      final raf = await targetFile.open(mode: FileMode.write);
      if (totalSize > 0) {
        await raf.truncate(totalSize);
      }
      final created = _StripedSession(
        file: targetFile,
        raf: raf,
        totalSize: totalSize,
        fileName: fileName,
      );
      created.watchdogTimer = Timer.periodic(const Duration(seconds: 2), (_) async {
        if (created.finalized || created.cancelled) {
          created.watchdogTimer?.cancel();
          return;
        }
        if (_incomingPaused) {
          created.lastActivityMs = created.stopwatch.elapsedMilliseconds;
          return;
        }
        final idleMs = created.stopwatch.elapsedMilliseconds - created.lastActivityMs;
        if (idleMs >= 4000) {
          created.cancelled = true;
          created.watchdogTimer?.cancel();
          _cancelledTransferIds.add(transferId);
          _stripedSessions.remove(transferId);
          _stripedSessionFutures.remove(transferId);
          try {
            await created.raf.close();
            if (await created.file.exists()) await created.file.delete();
          } catch (_) {}
          _emitCancelled(fileName);
        }
      });
      _stripedSessions[transferId] = created;
      return created;
    });
    if (session.cancelled || _cancelledTransferIds.contains(transferId)) {
      return Response(499, body: 'Cancelled');
    }
    if (isUsb || request.headers['x-transport-link'] == 'usb') {
      session.hasUsb = true;
    } else {
      session.hasWifi = true;
    }
    session.activeStreams++;

    try {
      var pos = offset;
      var partRead = 0;
      final batch = BytesBuilder(copy: false);
      final batchFlushBytes =
          bufferSizeMb.clamp(1, 4) * 1024 * 1024; // coalesced positional disk write

      void flushBatch() {
        if (batch.isEmpty) return;
        final bytes = batch.takeBytes();
        session!.raf.setPositionSync(pos);
        session.raf.writeFromSync(bytes);
        pos += bytes.length;
      }

      await for (final chunk in request.read()) {
        while (_incomingPaused && !_incomingCancelled && !session.cancelled) {
          await Future<void>.delayed(const Duration(milliseconds: 50));
        }
        if (_incomingCancelled || session.cancelled) break;
        batch.add(chunk);
        if (batch.length >= batchFlushBytes) {
          flushBatch();
        }
        partRead += chunk.length;
        session.bytesReceived += chunk.length;
        session.lastActivityMs = session.stopwatch.elapsedMilliseconds;

        final nowMs = session.stopwatch.elapsedMilliseconds;
        if (nowMs - session.lastEmitMs >= 160 &&
            !_incomingCancelled &&
            !session.cancelled) {
          session.lastEmitMs = nowMs;
          final elapsedSec = (nowMs / 1000.0).clamp(0.001, double.infinity);
          final speed = _incomingPaused
              ? 0.0
              : (session.bytesReceived / (1024.0 * 1024.0)) / elapsedSec;
          incomingState.value = IncomingReceiving(
            fileName: fileName,
            bytesReceived: session.bytesReceived,
            totalBytes: totalSize,
            speedMBps: speed,
            isPaused: _incomingPaused,
            hasWifi: session.hasWifi,
            hasUsb: session.hasUsb,
          );
        }
      }
      if (!_incomingCancelled && !session.cancelled) {
        flushBatch();
      }

      session.activeStreams--;
      if (_incomingCancelled || session.cancelled) {
        _cancelledTransferIds.add(transferId);
        session.watchdogTimer?.cancel();
        _emitCancelled(fileName);
        return Response(499, body: 'Cancelled');
      }
      if (partRead < (int.tryParse(request.headers['x-file-size'] ?? '') ?? 0)) {
        session.cancelled = true;
        session.watchdogTimer?.cancel();
        _cancelledTransferIds.add(transferId);
        _stripedSessions.remove(transferId);
        _stripedSessionFutures.remove(transferId);
        try {
          await session.raf.close();
          if (await session.file.exists()) await session.file.delete();
        } catch (_) {}
        _emitCancelled(fileName);
        return Response(499, body: 'Cancelled');
      }
      if (session.bytesReceived >= totalSize &&
          !session.finalized) {
        session.finalized = true;
        session.watchdogTimer?.cancel();
        _stripedSessions.remove(transferId);
        _stripedSessionFutures.remove(transferId);
        await session.raf.close();
        incomingState.value = IncomingCompleted(
          fileName: fileName,
          totalBytes: totalSize,
          filePath: session.file.path,
        );
      }
      return Response.ok(
        jsonEncode({'status': 'ok', 'bytes': partRead}),
        headers: {'content-type': 'application/json'},
      );
    } catch (e) {
      final wasSessionCancelled = session.cancelled || _incomingCancelled;
      session.cancelled = true;
      session.watchdogTimer?.cancel();
      _cancelledTransferIds.add(transferId);
      _stripedSessions.remove(transferId);
      _stripedSessionFutures.remove(transferId);
      try {
        await session.raf.close();
        if (await session.file.exists()) await session.file.delete();
      } catch (_) {}
      if (wasSessionCancelled) {
        _emitCancelled(fileName);
        return Response(499, body: 'Cancelled');
      }
      incomingState.value = IncomingFailed(fileName: fileName, error: e.toString());
      return Response.internalServerError(body: e.toString());
    }
  }

  Future<Directory> _resolveDownloadsDir() async {
    final custom = saveDirProvider?.call();
    if (custom != null && custom.isNotEmpty) {
      final customDir = Directory(custom);
      if (!await customDir.exists()) {
        await customDir.create(recursive: true);
      }
      return customDir;
    }
    final dir = await getDownloadsDirectory();
    if (dir != null) {
      if (!await dir.exists()) await dir.create(recursive: true);
      return dir;
    }
    final fallback = Directory(
      p.join(Platform.environment['USERPROFILE'] ?? '.', 'Downloads'),
    );
    if (!await fallback.exists()) await fallback.create(recursive: true);
    return fallback;
  }

  File _uniqueFile(Directory dir, String fileName) {
    var candidate = File(p.join(dir.path, fileName));
    if (!candidate.existsSync()) return candidate;
    final base = p.basenameWithoutExtension(fileName);
    final ext = p.extension(fileName);
    var index = 1;
    while (candidate.existsSync()) {
      candidate = File(p.join(dir.path, '$base ($index)$ext'));
      index++;
    }
    return candidate;
  }
}

class _StripedSession {
  _StripedSession({
    required this.file,
    required this.raf,
    required this.totalSize,
    required this.fileName,
  });

  final File file;
  final RandomAccessFile raf;
  final int totalSize;
  final String fileName;
  final Stopwatch stopwatch = Stopwatch()..start();
  int bytesReceived = 0;
  int lastEmitMs = 0;
  int lastActivityMs = 0;
  int activeStreams = 0;
  bool finalized = false;
  bool cancelled = false;
  bool hasWifi = false;
  bool hasUsb = false;
  Timer? watchdogTimer;
}
