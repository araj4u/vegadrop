package com.swiftdrop.app.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class TrustedPeer(
    val deviceId: String,
    val deviceName: String,
    val certSha256: String,
    val pairedAtMs: Long,
    val autoAccept: Boolean = false
)

enum class PeerTrustKind {
    TRUSTED,
    UNPAIRED,
    KEY_CHANGED
}

data class PeerTrustResult(
    val kind: PeerTrustKind,
    val peer: TrustedPeer? = null,
    val expectedSha256: String? = null,
    val actualSha256: String
)

data class CertChangeAlert(
    val deviceId: String,
    val deviceName: String,
    val expectedSha256: String,
    val actualSha256: String
)

data class DeviceIdentity(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val certDer: ByteArray,
    val certSha256: String
)

class DeviceIdentityManager(
    private val context: Context,
    private val localDeviceId: String
) {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "swiftdrop_device_identity_v2"
        private const val CERT_FILE_NAME = "swiftdrop_device_cert_v2.der"
        private const val PREFS_NAME = "swiftdrop_trusted_peers_v1"
        private const val KEY_PEERS_JSON = "peers_json"

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun computeSasCode(fpA: String, fpB: String): String {
            val a = fpA.lowercase(Locale.US)
            val b = fpB.lowercase(Locale.US)
            val first = if (a <= b) a else b
            val second = if (a <= b) b else a
            val input = "SwiftDrop-Pair-v1:$first:$second".toByteArray(StandardCharsets.UTF_8)
            val hash = MessageDigest.getInstance("SHA-256").digest(input)
            val v = ((hash[0].toInt() and 0xFF) shl 24) or
                ((hash[1].toInt() and 0xFF) shl 16) or
                ((hash[2].toInt() and 0xFF) shl 8) or
                (hash[3].toInt() and 0xFF)
            val code = ((v.toLong() and 0xFFFFFFFFL) % 1_000_000L).toInt()
            val str = code.toString().padStart(6, '0')
            return "${str.substring(0, 3)}-${str.substring(3, 6)}"
        }

        fun shortFp(fp: String): String {
            val clean = fp.lowercase(Locale.US)
            return if (clean.length >= 16) "${clean.take(8)}...${clean.takeLast(8)}" else clean
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _trustedPeers = MutableStateFlow<List<TrustedPeer>>(emptyList())
    val trustedPeers: StateFlow<List<TrustedPeer>> = _trustedPeers.asStateFlow()

    private val _certChangeAlert = MutableStateFlow<CertChangeAlert?>(null)
    val certChangeAlert: StateFlow<CertChangeAlert?> = _certChangeAlert.asStateFlow()

    @Volatile
    private var cachedIdentity: DeviceIdentity? = null

    init {
        loadTrustedPeers()
    }

    fun getOrCreateIdentity(): DeviceIdentity {
        cachedIdentity?.let { return it }
        synchronized(lock) {
            cachedIdentity?.let { return it }
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val certFile = File(context.filesDir, CERT_FILE_NAME)

            var privKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
            var cert: X509Certificate? = null
            var certDer: ByteArray? = null

            if (privKey != null && certFile.exists()) {
                runCatching {
                    val der = certFile.readBytes()
                    val parsed = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                    cert = parsed
                    certDer = der
                }
            }

            if (privKey == null || cert == null || certDer == null) {
                if (ks.containsAlias(KEY_ALIAS)) {
                    runCatching { ks.deleteEntry(KEY_ALIAS) }
                }
                val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(
                        KeyProperties.DIGEST_NONE,
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512
                    )
                    .build()
                kpg.initialize(spec)
                val kp = kpg.generateKeyPair()
                privKey = kp.private

                val der = buildSelfSignedX509(
                    commonName = "SwiftDrop-${localDeviceId.take(12)}",
                    publicKeySpki = kp.public.encoded,
                    privateKey = kp.private
                )
                certFile.writeBytes(der)
                cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                certDer = der
            }

            val id = DeviceIdentity(
                privateKey = privKey!!,
                certificate = cert!!,
                certDer = certDer!!,
                certSha256 = sha256Hex(certDer!!)
            )
            cachedIdentity = id
            return id
        }
    }

    fun getTrustedPeersList(): List<TrustedPeer> = synchronized(lock) { _trustedPeers.value }

    fun findPeerByFingerprint(certSha256: String): TrustedPeer? {
        val norm = certSha256.lowercase(Locale.US)
        return synchronized(lock) {
            _trustedPeers.value.firstOrNull { it.certSha256.equals(norm, ignoreCase = true) }
        }
    }

    fun findPeerByDeviceId(deviceId: String): TrustedPeer? {
        return synchronized(lock) {
            _trustedPeers.value.firstOrNull { it.deviceId == deviceId }
        }
    }

    fun checkPeerTrust(deviceId: String?, certSha256: String): PeerTrustResult {
        val norm = certSha256.lowercase(Locale.US)
        synchronized(lock) {
            val byFp = _trustedPeers.value.firstOrNull { it.certSha256.equals(norm, ignoreCase = true) }
            if (byFp != null) {
                if (!deviceId.isNullOrBlank() && byFp.deviceId != deviceId) {
                    return PeerTrustResult(
                        kind = PeerTrustKind.KEY_CHANGED,
                        peer = byFp,
                        expectedSha256 = byFp.certSha256,
                        actualSha256 = norm
                    )
                }
                return PeerTrustResult(kind = PeerTrustKind.TRUSTED, peer = byFp, actualSha256 = norm)
            }
            if (!deviceId.isNullOrBlank()) {
                val byId = _trustedPeers.value.firstOrNull { it.deviceId == deviceId }
                if (byId != null) {
                    _certChangeAlert.value = CertChangeAlert(
                        deviceId = byId.deviceId,
                        deviceName = byId.deviceName,
                        expectedSha256 = byId.certSha256,
                        actualSha256 = norm
                    )
                    return PeerTrustResult(
                        kind = PeerTrustKind.KEY_CHANGED,
                        peer = byId,
                        expectedSha256 = byId.certSha256,
                        actualSha256 = norm
                    )
                }
            }
            return PeerTrustResult(kind = PeerTrustKind.UNPAIRED, actualSha256 = norm)
        }
    }

    fun pairPeer(deviceId: String, deviceName: String, certSha256: String): Boolean {
        val norm = certSha256.lowercase(Locale.US)
        synchronized(lock) {
            val existingById = _trustedPeers.value.firstOrNull { it.deviceId == deviceId }
            if (existingById != null && !existingById.certSha256.equals(norm, ignoreCase = true)) {
                // Never silently overwrite a changed certificate; require explicit unpair first.
                _certChangeAlert.value = CertChangeAlert(
                    deviceId = existingById.deviceId,
                    deviceName = existingById.deviceName,
                    expectedSha256 = existingById.certSha256,
                    actualSha256 = norm
                )
                return false
            }
            val updated = _trustedPeers.value
                .filterNot { it.deviceId == deviceId || it.certSha256.equals(norm, ignoreCase = true) }
                .toMutableList()
            updated.add(
                TrustedPeer(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    certSha256 = norm,
                    pairedAtMs = System.currentTimeMillis(),
                    autoAccept = existingById?.autoAccept ?: false
                )
            )
            saveTrustedPeers(updated)
            return true
        }
    }

    fun unpairPeer(deviceId: String) {
        synchronized(lock) {
            val updated = _trustedPeers.value.filterNot { it.deviceId == deviceId }
            saveTrustedPeers(updated)
            if (_certChangeAlert.value?.deviceId == deviceId) {
                _certChangeAlert.value = null
            }
        }
    }

    fun setAutoAccept(deviceId: String, autoAccept: Boolean) {
        synchronized(lock) {
            val updated = _trustedPeers.value.map {
                if (it.deviceId == deviceId) it.copy(autoAccept = autoAccept) else it
            }
            saveTrustedPeers(updated)
        }
    }

    fun dismissCertChangeAlert() {
        _certChangeAlert.value = null
    }

    fun reportKeyChanged(deviceId: String, deviceName: String, expectedFp: String, actualFp: String) {
        _certChangeAlert.value = CertChangeAlert(deviceId, deviceName, expectedFp, actualFp)
    }

    private fun loadTrustedPeers() {
        val raw = prefs.getString(KEY_PEERS_JSON, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<TrustedPeer>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    TrustedPeer(
                        deviceId = obj.getString("deviceId"),
                        deviceName = obj.optString("deviceName", "Device"),
                        certSha256 = obj.getString("certSha256").lowercase(Locale.US),
                        pairedAtMs = obj.optLong("pairedAtMs", 0L),
                        autoAccept = obj.optBoolean("autoAccept", false)
                    )
                )
            }
            _trustedPeers.value = list
        }
    }

    private fun saveTrustedPeers(list: List<TrustedPeer>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("deviceId", p.deviceId)
                    put("deviceName", p.deviceName)
                    put("certSha256", p.certSha256)
                    put("pairedAtMs", p.pairedAtMs)
                    put("autoAccept", p.autoAccept)
                }
            )
        }
        prefs.edit().putString(KEY_PEERS_JSON, arr.toString()).apply()
        _trustedPeers.value = list
    }

    // --- Minimal ASN.1 DER X.509 v3 self-signed certificate builder (ECDSA SHA-256) ---

    private fun buildSelfSignedX509(
        commonName: String,
        publicKeySpki: ByteArray,
        privateKey: PrivateKey
    ): ByteArray {
        val version = byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) // [0] EXPLICIT INTEGER 2 (v3)
        val serialBytes = ByteArray(16).also {
            SecureRandom().nextBytes(it)
            it[0] = (it[0].toInt() and 0x7F).toByte()
            if (it[0].toInt() == 0) it[0] = 0x01
        }
        val serial = derTlv(0x02, serialBytes)

        // ecdsa-with-SHA256: 1.2.840.10045.4.3.2
        val sigAlg = derSequence(
            byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
        )

        // CN=<commonName>
        val cnAttr = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), // OID 2.5.4.3
            derTlv(0x0C, commonName.toByteArray(StandardCharsets.UTF_8)) // UTF8String
        )
        val name = derSequence(derTlv(0x31, cnAttr))

        val now = System.currentTimeMillis() - 60_000L
        val tenYears = now + 10L * 365L * 24L * 3600L * 1000L
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val validity = derSequence(
            derTlv(0x17, fmt.format(Date(now)).toByteArray(StandardCharsets.US_ASCII)),
            derTlv(0x17, fmt.format(Date(tenYears)).toByteArray(StandardCharsets.US_ASCII))
        )

        // BasicConstraints: OID 2.5.29.19, critical=true, value=SEQUENCE{} (CA:FALSE)
        val extBasic = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13),
            byteArrayOf(0x01, 0x01, 0xFF.toByte()),
            derTlv(0x04, derSequence())
        )
        // ExtKeyUsage: OID 2.5.29.37, value=SEQUENCE { serverAuth (1.3.6.1.5.5.7.3.1), clientAuth (1.3.6.1.5.5.7.3.2) }
        val ekuSeq = derSequence(
            byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01),
            byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02)
        )
        val extEku = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x25),
            derTlv(0x04, ekuSeq)
        )
        val extensions = derTlv(0xA3, derSequence(extBasic, extEku))

        val tbs = derSequence(version, serial, sigAlg, name, validity, name, publicKeySpki, extensions)

        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(tbs)
        val sigBytes = sig.sign()

        val bitString = derTlv(0x03, byteArrayOf(0x00) + sigBytes)
        return derSequence(tbs, sigAlg, bitString)
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return derTlv(0x30, out.toByteArray())
    }

    private fun derTlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = value.size
        when {
            len < 128 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len shr 16) and 0xFF)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(value)
        return out.toByteArray()
    }
}
