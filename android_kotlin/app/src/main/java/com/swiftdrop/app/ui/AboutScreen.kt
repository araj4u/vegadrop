package com.swiftdrop.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swiftdrop.app.BuildConfig

private val VegaOrange = Color(0xFFFF6B00)
private val VegaGreen = Color(0xFF30D158)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AboutScreen(
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val palette = LocalGlassPalette.current
    val context = LocalContext.current

    val appIconBitmap = remember {
        runCatching {
            val d = context.packageManager.getApplicationIcon(context.applicationInfo)
            val w = d.intrinsicWidth.coerceAtLeast(1)
            val h = d.intrinsicHeight.coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, canvas.width, canvas.height)
            d.draw(canvas)
            bmp.asImageBitmap()
        }.getOrNull()
    }

    fun openUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(context, "Could not open link", Toast.LENGTH_SHORT).show()
        }
    }

    fun reportViaEmail() {
        val subject = "[VegaDrop Bug] v${BuildConfig.VERSION_NAME}"
        val body = buildString {
            appendLine("App Version: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android OS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine()
            appendLine("Describe what happened:")
            appendLine()
            appendLine("Steps to reproduce:")
            appendLine()
        }
        val mailUri = Uri.parse(
            "mailto:araj4pro@gmail.com?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}"
        )
        runCatching {
            context.startActivity(Intent(Intent.ACTION_SENDTO, mailUri))
        }.onFailure {
            Toast.makeText(context, "No email app found", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareApp() {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_TEXT,
                "Check out VegaDrop — fast, end-to-end encrypted USB + Wi-Fi file transfer for Android & Windows: https://github.com/araj4u/vegadrop/releases"
            )
        }
        runCatching {
            context.startActivity(Intent.createChooser(shareIntent, "Share VegaDrop"))
        }
    }

    val cardBg = if (palette.isDark) Color(0xFF1C1D22) else Color.White
    val cardBorder = if (palette.isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = if (palette.isDark) {
                        listOf(Color(0xFF101115), Color(0xFF0A0B0E))
                    } else {
                        listOf(Color(0xFFF6F7FB), Color(0xFFEBEEF5))
                    }
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top Navigation Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(cardBg)
                        .border(0.8.dp, cardBorder, CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "About VegaDrop",
                    color = palette.textPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            // 1. App Header Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = cardBg,
                border = BorderStroke(0.9.dp, cardBorder)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (appIconBitmap != null) {
                        Image(
                            bitmap = appIconBitmap,
                            contentDescription = "VegaDrop icon",
                            modifier = Modifier
                                .size(72.dp)
                                .clip(RoundedCornerShape(18.dp))
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(VegaOrange.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = VegaOrange,
                                modifier = Modifier.size(36.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "VegaDrop",
                        color = palette.textPrimary,
                        fontSize = 23.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.4).sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Dual-Channel USB + Wi-Fi File Transfer",
                        color = palette.textSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(VegaOrange.copy(alpha = 0.16f))
                            .border(0.85.dp, VegaOrange.copy(alpha = 0.50f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})",
                            color = VegaOrange,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // 2. Developer Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = cardBg,
                border = BorderStroke(0.9.dp, cardBorder)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(VegaOrange.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = VegaOrange,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Built by Alok Raj",
                                color = palette.textPrimary,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Developer",
                                color = VegaOrange,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Indie developer building fast, zero-bloat utilities for Android & Windows.",
                        color = palette.textSecondary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AboutPillButton(
                            label = "GitHub",
                            icon = Icons.Rounded.Code,
                            tint = VegaOrange,
                            onClick = { openUrl("https://github.com/araj4u/vegadrop") }
                        )
                        AboutPillButton(
                            label = "Releases / Windows App",
                            icon = Icons.Rounded.Download,
                            tint = VegaGreen,
                            onClick = { openUrl("https://github.com/araj4u/vegadrop/releases") }
                        )
                        AboutPillButton(
                            label = "X (@araj4peace)",
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            tint = VegaOrange,
                            onClick = { openUrl("https://x.com/araj4peace") }
                        )
                    }
                }
            }

            // 3. Privacy & Architecture Guarantee Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = VegaGreen.copy(alpha = if (palette.isDark) 0.10f else 0.08f),
                border = BorderStroke(0.9.dp, VegaGreen.copy(alpha = 0.42f))
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(VegaGreen.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VerifiedUser,
                            contentDescription = null,
                            tint = VegaGreen,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Privacy & Security Guarantee",
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "100% Local Peer-to-Peer • End-to-End Encrypted by Default • Zero Cloud Uploads • No Tracking.",
                            color = if (palette.isDark) Color(0xFFA8F5BF) else Color(0xFF146C32),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 17.sp
                        )
                    }
                }
            }

            // 3b. Expandable How Fusion Mode Works Card
            var fusionExpanded by remember { mutableStateOf(false) }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = cardBg,
                border = BorderStroke(0.9.dp, cardBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { fusionExpanded = !fusionExpanded },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(VegaOrange.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = VegaOrange,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "⚡ How Fusion Mode Works",
                            color = palette.textPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = if (fusionExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (fusionExpanded) "Collapse" else "Expand",
                            tint = palette.textSecondary
                        )
                    }
                    AnimatedVisibility(
                        visible = fusionExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column {
                            Spacer(modifier = Modifier.height(12.dp))
                            FusionModeExplanationContent(showHeader = false)
                        }
                    }
                }
            }

            // 4. Support & Bug Reporting Actions
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = cardBg,
                border = BorderStroke(0.9.dp, cardBorder)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Support & Feedback",
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    AboutActionRow(
                        label = "Report via Email",
                        subtitle = "Includes device & OS diagnostics",
                        icon = Icons.Rounded.Email,
                        tint = VegaOrange,
                        onClick = { reportViaEmail() }
                    )
                    AboutActionRow(
                        label = "Report on GitHub",
                        subtitle = "Open a bug report issue",
                        icon = Icons.Rounded.BugReport,
                        tint = VegaOrange,
                        onClick = {
                            openUrl("https://github.com/araj4u/vegadrop/issues/new?labels=bug&title=Bug+Report")
                        }
                    )
                    AboutActionRow(
                        label = "Share VegaDrop",
                        subtitle = "Send download link to friends",
                        icon = Icons.Rounded.Share,
                        tint = VegaGreen,
                        onClick = { shareApp() }
                    )
                }
            }

            // 5. Footer
            Text(
                text = "Open-source under GNU GPLv3 • Made for ultra-fast local transfers",
                color = palette.textSecondary,
                fontSize = 11.5.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun AboutPillButton(
    label: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.14f))
            .border(0.85.dp, tint.copy(alpha = 0.48f), CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun AboutActionRow(
    label: String,
    subtitle: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit
) {
    val palette = LocalGlassPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (palette.isDark) Color(0xFF25262C) else Color(0xFFF3F4F8))
            .border(
                0.7.dp,
                if (palette.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f),
                RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = palette.textPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                color = palette.textSecondary,
                fontSize = 11.5.sp
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
            contentDescription = null,
            tint = palette.textSecondary,
            modifier = Modifier.size(16.dp)
        )
    }
}

enum class TransportInfoKind {
    FUSION,
    WIFI,
    USB
}

@Composable
fun FusionModeExplanationContent(showHeader: Boolean = true) {
    TransportModeExplanationContent(kind = TransportInfoKind.FUSION, showHeader = showHeader)
}

@Composable
fun TransportModeExplanationContent(
    kind: TransportInfoKind,
    showHeader: Boolean = true
) {
    val palette = LocalGlassPalette.current
    val headerTitle = when (kind) {
        TransportInfoKind.FUSION -> "⚡ How Fusion Mode Works"
        TransportInfoKind.WIFI -> "📶 How Wi-Fi Mode Works"
        TransportInfoKind.USB -> "How USB Mode Works"
    }
    val headerIcon = when (kind) {
        TransportInfoKind.FUSION -> Icons.Rounded.Bolt
        TransportInfoKind.WIFI -> Icons.Rounded.Wifi
        TransportInfoKind.USB -> Icons.Rounded.Usb
    }
    val accentColor = when (kind) {
        TransportInfoKind.USB -> VegaGreen
        else -> VegaOrange
    }
    val steps = when (kind) {
        TransportInfoKind.FUSION -> listOf(
            "1. Parallel Encrypted Splitting" to
                "VegaDrop splits your file into mTLS 1.3 encrypted chunks and dispatches them across USB and Wi-Fi at the same time.",
            "2. Bypass Single-Link Limits (100+ MB/s)" to
                "Combines USB bandwidth with multi-stream Wi-Fi simultaneously so neither connection bottlenecks large transfers.",
            "3. Seamless Auto-Fallback" to
                "If the USB cable loosens or Wi-Fi drops mid-transfer, remaining chunks automatically continue on the surviving link."
        )
        TransportInfoKind.WIFI -> listOf(
            "1. Direct Local Peer-to-Peer" to
                "Transfers run directly over your local Wi-Fi or hotspot without touching the internet or cloud servers.",
            "2. Multi-Stream mTLS 1.3" to
                "Opens parallel mutual-TLS 1.3 streams to maximize wireless throughput while keeping every chunk encrypted.",
            "3. Auto-Upgrades to Fusion" to
                "Plug in a USB cable anytime and VegaDrop automatically detects it to engage dual-channel Fusion mode."
        )
        TransportInfoKind.USB -> listOf(
            "1. Direct Cable Tunnel (127.0.0.1)" to
                "Routes mTLS 1.3 encrypted traffic directly over your USB cable via ADB or USB Tethering—zero Wi-Fi required.",
            "2. Ultra-Stable Wired Link" to
                "Avoids wireless interference and router congestion, ideal for huge files or offline environments.",
            "3. Auto-Upgrades to Fusion" to
                "Connect both devices to Wi-Fi anytime and VegaDrop combines USB + Wi-Fi for maximum Fusion speed."
        )
    }
    val tipText = when (kind) {
        TransportInfoKind.FUSION ->
            "Quick Setup Tip: Enable USB Tethering and connect both devices to the same Wi-Fi or Hotspot. VegaDrop auto-engages Fusion when both links are ready."
        TransportInfoKind.WIFI ->
            "Quick Setup Tip: Connect both devices to the same Wi-Fi network or mobile hotspot for fast wireless speeds."
        TransportInfoKind.USB ->
            "Quick Setup Tip: Connect a USB cable and enable USB Tethering (or USB Debugging). Tap USB Ready if prompted."
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showHeader) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = headerIcon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = headerTitle,
                    color = palette.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        for ((title, desc) in steps) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (palette.isDark) Color(0xFF25262C) else Color(0xFFF3F4F8))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Text(
                    text = title,
                    color = accentColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = desc,
                    color = palette.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(VegaGreen.copy(alpha = if (palette.isDark) 0.12f else 0.09f))
                .border(0.8.dp, VegaGreen.copy(alpha = 0.40f), RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = tipText,
                color = if (palette.isDark) Color(0xFFA8F5BF) else Color(0xFF146C32),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 16.sp
            )
        }
    }
}
