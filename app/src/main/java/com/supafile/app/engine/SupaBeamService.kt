package com.supafile.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.FileUtils
import com.supafile.app.ui.WifiTransferSheet

/** Keeps active SupaBeam transfers running and manages their notifications and locks. */
class SupaBeamService : Service() {

    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val watchdogHandler = Handler(Looper.getMainLooper())

    @Volatile private var lastLiveNotifyElapsedMs: Long = 0L
    @Volatile private var lastNotifiedAuthId: String? = null

    private val idleWatchdog = object : Runnable {
        override fun run() {
            if (!WifiTransferServer.isRunning()) {
                stopSelfClean()
                return
            }
            if (WifiTransferServer.checkIdleAutoStop()) {
                stopSelfClean()
                return
            }
            watchdogHandler.postDelayed(this, 30_000L)
        }
    }

    private val stateListener: () -> Unit = {
        if (!WifiTransferServer.isRunning()) {
            stopSelfClean()
        } else {
            syncWakeLock()
            pushLiveNotification(force = true)
            syncAlertNotifications()
        }
    }

    private val progressListener: () -> Unit = {
        if (WifiTransferServer.isRunning()) {
            pushLiveNotification(force = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null) {
            if (nm.getNotificationChannel(CHANNEL_LIVE) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_LIVE, "SupaBeam Live", NotificationManager.IMPORTANCE_LOW).apply {
                        setShowBadge(false)
                    }
                )
            }
            if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ALERTS, "SupaBeam Access", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Connection approval prompts"
                    }
                )
            }
        }
        acquireWifiLock()
        WifiTransferServer.addStateListener(stateListener)
        WifiTransferServer.addProgressListener(progressListener)
        watchdogHandler.postDelayed(idleWatchdog, 30_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                WifiTransferServer.stop()
                stopSelfClean()
                return START_NOT_STICKY
            }
            ACTION_APPROVE_CLIENT -> {
                val id = intent.getStringExtra(EXTRA_AUTH_ID).orEmpty()
                WifiTransferServer.resolveClientAuth(id, approve = true)
                cancelNotification(NOTIFICATION_AUTH_ID)
            }
            ACTION_BLOCK_CLIENT -> {
                val id = intent.getStringExtra(EXTRA_AUTH_ID).orEmpty()
                WifiTransferServer.resolveClientAuth(id, approve = false)
                cancelNotification(NOTIFICATION_AUTH_ID)
            }
        }

        val notif = buildLiveNotification()
        runCatching {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }.onFailure {
            runCatching { startForeground(NOTIFICATION_ID, notif) }
        }
        if (!WifiTransferServer.isRunning()) {
            stopSelfClean()
            return START_NOT_STICKY
        }
        syncWakeLock()
        syncAlertNotifications()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        watchdogHandler.removeCallbacksAndMessages(null)
        WifiTransferServer.removeStateListener(stateListener)
        WifiTransferServer.removeProgressListener(progressListener)
        cancelNotification(NOTIFICATION_AUTH_ID)
        releaseLocks()
        super.onDestroy()
    }

    private fun stopSelfClean() {
        watchdogHandler.removeCallbacksAndMessages(null)
        cancelNotification(NOTIFICATION_AUTH_ID)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun cancelNotification(id: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.cancel(id) }
    }

    private fun pushLiveNotification(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastLiveNotifyElapsedMs < 1_000L) return
        lastLiveNotifyElapsedMs = now
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildLiveNotification()) }
    }

    private fun syncAlertNotifications() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val req = WifiTransferServer.currentClientAuth
        if (req == null || req.state != WifiTransferServer.AuthDecision.PENDING || WifiTransferSheet.isForegroundHostActive) {
            if (lastNotifiedAuthId != null) {
                lastNotifiedAuthId = null
                runCatching { nm.cancel(NOTIFICATION_AUTH_ID) }
            }
        } else if (lastNotifiedAuthId != req.id) {
            lastNotifiedAuthId = req.id
            val approvePi = PendingIntent.getService(
                this,
                301,
                Intent(this, SupaBeamService::class.java)
                    .setAction(ACTION_APPROVE_CLIENT)
                    .putExtra(EXTRA_AUTH_ID, req.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val blockPi = PendingIntent.getService(
                this,
                302,
                Intent(this, SupaBeamService::class.java)
                    .setAction(ACTION_BLOCK_CLIENT)
                    .putExtra(EXTRA_AUTH_ID, req.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alert = NotificationCompat.Builder(this, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_supabeam)
                .setContentTitle("Approve ${req.clientLabel}?")
                .setContentText("${req.clientIp} wants local access to SupaBeam")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setContentIntent(openSheetPendingIntent(303))
                .addAction(0, "Approve", approvePi)
                .addAction(0, "Block", blockPi)
                .build()
            runCatching { nm.notify(NOTIFICATION_AUTH_ID, alert) }
        }
    }

    private fun openSheetPendingIntent(reqCode: Int): PendingIntent =
        PendingIntent.getActivity(
            this,
            reqCode,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_SUPABEAM, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildLiveNotification(): Notification {
        val openPi = openSheetPendingIntent(101)
        val stopPi = PendingIntent.getService(
            this,
            102,
            Intent(this, SupaBeamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val url = WifiTransferServer.serverDisplayUrl()
        val postureTag = when (WifiTransferServer.posture) {
            WifiTransferServer.Posture.BEAM -> "Beaming selected"
            WifiTransferServer.Posture.FOLDER -> "External Storage"
            WifiTransferServer.Posture.FULL_DRIVE -> "Internal Storage"
        }
        val baseLabel = if (url != null) "$url · $postureTag" else "Starting DIRECT-SupaBeam…"
        val prog = WifiTransferServer.activeProgress
        val speedBps = WifiTransferServer.liveSpeedBytesPerSec.get()
        val statusMsg = WifiTransferServer.activeTransferStatus
        val body = when {
            !statusMsg.isNullOrBlank() -> statusMsg
            speedBps > 0L -> "$baseLabel · ${FileUtils.formatSize(speedBps)}/s"
            else -> baseLabel
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_supabeam)
            .setContentTitle(getString(R.string.wifi_transfer_title))
            .setContentText(body)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.wifi_action_stop), stopPi)

        if (prog != null && prog.totalBytes > 0L) {
            val pct = ((prog.doneBytes * 100L) / prog.totalBytes).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, prog.doneBytes == 0L)
        }
        return builder.build()
    }

    private fun acquireWifiLock() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SupaFile:Drive").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = wm.createMulticastLock("SupaFile:mDNS").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun syncWakeLock() {
        runCatching {
            if (WifiTransferServer.activeStreamCount.get() > 0) {
                if (wakeLock == null) {
                    val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SupaFile:DriveStream")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld == false) wakeLock?.acquire(30 * 60 * 1000L)
            } else if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        multicastLock = null
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_LIVE = "supabeam_live"
        private const val CHANNEL_ALERTS = "supabeam_alerts"
        private const val NOTIFICATION_ID = 4889
        private const val NOTIFICATION_AUTH_ID = 4890

        const val ACTION_STOP = "com.supafile.app.action.STOP_SUPABEAM"
        private const val ACTION_APPROVE_CLIENT = "com.supafile.app.action.APPROVE_SUPABEAM_CLIENT"
        private const val ACTION_BLOCK_CLIENT = "com.supafile.app.action.BLOCK_SUPABEAM_CLIENT"

        private const val EXTRA_AUTH_ID = "auth_id"
        const val EXTRA_OPEN_SUPABEAM = "open_supabeam_sheet"

        fun start(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, SupaBeamService::class.java)
            runCatching { app.startForegroundService(intent) }
                .onFailure { runCatching { app.startService(intent) } }
        }

        fun stop(context: Context) {
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, SupaBeamService::class.java)
                )
            }
        }

        fun dismissAlertsIfForeground(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            runCatching { nm.cancel(NOTIFICATION_AUTH_ID) }
        }
    }
}

