package org.avanevis.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Started only from the visible keyboard following an explicit microphone action.
 * The service can keep that capture alive, never start or restart a recording. */
class KeyboardCaptureService : Service() {
    private val store by lazy { AppStore.get(this) }
    private var session: LiveCapture? = null
    private var detach: (() -> Unit)? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = store.keyboardCapture
        if (intent?.action == SAVE) {
            if (job != null && intent.data?.lastPathSegment == job.id) store.finishKeyboard(job)
            if (session == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, tr("تایپ صوتی کیبورد"), NotificationManager.IMPORTANCE_LOW))
            val current = job?.takeIf { it.id == intent?.getStringExtra("id") && it.keyboard?.allowLocked == true }
            val archive = current?.keyboard?.archive == true
            val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
                .setAction(if (archive) HISTORY else null).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            val save = PendingIntent.getService(this, ID, Intent(this, KeyboardCaptureService::class.java)
                .setAction(SAVE).setData(Uri.parse("avanevis://finish-keyboard/${current?.id}")),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(tr("آوانویس · تایپ صوتی کیبورد"))
                .setContentText(tr("هنگام قفل، ضبط پس از ۱۰ ثانیه سکوت پایان می‌یابد."))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(null, tr(if (archive) "پایان و ذخیره" else "پایان گفتار"), save).build())
                .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
                .build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, notification)
            if (current == null || !canNotify(this)) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            detach?.invoke()
            session = current
            wake?.takeIf { it.isHeld }?.release()
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "AvaNevis:Keyboard").apply { acquire(125 * 60_000L) }
            current.keyboard?.foreground = true
            detach = store.addListener {
                if (session === current && store.keyboardCapture !== current) {
                    current.keyboard?.foreground = false
                    // The notification action may already have delivered a newer startId.
                    stopSelf()
                }
            }
        } catch (_: RuntimeException) {
            stopSelf(startId)
            unavailable(this)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        detach?.invoke()
        session?.let {
            it.keyboard?.foreground = false
            if (it.keyboard?.detached == true) store.finishKeyboard(it, partial = true)
        }
        wake?.takeIf { it.isHeld }?.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val HISTORY = "org.avanevis.mobile.KEYBOARD_HISTORY"
        private const val SAVE = "org.avanevis.mobile.FINISH_KEYBOARD"
        private const val ID = 107
        private const val CHANNEL = "keyboard-dictation"

        fun canNotify(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        }
        private fun unavailable(context: Context) {
            android.widget.Toast.makeText(context, tr("ضبط هنگام قفل در دسترس نیست. با خروج، ضبط پایان می‌یابد."),
                android.widget.Toast.LENGTH_LONG).show()
        }
        internal fun keepAlive(context: Context, job: LiveCapture) {
            if (job.keyboard?.allowLocked != true) return
            try {
                context.startForegroundService(Intent(context, KeyboardCaptureService::class.java).putExtra("id", job.id))
            } catch (_: RuntimeException) { unavailable(context) }
        }
    }
}
