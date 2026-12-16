import 'dart:convert';
import 'dart:ffi' as ffi;
import 'dart:io';

import 'package:ffi/ffi.dart';
import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../models/peer_device.dart';

typedef _CIdentityInit = ffi.Int32 Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>);
typedef _DartIdentityInit = int Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>);

typedef _CComputeSas = ffi.Int32 Function(ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>);
typedef _DartComputeSas = int Function(ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>);

typedef _CClearPinned = ffi.Void Function();
typedef _DartClearPinned = void Function();

typedef _CAddPinned = ffi.Void Function(ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Int32);
typedef _DartAddPinned = void Function(ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, int);

typedef _CTlsSrvStart = ffi.Int32 Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Int32, ffi.Pointer<ffi.Int32>);
typedef _DartTlsSrvStart = int Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, int, ffi.Pointer<ffi.Int32>);

typedef _CTlsSrvStop = ffi.Void Function();
typedef _DartTlsSrvStop = void Function();

typedef _CPollEvent = ffi.Int32 Function(ffi.Pointer<Utf8>, ffi.Int32);
typedef _DartPollEvent = int Function(ffi.Pointer<Utf8>, int);

typedef _CRespondPair = ffi.Void Function(ffi.Pointer<Utf8>, ffi.Int32);
typedef _DartRespondPair = void Function(ffi.Pointer<Utf8>, int);

typedef _CRespondOffer = ffi.Void Function(ffi.Pointer<Utf8>, ffi.Int32);
typedef _DartRespondOffer = void Function(ffi.Pointer<Utf8>, int);

typedef _CSetPaused = ffi.Void Function(ffi.Int32);
typedef _DartSetPaused = void Function(int);

typedef _CCancelIncoming = ffi.Void Function();
typedef _DartCancelIncoming = void Function();

typedef _CGetProgress = ffi.Int32 Function(
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<Utf8>,
  ffi.Int32,
);
typedef _DartGetProgress = int Function(
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<Utf8>,
  int,
);

typedef _CDismissIncoming = ffi.Void Function();
typedef _DartDismissIncoming = void Function();

typedef _CClientOpen = ffi.Int64 Function(ffi.Pointer<Utf8>, ffi.Int32, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>);
typedef _DartClientOpen = int Function(ffi.Pointer<Utf8>, int, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>);

typedef _CClientClose = ffi.Void Function(ffi.Int64);
typedef _DartClientClose = void Function(int);

typedef _CClientRequest = ffi.Int32 Function(
  ffi.Int64,
  ffi.Pointer<Utf8>,
  ffi.Pointer<ffi.Uint8>,
  ffi.Int32,
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<Utf8>,
  ffi.Int32,
);
typedef _DartClientRequest = int Function(
  int,
  ffi.Pointer<Utf8>,
  ffi.Pointer<ffi.Uint8>,
  int,
  ffi.Pointer<ffi.Int32>,
  ffi.Pointer<Utf8>,
  int,
);
typedef _CGetChannelStats = ffi.Int32 Function(
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int32>,
);
typedef _DartGetChannelStats = int Function(
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int64>,
  ffi.Pointer<ffi.Int32>,
);
typedef _CSendRemoteControl = ffi.Int32 Function(ffi.Pointer<Utf8>);
typedef _DartSendRemoteControl = int Function(ffi.Pointer<Utf8>);
typedef _CSetFloatingWindow = ffi.Void Function(ffi.Int32);
typedef _DartSetFloatingWindow = void Function(int);

class TlsNativeBridge {
  static const String _prefsPeersKey = 'swiftdrop_trusted_peers_v1';

  ffi.DynamicLibrary? _lib;
  String localFingerprintHex = '';
  bool _initialized = false;

  final ValueNotifier<List<TrustedPeer>> trustedPeers = ValueNotifier<List<TrustedPeer>>([]);
  final ValueNotifier<CertChangeAlert?> certChangeAlert = ValueNotifier<CertChangeAlert?>(null);

  ffi.DynamicLibrary _openLib() {
    if (_lib != null) return _lib!;
    final dllPath = p.join(p.dirname(Platform.resolvedExecutable), 'swiftdrop_net.dll');
    _lib = ffi.DynamicLibrary.open(dllPath);
    return _lib!;
  }

  Future<void> ensureInitialized() async {
    if (_initialized) return;
    final supportDir = await getApplicationSupportDirectory();
    if (!await supportDir.exists()) {
      await supportDir.create(recursive: true);
    }
    final dpapiPath = p.join(supportDir.path, 'identity.dpapi');
    final lib = _openLib();
    final initFn = lib.lookupFunction<_CIdentityInit, _DartIdentityInit>('swiftdrop_identity_init');
    final pathPtr = dpapiPath.toNativeUtf16();
    final fpBuf = calloc<ffi.Uint8>(65).cast<Utf8>();
    try {
      final rc = initFn(pathPtr, fpBuf);
      if (rc == 0) {
        localFingerprintHex = fpBuf.toDartString().toLowerCase();
      }
    } finally {
      calloc.free(pathPtr);
      calloc.free(fpBuf);
    }
    await _loadTrustedPeers();
    _syncPinnedPeersToNative();
    _initialized = true;
  }

  String computeSas(String peerFp) {
    final lib = _openLib();
    final fn = lib.lookupFunction<_CComputeSas, _DartComputeSas>('swiftdrop_compute_sas');
    final a = localFingerprintHex.toNativeUtf8();
    final b = peerFp.toLowerCase().toNativeUtf8();
    final out = calloc<ffi.Uint8>(16).cast<Utf8>();
    try {
      fn(a, b, out);
      return out.toDartString();
    } finally {
      calloc.free(a);
      calloc.free(b);
      calloc.free(out);
    }
  }

  Future<void> _loadTrustedPeers() async {
    final prefs = await SharedPreferences.getInstance();
    final raw = prefs.getString(_prefsPeersKey);
    if (raw == null || raw.isEmpty) return;
    try {
      final list = (jsonDecode(raw) as List<dynamic>)
          .map((e) => TrustedPeer.fromJson(e as Map<String, dynamic>))
          .toList();
      trustedPeers.value = list;
    } catch (_) {}
  }

  Future<void> _saveTrustedPeers(List<TrustedPeer> list) async {
    trustedPeers.value = list;
    _syncPinnedPeersToNative();
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_prefsPeersKey, jsonEncode(list.map((e) => e.toJson()).toList()));
  }

  void _syncPinnedPeersToNative() {
    final lib = _openLib();
    final clearFn = lib.lookupFunction<_CClearPinned, _DartClearPinned>('swiftdrop_tls_clear_pinned_peers');
    final addFn = lib.lookupFunction<_CAddPinned, _DartAddPinned>('swiftdrop_tls_add_pinned_peer');
    clearFn();
    for (final p in trustedPeers.value) {
      final idPtr = p.deviceId.toNativeUtf8();
      final namePtr = p.deviceName.toNativeUtf8();
      final fpPtr = p.certSha256.toNativeUtf8();
      try {
        addFn(idPtr, namePtr, fpPtr, p.autoAccept ? 1 : 0);
      } finally {
        calloc.free(idPtr);
        calloc.free(namePtr);
        calloc.free(fpPtr);
      }
    }
  }

  TrustedPeer? findPeerByDeviceId(String deviceId) {
    for (final peer in trustedPeers.value) {
      if (peer.deviceId == deviceId) return peer;
    }
    return null;
  }

  Future<bool> pairPeer(String deviceId, String deviceName, String certSha256) async {
    final norm = certSha256.toLowerCase();
    final existing = findPeerByDeviceId(deviceId);
    if (existing != null && existing.certSha256 != norm) {
      certChangeAlert.value = CertChangeAlert(
        deviceId: existing.deviceId,
        deviceName: existing.deviceName,
        expectedSha256: existing.certSha256,
        actualSha256: norm,
      );
      return false;
    }
    final next = trustedPeers.value
        .where((p) => p.deviceId != deviceId && p.certSha256 != norm)
        .toList()
      ..add(TrustedPeer(
        deviceId: deviceId,
        deviceName: deviceName,
        certSha256: norm,
        pairedAtMs: DateTime.now().millisecondsSinceEpoch,
        autoAccept: existing?.autoAccept ?? false,
      ));
    await _saveTrustedPeers(next);
    return true;
  }

  Future<void> unpairPeer(String deviceId) async {
    final next = trustedPeers.value.where((p) => p.deviceId != deviceId).toList();
    await _saveTrustedPeers(next);
    if (certChangeAlert.value?.deviceId == deviceId) {
      certChangeAlert.value = null;
    }
  }

  void setAutoAcceptAll(bool enabled) {
    _openLib().lookupFunction<ffi.Void Function(ffi.Int32), void Function(int)>(
        'swiftdrop_tls_set_auto_accept_all')(enabled ? 1 : 0);
  }

  Future<void> setAutoAccept(String deviceId, bool autoAccept) async {
    final next = trustedPeers.value
        .map((p) => p.deviceId == deviceId ? p.copyWith(autoAccept: autoAccept) : p)
        .toList();
    await _saveTrustedPeers(next);
  }

  void reportKeyChanged(String deviceId, String deviceName, String expectedFp, String actualFp) {
    certChangeAlert.value = CertChangeAlert(
      deviceId: deviceId,
      deviceName: deviceName,
      expectedSha256: expectedFp,
      actualSha256: actualFp,
    );
  }

  int startTlsServer(String saveDir, String localId, String localName, int adbTlsPort) {
    final lib = _openLib();
    final fn = lib.lookupFunction<_CTlsSrvStart, _DartTlsSrvStart>('swiftdrop_tls_server_start');
    final dirPtr = saveDir.toNativeUtf16();
    final idPtr = localId.toNativeUtf8();
    final namePtr = localName.toNativeUtf8();
    final outPort = calloc<ffi.Int32>();
    try {
      final rc = fn(dirPtr, idPtr, namePtr, adbTlsPort, outPort);
      return rc == 0 ? outPort.value : 0;
    } finally {
      calloc.free(dirPtr);
      calloc.free(idPtr);
      calloc.free(namePtr);
      calloc.free(outPort);
    }
  }

  void stopTlsServer() {
    if (_lib == null) return;
    _lib!.lookupFunction<_CTlsSrvStop, _DartTlsSrvStop>('swiftdrop_tls_server_stop')();
  }

  Map<String, dynamic>? pollEvent() {
    if (_lib == null) return null;
    final fn = _lib!.lookupFunction<_CPollEvent, _DartPollEvent>('swiftdrop_tls_poll_event');
    final buf = calloc<ffi.Uint8>(4096).cast<Utf8>();
    try {
      final n = fn(buf, 4096);
      if (n <= 0) return null;
      return jsonDecode(buf.toDartString()) as Map<String, dynamic>;
    } catch (_) {
      return null;
    } finally {
      calloc.free(buf);
    }
  }

  void respondPair(String peerFp, bool accept) {
    final fn = _openLib().lookupFunction<_CRespondPair, _DartRespondPair>('swiftdrop_tls_respond_pair');
    final ptr = peerFp.toNativeUtf8();
    try {
      fn(ptr, accept ? 1 : 0);
    } finally {
      calloc.free(ptr);
    }
  }

  void respondOffer(String transferId, bool accept) {
    final fn = _openLib().lookupFunction<_CRespondOffer, _DartRespondOffer>('swiftdrop_tls_respond_offer');
    final ptr = transferId.toNativeUtf8();
    try {
      fn(ptr, accept ? 1 : 0);
    } finally {
      calloc.free(ptr);
    }
  }

  void setPaused(bool paused) {
    _openLib().lookupFunction<_CSetPaused, _DartSetPaused>('swiftdrop_tls_set_paused')(paused ? 1 : 0);
  }

  void cancelIncoming() {
    _openLib().lookupFunction<_CCancelIncoming, _DartCancelIncoming>('swiftdrop_tls_cancel_incoming')();
  }

  void dismissIncoming() {
    _openLib().lookupFunction<_CDismissIncoming, _DartDismissIncoming>('swiftdrop_tls_dismiss_incoming')();
  }

  ({int usbBytes, int wifiBytes, bool isPaused})? getChannelStats() {
    if (_lib == null) return null;
    final fn = _lib!.lookupFunction<_CGetChannelStats, _DartGetChannelStats>('swiftdrop_tls_get_channel_stats');
    final u = calloc<ffi.Int64>();
    final w = calloc<ffi.Int64>();
    final pFlag = calloc<ffi.Int32>();
    try {
      if (fn(u, w, pFlag) != 0) return null;
      return (usbBytes: u.value, wifiBytes: w.value, isPaused: pFlag.value != 0);
    } finally {
      calloc.free(u);
      calloc.free(w);
      calloc.free(pFlag);
    }
  }

  void sendRemoteControl(String path) {
    if (_lib == null) return;
    final fn = _lib!.lookupFunction<_CSendRemoteControl, _DartSendRemoteControl>('swiftdrop_tls_send_remote_control');
    final ptr = path.toNativeUtf8();
    try {
      fn(ptr);
    } finally {
      calloc.free(ptr);
    }
  }

  void setFloatingWindow(bool enabled) {
    _openLib().lookupFunction<_CSetFloatingWindow, _DartSetFloatingWindow>(
        'swiftdrop_set_floating_window')(enabled ? 1 : 0);
  }

  ({int status, int bytes, int total, bool hasWifi, bool hasUsb, String fileName})? getProgress() {
    if (_lib == null) return null;
    final fn = _lib!.lookupFunction<_CGetProgress, _DartGetProgress>('swiftdrop_tls_get_progress');
    final st = calloc<ffi.Int32>();
    final b = calloc<ffi.Int64>();
    final t = calloc<ffi.Int64>();
    final w = calloc<ffi.Int32>();
    final u = calloc<ffi.Int32>();
    final name = calloc<ffi.Uint8>(512).cast<Utf8>();
    try {
      if (fn(st, b, t, w, u, name, 512) != 0) return null;
      return (
        status: st.value,
        bytes: b.value,
        total: t.value,
        hasWifi: w.value != 0,
        hasUsb: u.value != 0,
        fileName: name.toDartString(),
      );
    } finally {
      calloc.free(st);
      calloc.free(b);
      calloc.free(t);
      calloc.free(w);
      calloc.free(u);
      calloc.free(name);
    }
  }

  (int handle, String actualPeerFp) openClient(String host, int port, {String expectedPeerFp = ''}) {
    final fn = _openLib().lookupFunction<_CClientOpen, _DartClientOpen>('swiftdrop_tls_client_open');
    final hPtr = host.toNativeUtf8();
    final ePtr = expectedPeerFp.toNativeUtf8();
    final aPtr = calloc<ffi.Uint8>(65).cast<Utf8>();
    try {
      final handle = fn(hPtr, port, ePtr, aPtr);
      return (handle, aPtr.toDartString());
    } finally {
      calloc.free(hPtr);
      calloc.free(ePtr);
      calloc.free(aPtr);
    }
  }

  void closeClient(int handle) {
    if (handle > 0) {
      _openLib().lookupFunction<_CClientClose, _DartClientClose>('swiftdrop_tls_client_close')(handle);
    }
  }

  ({int rc, int statusCode, String body}) clientRequest(int handle, String headers, [Uint8List? body]) {
    final fn = _openLib().lookupFunction<_CClientRequest, _DartClientRequest>('swiftdrop_tls_client_request');
    final hdrPtr = headers.toNativeUtf8();
    final bodyLen = body?.length ?? 0;
    final bodyPtr = bodyLen > 0 ? calloc<ffi.Uint8>(bodyLen) : ffi.nullptr;
    if (bodyLen > 0) {
      bodyPtr.asTypedList(bodyLen).setAll(0, body!);
    }
    final statusPtr = calloc<ffi.Int32>();
    final respPtr = calloc<ffi.Uint8>(16384).cast<Utf8>();
    try {
      final rc = fn(handle, hdrPtr, bodyPtr, bodyLen, statusPtr, respPtr, 16384);
      return (rc: rc, statusCode: statusPtr.value, body: rc == 0 ? respPtr.toDartString() : '');
    } finally {
      calloc.free(hdrPtr);
      if (bodyPtr != ffi.nullptr) calloc.free(bodyPtr);
      calloc.free(statusPtr);
      calloc.free(respPtr);
    }
  }
}
