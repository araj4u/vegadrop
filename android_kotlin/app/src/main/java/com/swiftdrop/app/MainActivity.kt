package com.swiftdrop.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.swiftdrop.app.crypto.CertChangeAlert
import com.swiftdrop.app.crypto.DeviceIdentityManager
import com.swiftdrop.app.crypto.TrustedPeer
import com.swiftdrop.app.discovery.DualDiscoveryManager
import com.swiftdrop.app.model.IncomingState
import com.swiftdrop.app.model.PeerDevice
import com.swiftdrop.app.model.TransferHistoryItem
import com.swiftdrop.app.server.HttpTransferServer
import com.swiftdrop.app.transfer.FileSender
import com.swiftdrop.app.ui.AppThemeMode
import com.swiftdrop.app.ui.LocalGlassPalette
import com.swiftdrop.app.ui.SwiftDropScreen
import com.swiftdrop.app.ui.SwiftDropTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {

    companion object {
        @Volatile
        var isAlive: Boolean = false
            private set
    }

    private val prefs by lazy { getSharedPreferences("swiftdrop_prefs", Context.MODE_PRIVATE) }

    private val deviceId: String by lazy {
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    private var deviceNameState by mutableStateOf("")
    private var themeModeState by mutableStateOf(AppThemeMode.AUTO)
    private var isReceiveModeState by mutableStateOf(false)
    private var pendingSharedUris by mutableStateOf<List<Uri>>(emptyList())
    private var targetPeerForPicker: PeerDevice? = null
    private var historyState by mutableStateOf<List<TransferHistoryItem>>(emptyList())
    private var lastRecordedIncomingKey: String? = null
    private var incomingStartMs: Long? = null
    private var lastIncomingMode: String = "Wi-Fi"
    private var perfTuningState by mutableStateOf(true)
    private var wifiStreamCountState by mutableIntStateOf(6)
    private var bufferSizeMbState by mutableIntStateOf(2)
    private var autoAcceptAllState by mutableStateOf(false)
    private var outgoingPairState by mutableStateOf<Pair<PeerDevice, FileSender.PairStartInfo>?>(null)
    private var benchmarkDialogTitle by mutableStateOf<String?>(null)
    private var benchmarkDialogBody by mutableStateOf<String?>(null)
    private var sendPickerPeerState by mutableStateOf<PeerDevice?>(null)
    private var installedAppsState by mutableStateOf<List<com.swiftdrop.app.model.InstalledAppItem>>(emptyList())
    private var loadingAppsState by mutableStateOf(false)

    private lateinit var identityManager: DeviceIdentityManager
    private lateinit var server: HttpTransferServer
    private lateinit var discovery: DualDiscoveryManager
    private lateinit var fileSender: FileSender

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val peer = targetPeerForPicker
        targetPeerForPicker = null
        if (peer != null && uris.isNotEmpty()) {
            sendUrisToPeer(peer, uris)
        }
    }

    private val mediaPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        val peer = targetPeerForPicker
        targetPeerForPicker = null
        if (peer != null && uris.isNotEmpty()) {
            sendUrisToPeer(peer, uris)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestMaxRefreshRate()
        requestRuntimePermissions()

        deviceNameState = prefs.getString("device_name", null)
            ?: Build.MODEL.ifBlank { "Android Device" }
        themeModeState = when (prefs.getString("theme_mode", "auto")) {
            "light" -> AppThemeMode.LIGHT
            "dark" -> AppThemeMode.DARK
            else -> AppThemeMode.AUTO
        }

        identityManager = DeviceIdentityManager(applicationContext, deviceId)
        fileSender = FileSender(
            context = applicationContext,
            identityManager = identityManager,
            controlPortProvider = { server.wifiPort },
            controlTlsPortProvider = { server.tlsWifiPort }
        )
        discovery = DualDiscoveryManager(
            context = applicationContext,
            scope = lifecycleScope,
            localId = deviceId,
            deviceNameProvider = { deviceNameState },
            tlsEnabledProvider = { true },
            tlsPortProvider = { server.tlsWifiPort }
        )
        server = HttpTransferServer(
            context = applicationContext,
            scope = lifecycleScope,
            deviceId = deviceId,
            deviceNameProvider = { deviceNameState },
            isReceiveModeProvider = { isReceiveModeState },
            identityManager = identityManager,
            onRemoteCancel = { fileSender.cancel() },
            onRemotePause = { paused -> fileSender.setPaused(paused, notifyRemote = false) },
            onRemoteRoleChanged = { isReceive ->
                runOnUiThread {
                    setReceiveMode(isReceive, notifyRemote = false)
                }
            },
            onRemoteClipboard = { text ->
                runOnUiThread {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("VegaDrop", text))
                    Toast.makeText(this@MainActivity, "Clipboard received & copied", Toast.LENGTH_SHORT).show()
                }
            },
            isUsbRemoteIp = { ip -> discovery.isUsbRemoteIp(ip) }
        )

        val wifiPort = server.start()
        discovery.start(wifiPort)
        perfTuningState = true
        fileSender.perfTuningEnabled = true
        server.perfTuningEnabled = true
        wifiStreamCountState = 6
        fileSender.wifiStreamCount = 6
        bufferSizeMbState = 2
        server.bufferSizeMb = 2
        fileSender.tlsEnabled = true
        fileSender.allowUnencryptedLegacy = false
        server.tlsEnabled = true
        server.allowUnencryptedLegacy = false
        autoAcceptAllState = prefs.getBoolean("auto_accept_all", false)
        server.autoAcceptAll = autoAcceptAllState
        isAlive = true
        val initialReceive = intent?.getBooleanExtra(
            com.swiftdrop.app.service.VegaDropTileService.EXTRA_RECEIVE_MODE,
            prefs.getBoolean(com.swiftdrop.app.service.VegaDropTileService.KEY_RECEIVE_MODE, false)
        ) ?: false
        setReceiveMode(initialReceive, notifyRemote = false)
        registerTileReceiver()
        loadHistory()
        observeIncomingForHistoryAndClipboard()
        observePeersForInitialRoleSync()
        observeTransferNotifications()
        lifecycleScope.launch {
            discovery.transportEvents.collect { message ->
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
        handleShareIntent(intent)

        setContent {
            SwiftDropTheme(themeMode = themeModeState) {
                val isDark = LocalGlassPalette.current.isDark
                val view = LocalView.current
                if (!view.isInEditMode) {
                    SideEffect {
                        val controller = WindowCompat.getInsetsController(window, view)
                        controller.isAppearanceLightStatusBars = !isDark
                        controller.isAppearanceLightNavigationBars = !isDark
                    }
                }
                val peers by discovery.peers.collectAsStateWithLifecycle()
                val wifiReady by discovery.wifiReady.collectAsStateWithLifecycle()
                val adbConnected by discovery.adbConnected.collectAsStateWithLifecycle()
                val transportPref by discovery.transportPreference.collectAsStateWithLifecycle()
                val outgoing by fileSender.outgoing.collectAsStateWithLifecycle()
                val incoming by server.incomingState.collectAsStateWithLifecycle()
                val pendingIncomingPair by server.pendingPairing.collectAsStateWithLifecycle()
                val pendingOffer by server.pendingTransferOffer.collectAsStateWithLifecycle()
                val trustedPeers by identityManager.trustedPeers.collectAsStateWithLifecycle()
                val certChangeAlert by identityManager.certChangeAlert.collectAsStateWithLifecycle()

                SwiftDropScreen(
                    deviceName = deviceNameState,
                    onRenameDevice = { newName ->
                        deviceNameState = newName
                        prefs.edit().putString("device_name", newName).apply()
                        discovery.updateDeviceName(server.wifiPort)
                    },
                    themeMode = themeModeState,
                    onSelectThemeMode = { next ->
                        themeModeState = next
                        val key = when (next) {
                            AppThemeMode.LIGHT -> "light"
                            AppThemeMode.DARK -> "dark"
                            AppThemeMode.AUTO -> "auto"
                        }
                        prefs.edit().putString("theme_mode", key).apply()
                    },
                    wifiReady = wifiReady,
                    adbConnected = adbConnected,
                    transportPreference = transportPref,
                    onSelectTransport = { discovery.setTransportPreference(it) },
                    isReceiveMode = isReceiveModeState,
                    onSelectReceiveMode = { receive ->
                        if (isReceiveModeState != receive) {
                            setReceiveMode(receive, notifyRemote = true)
                        }
                    },
                    peers = peers,
                    outgoingTransfer = outgoing,
                    incomingState = incoming,
                    pendingSharedCount = pendingSharedUris.size,
                    onClearShared = { pendingSharedUris = emptyList() },
                    onPeerClick = { peer ->
                        if (identityManager.findPeerByDeviceId(peer.id) == null) {
                            lifecycleScope.launch {
                                Toast.makeText(this@MainActivity, "Starting secure pairing with ${peer.name}...", Toast.LENGTH_SHORT).show()
                                val res = fileSender.startPairing(peer, deviceId, deviceNameState)
                                res.onSuccess { info ->
                                    outgoingPairState = peer to info
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, err.message ?: "Pairing failed", Toast.LENGTH_LONG).show()
                                }
                            }
                        } else if (pendingSharedUris.isNotEmpty()) {
                            val toSend = pendingSharedUris
                            pendingSharedUris = emptyList()
                            sendUrisToPeer(peer, toSend)
                        } else {
                            sendPickerPeerState = peer
                        }
                    },
                    sendPickerPeer = sendPickerPeerState,
                    onDismissSendPicker = { sendPickerPeerState = null },
                    onPickMedia = { peer ->
                        sendPickerPeerState = null
                        targetPeerForPicker = peer
                        mediaPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                        )
                    },
                    onPickFiles = { peer ->
                        sendPickerPeerState = null
                        targetPeerForPicker = peer
                        filePickerLauncher.launch(arrayOf("*/*"))
                    },
                    onLoadInstalledApps = { loadInstalledApps() },
                    installedApps = installedAppsState,
                    loadingApps = loadingAppsState,
                    onSendApps = { peer, apps ->
                        sendPickerPeerState = null
                        sendInstalledAppsToPeer(peer, apps)
                    },
                    onSendClipboardToPeer = { peer ->
                        sendPickerPeerState = null
                        sendClipboardToPeer(peer)
                    },
                    onTogglePause = { fileSender.togglePause() },
                    onCancelOutgoing = { fileSender.cancel() },
                    onOpenReceivedFile = { completed ->
                        openCompletedFile(completed)
                    },
                    onTogglePauseIncoming = { server.togglePauseIncoming() },
                    onCancelIncoming = { server.cancelIncoming() },
                    onDismissIncoming = { server.dismissIncoming() },
                    onUsbTileClick = {
                        if (!adbConnected) {
                            openUsbTetheringSettings()
                        }
                    },
                    historyItems = historyState,
                    onSendClipboard = { sendClipboardToFirstPeer() },
                    onClearHistory = { clearHistory() },
                    onOpenHistoryItem = { item -> openHistoryItem(item) },
                    perfTuning = perfTuningState,
                    onTogglePerfTuning = {
                        val next = !perfTuningState
                        perfTuningState = next
                        fileSender.perfTuningEnabled = next
                        server.perfTuningEnabled = next
                        prefs.edit().putBoolean("perf_tuning", next).apply()
                    },
                    wifiStreamCount = wifiStreamCountState,
                    onSelectStreamCount = { count ->
                        val clamped = count.coerceIn(1, 8)
                        wifiStreamCountState = clamped
                        fileSender.wifiStreamCount = clamped
                        prefs.edit().putInt("wifi_stream_count", clamped).apply()
                    },
                    bufferSizeMb = bufferSizeMbState,
                    onSelectBufferSizeMb = { mb ->
                        val clamped = mb.coerceIn(1, 4)
                        bufferSizeMbState = clamped
                        server.bufferSizeMb = clamped
                        prefs.edit().putInt("buffer_size_mb", clamped).apply()
                    },
                    onRunBenchmark = { sizeMb -> runNetworkBenchmark(sizeMb) },
                    autoAcceptAll = autoAcceptAllState,
                    onSelectAutoAcceptAll = { all ->
                        autoAcceptAllState = all
                        server.autoAcceptAll = all
                        prefs.edit().putBoolean("auto_accept_all", all).apply()
                    },
                    trustedPeers = trustedPeers,
                    onUnpairPeer = { peerId -> identityManager.unpairPeer(peerId) },
                    onToggleAutoAccept = { peerId, enabled -> identityManager.setAutoAccept(peerId, enabled) },
                    pendingIncomingPair = pendingIncomingPair,
                    onRespondIncomingPair = { fp, accept -> server.confirmPairing(fp, accept) },
                    outgoingPairInfo = outgoingPairState?.second,
                    onConfirmOutgoingPair = { accept ->
                        val cur = outgoingPairState
                        outgoingPairState = null
                        if (accept && cur != null) {
                            lifecycleScope.launch {
                                val res = fileSender.confirmPairing(cur.first, cur.second.peerCertSha256, deviceId, deviceNameState)
                                res.onSuccess {
                                    Toast.makeText(this@MainActivity, "Paired with ${cur.first.name}", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(this@MainActivity, err.message ?: "Pairing declined", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    pendingTransferOffer = pendingOffer,
                    onRespondTransferOffer = { transferId, accept, autoAccept ->
                        server.respondTransferOffer(transferId, accept, autoAccept)
                    },
                    certChangeAlert = certChangeAlert,
                    onDismissCertAlert = { identityManager.dismissCertChangeAlert() },
                    benchmarkDialogTitle = benchmarkDialogTitle,
                    benchmarkDialogBody = benchmarkDialogBody,
                    onDismissBenchmarkDialog = {
                        benchmarkDialogTitle = null
                        benchmarkDialogBody = null
                    },
                    onRefreshDevices = {
                        discovery.refresh(server.wifiPort)
                        Toast.makeText(this, "Refreshing devices...", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(com.swiftdrop.app.service.VegaDropTileService.EXTRA_RECEIVE_MODE)) {
            val reqReceive = intent.getBooleanExtra(
                com.swiftdrop.app.service.VegaDropTileService.EXTRA_RECEIVE_MODE,
                isReceiveModeState
            )
            setReceiveMode(reqReceive, notifyRemote = true)
        }
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        isAlive = false
        runCatching { unregisterReceiver(tileToggleReceiver) }
        super.onDestroy()
        discovery.stop()
        server.stop()
    }

    private val tileToggleReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                com.swiftdrop.app.service.VegaDropTileService.ACTION_RECEIVER_TOGGLED -> {
                    val next = intent.getBooleanExtra(
                        com.swiftdrop.app.service.VegaDropTileService.EXTRA_RECEIVE_MODE,
                        isReceiveModeState
                    )
                    setReceiveMode(next, notifyRemote = true)
                }
                com.swiftdrop.app.service.PerfTransferService.ACTION_NOTIF_PAUSE -> {
                    if (fileSender.outgoing.value != null) {
                        fileSender.togglePause()
                    } else if (server.incomingState.value is IncomingState.Receiving) {
                        server.togglePauseIncoming()
                    }
                }
                com.swiftdrop.app.service.PerfTransferService.ACTION_NOTIF_CANCEL -> {
                    if (fileSender.outgoing.value != null) {
                        fileSender.cancel()
                    } else if (server.incomingState.value is IncomingState.Receiving) {
                        server.cancelIncoming()
                    }
                }
            }
        }
    }

    private fun registerTileReceiver() {
        val filter = android.content.IntentFilter().apply {
            addAction(com.swiftdrop.app.service.VegaDropTileService.ACTION_RECEIVER_TOGGLED)
            addAction(com.swiftdrop.app.service.PerfTransferService.ACTION_NOTIF_PAUSE)
            addAction(com.swiftdrop.app.service.PerfTransferService.ACTION_NOTIF_CANCEL)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(tileToggleReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(tileToggleReceiver, filter)
        }
    }

    private fun setReceiveMode(receive: Boolean, notifyRemote: Boolean) {
        isReceiveModeState = receive
        prefs.edit().putBoolean(com.swiftdrop.app.service.VegaDropTileService.KEY_RECEIVE_MODE, receive).apply()
        com.swiftdrop.app.service.VegaDropTileService.requestSync(this)
        if (notifyRemote) {
            notifyPeersRole(peerIsReceive = !receive)
        }
    }

    private fun observeTransferNotifications() {
        fun formatNotifEta(remBytes: Long, speedMBps: Double, isPaused: Boolean): String {
            if (isPaused) return "Paused"
            if (speedMBps <= 0.05 || remBytes <= 0L) return "--"
            val sec = (remBytes / (speedMBps * 1024.0 * 1024.0)).toLong().coerceAtLeast(1L)
            return when {
                sec < 60L -> "${sec}s left"
                sec < 3600L -> "${sec / 60L}m ${sec % 60L}s left"
                else -> "${sec / 3600L}h ${(sec % 3600L) / 60L}m left"
            }
        }
        fun shortFileName(name: String): String {
            return if (name.length <= 32) name else name.take(29) + "…"
        }
        lifecycleScope.launch {
            fileSender.outgoing.collect { out ->
                if (out != null) {
                    val pct = (out.progress * 100).toInt()
                    val rem = (out.totalBytes - out.bytesSent).coerceAtLeast(0L)
                    val modeText = when {
                        out.usbSpeedMBps > 0.05 && out.wifiSpeedMBps > 0.05 ->
                            "Wi-Fi ${"%.1f".format(out.wifiSpeedMBps)} + USB ${"%.1f".format(out.usbSpeedMBps)}"
                        out.usbSpeedMBps > 0.05 -> "USB"
                        else -> "Wi-Fi"
                    }
                    val eta = formatNotifEta(rem, out.speedMBps, out.isPaused)
                    val title = if (out.isPaused) {
                        "Paused · $pct%"
                    } else {
                        "Sending · ${"%.1f".format(out.speedMBps)} MB/s"
                    }
                    val detail = if (out.isPaused) {
                        modeText
                    } else {
                        "$pct% · $eta · $modeText"
                    }
                    val shortText = if (out.isPaused) "Paused" else "$pct%"
                    com.swiftdrop.app.service.PerfTransferService.updateProgress(
                        context = this@MainActivity,
                        title = title,
                        detail = detail,
                        subText = shortFileName(out.fileName),
                        shortText = shortText,
                        progressPct = pct,
                        isSending = true,
                        isPaused = out.isPaused,
                        force = out.isPaused
                    )
                }
            }
        }
        lifecycleScope.launch {
            server.incomingState.collect { inc ->
                if (inc is IncomingState.Receiving) {
                    val pct = (inc.progress * 100).toInt()
                    val rem = (inc.totalBytes - inc.bytesReceived).coerceAtLeast(0L)
                    val modeText = when {
                        inc.hasUsb && inc.hasWifi ->
                            "Wi-Fi ${"%.1f".format(inc.wifiSpeedMBps)} + USB ${"%.1f".format(inc.usbSpeedMBps)}"
                        inc.hasUsb -> "USB"
                        else -> "Wi-Fi"
                    }
                    val eta = formatNotifEta(rem, inc.speedMBps, inc.isPaused)
                    val title = if (inc.isPaused) {
                        "Paused · $pct%"
                    } else {
                        "Receiving · ${"%.1f".format(inc.speedMBps)} MB/s"
                    }
                    val detail = if (inc.isPaused) {
                        modeText
                    } else {
                        "$pct% · $eta · $modeText"
                    }
                    val shortText = if (inc.isPaused) "Paused" else "$pct%"
                    com.swiftdrop.app.service.PerfTransferService.updateProgress(
                        context = this@MainActivity,
                        title = title,
                        detail = detail,
                        subText = shortFileName(inc.fileName),
                        shortText = shortText,
                        progressPct = pct,
                        isSending = false,
                        isPaused = inc.isPaused,
                        force = inc.isPaused
                    )
                }
            }
        }
    }

    private fun requestMaxRefreshRate() {
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

        val maxMode = currentDisplay.supportedModes.maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply {
            preferredDisplayModeId = maxMode.modeId
            preferredRefreshRate = maxOf(120f, maxMode.refreshRate)
        }
    }

    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val extracted = when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(uri)
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
                }
            }

            else -> emptyList()
        }

        if (extracted.isNotEmpty()) {
            pendingSharedUris = extracted
        }
    }

    private fun sendUrisToPeer(peer: PeerDevice, uris: List<Uri>) {
        lifecycleScope.launch {
            val pref = discovery.transportPreference.value
            val (usbPeer, wifiPeer) = discovery.getTransports(peer.id)
            val startMs = System.currentTimeMillis()
            val result = if (pref == com.swiftdrop.app.model.TransportPreference.DUAL && usbPeer != null && wifiPeer != null) {
                fileSender.sendFilesDual(usbPeer, wifiPeer, uris)
            } else {
                fileSender.sendFiles(peer, uris)
            }
            val durMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            result.onSuccess {
                if (!fileSender.wasCancelled) {
                    val itemsMeta = uris.map { uri -> uri to queryDisplayNameAndSize(uri) }
                    val totalBytes = itemsMeta.sumOf { it.second.second }
                    val mbps = if (totalBytes > 0L) {
                        (totalBytes / (1024.0 * 1024.0)) / (durMs / 1000.0)
                    } else null
                    val modeTag = if (pref == com.swiftdrop.app.model.TransportPreference.DUAL && usbPeer != null && wifiPeer != null) {
                        "Dual"
                    } else if (peer.transport == com.swiftdrop.app.model.TransportType.USB_ADB) {
                        "USB"
                    } else {
                        "Wi-Fi"
                    }
                    for ((uri, meta) in itemsMeta) {
                        val (name, size) = meta
                        recordHistory(
                            TransferHistoryItem(
                                fileName = name,
                                sizeBytes = size,
                                isOutgoing = true,
                                peerName = peer.name,
                                timestampMillis = System.currentTimeMillis(),
                                uriString = uri.toString(),
                                mimeType = contentResolver.getType(uri) ?: "*/*",
                                durationMs = durMs,
                                speedMBps = mbps,
                                details = modeTag
                            )
                        )
                    }
                }
                val msg = if (fileSender.wasCancelled) {
                    "File transfer cancelled"
                } else {
                    "Sent ${uris.size} file(s) to ${peer.name}"
                }
                Toast.makeText(
                    this@MainActivity,
                    msg,
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                val msg = if (fileSender.wasCancelled) {
                    "File transfer cancelled"
                } else {
                    "Send failed: ${err.message}"
                }
                Toast.makeText(
                    this@MainActivity,
                    msg,
                    if (fileSender.wasCancelled) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private val initialRoleSyncedPeers = mutableSetOf<String>()

    private fun observePeersForInitialRoleSync() {
        lifecycleScope.launch {
            discovery.peers.collect { list ->
                val currentIds = list.map { it.id }.toSet()
                initialRoleSyncedPeers.retainAll(currentIds)
                for (peer in list) {
                    if (peer.id !in initialRoleSyncedPeers && identityManager.findPeerByDeviceId(peer.id) != null) {
                        initialRoleSyncedPeers.add(peer.id)
                        if (peer.isReceiveMode == isReceiveModeState && deviceId < peer.id) {
                            notifyPeersRole(peerIsReceive = !isReceiveModeState)
                        }
                    }
                }
            }
        }
    }

    private fun notifyPeersRole(peerIsReceive: Boolean) {
        val modeStr = if (peerIsReceive) "receive" else "send"
        val currentPeers = discovery.peers.value
        val targets = linkedMapOf<String, PeerDevice>()
        for (peer in currentPeers) {
            targets["${peer.host}:${peer.port}"] = peer
            val (usbPeer, wifiPeer) = discovery.getTransports(peer.id)
            if (usbPeer != null) targets["${usbPeer.host}:${usbPeer.port}"] = usbPeer
            if (wifiPeer != null) targets["${wifiPeer.host}:${wifiPeer.port}"] = wifiPeer
        }
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            for (target in targets.values) {
                runCatching { fileSender.sendRoleSignal(target, peerIsReceive) }
            }
        }
    }

    private fun openUsbTetheringSettings() {
        Toast.makeText(
            this,
            "Turn on USB tethering for fast cable transfer",
            Toast.LENGTH_LONG
        ).show()
        val tetherIntent = Intent().apply {
            component = ComponentName(
                "com.android.settings",
                "com.android.settings.TetherSettings"
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching {
            startActivity(tetherIntent)
            true
        }.getOrDefault(false)
        if (!opened) {
            runCatching {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
        }
    }

    private fun openCompletedFile(completed: IncomingState.Completed) {
        val uri = completed.uri ?: return
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, completed.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(viewIntent, "Open ${completed.fileName}"))
        }.onFailure {
            Toast.makeText(this, "No app found to open ${completed.fileName}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadHistory() {
        val raw = prefs.getString("transfer_history", null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        TransferHistoryItem(
                            fileName = obj.optString("fileName", "File"),
                            sizeBytes = obj.optLong("sizeBytes", 0L),
                            isOutgoing = obj.optBoolean("isOutgoing", false),
                            peerName = obj.optString("peerName", "Device"),
                            timestampMillis = obj.optLong("timestampMillis", 0L),
                            uriString = obj.optString("uriString").takeIf { it.isNotEmpty() },
                            mimeType = obj.optString("mimeType", "*/*"),
                            durationMs = if (obj.has("durationMs")) obj.optLong("durationMs") else null,
                            speedMBps = if (obj.has("speedMBps")) obj.optDouble("speedMBps") else null,
                            details = obj.optString("details").takeIf { it.isNotEmpty() }
                        )
                    )
                }
            }
            historyState = list
        }
    }

    private fun recordHistory(item: TransferHistoryItem) {
        val updated = (listOf(item) + historyState).take(30)
        historyState = updated
        runCatching {
            val arr = JSONArray()
            for (entry in updated) {
                arr.put(
                    JSONObject().apply {
                        put("fileName", entry.fileName)
                        put("sizeBytes", entry.sizeBytes)
                        put("isOutgoing", entry.isOutgoing)
                        put("peerName", entry.peerName)
                        put("timestampMillis", entry.timestampMillis)
                        put("uriString", entry.uriString ?: "")
                        put("mimeType", entry.mimeType)
                        if (entry.durationMs != null) put("durationMs", entry.durationMs)
                        if (entry.speedMBps != null) put("speedMBps", entry.speedMBps)
                        if (entry.details != null) put("details", entry.details)
                    }
                )
            }
            prefs.edit().putString("transfer_history", arr.toString()).apply()
        }
    }

    private fun clearHistory() {
        historyState = emptyList()
        prefs.edit().remove("transfer_history").apply()
    }

    private fun observeIncomingForHistoryAndClipboard() {
        lifecycleScope.launch {
            server.incomingState.collect { state ->
                if (state is IncomingState.Receiving) {
                    if (incomingStartMs == null) {
                        incomingStartMs = System.currentTimeMillis()
                    }
                    lastIncomingMode = when {
                        state.hasUsb && state.hasWifi -> "Dual"
                        state.hasUsb -> "USB"
                        else -> "Wi-Fi"
                    }
                } else if (state is IncomingState.Completed) {
                    val key = "${state.fileName}:${state.totalBytes}:${state.uri}"
                    if (key != lastRecordedIncomingKey) {
                        lastRecordedIncomingKey = key
                        val nowMs = System.currentTimeMillis()
                        val durMs = incomingStartMs?.let { (nowMs - it).coerceAtLeast(1L) }
                        incomingStartMs = null
                        val mbps = if (durMs != null && state.totalBytes > 0L) {
                            (state.totalBytes / (1024.0 * 1024.0)) / (durMs / 1000.0)
                        } else null
                        val senderName = discovery.peers.value.firstOrNull()?.name ?: "Device"
                        recordHistory(
                            TransferHistoryItem(
                                fileName = state.fileName,
                                sizeBytes = state.totalBytes,
                                isOutgoing = false,
                                peerName = senderName,
                                timestampMillis = nowMs,
                                uriString = state.uri?.toString(),
                                mimeType = state.mimeType,
                                durationMs = durMs,
                                speedMBps = mbps,
                                details = lastIncomingMode
                            )
                        )
                        if (state.fileName.startsWith("swiftdrop_clipboard_") &&
                            state.fileName.endsWith(".txt") &&
                            state.uri != null
                        ) {
                            copyIncomingClipboardUri(state.uri)
                        }
                    }
                } else {
                    incomingStartMs = null
                }
            }
        }
    }

    private fun copyIncomingClipboardUri(uri: Uri) {
        runCatching {
            val text = contentResolver.openInputStream(uri)?.use { stream ->
                val bytes = stream.readBytes()
                if (bytes.size <= 262144) bytes.toString(Charsets.UTF_8) else null
            } ?: return
            if (text.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SwiftDrop", text))
                Toast.makeText(this, "Clipboard text received & copied", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sendClipboardToFirstPeer() {
        val peer = discovery.peers.value.firstOrNull()
        if (peer == null) {
            Toast.makeText(this, "No nearby device connected", Toast.LENGTH_SHORT).show()
            return
        }
        sendClipboardToPeer(peer)
    }

    private fun sendClipboardToPeer(peer: PeerDevice) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val res = fileSender.sendClipboard(peer, text)
            if (res.isSuccess) {
                Toast.makeText(this@MainActivity, "Clipboard sent to ${peer.name}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Clipboard send failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadInstalledApps() {
        if (loadingAppsState || installedAppsState.isNotEmpty()) return
        loadingAppsState = true
        lifecycleScope.launch(Dispatchers.IO) {
            val pm = packageManager
            val apps = runCatching {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .asSequence()
                    .filter { info ->
                        info.packageName != packageName &&
                            (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                    }
                    .mapNotNull { info ->
                        val f = File(info.sourceDir)
                        if (!f.exists()) return@mapNotNull null
                        val label = pm.getApplicationLabel(info)?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
                            ?: info.packageName
                        com.swiftdrop.app.model.InstalledAppItem(
                            name = label,
                            packageName = info.packageName,
                            apkPath = info.sourceDir,
                            sizeBytes = f.length(),
                            icon = runCatching { pm.getApplicationIcon(info) }.getOrNull()
                        )
                    }
                    .sortedBy { it.name.lowercase() }
                    .toList()
            }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                installedAppsState = apps
                loadingAppsState = false
            }
        }
    }

    private fun sendInstalledAppsToPeer(peer: PeerDevice, apps: List<com.swiftdrop.app.model.InstalledAppItem>) {
        if (apps.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val uris = apps.mapNotNull { app ->
                runCatching {
                    val safeName = app.name.replace(Regex("[^a-zA-Z0-9._ -]"), "_").trim().ifEmpty { app.packageName }
                    val dest = File(cacheDir, "$safeName.apk")
                    File(app.apkPath).copyTo(dest, overwrite = true)
                    Uri.fromFile(dest)
                }.getOrNull()
            }
            if (uris.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    sendUrisToPeer(peer, uris)
                }
            }
        }
    }

    private fun runNetworkBenchmark(sizeMb: Int) {
        val target = discovery.peers.value.firstOrNull()
        if (target == null) {
            Toast.makeText(this, "Connect a device first to run Network Test", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(
            this,
            "Running Network Test (1-stream, ${wifiStreamCountState}-stream, $sizeMb MB file)...",
            Toast.LENGTH_SHORT
        ).show()
        lifecycleScope.launch {
            runCatching {
                val m1 = fileSender.runNetworkTest(target, streams = 1)
                val mN = fileSender.runNetworkTest(target, streams = wifiStreamCountState)
                val benchFile = File(cacheDir, "swiftdrop_net_bench_${sizeMb}mb.bin")
                var fileMbps = 0.0
                var benchElapsedMs = 0L
                try {
                    withContext(Dispatchers.IO) {
                        benchFile.outputStream().use { out ->
                            val block = ByteArray(1024 * 1024)
                            repeat(sizeMb) { out.write(block) }
                        }
                    }
                    val startMs = System.currentTimeMillis()
                    val res = fileSender.sendFiles(target, listOf(Uri.fromFile(benchFile)))
                    res.getOrThrow()
                    benchElapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    fileMbps = sizeMb.toDouble() / (benchElapsedMs / 1000.0)
                } finally {
                    runCatching { if (benchFile.exists()) benchFile.delete() }
                }
                val summary = "1S=${"%.1f".format(m1)} | ${wifiStreamCountState}S=${"%.1f".format(mN)} | ${sizeMb}MB=${"%.1f".format(fileMbps)} MB/s"
                recordHistory(
                    TransferHistoryItem(
                        fileName = "Network Test ($sizeMb MB)",
                        sizeBytes = sizeMb.toLong() * 1024L * 1024L,
                        isOutgoing = true,
                        peerName = "${target.name} (${target.transport.badgeLabel})",
                        timestampMillis = System.currentTimeMillis(),
                        durationMs = benchElapsedMs,
                        speedMBps = fileMbps,
                        details = "$summary · ${if (perfTuningState) "PERF" else "STD"}"
                    )
                )
                benchmarkDialogTitle = "Network Test (${target.transport.badgeLabel})"
                benchmarkDialogBody =
                    "1-Stream: ${"%.1f".format(m1)} MB/s\n" +
                    "${wifiStreamCountState}-Stream: ${"%.1f".format(mN)} MB/s\n" +
                    "$sizeMb MB File: ${"%.1f".format(fileMbps)} MB/s (${"%.1f".format(benchElapsedMs / 1000.0)}s)\n\n" +
                    "Saved to Transfer History."
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    "Network Test failed: ${err.message ?: "unknown"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            return (f.name.ifBlank { "File" }) to (if (f.exists()) f.length() else 0L)
        }
        var name = uri.lastPathSegment ?: "File"
        var size = 0L
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    private fun openHistoryItem(item: TransferHistoryItem) {
        val uriStr = item.uriString ?: return
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(viewIntent, "Open ${item.fileName}"))
        }.onFailure {
            Toast.makeText(this, "Unable to open ${item.fileName}", Toast.LENGTH_SHORT).show()
        }
    }
}
