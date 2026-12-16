enum TransportType {
  dual,
  usbAdb,
  wifiMdns;

  String get badgeLabel => switch (this) {
        TransportType.dual => 'USB + Wi-Fi',
        TransportType.usbAdb => 'USB Cable',
        TransportType.wifiMdns => 'Wi-Fi',
      };
}

enum TransportPreference {
  dual,
  usbOnly,
  wifiOnly;

  String get label => switch (this) {
        TransportPreference.dual => 'Fusion',
        TransportPreference.usbOnly => 'USB',
        TransportPreference.wifiOnly => 'Wi-Fi',
      };
}

class PeerDevice {
  const PeerDevice({
    required this.id,
    required this.name,
    required this.platform,
    required this.host,
    required this.port,
    required this.transport,
    this.tlsEnabled = false,
    this.tlsPort = 0,
    this.allowLegacy = false,
    this.isReceiveMode = false,
  });

  final String id;
  final String name;
  final String platform;
  final String host;
  final int port;
  final TransportType transport;
  final bool tlsEnabled;
  final int tlsPort;
  final bool allowLegacy;
  final bool isReceiveMode;

  int effectivePort(bool useTls) => (useTls && tlsPort > 0) ? tlsPort : port;
}

class TrustedPeer {
  const TrustedPeer({
    required this.deviceId,
    required this.deviceName,
    required this.certSha256,
    required this.pairedAtMs,
    this.autoAccept = false,
  });

  final String deviceId;
  final String deviceName;
  final String certSha256;
  final int pairedAtMs;
  final bool autoAccept;

  TrustedPeer copyWith({bool? autoAccept}) => TrustedPeer(
        deviceId: deviceId,
        deviceName: deviceName,
        certSha256: certSha256,
        pairedAtMs: pairedAtMs,
        autoAccept: autoAccept ?? this.autoAccept,
      );

  Map<String, dynamic> toJson() => {
        'deviceId': deviceId,
        'deviceName': deviceName,
        'certSha256': certSha256,
        'pairedAtMs': pairedAtMs,
        'autoAccept': autoAccept,
      };

  factory TrustedPeer.fromJson(Map<String, dynamic> j) => TrustedPeer(
        deviceId: j['deviceId'] as String,
        deviceName: (j['deviceName'] as String?) ?? 'Device',
        certSha256: ((j['certSha256'] as String?) ?? '').toLowerCase(),
        pairedAtMs: (j['pairedAtMs'] as num?)?.toInt() ?? 0,
        autoAccept: (j['autoAccept'] as bool?) ?? false,
      );
}

class PendingPairing {
  const PendingPairing({
    required this.deviceId,
    required this.deviceName,
    required this.peerCertSha256,
    required this.sasCode,
  });

  final String deviceId;
  final String deviceName;
  final String peerCertSha256;
  final String sasCode;
}

class PendingTransferOffer {
  const PendingTransferOffer({
    required this.transferId,
    required this.peerDeviceId,
    required this.peerDeviceName,
    required this.peerCertSha256,
    required this.fileCount,
    required this.totalBytes,
    required this.primaryFileName,
  });

  final String transferId;
  final String peerDeviceId;
  final String peerDeviceName;
  final String peerCertSha256;
  final int fileCount;
  final int totalBytes;
  final String primaryFileName;
}

class CertChangeAlert {
  const CertChangeAlert({
    required this.deviceId,
    required this.deviceName,
    required this.expectedSha256,
    required this.actualSha256,
  });

  final String deviceId;
  final String deviceName;
  final String expectedSha256;
  final String actualSha256;
}

class OutgoingTransfer {
  const OutgoingTransfer({
    required this.peerId,
    required this.fileName,
    required this.bytesSent,
    required this.totalBytes,
    required this.speedMBps,
    this.isPaused = false,
    this.usbSpeedMBps = 0.0,
    this.wifiSpeedMBps = 0.0,
  });

  final String peerId;
  final String fileName;
  final int bytesSent;
  final int totalBytes;
  final double speedMBps;
  final bool isPaused;
  final double usbSpeedMBps;
  final double wifiSpeedMBps;

  double get progress =>
      totalBytes > 0 ? (bytesSent / totalBytes).clamp(0.0, 1.0) : 0.0;
}

sealed class IncomingState {
  const IncomingState();
}

class IncomingHidden extends IncomingState {
  const IncomingHidden();
}

class IncomingReceiving extends IncomingState {
  const IncomingReceiving({
    required this.fileName,
    required this.bytesReceived,
    required this.totalBytes,
    required this.speedMBps,
    this.isPaused = false,
    this.hasWifi = true,
    this.hasUsb = false,
    this.usbSpeedMBps = 0.0,
    this.wifiSpeedMBps = 0.0,
  });

  final String fileName;
  final int bytesReceived;
  final int totalBytes;
  final double speedMBps;
  final bool isPaused;
  final bool hasWifi;
  final bool hasUsb;
  final double usbSpeedMBps;
  final double wifiSpeedMBps;

  double get progress =>
      totalBytes > 0 ? (bytesReceived / totalBytes).clamp(0.0, 1.0) : 0.0;
}

class IncomingCompleted extends IncomingState {
  const IncomingCompleted({
    required this.fileName,
    required this.totalBytes,
    required this.filePath,
  });

  final String fileName;
  final int totalBytes;
  final String filePath;
}

class IncomingFailed extends IncomingState {
  const IncomingFailed({
    required this.fileName,
    required this.error,
  });

  final String fileName;
  final String error;
}

class IncomingCancelled extends IncomingState {
  const IncomingCancelled({required this.fileName});

  final String fileName;
}
