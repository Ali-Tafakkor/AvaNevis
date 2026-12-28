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

/** Synthetic input and isolated workspace. Prefer the staged model for offline QA. */
class KeyboardArchiveInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    @Test
    fun idleWeightsExpireAndNeverCrossModelOrThreadProfiles() {
        val executor = java.util.concurrent.ScheduledThreadPoolExecutor(1)
        val released = java.util.concurrent.LinkedBlockingQueue<Long>()
        val cache = KeyboardModelCache(executor, idleMillis = 80) { released.add(it) }
        try {
            executor.submit {
                cache.release("ava", 3, 10L)
                assertEquals(10L, cache.take("ava", 3))
                cache.release("ava", 3, 10L)
                assertNull(cache.take("rizeh", 3))
                cache.release("rizeh", 3, 11L)
                assertNull(cache.take("rizeh", 2))
                cache.release("rizeh", 2, 12L)
                cache.clear()
                cache.clear()
                cache.release("ava", 3, 13L)
            }.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(10L, 11L, 12L, 13L), List(4) { released.poll(3, TimeUnit.SECONDS) })
            executor.submit { assertNull(cache.take("ava", 3)) }.get(5, TimeUnit.SECONDS)
            assertTrue(released.isEmpty())
        } finally { executor.shutdownNow() }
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
        val closed = CountDownLatch(1)
        var stopAtLastSecond: (() -> Unit)? = null
        override fun start() = resumed.countDown()
        override fun stop() = Unit
        override fun close() = closed.countDown()
        override fun read(buffer: ShortArray, offset: Int): Int {
            val n = minOf(pcm.size - position, buffer.size - offset)
            pcm.copyInto(buffer, offset, position, position + n)
            position += n
            if (position >= pcm.size - AudioDecoder.SAMPLE_RATE) {
                stopAtLastSecond?.invoke()
                stopAtLastSecond = null
            }
            if (n == 0) drained.countDown()
            return n
        }
    }

    private class Session(context: Context, pcm: ShortArray, locked: Boolean, archive: Boolean = true) {
        val recording = KeyboardSession.create(context, context.packageName, true, archive).apply { detached = locked }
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
        val archive = File(app.cacheDir, "qa-model.zip").takeIf(File::isFile)?.let(Uri::fromFile)
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "ime-check-").toFile()
        val preferences = mutableSetOf<String>()
        val delayFirstWrite = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstWriteEntered = CountDownLatch(1)
        val allowFirstWrite = CountDownLatch(1)
        val archiveEntered = CountDownLatch(1)
        val releaseArchive = CountDownLatch(1)
        val blockArchive = java.util.concurrent.atomic.AtomicBoolean(false)
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = root
            override fun getPackageManager(): android.content.pm.PackageManager {
                if (Thread.currentThread().name == "ime-audio-archive" && delayFirstWrite.compareAndSet(true, false)) {
                    firstWriteEntered.countDown()
                    allowFirstWrite.await(40, TimeUnit.SECONDS)
                }
                if (blockArchive.get() && Thread.currentThread().name == "ime-audio-archive") {
                    archiveEntered.countDown()
                    releaseArchive.await(40, TimeUnit.SECONDS)
                }
                return app.packageManager
            }
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences((root.name + "-" + name).also { preferences.add(it) }, Context.MODE_PRIVATE)
        }
        // Construct a completely separate store, never touching AppStore.get or its installed user data.
        val store = AppStore::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        val storage = WorkspaceStorage(context)
        fun worker(name: String) = AppStore::class.java.getDeclaredField(name).apply { isAccessible = true }
            .get(store) as ExecutorService
        fun persisted(): WorkspaceStorage.Saved {
            // The UI can receive results before the persistence thread completes.
            onMain { Unit }
            return worker("workspaceWrites").submit<WorkspaceStorage.Saved> { storage.read() }.get(10, TimeUnit.SECONDS)
        }
        fun awaitArchive(session: Session): WorkspaceStorage.Saved {
            session.recording.archiveFinished.get(15, TimeUnit.SECONDS)
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            val pending = AppStore::class.java.getDeclaredField("finishingArchives").apply { isAccessible = true }
            while (onMain { (pending.get(store) as Set<*>).contains(session.job.id) }) {
                assertTrue(android.os.SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(10)
            }
            return persisted()
        }
        try {
            AvaModel(context).install(Language.ENGLISH, { false }, archive) {}
            val wav = instrumentation.context.assets.open("jfk-inaugural-sample.wav").use { it.readBytes() }
            val speech = ShortArray((wav.size - 44) / 2)
            ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(speech)
            fun begin(locked: Boolean = false, delayAudio: Boolean = false): Session {
                val pcm = if (locked) speech + ShortArray(11 * AudioDecoder.SAMPLE_RATE) else speech
                val run = Session(context, pcm, locked)
                delayFirstWrite.set(delayAudio)
                assertTrue(onMain { run.start(store) })
                if (!locked) {
                    assertTrue(run.source.drained.await(20, TimeUnit.SECONDS))
                    assertTrue(run.spoke.get(30, TimeUnit.SECONDS).isNotBlank())
                    var partial = persisted()
                    assertTrue(partial.queue.isEmpty())
                    assertEquals(run.job.id, partial.history.single().id)
                    assertTrue(partial.history.single().partial)
                    if (delayAudio) {
                        assertTrue(firstWriteEntered.await(5, TimeUnit.SECONDS))
                        assertTrue(partial.recordings.isEmpty())
                        assertNull(partial.history.single().recordingSource)
                        allowFirstWrite.countDown()
                    }
                    // The archive may start after the entire utterance was recognized.
                    // It must attach without waiting for another word or a pause.
                    val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
                    while (partial.recordings.isEmpty() && android.os.SystemClock.elapsedRealtime() < deadline) {
                        Thread.sleep(10)
                        partial = persisted()
                    }
                    assertEquals(run.job.id, partial.recordings.single().id)
                    assertEquals(Uri.fromFile(run.recording.file), partial.history.single().recordingSource)
                    assertTrue(requireNotNull(partial.recordings.single().durationMillis) > 0L)
                    assertFalse(onMain { store.deleteTranscripts(setOf(run.job.id)) })
                    assertFalse(onMain { store.deleteRecordings(setOf(run.job.id)) })
                    assertTrue(onMain { store.savedRecordings().isEmpty() })
                }
                return run
            }

            val run = begin()
            val paused = CompletableFuture<Unit>()
            val unregister = onMain {
                val remove = store.addListener {
                    if (run.job.action == LiveCapture.Action.PAUSE) paused.complete(Unit)
                }
                store.pauseKeyboard(run.job)
                remove
            }
            paused.get(10, TimeUnit.SECONDS)
            val saved = persisted()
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
            val finished = awaitArchive(run)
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

            val cancelled = begin(delayAudio = true)
            onMain { cancelled.job.action = LiveCapture.Action.CANCEL }
            cancelled.done.get(30, TimeUnit.SECONDS)
            awaitArchive(cancelled)
            assertFalse(cancelled.recording.file.exists())
            assertTrue(storage.read().recordings.isEmpty())
            assertTrue(storage.read().history.isEmpty())
            assertNull(onMain { store.pendingFor(context.packageName) })

            val exited = begin()
            onMain { store.finishKeyboard(exited.job, partial = true) }
            exited.done.get(30, TimeUnit.SECONDS)
            assertTrue(awaitArchive(exited).history.single().partial)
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
            assertEquals(final.text, awaitArchive(detached).history.single().text)
            assertEquals(final.samples * 2 + 44, detached.recording.file.length())
            assertNull(onMain { store.pendingFor("different.host") })
            assertEquals(final.text, onMain { store.pendingFor(context.packageName) })
            assertTrue(onMain { store.deleteTranscripts(setOf(detached.job.id)) })
            assertNull(onMain { store.pendingFor(context.packageName) })

            // Stop before inference is even allowed to start, with ~1 s still buffered
            // in the source. Both startup and tail samples must make it to the model.
            store.discardIdleModel()
            val gate = CountDownLatch(1)
            worker("recognition").execute { gate.await(30, TimeUnit.SECONDS) }
            blockArchive.set(true)
            val cold = Session(context, speech, false)
            cold.source.stopAtLastSecond = { cold.job.action = LiveCapture.Action.SAVE }
            try {
                assertTrue(onMain { cold.start(store) })
                assertTrue(cold.source.closed.await(10, TimeUnit.SECONDS))
                assertEquals(speech.size.toLong(), cold.job.samplesRead)
                assertFalse(cold.done.isDone)
                assertTrue(archiveEntered.await(5, TimeUnit.SECONDS))
            } finally { gate.countDown() }
            val drained = cold.done.get(30, TimeUnit.SECONDS)
            assertFalse(drained.interrupted)
            assertEquals(speech.size.toLong(), drained.samples)
            assertTrue(drained.text.contains("fellow Americans", ignoreCase = true))
            assertFalse(cold.recording.archiveFinished.isDone)
            assertNull(onMain { store.snapshot().dictationId })

            // A second, unarchived dictation remains usable during a stalled WAV save.
            // Its temporary lock-screen handoff is available only in the same app.
            val temporary = Session(context, speech + ShortArray(11 * AudioDecoder.SAMPLE_RATE), true, archive = false)
            assertTrue(onMain { temporary.start(store) })
            val ephemeral = temporary.done.get(30, TimeUnit.SECONDS)
            assertTrue(ephemeral.text.contains("fellow Americans", ignoreCase = true))
            assertEquals(ephemeral.text, onMain { store.pendingFor(context.packageName) })
            assertNull(onMain { store.pendingFor("different.host") })
            assertFalse(temporary.recording.file.exists())
            assertTrue(persisted().history.none { it.id == temporary.job.id })
            releaseArchive.countDown()
            val recovered = awaitArchive(cold)
            assertEquals(cold.job.id, recovered.recordings.single { it.id == cold.job.id }.id)
            assertEquals(drained.text, recovered.history.single().text)
            assertTrue(recovered.recordings.none { it.id == temporary.job.id })
            assertArrayEquals(wav.copyOfRange(44, wav.size), cold.recording.file.readBytes().drop(44).toByteArray())

            // Reusing weights must never reuse the previous session's words or its PCM.
            val silent = Session(context, ShortArray(11 * AudioDecoder.SAMPLE_RATE), true, archive = false)
            assertTrue(onMain { silent.start(store) })
            assertTrue(silent.done.get(30, TimeUnit.SECONDS).text.isBlank())
            assertFalse(silent.recording.file.exists())
            assertNull(onMain { store.pendingFor(context.packageName) })
            assertEquals(recovered, persisted())
        } finally {
            allowFirstWrite.countDown()
            releaseArchive.countDown()
            onMain { store.keyboardCapture?.action = LiveCapture.Action.CANCEL }
            store.discardIdleModel()
            for (name in listOf("recognition", "imports", "workspaceWrites")) {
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
