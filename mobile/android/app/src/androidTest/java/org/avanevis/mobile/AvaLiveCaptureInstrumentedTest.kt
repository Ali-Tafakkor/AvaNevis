package org.avanevis.mobile

import android.content.Intent
import android.content.ContextWrapper
import android.net.Uri
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AvaLiveCaptureInstrumentedTest {
    @Test
    fun migratesLegacyMicrophoneLiveAndImportedSources() {
        val source = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(source.cacheDir.toPath(), "workspace-v1-").toFile()
        val context = object : ContextWrapper(source) {
            override fun getNoBackupFilesDir() = directory
        }
        try {
            val media = File(directory, "media").apply { mkdir() }
            val microphone = Uri.fromFile(File(media, "microphone.m4a").apply { writeText("audio placeholder") })
            val live = Uri.fromFile(File(media, "live.wav").apply { writeText("audio placeholder") })
            val external = Uri.parse("content://example.test/recording.wav")
            fun queue(id: String, uri: Uri) = JSONObject().put("id", id).put("status", "COMPLETE")
                .put("source", uri.toString()).put("language", "fa").put("text", "متن")
            fun history(id: String, title: String, uri: Uri? = null) = JSONObject()
                .put("id", id).put("title", title).put("originalTitle", "$id.wav").put("text", "متن")
                .put("createdAt", 123L).put("language", "fa").put("recordingSource", uri?.toString())
            File(directory, "workspace.json").writeText(JSONObject().put("version", 1)
                .put("queue", JSONArray().put(queue("microphone", microphone)).put(queue("file", external)))
                .put("history", JSONArray().put(history("microphone", "نام متن")).put(history("file", "نام فایل"))
                    .put(history("live", "نام تبدیل زنده", live))).toString())
            val storage = WorkspaceStorage(context)
            val saved = storage.read()
            val transcripts = saved.history.associateBy(Transcript::id)
            assertEquals(InputKind.MICROPHONE, transcripts.getValue("microphone").kind)
            assertEquals(InputKind.LIVE, transcripts.getValue("live").kind)
            assertEquals(InputKind.FILE, transcripts.getValue("file").kind)
            assertEquals(external, transcripts.getValue("file").recordingSource)
            assertEquals("نام متن", saved.recordings.single { it.id == "microphone" }.textTitle)
            assertEquals(2, saved.recordings.size)
            storage.write(saved)
            assertEquals(saved, storage.read())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun finishingARecordingKeepsItsTextAndWavInHistoryAndOnScreen() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val model = AvaModel(context)
        val language = Language.ENGLISH
        val offlineModel = File(context.cacheDir, "qa-model.zip").takeIf(File::isFile)?.let(Uri::fromFile)
        if (!model.ready(language)) model.install(language, { false }, offlineModel) {}
        val wav = instrument.context.assets.open("jfk-inaugural-sample.wav").use { it.readBytes() }
        val input = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val activity = instrument.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

        fun <T> onMain(block: () -> T): T {
            val task = FutureTask(block)
            instrument.runOnMainSync(task)
            return task.get()
        }
        try {
            val id = onMain {
                val store = AppStore.get(context)
                store.setLanguage(language)
                store.startLive { id, file ->
                    LiveCapture(id, file) {
                        object : LiveInput {
                            override fun start() = Unit
                            override fun stop() = Unit
                            override fun close() = Unit
                            override fun read(buffer: ShortArray, offset: Int): Int {
                                val count = minOf(buffer.size - offset, input.remaining())
                                input.get(buffer, offset, count)
                                return count
                            }
                        }
                    }
                }
                requireNotNull(store.snapshot().live).id
            }
            await("live transcript before pressing finish") {
                onMain { AppStore.get(context).snapshot().live?.text?.contains("fellow", ignoreCase = true) == true }
            }
            onMain {
                val root = activity.window.decorView
                val viewport = root.findViewById<LiveTranscriptView>(R.id.live_transcript_scroll)
                assertTrue(viewport.getChildAt(0) is TextView)
                val finish = descendants(root).filterIsInstance<Button>().first { it.text.toString() == "اتمام و ذخیره" }
                assertTrue(finish.performClick())
                assertTrue("The visible text must be checkpointed before finalization",
                    AppStore.get(context).snapshot().history.any { it.id == id })
            }
            await("saved recording") { onMain { AppStore.get(context).snapshot().liveResult?.id == id } }
            val wavSource = onMain {
                val store = AppStore.get(context)
                assertTrue(store.nameRecording(id, "صدای آزمایشی", "متن آزمایشی"))
                requireNotNull(store.snapshot().liveResult?.recordingSource)
            }
            val mp3 = AudioExport.prepare(context, wavSource, "صدای آزمایشی")
            assertEquals("audio/mpeg", context.contentResolver.getType(mp3))
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, mp3, emptyMap())
                val format = extractor.getTrackFormat(0)
                assertEquals("audio/mpeg", format.getString(MediaFormat.KEY_MIME))
                assertEquals(16_000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            } finally {
                extractor.release()
            }
            onMain {
                val root = activity.window.decorView
                val result = requireNotNull(AppStore.get(context).snapshot().liveResult)
                val stored = WorkspaceStorage(context).read().history.single { it.id == id }
                assertEquals(result.text, stored.text)
                assertEquals(InputKind.LIVE, stored.kind)
                assertEquals("متن آزمایشی", stored.title)
                assertEquals("صدای آزمایشی", stored.originalTitle)
                assertTrue(requireNotNull(stored.durationMillis) > 0)
                assertTrue(stored.text.contains("fellow Americans", ignoreCase = true))
                val recording = File(requireNotNull(stored.recordingSource?.path))
                val header = ByteArray(4)
                assertTrue(recording.length() > 44 && recording.inputStream().use { it.read(header) } == 4 &&
                    header.decodeToString() == "RIFF")
                val viewport = root.findViewById<LiveTranscriptView>(R.id.live_transcript_scroll)
                assertEquals(stored.text, (viewport.getChildAt(0) as TextView).text.toString())
                val store = AppStore.get(context)
                assertTrue(store.deleteRecordings(setOf(id)))
                assertTrue(!recording.exists())
                assertEquals(stored.text, store.snapshot().history.single { it.id == id }.text)
                assertEquals(null, store.snapshot().history.single { it.id == id }.recordingSource)
                assertTrue(store.deleteTranscript(id))
            }
        } finally {
            onMain { activity.finish() }
        }
    }

    @Test
    fun newTextKeepsScrollPositionUntilTheReaderReturnsToTheBottom() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        instrument.runOnMainSync {
            val context = instrument.targetContext
            val view = LiveTranscriptView(context, MobileStyle(context))
            val initial = (1..80).joinToString("\n") { "بند $it از متن ضبط زنده" }
            fun layout() {
                view.measure(View.MeasureSpec.makeMeasureSpec(510, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 510, 300)
            }
            view.showText(initial)
            layout()
            assertTrue(view.scrollY > 0 && !view.canScrollVertically(1))
            view.scrollTo(0, 70)
            view.showText("$initial\nادامهٔ ضبط")
            layout()
            assertEquals(70, view.scrollY)
            view.scrollTo(0, Int.MAX_VALUE)
            view.showText("$initial\nپایان ضبط\nبخش نهایی")
            layout()
            assertTrue(!view.canScrollVertically(1))
        }
    }

    @Test
    fun dictationRejectsPasswordsAndNonTextEditors() {
        assertTrue(canDictate(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        assertTrue(canDictate(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE))
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
            assertTrue(!canDictate(InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        }
        assertTrue(!canDictate(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertTrue(!canDictate(InputType.TYPE_NULL))
    }

    @Test
    fun voiceTypingUsesMemoryOnlyAndExcludesOtherSessions() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val model = AvaModel(context)
        val offline = File(context.cacheDir, "qa-model.zip").takeIf(File::isFile)?.let(Uri::fromFile)
        if (!model.ready(Language.ENGLISH)) model.install(Language.ENGLISH, { false }, offline) {}
        val bytes = instrument.context.assets.open("jfk-inaugural-sample.wav").use { it.readBytes() }
        val pcm = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        lateinit var job: LiveCapture
        job = LiveCapture("ime-test", null) {
            object : LiveInput {
                override fun start() = Unit
                override fun stop() = Unit
                override fun close() = Unit
                override fun read(buffer: ShortArray, offset: Int): Int {
                    val count = minOf(buffer.size - offset, pcm.remaining())
                    pcm.get(buffer, offset, count)
                    if (!pcm.hasRemaining()) job.action = LiveCapture.Action.SAVE
                    return count
                }
            }
        }
        val result = java.util.concurrent.CompletableFuture<LiveCapture.Result>()
        val media = File(context.noBackupFilesDir, "media")
        val files = media.list()?.toSet().orEmpty()
        lateinit var before: AppSnapshot
        var sawText = false
        instrument.runOnMainSync {
            val store = AppStore.get(context)
            store.setLanguage(Language.ENGLISH)
            before = store.snapshot()
            assertTrue(store.dictate(job, { if (it.isNotBlank()) sawText = true }, { result.complete(it) }))
            assertTrue(!store.dictate(LiveCapture("second", null), {}, {}))
            store.startRecording()
            assertTrue(!store.snapshot().recording)
        }
        val completed = result.get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(sawText && !completed.interrupted && completed.text.contains("fellow", ignoreCase = true))
        instrument.runOnMainSync {
            val store = AppStore.get(context)
            assertTrue(!store.dictating)
            assertEquals(before, store.snapshot())
        }
        assertEquals(files, media.list()?.toSet().orEmpty())
    }

    @Test
    fun emptyFinalEventsPreserveTheTextPreviouslyShown() {
        val words = LiveWords()
        words.accept("""[{"type":"partial","open":[{"text":"متن"}],"tail":[{"text":"آماده"}]}]""")
        words.accept("""[{"type":"partial","open":[],"tail":[]}]""")
        assertEquals("متن آماده", words.finalText())
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(35)
        }
        throw AssertionError("Timed out waiting for $description")
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
