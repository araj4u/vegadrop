package com.swiftdrop.app.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.swiftdrop.app.model.PeerDevice
import com.swiftdrop.app.model.TransportPreference
import com.swiftdrop.app.model.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Dual-transport peer discovery:
 * 1. ADB reverse tunnel probe on http://127.0.0.1:53318/info every 2s
 * 2. Wi-Fi mDNS via NsdManager + MulticastLock for _swiftdrop._tcp.
 * Deduplicates peers by ID, preferring USB • ADB over Wi-Fi.
 */
class DualDiscoveryManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localId: String,
    private val deviceNameProvider: () -> String,
    private val tlsEnabledProvider: () -> Boolean = { false },
    private val tlsPortProvider: () -> Int = { 0 }
) {
    companion object {
        const val SERVICE_TYPE = "_swiftdrop._tcp."
        const val WINDOWS_ADB_PORT = 53318
        const val UDP_BEACON_PORT = 53319
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val adbPeers = ConcurrentHashMap<String, PeerDevice>()
    private val usbTetherPeers = ConcurrentHashMap<String, PeerDevice>()
    private val mdnsPeers = ConcurrentHashMap<String, PeerDevice>()
    private val beaconLastSeen = ConcurrentHashMap<String, Long>()
    private val usbTetherLastSeen = ConcurrentHashMap<String, Long>()
    private val serviceNameToPeerId = ConcurrentHashMap<String, String>()
    private val localUsbPrefixes = ConcurrentHashMap.newKeySet<String>()

    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private val _adbConnected = MutableStateFlow(false)
    val adbConnected: StateFlow<Boolean> = _adbConnected.asStateFlow()

    private val _wifiReady = MutableStateFlow(false)
    val wifiReady: StateFlow<Boolean> = _wifiReady.asStateFlow()

    private val _transportPreference = MutableStateFlow(TransportPreference.DUAL)
    val transportPreference: StateFlow<TransportPreference> = _transportPreference.asStateFlow()

    private val _transportEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val transportEvents: SharedFlow<String> = _transportEvents.asSharedFlow()

    private val availabilityLock = Any()
    private var hasInitializedAvailability = false
    private var prevWifiAvail = false
    private var prevUsbAvail = false

    fun setTransportPreference(pref: TransportPreference) {
        _transportPreference.value = pref
        publishMergedPeers()
    }

    fun getTransports(peerId: String): Pair<PeerDevice?, PeerDevice?> {
        return (adbPeers[peerId] ?: usbTetherPeers[peerId]) to mdnsPeers[peerId]
    }

    fun isUsbRemoteIp(ip: String): Boolean =
        isFromUsbSubnet(ip) || usbTetherPeers.values.any { it.host == ip }

    private var adbProbeJob: Job? = null
    private var udpListenJob: Job? = null
    private var udpBroadcastJob: Job? = null
    private var udpSocket: DatagramSocket? = null
    private var currentWifiPort: Int = 0
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    fun start(wifiPort: Int) {
        currentWifiPort = wifiPort
        _wifiReady.value = hasActiveWifiInterface()
        publishMergedPeers()
        registerWifiCallback()
        startAdbProbe()
        startMdns(wifiPort)
        startUdpBeacon(wifiPort)
    }

    private fun registerWifiCallback() {
        unregisterWifiCallback()
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _wifiReady.value = true
                    publishMergedPeers()
                    if (currentWifiPort > 0) {
                        scope.launch(Dispatchers.IO) {
                            stopMdns()
                            startMdns(currentWifiPort)
                        }
                    }
                }

                override fun onLost(network: Network) {
                    val stillUp = hasActiveWifiInterface()
                    _wifiReady.value = stillUp
                    if (!stillUp) {
                        mdnsPeers.clear()
                        beaconLastSeen.clear()
                        publishMergedPeers()
                    }
                }
            }
            cm.registerNetworkCallback(req, cb)
            wifiCallback = cb
        }
    }

    private fun unregisterWifiCallback() {
        val cb = wifiCallback ?: return
        wifiCallback = null
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.unregisterNetworkCallback(cb)
        }
    }

    fun updateDeviceName(wifiPort: Int) {
        currentWifiPort = wifiPort
        unregisterService()
        registerService(wifiPort)
        _wifiReady.value = hasActiveWifiInterface()
    }

    fun refresh(wifiPort: Int) {
        currentWifiPort = wifiPort
        _wifiReady.value = hasActiveWifiInterface()
        if (!_wifiReady.value) {
            mdnsPeers.clear()
        }
        stopMdns()
        startMdns(wifiPort)
        udpListenJob?.cancel()
        udpBroadcastJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        startUdpBeacon(wifiPort)
        publishMergedPeers()
    }

    private fun hasActiveWifiInterface(): Boolean {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                @Suppress("DEPRECATION")
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network)
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        return true
                    }
                }
            }
        }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            for (iface in ifaces) {
                val lower = iface.name.lowercase()
                if (!iface.isUp || iface.isLoopback) continue
                if (lower.startsWith("wlan") || lower.contains("wifi")) {
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    fun stop() {
        unregisterWifiCallback()
        adbProbeJob?.cancel()
        adbProbeJob = null
        udpListenJob?.cancel()
        udpBroadcastJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        stopMdns()
    }

    private fun startAdbProbe() {
        adbProbeJob?.cancel()
        adbProbeJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val peer = probeAdbWindows()
                if (peer != null) {
                    adbPeers.clear()
                    adbPeers[peer.id] = peer
                    _adbConnected.value = true
                } else {
                    adbPeers.clear()
                    _adbConnected.value = usbTetherPeers.isNotEmpty()
                }
                publishMergedPeers()
                delay(800L)
            }
        }
    }

    private fun probeAdbWindows(): PeerDevice? {
        return try {
            val conn = (URL("http://127.0.0.1:$WINDOWS_ADB_PORT/info").openConnection() as HttpURLConnection).apply {
                connectTimeout = 800
                readTimeout = 800
                requestMethod = "GET"
            }
            conn.use { c ->
                if (c.responseCode != 200) return null
                val body = c.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                val json = JSONObject(body)
                val id = json.optString("id")
                if (id.isBlank() || id == localId) return null
                PeerDevice(
                    id = id,
                    name = json.optString("name", "Windows PC"),
                    platform = json.optString("platform", "windows"),
                    host = "127.0.0.1",
                    port = WINDOWS_ADB_PORT,
                    transport = TransportType.USB_ADB,
                    tlsEnabled = json.optBoolean("tlsEnabled", false),
                    tlsPort = json.optInt("adbTlsPort", 53328),
                    allowLegacy = json.optBoolean("allowLegacy", false),
                    isReceiveMode = json.optBoolean("isReceive", false)
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchInfoJson(host: String, port: Int): JSONObject? {
        return try {
            val conn = (URL("http://$host:$port/info").openConnection() as HttpURLConnection).apply {
                connectTimeout = 600
                readTimeout = 600
                requestMethod = "GET"
            }
            conn.use { c ->
                if (c.responseCode != 200) return null
                val body = c.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                JSONObject(body)
            }
        } catch (_: Exception) {
            null
        }
    }

    private inline fun <T> HttpURLConnection.use(block: (HttpURLConnection) -> T): T {
        return try {
            block(this)
        } finally {
            disconnect()
        }
    }

    private fun startMdns(port: Int) {
        runCatching {
            multicastLock = wifiManager.createMulticastLock("swiftdrop_mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(mode, "swiftdrop_high_perf").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        registerService(port)
        startDiscovery()
    }

    private fun stopMdns() {
        runCatching {
            discoveryListener?.let { nsdManager.stopServiceDiscovery(it) }
        }
        discoveryListener = null
        unregisterService()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
        _wifiReady.value = false
    }

    private fun registerService(port: Int) {
        if (port <= 0) return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "SwiftDrop-${localId.take(6)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("id", localId)
            setAttribute("name", deviceNameProvider())
            setAttribute("platform", "android")
            setAttribute("tlsEnabled", tlsEnabledProvider().toString())
            setAttribute("tlsPort", tlsPortProvider().toString())
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                _wifiReady.value = hasActiveWifiInterface()
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                _wifiReady.value = false
            }
            override fun onServiceUnregistered(arg0: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterService() {
        registrationListener?.let { listener ->
            runCatching { nsdManager.unregisterService(listener) }
        }
        registrationListener = null
    }

    private fun startDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _wifiReady.value = hasActiveWifiInterface()
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_swiftdrop")) return
                if (service.serviceName == "SwiftDrop-${localId.take(6)}") return
                resolveService(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val lostId = serviceNameToPeerId.remove(service.serviceName)
                if (lostId != null) {
                    mdnsPeers.remove(lostId)
                    publishMergedPeers()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _wifiReady.value = false
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveService(serviceInfo: NsdServiceInfo) {
        runCatching {
            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host?.hostAddress ?: return
                    val port = info.port
                    if (port <= 0) return

                    val attrs = info.attributes
                    val idBytes = attrs["id"]
                    val nameBytes = attrs["name"]
                    val platformBytes = attrs["platform"]

                    val peerId = idBytes?.toString(StandardCharsets.UTF_8)
                        ?: info.serviceName
                    if (peerId == localId) return

                    val peerName = nameBytes?.toString(StandardCharsets.UTF_8)
                        ?: info.serviceName
                    val platform = platformBytes?.toString(StandardCharsets.UTF_8)
                        ?: "windows"

                    val remoteInfo = fetchInfoJson(host, port)
                    val peerTlsEnabled = remoteInfo?.optBoolean("tlsEnabled", false)
                        ?: (attrs["tlsEnabled"]?.toString(StandardCharsets.UTF_8) == "true")
                    val peerTlsPort = remoteInfo?.optInt("tlsPort", 0)
                        ?: attrs["tlsPort"]?.toString(StandardCharsets.UTF_8)?.toIntOrNull()
                        ?: 0
                    val peerAllowLegacy = remoteInfo?.optBoolean("allowLegacy", false) ?: false
                    val peerIsReceive = remoteInfo?.optBoolean("isReceive", false) ?: false

                    serviceNameToPeerId[info.serviceName] = peerId
                    if (isFromUsbSubnet(host)) {
                        usbTetherLastSeen[peerId] = System.currentTimeMillis()
                        usbTetherPeers[peerId] = PeerDevice(
                            id = peerId,
                            name = peerName,
                            platform = platform,
                            host = host,
                            port = port,
                            transport = TransportType.USB_ADB,
                            tlsEnabled = peerTlsEnabled,
                            tlsPort = peerTlsPort,
                            allowLegacy = peerAllowLegacy,
                            isReceiveMode = peerIsReceive
                        )
                        _adbConnected.value = true
                    } else {
                        mdnsPeers[peerId] = PeerDevice(
                            id = peerId,
                            name = peerName,
                            platform = platform,
                            host = host,
                            port = port,
                            transport = TransportType.WIFI_MDNS,
                            tlsEnabled = peerTlsEnabled,
                            tlsPort = peerTlsPort,
                            allowLegacy = peerAllowLegacy,
                            isReceiveMode = peerIsReceive
                        )
                    }
                    publishMergedPeers()
                }
            })
        }
    }

    private fun isUsbTetherInterface(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.contains("wlan") ||
            lower.contains("ap") ||
            lower.contains("p2p") ||
            lower.contains("rmnet") ||
            lower.contains("ccmni") ||
            lower.contains("tun") ||
            lower == "lo") {
            return false
        }
        return lower.contains("rndis") ||
            lower.contains("usb") ||
            lower.contains("ncm") ||
            lower.contains("ecm")
    }

    private fun isFromUsbSubnet(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return localUsbPrefixes.contains("${parts[0]}.${parts[1]}.${parts[2]}")
    }

    private fun startUdpBeacon(port: Int) {
        if (port <= 0) return
        udpListenJob?.cancel()
        udpBroadcastJob?.cancel()
        runCatching { udpSocket?.close() }

        val sock = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(java.net.InetSocketAddress(UDP_BEACON_PORT))
            }
        }.getOrNull() ?: return
        udpSocket = sock

        udpListenJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            while (isActive && !sock.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                    val json = JSONObject(text)
                    val id = json.optString("id")
                    val peerPort = json.optInt("port", 0)
                    val host = packet.address?.hostAddress
                    if (id.isBlank() || id == localId || peerPort <= 0 || host.isNullOrBlank()) continue

                    val name = json.optString("name", host)
                    val platform = json.optString("platform", "windows")
                    val link = json.optString("link", "")
                    val isUsb = link == "usb" || isFromUsbSubnet(host)

                    val existingPeer = if (isUsb) usbTetherPeers[id] else mdnsPeers[id]
                    val remoteInfo = if (existingPeer == null || existingPeer.tlsPort == 0 || existingPeer.port != peerPort) {
                        fetchInfoJson(host, peerPort)
                    } else {
                        null
                    }
                    val peerTlsEnabled = remoteInfo?.optBoolean("tlsEnabled", false)
                        ?: existingPeer?.tlsEnabled
                        ?: false
                    val peerTlsPort = remoteInfo?.optInt("tlsPort", 0)
                        ?: existingPeer?.tlsPort
                        ?: 0
                    val peerAllowLegacy = remoteInfo?.optBoolean("allowLegacy", false)
                        ?: existingPeer?.allowLegacy
                        ?: false
                    val peerIsReceive = remoteInfo?.optBoolean("isReceive", false)
                        ?: existingPeer?.isReceiveMode
                        ?: false

                    if (isUsb) {
                        usbTetherLastSeen[id] = System.currentTimeMillis()
                        usbTetherPeers[id] = PeerDevice(
                            id = id,
                            name = name,
                            platform = platform,
                            host = host,
                            port = peerPort,
                            transport = TransportType.USB_ADB,
                            tlsEnabled = peerTlsEnabled,
                            tlsPort = peerTlsPort,
                            allowLegacy = peerAllowLegacy,
                            isReceiveMode = peerIsReceive
                        )
                        _adbConnected.value = true
                    } else {
                        beaconLastSeen[id] = System.currentTimeMillis()
                        mdnsPeers[id] = PeerDevice(
                            id = id,
                            name = name,
                            platform = platform,
                            host = host,
                            port = peerPort,
                            transport = TransportType.WIFI_MDNS,
                            tlsEnabled = peerTlsEnabled,
                            tlsPort = peerTlsPort,
                            allowLegacy = peerAllowLegacy,
                            isReceiveMode = peerIsReceive
                        )
                        _wifiReady.value = hasActiveWifiInterface()
                    }
                    publishMergedPeers()
                } catch (_: Exception) {
                    if (sock.isClosed) break
                }
            }
        }

        udpBroadcastJob = scope.launch(Dispatchers.IO) {
            while (isActive && !sock.isClosed) {
                try {
                    val wifiActive = hasActiveWifiInterface()
                    if (_wifiReady.value != wifiActive) {
                        _wifiReady.value = wifiActive
                        if (!wifiActive) {
                            mdnsPeers.clear()
                        }
                        publishMergedPeers()
                    }
                    val wifiPayload = JSONObject().apply {
                        put("id", localId)
                        put("name", deviceNameProvider())
                        put("platform", "android")
                        put("port", currentWifiPort)
                        put("link", "wifi")
                    }.toString().toByteArray(StandardCharsets.UTF_8)

                    val usbPayload = JSONObject().apply {
                        put("id", localId)
                        put("name", deviceNameProvider())
                        put("platform", "android")
                        put("port", currentWifiPort)
                        put("link", "usb")
                    }.toString().toByteArray(StandardCharsets.UTF_8)

                    val wifiTargets = LinkedHashSet<InetAddress>()
                    val usbTargets = LinkedHashSet<InetAddress>()
                    wifiTargets += InetAddress.getByName("255.255.255.255")
                    localUsbPrefixes.clear()

                    runCatching {
                        val ifaces = NetworkInterface.getNetworkInterfaces()
                        while (ifaces.hasMoreElements()) {
                            val iface = ifaces.nextElement()
                            if (!iface.isUp || iface.isLoopback) continue
                            val isUsb = isUsbTetherInterface(iface.name)
                            for (ia in iface.interfaceAddresses) {
                                val hostAddr = ia.address?.hostAddress
                                if (isUsb && hostAddr != null) {
                                    val parts = hostAddr.split('.')
                                    if (parts.size == 4) {
                                        localUsbPrefixes += "${parts[0]}.${parts[1]}.${parts[2]}"
                                    }
                                }
                                ia.broadcast?.let { bcast ->
                                    if (isUsb) usbTargets += bcast else wifiTargets += bcast
                                }
                            }
                        }
                    }

                    for (addr in wifiTargets) {
                        runCatching {
                            sock.send(DatagramPacket(wifiPayload, wifiPayload.size, addr, UDP_BEACON_PORT))
                        }
                    }
                    for (addr in usbTargets) {
                        runCatching {
                            sock.send(DatagramPacket(usbPayload, usbPayload.size, addr, UDP_BEACON_PORT))
                        }
                    }

                    val cutoff = System.currentTimeMillis() - 4_000L
                    var changed = false
                    val it = beaconLastSeen.entries.iterator()
                    while (it.hasNext()) {
                        val entry = it.next()
                        if (entry.value < cutoff) {
                            it.remove()
                            if (!serviceNameToPeerId.containsValue(entry.key)) {
                                mdnsPeers.remove(entry.key)
                                changed = true
                            }
                        }
                    }
                    val usbIt = usbTetherLastSeen.entries.iterator()
                    while (usbIt.hasNext()) {
                        val entry = usbIt.next()
                        if (entry.value < cutoff) {
                            usbIt.remove()
                            usbTetherPeers.remove(entry.key)
                            changed = true
                        }
                    }
                    if (changed) {
                        _adbConnected.value = adbPeers.isNotEmpty() || usbTetherPeers.isNotEmpty()
                        publishMergedPeers()
                    }
                } catch (_: Exception) {
                }
                delay(1_000L)
            }
        }
    }

    private fun publishMergedPeers() {
        val usbMap = LinkedHashMap<String, PeerDevice>()
        usbMap.putAll(usbTetherPeers)
        usbMap.putAll(adbPeers)

        val wifiAvail = _wifiReady.value || mdnsPeers.isNotEmpty()
        val usbAvail = _adbConnected.value || usbMap.isNotEmpty()

        synchronized(availabilityLock) {
            if (!hasInitializedAvailability) {
                when {
                    wifiAvail && usbAvail -> _transportPreference.value = TransportPreference.DUAL
                    wifiAvail -> _transportPreference.value = TransportPreference.WIFI_ONLY
                    usbAvail -> _transportPreference.value = TransportPreference.USB_ONLY
                }
                prevWifiAvail = wifiAvail
                prevUsbAvail = usbAvail
                hasInitializedAvailability = true
            } else if (wifiAvail != prevWifiAvail || usbAvail != prevUsbAvail) {
                val wasSingle = (prevWifiAvail != prevUsbAvail) && (prevWifiAvail || prevUsbAvail)
                when {
                    wifiAvail && usbAvail -> _transportPreference.value = TransportPreference.DUAL
                    wifiAvail -> _transportPreference.value = TransportPreference.WIFI_ONLY
                    usbAvail -> _transportPreference.value = TransportPreference.USB_ONLY
                }
                val message = when {
                    wifiAvail && usbAvail && wasSingle ->
                        "⚡ Fusion mode activated — USB + Wi-Fi combined"
                    prevUsbAvail && !usbAvail ->
                        if (wifiAvail) "🔌 USB disconnected — switched to Wi-Fi" else "🔌 USB disconnected"
                    prevWifiAvail && !wifiAvail ->
                        if (usbAvail) "📶 Wi-Fi disconnected — switched to USB" else "📶 Wi-Fi disconnected"
                    else -> null
                }
                if (message != null) {
                    _transportEvents.tryEmit(message)
                }
                prevWifiAvail = wifiAvail
                prevUsbAvail = usbAvail
            }
        }

        val merged = LinkedHashMap<String, PeerDevice>()
        when (_transportPreference.value) {
            TransportPreference.DUAL -> {
                for ((id, peer) in mdnsPeers) merged[id] = peer
                for ((id, peer) in usbMap) {
                    merged[id] = if (mdnsPeers.containsKey(id)) {
                        peer.copy(transport = TransportType.DUAL)
                    } else {
                        peer
                    }
                }
            }
            TransportPreference.USB_ONLY -> {
                for ((id, peer) in usbMap) merged[id] = peer
            }
            TransportPreference.WIFI_ONLY -> {
                for ((id, peer) in mdnsPeers) merged[id] = peer
            }
        }
        _peers.value = merged.values.sortedWith(
            compareBy<PeerDevice> { it.transport != TransportType.USB_ADB }.thenBy { it.name.lowercase() }
        )
    }
}
