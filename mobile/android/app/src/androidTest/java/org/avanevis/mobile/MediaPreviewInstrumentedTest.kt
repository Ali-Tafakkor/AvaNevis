package org.avanevis.mobile

import android.content.Intent
import android.net.Uri
import android.widget.SeekBar
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class MediaPreviewInstrumentedTest {
    @Test
    fun replayStopsAtTheSelectedRowAndCancelsEarlierRequests() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val file = File.createTempFile("replay-", ".wav", context.cacheDir)
        val activity = instrument.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun <T> main(block: () -> T): T {
            val task = FutureTask(block)
            instrument.runOnMainSync(task)
            return task.get()
        }
        try {
            instrument.context.assets.open("jfk-inaugural-sample.wav").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val preview = main {
                MediaPreview(activity, Uri.fromFile(file), MobileStyle(activity), "Session").also {
                    activity.setContentView(it)
                }
            }
            instrument.waitForIdleSync()
            val row = Conversation.Row(1, 0.3, 0.9, "first", 0, false, 0)
            val stopped = CountDownLatch(1)
            var previousStops = 0
            main {
                preview.replay(row.copy(start = 1.8, end = 2.8)) { previousStops++ }
                preview.replay(row) { stopped.countDown() }
                assertEquals(1, previousStops)
            }
            assertTrue(stopped.await(10, TimeUnit.SECONDS))
            main {
                val timeline = (0 until preview.childCount).map(preview::getChildAt).filterIsInstance<SeekBar>().single()
                assertTrue("Unexpected stop at ${timeline.progress} ms", timeline.progress in 850..2000)
                assertFalse(preview.replaying)
                preview.replay(row) { previousStops++ }
                preview.pausePlayback()
                preview.pausePlayback()
                assertFalse(preview.replaying)
                assertEquals(2, previousStops)
                preview.replay(row.copy(end = 0.1)) { previousStops++ }
                assertEquals(3, previousStops)
                assertFalse(preview.replaying)
            }
        } finally {
            main { activity.finish() }
            file.delete()
        }
    }
}
