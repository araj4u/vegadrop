import 'dart:convert';
import 'dart:ffi' as ffi;
import 'dart:io';
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as p;

typedef _CIdentityInit = ffi.Int32 Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>);
typedef _DartIdentityInit = int Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>);

typedef _CClearPinned = ffi.Void Function();
typedef _DartClearPinned = void Function();

typedef _CAddPinned = ffi.Void Function(ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Int32);
typedef _DartAddPinned = void Function(ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, int);

typedef _CTlsSrvStart = ffi.Int32 Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, ffi.Int32, ffi.Pointer<ffi.Int32>);
typedef _DartTlsSrvStart = int Function(ffi.Pointer<Utf16>, ffi.Pointer<Utf8>, ffi.Pointer<Utf8>, int, ffi.Pointer<ffi.Int32>);

typedef _CTlsSrvStop = ffi.Void Function();
typedef _DartTlsSrvStop = void Function();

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

void main() {
  final dllPath = p.normalize(p.join(
    Directory.current.path,
    'build',
    'windows',
    'x64',
    'runner',
    'Debug',
    'swiftdrop_net.dll',
  ));

  test('Schannel mTLS 1.3 security, pinning, and hostile upload rejection', () async {
    expect(File(dllPath).existsSync(), isTrue, reason: 'Missing $dllPath');
    final lib = ffi.DynamicLibrary.open(dllPath);

    final idInit = lib.lookupFunction<_CIdentityInit, _DartIdentityInit>('swiftdrop_identity_init');
    final clearPinned = lib.lookupFunction<_CClearPinned, _DartClearPinned>('swiftdrop_tls_clear_pinned_peers');
    final addPinned = lib.lookupFunction<_CAddPinned, _DartAddPinned>('swiftdrop_tls_add_pinned_peer');
    final srvStart = lib.lookupFunction<_CTlsSrvStart, _DartTlsSrvStart>('swiftdrop_tls_server_start');
    final srvStop = lib.lookupFunction<_CTlsSrvStop, _DartTlsSrvStop>('swiftdrop_tls_server_stop');
    final cliOpen = lib.lookupFunction<_CClientOpen, _DartClientOpen>('swiftdrop_tls_client_open');
    final cliClose = lib.lookupFunction<_CClientClose, _DartClientClose>('swiftdrop_tls_client_close');
    final cliReq = lib.lookupFunction<_CClientRequest, _DartClientRequest>('swiftdrop_tls_client_request');

    final tempDir = await Directory.systemTemp.createTemp('swiftdrop_tls_test_');
    final dpapiPath = p.join(tempDir.path, 'identity.dpapi');
    final saveDir = p.join(tempDir.path, 'downloads');
    await Directory(saveDir).create();

    final dpapiPtr = dpapiPath.toNativeUtf16();
    final fpBuf = calloc<ffi.Uint8>(65).cast<Utf8>();
    expect(idInit(dpapiPtr, fpBuf), 0);
    final localFp = fpBuf.toDartString().toLowerCase();
    expect(localFp.length, 64);
    calloc.free(dpapiPtr);
    calloc.free(fpBuf);

    clearPinned();

    final savePtr = saveDir.toNativeUtf16();
    final idPtr = 'win-test-1'.toNativeUtf8();
    final namePtr = 'WinTest'.toNativeUtf8();
    final wifiPortPtr = calloc<ffi.Int32>();
    expect(srvStart(savePtr, idPtr, namePtr, 53398, wifiPortPtr), 0);
    final tlsPort = wifiPortPtr.value;
    expect(tlsPort, greaterThan(0));
    calloc.free(savePtr);
    calloc.free(idPtr);
    calloc.free(namePtr);
    calloc.free(wifiPortPtr);

    try {
      // 1. Plaintext HTTP request to mTLS port must fail
      final plainSock = await Socket.connect('127.0.0.1', tlsPort);
      plainSock.write('GET /pair/status HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n');
      await plainSock.flush();
      final plainResp = await plainSock.fold<List<int>>([], (a, b) => a..addAll(b));
      expect(plainResp, isEmpty);
      await plainSock.close();

      // 2. Unpinned mTLS client can reach /pair/status, but is rejected (403) on /upload, /role, /pause, /cancel, /nettest
      final hostPtr = '127.0.0.1'.toNativeUtf8();
      final emptyPtr = ''.toNativeUtf8();
      final actualFpPtr = calloc<ffi.Uint8>(65).cast<Utf8>();
      final handle = cliOpen(hostPtr, tlsPort, emptyPtr, actualFpPtr);
      expect(handle, greaterThan(0));
      expect(actualFpPtr.toDartString().toLowerCase(), localFp);

      int sendReq(int h, String hdr, [Uint8List? body]) {
        final hp = hdr.toNativeUtf8();
        final bl = body?.length ?? 0;
        final bp = bl > 0 ? calloc<ffi.Uint8>(bl) : ffi.nullptr;
        if (bl > 0) bp.asTypedList(bl).setAll(0, body!);
        final st = calloc<ffi.Int32>();
        final rp = calloc<ffi.Uint8>(4096).cast<Utf8>();
        try {
          final rc = cliReq(h, hp, bp, bl, st, rp, 4096);
          return rc == 0 ? st.value : rc;
        } finally {
          calloc.free(hp);
          if (bp != ffi.nullptr) calloc.free(bp);
          calloc.free(st);
          calloc.free(rp);
        }
      }

      expect(sendReq(handle, 'GET /pair/status HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n'), 200);
      expect(sendReq(handle, 'POST /role?mode=receive HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n'), 403);
      cliClose(handle);

      // 3. Mismatched expected fingerprint must be rejected (-2)
      final wrongFpPtr = ('0' * 64).toNativeUtf8();
      final badHandle = cliOpen(hostPtr, tlsPort, wrongFpPtr, actualFpPtr);
      expect(badHandle, -2);
      calloc.free(wrongFpPtr);

      // 4. Pin localFp with autoAccept=1, then test hostile uploads & valid upload
      final peerIdPtr = 'win-test-1'.toNativeUtf8();
      final peerNamePtr = 'WinTest'.toNativeUtf8();
      final peerFpPtr = localFp.toNativeUtf8();
      addPinned(peerIdPtr, peerNamePtr, peerFpPtr, 1);
      calloc.free(peerIdPtr);
      calloc.free(peerNamePtr);

      // Hostile X-File-Name: ../evil.txt -> 400 (server closes socket on error)
      final h1 = cliOpen(hostPtr, tlsPort, peerFpPtr, actualFpPtr);
      expect(h1, greaterThan(0));
      expect(
        sendReq(h1, 'POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nX-File-Name: ../evil.txt\r\nX-File-Size: 4\r\nContent-Length: 4\r\nConnection: close\r\n\r\n', Uint8List.fromList([1, 2, 3, 4])),
        400,
      );
      cliClose(h1);

      // Hostile X-File-Name: CON.txt -> 400
      final h2 = cliOpen(hostPtr, tlsPort, peerFpPtr, actualFpPtr);
      expect(h2, greaterThan(0));
      expect(
        sendReq(h2, 'POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nX-File-Name: CON.txt\r\nX-File-Size: 4\r\nContent-Length: 4\r\nConnection: close\r\n\r\n', Uint8List.fromList([1, 2, 3, 4])),
        400,
      );
      cliClose(h2);

      // Hostile oversized offset -> 400
      final h3 = cliOpen(hostPtr, tlsPort, peerFpPtr, actualFpPtr);
      expect(h3, greaterThan(0));
      expect(
        sendReq(h3, 'POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nX-File-Name: ok.bin\r\nX-File-Size: 4\r\nX-Total-Size: 4\r\nX-Chunk-Offset: 2\r\nX-Transfer-Id: t1\r\nContent-Length: 4\r\nConnection: close\r\n\r\n', Uint8List.fromList([1, 2, 3, 4])),
        400,
      );
      cliClose(h3);

      final pinnedHandle = cliOpen(hostPtr, tlsPort, peerFpPtr, actualFpPtr);
      expect(pinnedHandle, greaterThan(0));
      calloc.free(peerFpPtr);

      // Valid offer + upload -> 200 & file written with exact bytes
      final offerBody = Uint8List.fromList(utf8.encode(jsonEncode({
        'transferId': 't-valid-1',
        'fileCount': 1,
        'totalBytes': 5,
        'name': 'hello_tls.txt',
      })));
      expect(
        sendReq(pinnedHandle, 'POST /transfer/offer HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: ${offerBody.length}\r\nConnection: keep-alive\r\n\r\n', offerBody),
        200,
      );
      final payload = Uint8List.fromList(utf8.encode('hello'));
      expect(
        sendReq(pinnedHandle, 'POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nX-File-Name: hello_tls.txt\r\nX-File-Size: 5\r\nX-Total-Size: 5\r\nX-Chunk-Offset: 0\r\nX-Transfer-Id: t-valid-1\r\nContent-Length: 5\r\nConnection: close\r\n\r\n', payload),
        200,
      );
      cliClose(pinnedHandle);

      final savedFile = File(p.join(saveDir, 'hello_tls.txt'));
      expect(savedFile.existsSync(), isTrue);
      expect(await savedFile.readAsString(), 'hello');

      calloc.free(hostPtr);
      calloc.free(emptyPtr);
      calloc.free(actualFpPtr);
    } finally {
      srvStop();
      await tempDir.delete(recursive: true);
    }
  });
}
