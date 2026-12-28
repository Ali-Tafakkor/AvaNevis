package org.avanevis.mobile

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
    private var projection: MediaProjection? = null
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (session != null && session == store.captureId) {
                store.finishLive(save = true, askForNames = true, interrupted = true)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent.action == SAVE) {
            if (session == null) stopSelf(startId)
            else if (intent.data?.lastPathSegment == token) finishCapture()
            return START_NOT_STICKY
        }
        if (session != null) return START_NOT_STICKY
        val system = intent.action == SYSTEM
        val includeMic = intent.getBooleanExtra(EXTRA_MICROPHONE, false)
        val live = intent.getBooleanExtra("live", false)
        token = UUID.randomUUID().toString()
        try {
            val initial = tr(if (system) "آماده‌سازی ضبط صدای سیستم" else "آماده‌سازی میکروفون")
            promote(initial, system, includeMic)
            if (store.captureId != null) {
                store.reportCaptureFailure(system, "busy")
                shutdown()
                return START_NOT_STICKY
            }
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AvaNevis:Capture")
            wake?.acquire(3 * 60 * 60 * 1000L)
            when {
                system && Build.VERSION.SDK_INT >= 29 -> {
                    val consent = requireNotNull(projectionConsent(intent))
                    val active = requireNotNull(getSystemService(MediaProjectionManager::class.java)
                        .getMediaProjection(Activity.RESULT_OK, consent))
                    projection = active
                    active.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
                    // This session authorizes playback capture. No display surface or video track is created.
                    store.startSystemAudio(active, includeMic)
                }
                system -> throw IllegalStateException("Playback capture requires Android 10")
                live -> store.startLive()
                else -> store.startRecording()
            }
            session = store.captureId
            if (session == null) {
                if (store.snapshot().error == null) store.reportCaptureFailure(system)
                shutdown()
            } else {
                detach = store.addListener(::refresh)
                refresh()
            }
        } catch (error: RuntimeException) {
            finishCapture(interrupted = system)
            shutdown()
            store.reportCaptureFailure(system, if (error is SecurityException) "permission_denied" else "capture_error")
        }
        return START_NOT_STICKY
    }

    private fun promote(title: String, system: Boolean, includeMic: Boolean) {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, tr("ضبط و تبدیل در لحظه"),
            NotificationManager.IMPORTANCE_LOW))
        val initial = notification(title, saving = true)
        when {
            system && Build.VERSION.SDK_INT >= 29 -> {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (includeMic && Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                startForeground(ID, initial, types)
            }
            Build.VERSION.SDK_INT >= 30 -> startForeground(ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else -> startForeground(ID, initial)
        }
    }

    @Suppress("DEPRECATION")
    private fun projectionConsent(intent: Intent): Intent? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(EXTRA_CONSENT, Intent::class.java)
    } else intent.getParcelableExtra(EXTRA_CONSENT)

    private fun finishCapture(interrupted: Boolean = false) {
        if (session == null || session != store.captureId) return
        store.stopRecording(keep = true, transcribe = false, askForNames = true)
        store.finishLive(save = true, askForNames = true, interrupted = interrupted)
    }

    private fun refresh() {
        if (session != store.captureId) {
            shutdown()
            return
        }
        val snapshot = store.snapshot()
        val live = snapshot.live
        val next = when {
            snapshot.recordingPaused -> trf("{0} · مکث", tr("ضبط صدا"))
            live == null -> tr("ضبط صدا")
            live.finishing -> tr("در حال ذخیره")
            live.paused -> trf("{0} · مکث", tr(live.kind.label))
            else -> tr(live.kind.label)
        }
        val detail = live?.takeUnless { it.paused || it.finishing }?.systemAudio?.let {
            "${tr(it.playback.label)} · ${tr(it.microphone.label)}"
        } ?: tr("برای بازگشت به برنامه لمس کنید.")
        val key = "$next\n$detail"
        if (key != status) {
            status = key
            runCatching { notifications.notify(ID, notification(next, live?.finishing == true, detail)) }
        }
    }

    private fun notification(
        title: String, saving: Boolean = false, detail: String = tr("برای بازگشت به برنامه لمس کنید."),
    ): Notification {
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(OPEN), PendingIntent.FLAG_IMMUTABLE)
        val save = PendingIntent.getService(this, ID, Intent(this, CaptureService::class.java)
            .setAction(SAVE).setData(android.net.Uri.parse("avanevis://save/$token")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(trf("آوانویس · {0}", title))
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                if (!saving) addAction(Notification.Action.Builder(null, tr("پایان و ذخیره"), save).build())
            }.build()
    }

    private fun shutdown() {
        detach?.invoke()
        detach = null
        session = null
        status = ""
        releaseProjection()
        wake?.takeIf { it.isHeld }?.release()
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        detach?.invoke()
        finishCapture(interrupted = projection != null)
        releaseProjection()
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun releaseProjection() {
        projection?.let { active ->
            runCatching { active.unregisterCallback(projectionCallback) }
            runCatching { active.stop() }
        }
        projection = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val OPEN = "org.avanevis.mobile.OPEN_CAPTURE"
        private const val SAVE = "org.avanevis.mobile.SAVE_CAPTURE"
        private const val SYSTEM = "org.avanevis.mobile.START_SYSTEM_AUDIO"
        private const val EXTRA_CONSENT = "projection_consent"
        private const val EXTRA_MICROPHONE = "include_microphone"
        private const val CHANNEL = "capture"
        private const val ID = 103

        fun start(context: Context, live: Boolean) {
            try {
                context.startForegroundService(Intent(context, CaptureService::class.java).putExtra("live", live))
            } catch (_: RuntimeException) {
                AppStore.get(context).reportCaptureFailure()
            }
        }

        fun startSystem(context: Context, consent: Intent, includeMicrophone: Boolean) {
            val intent = Intent(context, CaptureService::class.java).setAction(SYSTEM)
                .putExtra(EXTRA_CONSENT, consent).putExtra(EXTRA_MICROPHONE, includeMicrophone)
            try {
                context.startForegroundService(intent)
            } catch (_: RuntimeException) {
                AppStore.get(context).reportCaptureFailure(systemAudio = true)
            }
        }
    }
}
