package org.avanevis.mobile

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipDescription
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal const val SCREENSHOT_SINCE = "keyboardScreenshotSince"
internal const val SCREENSHOT_TITLE = "پیشنهاد آخرین اسکرین‌شات"
internal const val SCREENSHOT_NOTICE = "برای یافتن اسکرین‌شات‌های جدید، دسترسی به همه عکس‌ها لازم است. فقط پیش‌نمایش آخرین اسکرین‌شات در کیبورد نمایش داده می‌شود. آوانویس عکس را ذخیره نمی‌کند. پس از جاگذاری یا رد، پیشنهاد حذف می‌شود و عکس در گالری می‌ماند."

@Suppress("DEPRECATION")
internal fun screenshotPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

internal fun Context.canReadScreenshots() =
    checkSelfPermission(screenshotPermissions().first()) == PackageManager.PERMISSION_GRANTED

internal fun Context.enableScreenshots(enabled: Boolean) {
    voicePreferences.edit().putLong(SCREENSHOT_SINCE, if (enabled) System.currentTimeMillis() else 0L).apply()
}

internal data class ScreenshotId(val added: Long, val id: Long) : Comparable<ScreenshotId> {
    override fun compareTo(other: ScreenshotId) = compareValuesBy(this, other, { it.added }, { it.id })
}

internal data class ScreenshotOffer(val key: ScreenshotId, val uri: Uri, val mime: String, val preview: Bitmap) {
    fun paste(info: EditorInfo, connection: InputConnection): Boolean {
        if (info.packageName.isNullOrBlank() ||
            KeyboardField(info.inputType, info.imeOptions, false).privateEditor ||
            info.contentMimeTypes?.any { ClipDescription.compareMimeTypes(mime, it) } != true) return false
        return runCatching {
            val payload = InputContentInfo(uri, ClipDescription("Screenshot", arrayOf(mime)), null)
            connection.commitContent(payload, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        }.getOrDefault(false)
    }
}

/** Only an ordering marker survives the input window. No path, URI, thumbnail or image is persisted. */
internal class ScreenshotCursor(private val context: Context) {
    private val saved get() = context.voicePreferences
    private fun last() = ScreenshotId(saved.getLong("shotAdded", -1L), saved.getLong("shotId", -1L))

    fun eligible(key: ScreenshotId): Boolean {
        val prior = last()
        return key > prior || key == prior && !saved.getBoolean("shotUsed", false)
    }

    fun mark(key: ScreenshotId, used: Boolean) {
        if (!eligible(key)) return
        saved.edit().putLong("shotAdded", key.added).putLong("shotId", key.id)
            .putBoolean("shotUsed", used).apply()
    }
}

internal class KeyboardScreenshot(private val context: Context, private val changed: () -> Unit) {
    private val resolver = context.contentResolver
    private val cursor = ScreenshotCursor(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private var reading: Future<*>? = null
    private var watching = false
    private var generation = 0L
    var offer: ScreenshotOffer? = null
        private set

    private val refresh = Runnable { query() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (!watching) return
            main.removeCallbacks(refresh)
            main.postDelayed(refresh, 120)
        }
    }

    private fun available() = context.voicePreferences.getLong(SCREENSHOT_SINCE, 0L) > 0 &&
        context.canReadScreenshots() &&
        context.getSystemService(PowerManager::class.java).isInteractive &&
        !context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    fun start() {
        stop()
        if (!available()) return
        watching = true
        runCatching {
            resolver.registerContentObserver(collection, true, observer)
            if (Build.VERSION.SDK_INT >= 29) resolver.registerContentObserver(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), true, observer)
        }
        query()
    }

    fun stop() {
        generation++
        main.removeCallbacks(refresh)
        reading?.cancel(false)
        reading = null
        if (watching) runCatching { resolver.unregisterContentObserver(observer) }
        watching = false
        offer = null
    }

    fun close() {
        stop()
        worker.shutdownNow()
    }

    fun act(item: ScreenshotOffer, paste: Boolean, info: EditorInfo, connection: InputConnection) {
        if (offer !== item || !watching || !available()) return
        if (paste && !item.paste(info, connection)) return
        cursor.mark(item.key, used = true)
        offer = null
        changed()
    }

    private fun query() {
        if (!watching) return
        val ticket = ++generation
        reading?.cancel(false)
        reading = worker.submit {
            val result = runCatching { if (available()) latest() else null }.getOrNull()
            main.post {
                if (!watching || ticket != generation) return@post
                val next = result?.takeIf { available() && cursor.eligible(it.key) }
                if (next?.key == offer?.key) return@post
                if (next != null) cursor.mark(next.key, used = false)
                offer = next
                changed()
            }
        }
    }

    internal fun latest(): ScreenshotOffer? {
        val since = context.voicePreferences.getLong(SCREENSHOT_SINCE, 0L)
        if (since <= 0L) return null
        val floor = maxOf(since, System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000
        val id = MediaStore.Images.Media._ID
        val added = MediaStore.Images.Media.DATE_ADDED
        val mime = MediaStore.Images.Media.MIME_TYPE
        val bucket = MediaStore.Images.Media.BUCKET_DISPLAY_NAME
        val name = MediaStore.Images.Media.DISPLAY_NAME
        // Match screenshot albums and OEM filenames. Ignore ordinary downloads and chat attachments.
        val albums = listOf("Screenshots", "Screen shots", "Screen captures", "اسکرین‌شات‌ها",
            "عکس‌های صفحه", "لقطات الشاشة", "لقطات شاشة")
        val prefixes = listOf("Screenshot%", "Screen Shot%", "اسکرین‌شات%", "لقطة شاشة%")
        val selection = buildString {
            append("$added >= ? AND (")
            append(albums.joinToString(" OR ") { "$bucket LIKE ?" })
            append(" OR (")
            if (Build.VERSION.SDK_INT >= 29) {
                val path = MediaStore.Images.Media.RELATIVE_PATH
                append("($path LIKE 'Pictures/%' OR $path LIKE 'DCIM/%') AND ")
            }
            append(prefixes.joinToString(" OR ", "(", ")") { "$name LIKE ?" })
            append("))")
            if (Build.VERSION.SDK_INT >= 29) append(" AND ${MediaStore.Images.Media.IS_PENDING}=0")
            if (Build.VERSION.SDK_INT >= 30) append(" AND ${MediaStore.Images.Media.IS_TRASHED}=0")
        }
        val args = (listOf(floor.toString()) + albums + prefixes).toTypedArray()
        resolver.query(collection, arrayOf(id, added, mime), selection, args, "$added DESC, $id DESC")?.use { rows ->
            if (!rows.moveToFirst()) return null
            val key = ScreenshotId(rows.getLong(1), rows.getLong(0))
            if (!cursor.eligible(key)) return null
            val type = rows.getString(2) ?: return null
            if (type !in setOf("image/png", "image/jpeg", "image/webp", "image/heic", "image/heif")) return null
            val uri = ContentUris.withAppendedId(collection, key.id)
            val image = thumbnail(uri) ?: return null
            return ScreenshotOffer(key, uri, type, image)
        }
        return null
    }

    private fun thumbnail(uri: Uri): Bitmap? {
        // Decode a sampled preview into RAM only, without creating any temporary files.
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 192) opts.inSampleSize *= 2
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }
}
