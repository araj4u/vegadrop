package com.swiftdrop.app.crypto

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.Principal
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

data class ParsedHttpRequest(
    val method: String,
    val path: String,
    val rawQuery: String,
    val headers: Map<String, String>,
    val leftover: ByteArray
)

data class ParsedHttpResponse(
    val statusCode: Int,
    val statusText: String,
    val headers: Map<String, String>,
    val body: ByteArray
)

/**
 * Keep-alive mutual-TLS 1.3 stream over NIO SocketChannel + SSLEngine with direct ByteBuffers.
 */
class TlsChannel(
    val channel: SocketChannel,
    private val engine: SSLEngine,
    val peerCertSha256: String
) : Closeable {

    companion object {
        private val PROTOCOLS = arrayOf("TLSv1.3")
        private val CIPHERS = arrayOf(
            "TLS_AES_128_GCM_SHA256",
            "TLS_AES_256_GCM_SHA384",
            "TLS_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"
        )

        fun createSslContext(identity: DeviceIdentity, capturedPeerFp: (String) -> Unit): SSLContext {
            val alias = "swiftdrop_id"
            val chain = arrayOf(identity.certificate)
            val km = object : X509ExtendedKeyManager() {
                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(alias)
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: java.net.Socket?) = alias
                override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(alias)
                override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: java.net.Socket?) = alias
                override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
                override fun getCertificateChain(a: String?) = if (a == alias) chain else null
                override fun getPrivateKey(a: String?) = if (a == alias) identity.privateKey else null
            }

            // Capture leaf certificate SHA-256 during handshake; pinning/pairing policy is enforced immediately after handshake.
            val tm = object : X509TrustManager {
                private fun capture(c: Array<out X509Certificate>?) {
                    val leaf = c?.firstOrNull()
                        ?: throw CertificateException("Missing peer X.509 certificate")
                    val fp = DeviceIdentityManager.sha256Hex(leaf.encoded)
                    capturedPeerFp(fp)
                }

                override fun checkClientTrusted(c: Array<out X509Certificate>?, authType: String?) = capture(c)
                override fun checkServerTrusted(c: Array<out X509Certificate>?, authType: String?) = capture(c)
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }

            return SSLContext.getInstance("TLSv1.3").apply {
                init(arrayOf<KeyManager>(km), arrayOf<TrustManager>(tm), null)
            }
        }

        fun handshake(
            channel: SocketChannel,
            identity: DeviceIdentity,
            isServer: Boolean,
            expectedPeerFp: String? = null
        ): TlsChannel {
            var capturedFp: String? = null
            val ctx = createSslContext(identity) { fp -> capturedFp = fp }
            val engine = ctx.createSSLEngine().apply {
                useClientMode = !isServer
                if (isServer) {
                    needClientAuth = true
                }
                enabledProtocols = PROTOCOLS
                enabledCipherSuites = CIPHERS
                sslParameters = sslParameters.apply { useCipherSuitesOrder = true }
                beginHandshake()
            }
            val sess = engine.session
            val netIn = ByteBuffer.allocateDirect(maxOf(262144, sess.packetBufferSize))
            val netOut = ByteBuffer.allocateDirect(maxOf(262144, sess.packetBufferSize))
            val appIn = ByteBuffer.allocateDirect(maxOf(1048576, sess.applicationBufferSize))
            val empty = ByteBuffer.allocateDirect(0)

            var hsStatus = engine.handshakeStatus
            while (hsStatus != SSLEngineResult.HandshakeStatus.FINISHED &&
                hsStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
            ) {
                when (hsStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                        netIn.flip()
                        val res = engine.unwrap(netIn, appIn)
                        netIn.compact()
                        hsStatus = res.handshakeStatus
                        if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                            val r = channel.read(netIn)
                            if (r < 0) throw IOException("TLS handshake EOF")
                        } else if (res.status == SSLEngineResult.Status.CLOSED) {
                            throw IOException("TLS handshake closed by peer")
                        }
                    }

                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        netOut.clear()
                        val res = engine.wrap(empty, netOut)
                        hsStatus = res.handshakeStatus
                        netOut.flip()
                        while (netOut.hasRemaining()) {
                            channel.write(netOut)
                        }
                    }

                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        while (true) {
                            val task = engine.delegatedTask ?: break
                            task.run()
                        }
                        hsStatus = engine.handshakeStatus
                    }

                    else -> break
                }
            }

            val peerCertFp = capturedFp
                ?: runCatching {
                    val leaf = engine.session.peerCertificates?.firstOrNull() as? X509Certificate
                    leaf?.let { DeviceIdentityManager.sha256Hex(it.encoded) }
                }.getOrNull()
                ?: throw IOException("Peer failed to present a client/server certificate")

            if (!expectedPeerFp.isNullOrBlank() &&
                !peerCertFp.equals(expectedPeerFp, ignoreCase = true)
            ) {
                throw SecurityException("Pinned certificate mismatch: expected=$expectedPeerFp got=$peerCertFp")
            }

            return TlsChannel(channel, engine, peerCertFp.lowercase(Locale.US)).also {
                it.initBuffers(netIn, netOut, appIn)
            }
        }
    }

    private lateinit var netIn: ByteBuffer
    private lateinit var netOut: ByteBuffer
    private lateinit var appIn: ByteBuffer
    private val writeLock = Any()

    // appIn stays in "read" mode (flipped) between calls when unused decrypted bytes remain.
    private var appInHasData = false

    private fun initBuffers(ni: ByteBuffer, no: ByteBuffer, ai: ByteBuffer) {
        netIn = ni
        netOut = no
        appIn = ai
        appIn.flip()
        appInHasData = appIn.hasRemaining()
        if (!appInHasData) appIn.clear()
    }

    val sessionProtocol: String get() = engine.session.protocol
    val sessionCipher: String get() = engine.session.cipherSuite

    /**
     * Reads more decrypted application bytes into appIn. Returns false on clean EOF/close.
     */
    private fun fillAppIn(): Boolean {
        if (appInHasData && appIn.hasRemaining()) return true
        appIn.clear()
        appInHasData = false
        val minRecordSpace = maxOf(32768, engine.session.applicationBufferSize)
        while (true) {
            netIn.flip()
            var closed = false
            while (netIn.hasRemaining() && appIn.remaining() >= minRecordSpace) {
                val res = engine.unwrap(netIn, appIn)
                when (res.status) {
                    SSLEngineResult.Status.OK -> {
                        // Keep unwrapping buffered TLS records into appIn to batch decryption & disk writes
                    }
                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> break
                    SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                        if (appIn.position() > 0) break
                        val bigger = ByteBuffer.allocateDirect(appIn.capacity() * 2)
                        appIn.flip()
                        bigger.put(appIn)
                        appIn = bigger
                    }
                    SSLEngineResult.Status.CLOSED -> {
                        closed = true
                        break
                    }
                }
            }
            netIn.compact()
            if (appIn.position() > 0) {
                appIn.flip()
                appInHasData = true
                return true
            }
            if (closed) return false
            val r = try {
                channel.read(netIn)
            } catch (_: Exception) {
                return false
            }
            if (r < 0) return false
        }
    }

    fun readHttpRequest(maxHeaderBytes: Int = 32768): ParsedHttpRequest? {
        val raw = ByteArrayOutputStream()
        var headerEnd = -1
        while (raw.size() < maxHeaderBytes) {
            if (!fillAppIn()) break
            while (appIn.hasRemaining() && raw.size() < maxHeaderBytes) {
                raw.write(appIn.get().toInt())
                val arr = raw.toByteArray()
                val sz = arr.size
                if (sz >= 4 &&
                    arr[sz - 4] == '\r'.code.toByte() &&
                    arr[sz - 3] == '\n'.code.toByte() &&
                    arr[sz - 2] == '\r'.code.toByte() &&
                    arr[sz - 1] == '\n'.code.toByte()
                ) {
                    headerEnd = sz - 4
                    break
                }
            }
            if (!appIn.hasRemaining()) {
                appIn.clear()
                appInHasData = false
            }
            if (headerEnd >= 0) break
        }
        if (headerEnd < 0) return null

        val headerText = String(raw.toByteArray(), 0, headerEnd, StandardCharsets.UTF_8)
        val lines = headerText.split("\r\n")
        val parts = lines.firstOrNull()?.split(" ") ?: return null
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.US)
        val fullPath = parts[1]
        val rawQuery = fullPath.substringAfter("?", "")
        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                    line.substring(idx + 1).trim()
            }
        }
        val leftover = if (appInHasData && appIn.hasRemaining()) {
            val b = ByteArray(appIn.remaining())
            appIn.get(b)
            appIn.clear()
            appInHasData = false
            b
        } else {
            ByteArray(0)
        }
        return ParsedHttpRequest(method, fullPath, rawQuery, headers, leftover)
    }

    fun readHttpResponse(maxHeaderBytes: Int = 32768): ParsedHttpResponse? {
        val raw = ByteArrayOutputStream()
        var headerEnd = -1
        while (raw.size() < maxHeaderBytes) {
            if (!fillAppIn()) break
            while (appIn.hasRemaining() && raw.size() < maxHeaderBytes) {
                raw.write(appIn.get().toInt())
                val arr = raw.toByteArray()
                val sz = arr.size
                if (sz >= 4 &&
                    arr[sz - 4] == '\r'.code.toByte() &&
                    arr[sz - 3] == '\n'.code.toByte() &&
                    arr[sz - 2] == '\r'.code.toByte() &&
                    arr[sz - 1] == '\n'.code.toByte()
                ) {
                    headerEnd = sz - 4
                    break
                }
            }
            if (!appIn.hasRemaining()) {
                appIn.clear()
                appInHasData = false
            }
            if (headerEnd >= 0) break
        }
        if (headerEnd < 0) return null

        val headerText = String(raw.toByteArray(), 0, headerEnd, StandardCharsets.UTF_8)
        val lines = headerText.split("\r\n")
        val statusParts = lines.firstOrNull()?.split(" ", limit = 3) ?: return null
        val code = statusParts.getOrNull(1)?.toIntOrNull() ?: return null
        val statusText = statusParts.getOrNull(2) ?: ""
        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                    line.substring(idx + 1).trim()
            }
        }

        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyOut = ByteArrayOutputStream()
        if (appInHasData && appIn.hasRemaining()) {
            val take = minOf(contentLen, appIn.remaining())
            val tmp = ByteArray(take)
            appIn.get(tmp)
            bodyOut.write(tmp)
            if (!appIn.hasRemaining()) {
                appIn.clear()
                appInHasData = false
            }
        }
        while (bodyOut.size() < contentLen) {
            if (!fillAppIn()) break
            val need = contentLen - bodyOut.size()
            val take = minOf(need, appIn.remaining())
            val tmp = ByteArray(take)
            appIn.get(tmp)
            bodyOut.write(tmp)
            if (!appIn.hasRemaining()) {
                appIn.clear()
                appInHasData = false
            }
        }
        return ParsedHttpResponse(code, statusText, headers, bodyOut.toByteArray())
    }

    /**
     * Reads up to dst.remaining() decrypted bytes into dst. Returns bytes read or -1 on EOF.
     */
    fun readDecrypted(dst: ByteBuffer): Int {
        if (!dst.hasRemaining()) return 0
        if (!fillAppIn()) return -1
        val take = minOf(dst.remaining(), appIn.remaining())
        val oldLimit = appIn.limit()
        appIn.limit(appIn.position() + take)
        dst.put(appIn)
        appIn.limit(oldLimit)
        if (!appIn.hasRemaining()) {
            appIn.clear()
            appInHasData = false
        }
        return take
    }

    fun readExactBytes(length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(length)
        val buf = ByteBuffer.allocate(minOf(length, 65536))
        while (out.size() < length) {
            buf.clear()
            val need = length - out.size()
            if (need < buf.capacity()) buf.limit(need)
            val n = readDecrypted(buf)
            if (n <= 0) break
            out.write(buf.array(), 0, n)
        }
        return out.toByteArray()
    }

    fun writeEncrypted(src: ByteBuffer) {
        synchronized(writeLock) {
            val minPacketSpace = maxOf(32768, engine.session.packetBufferSize)
            while (src.hasRemaining()) {
                netOut.clear()
                while (src.hasRemaining() && netOut.remaining() >= minPacketSpace) {
                    val res = engine.wrap(src, netOut)
                    if (res.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        if (netOut.position() > 0) break
                        netOut = ByteBuffer.allocateDirect(netOut.capacity() * 2)
                        continue
                    }
                    if (res.status == SSLEngineResult.Status.CLOSED) {
                        throw IOException("TLS connection closed during write")
                    }
                }
                netOut.flip()
                while (netOut.hasRemaining()) {
                    channel.write(netOut)
                }
            }
        }
    }

    fun writeEncryptedBytes(bytes: ByteArray) {
        writeEncrypted(ByteBuffer.wrap(bytes))
    }

    fun sendResponse(
        code: Int,
        status: String,
        contentType: String,
        body: ByteArray,
        keepAlive: Boolean = true
    ) {
        val connHdr = if (keepAlive) "keep-alive" else "close"
        val hdr = ("HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: $connHdr\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        writeEncryptedBytes(hdr)
        if (body.isNotEmpty()) {
            writeEncryptedBytes(body)
        }
    }

    override fun close() {
        runCatching { engine.closeOutbound() }
        runCatching { channel.close() }
    }
}
