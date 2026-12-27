package org.avanevis.mobile

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** No device mic, application singleton, normal workspace, or network access. */
class KeyboardArchiveInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    @Test
    fun silenceResetsOnSpeechAndOnlyAppliesWhileDetached() {
        val quiet = ShortArray(10 * AudioDecoder.SAMPLE_RATE)
        val session = KeyboardSession(File("unused"), "test", "example.app", 1, true)
        assertFalse(session.silent(quiet, 0, quiet.size))
        session.detached = true
        assertFalse(session.silent(quiet, 0, quiet.size - 320))
        val voice = ShortArray(324) { 2_500 }
        assertFalse(session.silent(voice, 4, 320))
        assertFalse(session.silent(quiet, 0, quiet.size - 1))
        assertFalse(session.stoppedBySilence)
        assertTrue(session.silent(quiet, quiet.lastIndex, 1))
        assertTrue(session.stoppedBySilence)
        val meter = DictationSilence()
        val constant = ShortArray(320) { if (it % 2 == 0) 1900 else -1900 }
        val changing = ShortArray(320) { if (it % 2 == 0) 4000 else -4000 }
        repeat(650) { assertFalse(meter.append(if (it % 2 == 0) constant else changing, 0, 320)) }
        repeat(499) { assertFalse(meter.append(constant, 0, 320)) }
        assertTrue(meter.append(constant, 0, 320))
    }

    private class SyntheticInput(private val pcm: ShortArray) : LiveInput {
        private var position = 0
        val resumed = CountDownLatch(2)
        val drained = CountDownLatch(1)
        override fun start() = resumed.countDown()
        override fun stop() = Unit
        override fun close() = Unit
        override fun read(buffer: ShortArray, offset: Int): Int {
            val n = minOf(pcm.size - position, buffer.size - offset)
            pcm.copyInto(buffer, offset, position, position + n)
            position += n
            if (n == 0) drained.countDown()
            return n
        }
    }

    private class Session(context: Context, pcm: ShortArray, locked: Boolean) {
        val recording = KeyboardSession.create(context, context.packageName, true).apply { detached = locked }
        val source = SyntheticInput(pcm)
        val job = LiveCapture(recording.file.nameWithoutExtension, null) { source }.apply { keyboard = recording }
        val spoke = CompletableFuture<String>()
        val done = CompletableFuture<LiveCapture.Result>()
        fun start(store: AppStore) = store.dictate(job, { words ->
            if (words.contains("fellow Americans", ignoreCase = true)) spoke.complete(words)
        }, { done.complete(it) }, Language.ENGLISH)
    }

    @Test
    fun keyboardArchivesPauseResumeCancelAndLock() {
        val app = instrumentation.targetContext
        val archive = File(app.cacheDir, "qa-model.zip")
        assertTrue("Stage the offline Ava package at cache/qa-model.zip", archive.isFile)
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "ime-check-").toFile()
        val preferences = mutableSetOf<String>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences((root.name + "-" + name).also { preferences.add(it) }, Context.MODE_PRIVATE)
        }
        // Construct a completely separate store, never touching AppStore.get or its installed user data.
        val store = AppStore::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        val storage = WorkspaceStorage(context)
        try {
            AvaModel(context).install(Language.ENGLISH, { false }, Uri.fromFile(archive)) {}
            val wav = instrumentation.context.assets.open("jfk-inaugural-sample.wav").use { it.readBytes() }
            val speech = ShortArray((wav.size - 44) / 2)
            ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(speech)
            fun begin(locked: Boolean = false): Session {
                val pcm = if (locked) speech + ShortArray(11 * AudioDecoder.SAMPLE_RATE) else speech
                val run = Session(context, pcm, locked)
                assertTrue(onMain { run.start(store) })
                if (!locked) {
                    assertTrue(run.source.drained.await(20, TimeUnit.SECONDS))
                    assertTrue(run.spoke.get(30, TimeUnit.SECONDS).isNotBlank())
                    val partial = onMain { storage.read() }
                    assertTrue(partial.queue.isEmpty())
                    assertEquals(run.job.id, partial.history.single().id)
                    assertTrue(partial.history.single().partial)
                    assertEquals(run.job.id, partial.recordings.single().id)
                    assertFalse(onMain { store.deleteTranscripts(setOf(run.job.id)) })
                    assertFalse(onMain { store.deleteRecordings(setOf(run.job.id)) })
                    assertTrue(onMain { store.savedRecordings().isEmpty() })
                }
                return run
            }

            val run = begin()
            val paused = CompletableFuture<WorkspaceStorage.Saved>()
            val unregister = onMain {
                val remove = store.addListener {
                    if (run.job.action == LiveCapture.Action.PAUSE) paused.complete(storage.read())
                }
                store.pauseKeyboard(run.job)
                remove
            }
            val saved = paused.get(10, TimeUnit.SECONDS)
            onMain { unregister() }
            assertTrue(saved.history.single().partial)
            assertEquals(speech.size * 1000L / AudioDecoder.SAMPLE_RATE, saved.recordings.single().durationMillis)
            assertArrayEquals(wav.copyOfRange(44, wav.size), run.recording.file.readBytes().drop(44).toByteArray())
            onMain { store.pauseKeyboard(run.job) }
            assertTrue(run.source.resumed.await(5, TimeUnit.SECONDS))
            onMain { store.finishKeyboard(run.job) }
            val result = run.done.get(30, TimeUnit.SECONDS)
            assertFalse(result.interrupted)
            assertEquals(speech.size.toLong(), result.samples)
            val finished = storage.read()
            val item = finished.history.single()
            assertFalse(item.partial)
            assertEquals(InputKind.KEYBOARD, item.kind)
            assertEquals(SpeechModel.AVA.label, item.modelLabel)
            assertEquals(result.text, item.text)
            assertTrue(item.text.contains("fellow Americans", ignoreCase = true))
            assertTrue(item.title.matches(Regex(""".+ \d{4}-\d\d-\d\d \d\d-\d\d-\d\d""")))
            assertEquals(item.title, finished.recordings.single().audioTitle)
            assertEquals(item.title, finished.recordings.single().textTitle)
            assertEquals(Uri.fromFile(run.recording.file), item.recordingSource)
            assertNull(onMain { store.snapshot().dictationId })
            assertTrue(onMain { store.deleteTranscripts(setOf(item.id)) })
            assertTrue(run.recording.file.exists())
            assertTrue(onMain { store.deleteRecordings(setOf(item.id)) })
            assertFalse(run.recording.file.exists())

            val cancelled = begin()
            onMain { cancelled.job.action = LiveCapture.Action.CANCEL }
            cancelled.done.get(30, TimeUnit.SECONDS)
            assertFalse(cancelled.recording.file.exists())
            assertTrue(storage.read().recordings.isEmpty())
            assertTrue(storage.read().history.isEmpty())
            assertNull(onMain { store.pendingFor(context.packageName) })

            val exited = begin()
            onMain { store.finishKeyboard(exited.job, partial = true) }
            exited.done.get(30, TimeUnit.SECONDS)
            assertTrue(storage.read().history.single().partial)
            assertTrue(onMain { store.deleteRecordings(setOf(exited.job.id)) })
            assertNull(storage.read().history.single().recordingSource)
            assertTrue(onMain { store.deleteTranscripts(setOf(exited.job.id)) })

            // Let the reader finish itself after the ten seconds of PCM silence.
            val detached = begin(locked = true)
            val final = detached.done.get(40, TimeUnit.SECONDS)
            assertFalse(final.interrupted)
            assertTrue(detached.recording.stoppedBySilence)
            assertEquals(LiveCapture.Action.SAVE, detached.job.action)
            assertTrue(final.text.contains("fellow Americans", ignoreCase = true))
            assertEquals(final.text, storage.read().history.single().text)
            assertEquals(final.samples * 2 + 44, detached.recording.file.length())
            assertNull(onMain { store.pendingFor("different.host") })
            assertEquals(final.text, onMain { store.pendingFor(context.packageName) })
            assertTrue(onMain { store.deleteTranscripts(setOf(detached.job.id)) })
            assertNull(onMain { store.pendingFor(context.packageName) })
        } finally {
            onMain { store.keyboardCapture?.action = LiveCapture.Action.CANCEL }
            for (name in listOf("recognition", "imports")) {
                val executor = AppStore::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .get(store) as ExecutorService
                executor.shutdown()
                executor.awaitTermination(30, TimeUnit.SECONDS)
            }
            instrumentation.waitForIdleSync()
            preferences.forEach { app.deleteSharedPreferences(it) }
            root.deleteRecursively()
        }
    }
}
