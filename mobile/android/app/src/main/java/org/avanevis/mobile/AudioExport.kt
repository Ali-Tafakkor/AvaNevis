package org.avanevis.mobile

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

internal object AudioExport {
    private const val DIRECTORY = "shared-audio"
    private const val EXPIRY_MS = 24 * 60 * 60 * 1000L
    private val key = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val recording = Regex("[A-Za-z0-9_-]+\\.(wav|m4a)")
    private val invalid = Regex("[\\\\/:*?\"<>|\\p{Cntrl}\\u202A-\\u202E\\u2066-\\u2069]")

    fun fileName(title: String, extension: String) = safeStem(title) + "." + extension

    fun safeStem(title: String, maxChars: Int = 110, maxBytes: Int = 230): String {
        val stem = ResultNames.stem(title.replace(invalid, "_").trim().trim('.')).trim().trim('.')
        // Android file systems limit a path component in bytes, not Kotlin characters.
        var end = minOf(stem.length, maxChars)
        while (end > 0 && (stem[end - 1].isHighSurrogate() || stem.substring(0, end).toByteArray().size > maxBytes)) end--
        return stem.take(end).ifBlank { "آوانویس" }
    }

    fun mime(uri: Uri): String = when (uri.lastPathSegment?.substringAfterLast('.')) {
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "txt" -> "text/plain"
        else -> throw FileNotFoundException()
    }

    private fun localRecording(context: Context, source: Uri): File? {
        if (source.scheme != "file") return null
        val file = source.path?.let(::File) ?: return null
        return file.takeIf { it.parentFile == File(context.noBackupFilesDir, "media") && recording.matches(it.name) }
    }

    // The last segment is a display name only. The provider opens the private recording read-only,
    // so originals do not need free space for another copy and are never subject to cache cleanup.
    fun original(context: Context, source: Uri, name: String): Uri? {
        val file = localRecording(context, source) ?: return null
        return Uri.Builder().scheme("content").authority(context.packageName + ".audio")
            .appendPath("recording").appendPath(file.name).appendPath(fileName(name, file.extension)).build()
    }

    enum class Action { SAVE, SHARE, SHARE_TEXT }

    data class Output(
        val uri: Uri,
        val original: Uri?,
        val kind: InputKind,
        val action: Action,
        val text: Uri? = null,
        val title: String? = null,
    ) {
        val format get() = uri.lastPathSegment!!.substringAfterLast('.')
    }

    data class Prepared(val output: Output?, val warning: String? = null, val textShare: Intent? = null)

    /** A chooser may parcel the message more than once. Keep large transcripts out of Binder. */
    fun shareTranscript(context: Context, text: String, name: String, title: String): Intent {
        val intent = if (text.length <= 64 * 1024) {
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        } else {
            shareIntent(prepareText(context, text, name))
        }
        return intent.putExtra(Intent.EXTRA_SUBJECT, title)
    }

    fun prepareOutput(context: Context, diagnostics: MobileDiagnostics, source: Uri, name: String, kind: InputKind,
        action: Action, useOriginal: Boolean, text: String? = null, textName: String? = null, title: String? = null): Prepared {
        val original = original(context, source, name)
        if (original != null) {
            try {
                file(context, original)
            } catch (failure: Exception) {
                diagnostics.audioExport(kind, action, original.lastPathSegment!!.substringAfterLast('.'), "failed", "load", failure)
                return Prepared(null, "فایل ضبط‌شده در دسترس نیست یا محتوایی ندارد.")
            }
        }
        var warning: String? = null
        var phase = "setup"
        val audio = if (useOriginal) requireNotNull(original) else try {
            prepare(context, source, name) { phase = it }
        } catch (failure: Throwable) {
            if (failure !is Exception && failure !is LinkageError && failure !is OutOfMemoryError) throw failure
            diagnostics.audioExport(kind, action, "mp3", "failed", phase, failure)
            if (original == null) return Prepared(null, "ساخت MP3 انجام نشد. دسترسی فایل و فضای گوشی را بررسی کنید.")
            warning = "ساخت MP3 انجام نشد. فایل اصلی ضبط در دسترس است."
            original
        }
        val output = Output(audio, original, kind, action, title = title)
        if (action != Action.SHARE_TEXT) return Prepared(output, warning)
        return try {
            val attachment = prepareText(context, requireNotNull(text), requireNotNull(textName))
            Prepared(output.copy(text = attachment), warning)
        } catch (failure: Exception) {
            diagnostics.audioExport(kind, action, output.format, "failed", "setup", failure)
            Prepared(output.copy(action = Action.SHARE), listOfNotNull(warning,
                "پیوست متن آماده نشد. می‌توانید صدا را جداگانه بفرستید.").joinToString(" "))
        }
    }

    fun prepare(context: Context, source: Uri, name: String, onPhase: (String) -> Unit = {}): Uri {
        val output = createFile(context, fileName(name, "mp3"))
        try {
            output.outputStream().buffered().use { stream ->
                val handle = NativeMp3.open(AudioDecoder.SAMPLE_RATE, 48)
                if (handle == 0L) throw EncoderUnavailable()
                try {
                    val frame = ShortArray(NativeMp3.frameSize(handle))
                    var used = 0
                    fun sample(value: Short) {
                        frame[used++] = value
                        if (used == frame.size) {
                            stream.write(NativeMp3.encode(handle, frame))
                            used = 0
                        }
                    }
                    onPhase("decode")
                    val wav = localRecording(context, source)?.takeIf { it.extension == "wav" }
                    if (wav != null) {
                        LiveWav.read(wav) { samples, count ->
                            for (i in 0 until count) sample(samples[i])
                        }
                    } else {
                        AudioDecoder(context).process(source, { false }) { samples, _, _ ->
                            for (value in samples) sample((value.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        }
                    }
                    onPhase("finish")
                    if (used != 0) {
                        frame.fill(0, used)
                        stream.write(NativeMp3.encode(handle, frame))
                    }
                    // Finish the final analysis window before flushing the encoder's bitstream.
                    frame.fill(0)
                    repeat(2) { stream.write(NativeMp3.encode(handle, frame)) }
                    stream.write(NativeMp3.encode(handle, null))
                } finally {
                    NativeMp3.close(handle)
                }
            }
            if (output.length() == 0L) throw EncoderUnavailable()
            return shareUri(context, output)
        } catch (failure: Throwable) {
            output.delete()
            output.parentFile?.delete()
            throw failure
        }
    }

    private fun prepareText(context: Context, text: String, name: String): Uri {
        val output = createFile(context, fileName(name, "txt"))
        try {
            output.writeText(text)
            return shareUri(context, output)
        } catch (failure: Exception) {
            output.delete()
            output.parentFile?.delete()
            throw failure
        }
    }

    internal fun removeExpired(context: Context) {
        val root = File(context.cacheDir, DIRECTORY)
        val cutoff = System.currentTimeMillis() - EXPIRY_MS
        root.listFiles()?.filter { key.matches(it.name) && it.lastModified() < cutoff }
            ?.forEach { dir ->
                dir.listFiles()?.forEach(File::delete)
                dir.delete()
            }
    }

    private fun createFile(context: Context, name: String): File {
        removeExpired(context)
        val root = File(context.cacheDir, DIRECTORY)
        val directory = File(root, UUID.randomUUID().toString())
        if (!directory.mkdirs()) throw IOException("Could not create share cache")
        return File(directory, name)
    }

    private fun shareUri(context: Context, file: File) = Uri.Builder().scheme("content")
        .authority("${context.packageName}.audio").appendPath(requireNotNull(file.parentFile).name)
        .appendPath(file.name).build()

    fun file(context: Context, uri: Uri): File {
        val parts = uri.pathSegments
        if (uri.scheme != "content" || uri.authority != "${context.packageName}.audio" ||
            parts.any { invalid.containsMatchIn(it) }) throw FileNotFoundException()
        val file = when {
            parts.size == 2 && key.matches(parts[0]) && parts[1].substringAfterLast('.') in setOf("mp3", "txt") -> {
                val dir = File(File(context.cacheDir, DIRECTORY), parts[0])
                if (dir.lastModified() < System.currentTimeMillis() - EXPIRY_MS) throw FileNotFoundException()
                File(dir, parts[1])
            }
            parts.size == 3 && parts[0] == "recording" && recording.matches(parts[1]) &&
                parts[2].endsWith("." + parts[1].substringAfterLast('.')) ->
                File(File(context.noBackupFilesDir, "media"), parts[1])
            else -> throw FileNotFoundException()
        }
        return file.takeIf { it.isFile && it.length() > 0 && it.canonicalFile == File(it.parentFile!!.canonicalFile, it.name) }
            ?: throw FileNotFoundException()
    }

    fun save(context: Context, audio: Uri, target: Uri) {
        copy(file(context, audio)) { DocumentOutput.open(context, target) }
    }

    fun copy(source: File, openTarget: () -> OutputStream) {
        val expected = source.length()
        if (expected <= 0) throw FileNotFoundException()
        source.inputStream().use { input ->
            openTarget().use { output ->
                if (input.copyTo(output, 64 * 1024) != expected) throw IOException("Incomplete audio")
            }
        }
    }

    fun shareIntent(audio: Uri, text: Uri? = null, title: String? = null): Intent {
        val type = mime(audio)
        return Intent(if (text == null) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            this.type = if (text == null) type else "*/*"
            val types = if (text == null) arrayOf(type) else arrayOf(type, "text/plain")
            clipData = ClipData("آوانویس", types, ClipData.Item(audio)).apply {
                if (text != null) addItem(ClipData.Item(text))
            }
            if (text == null) putExtra(Intent.EXTRA_STREAM, audio)
            else {
                putExtra(Intent.EXTRA_SUBJECT, title)
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(audio, text))
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    class EncoderUnavailable : IOException()
}

internal object NativeMp3 {
    init { System.loadLibrary("ava_native") }

    external fun open(rate: Int, bitrate: Int): Long
    external fun frameSize(handle: Long): Int
    external fun encode(handle: Long, input: ShortArray?): ByteArray
    external fun close(handle: Long)
}

class SharedAudioProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = AudioExport.mime(uri)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(AudioExport.file(requireNotNull(context), uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, arguments: Array<out String>?,
        sortOrder: String?): Cursor {
        val file = AudioExport.file(requireNotNull(context), uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
            ?.toTypedArray() ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) uri.lastPathSegment else file.length() })
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, arguments: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
