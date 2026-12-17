package com.supafile.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.ui.WifiTransferSheet
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground keep-alive & system notification progress service for long-running
 * Copy, Move, Archive Extraction, ZIP Compression, and Remote transfers.
 *
 * Prevents OEM battery managers from throttling or killing multi-GB operations when
 * the user switches apps or locks the screen, and exposes a live progress bar +
 * **Cancel** action directly in Android's notification shade.
 */
class FileTaskService : Service() {

    class TaskSession(
        val id: Int,
        val title: String,
        val iconRes: Int,
        val cancellable: Boolean,
        val cancelled: AtomicBoolean,
        @Volatile var indeterminate: Boolean,
        @Volatile var percent: Int?,
        @Volatile var detail: String,
        val startedElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        @Volatile var onCancelledUi: (() -> Unit)? = null
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_TASK) {
            val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
            val target = activeTasks.firstOrNull { it.id == id } ?: activeTasks.lastOrNull()
            if (target != null && target.cancellable && target.cancelled.compareAndSet(false, true)) {
                target.detail = getString(R.string.task_cancelling)
                val uiCb = target.onCancelledUi
                if (uiCb != null) mainHandler.post(uiCb)
            }
        }

        val current = activeTasks.lastOrNull()
        val notif = buildProgressNotification(this, current)
        runCatching {
            startForeground(NOTIFICATION_LIVE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }.onFailure {
            runCatching { startForeground(NOTIFICATION_LIVE_ID, notif) }
        }

        if (current == null) {
            stopSelfClean()
            return START_NOT_STICKY
        }

        acquireWakeLockIfNeeded()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLockIfNeeded() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SupaFile:FileTaskWakeLock")
            wl.setReferenceCounted(false)
            wl.acquire(30L * 60L * 1000L)
            wakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        wakeLock = null
        runCatching {
            if (wl.isHeld) wl.release()
        }
    }

    internal fun stopSelfClean() {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    companion object {
        private const val CHANNEL_PROGRESS = "supafile_file_tasks"
        private const val CHANNEL_DONE = "supafile_file_tasks_done"
        private const val NOTIFICATION_LIVE_ID = 4101
        private const val NOTIFICATION_DONE_ID = 4102
        private const val ACTION_CANCEL_TASK = "com.supafile.app.action.CANCEL_FILE_TASK"
        private const val EXTRA_TASK_ID = "extra_task_id"

        private val nextId = AtomicInteger(1)
        private val activeTasks = CopyOnWriteArrayList<TaskSession>()
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile private var instance: FileTaskService? = null
        @Volatile private var lastNotifyElapsedMs: Long = 0L

        fun currentActiveSession(): TaskSession? = activeTasks.lastOrNull()

        fun registerAndStart(
            context: Context,
            title: String,
            iconRes: Int,
            initialDetail: String,
            cancellable: Boolean,
            indeterminate: Boolean,
            cancelled: AtomicBoolean
        ): TaskSession {
            val appCtx = context.applicationContext
            val session = TaskSession(
                id = nextId.getAndIncrement(),
                title = title,
                iconRes = iconRes,
                cancellable = cancellable,
                cancelled = cancelled,
                indeterminate = indeterminate,
                percent = if (indeterminate) null else 0,
                detail = initialDetail
            )
            activeTasks.add(session)
            lastNotifyElapsedMs = 0L
            runCatching {
                ensureChannels(appCtx)
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_DONE_ID)
                ContextCompat.startForegroundService(appCtx, Intent(appCtx, FileTaskService::class.java))
            }
            return session
        }

        fun updateProgress(
            context: Context,
            session: TaskSession,
            percent: Int?,
            detail: String?,
            force: Boolean
        ) {
            val nextIndet = percent == null
            val modeChanged = session.indeterminate != nextIndet
            session.indeterminate = nextIndet
            session.percent = percent?.coerceIn(0, 100)
            if (detail != null) session.detail = detail

            if (activeTasks.lastOrNull() !== session) return
            val now = SystemClock.elapsedRealtime()
            if (!force && !modeChanged && now - lastNotifyElapsedMs < 350L) return
            lastNotifyElapsedMs = now

            val appCtx = context.applicationContext
            runCatching {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_LIVE_ID, buildProgressNotification(appCtx, session))
            }
        }

        fun finishSession(context: Context, session: TaskSession) {
            activeTasks.remove(session)
            val appCtx = context.applicationContext
            val next = activeTasks.lastOrNull()
            if (next != null) {
                lastNotifyElapsedMs = 0L
                runCatching {
                    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.notify(NOTIFICATION_LIVE_ID, buildProgressNotification(appCtx, next))
                }
                return
            }

            instance?.stopSelfClean()
            runCatching {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_LIVE_ID)
                val elapsed = SystemClock.elapsedRealtime() - session.startedElapsedMs
                if (!session.cancelled.get() && !WifiTransferSheet.isForegroundHostActive && elapsed >= 1_500L) {
                    ensureChannels(appCtx)
                    nm?.notify(NOTIFICATION_DONE_ID, buildDoneNotification(appCtx, session))
                }
            }
        }

        fun dismissDoneNotification(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_DONE_ID)
            }
        }

        private fun ensureChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_PROGRESS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_PROGRESS,
                        "File Operations",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                        description = "Live progress for copy, move, archive extraction, and compression"
                    }
                )
            }
            if (nm.getNotificationChannel(CHANNEL_DONE) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_DONE,
                        "Completed File Operations",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                    }
                )
            }
        }

        private fun openAppPendingIntent(context: Context): PendingIntent {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                4100,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildProgressNotification(context: Context, session: TaskSession?): Notification {
            val title = session?.title ?: context.getString(R.string.app_name)
            val isCancelling = session?.cancelled?.get() == true
            val pct = session?.percent
            val contentText = when {
                isCancelling -> context.getString(R.string.task_cancelling)
                pct != null && !session.detail.isBlank() -> "$pct% · ${session.detail}"
                pct != null -> "$pct%"
                !session?.detail.isNullOrBlank() -> session!!.detail
                else -> ""
            }

            val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
                .setSmallIcon(session?.iconRes ?: R.drawable.ic_archive)
                .setContentTitle(title)
                .setContentText(contentText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentIntent(openAppPendingIntent(context))

            if (session != null) {
                if (session.indeterminate || pct == null) {
                    builder.setProgress(100, 0, true)
                } else {
                    builder.setProgress(100, pct.coerceIn(0, 100), false)
                }
                if (session.cancellable && !isCancelling) {
                    val cancelIntent = Intent(context, FileTaskService::class.java).apply {
                        action = ACTION_CANCEL_TASK
                        putExtra(EXTRA_TASK_ID, session.id)
                    }
                    val cancelPi = PendingIntent.getService(
                        context,
                        session.id,
                        cancelIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    builder.addAction(0, context.getString(R.string.task_cancel), cancelPi)
                }
            }
            return builder.build()
        }

        private fun buildDoneNotification(context: Context, session: TaskSession): Notification {
            return NotificationCompat.Builder(context, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_check)
                .setContentTitle(context.getString(R.string.task_completed))
                .setContentText(session.title)
                .setAutoCancel(true)
                .setSilent(true)
                .setContentIntent(openAppPendingIntent(context))
                .build()
        }
    }
}

