package org.avanevis.mobile

import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.GridView
import android.widget.ListView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardExtrasInstrumentedTest {
    @Test
    fun localSearchHandlesPersianArabicAndEnglish() {
        assertEquals("❤️", KeyboardPanels.search("قلب").first())
        assertEquals("❤️", KeyboardPanels.search("HeAr").first())
        assertEquals("❤️", KeyboardPanels.search("حُبّ").first())
        assertTrue("🔥" in KeyboardPanels.search("آتش"))
        assertTrue("🐶" in KeyboardPanels.search("كلب"))
        assertTrue(KeyboardPanels.search("zzzz").isEmpty())
        assertTrue(KeyboardPanels.search("  ").isEmpty())
    }

    @Test
    fun onlyAChosenSymbolReachesTheHostDuringSearch() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val options = KeyboardOptions(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences("isolated-symbol-search", Context.MODE_PRIVATE)
        })
        options.language = Language.ENGLISH
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                for (skin in KeyboardSkin.entries) {
                    options.skin = skin
                    val style = MobileStyle(context)
                    val sent = mutableListOf<String>()
                    val view = KeyboardExtras(context, style) { sent.add(it) }
                    val width = style.dp(if (skin == KeyboardSkin.GOOGLE) 720 else 278)
                    val height = style.dp(if (skin == KeyboardSkin.GOOGLE) 170 else 238)
                    fun measure() {
                        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        view.layout(0, 0, width, height)
                    }
                    fun press(name: String) {
                        view.allChildren().first { it.isClickable && it.visibility == View.VISIBLE &&
                            it.contentDescription?.toString() == tr(name) }.performClick()
                    }
                    view.show(KeyboardPanel.EMOJI, options, KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false), false)
                    measure()
                    press("جست‌وجوی شکلک")
                    measure()
                    assertTrue(view.allChildren().filterIsInstance<KeyboardGrid>().single().height > 0)
                    repeat(3) { press("z") }
                    assertTrue(view.allChildren().any { it.visibility == View.VISIBLE &&
                        it.contentDescription?.toString() == tr("شکلکی پیدا نشد") })
                    press("پاک کردن جست‌وجو")
                    "heart".forEach { press(it.toString()) }
                    assertTrue(sent.isEmpty())
                    press("❤️")
                    press("بازگشت به شکلک‌ها")
                    assertEquals(listOf("❤️"), sent)
                }
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    @Test
    fun categoriesAndTonesPreserveWholeSymbols() {
        assertEquals(KeyboardPanels.icons.size, KeyboardPanels.groups.size)
        assertEquals(KeyboardPanels.names.size, KeyboardPanels.groups.size)
        assertTrue("🇮🇷" in KeyboardPanels.groups.last())
        assertEquals(listOf("👍", "👍🏻", "👍🏼", "👍🏽", "👍🏾", "👍🏿"), KeyboardPanels.tones("👍🏿"))
        assertTrue("👩🏽‍⚕️" in KeyboardPanels.tones("👩‍⚕️"))
        assertTrue("✌🏽" in KeyboardPanels.tones("✌️"))
        assertTrue(KeyboardPanels.tones("😀").isEmpty())
        assertEquals(KeyboardPanels.groups.size, KeyboardPanels.googleEmoji.size)
        assertTrue(KeyboardPanels.googleEmoji.sumOf { it.values.size } >= 700)
        KeyboardPanels.googleEmoji.forEachIndexed { index, group ->
            assertTrue(group.values.containsAll(KeyboardPanels.groups[index]))
            assertEquals(group.values.size, group.values.distinct().size)
        }
        assertTrue(KeyboardPanels.kaomoji.flatMap { it.values }.containsAll(KeyboardPanels.emoticons))
        assertTrue(KeyboardPanels.kaomoji.map { it.title }.containsAll(
            listOf("کلاسیک", "خندان", "عشق", "بغل", "عرض اندام", "حیوانات")))
    }

    private fun View.allChildren(): List<View> {
        if (this !is ViewGroup) return listOf(this)
        return listOf(this) + (0 until childCount).flatMap { getChildAt(it).allChildren() }
    }

    @Test
    fun googleCategoryChipsJumpToTheGroupAndRecentFacesStayPrivate() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val options = KeyboardOptions(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences("isolated-kaomoji-test", Context.MODE_PRIVATE)
        })
        options.skin = KeyboardSkin.GOOGLE
        val regular = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
        val privateField = regular.copy(options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                val style = MobileStyle(context)
                val sent = mutableListOf<String>()
                val view = KeyboardExtras(context, style) { sent.add(it) }
                fun layout(width: Int = 360, height: Int = 252) {
                    fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(style.dp(dp), View.MeasureSpec.EXACTLY)
                    view.measure(exact(width), exact(height))
                    view.layout(0, 0, style.dp(width), style.dp(height))
                }
                fun control(name: String) = view.allChildren().first { it.isClickable &&
                    it.contentDescription == tr(name) && it.visibility == View.VISIBLE }
                fun tap(name: String) { control(name).performClick(); layout() }
                view.show(KeyboardPanel.EMOJI, options, regular, true)
                layout()
                assertTrue((control("جست‌وجوی شکلک") as TextView).text.isNotBlank())
                tap("دسته‌بندی شکلک‌ها")
                tap("افراد و حرکات")
                assertTrue(control("👍").performLongClick())
                layout()
                tap("👍🏽")
                assertEquals(listOf("👍🏽"), sent)
                tap("صورتک‌های متنی")
                assertTrue(control("کلاسیک").isSelected)
                tap("بغل")
                assertTrue(control("بغل").isSelected)
                val face = KeyboardPanels.kaomoji.first { it.title == "بغل" }.values.first()
                tap(face)
                assertEquals(face, sent.last())
                tap("شکلک‌ها")
                tap("صورتک‌های متنی")
                assertTrue(control("صورتک‌های اخیر").isSelected)
                layout(720, 175)
                assertTrue(control(face).width > 0)
                view.show(KeyboardPanel.EMOJI, options, privateField, true)
                layout()
                tap("صورتک‌های متنی")
                assertFalse(view.allChildren().any { it.contentDescription == tr("صورتک‌های اخیر") })
                tap(":-)")
                view.show(KeyboardPanel.EMOJI, options, regular, true)
                layout()
                tap("صورتک‌های متنی")
                assertTrue(control("صورتک‌های اخیر").performLongClick())
                layout()
                assertFalse(view.allChildren().any { it.contentDescription == tr("صورتک‌های اخیر") })
                assertEquals(listOf("👍🏽", face, ":-)"), sent)
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    @Test
    fun extraPanelsRespectPrivateFieldsAndKeyboardBounds() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val options = KeyboardOptions(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences("isolated-extras-test", Context.MODE_PRIVATE)
        })
        val regular = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
        val privateField = regular.copy(options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        val sent = mutableListOf<String>()
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                val style = MobileStyle(context)
                val view = KeyboardExtras(context, style) { sent.add(it) }
                fun display(panel: KeyboardPanel, field: KeyboardField, width: Int, height: Int): List<View> {
                    fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(style.dp(dp), View.MeasureSpec.EXACTLY)
                    view.show(panel, options, field, true)
                    view.measure(exact(width), exact(height))
                    view.layout(0, 0, style.dp(width), style.dp(height))
                    return view.allChildren()
                }
                for (skin in KeyboardSkin.entries) {
                    options.skin = skin
                    val shared = display(KeyboardPanel.TOOLS, regular, 360, 250)
                    shared.single { it.isClickable && it.contentDescription == tr("ترجمهٔ انتخاب") }.performClick()
                    assertEquals("#translate", sent.last())
                    val restricted = display(KeyboardPanel.TOOLS, privateField, 254, 200)
                    val blocked = listOf("ترجمهٔ انتخاب", "کلیپ‌بورد", "انتخاب فایل GIF", "اشتراک متن انتخاب‌شده").map(::tr)
                    assertFalse(restricted.any { it.contentDescription?.toString() in blocked })
                    val panel = display(KeyboardPanel.EMOJI, regular, 720, 175)
                    if (skin == KeyboardSkin.GOOGLE) {
                        val list = panel.filterIsInstance<ListView>().single()
                        assertTrue(list.height > 0)
                        assertTrue(list.count > KeyboardPanels.googleEmoji.size)
                        panel.first { it.isClickable && it.contentDescription == "😃" }.performClick()
                    } else {
                        val emojis = panel.filterIsInstance<GridView>().single()
                        assertTrue(emojis.height > 0)
                        assertTrue(emojis.count >= 400)
                        emojis.performItemClick(emojis.getChildAt(1), 1, 1L)
                    }
                    assertEquals("😃", sent.last())
                    assertTrue(display(KeyboardPanel.EMOJI, regular, 360, 250)
                        .any { it.contentDescription == tr("شکلک‌های اخیر") })
                    assertFalse(display(KeyboardPanel.EMOJI, privateField, 360, 250)
                        .any { it.contentDescription == tr("شکلک‌های اخیر") })
                    view.clearSession()
                }
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }
}
