package org.avanevis.mobile

import android.widget.Button
import android.widget.CheckBox
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask

class HistoryBrowserInstrumentedTest {
    private val item = Transcript("one", "گزارش یک", "گفت‌وگو با کارشناس ۱۴۰۵", false, 10,
        Language.PERSIAN, originalTitle = "First File.m4a")

    @Test
    fun longButtonLabelsStackWhenNeededAndReturnToARowInWideWindows() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val task = FutureTask {
            val style = MobileStyle(instrument.targetContext)
            val actions = style.buttonRow()
            val first = style.button("Transcription", ButtonStyle.SECONDARY, MobileIcon.FILE) {}
            actions.addView(first, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(style.button("Settings") {}, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            val fit = first.paint.measureText(first.text.toString()).toInt() +
                first.compoundPaddingLeft + first.compoundPaddingRight
            fun measure(width: Int) {
                actions.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY), 0)
                actions.layout(0, 0, width, actions.measuredHeight)
            }
            measure(fit + 10)
            assertEquals(android.widget.LinearLayout.VERTICAL, actions.orientation)
            assertTrue(first.width >= fit)
            assertTrue(actions.getChildAt(1).top >= first.bottom)
            measure(fit * 3)
            assertEquals(android.widget.LinearLayout.HORIZONTAL, actions.orientation)
            assertTrue(kotlin.math.abs(first.width - actions.getChildAt(1).width) <= 1)
            measure(fit + 10)
            assertEquals(android.widget.LinearLayout.VERTICAL, actions.orientation)
            actions.removeViewAt(1)
            measure(fit + 10)
            assertEquals(android.widget.LinearLayout.HORIZONTAL, actions.orientation)
            assertEquals(fit + 10, first.width)
            actions.addView(style.button("New") {}, 0, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            measure(fit + 10)
            assertEquals(android.widget.LinearLayout.VERTICAL, actions.orientation)
            assertTrue(first.top > actions.getChildAt(0).bottom)
        }
        instrument.runOnMainSync(task)
        task.get()
    }

    @Test
    fun localSearchHandlesArabicVariantsDigitsAndSpeakerEdits() {
        val saved = item.copy(conversation = Conversation(mapOf(0 to "سارا", 1 to "رامین"), emptyList(),
            listOf(Conversation.Row(0, 0.0, 1.0, "مصاحبه", 0, false, 0)), listOf(0 to 1)))
        for (text in listOf("يك", "كـارِشناس", "گفتوگو", "۱۴۰۵", "١٤٠٥", "1405", "fIRst", "رامین مصاحبه", "یک file")) {
            assertTrue(text, HistoryQuery(text).matches(saved))
        }
        assertFalse(HistoryQuery("سارا").matches(saved))
        assertFalse(HistoryQuery("يك ناشناخته").matches(saved))
        assertFalse(HistoryQuery(filter = HistoryFilter.PARTIAL).matches(saved))
        assertTrue(HistoryQuery(filter = HistoryFilter.PARTIAL).matches(item.copy(partial = true)))
        assertTrue(HistoryQuery(filter = HistoryFilter.CONVERSATION).matches(saved))
        assertFalse(HistoryQuery(filter = HistoryFilter.CONVERSATION).matches(item))
        assertEquals("گفت‌وگو با کارشناس ۱۴۰۵", saved.text)
        assertEquals("مصاحبه", HistoryQuery("مصاحبه").preview(saved))
        assertEquals("رامین", HistoryQuery("رامين").preview(saved))
        assertEquals("First File.m4a", HistoryQuery("FIRST").preview(saved))
        val long = item.copy(text = "🎙 مـتْن سلـام\n".repeat(160) + "چشم‌انداز ۱۴۰۵")
        val excerpt = HistoryQuery("چشم‌انداز").preview(long)
        assertTrue(excerpt.startsWith("…"))
        assertTrue(excerpt.contains("چشم‌انداز ۱۴۰۵"))
        assertEquals(excerpt, excerpt.toByteArray().toString(Charsets.UTF_8))
    }

    @Test
    fun paginationIsStableAndClampsAfterDeletion() {
        val browser = HistoryBrowser()
        val rows = (0..60).map { item.copy(id = it.toString(), createdAt = it.toLong(), partial = it % 2 == 0) }
        val keys = item.copy(id = "key", kind = InputKind.KEYBOARD)
        val all = browser.find(rows + keys, HistorySection.CONVERSIONS)
        assertEquals(61, all.size)
        assertEquals(4, browser.lastPage)
        assertEquals(rows.reversed(), (0..4).flatMap { browser.showPage(it); browser.visible })
        browser.showPage(Int.MAX_VALUE)
        assertEquals(listOf(rows.first()), browser.visible)
        browser.find(rows.take(30), HistorySection.CONVERSIONS)
        assertEquals(1, browser.page)
        assertEquals(15, browser.visible.size)
        browser.applyQuery(HistoryQuery("گزارش", HistoryFilter.PARTIAL))
        assertEquals(0, browser.page)
        assertEquals(31, browser.find(rows + keys, HistorySection.CONVERSIONS).size)
        assertTrue(browser.find(rows + keys, HistorySection.KEYBOARD).isEmpty())
        assertTrue(browser.visible.isEmpty())
        browser.applyQuery()
        assertEquals(listOf(keys), browser.find(rows + keys, HistorySection.KEYBOARD))
    }

    @Test
    fun selectAllRespectsFilterEvenWithUnboundRows() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val work = FutureTask {
            val context = instrument.targetContext
            val ids = (1..42).map(Int::toString).toSet()
            val selected = linkedSetOf("stale", "44")
            val group = HistorySelection(MobileStyle(context), Button(context), selected, ids)
            group.bind("1", CheckBox(context))
            group.all.performClick()
            assertEquals(ids, selected)
            val secondPage = CheckBox(context)
            group.bind("25", secondPage)
            assertTrue(secondPage.isChecked)
            secondPage.performClick()
            assertFalse(group.all.isChecked)
            assertEquals(ids - "25", selected)
            group.all.performClick()
            group.all.performClick()
            assertTrue(selected.isEmpty())
        }
        instrument.runOnMainSync(work)
        work.get()
    }

    @Test
    fun recordingClockExcludesRepeatedPausesAndTimeSpentStopped() {
        val clock = RecordingClock(500)
        assertEquals(350L, clock.elapsed(850))
        clock.pause(900)
        clock.pause(950)
        assertTrue(clock.paused)
        assertEquals(400L, clock.elapsed(2500))
        clock.resume(2600)
        clock.resume(2800)
        assertFalse(clock.paused)
        assertEquals(800L, clock.elapsed(3000))
        clock.pause(4000)
        assertEquals(1800L, clock.elapsed(8000))
    }

    @Test
    fun queueReordersOnlyPendingFilesAcrossResults() {
        val rows = JobStatus.entries.map { QueueItem(it.name, "name", it) }
        val queue = listOf(QueueItem("first", "name", JobStatus.WAITING)) + rows +
            QueueItem("last", "name", JobStatus.WAITING)
        val middle = queue.indexOfFirst { it.id == "WAITING" }
        assertEquals(middle, queue.waitingNeighbor(0, 1))
        assertEquals(queue.lastIndex, queue.waitingNeighbor(middle, 1))
        assertEquals(0, queue.waitingNeighbor(middle, -1))
        assertNull(queue.waitingNeighbor(0, -1))
        assertNull(queue.waitingNeighbor(queue.lastIndex, 1))
        assertNull(queue.waitingNeighbor(1, 1))
        assertNull(queue.waitingNeighbor(-1, 1))
        assertNull(queue.waitingNeighbor(0, 0))
    }
}
