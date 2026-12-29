package org.avanevis.mobile

import android.text.InputType
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardRecorderInstrumentedTest {
    @Test
    fun manualCorrectionsSurviveRecognitionAndEmptyFinal() {
        val draft = KeyboardDictation()
        assertEquals("سلام دنیا", draft.recognize("سلام دنیا"))
        draft.key("#back")
        draft.key("ا")
        draft.key("!")
        assertEquals("سلام دنیا! دوباره", draft.recognize("سلام فردا دوباره"))
        assertEquals("سلام دنیا! دوباره", draft.recognize(""))
        assertEquals("ا!", draft.cancel("قبلی"))
        val other = KeyboardDictation()
        other.recognize("نمونه")
        assertEquals("قبلی", other.cancel("قبلی"))
        assertEquals("نمونه🙂", other.key("🙂"))
        assertEquals("نمونه", other.key("#back"))
        assertEquals("قبلی", other.cancel("قبلی"))
        other.key("ب")
        other.recognize("نمونه خوب")
        other.key("#back")
        assertEquals("ب", other.cancel("قبلی"))
    }

    @Test
    fun keyBoundsCoverPhoneTabletAndOneHandModes() {
        for ((w, h) in listOf(320 to 568, 360 to 800, 640 to 320, 900 to 412, 700 to 1280,
                1280 to 700, 1600 to 1024, 270 to 510, 480 to 480)) {
            for (count in 4..5) for (side in -1..1) for (scale in -1..1) {
                val d = KeyboardDimensions.compute(w, h, count, scale, side)
                assertTrue(d.row >= 24 && d.toolbar >= 36)
                assertTrue(count * d.row + d.toolbar <= h * 0.61)
                assertTrue(d.left >= 0 && d.right >= 0)
                val usable = w - d.left - d.right
                assertTrue(usable in minOf(296,w)..1000)
                if (side == -1) assertEquals(0, d.left)
                if (side == 1) assertEquals(0, d.right)
                if (side == 0) assertTrue(kotlin.math.abs(d.left - d.right) <= 1)
            }
        }
    }

    @Test
    fun micIsRightmostInBothSkinsAndRecorderReusesBarHeight() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val style = MobileStyle(context)
            val events = mutableListOf<String>()
            val bar = KeyboardBar(context, style) { events.add(it) }
            val strip = KeyboardRecorder(context, style) { events.add(it) }
            val field = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
            fun place(view: View, w: Int, h: Int) {
                view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, w, h)
            }
            for (skin in KeyboardSkin.entries) for (dark in listOf(false, true)) {
                for (width in listOf(280, 360, 780, 1000)) {
                    val h = style.dp(if (width == 780) 36 else 46)
                    val w = style.dp(width)
                    for (suggest in listOf(false, true)) {
                        bar.render(skin, dark, KeyboardPanel.KEYS, field, suggest, "")
                        place(bar, w, h)
                        assertSame(bar.microphone, bar.getChildAt(bar.childCount - 1))
                        assertTrue(bar.microphone!!.right > w - style.dp(6))
                        bar.getChildAt(bar.childCount - 2).performClick()
                        assertEquals("#picker", events.last())
                    }
                    val capture = LiveCapture("ime-test", null)
                    strip.show(capture, dark)
                    place(strip, w, h)
                    assertEquals(bar.height, strip.height)
                    assertEquals(5, strip.childCount)
                    var edge = 0
                    for (i in 0 until strip.childCount) {
                        val button = strip.getChildAt(i)
                        assertTrue(button.left >= edge && button.width > 0 && button.right <= w)
                        assertFalse(button.contentDescription.isNullOrEmpty())
                        edge = button.right
                    }
                    assertTrue(strip.getChildAt(1).width > 3 * strip.getChildAt(0).width)
                    capture.action = LiveCapture.Action.PAUSE
                    strip.show(capture, dark)
                    assertEquals(tr("ادامهٔ گفتار"), strip.getChildAt(3).contentDescription)
                    capture.action = LiveCapture.Action.SAVE
                    strip.show(capture, dark)
                    assertFalse(strip.getChildAt(4).isEnabled)
                    strip.hide()
                }
                val secret = KeyboardField(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0, false)
                bar.render(skin, dark, KeyboardPanel.KEYS, secret, false, "")
                assertNull(bar.microphone)
            }
        }
    }
}
