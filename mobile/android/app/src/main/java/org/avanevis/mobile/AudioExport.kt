package org.avanevis.mobile

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

internal object AudioExport {
    private const val DIRECTORY = "shared-audio"
    private const val EXPIRY_MS = 24 * 60 * 60 * 1000L
    private val key = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun prepare(context: Context, source: Uri, name: String): Uri {
        val root = File(context.cacheDir, DIRECTORY)
        val cutoff = System.currentTimeMillis() - EXPIRY_MS
        root.listFiles()?.filter { key.matches(it.name) && it.lastModified() < cutoff }
            ?.forEach { dir ->
                dir.listFiles()?.forEach(File::delete)
                dir.delete()
            }
        val output = createFile(context, "$name.mp3")
        try {
            output.outputStream().buffered().use { stream ->
                val handle = NativeMp3.open(AudioDecoder.SAMPLE_RATE, 48)
                if (handle == 0L) throw IOException("MP3 encoder unavailable")
                try {
                    val frame = ShortArray(NativeMp3.frameSize(handle))
                    var used = 0
                    AudioDecoder(context).process(source, { false }) { samples, _, _ ->
                        for (sample in samples) {
                            frame[used++] = (sample.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                            if (used == frame.size) {
                                stream.write(NativeMp3.encode(handle, frame))
                                used = 0
                            }
                        }
                    }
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
            if (output.length() == 0L) throw IOException("Empty MP3")
            return shareUri(context, output)
        } catch (failure: Throwable) {
            output.delete()
            output.parentFile?.delete()
            throw failure
        }
    }

    fun prepareText(context: Context, text: String, name: String): Uri {
        val output = createFile(context, "$name.txt")
        output.writeText(text)
        return shareUri(context, output)
    }

    private fun createFile(context: Context, name: String): File {
        val directory = File(File(context.cacheDir, DIRECTORY), UUID.randomUUID().toString())
        if (!directory.mkdirs()) throw IOException("Could not create share cache")
        return File(directory, name)
    }

    private fun shareUri(context: Context, file: File) = Uri.Builder().scheme("content")
        .authority("${context.packageName}.audio").appendPath(requireNotNull(file.parentFile).name)
        .appendPath(file.name).build()

    fun file(context: Context, uri: Uri): File {
        val parts = uri.pathSegments
        if (uri.authority != "${context.packageName}.audio" || parts.size != 2 || !key.matches(parts[0]) ||
            parts[1].substringAfterLast('.') !in setOf("mp3", "txt") ||
            parts[1].contains('/') || parts[1].contains('\\')) throw FileNotFoundException()
        return File(File(File(context.cacheDir, DIRECTORY), parts[0]), parts[1]).takeIf(File::isFile)
            ?: throw FileNotFoundException()
    }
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
    override fun getType(uri: Uri) = if (uri.lastPathSegment?.endsWith(".txt") == true) "text/plain" else "audio/mpeg"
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
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) file.name else file.length() })
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, arguments: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
