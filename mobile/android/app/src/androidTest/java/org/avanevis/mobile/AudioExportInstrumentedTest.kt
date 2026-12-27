package org.avanevis.mobile

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AudioExportInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recording(extension: String, test: (File, MobileDiagnostics) -> Unit) {
        val dir = File(context.noBackupFilesDir, "media").apply { mkdirs() }
        val token = UUID.randomUUID().toString()
        val file = File(dir, "$token.$extension")
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(token, mode)
        }
        try {
            test(file, MobileDiagnostics(isolated))
        } finally {
            file.delete()
            context.deleteSharedPreferences(token)
        }
    }

    @Test
    fun liveWavKeepsEverySampleAndEncodesOlderRecordings() = recording("wav") { file, _ ->
        val pcm = ByteArray(64002) { (it * 17 + 3).toByte() }
        for (old in listOf(false, true)) {
            RandomAccessFile(file, "rw").use {
                LiveWav.begin(it)
                if (old) it.seek(0)
                it.write(pcm)
                LiveWav.finish(it, pcm.size / 2L)
            }
            val expected = if (old) pcm.copyOfRange(44, pcm.size) else pcm
            assertEquals(expected.size + 44L, file.length())
            val read = ByteArrayOutputStream()
            LiveWav.read(file) { data, count ->
                repeat(count) { read.write(data[it].toInt()); read.write(data[it].toInt() shr 8) }
            }
            assertArrayEquals(expected, read.toByteArray())
            val mp3 = AudioExport.prepare(context, Uri.fromFile(file), "آزمایش.MP3")
            assertEquals("آزمایش.mp3", mp3.lastPathSegment)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, mp3, emptyMap())
                val track = extractor.getTrackFormat(0)
                assertEquals("audio/mpeg", track.getString(MediaFormat.KEY_MIME))
                assertEquals(16000, track.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                assertTrue(track.getLong(MediaFormat.KEY_DURATION) > 1_900_000L)
            } finally {
                extractor.release()
                AudioExport.file(context, mp3).delete()
            }
        }
    }

    @Test
    fun failedMp3OffersExactOriginalAndRefreshesTheReport() {
        for ((kind, extension, mime) in listOf(
            Triple(InputKind.MICROPHONE, "m4a", "audio/mp4"),
            Triple(InputKind.LIVE, "wav", "audio/wav"),
            Triple(InputKind.SYSTEM, "wav", "audio/wav"),
        )) recording(extension) { file, diagnostics ->
            val previous = diagnostics.report()
            val data = ByteArray(56321) { it.toByte() } // invalid headers force the fallback
            file.writeBytes(data)
            val result = AudioExport.prepareOutput(context, diagnostics, Uri.fromFile(file), "آزمایش خصوصی.MP3", kind,
                AudioExport.Action.SHARE_TEXT, false, "متن خصوصی", "عنوان", "عنوان")
            val output = requireNotNull(result.output)
            assertNotNull(result.warning)
            assertEquals(output.original, output.uri)
            val resolver = context.contentResolver
            assertEquals(mime, resolver.getType(output.uri))
            assertEquals("آزمایش خصوصی.$extension", output.uri.lastPathSegment)
            assertArrayEquals(data, resolver.openInputStream(output.uri)!!.use { it.readBytes() })
            assertEquals(file, AudioExport.file(context, output.uri))
            resolver.query(output.uri, null, null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(data.size.toLong(), it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
                assertEquals(output.uri.lastPathSegment, it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            }
            val audio = AudioExport.shareIntent(output.uri)
            assertEquals(mime, audio.type)
            assertEquals(Intent.ACTION_SEND, audio.action)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, audio.flags)
            assertEquals(output.uri, audio.clipData!!.getItemAt(0).uri)
            val both = AudioExport.shareIntent(output.uri, output.text, output.title)
            assertEquals(Intent.ACTION_SEND_MULTIPLE, both.action)
            assertEquals(2, both.clipData!!.itemCount)
            assertEquals(mime, both.clipData!!.description.getMimeType(0))
            assertEquals("متن خصوصی", resolver.openInputStream(output.text!!)!!.bufferedReader().use { it.readText() })
            AudioExport.file(context, output.text).delete()
            val current = diagnostics.report()
            assertNotEquals(previous, current)
            assertEquals(current, diagnostics.report())
            assertFalse(current.contains("خصوصی") || current.contains(file.name) || current.contains("file:/"))
            val event = JSONObject(current).getJSONObject("details").getJSONArray("activity").getJSONObject(0)
            assertEquals("mp3", event.getString("format"))
            assertEquals("failed", event.getString("event"))
            assertEquals("decode", event.getString("phase"))
            assertEquals("share_text", event.getString("audio_action"))
            assertEquals(if (kind == InputKind.SYSTEM) "system_audio" else kind.name.lowercase(), event.getString("audio_source"))
            diagnostics.sent(previous)
            assertEquals(current, diagnostics.report())
        }
    }

    @Test
    fun originalDoesNotNeedCacheAndSurvivesWriteFailure() = recording("m4a") { file, diagnostics ->
        val bytes = ByteArray(190123) { it.toByte() }
        file.writeBytes(bytes)
        val blocked = object : ContextWrapper(context) {
            override fun getCacheDir(): File = file // simulate a cache that cannot accept any output
        }
        for (direct in listOf(true, false)) {
            val prepared = AudioExport.prepareOutput(blocked, diagnostics, Uri.fromFile(file), "صدا", InputKind.MICROPHONE,
                AudioExport.Action.SAVE, direct)
            val out = requireNotNull(prepared.output)
            assertEquals(direct, prepared.warning == null)
            assertEquals(out.original, out.uri)
            if (!direct) {
                val event = JSONObject(diagnostics.report()).getJSONObject("details").getJSONArray("activity").getJSONObject(0)
                assertEquals("setup", event.getString("phase"))
            }
            assertThrows(IOException::class.java) {
                AudioExport.copy(file) { object : OutputStream() {
                    override fun write(b: Int) { throw IOException("Write failed") }
                } }
            }
            assertArrayEquals(bytes, file.readBytes())
            val saved = ByteArrayOutputStream()
            AudioExport.copy(file) { saved }
            assertArrayEquals(bytes, saved.toByteArray())
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })!!
                try {
                    AudioExport.save(context, out.uri, target)
                    assertArrayEquals(bytes, resolver.openInputStream(target)!!.use { it.readBytes() })
                } finally {
                    resolver.delete(target, null, null)
                }
            }
        }
    }

    @Test
    fun onlyExistingPrivateRecordingsAreReadableAndNeverWritable() = recording("wav") { file, diagnostics ->
        val source = Uri.fromFile(file)
        val original = AudioExport.original(context, source, "../صدا.mp3")!!
        assertFalse(original.lastPathSegment!!.contains('/'))
        assertTrue(AudioExport.fileName("語".repeat(105), "mp3").toByteArray().size <= 255)
        assertNull(AudioExport.original(context, Uri.fromFile(File(context.cacheDir, file.name)), "test"))
        assertNull(AudioExport.original(context, Uri.fromFile(File(file.parentFile, "abc.media")), "test"))
        assertNull(AudioExport.original(context, Uri.parse("content://external/file.wav"), "test"))
        assertNull(AudioExport.prepareOutput(context, diagnostics, source, "test", InputKind.LIVE, AudioExport.Action.SAVE, true).output)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(FileNotFoundException::class.java) { context.contentResolver.openFileDescriptor(original, "rw") }
        assertThrows(SecurityException::class.java) { AudioExport.save(context, original, original) }
        for (invalid in listOf(original.buildUpon().authority("elsewhere").build(),
            Uri.parse(original.toString().replace(file.name, "..%2F" + file.name)),
            Uri.parse(original.toString().replace(file.name, "workspace.json")),
            Uri.parse(original.toString().removeSuffix(".wav") + ".m4a"))) {
            assertThrows(FileNotFoundException::class.java) { AudioExport.file(context, invalid) }
        }
        file.delete()
        assertThrows(FileNotFoundException::class.java) { AudioExport.file(context, original) }
    }
}
