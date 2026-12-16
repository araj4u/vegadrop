package com.swiftdrop.app.model

import android.net.Uri

enum class TransportType(val badgeLabel: String) {
    DUAL("USB + Wi-Fi"),
    USB_ADB("USB Cable"),
    WIFI_MDNS("Wi-Fi")
}

enum class TransportPreference(val label: String) {
    DUAL("Fusion"),
    USB_ONLY("USB"),
    WIFI_ONLY("Wi-Fi")
}

data class PeerDevice(
    val id: String,
    val name: String,
    val platform: String,
    val host: String,
    val port: Int,
    val transport: TransportType,
    val tlsEnabled: Boolean = false,
    val tlsPort: Int = 0,
    val allowLegacy: Boolean = false,
    val isReceiveMode: Boolean = false
) {
    fun effectivePort(useTls: Boolean): Int =
        if (useTls && tlsPort > 0) tlsPort else port
}

data class OutgoingTransfer(
    val peerId: String,
    val fileName: String,
    val bytesSent: Long,
    val totalBytes: Long,
    val speedMBps: Double,
    val isPaused: Boolean = false,
    val usbSpeedMBps: Double = 0.0,
    val wifiSpeedMBps: Double = 0.0
) {
    val progress: Float
        get() = if (totalBytes > 0L) (bytesSent.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

sealed class IncomingState {
    data object Hidden : IncomingState()
    data class Receiving(
        val fileName: String,
        val bytesReceived: Long,
        val totalBytes: Long,
        val speedMBps: Double,
        val isPaused: Boolean = false,
        val hasWifi: Boolean = true,
        val hasUsb: Boolean = false,
        val usbSpeedMBps: Double = 0.0,
        val wifiSpeedMBps: Double = 0.0
    ) : IncomingState() {
        val progress: Float
            get() = if (totalBytes > 0L) (bytesReceived.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class Completed(
        val fileName: String,
        val totalBytes: Long,
        val uri: Uri?,
        val mimeType: String
    ) : IncomingState()
    data class Failed(
        val fileName: String,
        val error: String
    ) : IncomingState()
    data class Cancelled(
        val fileName: String
    ) : IncomingState()
}

data class TransferHistoryItem(
    val fileName: String,
    val sizeBytes: Long,
    val isOutgoing: Boolean,
    val peerName: String,
    val timestampMillis: Long,
    val uriString: String? = null,
    val mimeType: String = "*/*",
    val durationMs: Long? = null,
    val speedMBps: Double? = null,
    val details: String? = null
)

data class InstalledAppItem(
    val name: String,
    val packageName: String,
    val apkPath: String,
    val sizeBytes: Long,
    val icon: android.graphics.drawable.Drawable? = null
)
