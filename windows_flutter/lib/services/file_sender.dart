import 'dart:async';
import 'dart:convert';
import 'dart:ffi' as ffi;
import 'dart:io';
import 'dart:isolate';
import 'dart:math' as math;

import 'package:ffi/ffi.dart';
import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;
import 'package:uuid/uuid.dart';

import '../models/peer_device.dart';
import 'tls_native_bridge.dart';

typedef _CSendRange = ffi.Int32 Function(
  ffi.Pointer<Utf16> filePath,
  ffi.Pointer<Utf8> host,
  ffi.Int32 port,
  ffi.Pointer<Utf8> headers,
  ffi.Int64 offset,
  ffi.Int64 length,
  ffi.Pointer<ffi.Int64> bytesSentOut,
  ffi.Pointer<ffi.Int32> cancelFlag,
  ffi.Pointer<ffi.Int32> pauseFlag,
);

typedef _DartSendRange = int Function(
  ffi.Pointer<Utf16> filePath,
  ffi.Pointer<Utf8> host,
  int port,
  ffi.Pointer<Utf8> headers,
  int offset,
  int length,
  ffi.Pointer<ffi.Int64> bytesSentOut,
  ffi.Pointer<ffi.Int32> cancelFlag,
  ffi.Pointer<ffi.Int32> pauseFlag,
);

typedef _DTlsSendRange = int Function(
  int handle,
  ffi.Pointer<Utf16> filePath,
  ffi.Pointer<Utf8> headers,
  int offset,
  int length,
  ffi.Pointer<ffi.Int64> bytesSentOut,
  ffi.Pointer<ffi.Int32> cancelFlag,
  ffi.Pointer<ffi.Int32> pauseFlag,
);

typedef _CTlsSendRange = ffi.Int32 Function(
  ffi.Int64 handle,
  ffi.Pointer<Utf16> filePath,
  ffi.Pointer<Utf8> headers,
  ffi.Int64 offset,
  ffi.Int64 length,
  ffi.Pointer<ffi.Int64> bytesSentOut,
  ffi.Pointer<ffi.Int32> cancelFlag,
  ffi.Pointer<ffi.Int32> pauseFlag,
);

/// High-speed file sender backed by native Winsock2 C++ DLL (swiftdrop_net.dll)
/// with 4 MB SO_SNDBUF, TCP_NODELAY, FILE_FLAG_SEQUENTIAL_SCAN, and 2 MB
/// page-aligned buffers running inside dedicated background Isolates.
class _LinkStats {
  double ewmaMbps = 0.0;
  int consecutiveErrors = 0;
  int cooldownUntilMs = 0;

  void recordSuccess(int bytes, int elapsedMs) {
    consecutiveErrors = 0;
    cooldownUntilMs = 0;
    final sec = (elapsedMs / 1000.0).clamp(0.001, double.infinity);
    final mbps = (bytes / (1024 * 1024)) / sec;
    ewmaMbps = ewmaMbps <= 0.0 ? mbps : (ewmaMbps * 0.7 + mbps * 0.3);
  }

  int recordError() {
    consecutiveErrors += 1;
    cooldownUntilMs = DateTime.now().millisecondsSinceEpoch + (1500 * consecutiveErrors);
    return consecutiveErrors;
  }

  int chooseChunkSize({required bool isUsb, required int remainingBytes, required int fileSize}) {
    if (remainingBytes <= 24 * 1024 * 1024) {
      final tail = (remainingBytes ~/ 8).clamp(512 * 1024, isUsb ? 2 * 1024 * 1024 : 1024 * 1024);
      return tail;
    }
    if (ewmaMbps > 0.5) {
      final target = (ewmaMbps * 0.20 * 1024 * 1024).round();
      return isUsb
          ? target.clamp(1024 * 1024, 8 * 1024 * 1024)
          : target.clamp(512 * 1024, 4 * 1024 * 1024);
    }
    return isUsb
        ? (fileSize ~/ 4).clamp(2 * 1024 * 1024, 8 * 1024 * 1024)
        : (fileSize ~/ 8).clamp(1024 * 1024, 4 * 1024 * 1024);
  }
}

class FileSender {
  final ValueNotifier<OutgoingTransfer?> outgoing =
      ValueNotifier<OutgoingTransfer?>(null);

  TlsNativeBridge? tlsBridge;
  int Function()? controlPortProvider;
  int Function()? controlTlsPortProvider;
  bool perfTuningEnabled = true;
  int wifiStreamCount = 6;
  bool tlsEnabled = true;
  bool allowUnencryptedLegacy = false;

  bool _cancelled = false;
  bool _paused = false;
  final Set<Socket> _activeSockets = {};
  ffi.Pointer<ffi.Int32>? _activeCancelPtr;
  ffi.Pointer<ffi.Int32>? _activePausePtr;
  PeerDevice? _activeTarget;

  bool get wasCancelled => _cancelled;

  static String get _dllPath =>
      p.join(p.dirname(Platform.resolvedExecutable), 'swiftdrop_net.dll');

  static bool get _hasNativeEngine => File(_dllPath).existsSync();

  void togglePause() {
    setPaused(!_paused, notifyRemote: true);
  }

  void setPaused(bool value, {bool notifyRemote = false}) {
    if (_paused == value && !notifyRemote) return;
    _paused = value;
    if (_activePausePtr != null) {
      _activePausePtr!.value = _paused ? 1 : 0;
    }
    final target = _activeTarget;
    if (notifyRemote && target != null) {
      unawaited(_notifyRemotePause(target, _paused));
    }
    final cur = outgoing.value;
    if (cur != null) {
      outgoing.value = OutgoingTransfer(
        peerId: cur.peerId,
        fileName: cur.fileName,
        bytesSent: cur.bytesSent,
        totalBytes: cur.totalBytes,
        speedMBps: _paused ? 0.0 : cur.speedMBps,
        isPaused: _paused,
        usbSpeedMBps: _paused ? 0.0 : cur.usbSpeedMBps,
        wifiSpeedMBps: _paused ? 0.0 : cur.wifiSpeedMBps,
      );
    }
  }

  Future<void> _notifyRemotePause(PeerDevice target, bool paused) async {
    if (tlsEnabled && target.tlsEnabled && target.tlsPort > 0 && tlsBridge != null) {
      try {
        final port = target.effectivePort(true);
        final handle = _openPinnedHandle(target);
        try {
          tlsBridge!.clientRequest(
            handle,
            'POST /pause?paused=${paused ? 1 : 0} HTTP/1.1\r\nHost: ${target.host}:$port\r\nContent-Length: 0\r\nConnection: close\r\n\r\n',
          );
        } finally {
          tlsBridge!.closeClient(handle);
        }
      } catch (_) {}
      return;
    }
    if (tlsEnabled && !allowUnencryptedLegacy) return;
    try {
      final client = HttpClient()..connectionTimeout = const Duration(milliseconds: 600);
      final req = await client.post(
        target.host,
        target.port,
        '/pause?paused=${paused ? 1 : 0}',
      );
      await req.close().timeout(const Duration(milliseconds: 600));
      client.close(force: true);
    } catch (_) {}
  }

  void cancel() {
    _cancelled = true;
    _paused = false;
    final target = _activeTarget;
    _activeTarget = null;
    if (target != null) {
      unawaited(_notifyRemoteCancel(target));
    }
    if (_activeCancelPtr != null) {
      _activeCancelPtr!.value = 1;
    }
    if (_activePausePtr != null) {
      _activePausePtr!.value = 0;
    }
    for (final s in _activeSockets.toList()) {
      s.destroy();
    }
    _activeSockets.clear();
    outgoing.value = null;
  }

  Future<void> sendRoleSignal(PeerDevice target, bool peerIsReceive) async {
    final modeStr = peerIsReceive ? 'receive' : 'send';
    if (tlsEnabled && target.tlsEnabled && target.tlsPort > 0 && tlsBridge != null) {
      try {
        final port = target.effectivePort(true);
        final handle = _openPinnedHandle(target);
        try {
          tlsBridge!.clientRequest(
            handle,
            'POST /role?mode=$modeStr HTTP/1.1\r\nHost: ${target.host}:$port\r\nContent-Length: 0\r\nConnection: close\r\n\r\n',
          );
        } finally {
          tlsBridge!.closeClient(handle);
        }
      } catch (_) {}
      return;
    }
  }

  Future<void> sendClipboard(PeerDevice target, String text) async {
    if (!tlsEnabled || !target.tlsEnabled || target.tlsPort <= 0 || tlsBridge == null) {
      throw StateError('${target.name} does not support TLS 1.3');
    }
    final port = target.effectivePort(true);
    final body = Uint8List.fromList(utf8.encode(text));
    final handle = _openPinnedHandle(target);
    try {
      final res = tlsBridge!.clientRequest(
        handle,
        'POST /clipboard HTTP/1.1\r\nHost: ${target.host}:$port\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n',
        body,
      );
      if (res.rc != 0 || res.statusCode < 200 || res.statusCode >= 300) {
        throw HttpException('Clipboard send failed (${res.statusCode})');
      }
    } finally {
      tlsBridge!.closeClient(handle);
    }
  }

  Future<void> _notifyRemoteCancel(PeerDevice target) async {
    if (tlsEnabled && target.tlsEnabled && target.tlsPort > 0 && tlsBridge != null) {
      try {
        final port = target.effectivePort(true);
        final handle = _openPinnedHandle(target);
        try {
          tlsBridge!.clientRequest(
            handle,
            'POST /cancel HTTP/1.1\r\nHost: ${target.host}:$port\r\nContent-Length: 0\r\nConnection: close\r\n\r\n',
          );
        } finally {
          tlsBridge!.closeClient(handle);
        }
      } catch (_) {}
      return;
    }
    if (tlsEnabled && !allowUnencryptedLegacy) return;
    try {
      final client = HttpClient()..connectionTimeout = const Duration(milliseconds: 600);
      final req = await client.post(target.host, target.port, '/cancel');
      await req.close().timeout(const Duration(milliseconds: 600));
      client.close(force: true);
    } catch (_) {}
  }

  Future<({String deviceId, String deviceName, String peerCertSha256, String sasCode})> startPairing(
    PeerDevice peer,
    String localDeviceId,
    String localDeviceName,
  ) async {
    final bridge = tlsBridge ?? (throw StateError('TLS bridge unavailable'));
    await bridge.ensureInitialized();
    final port = peer.effectivePort(true);
    if (port <= 0) throw StateError('${peer.name} has no TLS port');

    final (handle, actualFp) = await Isolate.run(() {
      final b = TlsNativeBridge();
      return b.openClient(peer.host, port);
    });
    if (handle <= 0 || actualFp.isEmpty) {
      throw HttpException('TLS handshake failed during pairing');
    }
    try {
      final existing = bridge.findPeerByDeviceId(peer.id);
      if (existing != null && existing.certSha256 != actualFp.toLowerCase()) {
        bridge.reportKeyChanged(peer.id, peer.name, existing.certSha256, actualFp);
        throw StateError('Security alert: certificate for ${peer.name} changed! Unpair first.');
      }
      final bodyBytes = utf8.encode(jsonEncode({
        'deviceId': localDeviceId,
        'deviceName': localDeviceName,
      }));
      final hdr = 'POST /pair/start HTTP/1.1\r\n'
          'Host: ${peer.host}:$port\r\n'
          'Content-Type: application/json\r\n'
          'Content-Length: ${bodyBytes.length}\r\n'
          'Connection: close\r\n\r\n';
      final resp = await Isolate.run(() {
        return TlsNativeBridge().clientRequest(handle, hdr, Uint8List.fromList(bodyBytes));
      });
      if (resp.rc != 0 || resp.statusCode < 200 || resp.statusCode >= 300) {
        throw HttpException('Pairing rejected (${resp.statusCode}): ${resp.body}');
      }
      final sas = bridge.computeSas(actualFp);
      return (
        deviceId: peer.id,
        deviceName: peer.name,
        peerCertSha256: actualFp.toLowerCase(),
        sasCode: sas,
      );
    } finally {
      bridge.closeClient(handle);
    }
  }

  Future<void> confirmPairing(
    PeerDevice peer,
    String peerCertSha256,
    String localDeviceId,
    String localDeviceName,
  ) async {
    final bridge = tlsBridge ?? (throw StateError('TLS bridge unavailable'));
    final port = peer.effectivePort(true);
    final (handle, actualFp) = await Isolate.run(() {
      return TlsNativeBridge().openClient(
        peer.host,
        port,
        expectedPeerFp: peerCertSha256,
      );
    });
    if (handle == -2) {
      bridge.reportKeyChanged(peer.id, peer.name, peerCertSha256, actualFp);
      throw StateError('Certificate changed during pairing!');
    }
    if (handle <= 0) {
      throw HttpException('Failed to connect for pairing confirmation');
    }
    try {
      final bodyBytes = utf8.encode(jsonEncode({
        'deviceId': localDeviceId,
        'deviceName': localDeviceName,
      }));
      final hdr = 'POST /pair/confirm HTTP/1.1\r\n'
          'Host: ${peer.host}:$port\r\n'
          'Content-Type: application/json\r\n'
          'Content-Length: ${bodyBytes.length}\r\n'
          'Connection: close\r\n\r\n';
      final resp = await Isolate.run(() {
        return TlsNativeBridge().clientRequest(handle, hdr, Uint8List.fromList(bodyBytes));
      });
      if (resp.rc != 0 || resp.statusCode < 200 || resp.statusCode >= 300) {
        throw HttpException('Peer declined or timed out (${resp.statusCode})');
      }
    } finally {
      bridge.closeClient(handle);
    }
    final ok = await bridge.pairPeer(peer.id, peer.name, peerCertSha256);
    if (!ok) {
      throw StateError('Certificate changed for ${peer.name}');
    }
  }

  int _openPinnedHandle(PeerDevice peer) {
    final bridge = tlsBridge ?? (throw StateError('TLS bridge unavailable'));
    final trusted = bridge.findPeerByDeviceId(peer.id);
    if (trusted == null) {
      throw StateError('${peer.name} is not paired. Pair first.');
    }
    final port = peer.effectivePort(true);
    if (port <= 0) throw StateError('${peer.name} has no TLS port');
    final (handle, actualFp) = bridge.openClient(
      peer.host,
      port,
      expectedPeerFp: trusted.certSha256,
    );
    if (handle == -2) {
      bridge.reportKeyChanged(peer.id, peer.name, trusted.certSha256, actualFp);
      throw StateError('Security alert: ${peer.name} certificate changed!');
    }
    if (handle <= 0) {
      throw HttpException('mTLS 1.3 handshake failed to ${peer.host}:$port');
    }
    return handle;
  }

  Future<void> _sendTransferOffer(
    PeerDevice peer,
    String transferId,
    String fileName,
    int fileSize,
  ) async {
    final bridge = tlsBridge!;
    final trusted = bridge.findPeerByDeviceId(peer.id)!;
    final port = peer.effectivePort(true);
    final bodyBytes = utf8.encode(jsonEncode({
      'transferId': transferId,
      'fileCount': 1,
      'totalBytes': fileSize,
      'name': fileName,
      'files': [
        {'name': fileName, 'size': fileSize},
      ],
    }));
    final hdr = 'POST /transfer/offer HTTP/1.1\r\n'
        'Host: ${peer.host}:$port\r\n'
        'Content-Type: application/json\r\n'
        'Content-Length: ${bodyBytes.length}\r\n'
        'Connection: close\r\n\r\n';
    final res = await Isolate.run(() {
      final b = TlsNativeBridge();
      final (handle, actualFp) = b.openClient(peer.host, port, expectedPeerFp: trusted.certSha256);
      if (handle == -2) return (rc: -2, statusCode: 403, body: actualFp);
      if (handle <= 0) return (rc: -1, statusCode: 0, body: 'connect failed');
      try {
        return b.clientRequest(handle, hdr, Uint8List.fromList(bodyBytes));
      } finally {
        b.closeClient(handle);
      }
    });
    if (res.rc == -2) {
      bridge.reportKeyChanged(peer.id, peer.name, trusted.certSha256, res.body);
      throw StateError('Security alert: ${peer.name} certificate changed!');
    }
    if (res.rc != 0 || res.statusCode < 200 || res.statusCode >= 300) {
      throw HttpException('Transfer declined or rejected (${res.statusCode})');
    }
  }

  Future<void> sendFiles(PeerDevice peer, List<String> filePaths) async {
    if (peer.transport == TransportType.wifiMdns) {
      final count = wifiStreamCount.clamp(1, 8);
      return sendFilesWorkers(List.filled(count, peer), filePaths);
    }
    return sendFilesWorkers([peer], filePaths);
  }

  Future<void> sendFilesDual(
    PeerDevice usbPeer,
    PeerDevice wifiPeer,
    List<String> filePaths,
  ) =>
      sendFilesWorkers(
        [usbPeer, ...List.filled(wifiStreamCount.clamp(1, 8), wifiPeer)],
        filePaths,
      );

  Future<void> sendFilesWorkers(
    List<PeerDevice> workers,
    List<String> filePaths,
  ) async {
    _cancelled = false;
    _paused = false;
    final primaryPeer = workers.first;
    _activeTarget = primaryPeer;
    final fallbackPeer = workers.last;
    final useTls = tlsEnabled
        ? ((primaryPeer.tlsEnabled && primaryPeer.tlsPort > 0)
            ? true
            : (allowUnencryptedLegacy
                ? false
                : throw StateError('${primaryPeer.name} does not support TLS 1.3 and legacy mode is off')))
        : false;
    if (useTls) {
      await tlsBridge?.ensureInitialized();
      if (tlsBridge?.findPeerByDeviceId(primaryPeer.id) == null) {
        throw StateError('${primaryPeer.name} is not paired. Pair devices first.');
      }
    }
    final useNative = _hasNativeEngine;
    final batchTlsHandles = useTls ? <int, Map<String, int>>{} : null;

    try {
      final existingFiles = <(File, String, int)>[];
      for (final fp in filePaths) {
        final f = File(fp);
        if (await f.exists()) {
          existingFiles.add((f, p.basename(f.path), await f.length()));
        }
      }

      final allSmallBatch = existingFiles.length > 1 &&
          existingFiles.every((e) => e.$3 >= 0 && e.$3 < 4 * 1024 * 1024);
      if (allSmallBatch) {
        final queue = List<(File, String, int)>.from(existingFiles);
        final totalBatchBytes = existingFiles.fold<int>(0, (s, e) => s + e.$3);
        final sentPtr = calloc<ffi.Int64>();
        final cancelPtr = calloc<ffi.Int32>();
        final pausePtr = calloc<ffi.Int32>();
        sentPtr.value = 0;
        cancelPtr.value = 0;
        pausePtr.value = _paused ? 1 : 0;
        _activeCancelPtr = cancelPtr;
        _activePausePtr = pausePtr;
        final sw = Stopwatch()..start();
        final timer = Timer.periodic(const Duration(milliseconds: 160), (_) {
          if (_cancelled) return;
          final cur = sentPtr.value;
          final sec = (sw.elapsedMilliseconds / 1000.0).clamp(0.001, double.infinity);
          outgoing.value = OutgoingTransfer(
            peerId: primaryPeer.id,
            fileName: '${existingFiles.length} files',
            bytesSent: cur,
            totalBytes: totalBatchBytes,
            speedMBps: _paused ? 0.0 : (cur / (1024 * 1024)) / sec,
            isPaused: _paused,
          );
        });
        try {
          final concurrency = math.min(4, existingFiles.length);
          await Future.wait(List.generate(concurrency, (slot) async {
            final peerTarget = workers[slot % workers.length];
            final tlsHandles = batchTlsHandles?.putIfAbsent(slot, () => {});
            while (!_cancelled && queue.isNotEmpty) {
              final item = queue.removeAt(0);
              final file = item.$1;
              final fileName = item.$2;
              final fileSize = item.$3;
              final transferId = const Uuid().v4();
              if (useTls) {
                await _sendTransferOffer(primaryPeer, transferId, fileName, fileSize);
                final key = '${peerTarget.host}:${peerTarget.effectivePort(true)}';
                var handle = tlsHandles?[key] ?? 0;
                if (handle <= 0) {
                  handle = _openPinnedHandle(peerTarget);
                  if (tlsHandles != null) tlsHandles[key] = handle;
                }
                await _runTlsRangeIsolate(
                  dllPath: _dllPath,
                  handle: handle,
                  peer: peerTarget,
                  filePath: file.path,
                  fileName: fileName,
                  totalFileSize: fileSize,
                  transferId: transferId,
                  start: 0,
                  length: fileSize,
                  bytesSentAddr: sentPtr.address,
                  cancelAddr: cancelPtr.address,
                  pauseAddr: pausePtr.address,
                  keepAlive: true,
                );
              } else {
                await _sendSingleFileDart(peerTarget, file);
              }
            }
          }));
        } finally {
          timer.cancel();
          _activeCancelPtr = null;
          _activePausePtr = null;
          calloc.free(sentPtr);
          calloc.free(cancelPtr);
          calloc.free(pausePtr);
        }
        return;
      }

      for (final entry in existingFiles) {
        if (_cancelled) break;
        final file = entry.$1;
        final fileName = entry.$2;
        final fileSize = entry.$3;
        final transferId = const Uuid().v4();

        if (useTls) {
          final offerTarget = _activeTarget ?? primaryPeer;
          try {
            await _sendTransferOffer(offerTarget, transferId, fileName, fileSize);
          } catch (e) {
            final altOfferPeer = workers.firstWhere(
              (p) => p.host != offerTarget.host || p.port != offerTarget.port,
              orElse: () => offerTarget,
            );
            if (altOfferPeer.host == offerTarget.host && altOfferPeer.port == offerTarget.port) {
              rethrow;
            }
            await _sendTransferOffer(altOfferPeer, transferId, fileName, fileSize);
            _activeTarget = altOfferPeer;
          }
        }

        if (workers.length == 1 || fileSize < 4 * 1024 * 1024) {
          final target = primaryPeer;
          Future<void> sendWhole(PeerDevice peerTarget) async {
            if (useTls) {
              final handle = _openPinnedHandle(peerTarget);
              final sSent = calloc<ffi.Int64>();
              final sCancel = calloc<ffi.Int32>();
              final sPause = calloc<ffi.Int32>();
              sSent.value = 0;
              sCancel.value = 0;
              sPause.value = _paused ? 1 : 0;
              _activeCancelPtr = sCancel;
              _activePausePtr = sPause;
              try {
                await _runTlsRangeIsolate(
                  dllPath: _dllPath,
                  handle: handle,
                  peer: peerTarget,
                  filePath: file.path,
                  fileName: fileName,
                  totalFileSize: fileSize,
                  transferId: transferId,
                  start: 0,
                  length: fileSize,
                  bytesSentAddr: sSent.address,
                  cancelAddr: sCancel.address,
                  pauseAddr: sPause.address,
                  keepAlive: false,
                );
              } finally {
                _activeCancelPtr = null;
                _activePausePtr = null;
                calloc.free(sSent);
                calloc.free(sCancel);
                calloc.free(sPause);
                tlsBridge!.closeClient(handle);
              }
              return;
            }
            if (useNative && fileSize > 0) {
              try {
                await _runSingleNative(peerTarget, file, fileName, fileSize);
              } catch (_) {
                if (_cancelled) rethrow;
                await _sendSingleFileDart(peerTarget, file);
              }
            } else {
              await _sendSingleFileDart(peerTarget, file);
            }
          }

          try {
            await sendWhole(target);
          } catch (e) {
            if (_cancelled ||
                (fallbackPeer.host == target.host &&
                    fallbackPeer.port == target.port)) {
              rethrow;
            }
            await sendWhole(fallbackPeer);
          }
          continue;
        }

        final allSameLink = workers
            .every((w) => w.host == primaryPeer.host && w.port == primaryPeer.port);

        final bytesSentPtr = calloc<ffi.Int64>();
        final usbSentPtr = calloc<ffi.Int64>();
        final wifiSentPtr = calloc<ffi.Int64>();
        final cancelPtr = calloc<ffi.Int32>();
        final pausePtr = calloc<ffi.Int32>();
        bytesSentPtr.value = 0;
        usbSentPtr.value = 0;
        wifiSentPtr.value = 0;
        cancelPtr.value = 0;
        pausePtr.value = _paused ? 1 : 0;
        _activeCancelPtr = cancelPtr;
        _activePausePtr = pausePtr;

        final stopwatch = Stopwatch()..start();
        var lastSampleMs = 0;
        var lastTotalSample = 0;
        var lastUsbSample = 0;
        var lastWifiSample = 0;
        var smoothSpeed = 0.0;
        var smoothUsbSpeed = 0.0;
        var smoothWifiSpeed = 0.0;
        outgoing.value = OutgoingTransfer(
          peerId: primaryPeer.id,
          fileName: fileName,
          bytesSent: 0,
          totalBytes: fileSize,
          speedMBps: 0.0,
          isPaused: _paused,
        );

        Timer? progressTimer;
        if (useNative) {
          progressTimer = Timer.periodic(const Duration(milliseconds: 120), (_) {
            final curUsb = usbSentPtr.value;
            final curWifi = wifiSentPtr.value;
            final sent = curUsb + curWifi + bytesSentPtr.value;
            final nowMs = stopwatch.elapsedMilliseconds;
            if (_paused) {
              lastSampleMs = nowMs;
              lastTotalSample = sent;
              lastUsbSample = curUsb;
              lastWifiSample = curWifi;
              smoothSpeed = 0.0;
              smoothUsbSpeed = 0.0;
              smoothWifiSpeed = 0.0;
            } else {
              final dtSec = (nowMs - lastSampleMs) / 1000.0;
              if (dtSec >= 0.25) {
                final inst = ((sent - lastTotalSample).clamp(0, 1 << 60) / (1024.0 * 1024.0)) / dtSec;
                final instU = ((curUsb - lastUsbSample).clamp(0, 1 << 60) / (1024.0 * 1024.0)) / dtSec;
                final instW = ((curWifi - lastWifiSample).clamp(0, 1 << 60) / (1024.0 * 1024.0)) / dtSec;
                smoothSpeed = smoothSpeed <= 0.0 ? inst : (smoothSpeed * 0.70 + inst * 0.30);
                smoothUsbSpeed = smoothUsbSpeed <= 0.0 ? instU : (smoothUsbSpeed * 0.70 + instU * 0.30);
                smoothWifiSpeed = smoothWifiSpeed <= 0.0 ? instW : (smoothWifiSpeed * 0.70 + instW * 0.30);
                lastSampleMs = nowMs;
                lastTotalSample = sent;
                lastUsbSample = curUsb;
                lastWifiSample = curWifi;
              }
            }
            outgoing.value = OutgoingTransfer(
              peerId: primaryPeer.id,
              fileName: fileName,
              bytesSent: sent,
              totalBytes: fileSize,
              speedMBps: _paused ? 0.0 : smoothSpeed,
              isPaused: _paused,
              usbSpeedMBps: _paused ? 0.0 : smoothUsbSpeed,
              wifiSpeedMBps: _paused ? 0.0 : smoothWifiSpeed,
            );
          });
        }

        var dartSent = 0;
        var lastEmitMs = 0;
        void onDartBytes(int delta) {
          dartSent += delta;
          final nowMs = stopwatch.elapsedMilliseconds;
          if (nowMs - lastEmitMs >= 160) {
            lastEmitMs = nowMs;
            final elapsedSec = (nowMs / 1000.0).clamp(0.001, double.infinity);
            final speed = (dartSent / (1024.0 * 1024.0)) / elapsedSec;
            outgoing.value = OutgoingTransfer(
              peerId: primaryPeer.id,
              fileName: fileName,
              bytesSent: dartSent,
              totalBytes: fileSize,
              speedMBps: speed,
            );
          }
        }

        try {
          if (allSameLink && !perfTuningEnabled) {
            final count = workers.length;
            final partSize = fileSize ~/ count;
            await Future.wait(List.generate(count, (i) async {
              final start = i * partSize;
              final len = (i == count - 1) ? (fileSize - start) : partSize;
              if (useTls) {
                final handle = _openPinnedHandle(workers[i]);
                try {
                  await _runTlsRangeIsolate(
                    dllPath: _dllPath,
                    handle: handle,
                    peer: workers[i],
                    filePath: file.path,
                    fileName: fileName,
                    totalFileSize: fileSize,
                    transferId: transferId,
                    start: start,
                    length: len,
                    bytesSentAddr: bytesSentPtr.address,
                    cancelAddr: cancelPtr.address,
                    pauseAddr: pausePtr.address,
                    keepAlive: false,
                  );
                } finally {
                  tlsBridge!.closeClient(handle);
                }
                return;
              }
              await (useNative
                  ? _runNativeRangeIsolate(
                      dllPath: _dllPath,
                      peer: workers[i],
                      filePath: file.path,
                      fileName: fileName,
                      totalFileSize: fileSize,
                      transferId: transferId,
                      start: start,
                      length: len,
                      bytesSentAddr: bytesSentPtr.address,
                      cancelAddr: cancelPtr.address,
                      pauseAddr: pausePtr.address,
                    )
                  : _sendRangeDart(
                      peer: workers[i],
                      file: file,
                      fileName: fileName,
                      totalFileSize: fileSize,
                      transferId: transferId,
                      start: start,
                      length: len,
                      onBytes: onDartBytes,
                    ));
            }));
          } else if (allSameLink) {
            final chunkSize = (fileSize ~/ (workers.length * 2))
                .clamp(1024 * 1024, 2 * 1024 * 1024);
            var nextOffset = 0;
            final sameRetryQueue = <(int, int)>[];

            Future<void> sameLinkWorker(int slot, PeerDevice w) async {
              final tlsHandles = batchTlsHandles?.putIfAbsent(slot, () => {});
              var consecutiveErrs = 0;
              while (!_cancelled) {
                int start;
                int len;
                if (sameRetryQueue.isNotEmpty) {
                  final item = sameRetryQueue.removeAt(0);
                  start = item.$1;
                  len = item.$2;
                } else {
                  start = nextOffset;
                  if (start >= fileSize) break;
                  len = (start + chunkSize > fileSize) ? (fileSize - start) : chunkSize;
                  nextOffset += len;
                }
                if (useTls) {
                  final key = '${w.host}:${w.effectivePort(true)}';
                  var handle = tlsHandles![key] ?? 0;
                  if (handle <= 0) {
                    handle = _openPinnedHandle(w);
                    tlsHandles[key] = handle;
                  }
                  final chanAddr = (w.transport == TransportType.usbAdb ? usbSentPtr : wifiSentPtr).address;
                  try {
                    await _runTlsRangeIsolate(
                      dllPath: _dllPath,
                      handle: handle,
                      peer: w,
                      filePath: file.path,
                      fileName: fileName,
                      totalFileSize: fileSize,
                      transferId: transferId,
                      start: start,
                      length: len,
                      bytesSentAddr: chanAddr,
                      cancelAddr: cancelPtr.address,
                      pauseAddr: pausePtr.address,
                      keepAlive: true,
                    );
                    consecutiveErrs = 0;
                  } catch (e) {
                    if (_cancelled) rethrow;
                    tlsHandles.remove(key);
                    tlsBridge?.closeClient(handle);
                    consecutiveErrs += 1;
                    if (consecutiveErrs >= 3) rethrow;
                    sameRetryQueue.add((start, len));
                  }
                } else if (useNative) {
                  final chanAddr = (w.transport == TransportType.usbAdb ? usbSentPtr : wifiSentPtr).address;
                  await _runNativeRangeIsolate(
                    dllPath: _dllPath,
                    peer: w,
                    filePath: file.path,
                    fileName: fileName,
                    totalFileSize: fileSize,
                    transferId: transferId,
                    start: start,
                    length: len,
                    bytesSentAddr: chanAddr,
                    cancelAddr: cancelPtr.address,
                    pauseAddr: pausePtr.address,
                  );
                } else {
                  await _sendRangeDart(
                    peer: w,
                    file: file,
                    fileName: fileName,
                    totalFileSize: fileSize,
                    transferId: transferId,
                    start: start,
                    length: len,
                    onBytes: onDartBytes,
                  );
                }
              }
            }

            await Future.wait(List.generate(workers.length, (i) => sameLinkWorker(i, workers[i])));
          } else {
            final nextOffset = 0;
            var cursor = nextOffset;
            final retryQueue = <(int, int)>[];
            final deadLinks = <String>{};
            final linkStatsMap = <String, _LinkStats>{};
            final healthyPeers = workers
                .fold<Map<String, PeerDevice>>({}, (m, w) {
                  m['${w.host}:${w.port}'] = w;
                  return m;
                })
                .values
                .toList();

            Future<void> sendChunk(PeerDevice peerTarget, int start, int len, Map<String, int>? tlsHandles) async {
              if (useTls) {
                final key = '${peerTarget.host}:${peerTarget.effectivePort(true)}';
                var handle = tlsHandles?[key] ?? 0;
                if (handle <= 0) {
                  handle = _openPinnedHandle(peerTarget);
                  if (tlsHandles != null) tlsHandles[key] = handle;
                }
                try {
                  final chanAddr = (peerTarget.transport == TransportType.usbAdb ? usbSentPtr : wifiSentPtr).address;
                  await _runTlsRangeIsolate(
                    dllPath: _dllPath,
                    handle: handle,
                    peer: peerTarget,
                    filePath: file.path,
                    fileName: fileName,
                    totalFileSize: fileSize,
                    transferId: transferId,
                    start: start,
                    length: len,
                    bytesSentAddr: chanAddr,
                    cancelAddr: cancelPtr.address,
                    pauseAddr: pausePtr.address,
                    keepAlive: true,
                  );
                } catch (_) {
                  tlsHandles?.remove(key);
                  tlsBridge!.closeClient(handle);
                  rethrow;
                }
                return;
              }
              if (useNative) {
                final chanAddr = (peerTarget.transport == TransportType.usbAdb ? usbSentPtr : wifiSentPtr).address;
                return _runNativeRangeIsolate(
                  dllPath: _dllPath,
                  peer: peerTarget,
                  filePath: file.path,
                  fileName: fileName,
                  totalFileSize: fileSize,
                  transferId: transferId,
                  start: start,
                  length: len,
                  bytesSentAddr: chanAddr,
                  cancelAddr: cancelPtr.address,
                  pauseAddr: pausePtr.address,
                );
              }
              return _sendRangeDart(
                peer: peerTarget,
                file: file,
                fileName: fileName,
                totalFileSize: fileSize,
                transferId: transferId,
                start: start,
                length: len,
                onBytes: onDartBytes,
              );
            }

            Future<void> worker(int slot, PeerDevice linkPeer) async {
              final tlsHandles = batchTlsHandles?.putIfAbsent(slot, () => {});
              while (!_cancelled) {
                final linkKey = '${linkPeer.host}:${linkPeer.port}';
                final curStats = linkStatsMap.putIfAbsent(linkKey, () => _LinkStats());
                final nowMs = DateTime.now().millisecondsSinceEpoch;
                if (deadLinks.contains(linkKey) || nowMs < curStats.cooldownUntilMs) {
                  final alt = healthyPeers.firstWhere(
                    (p) {
                      final k = '${p.host}:${p.port}';
                      return !deadLinks.contains(k) &&
                          nowMs >= (linkStatsMap[k]?.cooldownUntilMs ?? 0);
                    },
                    orElse: () => healthyPeers.firstWhere(
                      (p) => !deadLinks.contains('${p.host}:${p.port}'),
                      orElse: () => linkPeer,
                    ),
                  );
                  if (deadLinks.contains('${alt.host}:${alt.port}')) break;
                  linkPeer = alt;
                }

                final activeKey = '${linkPeer.host}:${linkPeer.port}';
                final activeStats = linkStatsMap.putIfAbsent(activeKey, () => _LinkStats());
                final myChunk = activeStats.chooseChunkSize(
                  isUsb: linkPeer.transport == TransportType.usbAdb,
                  remainingBytes: (fileSize - cursor).clamp(0, fileSize),
                  fileSize: fileSize,
                );

                int start;
                int len;
                if (retryQueue.isNotEmpty) {
                  final item = retryQueue.removeAt(0);
                  start = item.$1;
                  len = item.$2;
                } else {
                  start = cursor;
                  if (start >= fileSize) break;
                  len = math.min(myChunk, fileSize - start);
                  cursor += len;
                }

                final chunkSw = Stopwatch()..start();
                try {
                  await sendChunk(linkPeer, start, len, tlsHandles);
                  chunkSw.stop();
                  activeStats.recordSuccess(len, chunkSw.elapsedMilliseconds);
                } catch (e) {
                  if (_cancelled) rethrow;
                  final errCount = activeStats.recordError();
                  if (errCount >= 2) {
                    deadLinks.add(activeKey);
                  }
                  final altHealthy = healthyPeers.cast<PeerDevice?>().firstWhere(
                    (p) => !deadLinks.contains('${p!.host}:${p.port}'),
                    orElse: () => null,
                  );
                  if (altHealthy == null) rethrow;
                  if (_activeTarget?.host == linkPeer.host && _activeTarget?.port == linkPeer.port) {
                    _activeTarget = altHealthy;
                  }
                  retryQueue.add((start, len));
                }
              }
            }

            await Future.wait(List.generate(workers.length, (i) => worker(i, workers[i])));
          }
        } finally {
          progressTimer?.cancel();
          _activeCancelPtr = null;
          _activePausePtr = null;
          calloc.free(bytesSentPtr);
          calloc.free(usbSentPtr);
          calloc.free(wifiSentPtr);
          calloc.free(cancelPtr);
          calloc.free(pausePtr);
        }
      }
    } catch (e) {
      if (!_cancelled) rethrow;
    } finally {
      batchTlsHandles?.values.forEach((pool) {
        pool.values.forEach((h) => tlsBridge?.closeClient(h));
      });
      _activeTarget = null;
      _activeSockets.clear();
      outgoing.value = null;
    }
  }

  Future<void> _runSingleNative(
    PeerDevice peer,
    File file,
    String fileName,
    int fileSize,
  ) async {
    final bytesSentPtr = calloc<ffi.Int64>();
    final cancelPtr = calloc<ffi.Int32>();
    final pausePtr = calloc<ffi.Int32>();
    bytesSentPtr.value = 0;
    cancelPtr.value = 0;
    pausePtr.value = _paused ? 1 : 0;
    _activeCancelPtr = cancelPtr;
    _activePausePtr = pausePtr;

    final stopwatch = Stopwatch()..start();
    outgoing.value = OutgoingTransfer(
      peerId: peer.id,
      fileName: fileName,
      bytesSent: 0,
      totalBytes: fileSize,
      speedMBps: 0.0,
      isPaused: _paused,
    );

    final timer = Timer.periodic(const Duration(milliseconds: 150), (_) {
      final sent = bytesSentPtr.value;
      final elapsedSec =
          (stopwatch.elapsedMilliseconds / 1000.0).clamp(0.001, double.infinity);
      final speed = _paused ? 0.0 : (sent / (1024.0 * 1024.0)) / elapsedSec;
      outgoing.value = OutgoingTransfer(
        peerId: peer.id,
        fileName: fileName,
        bytesSent: sent,
        totalBytes: fileSize,
        speedMBps: speed,
        isPaused: _paused,
      );
    });

    try {
      await _runNativeRangeIsolate(
        dllPath: _dllPath,
        peer: peer,
        filePath: file.path,
        fileName: fileName,
        totalFileSize: fileSize,
        transferId: null,
        start: 0,
        length: fileSize,
        bytesSentAddr: bytesSentPtr.address,
        cancelAddr: cancelPtr.address,
        pauseAddr: pausePtr.address,
      );
    } finally {
      timer.cancel();
      _activeCancelPtr = null;
      _activePausePtr = null;
      calloc.free(bytesSentPtr);
      calloc.free(cancelPtr);
      calloc.free(pausePtr);
    }
  }

  Future<void> _runNativeRangeIsolate({
    required String dllPath,
    required PeerDevice peer,
    required String filePath,
    required String fileName,
    required int totalFileSize,
    required String? transferId,
    required int start,
    required int length,
    required int bytesSentAddr,
    required int cancelAddr,
    required int pauseAddr,
  }) async {
    final host = peer.host;
    final port = peer.port;
    final encodedName = Uri.encodeComponent(fileName);
    final ctrlPort = controlPortProvider?.call() ?? 0;
    final headerBuffer = StringBuffer()
      ..write('POST /upload HTTP/1.1\r\n')
      ..write('Host: $host:$port\r\n')
      ..write('Content-Type: application/octet-stream\r\n')
      ..write('X-File-Name: $encodedName\r\n')
      ..write('X-File-Size: $length\r\n');
    if (ctrlPort > 0) {
      headerBuffer.write('X-Control-Port: $ctrlPort\r\n');
    }
    if (transferId != null) {
      headerBuffer
        ..write('X-Total-Size: $totalFileSize\r\n')
        ..write('X-Transfer-Id: $transferId\r\n')
        ..write('X-Chunk-Offset: $start\r\n');
    }
    headerBuffer
      ..write('Content-Length: $length\r\n')
      ..write('Connection: close\r\n\r\n');
    final headers = headerBuffer.toString();

    var lastRc = 0;
    for (var attempt = 0; attempt < 3; attempt++) {
      if (_cancelled) return;
      final rc = await Isolate.run(() {
        final lib = ffi.DynamicLibrary.open(dllPath);
        final sendRangeFn = lib
            .lookup<ffi.NativeFunction<_CSendRange>>('swiftdrop_send_range')
            .asFunction<_DartSendRange>();

        final pathPtr = filePath.toNativeUtf16();
        final hostPtr = host.toNativeUtf8();
        final headersPtr = headers.toNativeUtf8();
        final sentPtr = ffi.Pointer<ffi.Int64>.fromAddress(bytesSentAddr);
        final cancelPtr = ffi.Pointer<ffi.Int32>.fromAddress(cancelAddr);
        final pausePtr = ffi.Pointer<ffi.Int32>.fromAddress(pauseAddr);

        try {
          return sendRangeFn(
            pathPtr,
            hostPtr,
            port,
            headersPtr,
            start,
            length,
            sentPtr,
            cancelPtr,
            pausePtr,
          );
        } finally {
          calloc.free(pathPtr);
          calloc.free(hostPtr);
          calloc.free(headersPtr);
        }
      });

      if (rc == -499) {
        cancel();
        return;
      }
      if (rc == 0 || _cancelled) {
        return;
      }
      lastRc = rc;
      final isTransient =
          rc == -4 || rc == -8 || rc == -11 || rc == -12 || rc == -13;
      if (!isTransient || attempt == 2) {
        break;
      }
      await Future<void>.delayed(Duration(milliseconds: 350 * (attempt + 1)));
    }
    if (!_cancelled && lastRc != 0) {
      throw HttpException('Native upload error ($lastRc)');
    }
  }

  Future<void> _runTlsRangeIsolate({
    required String dllPath,
    required int handle,
    required PeerDevice peer,
    required String filePath,
    required String fileName,
    required int totalFileSize,
    required String transferId,
    required int start,
    required int length,
    required int bytesSentAddr,
    required int cancelAddr,
    required int pauseAddr,
    required bool keepAlive,
  }) async {
    final host = peer.host;
    final port = peer.effectivePort(true);
    final encodedName = Uri.encodeComponent(fileName);
    final ctrlPort = controlTlsPortProvider?.call() ?? 0;
    final headerBuffer = StringBuffer()
      ..write('POST /upload HTTP/1.1\r\n')
      ..write('Host: $host:$port\r\n')
      ..write('Content-Type: application/octet-stream\r\n')
      ..write('X-File-Name: $encodedName\r\n')
      ..write('X-File-Size: $length\r\n');
    if (ctrlPort > 0) {
      headerBuffer.write('X-Control-Port: $ctrlPort\r\n');
    }
    headerBuffer
      ..write('X-Total-Size: $totalFileSize\r\n')
      ..write('X-Transfer-Id: $transferId\r\n')
      ..write('X-Chunk-Offset: $start\r\n')
      ..write('Content-Length: $length\r\n')
      ..write('Connection: ${keepAlive ? "keep-alive" : "close"}\r\n\r\n');
    final headers = headerBuffer.toString();

    final rc = await Isolate.run(() {
      final lib = ffi.DynamicLibrary.open(dllPath);
      final fn = lib
          .lookup<ffi.NativeFunction<_CTlsSendRange>>('swiftdrop_tls_client_send_range')
          .asFunction<_DTlsSendRange>();
      final pathPtr = filePath.toNativeUtf16();
      final headersPtr = headers.toNativeUtf8();
      final sentPtr = ffi.Pointer<ffi.Int64>.fromAddress(bytesSentAddr);
      final cancelPtr = ffi.Pointer<ffi.Int32>.fromAddress(cancelAddr);
      final pausePtr = ffi.Pointer<ffi.Int32>.fromAddress(pauseAddr);
      try {
        return fn(handle, pathPtr, headersPtr, start, length, sentPtr, cancelPtr, pausePtr);
      } finally {
        calloc.free(pathPtr);
        calloc.free(headersPtr);
      }
    });
    if (rc != 0 && !_cancelled) {
      throw HttpException('Encrypted upload error ($rc)');
    }
  }

  Future<void> _sendRangeDart({
    required PeerDevice peer,
    required File file,
    required String fileName,
    required int totalFileSize,
    required String transferId,
    required int start,
    required int length,
    required void Function(int delta) onBytes,
  }) async {
    final encodedName = Uri.encodeComponent(fileName);
    final socket = await Socket.connect(
      peer.host,
      peer.port,
      timeout: const Duration(seconds: 5),
    );
    _activeSockets.add(socket);
    socket.setOption(SocketOption.tcpNoDelay, true);

    try {
      final headers = 'POST /upload HTTP/1.1\r\n'
          'Host: ${peer.host}:${peer.port}\r\n'
          'Content-Type: application/octet-stream\r\n'
          'X-File-Name: $encodedName\r\n'
          'X-File-Size: $length\r\n'
          'X-Total-Size: $totalFileSize\r\n'
          'X-Transfer-Id: $transferId\r\n'
          'X-Chunk-Offset: $start\r\n'
          'Content-Length: $length\r\n'
          'Connection: close\r\n\r\n';
      socket.add(ascii.encode(headers));

      final stream = file.openRead(start, start + length).map((chunk) {
        if (_cancelled) {
          throw const SocketException('Transfer cancelled');
        }
        onBytes(chunk.length);
        return chunk;
      });

      await socket.addStream(stream);
      await socket.flush();
      await socket.close();

      final responseBytes = await socket.fold<List<int>>(
        <int>[],
        (prev, element) => prev..addAll(element),
      );
      final statusLine =
          ascii.decode(responseBytes, allowInvalid: true).split('\r\n').first;
      final code =
          int.tryParse(statusLine.split(' ').elementAtOrNull(1) ?? '') ?? 0;
      if (code < 200 || code >= 300) {
        throw HttpException('Upload failed ($statusLine)');
      }
    } finally {
      _activeSockets.remove(socket);
      socket.destroy();
    }
  }

  /// Memory-to-memory raw socket throughput test (no disk I/O).
  Future<double> runNetworkTest(
    PeerDevice peer, {
    int totalBytes = 64 * 1024 * 1024,
    int streams = 1,
  }) async {
    final sw = Stopwatch()..start();
    final perStream = totalBytes ~/ streams;
    final payloadBlock = Uint8List(1024 * 1024);

    Future<void> worker(int len) async {
      final socket = await Socket.connect(
        peer.host,
        peer.port,
        timeout: const Duration(seconds: 5),
      );
      socket.setOption(SocketOption.tcpNoDelay, true);
      try {
        final headers = 'POST /nettest HTTP/1.1\r\n'
            'Host: ${peer.host}:${peer.port}\r\n'
            'Content-Type: application/octet-stream\r\n'
            'Content-Length: $len\r\n'
            'Connection: close\r\n\r\n';
        socket.add(ascii.encode(headers));
        var rem = len;
        while (rem > 0) {
          final n = math.min(rem, payloadBlock.length);
          socket.add(n == payloadBlock.length
              ? payloadBlock
              : Uint8List.sublistView(payloadBlock, 0, n));
          rem -= n;
        }
        await socket.flush();
        await socket.close();
        await socket.drain<void>();
      } finally {
        socket.destroy();
      }
    }

    await Future.wait(List.generate(streams, (i) {
      final len = (i == streams - 1) ? (totalBytes - i * perStream) : perStream;
      return worker(len);
    }));
    sw.stop();
    final sec = (sw.elapsedMilliseconds / 1000.0).clamp(0.001, double.infinity);
    return (totalBytes / (1024.0 * 1024.0)) / sec;
  }

  Future<void> _sendSingleFileDart(PeerDevice peer, File file) async {
    if (!await file.exists()) return;

    final fileName = p.basename(file.path);
    final fileSize = await file.length();
    final encodedName = Uri.encodeComponent(fileName);

    final socket = await Socket.connect(
      peer.host,
      peer.port,
      timeout: const Duration(seconds: 5),
    );
    _activeSockets.add(socket);
    socket.setOption(SocketOption.tcpNoDelay, true);

    try {
      final headers = 'POST /upload HTTP/1.1\r\n'
          'Host: ${peer.host}:${peer.port}\r\n'
          'Content-Type: application/octet-stream\r\n'
          'X-File-Name: $encodedName\r\n'
          'X-File-Size: $fileSize\r\n'
          'Content-Length: $fileSize\r\n'
          'Connection: close\r\n\r\n';
      socket.add(ascii.encode(headers));

      final stopwatch = Stopwatch()..start();
      var sent = 0;
      var lastEmitMs = 0;

      outgoing.value = OutgoingTransfer(
        peerId: peer.id,
        fileName: fileName,
        bytesSent: 0,
        totalBytes: fileSize,
        speedMBps: 0.0,
      );

      final stream = file.openRead().map((chunk) {
        if (_cancelled) {
          throw const SocketException('Transfer cancelled');
        }
        sent += chunk.length;
        final nowMs = stopwatch.elapsedMilliseconds;
        if (nowMs - lastEmitMs >= 200) {
          lastEmitMs = nowMs;
          final elapsedSec = (nowMs / 1000.0).clamp(0.001, double.infinity);
          final speed = (sent / (1024.0 * 1024.0)) / elapsedSec;
          outgoing.value = OutgoingTransfer(
            peerId: peer.id,
            fileName: fileName,
            bytesSent: sent,
            totalBytes: fileSize,
            speedMBps: speed,
          );
        }
        return chunk;
      });

      await socket.addStream(stream);
      await socket.flush();
      await socket.close();

      final responseBytes = await socket.fold<List<int>>(
        <int>[],
        (prev, element) => prev..addAll(element),
      );
      final statusLine =
          ascii.decode(responseBytes, allowInvalid: true).split('\r\n').first;
      final code =
          int.tryParse(statusLine.split(' ').elementAtOrNull(1) ?? '') ?? 0;
      if (code < 200 || code >= 300) {
        throw HttpException('Upload failed ($statusLine)');
      }
    } finally {
      _activeSockets.remove(socket);
      socket.destroy();
    }
  }
}
