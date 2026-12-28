package org.avanevis.mobile

import android.app.Activity
import android.app.KeyguardManager
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.widget.Toast

/**
 * Local document selection for the IME. No InputConnection is retained. The result is a
 * short-lived URI only; no bytes, filename, or URI are saved in preferences or the workspace.
 * The first tap can only pick, the second may insert into a compatible editor of the same app.
 */
@Suppress("DEPRECATION")
class KeyboardGifPicker : Activity() {
    private val requestId get() = intent.getLongExtra("request", -1)
    private var dialog: MobileDialog? = null
    private var checking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val state = current()
        if (state == null || state.id != requestId || locked(this)) {
            finish()
            return
        }
        if (intent.action == SHARE) {
            if (state.uri != null) confirmShare(state) else finish()
            return
        }
        if (savedInstanceState != null) {
            // If rotation happened after the result, the worker already owns validation.
            if (savedInstanceState.getBoolean("checking")) finish()
            return
        }
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(MIME)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivityForResult(picker, PICK)
        } catch (_: RuntimeException) {
            fail("انتخاب فایل در این دستگاه در دسترس نیست.")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("checking", checking)
        super.onSaveInstanceState(outState)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val state = current()
        if (state == null || state.id != requestId || locked(this) ||
            requestCode != PICK || resultCode != RESULT_OK) return fail()
        val uri = data?.data
        if (uri == null || uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty() ||
            uri.authority?.substringAfterLast('@')?.startsWith("$packageName.") == true) {
            return fail("یک تصویر GIF از حافظهٔ گوشی انتخاب کنید.")
        }
        // Verify only the chosen local document, off the UI thread, without decoding it.
        val app = applicationContext
        checking = true
        val timeout = Runnable {
            if (current()?.id == state.id) fail("خواندن تصویر بیش از حد طول کشید.")
            else finish()
        }
        main.postDelayed(timeout, 8_000L)
        Thread({
            val valid = runCatching {
                app.contentResolver.getType(uri) == MIME &&
                    app.contentResolver.openInputStream(uri)?.use { source ->
                        val magic = ByteArray(6)
                        java.io.DataInputStream(source).readFully(magic)
                        when (String(magic, Charsets.US_ASCII)) {
                            "GIF87a", "GIF89a" -> true
                            else -> false
                        }
                    } == true
            }.getOrDefault(false)
            main.post {
                main.removeCallbacks(timeout)
                if (current()?.id == state.id && !locked(app)) {
                    if (valid && GifReadGrant.hold(this, uri, TTL)) {
                        pending = state.copy(uri = uri, expires = SystemClock.elapsedRealtime() + TTL)
                        scheduleClear()
                        message(app, if (state.acceptsGif) "برای درج در همین برنامه، دوباره GIF را بزنید."
                            else "این کادر GIF نمی‌پذیرد. برای اشتراک‌گذاری، دوباره GIF را بزنید.")
                    } else {
                        clear()
                        message(app, "این فایل GIF معتبر یا قابل خواندن نیست.")
                    }
                }
                finish()
            }
        }, "ime-gif-check").start()
    }

    private fun confirmShare(state: Request) {
        val uri = state.uri ?: return finish()
        val prompt = MobileDialog(this, MobileStyle(this), "اشتراک‌گذاری GIF", MobileIcon.SHARE)
        dialog = prompt
        prompt.message("این کادر درج مستقیم تصویر را نپذیرفت. برای فرستادن فایل، برنامهٔ مقصد را خودتان انتخاب کنید.")
        prompt.primary("انتخاب برنامه") {
            if (current()?.id == state.id && !locked(this)) {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = MIME
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData("GIF", arrayOf(MIME), ClipData.Item(uri))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    startActivity(Intent.createChooser(share, tr("اشتراک‌گذاری GIF")))
                } catch (_: RuntimeException) {
                    message(this, "اشتراک‌گذاری این تصویر ممکن نشد.")
                }
            } else message(this, "زمان انتخاب تصویر به پایان رسید.")
            prompt.dismiss()
        }
        prompt.secondary("انصراف")
        prompt.setOnDismissListener { fail() }
        prompt.show()
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun fail(reason: String? = null) {
        if (pending?.id == requestId) clear()
        reason?.let { message(this, it) }
        finish()
    }

    private data class Request(val id: Long, val target: String, val acceptsGif: Boolean, val expires: Long,
                               val uri: Uri? = null)

    companion object {
        private const val MIME = "image/gif"
        private const val PICK = 371
        private const val SHARE = "org.avanevis.mobile.SHARE_CHOSEN_GIF"
        internal const val TTL = 60_000L
        private val main = Handler(Looper.getMainLooper())
        private var pending: Request? = null
        private var nextId = 0L
        private val expire = Runnable { clear() }

        private fun message(context: Context, value: String) =
            Toast.makeText(context.applicationContext, tr(value), Toast.LENGTH_LONG).show()

        private fun accepts(info: EditorInfo) =
            info.contentMimeTypes?.any { ClipDescription.compareMimeTypes(MIME, it) } == true

        private fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java).isDeviceLocked

        private fun scheduleClear() {
            main.removeCallbacks(expire)
            pending?.let { main.postDelayed(expire, (it.expires - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) }
        }

        private fun current(): Request? {
            if ((pending?.expires ?: Long.MAX_VALUE) <= SystemClock.elapsedRealtime()) clear()
            return pending
        }

        fun clear() {
            main.removeCallbacks(expire)
            pending = null
        }

        fun ready(info: EditorInfo): Boolean = current()?.let {
            val field = KeyboardField(info.inputType, info.imeOptions, false)
            it.target == info.packageName && it.uri != null && !field.privateEditor && field.page == KeyPage.LETTERS
        } == true

        fun choose(context: Context, info: EditorInfo, input: InputConnection) {
            val target = info.packageName
            val field = KeyboardField(info.inputType, info.imeOptions, locked(context))
            if (target.isNullOrBlank() || field.privateEditor || field.page != KeyPage.LETTERS) return clear()
            val active = current()?.takeIf { it.target == target }
            val uri = active?.uri
            if (uri != null && accepts(info)) {
                val inserted = runCatching {
                    val payload = InputContentInfo(uri, ClipDescription("GIF", arrayOf(MIME)), null)
                    input.commitContent(payload, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
                }.getOrDefault(false)
                if (inserted) return clear()
            }
            val request = if (uri != null) checkNotNull(active) else {
                clear()
                Request(++nextId, target, accepts(info), SystemClock.elapsedRealtime() + 180_000L).also {
                    pending = it
                    scheduleClear()
                }
            }
            val intent = Intent(context, KeyboardGifPicker::class.java)
                .putExtra("request", request.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            if (uri != null) intent.action = SHARE
            try {
                context.startActivity(intent)
            } catch (_: RuntimeException) {
                clear()
                message(context, "باز کردن انتخابگر GIF ممکن نشد.")
            }
        }
    }
}

/**
 * The picker's document grant normally dies when the picker task finishes. Keep a
 * temporary, read-only grant for the second tap and the recipient's requestPermission().
 * No persistable permission, extra copy, or saved URI. Android also revokes the grant
 * when this service dies, including if the process is stopped early.
 */
class GifReadGrant : Service() {
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val until = intent?.getLongExtra(EXPIRES, 0) ?: 0
        val remaining = (until - SystemClock.elapsedRealtime()).coerceIn(0, KeyboardGifPicker.TTL)
        // Keep the start item (and its grant owner) until stopSelf(startId). A new
        // process has no pending keyboard selection, so release any redelivery at once.
        val restarted = flags and (START_FLAG_REDELIVERY or START_FLAG_RETRY) != 0
        main.postDelayed({ stopSelf(startId) }, if (restarted) 0 else remaining)
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val EXPIRES = "expires"

        internal fun hold(context: Context, uri: Uri, duration: Long): Boolean = runCatching {
            val intent = Intent(context, GifReadGrant::class.java).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(EXPIRES, SystemClock.elapsedRealtime() + duration)
            context.startService(intent) != null
        }.getOrDefault(false)
    }
}
