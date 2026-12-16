package com.swiftdrop.app.ui

import android.view.SoundEffectConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.ui.window.Dialog
import com.swiftdrop.app.crypto.CertChangeAlert
import com.swiftdrop.app.crypto.DeviceIdentityManager
import com.swiftdrop.app.crypto.TrustedPeer
import com.swiftdrop.app.server.HttpTransferServer
import com.swiftdrop.app.transfer.FileSender
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swiftdrop.app.model.IncomingState
import com.swiftdrop.app.model.OutgoingTransfer
import com.swiftdrop.app.model.PeerDevice
import com.swiftdrop.app.model.TransportPreference
import com.swiftdrop.app.model.TransferHistoryItem
import com.swiftdrop.app.model.TransportType
import androidx.compose.material3.TextButton
import androidx.compose.ui.window.Dialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SwiftDropScreen(
    deviceName: String,
    onRenameDevice: (String) -> Unit,
    themeMode: AppThemeMode = AppThemeMode.AUTO,
    onSelectThemeMode: (AppThemeMode) -> Unit = {},
    wifiReady: Boolean,
    adbConnected: Boolean,
    transportPreference: TransportPreference,
    onSelectTransport: (TransportPreference) -> Unit,
    isReceiveMode: Boolean = false,
    onSelectReceiveMode: (Boolean) -> Unit = {},
    peers: List<PeerDevice>,
    outgoingTransfer: OutgoingTransfer?,
    incomingState: IncomingState,
    pendingSharedCount: Int,
    onClearShared: () -> Unit,
    onPeerClick: (PeerDevice) -> Unit,
    onTogglePause: () -> Unit,
    onCancelOutgoing: () -> Unit,
    onOpenReceivedFile: (IncomingState.Completed) -> Unit,
    onTogglePauseIncoming: () -> Unit = {},
    onCancelIncoming: () -> Unit,
    onDismissIncoming: () -> Unit,
    onUsbTileClick: () -> Unit = {},
    historyItems: List<TransferHistoryItem> = emptyList(),
    onSendClipboard: () -> Unit = {},
    onClearHistory: () -> Unit = {},
    onOpenHistoryItem: (TransferHistoryItem) -> Unit = {},
    perfTuning: Boolean = true,
    onTogglePerfTuning: () -> Unit = {},
    wifiStreamCount: Int = 6,
    onSelectStreamCount: (Int) -> Unit = {},
    bufferSizeMb: Int = 2,
    onSelectBufferSizeMb: (Int) -> Unit = {},
    onRunBenchmark: (Int) -> Unit = {},
    autoAcceptAll: Boolean = false,
    onSelectAutoAcceptAll: (Boolean) -> Unit = {},
    trustedPeers: List<TrustedPeer> = emptyList(),
    onUnpairPeer: (String) -> Unit = {},
    onToggleAutoAccept: (String, Boolean) -> Unit = { _, _ -> },
    pendingIncomingPair: HttpTransferServer.PendingPairing? = null,
    onRespondIncomingPair: (String, Boolean) -> Unit = { _, _ -> },
    outgoingPairInfo: FileSender.PairStartInfo? = null,
    onConfirmOutgoingPair: (Boolean) -> Unit = {},
    pendingTransferOffer: HttpTransferServer.PendingTransferOffer? = null,
    onRespondTransferOffer: (String, Boolean, Boolean) -> Unit = { _, _, _ -> },
    certChangeAlert: CertChangeAlert? = null,
    onDismissCertAlert: () -> Unit = {},
    benchmarkDialogTitle: String? = null,
    benchmarkDialogBody: String? = null,
    onDismissBenchmarkDialog: () -> Unit = {},
    onRefreshDevices: () -> Unit = {},
    sendPickerPeer: PeerDevice? = null,
    onDismissSendPicker: () -> Unit = {},
    onPickMedia: (PeerDevice) -> Unit = {},
    onPickFiles: (PeerDevice) -> Unit = {},
    onLoadInstalledApps: () -> Unit = {},
    installedApps: List<com.swiftdrop.app.model.InstalledAppItem> = emptyList(),
    loadingApps: Boolean = false,
    onSendApps: (PeerDevice, List<com.swiftdrop.app.model.InstalledAppItem>) -> Unit = { _, _ -> },
    onSendClipboardToPeer: (PeerDevice) -> Unit = {}
) {
    val palette = LocalGlassPalette.current
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showTrustedDevicesDialog by remember { mutableStateOf(false) }
    var showAboutScreen by remember { mutableStateOf(false) }
    var activeInfoSheet by remember { mutableStateOf<TransportInfoKind?>(null) }
    var showAppsPickerDialog by remember { mutableStateOf(false) }
    var selectedAppPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var appSearchQuery by remember { mutableStateOf("") }
    var offerAutoAcceptChecked by remember(pendingTransferOffer?.transferId) { mutableStateOf(false) }
    val playTap = {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        view.playSoundEffect(SoundEffectConstants.CLICK)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.backgroundBase)
    ) {
        StaticAmbientBackdrop(modifier = Modifier.fillMaxSize())

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            TopControlGlassCard(
                deviceName = deviceName,
                onRenameDevice = onRenameDevice,
                themeMode = themeMode,
                onSelectThemeMode = {
                    playTap()
                    onSelectThemeMode(it)
                },
                wifiReady = wifiReady,
                adbConnected = adbConnected,
                transportPreference = transportPreference,
                onSelectTransport = {
                    playTap()
                    onSelectTransport(it)
                },
                isReceiveMode = isReceiveMode,
                onUsbTileClick = {
                    playTap()
                    onUsbTileClick()
                },
                historyCount = historyItems.size,
                onOpenHistory = {
                    playTap()
                    showHistoryDialog = true
                },
                onSendClipboard = {
                    playTap()
                    onSendClipboard()
                },
                perfTuning = perfTuning,
                onTogglePerfTuning = {
                    playTap()
                    onTogglePerfTuning()
                },
                wifiStreamCount = wifiStreamCount,
                onSelectStreamCount = {
                    playTap()
                    onSelectStreamCount(it)
                },
                bufferSizeMb = bufferSizeMb,
                onSelectBufferSizeMb = {
                    playTap()
                    onSelectBufferSizeMb(it)
                },
                onRunBenchmark = { sizeMb ->
                    playTap()
                    onRunBenchmark(sizeMb)
                },
                autoAcceptAll = autoAcceptAll,
                onSelectAutoAcceptAll = { all ->
                    playTap()
                    onSelectAutoAcceptAll(all)
                },
                trustedCount = trustedPeers.size,
                onOpenTrustedDevices = {
                    playTap()
                    showTrustedDevicesDialog = true
                },
                onOpenAbout = {
                    playTap()
                    showAboutScreen = true
                },
                onOpenTransportInfo = { kind ->
                    playTap()
                    activeInfoSheet = kind
                },
                onRefreshDevices = {
                    playTap()
                    onRefreshDevices()
                }
            )

            Spacer(modifier = Modifier.height(10.dp))

            AnimatedVisibility(visible = pendingSharedCount > 0) {
                PendingShareBanner(
                    count = pendingSharedCount,
                    onClear = onClearShared,
                    modifier = Modifier.padding(bottom = 12.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                if (peers.isEmpty()) {
                    EmptyRadarStage(
                        title = if (isReceiveMode) {
                            if (incomingState is IncomingState.Receiving) {
                                "Receiving File…"
                            } else {
                                "Ready to Receive"
                            }
                        } else {
                            "Scanning for nearby devices…"
                        },
                        subtitle = if (isReceiveMode) {
                            "Waiting for incoming files over Wi-Fi or USB"
                        } else {
                            "Connect via USB cable or the same Wi-Fi"
                        },
                        accentOverride = if (isReceiveMode) palette.successTint else null,
                        modifier = Modifier
                            .fillMaxSize()
                            .preferredFrameRate(FrameRateCategory.High)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(20.dp)
                    ) {
                        peers.forEach { peer ->
                            val transfer = outgoingTransfer?.takeIf { it.peerId == peer.id }
                            Peer3DCircularOrb(
                                peer = peer,
                                transfer = transfer,
                                incomingReceiving = incomingState as? IncomingState.Receiving,
                                isReceiveMode = isReceiveMode,
                                onClick = {
                                    playTap()
                                    if (!isReceiveMode) onPeerClick(peer)
                                },
                                onTogglePause = {
                                    playTap()
                                    onTogglePause()
                                },
                                onCancel = {
                                    playTap()
                                    onCancelOutgoing()
                                }
                            )
                        }
                    }
                }
            }

            val isTransferring = outgoingTransfer != null || incomingState is IncomingState.Receiving
            AnimatedVisibility(
                visible = !isTransferring,
                enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
                exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 })
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    SendReceiveSlidingPill(
                        isReceiveMode = isReceiveMode,
                        onSelectReceiveMode = {
                            playTap()
                            onSelectReceiveMode(it)
                        }
                    )
                }
            }

            AnimatedVisibility(
                visible = incomingState !is IncomingState.Hidden,
                enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut()
            ) {
                IncomingGlassToast(
                    state = incomingState,
                    onOpen = onOpenReceivedFile,
                    onTogglePause = onTogglePauseIncoming,
                    onCancel = onCancelIncoming,
                    onDismiss = onDismissIncoming,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
        }

        if (benchmarkDialogTitle != null && benchmarkDialogBody != null) {
        AlertDialog(
            onDismissRequest = onDismissBenchmarkDialog,
            title = { Text(text = benchmarkDialogTitle) },
            text = { Text(text = benchmarkDialogBody) },
            confirmButton = {
                TextButton(onClick = onDismissBenchmarkDialog) {
                    Text("OK")
                }
            }
        )
    }

    if (certChangeAlert != null) {
        AlertDialog(
            onDismissRequest = onDismissCertAlert,
            title = { Text("Security Warning: Certificate Changed", color = Color(0xFFD32F2F)) },
            text = {
                Text(
                    "${certChangeAlert.deviceName} presented a different certificate than the pinned one.\n\n" +
                        "Expected: ${DeviceIdentityManager.shortFp(certChangeAlert.expectedSha256)}\n" +
                        "Received: ${DeviceIdentityManager.shortFp(certChangeAlert.actualSha256)}\n\n" +
                        "This could indicate a MITM attack or an app reinstall. Transfers are blocked until you unpair and re-pair."
                )
            },
            confirmButton = {
                TextButton(onClick = { onUnpairPeer(certChangeAlert.deviceId) }) {
                    Text("Unpair Device", color = Color(0xFFD32F2F))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissCertAlert) {
                    Text("Dismiss")
                }
            }
        )
    }

    val activePair = pendingIncomingPair?.let {
        Triple(it.deviceName, it.peerCertSha256, it.sasCode) to true
    } ?: outgoingPairInfo?.let {
        Triple(it.deviceName, it.peerCertSha256, it.sasCode) to false
    }
    if (activePair != null) {
        val (pairTuple, isIncoming) = activePair
        val (peerName, peerFp, sasCode) = pairTuple
        Dialog(
            onDismissRequest = {
                if (isIncoming) onRespondIncomingPair(peerFp, false) else onConfirmOutgoingPair(false)
            }
        ) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = if (palette.isDark) Color(0xF01B1D26) else Color(0xF7FFFFFF),
                border = BorderStroke(
                    1.dp,
                    if (palette.isDark) Color.White.copy(alpha = 0.22f) else Color.Black.copy(alpha = 0.08f)
                ),
                shadowElevation = 18.dp
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(palette.accent.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Text(
                        text = "Verify Pairing Code",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Text(
                        text = "Confirm that $peerName displays this exact 6-digit code:",
                        fontSize = 13.sp,
                        color = palette.textSecondary
                    )
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = palette.accent.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.3f))
                    ) {
                        Text(
                            text = sasCode,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 3.sp,
                            color = palette.accent,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                        )
                    }
                    Text(
                        text = "Cert SHA-256: ${DeviceIdentityManager.shortFp(peerFp)}",
                        fontSize = 11.sp,
                        color = palette.textSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (isIncoming) onRespondIncomingPair(peerFp, false) else onConfirmOutgoingPair(false)
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text("Cancel", fontWeight = FontWeight.SemiBold)
                        }
                        Button(
                            onClick = {
                                if (isIncoming) onRespondIncomingPair(peerFp, true) else onConfirmOutgoingPair(true)
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text("Pair", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    if (pendingTransferOffer != null) {
        val offer = pendingTransferOffer
        val sizeStr = if (offer.totalBytes >= 1024L * 1024L) {
            String.format("%.2f MB", offer.totalBytes / (1024.0 * 1024.0))
        } else {
            String.format("%.1f KB", offer.totalBytes / 1024.0)
        }
        Dialog(
            onDismissRequest = { onRespondTransferOffer(offer.transferId, false, false) }
        ) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = if (palette.isDark) Color(0xF01B1D26) else Color(0xF7FFFFFF),
                border = BorderStroke(
                    1.dp,
                    if (palette.isDark) Color.White.copy(alpha = 0.22f) else Color.Black.copy(alpha = 0.08f)
                ),
                shadowElevation = 20.dp
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(palette.accent.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Incoming Transfer",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = palette.textPrimary
                            )
                            Text(
                                text = "From ${offer.peerDeviceName} • TLS 1.3",
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (palette.isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f),
                        border = BorderStroke(
                            1.dp,
                            if (palette.isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.06f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = offer.primaryFileName,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary
                            )
                            Text(
                                text = "$sizeStr • ${offer.fileCount} file${if (offer.fileCount > 1) "s" else ""}",
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (offerAutoAcceptChecked) {
                            palette.accent.copy(alpha = 0.14f)
                        } else if (palette.isDark) {
                            Color.White.copy(alpha = 0.05f)
                        } else {
                            Color.Black.copy(alpha = 0.03f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (offerAutoAcceptChecked) palette.accent.copy(alpha = 0.45f)
                            else if (palette.isDark) Color.White.copy(alpha = 0.12f)
                            else Color.Black.copy(alpha = 0.07f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { offerAutoAcceptChecked = !offerAutoAcceptChecked }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = "Auto-Save from ${offer.peerDeviceName}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = "Save future files without asking",
                                    fontSize = 11.sp,
                                    color = palette.textSecondary
                                )
                            }
                            Switch(
                                checked = offerAutoAcceptChecked,
                                onCheckedChange = { offerAutoAcceptChecked = it }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onRespondTransferOffer(offer.transferId, false, false) },
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.2.dp, Color(0xFFE53935).copy(alpha = 0.55f)),
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                        ) {
                            Text(
                                text = "Cancel",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFE53935)
                            )
                        }
                        Button(
                            onClick = {
                                onRespondTransferOffer(offer.transferId, true, offerAutoAcceptChecked)
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                        ) {
                            Text(
                                text = "Accept",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }

    activeInfoSheet?.let { infoKind ->
        ModalBottomSheet(
            onDismissRequest = { activeInfoSheet = null },
            containerColor = if (palette.isDark) Color(0xFF1C1D22) else Color.White,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 28.dp)
            ) {
                TransportModeExplanationContent(kind = infoKind, showHeader = true)
            }
        }
    }

    if (showAboutScreen) {
        AboutScreen(onBack = { showAboutScreen = false })
        return
    }

    if (showTrustedDevicesDialog) {
        Dialog(onDismissRequest = { showTrustedDevicesDialog = false }) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp),
                shape = RoundedCornerShape(24.dp),
                color = if (palette.isDark) Color(0xFF1E1F24) else Color(0xFFF9FAFC),
                border = BorderStroke(
                    0.9.dp,
                    if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White
                )
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(palette.accent.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Security,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Trusted Devices (${trustedPeers.size})",
                            color = palette.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { showTrustedDevicesDialog = false }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close",
                                tint = palette.textSecondary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    if (trustedPeers.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "No paired devices yet.\nTap a nearby device to pair securely.",
                                color = palette.textSecondary,
                                fontSize = 13.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            items(trustedPeers) { tp ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (palette.isDark) Color(0xFF27282E) else Color.White)
                                        .border(
                                            0.7.dp,
                                            if (palette.isDark) Color.White.copy(alpha = 0.12f)
                                            else Color.Black.copy(alpha = 0.06f),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = tp.deviceName,
                                            color = palette.textPrimary,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = DeviceIdentityManager.shortFp(tp.certSha256),
                                            color = palette.textSecondary,
                                            fontSize = 11.sp
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(
                                                    if (tp.autoAccept) palette.successTint.copy(alpha = 0.16f)
                                                    else (if (palette.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f))
                                                )
                                                .border(
                                                    0.8.dp,
                                                    if (tp.autoAccept) palette.successTint.copy(alpha = 0.50f)
                                                    else palette.textSecondary.copy(alpha = 0.25f),
                                                    CircleShape
                                                )
                                                .clickable { onToggleAutoAccept(tp.deviceId, !tp.autoAccept) }
                                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                text = if (tp.autoAccept) "Auto-accept ON" else "Auto-accept OFF",
                                                color = if (tp.autoAccept) palette.successTint else palette.textSecondary,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(Color(0xFFFF453A).copy(alpha = 0.14f))
                                            .border(0.8.dp, Color(0xFFFF453A).copy(alpha = 0.40f), CircleShape)
                                            .clickable { onUnpairPeer(tp.deviceId) }
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = "Unpair",
                                            color = Color(0xFFFF453A),
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (sendPickerPeer != null && !showAppsPickerDialog) {
        Dialog(onDismissRequest = onDismissSendPicker) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = if (palette.isDark) Color(0xFF1E1F24) else Color(0xFFF9FAFC),
                border = BorderStroke(
                    0.9.dp,
                    if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White
                )
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(palette.accent.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ArrowUpward,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Send to ${sendPickerPeer.name}",
                                color = palette.textPrimary,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Choose what you want to share",
                                color = palette.textSecondary,
                                fontSize = 11.5.sp
                            )
                        }
                        IconButton(onClick = onDismissSendPicker) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close",
                                tint = palette.textSecondary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    val pickerItems = listOf(
                        Triple("Media", Icons.Rounded.PhotoLibrary, Color(0xFF0A84FF)) to { onPickMedia(sendPickerPeer) },
                        Triple("Files", Icons.Rounded.InsertDriveFile, Color(0xFF30D158)) to { onPickFiles(sendPickerPeer) },
                        Triple("Apps", Icons.Rounded.Apps, Color(0xFFFF9F0A)) to {
                            selectedAppPackages = emptySet()
                            appSearchQuery = ""
                            onLoadInstalledApps()
                            showAppsPickerDialog = true
                        },
                        Triple("Paste", Icons.Rounded.ContentPaste, Color(0xFFBF5AF2)) to { onSendClipboardToPeer(sendPickerPeer) }
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (rowItems in pickerItems.chunked(2)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                for ((meta, action) in rowItems) {
                                    val (label, iconVec, tintCol) = meta
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(if (palette.isDark) Color(0xFF27282E) else Color.White)
                                            .border(
                                                0.8.dp,
                                                if (palette.isDark) Color.White.copy(alpha = 0.14f)
                                                else Color.Black.copy(alpha = 0.06f),
                                                RoundedCornerShape(18.dp)
                                            )
                                            .clickable {
                                                playTap()
                                                action()
                                            }
                                            .padding(vertical = 16.dp, horizontal = 12.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(42.dp)
                                                .clip(CircleShape)
                                                .background(tintCol.copy(alpha = 0.16f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = iconVec,
                                                contentDescription = label,
                                                tint = tintCol,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = label,
                                            color = palette.textPrimary,
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAppsPickerDialog && sendPickerPeer != null) {
        Dialog(onDismissRequest = { showAppsPickerDialog = false }) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp),
                shape = RoundedCornerShape(24.dp),
                color = if (palette.isDark) Color(0xFF1E1F24) else Color(0xFFF9FAFC),
                border = BorderStroke(
                    0.9.dp,
                    if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White
                )
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFFF9F0A).copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Apps,
                                contentDescription = null,
                                tint = Color(0xFFFF9F0A),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Select Apps",
                            color = palette.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { showAppsPickerDialog = false }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close",
                                tint = palette.textSecondary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    BasicTextField(
                        value = appSearchQuery,
                        onValueChange = { appSearchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(color = palette.textPrimary, fontSize = 13.5.sp),
                        cursorBrush = SolidColor(palette.accent),
                        decorationBox = { inner ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (palette.isDark) Color(0xFF27282E) else Color.White)
                                    .border(
                                        0.7.dp,
                                        if (palette.isDark) Color.White.copy(alpha = 0.12f)
                                        else Color.Black.copy(alpha = 0.08f),
                                        RoundedCornerShape(12.dp)
                                    )
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = palette.textSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Box(modifier = Modifier.weight(1f)) {
                                    if (appSearchQuery.isEmpty()) {
                                        Text("Search installed apps…", color = palette.textSecondary, fontSize = 13.sp)
                                    }
                                    inner()
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    if (loadingApps) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 36.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = palette.accent, modifier = Modifier.size(28.dp))
                        }
                    } else {
                        val filtered = installedApps.filter {
                            appSearchQuery.isBlank() || it.name.contains(appSearchQuery, ignoreCase = true)
                        }
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .fillMaxWidth()
                        ) {
                            items(filtered, key = { it.packageName }) { app ->
                                val selected = app.packageName in selectedAppPackages
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(
                                            if (selected) palette.accent.copy(alpha = 0.14f)
                                            else if (palette.isDark) Color(0xFF27282E) else Color.White
                                        )
                                        .border(
                                            0.8.dp,
                                            if (selected) palette.accent.copy(alpha = 0.55f)
                                            else if (palette.isDark) Color.White.copy(alpha = 0.10f)
                                            else Color.Black.copy(alpha = 0.06f),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable {
                                            selectedAppPackages = if (selected) {
                                                selectedAppPackages - app.packageName
                                            } else {
                                                selectedAppPackages + app.packageName
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val bmp = remember(app.packageName) {
                                        app.icon?.let { d ->
                                            val w = d.intrinsicWidth.coerceAtLeast(1)
                                            val h = d.intrinsicHeight.coerceAtLeast(1)
                                            val b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                                            val c = android.graphics.Canvas(b)
                                            d.setBounds(0, 0, c.width, c.height)
                                            d.draw(c)
                                            b.asImageBitmap()
                                        }
                                    }
                                    if (bmp != null) {
                                        androidx.compose.foundation.Image(
                                            bitmap = bmp,
                                            contentDescription = app.name,
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Apps,
                                            contentDescription = null,
                                            tint = Color(0xFFFF9F0A),
                                            modifier = Modifier.size(34.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.name,
                                            color = palette.textPrimary,
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = formatBytes(app.sizeBytes),
                                            color = palette.textSecondary,
                                            fontSize = 11.sp
                                        )
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = "Selected",
                                            tint = palette.accent,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    val chosen = installedApps.filter { it.packageName in selectedAppPackages }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(
                                if (chosen.isNotEmpty()) palette.accent
                                else palette.textSecondary.copy(alpha = 0.25f)
                            )
                            .clickable(enabled = chosen.isNotEmpty()) {
                                showAppsPickerDialog = false
                                onSendApps(sendPickerPeer, chosen)
                            }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (chosen.isEmpty()) "Select Apps to Send" else "Send ${chosen.size} App${if (chosen.size == 1) "" else "s"}",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }

    if (showHistoryDialog) {
            HistoryModalDialog(
                items = historyItems,
                onDismiss = { showHistoryDialog = false },
                onClear = onClearHistory,
                onOpenItem = onOpenHistoryItem
            )
        }
    }
}

@Composable
private fun StaticAmbientBackdrop(modifier: Modifier = Modifier) {
    val palette = LocalGlassPalette.current
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val c1 = Offset(w * 0.22f, h * 0.18f)
        val c2 = Offset(w * 0.82f, h * 0.36f)
        val c3 = Offset(w * 0.48f, h * 0.84f)

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(palette.blobPrimary, Color.Transparent),
                center = c1,
                radius = w * 0.65f
            ),
            radius = w * 0.65f,
            center = c1
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(palette.blobSecondary, Color.Transparent),
                center = c2,
                radius = w * 0.60f
            ),
            radius = w * 0.60f,
            center = c2
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(palette.blobTertiary, Color.Transparent),
                center = c3,
                radius = w * 0.65f
            ),
            radius = w * 0.65f,
            center = c3
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TopControlGlassCard(
    deviceName: String,
    onRenameDevice: (String) -> Unit,
    themeMode: AppThemeMode,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    wifiReady: Boolean,
    adbConnected: Boolean,
    transportPreference: TransportPreference,
    onSelectTransport: (TransportPreference) -> Unit,
    isReceiveMode: Boolean,
    onUsbTileClick: () -> Unit,
    historyCount: Int,
    onOpenHistory: () -> Unit,
    onSendClipboard: () -> Unit,
    perfTuning: Boolean,
    onTogglePerfTuning: () -> Unit,
    wifiStreamCount: Int,
    onSelectStreamCount: (Int) -> Unit,
    bufferSizeMb: Int,
    onSelectBufferSizeMb: (Int) -> Unit,
    onRunBenchmark: (Int) -> Unit,
    autoAcceptAll: Boolean,
    onSelectAutoAcceptAll: (Boolean) -> Unit,
    trustedCount: Int,
    onOpenTrustedDevices: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenTransportInfo: (TransportInfoKind) -> Unit,
    onRefreshDevices: () -> Unit
) {
    val palette = LocalGlassPalette.current
    var editing by remember { mutableStateOf(false) }
    var draftName by remember(deviceName) { mutableStateOf(deviceName) }
    var showStreamMenu by remember { mutableStateOf(false) }
    var showBufferMenu by remember { mutableStateOf(false) }
    var showMainMenu by remember { mutableStateOf(false) }
    var menuSection by remember { mutableStateOf("main") }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRoundRect(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            palette.accent.copy(alpha = if (palette.isDark) 0.16f else 0.12f),
                            Color.Transparent
                        ),
                        center = Offset(size.width * 0.5f, size.height * 0.15f),
                        radius = size.maxDimension * 0.75f
                    ),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(34.dp.toPx())
                )
            },
        shape = RoundedCornerShape(30.dp),
        color = palette.glassSurface,
        border = BorderStroke(
            0.85.dp,
            Brush.linearGradient(
                colors = if (palette.isDark) {
                    listOf(
                        Color.White.copy(alpha = 0.42f),
                        palette.accent.copy(alpha = 0.22f),
                        Color.White.copy(alpha = 0.24f)
                    )
                } else {
                    listOf(
                        Color.White,
                        palette.accent.copy(alpha = 0.18f),
                        Color.White.copy(alpha = 0.75f)
                    )
                }
            )
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!isReceiveMode) {
                        Row(
                            modifier = Modifier
                                .height(32.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.verticalGradient(
                                        colors = if (palette.isDark) {
                                            listOf(Color(0xFF2C2D33), Color(0xFF1E1F23))
                                        } else {
                                            listOf(Color(0xFFFFFFFF), Color(0xFFF1F2F6))
                                        }
                                    )
                                )
                                .border(
                                    0.8.dp,
                                    if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White,
                                    CircleShape
                                )
                                .clickable(onClick = onSendClipboard)
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentPaste,
                                contentDescription = "Send Clipboard",
                                tint = palette.textPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(
                            if (autoAcceptAll) {
                                Brush.verticalGradient(
                                    colors = listOf(
                                        palette.successTint.copy(alpha = 0.24f),
                                        palette.successTint.copy(alpha = 0.14f)
                                    )
                                )
                            } else {
                                Brush.verticalGradient(
                                    colors = if (palette.isDark) {
                                        listOf(Color(0xFF2C2D33), Color(0xFF1E1F23))
                                    } else {
                                        listOf(Color(0xFFFFFFFF), Color(0xFFF1F2F6))
                                    }
                                )
                            }
                        )
                        .border(
                            0.85.dp,
                            if (autoAcceptAll) palette.successTint.copy(alpha = 0.65f)
                            else if (palette.isDark) Color.White.copy(alpha = 0.20f) else Color.Black.copy(alpha = 0.10f),
                            CircleShape
                        )
                        .clickable { onSelectAutoAcceptAll(!autoAcceptAll) }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (autoAcceptAll) palette.successTint else palette.textSecondary.copy(alpha = 0.55f))
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Auto-Save",
                        color = if (autoAcceptAll) palette.successTint else palette.textSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Box {
                    Row(
                        modifier = Modifier
                            .height(32.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.verticalGradient(
                                    colors = if (palette.isDark) {
                                        listOf(Color(0xFF2C2D33), Color(0xFF1E1F23))
                                    } else {
                                        listOf(Color(0xFFFFFFFF), Color(0xFFF1F2F6))
                                    }
                                )
                            )
                            .border(
                                0.8.dp,
                                if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White,
                                CircleShape
                            )
                            .clickable {
                                menuSection = "main"
                                showMainMenu = true
                            }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Menu,
                            contentDescription = "Menu",
                            tint = palette.textPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    DropdownMenu(
                        expanded = showMainMenu,
                        onDismissRequest = {
                            showMainMenu = false
                            menuSection = "main"
                        },
                        shape = RoundedCornerShape(22.dp),
                        containerColor = if (palette.isDark) {
                            Color(0xEB1D1E24)
                        } else {
                            Color(0xF2FFFFFF)
                        },
                        tonalElevation = 0.dp,
                        shadowElevation = 14.dp,
                        border = BorderStroke(
                            1.dp,
                            if (palette.isDark) {
                                Color.White.copy(alpha = 0.24f)
                            } else {
                                Color.White
                            }
                        ),
                        modifier = Modifier.animateContentSize(
                            animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing)
                        )
                    ) {
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.History,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            text = {
                                Text(
                                    if (historyCount > 0) "History ($historyCount)" else "History"
                                )
                            },
                            onClick = {
                                showMainMenu = false
                                menuSection = "main"
                                onOpenHistory()
                            }
                        )
                        if (!isReceiveMode) {
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.Speed,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                trailingIcon = {
                                    Icon(
                                        imageVector = if (menuSection == "benchmark") {
                                            Icons.Rounded.ExpandLess
                                        } else {
                                            Icons.Rounded.ExpandMore
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                text = { Text("Benchmark") },
                                onClick = {
                                    menuSection = if (menuSection == "benchmark") "main" else "benchmark"
                                }
                            )
                            AnimatedVisibility(
                                visible = menuSection == "benchmark",
                                enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                                exit = shrinkVertically(tween(160)) + fadeOut(tween(140))
                            ) {
                                Column {
                                    for (sizeMb in listOf(64, 128, 256)) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Rounded.Bolt,
                                                    contentDescription = null,
                                                    modifier = Modifier
                                                        .padding(start = 14.dp)
                                                        .size(16.dp)
                                                )
                                            },
                                            text = { Text("$sizeMb MB", fontSize = 13.sp) },
                                            onClick = {
                                                showMainMenu = false
                                                menuSection = "main"
                                                onRunBenchmark(sizeMb)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        val currentThemeLabel = when (themeMode) {
                            AppThemeMode.AUTO -> "Device"
                            AppThemeMode.LIGHT -> "Light"
                            AppThemeMode.DARK -> "Dark"
                        }
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = when (themeMode) {
                                        AppThemeMode.AUTO -> Icons.Rounded.BrightnessAuto
                                        AppThemeMode.LIGHT -> Icons.Rounded.LightMode
                                        AppThemeMode.DARK -> Icons.Rounded.DarkMode
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            trailingIcon = {
                                Icon(
                                    imageVector = if (menuSection == "theme") {
                                        Icons.Rounded.ExpandLess
                                    } else {
                                        Icons.Rounded.ExpandMore
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            text = { Text("Theme: $currentThemeLabel") },
                            onClick = {
                                menuSection = if (menuSection == "theme") "main" else "theme"
                            }
                        )
                        AnimatedVisibility(
                            visible = menuSection == "theme",
                            enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                            exit = shrinkVertically(tween(160)) + fadeOut(tween(140))
                        ) {
                            Column {
                                val themeOptions = listOf(
                                    AppThemeMode.AUTO to "Device",
                                    AppThemeMode.LIGHT to "Light",
                                    AppThemeMode.DARK to "Dark"
                                )
                                for ((modeOption, title) in themeOptions) {
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                imageVector = when (modeOption) {
                                                    AppThemeMode.AUTO -> Icons.Rounded.BrightnessAuto
                                                    AppThemeMode.LIGHT -> Icons.Rounded.LightMode
                                                    AppThemeMode.DARK -> Icons.Rounded.DarkMode
                                                },
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .padding(start = 14.dp)
                                                    .size(16.dp)
                                            )
                                        },
                                        trailingIcon = if (themeMode == modeOption) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(17.dp)
                                                )
                                            }
                                        } else null,
                                        text = {
                                            Text(
                                                text = title,
                                                fontSize = 13.sp,
                                                fontWeight = if (themeMode == modeOption) FontWeight.Bold else FontWeight.Normal
                                            )
                                        },
                                        onClick = {
                                            showMainMenu = false
                                            menuSection = "main"
                                            onSelectThemeMode(modeOption)
                                        }
                                    )
                                }
                            }
                        }
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = if (autoAcceptAll) palette.successTint else palette.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            trailingIcon = {
                                Text(
                                    text = if (autoAcceptAll) "ON" else "OFF",
                                    color = if (autoAcceptAll) palette.successTint else palette.textSecondary,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            },
                            text = { Text("Auto-Save") },
                            onClick = {
                                showMainMenu = false
                                menuSection = "main"
                                onSelectAutoAcceptAll(!autoAcceptAll)
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Security,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            text = { Text("Trusted Devices ($trustedCount)") },
                            onClick = {
                                showMainMenu = false
                                menuSection = "main"
                                onOpenTrustedDevices()
                            }
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = null,
                                    tint = Color(0xFFFF6B00),
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            text = { Text("About VegaDrop") },
                            onClick = {
                                showMainMenu = false
                                menuSection = "main"
                                onOpenAbout()
                            }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            if (editing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Smartphone,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BasicTextField(
                        value = draftName,
                        onValueChange = { draftName = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = palette.textPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        cursorBrush = SolidColor(palette.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                val trimmed = draftName.trim()
                                if (trimmed.isNotEmpty()) onRenameDevice(trimmed)
                                editing = false
                            }
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = {
                            val trimmed = draftName.trim()
                            if (trimmed.isNotEmpty()) onRenameDevice(trimmed)
                            editing = false
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = "Save name",
                            tint = palette.accent
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            draftName = deviceName
                            editing = true
                        }
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(palette.accent),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Smartphone,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = deviceName,
                        color = palette.textPrimary,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Rename device",
                        tint = palette.textSecondary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ControlCenterStatusTile(
                    label = if (wifiReady) "Wi-Fi Ready" else "Wi-Fi Offline",
                    active = wifiReady,
                    activeColor = palette.successTint,
                    icon = Icons.Rounded.Wifi,
                    modifier = Modifier.weight(1f),
                    onInfoClick = { onOpenTransportInfo(TransportInfoKind.WIFI) }
                )
                ControlCenterStatusTile(
                    label = if (adbConnected) "USB Ready" else "USB • Tap",
                    active = adbConnected,
                    activeColor = palette.successTint,
                    icon = Icons.Rounded.Usb,
                    modifier = Modifier.weight(1f),
                    onClick = onUsbTileClick,
                    onInfoClick = { onOpenTransportInfo(TransportInfoKind.USB) }
                )
            }

            AnimatedVisibility(visible = !isReceiveMode) {
                Column {
                    Spacer(modifier = Modifier.height(14.dp))
                    val options = listOf(
                        TransportPreference.DUAL to Icons.Rounded.Bolt,
                        TransportPreference.WIFI_ONLY to Icons.Rounded.Wifi,
                        TransportPreference.USB_ONLY to Icons.Rounded.Usb
                    )
                    val selectedIdx = options.indexOfFirst { it.first == transportPreference }.coerceAtLeast(0)
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.verticalGradient(
                                    colors = if (palette.isDark) {
                                        listOf(Color(0xFF1C1D22), Color(0xFF15161A))
                                    } else {
                                        listOf(Color(0xFFE5E7EB), Color(0xFFDCDFE5))
                                    }
                                )
                            )
                            .border(
                                0.8.dp,
                                if (palette.isDark) Color.White.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.85f),
                                CircleShape
                            )
                            .padding(4.dp)
                    ) {
                        val itemW = maxWidth / options.size
                        val thumbOffset by animateDpAsState(
                            targetValue = itemW * selectedIdx,
                            animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                            label = "transportThumb"
                        )
                        Box(
                            modifier = Modifier
                                .offset(x = thumbOffset)
                                .width(itemW)
                                .fillMaxHeight()
                                .shadow(6.dp, CircleShape, ambientColor = palette.accent, spotColor = palette.accent)
                                .clip(CircleShape)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color(0xFFFF8533),
                                            palette.accent
                                        )
                                    )
                                )
                        )
                        Row(modifier = Modifier.fillMaxSize()) {
                            options.forEach { (option, icon) ->
                                val selected = option == transportPreference
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .clickable { onSelectTransport(option) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    ) {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = null,
                                            tint = if (selected) Color.White else palette.textSecondary,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = option.label,
                                            color = if (selected) Color.White else palette.textSecondary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (option == TransportPreference.DUAL) {
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Box(
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        if (selected) Color.White.copy(alpha = 0.22f)
                                                        else if (palette.isDark) Color.White.copy(alpha = 0.10f)
                                                        else Color.Black.copy(alpha = 0.06f)
                                                    )
                                                    .clickable { onOpenTransportInfo(TransportInfoKind.FUSION) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Info,
                                                    contentDescription = "How Fusion Works",
                                                    tint = if (selected) Color.White else palette.textSecondary,
                                                    modifier = Modifier.size(11.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            colors = if (palette.isDark) {
                                listOf(Color(0xFF28292F), Color(0xFF1D1E22))
                            } else {
                                listOf(Color(0xFFFFFFFF), Color(0xFFF1F2F6))
                            }
                        )
                    )
                    .border(
                        0.8.dp,
                        if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White,
                        CircleShape
                    )
                    .clickable(onClick = onRefreshDevices)
                    .padding(horizontal = 11.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Refresh",
                    tint = palette.textPrimary,
                    modifier = Modifier.size(13.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "Refresh",
                    color = palette.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun SendReceiveSlidingPill(
    isReceiveMode: Boolean,
    onSelectReceiveMode: (Boolean) -> Unit
) {
    val palette = LocalGlassPalette.current
    val roleModes = listOf(
        Triple(false, "Send", Icons.Rounded.ArrowUpward),
        Triple(true, "Receive", Icons.Rounded.ArrowDownward)
    )
    val selectedIdx = if (isReceiveMode) 1 else 0

    BoxWithConstraints(
        modifier = Modifier
            .width(232.dp)
            .height(48.dp)
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    colors = if (palette.isDark) {
                        listOf(Color(0xFF1E1F24), Color(0xFF15161A))
                    } else {
                        listOf(Color(0xFFE5E7EB), Color(0xFFDCDFE5))
                    }
                )
            )
            .border(
                0.8.dp,
                if (palette.isDark) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.85f),
                CircleShape
            )
            .padding(4.dp)
    ) {
        val itemW = maxWidth / roleModes.size
        val thumbOffset by animateDpAsState(
            targetValue = itemW * selectedIdx,
            animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
            label = "roleThumb"
        )
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .width(itemW)
                .fillMaxHeight()
                .shadow(8.dp, CircleShape, ambientColor = palette.accent, spotColor = palette.accent)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFFFF8533),
                            palette.accent
                        )
                    )
                )
        )
        Row(modifier = Modifier.fillMaxSize()) {
            roleModes.forEach { (receiveFlag, label, icon) ->
                val selected = isReceiveMode == receiveFlag
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable { onSelectReceiveMode(receiveFlag) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (selected) Color.White else palette.textSecondary,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = label,
                            color = if (selected) Color.White else palette.textSecondary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlCenterStatusTile(
    label: String,
    active: Boolean,
    activeColor: Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onInfoClick: (() -> Unit)? = null
) {
    val palette = LocalGlassPalette.current
    val border = if (active) activeColor.copy(alpha = 0.72f) else palette.glassBorder
    val iconBg = if (active) {
        activeColor
    } else if (palette.isDark) {
        Color.White.copy(alpha = 0.16f)
    } else {
        Color.Black.copy(alpha = 0.10f)
    }
    val fg = if (active) palette.textPrimary else palette.textSecondary

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    colors = if (active) {
                        if (palette.isDark) {
                            listOf(Color(0xFF282F2B), Color(0xFF1D221F))
                        } else {
                            listOf(Color(0xFFFFFFFF), Color(0xFFEAFBF0))
                        }
                    } else {
                        if (palette.isDark) {
                            listOf(Color(0xFF26272C), Color(0xFF1C1D21))
                        } else {
                            listOf(Color(0xFFFFFFFF), Color(0xFFF1F2F6))
                        }
                    }
                )
            )
            .border(
                0.8.dp,
                if (active) activeColor.copy(alpha = 0.55f)
                else if (palette.isDark) Color.White.copy(alpha = 0.22f)
                else Color.White,
                CircleShape
            )
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(iconBg),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = if (active) Color.White else palette.textPrimary
            )
        }
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            color = fg,
            fontSize = 11.5.sp,
            letterSpacing = (-0.2).sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (onInfoClick != null) {
            Spacer(modifier = Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(
                        if (palette.isDark) Color.White.copy(alpha = 0.08f)
                        else Color.Black.copy(alpha = 0.05f)
                    )
                    .clickable(onClick = onInfoClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = "$label info",
                    tint = palette.textSecondary,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}

@Composable
private fun PendingShareBanner(
    count: Int,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalGlassPalette.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = palette.accent.copy(alpha = 0.18f),
        border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "Tap a device to send $count shared file${if (count == 1) "" else "s"}",
                color = palette.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onClear, modifier = Modifier.size(28.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Cancel share",
                    tint = palette.textSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun EmptyRadarStage(
    modifier: Modifier = Modifier,
    title: String = "Scanning for nearby devices…",
    subtitle: String = "Connect via USB cable or the same Wi-Fi",
    accentOverride: Color? = null
) {
    val palette = LocalGlassPalette.current
    val radarTint = accentOverride ?: palette.accent
    val transition = rememberInfiniteTransition(label = "radar")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse"
    )

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier.size(168.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val maxR = size.minDimension / 2f
                    val r1 = maxR * (0.28f + 0.72f * pulse)
                    val a1 = (1f - pulse) * 0.45f
                    drawCircle(
                        color = radarTint.copy(alpha = a1),
                        radius = r1,
                        style = Stroke(width = 2.dp.toPx())
                    )

                    val p2 = (pulse + 0.5f) % 1f
                    val r2 = maxR * (0.28f + 0.72f * p2)
                    val a2 = (1f - p2) * 0.45f
                    drawCircle(
                        color = radarTint.copy(alpha = a2),
                        radius = r2,
                        style = Stroke(width = 2.dp.toPx())
                    )

                    drawCircle(
                        color = radarTint.copy(alpha = 0.22f),
                        radius = maxR * 0.26f
                    )
                    drawCircle(
                        color = radarTint,
                        radius = maxR * 0.11f
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = title,
                color = palette.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                color = palette.textSecondary,
                fontSize = 13.sp
            )
        }
    }
}

private fun formatEta(remainingBytes: Long, speedMBps: Double, isPaused: Boolean): String {
    if (isPaused) return "Paused"
    if (speedMBps <= 0.05 || remainingBytes <= 0L) return "--"
    val sec = (remainingBytes / (speedMBps * 1024.0 * 1024.0)).toLong().coerceAtLeast(1L)
    return when {
        sec < 60L -> "${sec}s left"
        sec < 3600L -> "${sec / 60L}m ${sec % 60L}s left"
        else -> "${sec / 3600L}h ${(sec % 3600L) / 60L}m left"
    }
}

@Composable
private fun ProgressMetaRow(
    leftText: String,
    rightText: String,
    isPaused: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val palette = LocalGlassPalette.current
    Row(
        modifier = modifier.padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = leftText,
            color = palette.textPrimary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = rightText,
            color = if (isPaused) Color(0xFFFFD60A) else accentColor,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun ChannelSpeedSplitRow(
    hasWifi: Boolean,
    hasUsb: Boolean,
    wifiMBps: Double,
    usbSpeedMBps: Double,
    isPaused: Boolean
) {
    if (!(hasWifi && hasUsb) && wifiMBps <= 0.05 && usbSpeedMBps <= 0.05) return
    val palette = LocalGlassPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hasWifi || wifiMBps > 0.05) {
            val wifiText = if (isPaused) "Wi-Fi Paused" else String.format("Wi-Fi %.1f MB/s", wifiMBps)
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(palette.accent.copy(alpha = 0.16f))
                    .border(0.9.dp, palette.accent.copy(alpha = 0.48f), CircleShape)
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            ) {
                Text(
                    text = wifiText,
                    color = if (palette.isDark) Color(0xFF9CD9FF) else palette.accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        if (hasUsb || usbSpeedMBps > 0.05) {
            val usbText = if (isPaused) "USB Paused" else String.format("USB %.1f MB/s", usbSpeedMBps)
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(palette.adbTint.copy(alpha = 0.16f))
                    .border(0.9.dp, palette.adbTint.copy(alpha = 0.48f), CircleShape)
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            ) {
                Text(
                    text = usbText,
                    color = if (palette.isDark) Color(0xFF88F0AA) else palette.adbTint,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun Peer3DCircularOrb(
    peer: PeerDevice,
    transfer: OutgoingTransfer?,
    incomingReceiving: IncomingState.Receiving? = null,
    isReceiveMode: Boolean = false,
    onClick: () -> Unit,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit
) {
    val palette = LocalGlassPalette.current
    val accentColor = when (peer.transport) {
        TransportType.DUAL -> palette.accent
        TransportType.USB_ADB -> palette.adbTint
        TransportType.WIFI_MDNS -> palette.accent
    }
    val isWindows = peer.platform.equals("windows", ignoreCase = true)

    val transition = rememberInfiniteTransition(label = "orbRing")
    val ringProgress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ringProgress"
    )
    val isActiveTransfer = transfer != null || incomingReceiving != null
    val isPaused = transfer?.isPaused == true || incomingReceiving?.isPaused == true
    val activeAccent = if (isPaused) Color(0xFFFFD60A) else if (incomingReceiving != null) palette.successTint else accentColor

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(28.dp))
            .clickable(enabled = !isActiveTransfer, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(if (isActiveTransfer) 186.dp else 230.dp)
                .preferredFrameRate(FrameRateCategory.High),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            activeAccent.copy(alpha = if (isActiveTransfer) 0.42f else 0.26f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = size.minDimension * 0.50f
                    ),
                    radius = size.minDimension * 0.50f,
                    center = center
                )
                if (isActiveTransfer) {
                    val tp = (transfer?.progress ?: incomingReceiving?.progress ?: 0f).coerceIn(0f, 1f)
                    val angle = if (isPaused) 0f else ringProgress * (2f * PI.toFloat())
                    val trackR = 79.dp.toPx()

                    drawCircle(
                        color = Color.White.copy(alpha = 0.14f),
                        radius = trackR,
                        style = Stroke(width = 3.5.dp.toPx())
                    )

                    drawArc(
                        color = activeAccent,
                        startAngle = -90f,
                        sweepAngle = tp * 360f,
                        useCenter = false,
                        topLeft = Offset(center.x - trackR, center.y - trackR),
                        size = Size(trackR * 2f, trackR * 2f),
                        style = Stroke(width = 4.5.dp.toPx(), cap = StrokeCap.Round)
                    )

                    val outerR = 84.dp.toPx()
                    for (i in 0 until 3) {
                        val startDeg = Math.toDegrees(angle.toDouble()).toFloat() + i * 120f
                        drawArc(
                            color = activeAccent.copy(alpha = if (isPaused) 0.35f else 0.70f),
                            startAngle = startDeg,
                            sweepAngle = 38f,
                            useCenter = false,
                            topLeft = Offset(center.x - outerR, center.y - outerR),
                            size = Size(outerR * 2f, outerR * 2f),
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                        )
                        val rad = Math.toRadians(startDeg.toDouble())
                        drawCircle(
                            color = Color.White.copy(alpha = if (isPaused) 0.5f else 0.95f),
                            radius = 3.dp.toPx(),
                            center = Offset(
                                center.x + (outerR * cos(rad)).toFloat(),
                                center.y + (outerR * sin(rad)).toFloat()
                            )
                        )
                    }

                    val innerR = 89.dp.toPx()
                    for (i in 0 until 2) {
                        val revDeg = -Math.toDegrees(angle.toDouble()).toFloat() + i * 180f
                        drawArc(
                            color = activeAccent.copy(alpha = if (isPaused) 0.18f else 0.34f),
                            startAngle = revDeg,
                            sweepAngle = 55f,
                            useCenter = false,
                            topLeft = Offset(center.x - innerR, center.y - innerR),
                            size = Size(innerR * 2f, innerR * 2f),
                            style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                } else {
                    val minR = 92.dp.toPx()
                    val maxR = size.minDimension / 2f
                    for (offset in listOf(0f, 0.5f)) {
                        val p = (ringProgress + offset) % 1f
                        val r = minR + (maxR - minR) * p
                        drawCircle(
                            color = accentColor.copy(alpha = (1f - p) * 0.34f),
                            radius = r,
                            style = Stroke(width = 1.6.dp.toPx())
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(if (isActiveTransfer) 150.dp else 188.dp)
                    .shadow(
                        elevation = 18.dp,
                        shape = CircleShape,
                        ambientColor = activeAccent,
                        spotColor = activeAccent
                    )
                    .clip(CircleShape)
                    .background(
                        brush = Brush.radialGradient(
                            colors = if (palette.isDark) {
                                listOf(
                                    Color.White.copy(alpha = 0.26f),
                                    Color.White.copy(alpha = 0.11f),
                                    Color(0xFF111114)
                                )
                            } else {
                                listOf(
                                    Color.White,
                                    Color(0xFFF4F4F8),
                                    Color(0xFFE4E4EC)
                                )
                            }
                        )
                    )
                    .border(
                        1.6.dp,
                        if (palette.isDark) Color.White.copy(alpha = 0.36f) else Color.White,
                        CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isActiveTransfer) {
                    val fillFrac = (transfer?.progress ?: incomingReceiving?.progress ?: 0f).coerceIn(0.03f, 1f)
                    val wavePhase = if (isPaused) 0f else ringProgress
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val baseY = size.height * (1f - fillFrac)
                        fun drawWave(ampPx: Float, speedMul: Float, phaseShift: Float, alpha: Float) {
                            val path = Path().apply {
                                moveTo(0f, size.height)
                                val shift = wavePhase * 2f * PI.toFloat() * speedMul + phaseShift
                                var x = 0f
                                while (x <= size.width) {
                                    val y = baseY + sin((x / size.width) * 2f * PI.toFloat() + shift) * ampPx
                                    lineTo(x, y)
                                    x += 6f
                                }
                                lineTo(size.width, size.height)
                                close()
                            }
                            drawPath(path, color = activeAccent.copy(alpha = alpha))
                        }
                        drawWave(6.dp.toPx(), 1f, 0f, 0.24f)
                        drawWave(4.5.dp.toPx(), -1f, 1.8f, 0.34f)
                    }
                }

                if (isActiveTransfer) {
                    val isReceivingNow = incomingReceiving != null && transfer == null
                    val speedValue = transfer?.speedMBps ?: incomingReceiving?.speedMBps ?: 0.0
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 14.dp)
                    ) {
                        Icon(
                            imageVector = if (isWindows) Icons.Rounded.LaptopMac else Icons.Rounded.Smartphone,
                            contentDescription = null,
                            tint = if (palette.isDark) Color.White else activeAccent,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (isReceivingNow) "Receiving" else "Sending",
                            color = if (palette.isDark) Color.White else palette.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Spacer(modifier = Modifier.height(1.dp))
                        Text(
                            text = if (isPaused) "Paused" else String.format("%.1f MB/s", speedValue),
                            color = if (isPaused) Color(0xFFFFD60A) else if (palette.isDark) Color.White else palette.textPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(activeAccent)
                                .padding(horizontal = 10.dp, vertical = 3.5.dp)
                        ) {
                            Text(
                                text = peer.transport.badgeLabel,
                                color = Color.White,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(accentColor.copy(alpha = 0.22f))
                                .border(1.dp, accentColor.copy(alpha = 0.50f), RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isWindows) Icons.Rounded.LaptopMac else Icons.Rounded.Smartphone,
                                contentDescription = null,
                                tint = if (palette.isDark) Color.White else accentColor,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(accentColor)
                                .padding(horizontal = 11.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = peer.transport.badgeLabel,
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = peer.name,
            color = palette.textPrimary,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.3).sp
        )
        Spacer(modifier = Modifier.height(4.dp))
        if (transfer == null) {
            Text(
                text = if (isReceiveMode) {
                    "Ready to receive from ${peer.name}"
                } else {
                    "Tap to select & send files"
                },
                color = if (isReceiveMode) palette.successTint else palette.textSecondary,
                fontSize = 13.sp,
                fontWeight = if (isReceiveMode) FontWeight.SemiBold else FontWeight.Medium
            )
        } else {
            val remBytes = (transfer.totalBytes - transfer.bytesSent).coerceAtLeast(0L)
            val rightLabel = if (transfer.totalBytes > 0L) "${formatBytes(transfer.bytesSent)} / ${formatBytes(transfer.totalBytes)}" else ""
            val etaLabel = formatEta(remBytes, transfer.speedMBps, transfer.isPaused)
            LiquidCapsuleProgressBar(
                progress = transfer.progress,
                label = rightLabel,
                centerLabel = etaLabel,
                accentColor = if (transfer.isPaused) Color(0xFFFFD60A) else accentColor,
                modifier = Modifier.width(320.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            ChannelSpeedSplitRow(
                hasWifi = peer.transport == TransportType.WIFI_MDNS || peer.transport == TransportType.DUAL,
                hasUsb = peer.transport == TransportType.USB_ADB || peer.transport == TransportType.DUAL,
                wifiMBps = transfer.wifiSpeedMBps,
                usbSpeedMBps = transfer.usbSpeedMBps,
                isPaused = transfer.isPaused
            )
            Spacer(modifier = Modifier.height(6.dp))
            DataFlowBridge(
                hasWifi = peer.transport == TransportType.WIFI_MDNS || peer.transport == TransportType.DUAL,
                hasUsb = peer.transport == TransportType.USB_ADB || peer.transport == TransportType.DUAL,
                isReceiving = false,
                isPaused = transfer.isPaused,
                accentColor = if (transfer.isPaused) Color(0xFFFFD60A) else accentColor
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.verticalGradient(
                                colors = if (palette.isDark) {
                                    listOf(Color(0xFF3A3B40), Color(0xFF232428))
                                } else {
                                    listOf(Color.White, Color(0xFFE5E7EB))
                                }
                            )
                        )
                        .border(
                            0.85.dp,
                            Brush.linearGradient(
                                colors = if (palette.isDark) {
                                    listOf(Color.White.copy(alpha = 0.34f), Color.White.copy(alpha = 0.08f))
                                } else {
                                    listOf(Color.White, Color.Black.copy(alpha = 0.08f))
                                }
                            ),
                            CircleShape
                        )
                        .clickable(onClick = onTogglePause),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (transfer.isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = if (transfer.isPaused) "Resume transfer" else "Pause transfer",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(23.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.verticalGradient(
                                colors = if (palette.isDark) {
                                    listOf(Color(0xFF471B1E), Color(0xFF2B1113))
                                } else {
                                    listOf(Color(0xFFFFE5E4), Color(0xFFFCD2CF))
                                }
                            )
                        )
                        .border(0.85.dp, palette.errorTint.copy(alpha = 0.55f), CircleShape)
                        .clickable(onClick = onCancel),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Cancel transfer",
                        tint = if (palette.isDark) Color(0xFFFF6961) else palette.errorTint,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun IncomingGlassToast(
    state: IncomingState,
    onOpen: (IncomingState.Completed) -> Unit,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalGlassPalette.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .preferredFrameRate(FrameRateCategory.High),
        shape = RoundedCornerShape(26.dp),
        color = palette.glassSurfaceElevated,
        border = BorderStroke(
            1.1.dp,
            Brush.linearGradient(
                colors = if (palette.isDark) {
                    listOf(
                        Color.White.copy(alpha = 0.30f),
                        Color.White.copy(alpha = 0.06f),
                        Color.White.copy(alpha = 0.16f)
                    )
                } else {
                    listOf(
                        Color.White.copy(alpha = 0.95f),
                        Color.Black.copy(alpha = 0.06f),
                        Color.White.copy(alpha = 0.60f)
                    )
                }
            )
        )
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            when (state) {
                is IncomingState.Receiving -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Receiving ${state.fileName}",
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (state.isPaused) {
                                "${(state.progress * 100).toInt()}% • Paused"
                            } else {
                                "${(state.progress * 100).toInt()}%"
                            },
                            color = if (state.isPaused) Color(0xFFFFD60A) else palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    ChannelSpeedSplitRow(
                        hasWifi = state.hasWifi,
                        hasUsb = state.hasUsb,
                        wifiMBps = state.wifiSpeedMBps,
                        usbSpeedMBps = state.usbSpeedMBps,
                        isPaused = state.isPaused
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    DataFlowBridge(
                        hasWifi = state.hasWifi,
                        hasUsb = state.hasUsb,
                        isReceiving = true,
                        isPaused = state.isPaused,
                        accentColor = if (state.isPaused) Color(0xFFFFD60A) else palette.accent,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    val remBytes = (state.totalBytes - state.bytesReceived).coerceAtLeast(0L)
                    LiquidCapsuleProgressBar(
                        progress = state.progress,
                        label = if (state.totalBytes > 0L) "${formatBytes(state.bytesReceived)} / ${formatBytes(state.totalBytes)}" else "",
                        centerLabel = formatEta(remBytes, state.speedMBps, state.isPaused),
                        accentColor = if (state.isPaused) Color(0xFFFFD60A) else palette.accent,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.verticalGradient(
                                        colors = if (palette.isDark) {
                                            listOf(Color(0xFF3A3B40), Color(0xFF232428))
                                        } else {
                                            listOf(Color.White, Color(0xFFE5E7EB))
                                        }
                                    )
                                )
                                .border(
                                    0.85.dp,
                                    Brush.linearGradient(
                                        colors = if (palette.isDark) {
                                            listOf(Color.White.copy(alpha = 0.32f), Color.White.copy(alpha = 0.08f))
                                        } else {
                                            listOf(Color.White, Color.Black.copy(alpha = 0.08f))
                                        }
                                    ),
                                    CircleShape
                                )
                                .clickable(onClick = onTogglePause),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (state.isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = if (state.isPaused) "Resume receiving" else "Pause receiving",
                                tint = palette.textPrimary,
                                modifier = Modifier.size(23.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.verticalGradient(
                                        colors = if (palette.isDark) {
                                            listOf(Color(0xFF471B1E), Color(0xFF2B1113))
                                        } else {
                                            listOf(Color(0xFFFFE5E4), Color(0xFFFCD2CF))
                                        }
                                    )
                                )
                                .border(0.85.dp, palette.errorTint.copy(alpha = 0.55f), CircleShape)
                                .clickable(onClick = onCancel),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Cancel incoming transfer",
                                tint = if (palette.isDark) Color(0xFFFF6961) else palette.errorTint,
                                modifier = Modifier.size(23.dp)
                            )
                        }
                    }
                }

                is IncomingState.Completed -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.fileName,
                                color = palette.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Saved to Downloads • ${formatBytes(state.totalBytes)}",
                                color = palette.successTint,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { onOpen(state) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accent,
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            shape = CircleShape
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Open", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss",
                                tint = palette.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                is IncomingState.Cancelled -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "File transfer cancelled",
                                color = palette.errorTint,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = state.fileName,
                                color = palette.textSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss",
                                tint = palette.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                is IncomingState.Failed -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Failed: ${state.fileName}",
                                color = palette.errorTint,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = state.error,
                                color = palette.textSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss",
                                tint = palette.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                IncomingState.Hidden -> Unit
            }
        }
    }
}

@Composable
private fun LiquidCapsuleProgressBar(
    progress: Float,
    label: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
    centerLabel: String = ""
) {
    val palette = LocalGlassPalette.current
    val clamped = progress.coerceIn(0f, 1f)
    val pct = (clamped * 100).toInt()

    Box(
        modifier = modifier
            .height(42.dp)
            .shadow(8.dp, CircleShape, ambientColor = Color.Black, spotColor = Color.Black)
            .clip(CircleShape)
            .background(if (palette.isDark) Color(0x991C1D21) else Color.White.copy(alpha = 0.72f))
            .border(
                1.dp,
                if (palette.isDark) Color.White.copy(alpha = 0.22f) else Color.Black.copy(alpha = 0.08f),
                CircleShape
            )
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(clamped.coerceAtLeast(0.06f))
                .fillMaxHeight()
                .clip(CircleShape)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.88f),
                            accentColor.copy(alpha = 0.56f)
                        )
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "$pct%",
                color = if (palette.isDark) Color.White else palette.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.align(Alignment.CenterStart)
            )
            if (centerLabel.isNotEmpty()) {
                Text(
                    text = centerLabel,
                    color = if (palette.isDark) Color.White else palette.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    color = if (palette.isDark) Color.White else palette.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.align(Alignment.CenterEnd)
                )
            }
        }
    }
}

@Composable
private fun DataFlowBridge(
    hasWifi: Boolean,
    hasUsb: Boolean,
    isReceiving: Boolean,
    isPaused: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val showWifi = hasWifi || !hasUsb
    val showUsb = hasUsb
    val leftIcon = if (isReceiving) Icons.Rounded.LaptopMac else Icons.Rounded.Smartphone
    val rightIcon = if (isReceiving) Icons.Rounded.Smartphone else Icons.Rounded.LaptopMac

    val transition = rememberInfiniteTransition(label = "flowBridge")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "flowProgress"
    )

    val palette = LocalGlassPalette.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (palette.isDark) Color.White.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.72f))
            .border(1.dp, palette.glassBorder, RoundedCornerShape(18.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(
                    if (!isReceiving) accentColor.copy(alpha = 0.22f)
                    else if (palette.isDark) Color.White.copy(alpha = 0.10f)
                    else Color.Black.copy(alpha = 0.08f)
                )
                .border(
                    1.dp,
                    if (!isReceiving) accentColor.copy(alpha = 0.65f) else palette.glassBorder,
                    CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(imageVector = leftIcon, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(17.dp))
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .height(if (showWifi && showUsb) 52.dp else 34.dp)
                .preferredFrameRate(FrameRateCategory.High),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val p0 = Offset(4.dp.toPx(), h / 2f)
                val p2 = Offset(w - 4.dp.toPx(), h / 2f)

                fun drawLane(ctrlY: Float, laneColor: Color) {
                    val p1 = Offset(w / 2f, ctrlY)
                    val path = Path().apply {
                        moveTo(p0.x, p0.y)
                        quadraticBezierTo(p1.x, p1.y, p2.x, p2.y)
                    }
                    drawPath(
                        path = path,
                        color = laneColor.copy(alpha = if (isPaused) 0.25f else 0.45f),
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                    )
                    if (!isPaused) {
                        val textPaint = android.graphics.Paint().apply {
                            color = if (palette.isDark) android.graphics.Color.WHITE else 0xFF111114.toInt()
                            textSize = 11.sp.toPx()
                            typeface = android.graphics.Typeface.MONOSPACE
                            isFakeBoldText = true
                            textAlign = android.graphics.Paint.Align.CENTER
                            isAntiAlias = true
                        }
                        val bitCount = 9
                        for (i in 0 until bitCount) {
                            val t = (progress + i / bitCount.toFloat()) % 1f
                            val omt = 1f - t
                            val x = omt * omt * p0.x + 2f * omt * t * p1.x + t * t * p2.x
                            val y = omt * omt * p0.y + 2f * omt * t * p1.y + t * t * p2.y
                            drawCircle(
                                color = laneColor.copy(alpha = 0.28f),
                                radius = 7.5.dp.toPx(),
                                center = Offset(x, y)
                            )
                            val bitChar = if (i % 2 == 0) "1" else "0"
                            drawContext.canvas.nativeCanvas.drawText(
                                bitChar,
                                x,
                                y + 4.dp.toPx(),
                                textPaint
                            )
                        }
                    }
                }

                when {
                    showWifi && showUsb -> {
                        drawLane(h * 0.05f, Color(0xFF0A84FF))
                        drawLane(h * 0.95f, Color(0xFF30D158))
                    }
                    showWifi -> drawLane(h * 0.15f, if (isPaused) Color(0xFFFFD60A) else accentColor)
                    showUsb -> drawLane(h * 0.85f, if (isPaused) Color(0xFFFFD60A) else Color(0xFF30D158))
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly,
                modifier = Modifier.fillMaxSize()
            ) {
                if (showWifi) {
                    val wifiTint = if (isPaused) Color(0xFFFFD60A) else Color(0xFF0A84FF)
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFF0D0D10).copy(alpha = 0.88f))
                            .border(1.dp, wifiTint.copy(alpha = 0.65f), CircleShape)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Rounded.Wifi, contentDescription = null, tint = wifiTint, modifier = Modifier.size(11.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Wi-Fi", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
                if (showUsb) {
                    val usbTint = if (isPaused) Color(0xFFFFD60A) else Color(0xFF30D158)
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFF0D0D10).copy(alpha = 0.88f))
                            .border(1.dp, usbTint.copy(alpha = 0.65f), CircleShape)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Rounded.Usb, contentDescription = null, tint = usbTint, modifier = Modifier.size(11.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("USB Cable", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(
                    if (isReceiving) accentColor.copy(alpha = 0.22f)
                    else if (palette.isDark) Color.White.copy(alpha = 0.10f)
                    else Color.Black.copy(alpha = 0.08f)
                )
                .border(
                    1.dp,
                    if (isReceiving) accentColor.copy(alpha = 0.65f) else palette.glassBorder,
                    CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(imageVector = rightIcon, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(17.dp))
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format("%.1f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

@Composable
private fun HistoryModalDialog(
    items: List<TransferHistoryItem>,
    onDismiss: () -> Unit,
    onClear: () -> Unit,
    onOpenItem: (TransferHistoryItem) -> Unit
) {
    val palette = LocalGlassPalette.current
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp),
            shape = RoundedCornerShape(24.dp),
            color = if (palette.isDark) Color(0xFF1E1F24) else Color(0xFFF9FAFC),
            border = BorderStroke(
                0.9.dp,
                if (palette.isDark) Color.White.copy(alpha = 0.24f) else Color.White
            )
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.History,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Transfer History",
                        color = palette.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    if (items.isNotEmpty()) {
                        TextButton(onClick = {
                            onClear()
                            onDismiss()
                        }) {
                            Text(
                                text = "Clear",
                                color = Color(0xFFFF453A),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = palette.textSecondary
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (items.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No transfers recorded yet",
                            color = palette.textSecondary,
                            fontSize = 13.sp
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(items) { item ->
                            val badgeColor = if (item.isOutgoing) palette.accent else Color(0xFF34C759)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (palette.isDark) Color(0xFF27282E) else Color.White
                                    )
                                    .border(
                                        0.7.dp,
                                        if (palette.isDark) Color.White.copy(alpha = 0.12f)
                                        else Color.Black.copy(alpha = 0.06f),
                                        RoundedCornerShape(14.dp)
                                    )
                                    .clickable(enabled = item.uriString != null) {
                                        onOpenItem(item)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(badgeColor.copy(alpha = 0.15f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (item.isOutgoing) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                                        contentDescription = null,
                                        tint = badgeColor,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = item.fileName,
                                            color = palette.textPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (!item.details.isNullOrEmpty()) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(palette.accent.copy(alpha = 0.14f))
                                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = item.details,
                                                    color = palette.accent,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(3.dp))
                                    val speedPart = item.speedMBps?.let {
                                        " · ${"%.1f".format(it)} MB/s"
                                    } ?: ""
                                    val durPart = item.durationMs?.let { ms ->
                                        val totalSec = ms / 1000.0
                                        if (totalSec < 60.0) {
                                            " · ${"%.1f".format(totalSec)}s"
                                        } else {
                                            val mins = (totalSec / 60).toInt()
                                            val secs = kotlin.math.round(totalSec % 60).toInt()
                                            " · ${mins}m ${secs}s"
                                        }
                                    } ?: ""
                                    Text(
                                        text = "${if (item.isOutgoing) "To" else "From"} ${item.peerName} · ${formatBytes(item.sizeBytes)}$speedPart$durPart",
                                        color = palette.textSecondary,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (item.uriString != null) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = "Open",
                                        tint = palette.textSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
