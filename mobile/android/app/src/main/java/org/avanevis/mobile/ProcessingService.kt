package org.avanevis.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

class ProcessingService : Service() {
    private lateinit var store: AppStore
    private lateinit var notifications: NotificationManager
    private var detach: (() -> Unit)? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastItem: QueueItem? = null

    override fun onCreate() {
        super.onCreate()
        store = AppStore.get(this)
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID, tr("تبدیل آفلاین"), NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            store.cancel()
            if (!store.snapshot().active) stopSelf()
            return START_NOT_STICKY
        }
        val snapshot = store.snapshot()
        try {
            val notification = buildNotification(snapshot.queue.firstOrNull { it.status == JobStatus.PROCESSING })
            when {
                Build.VERSION.SDK_INT >= 35 -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                Build.VERSION.SDK_INT >= 29 -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(NOTIFICATION_ID, notification)
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not promote audio processing service", failure)
            store.reportBackgroundFailure()
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            try {
                val power = getSystemService(PowerManager::class.java)
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AvaNevis:Transcription").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
                }
            } catch (failure: SecurityException) {
                Log.w(TAG, "Wake lock permission is unavailable", failure)
            }
        }
        if (detach == null) detach = store.addListener(::refresh)
        refresh()
        return START_NOT_STICKY
    }

    private fun refresh() {
        val snapshot = store.snapshot()
        if (!snapshot.active) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val item = snapshot.queue.firstOrNull { it.status == JobStatus.PROCESSING }
        val speaker = snapshot.speakerProgress
        if (lastItem?.id == item?.id && lastItem?.progress == item?.progress && lastSpeaker == speaker) return
        lastItem = item
        lastSpeaker = speaker
        notifications.notify(NOTIFICATION_ID, buildNotification(item, speaker))
    }

    private var lastSpeaker: SpeakerProgress? = null

    private fun buildNotification(item: QueueItem?, speaker: SpeakerProgress? = null): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, 1, Intent(this, ProcessingService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        val progress = speaker?.percent ?: item?.progress ?: 0
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(tr(if (speaker == null) "آوانویس · در حال تبدیل" else "آوانویس · تفکیک گویندگان"))
            .setContentText(speaker?.label?.let(::tr) ?: item?.title ?: tr("در حال آماده‌سازی صدا"))
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, progress == 0)
            .addAction(Notification.Action.Builder(null, tr("لغو تبدیل"), cancel).build())
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        store.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        detach?.invoke()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AvaNevis"
        private const val CHANNEL_ID = "transcription"
        private const val NOTIFICATION_ID = 100
        private const val ACTION_CANCEL = "org.avanevis.mobile.CANCEL_TRANSCRIPTION"

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ProcessingService::class.java))
            } catch (failure: RuntimeException) {
                Log.w(TAG, "Could not start audio processing service", failure)
                AppStore.get(context).reportBackgroundFailure()
            }
        }
    }
}
