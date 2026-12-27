package org.avanevis.mobile

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RizehModelInstrumentedTest {
    @Test
    fun modelIdsRespectOldProfilesAndLanguageSupport() {
        assertEquals(SpeechModel.AVA, SpeechModel.fromKey(null))
        assertEquals(SpeechModel.AVA, SpeechModel.fromKey("tinyasr-ar"))
        assertEquals("tinyasr-ar", SpeechModel.AVA.keyFor(Language.ARABIC))
        assertEquals(SpeechModel.RIZEH, SpeechModel.fromKey("shenava-rizeh-v1.6"))
        assertTrue(SpeechModel.RIZEH.supports(Language.PERSIAN))
        assertTrue(SpeechModel.RIZEH.supports(Language.ENGLISH))
        assertFalse(SpeechModel.RIZEH.supports(Language.ARABIC))
    }

    /** Stage the signed-off package in cache/qa-rizeh.zip for offline QA. */
    @Test
    fun rizehInstallsAndRecognizesFileAndLiveSpeech() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "rizeh-check-").toFile()
        val ctx = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("isolated-rizeh-check", Context.MODE_PRIVATE)
        }
        try {
            val model = AvaModel(ctx)
            model.selected = SpeechModel.RIZEH
            val second = AvaModel(ctx)
            assertEquals(SpeechModel.RIZEH, second.selected)
            val pack = File(app.cacheDir, "qa-rizeh.zip").takeIf { it.isFile }
            if (pack != null) {
                assertEquals(RizehPack.ZIP_SIZE, pack.length())
                assertEquals(RizehPack.ZIP_HASH, modelChecksum(pack))
            }
            val progress = mutableListOf<Int>()
            model.install(Language.PERSIAN, { false }, pack?.let(Uri::fromFile)) { progress += it }
            assertEquals(100, progress.last())
            assertEquals(progress.sorted(), progress)
            assertTrue(second.ready(Language.PERSIAN))
            assertTrue(model.ready(Language.ENGLISH))
            assertFalse(second.ready(Language.ARABIC))
            second.selected = SpeechModel.AVA
            assertFalse(model.ready(Language.PERSIAN))
            second.selected = SpeechModel.RIZEH
            val corrupt = File(root, "bad.zip")
            ZipOutputStream(corrupt.outputStream()).use {
                it.putNextEntry(ZipEntry("en-fa.tzf"))
                it.write(byteArrayOf(1))
                it.closeEntry()
            }
            assertTrue(runCatching {
                model.install(Language.PERSIAN, { false }, Uri.fromFile(corrupt)) {}
            }.exceptionOrNull() is IOException)
            assertTrue(runCatching {
                model.install(Language.PERSIAN, { true }, Uri.fromFile(corrupt)) {}
            }.exceptionOrNull() is CancellationException)
            assertTrue(model.ready(Language.PERSIAN))

            val audio = File(root, "test.wav")
            instrumentation.context.assets.open("jfk-inaugural-sample.wav").use { source ->
                audio.outputStream().use { source.copyTo(it) }
            }
            val live = LiveWords()
            val transcript = StringBuilder()
            val handle = model.open(Language.ENGLISH, InferenceProfile.select(ctx).threads)
            try {
                val stream = NativeAva.openLive(handle, "en", 4)
                try {
                    AudioDecoder(ctx).process(Uri.fromFile(audio), { false }) { pcm, _, _ ->
                        for (offset in pcm.indices step 5120) {
                            live.accept(NativeAva.pushLive(stream, pcm.copyOfRange(offset, minOf(pcm.size, offset + 5120))))
                        }
                    }
                    live.accept(NativeAva.finishLive(stream))
                } finally {
                    NativeAva.closeLive(stream)
                }
                AudioDecoder(ctx).process(Uri.fromFile(audio), { false }) { pcm, _, _ ->
                    val file = NativeAva.start(handle, pcm, "en", 4)
                    try {
                        while (true) {
                            val words = NativeAva.next(file) ?: break
                            LiveWords.appendWords(transcript, JSONArray(words))
                        }
                    } finally {
                        NativeAva.closeFile(file)
                    }
                }
            } finally {
                NativeAva.close(handle)
            }
            assertTrue(live.finalText(), live.finalText().contains("fellow americans", ignoreCase = true))
            assertTrue(transcript.toString(), transcript.contains("fellow americans", ignoreCase = true))
        } finally {
            app.deleteSharedPreferences("isolated-rizeh-check")
            root.deleteRecursively()
        }
    }
}
