package com.swiftdrop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.swiftdrop.app.MainActivity
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps Wi-Fi radio in low-latency high-perf mode and CPU awake via a
 * dataSync foreground service during active transfers when perfTuning is ON.
 */
class PerfTransferService : Service() {

    companion object {
        private const val CHANNEL_ID = "vegadrop_live_transfer"
        private const val NOTIFICATION_ID = 4201
        private const val EXTRA_STATUS = "status"
        const val ACTION_NOTIF_PAUSE = "com.vegadrop.app.ACTION_NOTIF_PAUSE"
        const val ACTION_NOTIF_CANCEL = "com.vegadrop.app.ACTION_NOTIF_CANCEL"

        private val activeCount = AtomicInteger(0)
        private val lockGuard = Any()
        private var wakeLock: PowerManager.WakeLock? = null
        private var wifiLock: WifiManager.WifiLock? = null

        @Volatile
        private var foregroundStarted = false

        @Volatile
        private var pendingStop = false

        @Volatile
        private var lastUpdateMs = 0L

        fun updateProgress(
            context: Context,
            title: String,
            detail: String,
            subText: String,
            shortText: String,
            progressPct: Int,
            isSending: Boolean,
            isPaused: Boolean = false,
            force: Boolean = false
        ) {
            if (!foregroundStarted) return
            val now = System.currentTimeMillis()
            if (!force && now - lastUpdateMs < 300L) return
            lastUpdateMs = now
            val appCtx = context.applicationContext
            runCatching {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(
                    NOTIFICATION_ID,
                    createNotification(appCtx, title, detail, subText, shortText, progressPct, isSending, isPaused)
                )
            }
        }

        private fun createNotification(
            context: Context,
            title: String,
            detail: String,
            subText: String,
            shortText: String,
            progressPct: Int,
            isSending: Boolean,
            isPaused: Boolean = false
        ): Notification {
            val tapIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = PendingIntent.getActivity(
                context,
                4201,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val pausePi = PendingIntent.getBroadcast(
                context,
                4203,
                Intent(ACTION_NOTIF_PAUSE).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getBroadcast(
                context,
                4204,
                Intent(ACTION_NOTIF_CANCEL).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val accentColor = when {
                isPaused -> 0xFFFFD60A.toInt()
                isSending -> 0xFF0A84FF.toInt()
                else -> 0xFF30D158.toInt()
            }
            val extras = android.os.Bundle().apply {
                putBoolean("android.requestPromotedOngoing", true)
                if (shortText.isNotEmpty()) {
                    putCharSequence("android.shortCriticalText", shortText)
                }
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(detail)
                .setSmallIcon(if (isSending) com.swiftdrop.app.R.drawable.ic_vegadrop_send else com.swiftdrop.app.R.drawable.ic_vegadrop_receive)
                .setColor(accentColor)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setShowWhen(false)
                .addExtras(extras)
                .setContentIntent(pi)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
            if (progressPct in 0..100) {
                builder.addAction(0, if (isPaused) "Resume" else "Pause", pausePi)
                builder.addAction(0, "Cancel", cancelPi)
            }
            if (subText.isNotEmpty()) {
                builder.setSubText(subText)
            }
            if (progressPct in 0..100) {
                builder.setProgress(100, progressPct, false)
            }
            val notif = builder.build()
            if (Build.VERSION.SDK_INT >= 36) {
                runCatching {
                    val nb = Notification.Builder.recoverBuilder(context, notif)
                    nb.javaClass.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                        .invoke(nb, true)
                    if (shortText.isNotEmpty()) {
                        nb.javaClass.getMethod("setShortCriticalText", CharSequence::class.java)
                            .invoke(nb, shortText)
                    }
                    if (progressPct in 0..100) {
                        val psCls = Class.forName("android.app.Notification\$ProgressStyle")
                        val segCls = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                        val seg = segCls.getConstructor(Int::class.javaPrimitiveType).newInstance(100)
                        segCls.getMethod("setColor", Int::class.javaPrimitiveType).invoke(seg, accentColor)
                        val ps = psCls.getDeclaredConstructor().newInstance()
                        psCls.getMethod("setProgressSegments", List::class.java).invoke(ps, listOf(seg))
                        psCls.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(ps, progressPct)
                        psCls.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType).invoke(ps, true)
                        nb.javaClass.getMethod("setStyle", Notification.Style::class.java).invoke(nb, ps)
                    }
                    return nb.build()
                }
            }
            return notif
        }

        fun acquire(context: Context, status: String = "High-speed transfer active") {
            val appCtx = context.applicationContext
            val count = activeCount.incrementAndGet()
            synchronized(lockGuard) {
                if (wakeLock?.isHeld != true) {
                    runCatching {
                        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "swiftdrop:transfer").apply {
                            setReferenceCounted(false)
                            acquire(30 * 60 * 1000L)
                        }
                    }
                }
                if (wifiLock?.isHeld != true) {
                    runCatching {
                        val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        } else {
                            @Suppress("DEPRECATION")
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF
                        }
                        wifiLock = wm.createWifiLock(mode, "swiftdrop_perf_transfer").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }
                }
            }
            if (count == 1) {
                pendingStop = false
                runCatching {
                    val intent = Intent(appCtx, PerfTransferService::class.java).apply {
                        putExtra(EXTRA_STATUS, status)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }
            }
        }

        fun release(context: Context) {
            val appCtx = context.applicationContext
            val remaining = activeCount.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
            if (remaining == 0) {
                synchronized(lockGuard) {
                    runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
                    wakeLock = null
                    runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
                    wifiLock = null
                }
                if (foregroundStarted) {
                    runCatching {
                        appCtx.stopService(Intent(appCtx, PerfTransferService::class.java))
                    }
                } else {
                    pendingStop = true
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "High-speed transfer active"
        val notification = buildNotification(status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
        if (pendingStop && activeCount.get() == 0) {
            pendingStop = false
            foregroundStarted = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        foregroundStarted = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Live File Transfers",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Shows live transfer speed, progress, and keeps Wi-Fi/CPU active"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(status: String): Notification {
        return createNotification(this, "VegaDrop", status, "", "", -1, true)
    }
}
