package com.swiftdrop.app.server

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.webkit.MimeTypeMap
import com.swiftdrop.app.crypto.DeviceIdentityManager
import com.swiftdrop.app.crypto.ParsedHttpRequest
import com.swiftdrop.app.crypto.PeerTrustKind
import com.swiftdrop.app.crypto.TlsChannel
import com.swiftdrop.app.model.IncomingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * High-speed NIO HTTP streaming server using ServerSocketChannel,
 * 4 MB SO_RCVBUF (set before bind()), off-heap Direct ByteBuffers,
 * pipelined disk writes, and Os.posix_fallocate() file pre-allocation.
 */
class HttpTransferServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val deviceId: String,
    private val deviceNameProvider: () -> String,
    private val isReceiveModeProvider: () -> Boolean = { false },
    private val identityManager: DeviceIdentityManager? = null,
    private val onRemoteCancel: (() -> Unit)? = null,
    private val onRemotePause: ((Boolean) -> Unit)? = null,
    private val onRemoteRoleChanged: ((Boolean) -> Unit)? = null,
    private val onRemoteClipboard: ((String) -> Unit)? = null,
    private val isUsbRemoteIp: (String) -> Boolean = { false }
) {
    companion object {
        const val ADB_PORT = 53317
        const val ADB_TLS_PORT = 53327
        const val PROTOCOL_VERSION = 2
        private const val BUFFER_SIZE = 1048576 // 1 MB off-heap direct buffer
        private const val SOCKET_BUFFER_SIZE = 4 * 1024 * 1024 // 4 MB TCP receive window
    }

    data class PendingPairing(
        val deviceId: String,
        val deviceName: String,
        val peerCertSha256: String,
        val sasCode: String
    )

    data class PendingTransferOffer(
        val transferId: String,
        val peerDeviceId: String,
        val peerDeviceName: String,
        val peerCertSha256: String,
        val fileCount: Int,
        val totalBytes: Long,
        val primaryFileName: String
    )

    private data class AcceptedOffer(
        val peerFp: String,
        val totalBytes: Long,
        val fileNames: Set<String>
    )

    private data class TransferBinding(
        val peerFp: String?,
        val fileName: String,
        val totalSize: Long
    )

    private interface ByteSource {
        fun readInto(dst: ByteBuffer): Int
        fun sendHttpResponse(code: Int, statusText: String, contentType: String, body: ByteArray)
    }

    private class PlainByteSource(
        private val ch: SocketChannel,
        private val sendFn: (SocketChannel, Int, String, String, ByteArray) -> Unit
    ) : ByteSource {
        override fun readInto(dst: ByteBuffer): Int = ch.read(dst)
        override fun sendHttpResponse(code: Int, statusText: String, contentType: String, body: ByteArray) {
            sendFn(ch, code, statusText, contentType, body)
        }
    }

    private class TlsByteSource(
        private val tls: TlsChannel
    ) : ByteSource {
        override fun readInto(dst: ByteBuffer): Int = tls.readDecrypted(dst)
        override fun sendHttpResponse(code: Int, statusText: String, contentType: String, body: ByteArray) {
            tls.sendResponse(code, statusText, contentType, body, keepAlive = true)
        }
    }

    private val _incomingState = MutableStateFlow<IncomingState>(IncomingState.Hidden)
    val incomingState: StateFlow<IncomingState> = _incomingState.asStateFlow()

    @Volatile
    var perfTuningEnabled: Boolean = true

    @Volatile
    var bufferSizeMb: Int = 2

    @Volatile
    var tlsEnabled: Boolean = true

    @Volatile
    var allowUnencryptedLegacy: Boolean = false

    @Volatile
    var autoAcceptAll: Boolean = false

    private val _pendingPairing = MutableStateFlow<PendingPairing?>(null)
    val pendingPairing: StateFlow<PendingPairing?> = _pendingPairing.asStateFlow()

    private val _pendingTransferOffer = MutableStateFlow<PendingTransferOffer?>(null)
    val pendingTransferOffer: StateFlow<PendingTransferOffer?> = _pendingTransferOffer.asStateFlow()

    private val pairingWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val localPairingDecisions = ConcurrentHashMap<String, Boolean>()
    private val transferOfferWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val acceptedOffers = ConcurrentHashMap<String, AcceptedOffer>()
    private val transferBindings = ConcurrentHashMap<String, TransferBinding>()
    private val rateLimiter = IpRateLimiter()

    private val executor = Executors.newCachedThreadPool()
    private var adbServerChannel: ServerSocketChannel? = null
    private var wifiServerChannel: ServerSocketChannel? = null
    private var adbTlsServerChannel: ServerSocketChannel? = null
    private var wifiTlsServerChannel: ServerSocketChannel? = null
    private val acceptJobs = mutableListOf<Job>()

    private val activeIncomingChannels = ConcurrentHashMap.newKeySet<SocketChannel>()

    @Volatile
    private var incomingCancelled = false

    @Volatile
    private var incomingPaused = false

    @Volatile
    private var activeRemoteHost: String? = null

    @Volatile
    private var activeRemoteControlPort: Int = 0

    @Volatile
    private var activeRemotePeerFp: String? = null

    private data class StripedSession(
        val uri: Uri?,
        val pfd: ParcelFileDescriptor?,
        val fos: FileOutputStream,
        val channel: FileChannel,
        val totalSize: Long,
        val fileName: String,
        val mimeType: String,
        val startNs: Long = System.nanoTime(),
        val bytesReceived: AtomicLong = AtomicLong(0L),
        val usbBytesReceived: AtomicLong = AtomicLong(0L),
        val wifiBytesReceived: AtomicLong = AtomicLong(0L),
        val lastEmitMs: AtomicLong = AtomicLong(0L),
        @Volatile var lastSampleNs: Long = System.nanoTime(),
        @Volatile var lastSampleTotal: Long = 0L,
        @Volatile var lastSampleUsb: Long = 0L,
        @Volatile var lastSampleWifi: Long = 0L,
        @Volatile var smoothSpeed: Double = 0.0,
        @Volatile var smoothUsbSpeed: Double = 0.0,
        @Volatile var smoothWifiSpeed: Double = 0.0,
        val activeStreams: AtomicInteger = AtomicInteger(0),
        val finalized: AtomicBoolean = AtomicBoolean(false),
        @Volatile var hasWifi: Boolean = false,
        @Volatile var hasUsb: Boolean = false
    )

    private val stripedSessions = ConcurrentHashMap<String, StripedSession>()
    private val cancelledTransferIds = ConcurrentHashMap.newKeySet<String>()

    var wifiPort: Int = 0
        private set

    var tlsWifiPort: Int = 0
        private set

    fun start(): Int {
        stop()
        val bindAddr = InetAddress.getByName("0.0.0.0")

        try {
            adbServerChannel = ServerSocketChannel.open().apply {
                setOption(StandardSocketOptions.SO_REUSEADDR, true)
                setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
                bind(InetSocketAddress(bindAddr, ADB_PORT), 32)
            }
            acceptJobs += scope.launch(Dispatchers.IO) { acceptLoop(adbServerChannel!!, isAdb = true) }
        } catch (_: Exception) {
            // Port 53317 busy
        }

        wifiServerChannel = ServerSocketChannel.open().apply {
            setOption(StandardSocketOptions.SO_REUSEADDR, true)
            setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
            bind(InetSocketAddress(bindAddr, 0), 32)
        }
        wifiPort = (wifiServerChannel!!.localAddress as InetSocketAddress).port
        acceptJobs += scope.launch(Dispatchers.IO) { acceptLoop(wifiServerChannel!!, isAdb = false) }

        val idMgr = identityManager
        if (idMgr != null) {
            runCatching { idMgr.getOrCreateIdentity() }
            try {
                adbTlsServerChannel = ServerSocketChannel.open().apply {
                    setOption(StandardSocketOptions.SO_REUSEADDR, true)
                    setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
                    bind(InetSocketAddress(InetAddress.getLoopbackAddress(), ADB_TLS_PORT), 32)
                }
                acceptJobs += scope.launch(Dispatchers.IO) { acceptTlsLoop(adbTlsServerChannel!!, isAdb = true) }
            } catch (_: Exception) {
                // Port 53327 busy
            }
            try {
                wifiTlsServerChannel = ServerSocketChannel.open().apply {
                    setOption(StandardSocketOptions.SO_REUSEADDR, true)
                    setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
                    bind(InetSocketAddress(bindAddr, 0), 32)
                }
                tlsWifiPort = (wifiTlsServerChannel!!.localAddress as InetSocketAddress).port
                acceptJobs += scope.launch(Dispatchers.IO) { acceptTlsLoop(wifiTlsServerChannel!!, isAdb = false) }
            } catch (_: Exception) {
                tlsWifiPort = 0
            }
        }
        return wifiPort
    }

    fun confirmPairing(peerCertSha256: String, accept: Boolean) {
        val norm = peerCertSha256.lowercase()
        localPairingDecisions[norm] = accept
        pairingWaiters.remove(norm)?.complete(accept)
        if (_pendingPairing.value?.peerCertSha256.equals(norm, ignoreCase = true)) {
            _pendingPairing.value = null
        }
    }

    fun respondTransferOffer(transferId: String, accept: Boolean, alwaysAutoAccept: Boolean = false) {
        val current = _pendingTransferOffer.value
        if (accept && alwaysAutoAccept && current != null && current.transferId == transferId) {
            identityManager?.setAutoAccept(current.peerDeviceId, true)
        }
        transferOfferWaiters.remove(transferId)?.complete(accept)
        if (current?.transferId == transferId) {
            _pendingTransferOffer.value = null
        }
    }

    fun dismissIncoming() {
        _incomingState.value = IncomingState.Hidden
    }

    fun togglePauseIncoming() {
        setIncomingPaused(!incomingPaused, notifyRemote = true)
    }

    fun setIncomingPaused(value: Boolean, notifyRemote: Boolean = false) {
        incomingPaused = value
        if (!incomingPaused) {
            val nowNs = System.nanoTime()
            stripedSessions.values.forEach { s ->
                s.lastSampleNs = nowNs
                s.lastSampleTotal = s.bytesReceived.get()
                s.lastSampleUsb = s.usbBytesReceived.get()
                s.lastSampleWifi = s.wifiBytesReceived.get()
            }
        }
        val host = activeRemoteHost
        val port = activeRemoteControlPort
        val peerFp = activeRemotePeerFp
        if (notifyRemote && !host.isNullOrBlank() && port > 0) {
            val pFlag = if (incomingPaused) 1 else 0
            Thread {
                sendRemoteControl(host, port, peerFp, "/pause?paused=$pFlag")
            }.start()
        }
        val cur = _incomingState.value
        if (cur is IncomingState.Receiving) {
            _incomingState.value = cur.copy(
                speedMBps = if (incomingPaused) 0.0 else cur.speedMBps,
                isPaused = incomingPaused,
                usbSpeedMBps = if (incomingPaused) 0.0 else cur.usbSpeedMBps,
                wifiSpeedMBps = if (incomingPaused) 0.0 else cur.wifiSpeedMBps
            )
        }
    }

    fun cancelIncoming() {
        val name = when (val cur = _incomingState.value) {
            is IncomingState.Receiving -> cur.fileName
            else -> "File"
        }
        incomingCancelled = true
        incomingPaused = false
        cancelledTransferIds.addAll(stripedSessions.keys)
        val host = activeRemoteHost
        val port = activeRemoteControlPort
        val peerFp = activeRemotePeerFp
        if (!host.isNullOrBlank() && port > 0) {
            Thread {
                sendRemoteControl(host, port, peerFp, "/cancel")
            }.start()
        }
        activeIncomingChannels.forEach { runCatching { it.close() } }
        activeIncomingChannels.clear()
        stripedSessions.values.forEach { session ->
            runCatching { session.channel.close() }
            runCatching { session.fos.close() }
            runCatching { session.pfd?.close() }
            if (session.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { context.contentResolver.delete(session.uri, null, null) }
            }
        }
        stripedSessions.clear()
        _incomingState.value = IncomingState.Cancelled(name)
    }

    private fun sendRemoteControl(host: String, port: Int, peerFp: String?, path: String) {
        val idMgr = identityManager
        if (tlsEnabled && idMgr != null && !peerFp.isNullOrBlank()) {
            runCatching {
                val id = idMgr.getOrCreateIdentity()
                SocketChannel.open().use { ch ->
                    ch.socket().soTimeout = 1500
                    ch.connect(InetSocketAddress(host, port))
                    TlsChannel.handshake(ch, id, isServer = false, expectedPeerFp = peerFp).use { tls ->
                        val req = ("POST $path HTTP/1.1\r\nHost: $host:$port\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                            .toByteArray(StandardCharsets.US_ASCII)
                        tls.writeEncryptedBytes(req)
                        tls.readHttpResponse()
                    }
                }
            }
        } else if (!tlsEnabled || allowUnencryptedLegacy) {
            runCatching {
                val conn = (java.net.URL("http://$host:$port$path").openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 600
                    readTimeout = 600
                }
                conn.responseCode
                conn.disconnect()
            }
        }
    }

    fun stop() {
        acceptJobs.forEach { it.cancel() }
        acceptJobs.clear()
        runCatching { adbServerChannel?.close() }
        runCatching { wifiServerChannel?.close() }
        runCatching { adbTlsServerChannel?.close() }
        runCatching { wifiTlsServerChannel?.close() }
        adbServerChannel = null
        wifiServerChannel = null
        adbTlsServerChannel = null
        wifiTlsServerChannel = null
        tlsWifiPort = 0
    }

    private fun acceptTlsLoop(serverChannel: ServerSocketChannel, isAdb: Boolean) {
        while (scope.isActive && serverChannel.isOpen) {
            try {
                val client = serverChannel.accept()
                executor.execute { handleTlsClient(client, isAdb) }
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun handleTlsClient(channel: SocketChannel, isAdb: Boolean) {
        val idMgr = identityManager ?: run {
            runCatching { channel.close() }
            return
        }
        val remoteIp = (runCatching { channel.remoteAddress as? InetSocketAddress }.getOrNull())
            ?.address?.hostAddress ?: ""
        if (rateLimiter.isBlocked(remoteIp)) {
            runCatching { channel.close() }
            return
        }

        channel.use { ch ->
            runCatching {
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                ch.setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
                ch.setOption(StandardSocketOptions.SO_SNDBUF, SOCKET_BUFFER_SIZE)
                ch.socket().soTimeout = 60_000
            }
            val tls = try {
                val identity = idMgr.getOrCreateIdentity()
                TlsChannel.handshake(ch, identity, isServer = true)
            } catch (e: Exception) {
                android.util.Log.w("SwiftDrop", "TLS handshake failed from $remoteIp: ${e.message}", e)
                rateLimiter.recordFailure(remoteIp)
                return
            }

            tls.use { stream ->
                val trust = idMgr.checkPeerTrust(null, stream.peerCertSha256)
                if (trust.kind == PeerTrustKind.KEY_CHANGED) {
                    rateLimiter.recordFailure(remoteIp)
                    stream.sendResponse(403, "Forbidden", "application/json", """{"error":"certificate_changed"}""".toByteArray(), keepAlive = false)
                    return
                }
                rateLimiter.recordSuccess(remoteIp)

                var keepAlive = true
                try {
                    while (keepAlive && scope.isActive) {
                    val req = stream.readHttpRequest() ?: break
                    val reqPath = req.path.substringBefore("?")
                    val connHdr = req.headers["connection"]?.lowercase() ?: ""
                    if (connHdr == "close") keepAlive = false

                    val currentTrust = idMgr.checkPeerTrust(null, stream.peerCertSha256)
                    if (currentTrust.kind == PeerTrustKind.KEY_CHANGED) {
                        rateLimiter.recordFailure(remoteIp)
                        stream.sendResponse(403, "Forbidden", "application/json", """{"error":"certificate_changed"}""".toByteArray(), keepAlive = false)
                        break
                    }

                    val isPairEndpoint = reqPath.startsWith("/pair/")
                    if (currentTrust.kind == PeerTrustKind.UNPAIRED && !isPairEndpoint) {
                        rateLimiter.recordFailure(remoteIp)
                        stream.sendResponse(403, "Forbidden", "application/json", """{"error":"unpaired_certificate"}""".toByteArray(), keepAlive = false)
                        break
                    }

                    when {
                        req.method == "POST" && reqPath == "/pair/start" -> {
                            val contentLen = req.headers["content-length"]?.toIntOrNull()?.coerceIn(0, 16384) ?: 0
                            val bodyBytes = readFixedBodyFromTls(stream, req.leftover, contentLen)
                            val bodyJson = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull() ?: JSONObject()
                            val peerId = bodyJson.optString("deviceId", "")
                            val peerName = bodyJson.optString("deviceName", "Device")
                            if (peerId.isBlank()) {
                                stream.sendResponse(400, "Bad Request", "application/json", """{"error":"missing_device_id"}""".toByteArray(), keepAlive)
                                continue
                            }
                            val idTrust = idMgr.checkPeerTrust(peerId, stream.peerCertSha256)
                            if (idTrust.kind == PeerTrustKind.KEY_CHANGED) {
                                rateLimiter.recordFailure(remoteIp)
                                stream.sendResponse(409, "Conflict", "application/json", """{"error":"certificate_changed"}""".toByteArray(), keepAlive = false)
                                break
                            }
                            val myFp = idMgr.getOrCreateIdentity().certSha256
                            val sas = DeviceIdentityManager.computeSasCode(myFp, stream.peerCertSha256)
                            localPairingDecisions.remove(stream.peerCertSha256)
                            _pendingPairing.value = PendingPairing(peerId, peerName, stream.peerCertSha256, sas)
                            val resp = JSONObject().apply {
                                put("status", "pending")
                                put("sas", sas)
                                put("deviceId", deviceId)
                                put("deviceName", deviceNameProvider())
                                put("certSha256", myFp)
                            }.toString().toByteArray(StandardCharsets.UTF_8)
                            stream.sendResponse(200, "OK", "application/json", resp, keepAlive)
                        }

                        req.method == "POST" && reqPath == "/pair/confirm" -> {
                            val contentLen = req.headers["content-length"]?.toIntOrNull()?.coerceIn(0, 16384) ?: 0
                            val bodyBytes = readFixedBodyFromTls(stream, req.leftover, contentLen)
                            val bodyJson = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull() ?: JSONObject()
                            val peerId = bodyJson.optString("deviceId", "")
                            val peerName = bodyJson.optString("deviceName", "Device")
                            val accepted = localPairingDecisions[stream.peerCertSha256] ?: run {
                                val deferred = pairingWaiters.computeIfAbsent(stream.peerCertSha256) { CompletableDeferred() }
                                val waitStart = System.currentTimeMillis()
                                var res: Boolean? = null
                                while (System.currentTimeMillis() - waitStart < 60_000L && !deferred.isCompleted) {
                                    Thread.sleep(100)
                                }
                                if (deferred.isCompleted) {
                                    res = runCatching { deferred.getCompleted() }.getOrNull()
                                }
                                pairingWaiters.remove(stream.peerCertSha256)
                                res == true
                            }
                            if (accepted && peerId.isNotBlank() && idMgr.pairPeer(peerId, peerName, stream.peerCertSha256)) {
                                stream.sendResponse(200, "OK", "application/json", """{"status":"paired"}""".toByteArray(), keepAlive)
                            } else {
                                _pendingPairing.value = null
                                stream.sendResponse(403, "Forbidden", "application/json", """{"status":"declined"}""".toByteArray(), keepAlive)
                            }
                        }

                        req.method == "GET" && reqPath == "/pair/status" -> {
                            val paired = currentTrust.kind == PeerTrustKind.TRUSTED
                            stream.sendResponse(200, "OK", "application/json", """{"paired":$paired}""".toByteArray(), keepAlive)
                        }

                        req.method == "POST" && reqPath == "/transfer/offer" -> {
                            val peer = currentTrust.peer!!
                            val contentLen = req.headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
                            val bodyBytes = readFixedBodyFromTls(stream, req.leftover, contentLen)
                            val obj = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
                            val transferId = obj?.optString("transferId", "") ?: ""
                            val totalBytes = obj?.optLong("totalBytes", -1L) ?: -1L
                            val fileCount = obj?.optInt("fileCount", 1) ?: 1
                            val filesArr = obj?.optJSONArray("files")
                            val sanitizedNames = mutableSetOf<String>()
                            var primaryName = ""
                            if (filesArr != null) {
                                for (i in 0 until filesArr.length()) {
                                    val fObj = filesArr.optJSONObject(i) ?: continue
                                    val clean = UploadHardening.sanitizeFileName(fObj.optString("name", ""))
                                    if (clean == null) {
                                        stream.sendResponse(400, "Bad Request", "application/json", """{"accepted":false,"error":"invalid_filename"}""".toByteArray(), keepAlive)
                                        continue
                                    }
                                    if (primaryName.isEmpty()) primaryName = clean
                                    sanitizedNames.add(clean)
                                }
                            } else {
                                val topName = obj?.optString("name", "") ?: ""
                                if (topName.isNotBlank()) {
                                    val clean = UploadHardening.sanitizeFileName(topName)
                                    if (clean != null) {
                                        primaryName = clean
                                        sanitizedNames.add(clean)
                                    }
                                }
                            }
                            if (transferId.isBlank() || totalBytes < 0L || sanitizedNames.isEmpty()) {
                                stream.sendResponse(400, "Bad Request", "application/json", """{"accepted":false,"error":"invalid_offer"}""".toByteArray(), keepAlive)
                                continue
                            }
                            if (!UploadHardening.hasEnoughDiskSpace(context, totalBytes)) {
                                stream.sendResponse(507, "Insufficient Storage", "application/json", """{"accepted":false,"error":"insufficient_space"}""".toByteArray(), keepAlive)
                                continue
                            }
                            val approved = if (autoAcceptAll || peer.autoAccept) {
                                true
                            } else {
                                val deferred = transferOfferWaiters.computeIfAbsent(transferId) { CompletableDeferred() }
                                _pendingTransferOffer.value = PendingTransferOffer(
                                    transferId = transferId,
                                    peerDeviceId = peer.deviceId,
                                    peerDeviceName = peer.deviceName,
                                    peerCertSha256 = stream.peerCertSha256,
                                    fileCount = fileCount,
                                    totalBytes = totalBytes,
                                    primaryFileName = primaryName
                                )
                                val waitStart = System.currentTimeMillis()
                                while (System.currentTimeMillis() - waitStart < 60_000L && !deferred.isCompleted) {
                                    Thread.sleep(100)
                                }
                                val res = if (deferred.isCompleted) runCatching { deferred.getCompleted() }.getOrDefault(false) else false
                                transferOfferWaiters.remove(transferId)
                                if (_pendingTransferOffer.value?.transferId == transferId) _pendingTransferOffer.value = null
                                res
                            }
                            if (approved) {
                                incomingPaused = false
                                acceptedOffers[transferId] = AcceptedOffer(stream.peerCertSha256, totalBytes, sanitizedNames)
                                stream.sendResponse(200, "OK", "application/json", """{"accepted":true}""".toByteArray(), keepAlive)
                            } else {
                                stream.sendResponse(403, "Forbidden", "application/json", """{"accepted":false}""".toByteArray(), keepAlive)
                            }
                        }

                        req.method == "POST" && reqPath == "/role" -> {
                            val isReceive = req.rawQuery.contains("mode=receive")
                            if (req.rawQuery.contains("mode=receive") || req.rawQuery.contains("mode=send")) {
                                onRemoteRoleChanged?.invoke(isReceive)
                            }
                            stream.sendResponse(200, "OK", "application/json", """{"status":"ok"}""".toByteArray(), keepAlive)
                        }

                        req.method == "POST" && reqPath == "/clipboard" -> {
                            val contentLen = req.headers["content-length"]?.toIntOrNull() ?: 0
                            if (contentLen <= 0 || contentLen > 1048576) {
                                stream.sendResponse(400, "Bad Request", "text/plain", "Invalid clipboard size".toByteArray(), keepAlive)
                            } else {
                                val bytes = readFixedBodyFromTls(stream, req.leftover, contentLen)
                                val text = String(bytes, StandardCharsets.UTF_8)
                                if (text.isNotEmpty()) {
                                    onRemoteClipboard?.invoke(text)
                                }
                                stream.sendResponse(200, "OK", "application/json", """{"status":"ok"}""".toByteArray(), keepAlive)
                            }
                        }

                        req.method == "POST" && reqPath == "/pause" -> {
                            val paused = req.rawQuery.contains("paused=1") || req.rawQuery.contains("paused=true")
                            onRemotePause?.invoke(paused)
                            setIncomingPaused(paused, notifyRemote = false)
                            stream.sendResponse(200, "OK", "application/json", """{"status":"ok","paused":$paused}""".toByteArray(), keepAlive)
                        }

                        req.method == "POST" && reqPath == "/cancel" -> {
                            onRemoteCancel?.invoke()
                            if (_incomingState.value is IncomingState.Receiving) {
                                cancelIncoming()
                            }
                            stream.sendResponse(200, "OK", "application/json", """{"status":"cancelled"}""".toByteArray(), keepAlive)
                        }

                        req.method == "POST" && reqPath == "/nettest" -> {
                            val usePerf = perfTuningEnabled
                            if (usePerf) com.swiftdrop.app.service.PerfTransferService.acquire(context, "Encrypted Network Test")
                            try {
                                val contentLength = req.headers["content-length"]?.toLongOrNull() ?: 0L
                                val buf = ByteBuffer.allocateDirect(BUFFER_SIZE)
                                val startNs = System.nanoTime()
                                var received = req.leftover.size.toLong()
                                while (received < contentLength) {
                                    buf.clear()
                                    val remaining = contentLength - received
                                    if (remaining < buf.capacity()) buf.limit(remaining.toInt())
                                    val n = stream.readDecrypted(buf)
                                    if (n <= 0) break
                                    received += n
                                }
                                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                                stream.sendResponse(200, "OK", "application/json", """{"bytes":$received,"ms":$elapsedMs}""".toByteArray(), keepAlive)
                            } finally {
                                if (usePerf) com.swiftdrop.app.service.PerfTransferService.release(context)
                            }
                        }

                        req.method == "POST" && reqPath == "/upload" -> {
                            activeIncomingChannels.add(ch)
                            incomingCancelled = false
                            val ctrlPort = req.headers["x-control-port"]?.toIntOrNull() ?: 0
                            activeRemotePeerFp = stream.peerCertSha256
                            if (isAdb) {
                                activeRemoteHost = "127.0.0.1"
                                activeRemoteControlPort = 53328
                            } else {
                                if (remoteIp.isNotBlank()) activeRemoteHost = remoteIp
                                if (ctrlPort > 0) activeRemoteControlPort = ctrlPort
                            }
                            val effectiveUsb = isAdb || isUsbRemoteIp(remoteIp)
                            val usePerf = perfTuningEnabled
                            if (usePerf) com.swiftdrop.app.service.PerfTransferService.acquire(context, "Receiving encrypted files")
                            try {
                                handleUpload(
                                    source = TlsByteSource(stream),
                                    headers = req.headers,
                                    leftover = req.leftover,
                                    isUsb = effectiveUsb,
                                    peerFp = stream.peerCertSha256,
                                    remoteIp = remoteIp
                                )
                            } finally {
                                activeIncomingChannels.remove(ch)
                                if (usePerf) com.swiftdrop.app.service.PerfTransferService.release(context)
                            }
                        }

                        else -> {
                            stream.sendResponse(404, "Not Found", "text/plain", "Not Found".toByteArray(), keepAlive)
                        }
                    }
                }
                } catch (_: Exception) {
                    // Connection closed or aborted cleanly
                }
            }
        }
    }

    private fun readFixedBodyFromTls(tls: TlsChannel, leftover: ByteArray, contentLength: Int): ByteArray {
        if (contentLength <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(contentLength)
        val takeLeft = minOf(leftover.size, contentLength)
        if (takeLeft > 0) out.write(leftover, 0, takeLeft)
        val rem = contentLength - out.size()
        if (rem > 0) out.write(tls.readExactBytes(rem))
        return out.toByteArray()
    }

    private fun acceptLoop(serverChannel: ServerSocketChannel, isAdb: Boolean) {
        while (scope.isActive && serverChannel.isOpen) {
            try {
                val client = serverChannel.accept()
                executor.execute { handleClient(client, isAdb) }
            } catch (_: Exception) {
                break
            }
        }
    }

    private data class ParsedRequest(
        val method: String,
        val path: String,
        val rawQuery: String,
        val headers: Map<String, String>,
        val leftover: ByteArray
    )

    private fun handleClient(channel: SocketChannel, isAdb: Boolean) {
        channel.use { ch ->
            runCatching {
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                ch.setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
                ch.socket().soTimeout = 60_000
            }

            val req = readHttpRequest(ch) ?: return
            val reqPath = req.path.substringBefore("?")
            when {
                req.method == "GET" && reqPath == "/info" -> {
                    val json = JSONObject().apply {
                        put("id", deviceId)
                        put("name", deviceNameProvider())
                        put("platform", "android")
                        put("protocolVersion", PROTOCOL_VERSION)
                        put("tlsEnabled", tlsEnabled)
                        put("tlsPort", tlsWifiPort)
                        put("adbTlsPort", ADB_TLS_PORT)
                        put("allowLegacy", allowUnencryptedLegacy)
                        put("isReceive", isReceiveModeProvider())
                    }.toString()
                    sendResponse(ch, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
                }

                tlsEnabled && !allowUnencryptedLegacy -> {
                    val remoteIp = (runCatching { ch.remoteAddress as? InetSocketAddress }.getOrNull())
                        ?.address?.hostAddress ?: ""
                    rateLimiter.recordFailure(remoteIp)
                    sendResponse(
                        ch,
                        426,
                        "Upgrade Required",
                        "application/json",
                        """{"error":"tls_required"}""".toByteArray(StandardCharsets.UTF_8)
                    )
                    return
                }

                req.method == "POST" && reqPath == "/role" -> {
                    val isReceive = req.rawQuery.contains("mode=receive")
                    if (req.rawQuery.contains("mode=receive") || req.rawQuery.contains("mode=send")) {
                        onRemoteRoleChanged?.invoke(isReceive)
                    }
                    sendResponse(ch, 200, "OK", "application/json", """{"status":"ok"}""".toByteArray())
                }

                req.method == "POST" && reqPath == "/pause" -> {
                    val paused = req.rawQuery.contains("paused=1") || req.rawQuery.contains("paused=true")
                    onRemotePause?.invoke(paused)
                    if (_incomingState.value is IncomingState.Receiving) {
                        setIncomingPaused(paused, notifyRemote = false)
                    }
                    sendResponse(ch, 200, "OK", "application/json", """{"status":"ok","paused":$paused}""".toByteArray())
                }

                req.method == "POST" && reqPath == "/cancel" -> {
                    onRemoteCancel?.invoke()
                    if (_incomingState.value is IncomingState.Receiving) {
                        cancelIncoming()
                    }
                    sendResponse(ch, 200, "OK", "application/json", """{"status":"cancelled"}""".toByteArray())
                }

                req.method == "POST" && reqPath == "/nettest" -> {
                    val usePerf = perfTuningEnabled
                    if (usePerf) com.swiftdrop.app.service.PerfTransferService.acquire(context, "Network speed test")
                    try {
                        val contentLength = req.headers["content-length"]?.toLongOrNull() ?: 0L
                        val buf = ByteBuffer.allocateDirect(BUFFER_SIZE)
                        val startNs = System.nanoTime()
                        var received = req.leftover.size.toLong()
                        while (received < contentLength) {
                            buf.clear()
                            val remaining = contentLength - received
                            if (remaining < buf.capacity()) {
                                buf.limit(remaining.toInt())
                            }
                            val n = ch.read(buf)
                            if (n <= 0) break
                            received += n
                        }
                        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                        sendResponse(
                            ch,
                            200,
                            "OK",
                            "application/json",
                            """{"bytes":$received,"ms":$elapsedMs}""".toByteArray()
                        )
                    } finally {
                        if (usePerf) com.swiftdrop.app.service.PerfTransferService.release(context)
                    }
                }

                req.method == "POST" && reqPath == "/upload" -> {
                    activeIncomingChannels.add(ch)
                    incomingCancelled = false
                    incomingPaused = false
                    val remoteIp = (runCatching { ch.remoteAddress as? InetSocketAddress }.getOrNull())
                        ?.address?.hostAddress ?: ""
                    val ctrlPort = req.headers["x-control-port"]?.toIntOrNull() ?: 0
                    if (isAdb) {
                        activeRemoteHost = "127.0.0.1"
                        activeRemoteControlPort = 53318
                    } else {
                        if (remoteIp.isNotBlank()) activeRemoteHost = remoteIp
                        if (ctrlPort > 0) activeRemoteControlPort = ctrlPort
                    }
                    val effectiveUsb = isAdb || isUsbRemoteIp(remoteIp)
                    val usePerf = perfTuningEnabled
                    if (usePerf) com.swiftdrop.app.service.PerfTransferService.acquire(context, "Receiving files")
                    try {
                        handleUpload(
                            source = PlainByteSource(ch, ::sendResponse),
                            headers = req.headers,
                            leftover = req.leftover,
                            isUsb = effectiveUsb,
                            peerFp = null,
                            remoteIp = remoteIp
                        )
                    } finally {
                        activeIncomingChannels.remove(ch)
                        if (usePerf) com.swiftdrop.app.service.PerfTransferService.release(context)
                    }
                }

                else -> {
                    sendResponse(ch, 404, "Not Found", "text/plain", "Not Found".toByteArray())
                }
            }
        }
    }

    private fun readHttpRequest(channel: SocketChannel): ParsedRequest? {
        val buf = ByteBuffer.allocate(8192)
        val raw = ByteArrayOutputStream()
        while (raw.size() < 32768) {
            buf.clear()
            val n = channel.read(buf)
            if (n <= 0) break
            raw.write(buf.array(), 0, n)
            val arr = raw.toByteArray()
            val headerEnd = findHeaderEnd(arr)
            if (headerEnd >= 0) {
                val headerText = String(arr, 0, headerEnd, StandardCharsets.UTF_8)
                val leftover = if (headerEnd + 4 < arr.size) {
                    arr.copyOfRange(headerEnd + 4, arr.size)
                } else {
                    ByteArray(0)
                }
                val lines = headerText.split("\r\n")
                val requestParts = lines.firstOrNull()?.split(" ") ?: return null
                if (requestParts.size < 2) return null
                val method = requestParts[0].uppercase()
                val fullPath = requestParts[1]
                val path = fullPath.substringBefore("?")
                val rawQuery = fullPath.substringAfter("?", "")
                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                }
                return ParsedRequest(method, path, rawQuery, headers, leftover)
            }
        }
        return null
    }

    private fun findHeaderEnd(data: ByteArray): Int {
        for (i in 0..data.size - 4) {
            if (data[i] == 13.toByte() &&
                data[i + 1] == 10.toByte() &&
                data[i + 2] == 13.toByte() &&
                data[i + 3] == 10.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun handleUpload(
        source: ByteSource,
        headers: Map<String, String>,
        leftover: ByteArray,
        isUsb: Boolean,
        peerFp: String?,
        remoteIp: String
    ) {
        val rawName = headers["x-file-name"]
        val decodedName = UploadHardening.sanitizeFileName(rawName)
        if (decodedName == null) {
            rateLimiter.recordFailure(remoteIp)
            runCatching { source.sendHttpResponse(400, "Bad Request", "text/plain", "Invalid X-File-Name".toByteArray()) }
            return
        }

        val declaredSize = headers["x-file-size"]?.toLongOrNull()
            ?: headers["content-length"]?.toLongOrNull()
            ?: -1L
        val contentLength = headers["content-length"]?.toLongOrNull() ?: declaredSize
        if (declaredSize < 0L || contentLength < 0L || declaredSize != contentLength) {
            rateLimiter.recordFailure(remoteIp)
            runCatching { source.sendHttpResponse(400, "Bad Request", "text/plain", "Invalid size headers".toByteArray()) }
            return
        }
        val mimeType = guessMimeType(decodedName)

        val transferId = headers["x-transfer-id"]
        val chunkOffset = headers["x-chunk-offset"]?.toLongOrNull()
        val totalSize = headers["x-total-size"]?.toLongOrNull() ?: declaredSize

        if (!transferId.isNullOrBlank()) {
            if (!UploadHardening.validateChunkBounds(chunkOffset ?: 0L, contentLength, totalSize)) {
                rateLimiter.recordFailure(remoteIp)
                runCatching { source.sendHttpResponse(400, "Bad Request", "text/plain", "Invalid chunk bounds".toByteArray()) }
                return
            }
            if (peerFp != null && !allowUnencryptedLegacy) {
                val offer = acceptedOffers[transferId]
                if (offer == null || offer.peerFp != peerFp ||
                    (decodedName !in offer.fileNames && offer.totalBytes < totalSize)
                ) {
                    rateLimiter.recordFailure(remoteIp)
                    runCatching { source.sendHttpResponse(403, "Forbidden", "text/plain", "Transfer not accepted".toByteArray()) }
                    return
                }
            }
            val existingBinding = transferBindings.putIfAbsent(
                transferId,
                TransferBinding(peerFp, decodedName, totalSize)
            )
            if (existingBinding != null && (existingBinding.peerFp != peerFp ||
                    existingBinding.fileName != decodedName ||
                    existingBinding.totalSize != totalSize)
            ) {
                rateLimiter.recordFailure(remoteIp)
                runCatching { source.sendHttpResponse(409, "Conflict", "text/plain", "Conflicting X-Transfer-Id".toByteArray()) }
                return
            }
        }

        if (!UploadHardening.hasEnoughDiskSpace(context, totalSize)) {
            runCatching { source.sendHttpResponse(507, "Insufficient Storage", "text/plain", "Insufficient disk space".toByteArray()) }
            return
        }

        if (!transferId.isNullOrBlank() && chunkOffset != null && totalSize > 0L) {
            handleStripedUpload(
                source = source,
                leftover = leftover,
                transferId = transferId,
                offset = chunkOffset,
                partLength = contentLength,
                totalSize = totalSize,
                fileName = decodedName,
                mimeType = mimeType,
                isUsb = isUsb
            )
            return
        }

        var targetUri: Uri? = null
        try {
            val dest = openDownloadChannel(decodedName, mimeType, declaredSize)
            targetUri = dest.uri
            val startNs = System.nanoTime()
            var lastEmitMs = 0L

            _incomingState.value = IncomingState.Receiving(
                fileName = decodedName,
                bytesReceived = 0L,
                totalBytes = declaredSize,
                speedMBps = 0.0,
                isPaused = false,
                hasWifi = !isUsb,
                hasUsb = isUsb
            )

            val totalRead = dest.channel.use { outChannel ->
                copyDirectPipelined(source, leftover, outChannel, contentLength) { bytes ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 160) {
                        lastEmitMs = now
                        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                        val speed = if (incomingPaused) 0.0 else (bytes / (1024.0 * 1024.0)) / elapsedSec
                        _incomingState.value = IncomingState.Receiving(decodedName, bytes, declaredSize, speed, incomingPaused, !isUsb, isUsb)
                    }
                }
            }
            runCatching { dest.fos.close() }
            runCatching { dest.pfd?.close() }

            if (incomingCancelled || (contentLength > 0 && totalRead < contentLength)) {
                if (targetUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { context.contentResolver.delete(targetUri, null, null) }
                }
                _incomingState.value = IncomingState.Cancelled(decodedName)
                runCatching { source.sendHttpResponse(499, "Cancelled", "text/plain", "Cancelled".toByteArray()) }
                return
            }

            finalizeDownload(targetUri)
            _incomingState.value = IncomingState.Completed(
                fileName = decodedName,
                totalBytes = totalRead,
                uri = targetUri,
                mimeType = mimeType
            )
            source.sendHttpResponse(200, "OK", "application/json", """{"status":"ok","bytes":$totalRead}""".toByteArray())
        } catch (e: Exception) {
            if (targetUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { context.contentResolver.delete(targetUri, null, null) }
            }
            if (incomingCancelled) {
                _incomingState.value = IncomingState.Cancelled(decodedName)
            } else {
                _incomingState.value = IncomingState.Failed(decodedName, e.message ?: "Transfer failed")
            }
            runCatching {
                source.sendHttpResponse(500, "Internal Server Error", "text/plain", (e.message ?: "Error").toByteArray())
            }
        }
    }

    private fun handleStripedUpload(
        source: ByteSource,
        leftover: ByteArray,
        transferId: String,
        offset: Long,
        partLength: Long,
        totalSize: Long,
        fileName: String,
        mimeType: String,
        isUsb: Boolean
    ) {
        if (cancelledTransferIds.contains(transferId)) {
            runCatching { source.sendHttpResponse(499, "Cancelled", "text/plain", "Cancelled".toByteArray()) }
            return
        }
        val session = stripedSessions.computeIfAbsent(transferId) {
            openStripedSession(fileName, mimeType, totalSize)
        }
        if (isUsb) session.hasUsb = true else session.hasWifi = true
        session.activeStreams.incrementAndGet()
        try {
            var remaining = partLength
            var pos = offset
            var partRead = 0L

            fun emitStripedProgress(delta: Long) {
                val totalBytes = session.bytesReceived.addAndGet(delta)
                val usbBytes = if (isUsb) session.usbBytesReceived.addAndGet(delta) else session.usbBytesReceived.get()
                val wifiBytes = if (isUsb) session.wifiBytesReceived.get() else session.wifiBytesReceived.addAndGet(delta)
                val now = System.currentTimeMillis()
                val prev = session.lastEmitMs.get()
                if (now - prev >= 120 && session.lastEmitMs.compareAndSet(prev, now)) {
                    val nowNs = System.nanoTime()
                    if (incomingPaused) {
                        session.lastSampleNs = nowNs
                        session.lastSampleTotal = totalBytes
                        session.lastSampleUsb = usbBytes
                        session.lastSampleWifi = wifiBytes
                        session.smoothSpeed = 0.0
                        session.smoothUsbSpeed = 0.0
                        session.smoothWifiSpeed = 0.0
                    } else {
                        val dtSec = ((nowNs - session.lastSampleNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                        if (dtSec >= 0.25) {
                            val dTot = (totalBytes - session.lastSampleTotal).coerceAtLeast(0L)
                            val dUsb = (usbBytes - session.lastSampleUsb).coerceAtLeast(0L)
                            val dWifi = (wifiBytes - session.lastSampleWifi).coerceAtLeast(0L)
                            val inst = (dTot / (1024.0 * 1024.0)) / dtSec
                            val instU = (dUsb / (1024.0 * 1024.0)) / dtSec
                            val instW = (dWifi / (1024.0 * 1024.0)) / dtSec
                            session.smoothSpeed = if (session.smoothSpeed <= 0.0) inst else (session.smoothSpeed * 0.70 + inst * 0.30)
                            session.smoothUsbSpeed = if (session.smoothUsbSpeed <= 0.0) instU else (session.smoothUsbSpeed * 0.70 + instU * 0.30)
                            session.smoothWifiSpeed = if (session.smoothWifiSpeed <= 0.0) instW else (session.smoothWifiSpeed * 0.70 + instW * 0.30)
                            session.lastSampleNs = nowNs
                            session.lastSampleTotal = totalBytes
                            session.lastSampleUsb = usbBytes
                            session.lastSampleWifi = wifiBytes
                        }
                    }
                    _incomingState.value = IncomingState.Receiving(
                        fileName = fileName,
                        bytesReceived = totalBytes,
                        totalBytes = totalSize,
                        speedMBps = if (incomingPaused) 0.0 else session.smoothSpeed,
                        isPaused = incomingPaused,
                        hasWifi = session.hasWifi,
                        hasUsb = session.hasUsb,
                        usbSpeedMBps = if (incomingPaused) 0.0 else session.smoothUsbSpeed,
                        wifiSpeedMBps = if (incomingPaused) 0.0 else session.smoothWifiSpeed
                    )
                }
            }

            val chunkBytes = bufferSizeMb.coerceIn(1, 4) * 1024 * 1024
            if (perfTuningEnabled) {
                data class StripedChunk(val buf: ByteBuffer, val writePos: Long)
                val pool = ArrayBlockingQueue<ByteBuffer>(3).apply {
                    repeat(3) { add(ByteBuffer.allocateDirect(chunkBytes)) }
                }
                val writeQueue = ArrayBlockingQueue<StripedChunk>(3)
                val writerError = AtomicReference<Throwable?>(null)
                val poison = StripedChunk(ByteBuffer.allocate(0), -1L)

                val writerFuture = executor.submit {
                    try {
                        while (true) {
                            val item = writeQueue.take()
                            if (item === poison) break
                            val buf = item.buf
                            var wPos = item.writePos
                            while (buf.hasRemaining()) {
                                wPos += session.channel.write(buf, wPos)
                            }
                            pool.put(buf)
                        }
                    } catch (t: Throwable) {
                        writerError.set(t)
                    }
                }

                try {
                    if (leftover.isNotEmpty()) {
                        val initLen = if (remaining < 0) leftover.size else minOf(leftover.size.toLong(), remaining).toInt()
                        val b = pool.take()
                        b.clear()
                        b.put(leftover, 0, initLen)
                        b.flip()
                        writeQueue.put(StripedChunk(b, pos))
                        pos += initLen
                        partRead += initLen
                        if (remaining > 0) remaining -= initLen
                        session.bytesReceived.addAndGet(initLen.toLong())
                    }

                    while (!incomingCancelled && (remaining < 0 || remaining > 0)) {
                        writerError.get()?.let { throw it }
                        while (incomingPaused && !incomingCancelled) {
                            Thread.sleep(50)
                        }
                        if (incomingCancelled) break
                        val directBuf = pool.take()
                        directBuf.clear()
                        if (remaining in 1 until chunkBytes) {
                            directBuf.limit(remaining.toInt())
                        }
                        while (directBuf.hasRemaining() && !incomingCancelled) {
                            val read = source.readInto(directBuf)
                            if (read == -1) break
                            if (read > 0) emitStripedProgress(read.toLong())
                        }
                        directBuf.flip()
                        val filled = directBuf.remaining()
                        if (filled == 0) {
                            pool.put(directBuf)
                            break
                        }
                        writeQueue.put(StripedChunk(directBuf, pos))
                        pos += filled
                        partRead += filled
                        if (remaining > 0) remaining -= filled
                    }
                } finally {
                    writeQueue.put(poison)
                    runCatching { writerFuture.get() }
                }
                writerError.get()?.let { throw it }
            } else {
                val directBuf = ByteBuffer.allocateDirect(chunkBytes)
                if (leftover.isNotEmpty()) {
                    val initLen = if (remaining < 0) leftover.size else minOf(leftover.size.toLong(), remaining).toInt()
                    directBuf.clear()
                    directBuf.put(leftover, 0, initLen)
                    directBuf.flip()
                    while (directBuf.hasRemaining()) {
                        pos += session.channel.write(directBuf, pos)
                    }
                    partRead += initLen
                    if (remaining > 0) remaining -= initLen
                    session.bytesReceived.addAndGet(initLen.toLong())
                }

                while (!incomingCancelled && (remaining < 0 || remaining > 0)) {
                    while (incomingPaused && !incomingCancelled) {
                        Thread.sleep(50)
                    }
                    if (incomingCancelled) break
                    directBuf.clear()
                    if (remaining in 1 until chunkBytes) {
                        directBuf.limit(remaining.toInt())
                    }
                    while (directBuf.hasRemaining() && !incomingCancelled) {
                        val read = source.readInto(directBuf)
                        if (read == -1) break
                    }
                    directBuf.flip()
                    val filled = directBuf.remaining()
                    if (filled == 0) break

                    while (directBuf.hasRemaining()) {
                        pos += session.channel.write(directBuf, pos)
                    }
                    partRead += filled
                    if (remaining > 0) remaining -= filled
                    emitStripedProgress(filled.toLong())
                }
            }

            if (incomingCancelled) {
                stripedSessions.remove(transferId)
                transferBindings.remove(transferId)
                runCatching { session.channel.close() }
                runCatching { session.fos.close() }
                runCatching { session.pfd?.close() }
                if (session.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { context.contentResolver.delete(session.uri, null, null) }
                }
                _incomingState.value = IncomingState.Cancelled(fileName)
                runCatching { source.sendHttpResponse(499, "Cancelled", "text/plain", "Cancelled".toByteArray()) }
                return
            }

            if (partLength > 0 && partRead < partLength) {
                if (partRead > 0) {
                    val afterRollback = session.bytesReceived.addAndGet(-partRead).coerceAtLeast(0L)
                    val curState = _incomingState.value
                    if (curState is IncomingState.Receiving) {
                        _incomingState.value = curState.copy(bytesReceived = afterRollback)
                    }
                }
                runCatching { source.sendHttpResponse(500, "Chunk Interrupted", "text/plain", "Retry chunk".toByteArray()) }
                return
            }

            if (session.bytesReceived.get() >= totalSize && session.finalized.compareAndSet(false, true)) {
                stripedSessions.remove(transferId)
                transferBindings.remove(transferId)
                acceptedOffers.remove(transferId)
                runCatching { session.channel.close() }
                runCatching { session.fos.close() }
                runCatching { session.pfd?.close() }
                finalizeDownload(session.uri)
                _incomingState.value = IncomingState.Completed(
                    fileName = fileName,
                    totalBytes = totalSize,
                    uri = session.uri,
                    mimeType = mimeType
                )
            }
            source.sendHttpResponse(200, "OK", "application/json", """{"status":"ok","bytes":$partRead}""".toByteArray())
        } catch (e: Exception) {
            stripedSessions.remove(transferId)
            transferBindings.remove(transferId)
            runCatching { session.channel.close() }
            runCatching { session.fos.close() }
            runCatching { session.pfd?.close() }
            if (session.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { context.contentResolver.delete(session.uri, null, null) }
            }
            if (incomingCancelled) {
                _incomingState.value = IncomingState.Cancelled(fileName)
            } else {
                _incomingState.value = IncomingState.Failed(fileName, e.message ?: "Transfer failed")
            }
            runCatching {
                source.sendHttpResponse(500, "Internal Server Error", "text/plain", (e.message ?: "Error").toByteArray())
            }
        } finally {
            session.activeStreams.decrementAndGet()
        }
    }

    private fun copyDirectPipelined(
        source: ByteSource,
        leftover: ByteArray,
        outChannel: FileChannel,
        contentLength: Long,
        onProgress: (Long) -> Unit
    ): Long {
        val poolSize = 6
        val freeBuffers = ArrayBlockingQueue<ByteBuffer>(poolSize).apply {
            repeat(poolSize) { add(ByteBuffer.allocateDirect(BUFFER_SIZE)) }
        }
        val filledQueue = ArrayBlockingQueue<ByteBuffer>(poolSize)
        val eofSentinel = ByteBuffer.allocate(0)
        val writeError = AtomicReference<Throwable?>(null)

        val writerFuture = executor.submit {
            try {
                while (true) {
                    val buf = filledQueue.take()
                    if (buf === eofSentinel) break
                    while (buf.hasRemaining()) {
                        outChannel.write(buf)
                    }
                    freeBuffers.offer(buf)
                }
            } catch (t: Throwable) {
                writeError.set(t)
            }
        }

        var totalRead = 0L
        var remaining = contentLength
        try {
            if (leftover.isNotEmpty()) {
                val initBuf = freeBuffers.take()
                val initLen = if (remaining < 0) leftover.size else minOf(leftover.size.toLong(), remaining).toInt()
                initBuf.clear()
                initBuf.put(leftover, 0, initLen)
                initBuf.flip()
                filledQueue.put(initBuf)
                totalRead += initLen
                if (remaining > 0) remaining -= initLen
                onProgress(totalRead)
            }

            while (!incomingCancelled && (remaining < 0 || remaining > 0)) {
                while (incomingPaused && !incomingCancelled) {
                    Thread.sleep(50)
                }
                if (incomingCancelled) break
                writeError.get()?.let { throw it }
                val buf = freeBuffers.take()
                buf.clear()
                if (remaining in 1 until BUFFER_SIZE) {
                    buf.limit(remaining.toInt())
                }
                while (buf.hasRemaining() && !incomingCancelled) {
                    val read = source.readInto(buf)
                    if (read == -1) break
                }
                buf.flip()
                val filled = buf.remaining()
                if (filled == 0) {
                    freeBuffers.offer(buf)
                    break
                }
                filledQueue.put(buf)
                totalRead += filled
                if (remaining > 0) remaining -= filled
                onProgress(totalRead)
            }
        } finally {
            runCatching { filledQueue.put(eofSentinel) }
            runCatching { writerFuture.get() }
        }
        writeError.get()?.let { throw it }
        return totalRead
    }

    private data class DownloadChannelTarget(
        val uri: Uri?,
        val pfd: ParcelFileDescriptor?,
        val fos: FileOutputStream,
        val channel: FileChannel
    )

    private fun openDownloadChannel(
        fileName: String,
        mimeType: String,
        preallocateBytes: Long
    ): DownloadChannelTarget {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create MediaStore entry")
            val pfd = resolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("Failed to open ParcelFileDescriptor")
            val fos = FileOutputStream(pfd.fileDescriptor)
            return DownloadChannelTarget(uri, pfd, fos, fos.channel)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val file = uniqueFile(dir, fileName)
            val fos = FileOutputStream(file)
            return DownloadChannelTarget(Uri.fromFile(file), null, fos, fos.channel)
        }
    }

    private fun openStripedSession(fileName: String, mimeType: String, totalSize: Long): StripedSession {
        val target = openDownloadChannel(fileName, mimeType, totalSize)
        return StripedSession(
            uri = target.uri,
            pfd = target.pfd,
            fos = target.fos,
            channel = target.channel,
            totalSize = totalSize,
            fileName = fileName,
            mimeType = mimeType
        )
    }

    private fun finalizeDownload(uri: Uri?) {
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        }
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($index)$ext")
            index++
        }
        return candidate
    }

    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun sendResponse(
        channel: SocketChannel,
        code: Int,
        statusText: String,
        contentType: String,
        body: ByteArray
    ) {
        val header = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        val headerBytes = header.toByteArray(StandardCharsets.US_ASCII)
        val buf = ByteBuffer.allocate(headerBytes.size + body.size)
        buf.put(headerBytes).put(body).flip()
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }
}
