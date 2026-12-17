package com.swiftdrop.app.transfer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.swiftdrop.app.crypto.DeviceIdentityManager
import com.swiftdrop.app.crypto.TlsChannel
import com.swiftdrop.app.model.OutgoingTransfer
import com.swiftdrop.app.model.PeerDevice
import com.swiftdrop.app.model.TransportType
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * High-speed file sender using NIO SocketChannel with 4 MB SO_SNDBUF,
 * TCP_NODELAY, and kernel zero-copy FileChannel.transferTo (sendfile).
 */
class FileSender(
    private val context: Context,
    private val identityManager: DeviceIdentityManager? = null,
    private val controlPortProvider: () -> Int = { 0 },
    private val controlTlsPortProvider: () -> Int = { 0 }
) {

    data class PairStartInfo(
        val deviceId: String,
        val deviceName: String,
        val peerCertSha256: String,
        val sasCode: String
    )

    companion object {
        private const val TRANSFER_SLICE = 1048576L // 1 MB sendfile slice
        private const val FALLBACK_BUF = 1048576
        private const val SOCKET_BUFFER_SIZE = 4 * 1024 * 1024 // 4 MB
        private const val TAIL_THRESHOLD_BYTES = 16L * 1024L * 1024L
        private const val SMALL_FILE_CONCURRENCY = 4
    }

    private class LinkStats {
        @Volatile var ewmaMbps: Double = 0.0
        @Volatile var consecutiveErrors: Int = 0
        @Volatile var cooldownUntilMs: Long = 0L

        fun recordSuccess(bytes: Long, elapsedNs: Long) {
            consecutiveErrors = 0
            cooldownUntilMs = 0L
            val sec = (elapsedNs / 1_000_000_000.0).coerceAtLeast(0.001)
            val mbps = (bytes / (1024.0 * 1024.0)) / sec
            ewmaMbps = if (ewmaMbps <= 0.0) mbps else (ewmaMbps * 0.7 + mbps * 0.3)
        }

        fun recordError(): Int {
            val count = ++consecutiveErrors
            cooldownUntilMs = System.currentTimeMillis() + (1500L * count)
            return count
        }

        fun chooseChunkSize(isUsb: Boolean, remainingBytes: Long, fileSize: Long): Long {
            if (remainingBytes <= 24L * 1024L * 1024L) {
                return (remainingBytes / 8L).coerceIn(512L * 1024L, if (isUsb) 2L * 1024L * 1024L else 1024L * 1024L)
            }
            if (ewmaMbps > 0.5) {
                val target = (ewmaMbps * 0.20 * 1024.0 * 1024.0).toLong()
                return if (isUsb) {
                    target.coerceIn(1024L * 1024L, 8L * 1024L * 1024L)
                } else {
                    target.coerceIn(512L * 1024L, 4L * 1024L * 1024L)
                }
            }
            return if (isUsb) {
                minOf(8L * 1024L * 1024L, maxOf(2L * 1024L * 1024L, fileSize / 4L))
            } else {
                minOf(4L * 1024L * 1024L, maxOf(1024L * 1024L, fileSize / 8L))
            }
        }
    }

    private val _outgoing = MutableStateFlow<OutgoingTransfer?>(null)
    val outgoing: StateFlow<OutgoingTransfer?> = _outgoing.asStateFlow()

    @Volatile
    private var cancelled = false

    @Volatile
    private var paused = false

    @Volatile
    var perfTuningEnabled: Boolean = true

    @Volatile
    var wifiStreamCount: Int = 6

    @Volatile
    var tlsEnabled: Boolean = true

    @Volatile
    var allowUnencryptedLegacy: Boolean = false

    val wasCancelled: Boolean
        get() = cancelled

    private inner class SpeedWindow(private val displayTotalBytes: Long) {
        val usb = AtomicLong(0L)
        val wifi = AtomicLong(0L)
        @Volatile var lastSampleNs = System.nanoTime()
        @Volatile var lastTotal = 0L
        @Volatile var lastUsb = 0L
        @Volatile var lastWifi = 0L
        @Volatile var smoothTotal = 0.0
        @Volatile var smoothUsb = 0.0
        @Volatile var smoothWifi = 0.0

        fun resetOnResume(totalSentNow: Long) {
            lastSampleNs = System.nanoTime()
            lastTotal = totalSentNow
            lastUsb = usb.get()
            lastWifi = wifi.get()
        }

        fun onBytes(
            isUsb: Boolean,
            delta: Long,
            totalSentNow: Long,
            lastEmitMs: AtomicLong,
            peerId: String,
            fileName: String,
            fallbackTotal: Long
        ) {
            if (isUsb) usb.addAndGet(delta) else wifi.addAndGet(delta)
            val now = System.currentTimeMillis()
            val prev = lastEmitMs.get()
            if (now - prev >= 120 && lastEmitMs.compareAndSet(prev, now)) {
                val nowNs = System.nanoTime()
                if (paused) {
                    resetOnResume(totalSentNow)
                    smoothTotal = 0.0
                    smoothUsb = 0.0
                    smoothWifi = 0.0
                } else {
                    val dtSec = ((nowNs - lastSampleNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                    if (dtSec >= 0.25) {
                        val curUsb = usb.get()
                        val curWifi = wifi.get()
                        val inst = ((totalSentNow - lastTotal).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dtSec
                        val instU = ((curUsb - lastUsb).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dtSec
                        val instW = ((curWifi - lastWifi).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dtSec
                        smoothTotal = if (smoothTotal <= 0.0) inst else (smoothTotal * 0.70 + inst * 0.30)
                        smoothUsb = if (smoothUsb <= 0.0) instU else (smoothUsb * 0.70 + instU * 0.30)
                        smoothWifi = if (smoothWifi <= 0.0) instW else (smoothWifi * 0.70 + instW * 0.30)
                        lastSampleNs = nowNs
                        lastTotal = totalSentNow
                        lastUsb = curUsb
                        lastWifi = curWifi
                    }
                }
                _outgoing.value = OutgoingTransfer(
                    peerId = peerId,
                    fileName = fileName,
                    bytesSent = totalSentNow,
                    totalBytes = if (displayTotalBytes > 0L) displayTotalBytes else fallbackTotal,
                    speedMBps = if (paused) 0.0 else smoothTotal,
                    isPaused = paused,
                    usbSpeedMBps = if (paused) 0.0 else smoothUsb,
                    wifiSpeedMBps = if (paused) 0.0 else smoothWifi
                )
            }
        }
    }

    @Volatile
    private var activeSpeedWindow: SpeedWindow? = null
    @Volatile
    private var activeSentCounter: AtomicLong? = null

    private val activeChannels = ConcurrentHashMap.newKeySet<SocketChannel>()

    @Volatile
    private var activeTarget: PeerDevice? = null

    fun togglePause() {
        setPaused(!paused, notifyRemote = true)
    }

    fun setPaused(value: Boolean, notifyRemote: Boolean = false) {
        if (paused == value && !notifyRemote) return
        paused = value
        if (!paused) {
            activeSpeedWindow?.resetOnResume(activeSentCounter?.get() ?: 0L)
        }
        val target = activeTarget
        if (notifyRemote && target != null) {
            val pFlag = if (paused) 1 else 0
            Thread {
                sendControlToTarget(target, "/pause?paused=$pFlag")
            }.start()
        }
        val cur = _outgoing.value
        if (cur != null) {
            _outgoing.value = cur.copy(
                speedMBps = if (paused) 0.0 else cur.speedMBps,
                isPaused = paused,
                usbSpeedMBps = if (paused) 0.0 else cur.usbSpeedMBps,
                wifiSpeedMBps = if (paused) 0.0 else cur.wifiSpeedMBps
            )
        }
    }

    fun cancel() {
        cancelled = true
        paused = false
        val target = activeTarget
        activeTarget = null
        if (target != null) {
            Thread {
                sendControlToTarget(target, "/cancel")
            }.start()
        }
        activeChannels.forEach { runCatching { it.close() } }
        activeChannels.clear()
        _outgoing.value = null
    }

    fun sendRoleSignal(target: PeerDevice, peerIsReceive: Boolean) {
        val modeStr = if (peerIsReceive) "receive" else "send"
        sendControlToTarget(target, "/role?mode=$modeStr")
    }

    suspend fun sendClipboard(target: PeerDevice, text: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val useTls = tlsEnabled && target.tlsEnabled && target.tlsPort > 0
            if (!useTls) error("${target.name} does not support TLS 1.3")
            val body = text.toByteArray(StandardCharsets.UTF_8)
            openPinnedTls(target).use { tls ->
                try {
                    val port = target.effectivePort(true)
                    val req = ("POST /clipboard HTTP/1.1\r\nHost: ${target.host}:$port\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII)
                    tls.writeEncryptedBytes(req)
                    tls.writeEncryptedBytes(body)
                    val resp = tls.readHttpResponse() ?: error("No response for clipboard")
                    if (resp.statusCode !in 200..299) {
                        error("Clipboard send failed (${resp.statusCode})")
                    }
                } finally {
                    activeChannels.remove(tls.channel)
                }
            }
        }
    }

    private fun sendControlToTarget(target: PeerDevice, path: String) {
        val useTls = tlsEnabled && target.tlsEnabled && target.tlsPort > 0
        if (useTls) {
            runCatching {
                openPinnedTls(target).use { tls ->
                    val port = target.effectivePort(true)
                    val req = ("POST $path HTTP/1.1\r\nHost: ${target.host}:$port\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII)
                    tls.writeEncryptedBytes(req)
                    tls.readHttpResponse()
                }
            }
        } else if (!tlsEnabled || allowUnencryptedLegacy) {
            runCatching {
                val conn = (java.net.URL("http://${target.host}:${target.port}$path").openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 600
                    readTimeout = 600
                }
                conn.responseCode
                conn.disconnect()
            }
        }
    }

    suspend fun startPairing(
        peer: PeerDevice,
        localDeviceId: String,
        localDeviceName: String
    ): Result<PairStartInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val idMgr = identityManager ?: error("Identity manager unavailable")
            val port = peer.effectivePort(true)
            require(port > 0) { "Peer ${peer.name} does not expose a TLS port" }
            val myId = idMgr.getOrCreateIdentity()
            val ch = SocketChannel.open()
            ch.use { sock ->
                sock.setOption(StandardSocketOptions.TCP_NODELAY, true)
                sock.socket().soTimeout = 15_000
                sock.socket().connect(InetSocketAddress(peer.host, port), 5000)
                TlsChannel.handshake(sock, myId, isServer = false).use { tls ->
                    val existing = idMgr.findPeerByDeviceId(peer.id)
                    if (existing != null && !existing.certSha256.equals(tls.peerCertSha256, ignoreCase = true)) {
                        idMgr.reportKeyChanged(peer.id, peer.name, existing.certSha256, tls.peerCertSha256)
                        error("Security alert: certificate for ${peer.name} changed! Unpair it first.")
                    }
                    val body = JSONObject().apply {
                        put("deviceId", localDeviceId)
                        put("deviceName", localDeviceName)
                    }.toString().toByteArray(StandardCharsets.UTF_8)
                    val req = ("POST /pair/start HTTP/1.1\r\nHost: ${peer.host}:$port\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII)
                    tls.writeEncryptedBytes(req)
                    tls.writeEncryptedBytes(body)
                    val resp = tls.readHttpResponse() ?: error("No response from peer during pairing")
                    if (resp.statusCode !in 200..299) {
                        error("Pairing rejected (${resp.statusCode}): ${String(resp.body, StandardCharsets.UTF_8)}")
                    }
                    val sas = DeviceIdentityManager.computeSasCode(myId.certSha256, tls.peerCertSha256)
                    PairStartInfo(peer.id, peer.name, tls.peerCertSha256, sas)
                }
            }
        }
    }

    suspend fun confirmPairing(
        peer: PeerDevice,
        peerCertSha256: String,
        localDeviceId: String,
        localDeviceName: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val idMgr = identityManager ?: error("Identity manager unavailable")
            val port = peer.effectivePort(true)
            val myId = idMgr.getOrCreateIdentity()
            val ch = SocketChannel.open()
            ch.use { sock ->
                sock.setOption(StandardSocketOptions.TCP_NODELAY, true)
                sock.socket().soTimeout = 65_000
                sock.socket().connect(InetSocketAddress(peer.host, port), 5000)
                TlsChannel.handshake(sock, myId, isServer = false, expectedPeerFp = peerCertSha256).use { tls ->
                    val body = JSONObject().apply {
                        put("deviceId", localDeviceId)
                        put("deviceName", localDeviceName)
                    }.toString().toByteArray(StandardCharsets.UTF_8)
                    val req = ("POST /pair/confirm HTTP/1.1\r\nHost: ${peer.host}:$port\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII)
                    tls.writeEncryptedBytes(req)
                    tls.writeEncryptedBytes(body)
                    val resp = tls.readHttpResponse() ?: error("No response from peer confirming pairing")
                    if (resp.statusCode !in 200..299) {
                        error("Peer declined or timed out (${resp.statusCode})")
                    }
                    check(idMgr.pairPeer(peer.id, peer.name, peerCertSha256)) {
                        "Certificate changed during pairing"
                    }
                }
            }
        }
    }

    private fun openPinnedTls(peer: PeerDevice): TlsChannel {
        val idMgr = identityManager ?: throw IllegalStateException("Identity manager unavailable")
        val trusted = idMgr.findPeerByDeviceId(peer.id)
            ?: throw IllegalStateException("${peer.name} is not paired. Pair devices first.")
        val port = peer.effectivePort(true)
        if (port <= 0) throw IllegalStateException("${peer.name} has no TLS port")
        val myId = idMgr.getOrCreateIdentity()
        val channel = SocketChannel.open()
        activeChannels.add(channel)
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
            channel.setOption(StandardSocketOptions.SO_SNDBUF, SOCKET_BUFFER_SIZE)
            channel.setOption(StandardSocketOptions.SO_RCVBUF, SOCKET_BUFFER_SIZE)
            channel.socket().soTimeout = 10_000
            channel.socket().connect(InetSocketAddress(peer.host, port), 5000)
            return TlsChannel.handshake(channel, myId, isServer = false, expectedPeerFp = trusted.certSha256)
        } catch (se: SecurityException) {
            runCatching { channel.close() }
            activeChannels.remove(channel)
            val gotFp = se.message?.substringAfter("got=", "")?.trim().orEmpty()
            if (gotFp.isNotEmpty()) {
                idMgr.reportKeyChanged(peer.id, peer.name, trusted.certSha256, gotFp)
            }
            throw IllegalStateException("Security alert: ${peer.name} certificate changed!", se)
        } catch (t: Throwable) {
            runCatching { channel.close() }
            activeChannels.remove(channel)
            throw t
        }
    }

    private fun sendTransferOffer(peer: PeerDevice, transferId: String, fileName: String, fileSize: Long) {
        openPinnedTls(peer).use { tls ->
            try {
                val port = peer.effectivePort(true)
                val body = JSONObject().apply {
                    put("transferId", transferId)
                    put("fileCount", 1)
                    put("totalBytes", fileSize.coerceAtLeast(0L))
                    put("files", JSONArray().apply {
                        put(JSONObject().apply {
                            put("name", fileName)
                            put("size", fileSize.coerceAtLeast(0L))
                        })
                    })
                }.toString().toByteArray(StandardCharsets.UTF_8)
                val req = ("POST /transfer/offer HTTP/1.1\r\n" +
                    "Host: ${peer.host}:$port\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
                tls.writeEncryptedBytes(req)
                tls.writeEncryptedBytes(body)
                val resp = tls.readHttpResponse() ?: throw IllegalStateException("No response to transfer offer")
                if (resp.statusCode !in 200..299) {
                    throw IllegalStateException("Transfer declined or rejected (${resp.statusCode})")
                }
            } finally {
                activeChannels.remove(tls.channel)
            }
        }
    }

    suspend fun sendFiles(peer: PeerDevice, uris: List<Uri>): Result<Unit> {
        if (peer.transport == TransportType.WIFI_MDNS) {
            val count = wifiStreamCount.coerceIn(1, 8)
            return sendFilesWorkers(List(count) { peer }, uris)
        }
        return sendFilesWorkers(listOf(peer), uris)
    }

    suspend fun sendFilesDual(
        usbPeer: PeerDevice,
        wifiPeer: PeerDevice,
        uris: List<Uri>
    ): Result<Unit> =
        sendFilesWorkers(listOf(usbPeer) + List(wifiStreamCount.coerceIn(1, 8)) { wifiPeer }, uris)

    suspend fun sendFilesWorkers(
        workers: List<PeerDevice>,
        uris: List<Uri>
    ): Result<Unit> = withContext(Dispatchers.IO) {
        cancelled = false
        paused = false
        val primaryPeer = workers.first()
        activeTarget = primaryPeer
        val fallbackPeer = workers.last()
        val usePerf = perfTuningEnabled
        val batchTlsPools = ConcurrentHashMap<Int, HashMap<String, TlsChannel>>()
        if (usePerf) com.swiftdrop.app.service.PerfTransferService.acquire(context, "Sending files")
        try {
            val useTls = if (tlsEnabled) {
                if (primaryPeer.tlsEnabled && primaryPeer.tlsPort > 0) {
                    true
                } else if (allowUnencryptedLegacy) {
                    false
                } else {
                    return@withContext Result.failure(
                        IllegalStateException("${primaryPeer.name} does not support TLS 1.3 and legacy mode is off")
                    )
                }
            } else {
                false
            }
            if (useTls) {
                val idMgr = identityManager
                    ?: return@withContext Result.failure(IllegalStateException("Identity manager unavailable"))
                if (idMgr.findPeerByDeviceId(primaryPeer.id) == null) {
                    return@withContext Result.failure(IllegalStateException("${primaryPeer.name} is not paired. Pair first."))
                }
            }
            val allMeta = uris.map { it to queryFileMeta(it) }
            val allSmallBatch = allMeta.size > 1 && allMeta.all { it.second.second in 0L until (4L * 1024L * 1024L) }
            if (allSmallBatch) {
                val queue = ConcurrentLinkedQueue(allMeta)
                val totalBatchBytes = allMeta.sumOf { it.second.second.coerceAtLeast(0L) }
                val sentTotal = AtomicLong(0L)
                val lastEmitMs = AtomicLong(0L)
                val startNs = System.nanoTime()
                activeSentCounter = sentTotal
                activeSpeedWindow = SpeedWindow(totalBatchBytes)
                val workerCount = minOf(SMALL_FILE_CONCURRENCY, allMeta.size)
                coroutineScope {
                    val jobs = (0 until workerCount).map { slot ->
                        async {
                            val peerTarget = workers[slot % workers.size]
                            val tlsPool = batchTlsPools?.computeIfAbsent(slot) { HashMap() }
                            while (!cancelled) {
                                val item = queue.poll() ?: break
                                val (uri, meta) = item
                                val (fileName, fileSize) = meta
                                val transferId = UUID.randomUUID().toString()
                                if (useTls) {
                                    sendTransferOffer(primaryPeer, transferId, fileName, fileSize)
                                }
                                _outgoing.value = OutgoingTransfer(peerTarget.id, fileName, sentTotal.get(), totalBatchBytes, 0.0)
                                try {
                                    sendRange(
                                        peer = peerTarget,
                                        uri = uri,
                                        fileName = fileName,
                                        totalFileSize = fileSize,
                                        transferId = transferId,
                                        offset = 0L,
                                        length = fileSize,
                                        sentTotal = sentTotal,
                                        lastEmitMs = lastEmitMs,
                                        startNs = startNs,
                                        useTls = useTls,
                                        tlsPool = tlsPool
                                    )
                                } catch (e: Exception) {
                                    if (cancelled || (fallbackPeer.host == peerTarget.host && fallbackPeer.port == peerTarget.port)) {
                                        throw e
                                    }
                                    sendRange(
                                        peer = fallbackPeer,
                                        uri = uri,
                                        fileName = fileName,
                                        totalFileSize = fileSize,
                                        transferId = transferId,
                                        offset = 0L,
                                        length = fileSize,
                                        sentTotal = sentTotal,
                                        lastEmitMs = lastEmitMs,
                                        startNs = startNs,
                                        useTls = useTls,
                                        tlsPool = tlsPool
                                    )
                                }
                            }
                        }
                    }
                    jobs.forEach { it.await() }
                }
                _outgoing.value = null
                activeTarget = null
                return@withContext Result.success(Unit)
            }

            for ((uri, meta) in allMeta) {
                if (cancelled) break
                val (fileName, fileSize) = meta
                val transferId = UUID.randomUUID().toString()
                if (useTls) {
                    try {
                        sendTransferOffer(activeTarget ?: primaryPeer, transferId, fileName, fileSize)
                    } catch (e: Exception) {
                        val altOfferPeer = workers.firstOrNull {
                            it.host != (activeTarget ?: primaryPeer).host || it.port != (activeTarget ?: primaryPeer).port
                        } ?: throw e
                        sendTransferOffer(altOfferPeer, transferId, fileName, fileSize)
                        activeTarget = altOfferPeer
                    }
                }
                if (workers.size == 1 || fileSize < 4L * 1024L * 1024L) {
                    val target = primaryPeer
                    val sentTotal = AtomicLong(0L)
                    val lastEmitMs = AtomicLong(0L)
                    val startNs = System.nanoTime()
                    _outgoing.value = OutgoingTransfer(target.id, fileName, 0L, fileSize, 0.0)
                    suspend fun sendWhole(peerTarget: PeerDevice) {
                        val tlsPool = batchTlsPools?.computeIfAbsent(0) { HashMap() }
                        if (fileSize >= 0) {
                            sendRange(
                                peer = peerTarget,
                                uri = uri,
                                fileName = fileName,
                                totalFileSize = fileSize,
                                transferId = transferId,
                                offset = 0L,
                                length = fileSize,
                                sentTotal = sentTotal,
                                lastEmitMs = lastEmitMs,
                                startNs = startNs,
                                useTls = useTls,
                                tlsPool = tlsPool
                            )
                        } else {
                            sendChunkedFallback(peerTarget, uri, fileName)
                        }
                    }
                    try {
                        sendWhole(target)
                    } catch (e: Exception) {
                        if (cancelled || (fallbackPeer.host == target.host && fallbackPeer.port == target.port)) {
                            throw e
                        }
                        sentTotal.set(0L)
                        sendWhole(fallbackPeer)
                    }
                    continue
                }

                val allSameLink = workers.all {
                    it.host == primaryPeer.host && it.port == primaryPeer.port
                }

                val sentTotal = AtomicLong(0L)
                val lastEmitMs = AtomicLong(0L)
                val startNs = System.nanoTime()
                activeSentCounter = sentTotal
                activeSpeedWindow = SpeedWindow(fileSize)

                _outgoing.value = OutgoingTransfer(primaryPeer.id, fileName, 0L, fileSize, 0.0)

                Log.i("SwiftDrop", "sendFilesWorkers: file=$fileName size=$fileSize workers=${workers.map { "${it.transport}:${it.host}:${it.port}" }}")
                coroutineScope {
                    if (allSameLink && !perfTuningEnabled) {
                        val count = workers.size
                        val partSize = fileSize / count
                        val jobs = workers.mapIndexed { i, w ->
                            val offset = i * partSize
                            val len = if (i == count - 1) fileSize - offset else partSize
                            async {
                                val tlsPool = if (useTls) HashMap<String, TlsChannel>() else null
                                try {
                                    sendRange(
                                        peer = w,
                                        uri = uri,
                                        fileName = fileName,
                                        totalFileSize = fileSize,
                                        transferId = transferId,
                                        offset = offset,
                                        length = len,
                                        sentTotal = sentTotal,
                                        lastEmitMs = lastEmitMs,
                                        startNs = startNs,
                                        useTls = useTls,
                                        tlsPool = tlsPool
                                    )
                                } finally {
                                    tlsPool?.values?.forEach {
                                        activeChannels.remove(it.channel)
                                        runCatching { it.close() }
                                    }
                                }
                            }
                        }
                        jobs.forEach { it.await() }
                    } else if (allSameLink) {
                        val chunkSize = minOf(2L * 1024L * 1024L, maxOf(1024L * 1024L, fileSize / (workers.size * 2L)))
                        val nextOffset = AtomicLong(0L)
                        val sameRetryQueue = ConcurrentLinkedQueue<Pair<Long, Long>>()
                        val jobs = workers.mapIndexed { slot, w ->
                            async {
                                val reusableDirectBuf = ByteBuffer.allocateDirect(FALLBACK_BUF)
                                val tlsPool = batchTlsPools?.computeIfAbsent(slot) { HashMap() }
                                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                                val fis = pfd?.let { FileInputStream(it.fileDescriptor) }
                                val reusableFc = fis?.channel
                                var consecutiveErrs = 0
                                try {
                                    while (!cancelled) {
                                        val retryItem = sameRetryQueue.poll()
                                        val offset: Long
                                        val len: Long
                                        if (retryItem != null) {
                                            offset = retryItem.first
                                            len = retryItem.second
                                        } else {
                                            offset = nextOffset.getAndAdd(chunkSize)
                                            if (offset >= fileSize) break
                                            len = minOf(chunkSize, fileSize - offset)
                                        }
                                        try {
                                            val t0 = System.nanoTime()
                                            sendRange(
                                                peer = w,
                                                uri = uri,
                                                fileName = fileName,
                                                totalFileSize = fileSize,
                                                transferId = transferId,
                                                offset = offset,
                                                length = len,
                                                sentTotal = sentTotal,
                                                lastEmitMs = lastEmitMs,
                                                startNs = startNs,
                                                reusableDirectBuf = reusableDirectBuf,
                                                useTls = useTls,
                                                tlsPool = tlsPool,
                                                reusableFileChannel = reusableFc
                                            )
                                            val tookMs = (System.nanoTime() - t0) / 1_000_000L
                                            if (tookMs > 400L) {
                                                Log.w("SwiftDrop", "slow wifi-chunk slot=$slot off=$offset len=$len took=${tookMs}ms")
                                            }
                                            consecutiveErrs = 0
                                        } catch (e: Exception) {
                                            if (cancelled) throw e
                                            tlsPool?.remove("${w.host}:${w.effectivePort(true)}")?.let {
                                                activeChannels.remove(it.channel)
                                                runCatching { it.close() }
                                            }
                                            consecutiveErrs++
                                            if (consecutiveErrs >= 3) throw e
                                            sameRetryQueue.add(offset to len)
                                        }
                                    }
                                } finally {
                                    runCatching { fis?.close() }
                                    runCatching { pfd?.close() }
                                }
                            }
                        }
                        jobs.forEach { it.await() }
                    } else {
                        val nextOffset = AtomicLong(0L)
                        val retryQueue = ConcurrentLinkedQueue<Pair<Long, Long>>()
                        val deadLinks = ConcurrentHashMap.newKeySet<String>()
                        val linkStatsMap = ConcurrentHashMap<String, LinkStats>()
                        val healthyPeers = workers.distinctBy { "${it.host}:${it.port}" }

                        suspend fun worker(slot: Int, initialPeer: PeerDevice) {
                            var linkPeer = initialPeer
                            val reusableDirectBuf = ByteBuffer.allocateDirect(FALLBACK_BUF)
                            val tlsPool = batchTlsPools?.computeIfAbsent(slot) { HashMap() }
                            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                            val fis = pfd?.let { FileInputStream(it.fileDescriptor) }
                            val reusableFc = fis?.channel
                            try {
                            while (!cancelled) {
                                val currentKey = "${linkPeer.host}:${linkPeer.port}"
                                val curStats = linkStatsMap.computeIfAbsent(currentKey) { LinkStats() }
                                val nowMs = System.currentTimeMillis()
                                if (deadLinks.contains(currentKey) || nowMs < curStats.cooldownUntilMs) {
                                    val alt = healthyPeers.firstOrNull { p ->
                                        val k = "${p.host}:${p.port}"
                                        !deadLinks.contains(k) && nowMs >= (linkStatsMap[k]?.cooldownUntilMs ?: 0L)
                                    } ?: healthyPeers.firstOrNull { !deadLinks.contains("${it.host}:${it.port}") }
                                    ?: break
                                    linkPeer = alt
                                }
                                val activeKey = "${linkPeer.host}:${linkPeer.port}"
                                val activeStats = linkStatsMap.computeIfAbsent(activeKey) { LinkStats() }
                                val remBytes = (fileSize - nextOffset.get()).coerceAtLeast(0L)
                                val myChunk = activeStats.chooseChunkSize(
                                    isUsb = linkPeer.transport == TransportType.USB_ADB,
                                    remainingBytes = remBytes,
                                    fileSize = fileSize
                                )
                                val retryItem = retryQueue.poll()
                                val offset: Long
                                val len: Long
                                if (retryItem != null) {
                                    offset = retryItem.first
                                    len = retryItem.second
                                } else {
                                    offset = nextOffset.getAndAdd(myChunk)
                                    if (offset >= fileSize) break
                                    len = minOf(myChunk, fileSize - offset)
                                }
                                try {
                                    val t0 = System.nanoTime()
                                    sendRange(
                                        peer = linkPeer,
                                        uri = uri,
                                        fileName = fileName,
                                        totalFileSize = fileSize,
                                        transferId = transferId,
                                        offset = offset,
                                        length = len,
                                        sentTotal = sentTotal,
                                        lastEmitMs = lastEmitMs,
                                        startNs = startNs,
                                        reusableDirectBuf = reusableDirectBuf,
                                        useTls = useTls,
                                        tlsPool = tlsPool,
                                        reusableFileChannel = reusableFc
                                    )
                                    val elapsedNs = System.nanoTime() - t0
                                    activeStats.recordSuccess(len, elapsedNs)
                                    Log.i("SwiftDrop", "chunk off=$offset len=$len via ${linkPeer.transport} (${linkPeer.host}:${linkPeer.port}) took ${elapsedNs / 1_000_000L}ms ewma=${"%.1f".format(activeStats.ewmaMbps)}MB/s")
                                } catch (e: Exception) {
                                    if (cancelled) throw e
                                    Log.w("SwiftDrop", "Dual worker failed on $activeKey: ${e.message}")
                                    tlsPool?.remove("${linkPeer.host}:${linkPeer.effectivePort(true)}")?.let {
                                        activeChannels.remove(it.channel)
                                        runCatching { it.close() }
                                    }
                                    val errCount = activeStats.recordError()
                                    if (errCount >= 2) {
                                        deadLinks.add(activeKey)
                                    }
                                    val altHealthy = healthyPeers.firstOrNull { !deadLinks.contains("${it.host}:${it.port}") }
                                    if (altHealthy == null) throw e
                                    if (activeTarget?.host == linkPeer.host && activeTarget?.port == linkPeer.port) {
                                        activeTarget = altHealthy
                                    }
                                    retryQueue.add(offset to len)
                                }
                            }
                            } finally {
                                runCatching { fis?.close() }
                                runCatching { pfd?.close() }
                            }
                        }

                        val jobs = workers.mapIndexed { idx, w -> async { worker(idx, w) } }
                        jobs.forEach { it.await() }
                    }
                }
                val totalMs = (System.nanoTime() - startNs) / 1_000_000L
                Log.i("SwiftDrop", "sendFilesWorkers DONE: file=$fileName size=$fileSize in ${totalMs}ms")
            }
            _outgoing.value = null
            activeTarget = null
            Result.success(Unit)
        } catch (e: Exception) {
            _outgoing.value = null
            activeTarget = null
            if (cancelled) Result.success(Unit) else Result.failure(e)
        } finally {
            batchTlsPools?.values?.forEach { pool ->
                pool.values.forEach {
                    activeChannels.remove(it.channel)
                    runCatching { it.close() }
                }
            }
            activeSpeedWindow = null
            activeSentCounter = null
            if (usePerf) com.swiftdrop.app.service.PerfTransferService.release(context)
        }
    }

    private fun sendRange(
        peer: PeerDevice,
        uri: Uri,
        fileName: String,
        totalFileSize: Long,
        transferId: String?,
        offset: Long,
        length: Long,
        sentTotal: AtomicLong,
        lastEmitMs: AtomicLong,
        startNs: Long,
        reusableDirectBuf: ByteBuffer? = null,
        useTls: Boolean = false,
        tlsPool: MutableMap<String, TlsChannel>? = null,
        reusableFileChannel: java.nio.channels.FileChannel? = null
    ) {
        if (useTls) {
            sendRangeTls(
                peer = peer,
                uri = uri,
                fileName = fileName,
                totalFileSize = totalFileSize,
                transferId = transferId,
                offset = offset,
                length = length,
                sentTotal = sentTotal,
                lastEmitMs = lastEmitMs,
                startNs = startNs,
                reusableDirectBuf = reusableDirectBuf,
                tlsPool = tlsPool,
                reusableFileChannel = reusableFileChannel
            )
            return
        }
        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val channel = SocketChannel.open()
        activeChannels.add(channel)
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
            channel.setOption(StandardSocketOptions.SO_SNDBUF, SOCKET_BUFFER_SIZE)
            channel.socket().soTimeout = 10_000
            channel.connect(InetSocketAddress(peer.host, peer.port))

            val ctrlPort = controlPortProvider()
            val headerBuilder = StringBuilder()
                .append("POST /upload HTTP/1.1\r\n")
                .append("Host: ${peer.host}:${peer.port}\r\n")
                .append("Content-Type: application/octet-stream\r\n")
                .append("X-File-Name: $encodedName\r\n")
                .append("X-File-Size: $length\r\n")
                .append("X-Transport-Link: ${if (peer.transport == TransportType.USB_ADB) "usb" else "wifi"}\r\n")
            if (ctrlPort > 0) {
                headerBuilder.append("X-Control-Port: $ctrlPort\r\n")
            }
            if (transferId != null) {
                headerBuilder
                    .append("X-Total-Size: $totalFileSize\r\n")
                    .append("X-Transfer-Id: $transferId\r\n")
                    .append("X-Chunk-Offset: $offset\r\n")
            }
            headerBuilder
                .append("Content-Length: $length\r\n")
                .append("Connection: close\r\n\r\n")

            val headerBytes = headerBuilder.toString().toByteArray(StandardCharsets.US_ASCII)
            val headerBuf = ByteBuffer.wrap(headerBytes)
            while (headerBuf.hasRemaining()) {
                channel.write(headerBuf)
            }

            fun emitProgress(delta: Long) {
                val total = sentTotal.addAndGet(delta)
                val sw = activeSpeedWindow
                if (sw != null) {
                    sw.onBytes(peer.transport == TransportType.USB_ADB, delta, total, lastEmitMs, peer.id, fileName, totalFileSize)
                    return
                }
                val now = System.currentTimeMillis()
                val prev = lastEmitMs.get()
                if (now - prev >= 160 && lastEmitMs.compareAndSet(prev, now)) {
                    val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                    val speed = if (paused) 0.0 else (total / (1024.0 * 1024.0)) / elapsedSec
                    _outgoing.value = OutgoingTransfer(peer.id, fileName, total, totalFileSize, speed, paused)
                }
            }

            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (pfd != null) {
                val directBuf = reusableDirectBuf ?: ByteBuffer.allocateDirect(FALLBACK_BUF)
                pfd.use { fd ->
                    FileInputStream(fd.fileDescriptor).use { fis ->
                        val fileChannel = fis.channel
                        var pos = offset
                        var remaining = length
                        while (!cancelled && remaining > 0) {
                            while (paused && !cancelled) {
                                Thread.sleep(50)
                            }
                            if (cancelled) break
                            directBuf.clear()
                            if (remaining < directBuf.capacity()) {
                                directBuf.limit(remaining.toInt())
                            }
                            val read = fileChannel.read(directBuf, pos)
                            if (read <= 0) break
                            directBuf.flip()
                            while (directBuf.hasRemaining() && !cancelled) {
                                val written = channel.write(directBuf)
                                if (written > 0) {
                                    emitProgress(written.toLong())
                                }
                            }
                            pos += read
                            remaining -= read
                        }
                    }
                }
            } else {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open $fileName")
                val directBuf = ByteBuffer.allocateDirect(FALLBACK_BUF)
                val heapBuf = ByteArray(FALLBACK_BUF)
                input.use { stream ->
                    var skipped = 0L
                    while (skipped < offset) {
                        val step = stream.skip(offset - skipped)
                        if (step <= 0) {
                            val b = stream.read(heapBuf, 0, minOf(heapBuf.size.toLong(), offset - skipped).toInt())
                            if (b == -1) break
                            skipped += b
                        } else {
                            skipped += step
                        }
                    }
                    var remaining = length
                    while (!cancelled && remaining > 0) {
                        while (paused && !cancelled) {
                            Thread.sleep(50)
                        }
                        if (cancelled) break
                        val read = stream.read(heapBuf, 0, minOf(heapBuf.size.toLong(), remaining).toInt())
                        if (read == -1) break
                        directBuf.clear()
                        directBuf.put(heapBuf, 0, read)
                        directBuf.flip()
                        while (directBuf.hasRemaining() && !cancelled) {
                            channel.write(directBuf)
                        }
                        remaining -= read
                        emitProgress(read.toLong())
                    }
                }
            }

            val respBuf = ByteArray(512)
            val n = channel.socket().getInputStream().read(respBuf)
            val statusLine = if (n > 0) {
                String(respBuf, 0, n, StandardCharsets.US_ASCII).lineSequence().firstOrNull() ?: ""
            } else ""
            val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            if (code !in 200..299 && !cancelled) {
                throw IllegalStateException("Upload failed ($statusLine)")
            }
        } finally {
            activeChannels.remove(channel)
            runCatching { channel.close() }
        }
    }

    private fun sendRangeTls(
        peer: PeerDevice,
        uri: Uri,
        fileName: String,
        totalFileSize: Long,
        transferId: String?,
        offset: Long,
        length: Long,
        sentTotal: AtomicLong,
        lastEmitMs: AtomicLong,
        startNs: Long,
        reusableDirectBuf: ByteBuffer?,
        tlsPool: MutableMap<String, TlsChannel>?,
        reusableFileChannel: java.nio.channels.FileChannel? = null
    ) {
        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val targetPort = peer.effectivePort(true)
        val poolKey = "${peer.host}:$targetPort"
        val pooled = tlsPool?.get(poolKey)
        val keepAlive = tlsPool != null
        val tls = if (pooled != null && pooled.channel.isOpen) {
            pooled
        } else {
            openPinnedTls(peer).also { if (tlsPool != null) tlsPool[poolKey] = it }
        }
        try {
            val ctrlPort = controlTlsPortProvider()
            val headerBuilder = StringBuilder()
                .append("POST /upload HTTP/1.1\r\n")
                .append("Host: $poolKey\r\n")
                .append("Content-Type: application/octet-stream\r\n")
                .append("X-File-Name: $encodedName\r\n")
                .append("X-File-Size: $length\r\n")
                .append("X-Transport-Link: ${if (peer.transport == TransportType.USB_ADB) "usb" else "wifi"}\r\n")
            if (ctrlPort > 0) {
                headerBuilder.append("X-Control-Port: $ctrlPort\r\n")
            }
            if (transferId != null) {
                headerBuilder
                    .append("X-Total-Size: $totalFileSize\r\n")
                    .append("X-Transfer-Id: $transferId\r\n")
                    .append("X-Chunk-Offset: $offset\r\n")
            }
            headerBuilder
                .append("Content-Length: $length\r\n")
                .append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n")

            tls.writeEncryptedBytes(headerBuilder.toString().toByteArray(StandardCharsets.US_ASCII))

            fun emitProgress(delta: Long) {
                val total = sentTotal.addAndGet(delta)
                val sw = activeSpeedWindow
                if (sw != null) {
                    sw.onBytes(peer.transport == TransportType.USB_ADB, delta, total, lastEmitMs, peer.id, fileName, totalFileSize)
                    return
                }
                val now = System.currentTimeMillis()
                val prev = lastEmitMs.get()
                if (now - prev >= 160 && lastEmitMs.compareAndSet(prev, now)) {
                    val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                    val speed = if (paused) 0.0 else (total / (1024.0 * 1024.0)) / elapsedSec
                    _outgoing.value = OutgoingTransfer(peer.id, fileName, total, totalFileSize, speed, paused)
                }
            }

            if (reusableFileChannel != null) {
                val directBuf = reusableDirectBuf ?: ByteBuffer.allocateDirect(FALLBACK_BUF)
                var pos = offset
                var remaining = length
                while (!cancelled && remaining > 0) {
                    while (paused && !cancelled) {
                        Thread.sleep(50)
                    }
                    if (cancelled) break
                    directBuf.clear()
                    if (remaining < directBuf.capacity()) {
                        directBuf.limit(remaining.toInt())
                    }
                    val read = reusableFileChannel.read(directBuf, pos)
                    if (read <= 0) break
                    directBuf.flip()
                    val n = directBuf.remaining()
                    tls.writeEncrypted(directBuf)
                    emitProgress(n.toLong())
                    pos += read
                    remaining -= read
                }
            } else {
            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (pfd != null) {
                val directBuf = reusableDirectBuf ?: ByteBuffer.allocateDirect(FALLBACK_BUF)
                pfd.use { fd ->
                    FileInputStream(fd.fileDescriptor).use { fis ->
                        val fileChannel = fis.channel
                        var pos = offset
                        var remaining = length
                        while (!cancelled && remaining > 0) {
                            while (paused && !cancelled) {
                                Thread.sleep(50)
                            }
                            if (cancelled) break
                            directBuf.clear()
                            if (remaining < directBuf.capacity()) {
                                directBuf.limit(remaining.toInt())
                            }
                            val read = fileChannel.read(directBuf, pos)
                            if (read <= 0) break
                            directBuf.flip()
                            val n = directBuf.remaining()
                            tls.writeEncrypted(directBuf)
                            emitProgress(n.toLong())
                            pos += read
                            remaining -= read
                        }
                    }
                }
            } else {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open $fileName")
                val directBuf = reusableDirectBuf ?: ByteBuffer.allocateDirect(FALLBACK_BUF)
                val heapBuf = ByteArray(FALLBACK_BUF)
                input.use { stream ->
                    var skipped = 0L
                    while (skipped < offset) {
                        val step = stream.skip(offset - skipped)
                        if (step <= 0) {
                            val b = stream.read(heapBuf, 0, minOf(heapBuf.size.toLong(), offset - skipped).toInt())
                            if (b == -1) break
                            skipped += b
                        } else {
                            skipped += step
                        }
                    }
                    var remaining = length
                    while (!cancelled && remaining > 0) {
                        while (paused && !cancelled) {
                            Thread.sleep(50)
                        }
                        if (cancelled) break
                        val read = stream.read(heapBuf, 0, minOf(heapBuf.size.toLong(), remaining).toInt())
                        if (read == -1) break
                        directBuf.clear()
                        directBuf.put(heapBuf, 0, read)
                        directBuf.flip()
                        tls.writeEncrypted(directBuf)
                        remaining -= read
                        emitProgress(read.toLong())
                    }
                }
            }
            }

            val resp = tls.readHttpResponse()
                ?: throw IllegalStateException("TLS upload response EOF")
            if (resp.statusCode !in 200..299 && !cancelled) {
                throw IllegalStateException("TLS upload failed (${resp.statusCode} ${resp.statusText})")
            }
        } catch (t: Throwable) {
            tlsPool?.remove(poolKey)
            activeChannels.remove(tls.channel)
            runCatching { tls.close() }
            throw t
        } finally {
            if (!keepAlive) {
                activeChannels.remove(tls.channel)
                runCatching { tls.close() }
            }
        }
    }

    private fun sendChunkedFallback(peer: PeerDevice, uri: Uri, fileName: String) {
        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val channel = SocketChannel.open()
        activeChannels.add(channel)
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
            channel.setOption(StandardSocketOptions.SO_SNDBUF, SOCKET_BUFFER_SIZE)
            channel.connect(InetSocketAddress(peer.host, peer.port))

            val headers = "POST /upload HTTP/1.1\r\n" +
                "Host: ${peer.host}:${peer.port}\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "X-File-Name: $encodedName\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n"
            val hb = ByteBuffer.wrap(headers.toByteArray(StandardCharsets.US_ASCII))
            while (hb.hasRemaining()) channel.write(hb)

            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open $fileName")
            val heapBuf = ByteArray(FALLBACK_BUF)
            val startNs = System.nanoTime()
            var totalSent = 0L
            var lastEmitMs = 0L

            input.use { stream ->
                while (!cancelled) {
                    val read = stream.read(heapBuf)
                    if (read == -1) break
                    val sizeLine = "${read.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII)
                    val frame = ByteBuffer.allocate(sizeLine.size + read + 2)
                    frame.put(sizeLine).put(heapBuf, 0, read).put('\r'.code.toByte()).put('\n'.code.toByte())
                    frame.flip()
                    while (frame.hasRemaining()) channel.write(frame)
                    totalSent += read
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 160) {
                        lastEmitMs = now
                        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                        val speed = (totalSent / (1024.0 * 1024.0)) / elapsedSec
                        _outgoing.value = OutgoingTransfer(peer.id, fileName, totalSent, -1L, speed)
                    }
                }
            }
            val endChunk = ByteBuffer.wrap("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            while (endChunk.hasRemaining()) channel.write(endChunk)
            val respBuf = ByteArray(256)
            channel.socket().getInputStream().read(respBuf)
        } finally {
            activeChannels.remove(channel)
            runCatching { channel.close() }
        }
    }

    /** Memory-to-memory raw socket throughput test (no disk I/O). */
    suspend fun runNetworkTest(
        peer: PeerDevice,
        totalBytes: Long = 64L * 1024L * 1024L,
        streams: Int = 1
    ): Double = withContext(Dispatchers.IO) {
        val count = streams.coerceIn(1, 8)
        val perStream = totalBytes / count
        val payload = ByteArray(1024 * 1024)
        val startNs = System.nanoTime()

        val useTls = tlsEnabled && peer.tlsEnabled && peer.tlsPort > 0
        coroutineScope {
            val jobs = (0 until count).map { i ->
                val len = if (i == count - 1) totalBytes - i * perStream else perStream
                async(Dispatchers.IO) {
                    if (useTls) {
                        openPinnedTls(peer).use { tls ->
                            try {
                                val port = peer.effectivePort(true)
                                val headers = ("POST /nettest HTTP/1.1\r\n" +
                                    "Host: ${peer.host}:$port\r\n" +
                                    "Content-Type: application/octet-stream\r\n" +
                                    "Content-Length: $len\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
                                tls.writeEncryptedBytes(headers)
                                var rem = len
                                val direct = ByteBuffer.allocateDirect(payload.size)
                                while (rem > 0L) {
                                    val n = minOf(rem, payload.size.toLong()).toInt()
                                    direct.clear()
                                    direct.put(payload, 0, n)
                                    direct.flip()
                                    tls.writeEncrypted(direct)
                                    rem -= n
                                }
                                tls.readHttpResponse()
                            } finally {
                                activeChannels.remove(tls.channel)
                            }
                        }
                    } else {
                        val channel = SocketChannel.open()
                        try {
                            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
                            channel.setOption(StandardSocketOptions.SO_SNDBUF, SOCKET_BUFFER_SIZE)
                            channel.socket().connect(InetSocketAddress(peer.host, peer.port), 5000)
                            val headers = ("POST /nettest HTTP/1.1\r\n" +
                                "Host: ${peer.host}:${peer.port}\r\n" +
                                "Content-Type: application/octet-stream\r\n" +
                                "Content-Length: $len\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
                            val hBuf = ByteBuffer.wrap(headers)
                            while (hBuf.hasRemaining()) channel.write(hBuf)

                            var rem = len
                            val buf = ByteBuffer.wrap(payload)
                            while (rem > 0L) {
                                val n = minOf(rem, payload.size.toLong()).toInt()
                                buf.clear()
                                buf.limit(n)
                                while (buf.hasRemaining()) channel.write(buf)
                                rem -= n
                            }
                            channel.socket().shutdownOutput()
                            val respBuf = ByteArray(256)
                            while (channel.socket().getInputStream().read(respBuf) > 0) {
                                // drain
                            }
                        } finally {
                            runCatching { channel.close() }
                        }
                    }
                }
            }
            jobs.forEach { it.await() }
        }

        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
        (totalBytes / (1024.0 * 1024.0)) / elapsedSec
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        if (uri.scheme == "file") {
            val path = uri.path
            if (!path.isNullOrBlank()) {
                val f = File(path)
                return f.name to f.length()
            }
        }
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) {
                    cursor.getString(nameIdx)?.let { if (it.isNotBlank()) name = it }
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }
}
