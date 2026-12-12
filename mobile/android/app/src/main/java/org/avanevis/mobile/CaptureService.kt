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
import java.util.UUID

class CaptureService : Service() {
    private val store by lazy { AppStore.get(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var detach: (() -> Unit)? = null
    private var wake: PowerManager.WakeLock? = null
    private var token: String? = null
    private var session: String? = null
    private var status = ""

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == SAVE) {
            if (session == null) stopSelf(startId)
            else if (intent.data?.lastPathSegment == token) finishCapture()
            return START_NOT_STICKY
        }
        if (session != null) return START_NOT_STICKY
        val live = intent?.getBooleanExtra("live", false) == true
        token = UUID.randomUUID().toString()
        try {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "ضبط و تبدیل در لحظه",
                NotificationManager.IMPORTANCE_LOW))
            val initial = notification("آماده‌سازی میکروفون")
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(ID, initial)
            if (store.dictating || store.captureId != null) {
                store.reportCaptureFailure()
                shutdown()
                return START_NOT_STICKY
            }
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AvaNevis:Capture")
            wake?.acquire(3 * 60 * 60 * 1000L)
            if (live) store.startLive() else store.startRecording()
            session = store.captureId
            if (session == null) {
                if (store.snapshot().error == null) store.reportCaptureFailure()
                shutdown()
            } else {
                detach = store.addListener(::refresh)
                refresh()
            }
        } catch (_: RuntimeException) {
            finishCapture()
            shutdown()
            store.reportCaptureFailure()
        }
        return START_NOT_STICKY
    }

    private fun finishCapture() {
        if (session == null || session != store.captureId) return
        store.stopRecording(keep = true, transcribe = false, askForNames = true)
        store.finishLive(save = true, askForNames = true)
    }

    private fun refresh() {
        if (session != store.captureId) {
            shutdown()
            return
        }
        val live = store.snapshot().live
        val next = when {
            live == null -> "ضبط صدا"
            live.finishing -> "در حال ذخیره"
            live.paused -> "تبدیل در لحظه · مکث"
            else -> "تبدیل در لحظه"
        }
        if (next != status) {
            status = next
            runCatching { notifications.notify(ID, notification(next, live?.finishing == true)) }
        }
    }

    private fun notification(title: String, saving: Boolean = false): Notification {
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(OPEN), PendingIntent.FLAG_IMMUTABLE)
        val save = PendingIntent.getService(this, ID, Intent(this, CaptureService::class.java)
            .setAction(SAVE).setData(android.net.Uri.parse("avanevis://save/$token")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("آوانویس · $title")
            .setContentText("برای بازگشت به برنامه لمس کنید.")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                if (!saving) addAction(Notification.Action.Builder(null, "پایان و ذخیره", save).build())
            }.build()
    }

    private fun shutdown() {
        detach?.invoke()
        detach = null
        session = null
        status = ""
        wake?.takeIf { it.isHeld }?.release()
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        detach?.invoke()
        finishCapture()
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val OPEN = "org.avanevis.mobile.OPEN_CAPTURE"
        private const val SAVE = "org.avanevis.mobile.SAVE_CAPTURE"
        private const val CHANNEL = "capture"
        private const val ID = 103

        fun start(context: Context, live: Boolean) {
            try {
                context.startForegroundService(Intent(context, CaptureService::class.java).putExtra("live", live))
            } catch (_: RuntimeException) {
                AppStore.get(context).reportCaptureFailure()
            }
        }
    }
}
