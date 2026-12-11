package org.avanevis.mobile

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AvaLiveCaptureInstrumentedTest {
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
            onMain {
                val root = activity.window.decorView
                val result = requireNotNull(AppStore.get(context).snapshot().liveResult)
                val stored = WorkspaceStorage(context).read().history.single { it.id == id }
                assertEquals(result.text, stored.text)
                assertTrue(stored.text.contains("fellow Americans", ignoreCase = true))
                val recording = File(requireNotNull(stored.recordingSource?.path))
                val header = ByteArray(4)
                assertTrue(recording.length() > 44 && recording.inputStream().use { it.read(header) } == 4 &&
                    header.decodeToString() == "RIFF")
                val viewport = root.findViewById<LiveTranscriptView>(R.id.live_transcript_scroll)
                assertEquals(stored.text, (viewport.getChildAt(0) as TextView).text.toString())
                AppStore.get(context).deleteTranscript(id)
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
