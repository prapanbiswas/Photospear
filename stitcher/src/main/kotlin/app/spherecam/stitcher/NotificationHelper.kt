package app.spherecam.stitcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.spherecam.core.stitch.StitchStage

/**
 * Manages notification channels, throttled foreground progress updates, and completion / failure
 * / timeout notifications per CONTRACT `service_ipc`.
 */
class NotificationHelper(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private var lastPostElapsedMs: Long = 0L
    private var lastVisibleText: String? = null
    private var lastTenths: Int = -1

    fun ensureChannels() {
        val progress = NotificationChannel(
            CHANNEL_PROGRESS,
            appContext.getString(R.string.stitch_notif_channel_progress_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = appContext.getString(R.string.stitch_notif_channel_progress_desc)
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }

        val done = NotificationChannel(
            CHANNEL_DONE,
            appContext.getString(R.string.stitch_notif_channel_done_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = appContext.getString(R.string.stitch_notif_channel_done_desc)
        }

        val error = NotificationChannel(
            CHANNEL_ERROR,
            appContext.getString(R.string.stitch_notif_channel_error_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = appContext.getString(R.string.stitch_notif_channel_error_desc)
        }

        notificationManager.createNotificationChannels(listOf(progress, done, error))
    }

    fun buildInitialForegroundNotification(): Notification {
        val text = appContext.getString(R.string.stitch_notif_preparing_queue)
        return buildProgressNotification(
            jobId = null,
            text = text,
            tenthsOfPercent = 0
        )
    }

    fun formatStageText(stageId: Int, current: Int, total: Int): String {
        val label = StitchStage.fromId(stageId).label
        return if (total > 0) {
            appContext.getString(R.string.stitch_notif_stage_items, label, current, total)
        } else {
            label
        }
    }

    fun maybeUpdateProgress(
        jobId: String,
        stageId: Int,
        tenthsOfPercent: Int,
        current: Int,
        total: Int,
        force: Boolean = false
    ) {
        val clampedTenths = tenthsOfPercent.coerceIn(0, PROGRESS_MAX_TENTHS)
        val text = formatStageText(stageId, current, total)
        val now = SystemClock.elapsedRealtime()
        val changed = text != lastVisibleText || clampedTenths != lastTenths
        if (!changed && !force) return
        if (!force && (now - lastPostElapsedMs) < MIN_PROGRESS_UPDATE_INTERVAL_MS) return

        lastPostElapsedMs = now
        lastVisibleText = text
        lastTenths = clampedTenths

        val notif = buildProgressNotification(
            jobId = jobId,
            text = text,
            tenthsOfPercent = clampedTenths
        )
        notifySafely(NOTIF_PROGRESS_ID, notif)
    }

    fun postCompletionNotification(jobId: String, sessionId: String) {
        val viewerIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("${ServiceIpc.VIEWER_DEEP_LINK_PREFIX}$sessionId")
        ).apply {
            setPackage(appContext.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pendingViewer = PendingIntent.getActivity(
            appContext,
            completionNotifId(jobId),
            viewerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(appContext, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stitch_notification)
            .setContentTitle(appContext.getString(R.string.stitch_notif_done_title))
            .setContentText(appContext.getString(R.string.stitch_notif_done_body))
            .setContentIntent(pendingViewer)
            .setAutoCancel(true)
            .build()

        notifySafely(completionNotifId(jobId), notif)
    }

    fun postFailureNotification(jobId: String, errorLabel: String) {
        val retryIntent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_RETRY
            putExtra(ServiceIpc.EXTRA_JOB_ID, jobId)
            putExtra(ServiceIpc.EXTRA_STARTED_AS_FGS, true)
        }
        val pendingRetry = PendingIntent.getForegroundService(
            appContext,
            errorNotifId(jobId),
            retryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val bodyText = appContext.getString(R.string.stitch_notif_error_body, errorLabel)
        val notif = NotificationCompat.Builder(appContext, CHANNEL_ERROR)
            .setSmallIcon(R.drawable.ic_stitch_notification)
            .setContentTitle(appContext.getString(R.string.stitch_notif_error_title))
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setContentIntent(queueContentIntent())
            .addAction(
                R.drawable.ic_stitch_notification,
                appContext.getString(R.string.stitch_notif_action_retry),
                pendingRetry
            )
            .setAutoCancel(true)
            .build()

        notifySafely(errorNotifId(jobId), notif)
    }

    fun postPausedNotification() {
        val notif = NotificationCompat.Builder(appContext, CHANNEL_ERROR)
            .setSmallIcon(R.drawable.ic_stitch_notification)
            .setContentTitle(appContext.getString(R.string.stitch_notif_paused_title))
            .setContentText(appContext.getString(R.string.stitch_notif_paused_body))
            .setContentIntent(queueContentIntent())
            .setAutoCancel(true)
            .build()

        notifySafely(NOTIF_PAUSED_ID, notif)
    }

    fun cancelPausedNotification() {
        notificationManager.cancel(NOTIF_PAUSED_ID)
    }

    fun postWaitingNotification(reason: app.spherecam.core.stitch.GatePauseReason) {
        if (reason == app.spherecam.core.stitch.GatePauseReason.NONE) {
            cancelWaitingNotification()
            return
        }
        val (titleRes, bodyRes) = when (reason) {
            app.spherecam.core.stitch.GatePauseReason.CHARGING ->
                R.string.stitch_notif_waiting_charger_title to R.string.stitch_notif_waiting_charger_body
            app.spherecam.core.stitch.GatePauseReason.THERMAL ->
                R.string.stitch_notif_cooling_title to R.string.stitch_notif_cooling_body
            app.spherecam.core.stitch.GatePauseReason.LOW_BATTERY ->
                R.string.stitch_notif_low_battery_title to R.string.stitch_notif_low_battery_body
            app.spherecam.core.stitch.GatePauseReason.NONE -> return
        }
        val builder = NotificationCompat.Builder(appContext, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stitch_notification)
            .setContentTitle(appContext.getString(titleRes))
            .setContentText(appContext.getString(bodyRes))
            .setContentIntent(queueContentIntent())
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)

        if (reason == app.spherecam.core.stitch.GatePauseReason.CHARGING) {
            val startNowIntent = Intent(appContext, StitchService::class.java).apply {
                action = ServiceIpc.ACTION_RESUME_QUEUE
                putExtra(ServiceIpc.EXTRA_FORCE_CHARGING_OVERRIDE, true)
                putExtra(ServiceIpc.EXTRA_STARTED_AS_FGS, true)
            }
            val startNowPending = PendingIntent.getForegroundService(
                appContext,
                REQUEST_CODE_START_NOW,
                startNowIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_stitch_notification,
                appContext.getString(R.string.stitch_notif_action_start_now),
                startNowPending
            )
        }

        notifySafely(NOTIF_WAITING_ID, builder.build())
    }

    fun cancelWaitingNotification() {
        notificationManager.cancel(NOTIF_WAITING_ID)
    }

    private fun buildProgressNotification(
        jobId: String?,
        text: String,
        tenthsOfPercent: Int
    ): Notification {
        val cancelIntent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_CANCEL
            if (jobId != null) {
                putExtra(ServiceIpc.EXTRA_JOB_ID, jobId)
            }
        }
        val pendingCancel = PendingIntent.getService(
            appContext,
            REQUEST_CODE_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(appContext, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stitch_notification)
            .setContentTitle(appContext.getString(R.string.stitch_notif_progress_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(PROGRESS_MAX_TENTHS, tenthsOfPercent.coerceIn(0, PROGRESS_MAX_TENTHS), false)
            .setContentIntent(queueContentIntent())
            .addAction(
                R.drawable.ic_stitch_notification,
                appContext.getString(R.string.stitch_notif_action_cancel),
                pendingCancel
            )
            .build()
    }

    private fun queueContentIntent(): PendingIntent {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(ServiceIpc.QUEUE_DEEP_LINK_URI)
        ).apply {
            setPackage(appContext.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_QUEUE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @SuppressLint("MissingPermission")
    private fun notifySafely(id: Int, notification: Notification) {
        if (!hasPostNotificationsPermission()) return
        runCatching {
            NotificationManagerCompat.from(appContext).notify(id, notification)
        }
    }

    private fun hasPostNotificationsPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        const val CHANNEL_PROGRESS = "stitch_progress"
        const val CHANNEL_DONE = "stitch_done"
        const val CHANNEL_ERROR = "stitch_error"

        const val NOTIF_PROGRESS_ID = 1001
        const val NOTIF_PAUSED_ID = 1002
        const val NOTIF_WAITING_ID = 1003

        // Notification progress max scale matching tenthsOfPercent (0..1000).
        private const val PROGRESS_MAX_TENTHS = 1000

        // Throttle notification updates to <= 2 per second (500 ms minimum interval).
        private const val MIN_PROGRESS_UPDATE_INTERVAL_MS = 500L

        private const val COMPLETION_ID_BASE = 2000
        private const val COMPLETION_ID_MASK = 0xFFF
        private const val ERROR_ID_BASE = 6200
        private const val REQUEST_CODE_CANCEL = 9001
        private const val REQUEST_CODE_QUEUE = 9002
        private const val REQUEST_CODE_START_NOW = 9003

        fun completionNotifId(jobId: String): Int =
            COMPLETION_ID_BASE + (jobId.hashCode() and COMPLETION_ID_MASK)

        fun errorNotifId(jobId: String): Int =
            ERROR_ID_BASE + (jobId.hashCode() and COMPLETION_ID_MASK)
    }
}
