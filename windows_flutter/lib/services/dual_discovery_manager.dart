import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import 'package:nsd/nsd.dart' as nsd;

import '../models/peer_device.dart';

/// Dual-transport peer discovery on Windows:
/// 1. ADB USB bridge monitor every 2s (adb devices, forward 53317, reverse 53318, query 127.0.0.1:53317/info)
/// 2. Zero-config Wi-Fi mDNS via nsd (_swiftdrop._tcp)
/// Deduplicates peers by id, preferring USB • ADB over Wi-Fi.
class DualDiscoveryManager {
  DualDiscoveryManager({
    required this.deviceId,
    required this.deviceNameProvider,
  });

  static const String serviceType = '_swiftdrop._tcp';
  static const int androidAdbPort = 53317;
  static const int windowsAdbPort = 53318;
  static const int androidAdbTlsPort = 53327;
  static const int windowsAdbTlsPort = 53328;
  static const int udpBeaconPort = 53319;

  final String deviceId;
  final String Function() deviceNameProvider;

  final ValueNotifier<List<PeerDevice>> peers = ValueNotifier<List<PeerDevice>>(const []);
  final ValueNotifier<bool> adbConnected = ValueNotifier<bool>(false);
  final ValueNotifier<bool> wifiReady = ValueNotifier<bool>(false);
  final ValueNotifier<TransportPreference> transportPreference =
      ValueNotifier<TransportPreference>(TransportPreference.dual);

  void Function(String message)? onTransportEvent;

  bool _hasInitializedAvailability = false;
  bool _prevWifiAvail = false;
  bool _prevUsbAvail = false;

  void setTransportPreference(TransportPreference pref) {
    transportPreference.value = pref;
    _publishMergedPeers();
  }

  (PeerDevice?, PeerDevice?) getTransports(String peerId) {
    return (_adbPeers[peerId] ?? _usbTetherPeers[peerId], _mdnsPeers[peerId]);
  }

  bool isUsbRemoteIp(String ip) => _isFromUsbSubnet(ip);

  final Map<String, PeerDevice> _adbPeers = {};
  final Map<String, PeerDevice> _usbTetherPeers = {};
  final Map<String, PeerDevice> _mdnsPeers = {};
  final Map<String, DateTime> _beaconLastSeen = {};
  final Map<String, DateTime> _usbTetherLastSeen = {};
  final Map<String, String> _serviceNameToId = {};
  final Set<String> _localUsbPrefixes = {};
  final Set<String> _learnedUsbPrefixes = {};
  String _lastInterfaceSignature = '';

  Timer? _adbTimer;
  Timer? _beaconTimer;
  RawDatagramSocket? _udpSocket;
  int _wifiPort = 0;
  bool _adbCheckInFlight = false;
  nsd.Registration? _registration;
  nsd.Discovery? _discovery;

  Future<void> start(int wifiPort) async {
    _wifiPort = wifiPort;
    wifiReady.value = await _hasActiveWifiOrLan();
    _publishMergedPeers();
    _startAdbMonitor();
    await _startMdns(wifiPort);
    await _startUdpBeacon(wifiPort);
  }

  Future<void> updateDeviceName(int wifiPort) async {
    _wifiPort = wifiPort;
    if (_registration != null) {
      try {
        await nsd.unregister(_registration!);
      } catch (_) {}
      _registration = null;
    }
    await _registerService(wifiPort);
    _sendUdpBeacon();
  }

  Future<void> stop() async {
    _adbTimer?.cancel();
    _adbTimer = null;
    _beaconTimer?.cancel();
    _beaconTimer = null;
    _udpSocket?.close();
    _udpSocket = null;
    if (_discovery != null) {
      try {
        await nsd.stopDiscovery(_discovery!);
      } catch (_) {}
      _discovery = null;
    }
    if (_registration != null) {
      try {
        await nsd.unregister(_registration!);
      } catch (_) {}
      _registration = null;
    }
    wifiReady.value = false;
  }

  Future<void> refreshNow() async {
    _adbCheckInFlight = false;
    await Future.wait([
      _pollAdb(),
      _restartUdpAndBeacon(),
    ]);
  }

  Future<void> _restartUdpAndBeacon() async {
    if (_wifiPort > 0) {
      await _startUdpBeacon(_wifiPort);
    }
  }

  void _startAdbMonitor() {
    _adbTimer?.cancel();
    _pollAdb();
    _adbTimer = Timer.periodic(const Duration(seconds: 1), (_) => _pollAdb());
  }

  Future<void> _pollAdb() async {
    if (_adbCheckInFlight) return;
    _adbCheckInFlight = true;
    try {
      final result = await Process.run('adb', ['devices'], runInShell: false)
          .timeout(const Duration(seconds: 3));
      if (result.exitCode != 0) {
        _clearAdbPeers();
        return;
      }

      final lines = LineSplitter.split(result.stdout.toString());
      final authorized = lines.any((line) {
        final trimmed = line.trim();
        return trimmed.isNotEmpty &&
            !trimmed.startsWith('List of devices') &&
            trimmed.endsWith('\tdevice');
      });

      if (!authorized) {
        _clearAdbPeers();
        return;
      }

      await Process.run(
        'adb',
        ['forward', 'tcp:$androidAdbPort', 'tcp:$androidAdbPort'],
        runInShell: false,
      ).timeout(const Duration(seconds: 3));
      await Process.run(
        'adb',
        ['reverse', 'tcp:$windowsAdbPort', 'tcp:$windowsAdbPort'],
        runInShell: false,
      ).timeout(const Duration(seconds: 3));
      await Process.run(
        'adb',
        ['forward', 'tcp:$androidAdbTlsPort', 'tcp:$androidAdbTlsPort'],
        runInShell: false,
      ).timeout(const Duration(seconds: 3));
      await Process.run(
        'adb',
        ['reverse', 'tcp:$windowsAdbTlsPort', 'tcp:$windowsAdbTlsPort'],
        runInShell: false,
      ).timeout(const Duration(seconds: 3));

      final response = await http
          .get(Uri.parse('http://127.0.0.1:$androidAdbPort/info'))
          .timeout(const Duration(milliseconds: 900));

      if (response.statusCode == 200) {
        final json = jsonDecode(response.body) as Map<String, dynamic>;
        final id = (json['id'] ?? '').toString();
        if (id.isNotEmpty && id != deviceId) {
          _adbPeers
            ..clear()
            ..[id] = PeerDevice(
              id: id,
              name: (json['name'] ?? 'Android Phone').toString(),
              platform: (json['platform'] ?? 'android').toString(),
              host: '127.0.0.1',
              port: androidAdbPort,
              transport: TransportType.usbAdb,
              tlsEnabled: (json['tlsEnabled'] as bool?) ?? false,
              tlsPort: (json['adbTlsPort'] as num?)?.toInt() ?? androidAdbTlsPort,
              allowLegacy: (json['allowLegacy'] as bool?) ?? false,
              isReceiveMode: (json['isReceive'] as bool?) ?? false,
            );
          adbConnected.value = _adbPeers.isNotEmpty || _usbTetherPeers.isNotEmpty;
          _publishMergedPeers();
          return;
        }
      }
      _clearAdbPeers();
    } catch (_) {
      _clearAdbPeers();
    } finally {
      _adbCheckInFlight = false;
    }
  }

  void _clearAdbPeers() {
    final usbReadyNow = _usbTetherPeers.isNotEmpty;
    if (_adbPeers.isNotEmpty || adbConnected.value != usbReadyNow) {
      _adbPeers.clear();
      adbConnected.value = usbReadyNow;
      _publishMergedPeers();
    }
  }

  Future<void> _startMdns(int port) async {
    await _registerService(port);
    try {
      _discovery = await nsd.startDiscovery(
        serviceType,
        ipLookupType: nsd.IpLookupType.v4,
      );
      _discovery!.addServiceListener((service, status) {
        if (status == nsd.ServiceStatus.found) {
          _onServiceFound(service);
        } else if (status == nsd.ServiceStatus.lost) {
          _onServiceLost(service);
        }
      });
      wifiReady.value = await _hasActiveWifiOrLan();
    } catch (_) {
      wifiReady.value = false;
    }
  }

  Future<void> _registerService(int port) async {
    if (port <= 0) return;
    try {
      _registration = await nsd.register(
        nsd.Service(
          name: 'SwiftDrop-${deviceId.substring(0, 6)}',
          type: serviceType,
          port: port,
          txt: {
            'id': Uint8List.fromList(utf8.encode(deviceId)),
            'name': Uint8List.fromList(utf8.encode(deviceNameProvider())),
            'platform': Uint8List.fromList(utf8.encode('windows')),
          },
        ),
      );
      wifiReady.value = await _hasActiveWifiOrLan();
    } catch (_) {
      wifiReady.value = false;
    }
  }

  Future<void> _onServiceFound(nsd.Service service) async {
    final host = service.host;
    final port = service.port;
    if (host == null || port == null || port <= 0) return;

    final txt = service.txt ?? const {};
    final id = _decodeTxt(txt['id']) ?? service.name ?? '$host:$port';
    if (id == deviceId) return;

    final name = _decodeTxt(txt['name']) ?? service.name ?? host;
    final platform = _decodeTxt(txt['platform']) ?? 'android';

    final info = await _fetchInfoJson(host, port);
    final peerTlsEnabled = (info?['tlsEnabled'] as bool?) ?? (_decodeTxt(txt['tlsEnabled']) == 'true');
    final peerTlsPort = (info?['tlsPort'] as num?)?.toInt() ??
        int.tryParse(_decodeTxt(txt['tlsPort']) ?? '') ??
        0;
    final peerAllowLegacy = (info?['allowLegacy'] as bool?) ?? false;
    final peerIsReceive = (info?['isReceive'] as bool?) ?? false;

    if (service.name != null) {
      _serviceNameToId[service.name!] = id;
    }
    if (_isFromUsbSubnet(host)) {
      _usbTetherLastSeen[id] = DateTime.now();
      _usbTetherPeers[id] = PeerDevice(
        id: id,
        name: name,
        platform: platform,
        host: host,
        port: port,
        transport: TransportType.usbAdb,
        tlsEnabled: peerTlsEnabled,
        tlsPort: peerTlsPort,
        allowLegacy: peerAllowLegacy,
        isReceiveMode: peerIsReceive,
      );
      adbConnected.value = true;
    } else {
      _mdnsPeers[id] = PeerDevice(
        id: id,
        name: name,
        platform: platform,
        host: host,
        port: port,
        transport: TransportType.wifiMdns,
        tlsEnabled: peerTlsEnabled,
        tlsPort: peerTlsPort,
        allowLegacy: peerAllowLegacy,
        isReceiveMode: peerIsReceive,
      );
    }
    _publishMergedPeers();
  }

  void _onServiceLost(nsd.Service service) {
    final lostId = service.name != null ? _serviceNameToId.remove(service.name!) : null;
    if (lostId != null) {
      _mdnsPeers.remove(lostId);
      _publishMergedPeers();
    }
  }

  Future<void> _startUdpBeacon(int port) async {
    if (port <= 0) return;
    try {
      _udpSocket?.close();
      _udpSocket = await RawDatagramSocket.bind(
        InternetAddress.anyIPv4,
        udpBeaconPort,
        reuseAddress: true,
      );
      _udpSocket!.broadcastEnabled = true;
      _udpSocket!.listen((event) {
        if (event == RawSocketEvent.read) {
          final dg = _udpSocket?.receive();
          if (dg == null) return;
          _handleUdpBeacon(dg);
        }
      });
      wifiReady.value = await _hasActiveWifiOrLan();
      _sendUdpBeacon();
      _beaconTimer?.cancel();
      _beaconTimer = Timer.periodic(const Duration(seconds: 1), (_) {
        _sendUdpBeacon();
        _pruneStaleBeacons();
      });
    } catch (_) {}
  }

  bool _isWifiInterface(String name) {
    final lower = name.toLowerCase();
    return lower.contains('wi-fi') ||
        lower.contains('wifi') ||
        lower.contains('wlan');
  }

  bool _isVirtualOrLoopbackInterface(String name) {
    final lower = name.toLowerCase();
    return lower.contains('vethernet') ||
        lower.contains('hyper-v') ||
        lower.contains('vmware') ||
        lower.contains('virtual') ||
        lower.contains('vbox') ||
        lower.contains('wsl') ||
        lower.contains('loopback') ||
        lower.contains('bluetooth') ||
        lower.contains('tailscale') ||
        lower.contains('zerotier') ||
        lower.contains('tun') ||
        lower.contains('tap');
  }

  Future<bool> _hasActiveWifiOrLan() async {
    try {
      final interfaces = await NetworkInterface.list(type: InternetAddressType.IPv4);
      for (final iface in interfaces) {
        if (!_isWifiInterface(iface.name) || _isVirtualOrLoopbackInterface(iface.name)) {
          continue;
        }
        for (final addr in iface.addresses) {
          if (!addr.isLoopback && !addr.address.startsWith('169.254.')) {
            return true;
          }
        }
      }
    } catch (_) {}
    return false;
  }

  bool _isUsbTetherInterface(String name) {
    final lower = name.toLowerCase();
    if (lower.contains('wi-fi') ||
        lower.contains('wifi') ||
        lower.contains('wlan') ||
        lower.contains('vethernet') ||
        lower.contains('loopback') ||
        lower.contains('bluetooth')) {
      return false;
    }
    return lower.contains('rndis') ||
        lower.contains('remote ndis') ||
        lower.contains('usb') ||
        lower.contains('tether') ||
        lower.contains('android') ||
        lower.contains('cdc');
  }

  bool _isFromUsbSubnet(String ip) {
    final parts = ip.split('.');
    if (parts.length != 4) return false;
    final prefix = '${parts[0]}.${parts[1]}.${parts[2]}';
    return _localUsbPrefixes.contains(prefix) ||
        _learnedUsbPrefixes.contains(prefix);
  }

  Future<void> _sendUdpBeacon() async {
    final sock = _udpSocket;
    if (sock == null || _wifiPort <= 0) return;

    final wifiPayload = utf8.encode(jsonEncode({
      'id': deviceId,
      'name': deviceNameProvider(),
      'platform': 'windows',
      'port': _wifiPort,
      'link': 'wifi',
    }));
    final usbPayload = utf8.encode(jsonEncode({
      'id': deviceId,
      'name': deviceNameProvider(),
      'platform': 'windows',
      'port': _wifiPort,
      'link': 'usb',
    }));

    final wifiTargets = <InternetAddress>{InternetAddress('255.255.255.255')};
    final usbTargets = <InternetAddress>{};
    _localUsbPrefixes.clear();
    final sigParts = <String>[];

    bool hasWifi = false;
    try {
      final interfaces = await NetworkInterface.list(type: InternetAddressType.IPv4);
      for (final iface in interfaces) {
        final isUsb = _isUsbTetherInterface(iface.name);
        final isWifi = _isWifiInterface(iface.name);
        final isVirt = _isVirtualOrLoopbackInterface(iface.name);
        for (final addr in iface.addresses) {
          if (isWifi && !isVirt && !addr.isLoopback && !addr.address.startsWith('169.254.')) {
            hasWifi = true;
          }
          sigParts.add('${iface.name}:${addr.address}');
          final parts = addr.address.split('.');
          if (parts.length == 4) {
            final prefix = '${parts[0]}.${parts[1]}.${parts[2]}';
            if (isUsb || _learnedUsbPrefixes.contains(prefix)) {
              _localUsbPrefixes.add(prefix);
              usbTargets.add(InternetAddress('$prefix.255'));
              usbTargets.add(InternetAddress('$prefix.1'));
              usbTargets.add(InternetAddress('$prefix.129'));
            } else if (!_isVirtualOrLoopbackInterface(iface.name)) {
              wifiTargets.add(InternetAddress('$prefix.255'));
              wifiTargets.add(InternetAddress('$prefix.1'));
            }
          }
        }
      }
      if (wifiReady.value != hasWifi) {
        wifiReady.value = hasWifi;
        if (!hasWifi) {
          _mdnsPeers.clear();
          _beaconLastSeen.clear();
        } else if (_wifiPort > 0) {
          unawaited(_startMdns(_wifiPort));
        }
        _publishMergedPeers();
      }
      sigParts.sort();
      final newSig = sigParts.join('|');
      if (_lastInterfaceSignature.isNotEmpty && newSig != _lastInterfaceSignature) {
        _lastInterfaceSignature = newSig;
        // Interface added or changed (e.g., USB Tethering plugged in): also re-poll ADB.
        unawaited(_pollAdb());
      } else {
        _lastInterfaceSignature = newSig;
      }
    } catch (_) {}

    for (final target in wifiTargets) {
      try {
        sock.send(wifiPayload, target, udpBeaconPort);
      } catch (_) {}
    }
    for (final target in usbTargets) {
      try {
        sock.send(usbPayload, target, udpBeaconPort);
      } catch (_) {}
    }
  }

  Future<void> _handleUdpBeacon(Datagram dg) async {
    try {
      final json = jsonDecode(utf8.decode(dg.data)) as Map<String, dynamic>;
      final id = (json['id'] ?? '').toString();
      if (id.isEmpty || id == deviceId) return;
      final port = (json['port'] as num?)?.toInt() ?? 0;
      if (port <= 0) return;
      final name = (json['name'] ?? dg.address.address).toString();
      final platform = (json['platform'] ?? 'android').toString();
      final link = (json['link'] ?? '').toString();
      final isUsb = link == 'usb' || _isFromUsbSubnet(dg.address.address);

      if (isUsb) {
        final parts = dg.address.address.split('.');
        if (parts.length == 4) {
          final prefix = '${parts[0]}.${parts[1]}.${parts[2]}';
          _localUsbPrefixes.add(prefix);
          _learnedUsbPrefixes.add(prefix);
        }
        if (_mdnsPeers[id] != null && _isFromUsbSubnet(_mdnsPeers[id]!.host)) {
          _mdnsPeers.remove(id);
        }
        final existing = _usbTetherPeers[id];
        final info = (existing == null || existing.tlsPort == 0 || existing.port != port)
            ? await _fetchInfoJson(dg.address.address, port)
            : null;
        _usbTetherLastSeen[id] = DateTime.now();
        _usbTetherPeers[id] = PeerDevice(
          id: id,
          name: name,
          platform: platform,
          host: dg.address.address,
          port: port,
          transport: TransportType.usbAdb,
          tlsEnabled: (info?['tlsEnabled'] as bool?) ?? existing?.tlsEnabled ?? false,
          tlsPort: (info?['tlsPort'] as num?)?.toInt() ?? existing?.tlsPort ?? 0,
          allowLegacy: (info?['allowLegacy'] as bool?) ?? existing?.allowLegacy ?? false,
          isReceiveMode: (info?['isReceive'] as bool?) ?? existing?.isReceiveMode ?? false,
        );
        adbConnected.value = true;
      } else {
        final existing = _mdnsPeers[id];
        final info = (existing == null || existing.tlsPort == 0 || existing.port != port)
            ? await _fetchInfoJson(dg.address.address, port)
            : null;
        _beaconLastSeen[id] = DateTime.now();
        _mdnsPeers[id] = PeerDevice(
          id: id,
          name: name,
          platform: platform,
          host: dg.address.address,
          port: port,
          transport: TransportType.wifiMdns,
          tlsEnabled: (info?['tlsEnabled'] as bool?) ?? existing?.tlsEnabled ?? false,
          tlsPort: (info?['tlsPort'] as num?)?.toInt() ?? existing?.tlsPort ?? 0,
          allowLegacy: (info?['allowLegacy'] as bool?) ?? existing?.allowLegacy ?? false,
          isReceiveMode: (info?['isReceive'] as bool?) ?? existing?.isReceiveMode ?? false,
        );
      }
      _publishMergedPeers();
    } catch (_) {}
  }

  void _pruneStaleBeacons() {
    final cutoff = DateTime.now().subtract(const Duration(seconds: 4));
    var changed = false;
    _beaconLastSeen.removeWhere((id, lastSeen) {
      if (lastSeen.isBefore(cutoff)) {
        if (!_serviceNameToId.containsValue(id)) {
          _mdnsPeers.remove(id);
          changed = true;
        }
        return true;
      }
      return false;
    });
    _usbTetherLastSeen.removeWhere((id, lastSeen) {
      if (lastSeen.isBefore(cutoff)) {
        _usbTetherPeers.remove(id);
        changed = true;
        return true;
      }
      return false;
    });
    if (changed) {
      adbConnected.value = _adbPeers.isNotEmpty || _usbTetherPeers.isNotEmpty;
      _publishMergedPeers();
    }
  }

  String? _decodeTxt(Uint8List? bytes) {
    if (bytes == null || bytes.isEmpty) return null;
    return utf8.decode(bytes, allowMalformed: true);
  }

  Future<Map<String, dynamic>?> _fetchInfoJson(String host, int port) async {
    try {
      final resp = await http
          .get(Uri.parse('http://$host:$port/info'))
          .timeout(const Duration(milliseconds: 650));
      if (resp.statusCode == 200) {
        return jsonDecode(resp.body) as Map<String, dynamic>;
      }
    } catch (_) {}
    return null;
  }

  void _publishMergedPeers() {
    final usbMap = <String, PeerDevice>{
      ..._usbTetherPeers,
      ..._adbPeers,
    };
    final wifiAvail = wifiReady.value || _mdnsPeers.isNotEmpty;
    final usbAvail = adbConnected.value || usbMap.isNotEmpty;

    if (!_hasInitializedAvailability) {
      if (wifiAvail && usbAvail) {
        transportPreference.value = TransportPreference.dual;
      } else if (wifiAvail) {
        transportPreference.value = TransportPreference.wifiOnly;
      } else if (usbAvail) {
        transportPreference.value = TransportPreference.usbOnly;
      }
      _prevWifiAvail = wifiAvail;
      _prevUsbAvail = usbAvail;
      _hasInitializedAvailability = true;
    } else if (wifiAvail != _prevWifiAvail || usbAvail != _prevUsbAvail) {
      final wasSingle =
          (_prevWifiAvail != _prevUsbAvail) && (_prevWifiAvail || _prevUsbAvail);
      if (wifiAvail && usbAvail) {
        transportPreference.value = TransportPreference.dual;
      } else if (wifiAvail) {
        transportPreference.value = TransportPreference.wifiOnly;
      } else if (usbAvail) {
        transportPreference.value = TransportPreference.usbOnly;
      }
      String? message;
      if (wifiAvail && usbAvail && wasSingle) {
        message = '⚡ Fusion mode activated — USB + Wi-Fi combined';
      } else if (_prevUsbAvail && !usbAvail) {
        message = wifiAvail
            ? '🔌 USB disconnected — switched to Wi-Fi'
            : '🔌 USB disconnected';
      } else if (_prevWifiAvail && !wifiAvail) {
        message = usbAvail
            ? '📶 Wi-Fi disconnected — switched to USB'
            : '📶 Wi-Fi disconnected';
      }
      if (message != null) {
        onTransportEvent?.call(message);
      }
      _prevWifiAvail = wifiAvail;
      _prevUsbAvail = usbAvail;
    }
    final merged = <String, PeerDevice>{};
    switch (transportPreference.value) {
      case TransportPreference.dual:
        merged.addAll(_mdnsPeers);
        for (final entry in usbMap.entries) {
          final hasWifi = _mdnsPeers.containsKey(entry.key);
          merged[entry.key] = hasWifi
              ? PeerDevice(
                  id: entry.value.id,
                  name: entry.value.name,
                  platform: entry.value.platform,
                  host: entry.value.host,
                  port: entry.value.port,
                  transport: TransportType.dual,
                  tlsEnabled: entry.value.tlsEnabled,
                  tlsPort: entry.value.tlsPort,
                  allowLegacy: entry.value.allowLegacy,
                  isReceiveMode: entry.value.isReceiveMode,
                )
              : entry.value;
        }
      case TransportPreference.usbOnly:
        merged.addAll(usbMap);
      case TransportPreference.wifiOnly:
        merged.addAll(_mdnsPeers);
    }

    final list = merged.values.toList()
      ..sort((a, b) {
        if (a.transport != b.transport) {
          return a.transport == TransportType.usbAdb ? -1 : 1;
        }
        return a.name.toLowerCase().compareTo(b.name.toLowerCase());
      });
    peers.value = list;
  }
}
