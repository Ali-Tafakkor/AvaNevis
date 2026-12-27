package org.avanevis.mobile

import android.text.InputType
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardLayoutTest {
    private fun keys(language: Language, skin: KeyboardSkin = KeyboardSkin.GOOGLE, page: KeyPage = KeyPage.LETTERS,
        input: Int = InputType.TYPE_CLASS_TEXT, shift: Int = 0, numbers: Boolean = false, native: Boolean = true) =
        KeyboardLayout.rows(language, skin, page, shift, numbers, native, input, "↵")

    @Test
    fun holdDigitCommandsUsePhysicalPositionsAndDoNotApplyToPins() {
        val commands = mapOf(1 to "#numbers", 7 to "#all", 8 to "#copyAll", 9 to "#paste")
        for (skin in KeyboardSkin.entries) for (language in Language.entries) {
            for (native in listOf(false, true)) for (page in listOf(KeyPage.LETTERS, KeyPage.SYMBOLS)) {
                val digits = keys(language, skin, page, numbers = true, native = native).first()
                assertEquals(10, digits.size)
                for ((i, key) in digits.withIndex()) {
                    assertEquals((i + 1) % 10, key.code.single().digitToInt())
                    assertEquals(commands[i + 1], key.holdCommand)
                }
            }
            val pad = keys(language, skin, KeyPage.NUMBERS).flatten()
            assertTrue(pad.any { it.code == "#letters" })
            assertEquals(skin == KeyboardSkin.GOOGLE, pad.any { it.operatorIndex >= 0 })
            assertTrue(pad.all { it.holdCommand == null })
            val secret = keys(language, skin, input = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, numbers = true)
            assertEquals(listOf("#numbers"), secret.first().mapNotNull { it.holdCommand })
            val privateRow = KeyboardLayout.rows(language, skin, KeyPage.LETTERS, 0,
                true, true, InputType.TYPE_CLASS_TEXT, "↵", allowEditing = false).first()
            assertEquals(listOf("#numbers"), privateRow.mapNotNull { it.holdCommand })
        }
    }

    @Test
    fun numberRowTapsAndLongPressesDispatchSeparatelyOnReusedCells() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                val events = mutableListOf<String>()
                val grid = KeyboardGrid(instrument.targetContext) { events.add(it) }
                for (skin in KeyboardSkin.entries) for (language in Language.entries) {
                    val rows = keys(language, skin, numbers = true)
                    grid.display(rows, skin, true, 44, false, false)
                    for ((pos, code) in mapOf(0 to "#numbers", 6 to "#all", 7 to "#copyAll", 8 to "#paste")) {
                        val digit = grid.getChildAt(pos)
                        events.clear()
                        assertTrue(digit.performClick())
                        assertTrue(digit.isLongClickable)
                        assertTrue(digit.performLongClick())
                        assertEquals(listOf(rows.first()[pos].code, code), events)
                    }
                    grid.display(keys(language, skin), skin, false, 44, false, false)
                    assertFalse(grid.getChildAt(6).isLongClickable)
                    assertFalse(grid.getChildAt(7).isLongClickable)
                    assertFalse(grid.getChildAt(8).isLongClickable)
                }
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    @Test
    fun mobileLetterOrderIsPhysicalAndIncludesPersianCharacters() {
        for (skin in KeyboardSkin.entries) {
            val persian = keys(Language.PERSIAN, skin)
            val arabic = keys(Language.ARABIC, skin)
            val expected = if (skin == KeyboardSkin.SAMSUNG)
                listOf("صثقفعهخحجچ", "شسیبلاتنمپ", "طزردوکگ")
            else listOf("ضصثقفغعهخحج", "شسیبلاتنمکگ", "ظطژزرذدپوچ")
            val codes = persian.take(3).map { row -> row.filter { it.code.length == 1 }.joinToString("") { it.code } }
            assertEquals(expected, codes)
            assertEquals(expected, KeyboardLayout.letterRows(Language.PERSIAN, skin))
            assertEquals("آ", persian[1].single { it.code == "ا" }.alternatives.first())
            assertEquals("\u200C", persian[3].dropWhile { it.code != "#space" }[1].code)
            assertEquals("شسيبلاتنمكط", arabic[1].joinToString("") { it.code })
            assertTrue(arabic[3].any { "ُ" in it.alternatives })
            assertFalse(arabic.flatten().any { it.code == "ی" || it.code == "ک" })
            assertFalse(persian.flatten().any { it.code == "ي" || it.code == "ك" })
        }
    }

    @Test
    fun samsungPersianShiftAndSymbolsExposeEveryLetterAndShortcut() {
        val fa = keys(Language.PERSIAN, KeyboardSkin.SAMSUNG, numbers = true)
        val shifted = keys(Language.PERSIAN, KeyboardSkin.SAMSUNG, numbers = true, shift = 1)
        assertEquals("۱۲۳۴۵۶۷۸۹۰", fa.first().joinToString("") { it.code })
        assertEquals("#shift", fa[3].first().code)
        assertTrue(shifted[3].first().active)
        val shortcuts = listOf("ضً@#غ%/-()", "َُئِّآ'\":!", "ظژ؛ذ،؟ء")
        for (i in 1..3) {
            val letters = fa[i].filter { it.code.length == 1 }
            val extra = shifted[i].filter { it.code.length == 1 }
            assertEquals(shortcuts[i - 1], letters.joinToString("") { it.hint })
            assertEquals(shortcuts[i - 1], extra.joinToString("") { it.code })
            assertEquals(letters.map { it.hint }, letters.map { it.alternatives.first() })
            assertEquals(letters.map { it.code }, extra.map { it.hint })
        }
        val present = (fa + shifted).flatten().map { it.code }.toSet()
        assertTrue("آابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی".all { it.toString() in present })
        assertEquals(listOf("#symbols", "،", "#space", "\u200c", ".", "#enter"), fa.last().map { it.code })
        val symbols = keys(Language.PERSIAN, KeyboardSkin.SAMSUNG, page = KeyPage.SYMBOLS)
        val more = keys(Language.PERSIAN, KeyboardSkin.SAMSUNG, page = KeyPage.MORE)
        assertEquals("+×÷=/_<>[]", symbols[1].joinToString("") { it.code })
        assertEquals("!@#﷼٪^&*()", symbols[2].joinToString("") { it.code })
        assertEquals("°•○●□■♤♡◇♧", more[2].joinToString("") { it.code })
        assertEquals("#more", symbols[3].first().code)
        assertEquals("#symbols", more[3].first().code)
    }

    @Test
    fun familiarQwertyAndContextualPunctuation() {
        for (skin in KeyboardSkin.entries) {
            val shifted = keys(Language.ENGLISH, skin, shift = 2)
            assertEquals("QWERTYUIOP", shifted[0].joinToString("") { it.code })
            assertEquals("ASDFGHJKL", shifted[1].filter { it.code != "#spacer" }.joinToString("") { it.code })
            assertTrue(shifted[2].first().active)
            assertEquals("⇪", shifted[2].first().label)
            for (variant in listOf(InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_URI)) {
                val bottom = keys(Language.ENGLISH, skin, input = InputType.TYPE_CLASS_TEXT or variant).last()
                val action = if (variant == InputType.TYPE_TEXT_VARIATION_URI) "/" else "@"
                assertTrue(bottom.any { it.code == action })
                assertTrue(".ir" in bottom.single { it.code == "." }.alternatives)
            }
        }
        assertNotEquals(keys(Language.PERSIAN).last(), keys(Language.PERSIAN, KeyboardSkin.SAMSUNG).last())
    }

    @Test
    fun hideEmojiShortcutForPasswordAndRawInputs() {
        assertTrue(keys(Language.ENGLISH).last().single { it.code == "," }.alternatives.first() == "#emoji")
        for (type in listOf(InputType.TYPE_NULL,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
            for (skin in KeyboardSkin.entries) {
                val keys = keys(Language.ENGLISH, skin, input = type).last()
                assertFalse(keys.any { it.code == "#emoji" || "#emoji" in it.alternatives || it.hint == "☺" })
            }
        }
    }

    @Test
    fun nativeDigitsApplyToTextButNotRestrictedInputs() {
        for ((language, expected) in mapOf(Language.PERSIAN to "۱۲۳۴۵۶۷۸۹۰", Language.ARABIC to "١٢٣٤٥٦٧٨٩٠",
            Language.ENGLISH to "1234567890")) {
            assertEquals(expected, keys(language, numbers = true).first().joinToString("") { it.code })
            assertEquals("1234567890", keys(language, numbers = true, native = false).first().joinToString("") { it.code })
            val pin = keys(language, page = KeyPage.NUMBERS,
                input = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD).flatten()
            assertEquals("1234567890", pin.filter { it.code.length == 1 }.joinToString("") { it.code })
            assertFalse(pin.any { it.alternatives.isNotEmpty() })
            val decimal = keys(language, page = KeyPage.NUMBERS, input = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED).flatten()
            assertTrue(listOf(".", "-").all { char -> decimal.any { it.code == char } })
            val phone = keys(language, page = KeyPage.PHONE, input = InputType.TYPE_CLASS_PHONE).flatten()
            assertTrue(listOf("*", "#", "+", "0").all { char -> phone.any { it.code == char } })
            val date = keys(language, page = KeyPage.DATE, input = InputType.TYPE_CLASS_DATETIME).flatten()
            assertTrue(listOf("/", ":", "-").all { char -> date.any { it.code == char } })
        }
    }

    @Test
    fun persianGoogleSymbolsAndCalculatorHaveSeparateLatinAndNativeDigits() {
        val symbols = keys(Language.PERSIAN, page = KeyPage.SYMBOLS)
        assertEquals("@#﷼_&-+()،", symbols[1].joinToString("") { it.code })
        val more = keys(Language.PERSIAN, page = KeyPage.MORE)
        assertEquals("~\u0060|•√π÷×§∆", more.first().joinToString("") { it.code })
        assertTrue(more.last().map { it.code }.containsAll(listOf("«", "»", "#numbers")))
        val calculator = keys(Language.PERSIAN, page = KeyPage.NUMBERS).flatten()
        assertEquals("+-*/", calculator.filter { it.operatorIndex >= 0 }.joinToString("") { it.code })
        assertTrue(calculator.map { it.code }.containsAll(listOf("=", "%", "#space", "#symbols", "#letters")))
        val digits = calculator.filter { it.code.singleOrNull()?.isDigit() == true }
        assertEquals("1234567890", digits.joinToString("") { it.code })
        assertEquals("۱۲۳۴۵۶۷۸۹۰", digits.joinToString("") { it.alternatives.single() })
    }

    @Test
    fun operatorColumnAndDigitsHaveDistinctTouchAreas() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                val context = instrument.targetContext
                val pad = KeyboardGrid(context) { }
                val rows = keys(Language.PERSIAN, page = KeyPage.NUMBERS)
                val keys = rows.flatten()
                pad.display(rows, KeyboardSkin.GOOGLE, true, 44, false, false)
                fun exact(pixels: Int) = View.MeasureSpec.makeMeasureSpec(pixels, View.MeasureSpec.EXACTLY)
                val density = context.resources.displayMetrics.density
                for ((w, h) in listOf(280 to 190, 720 to 138, 930 to 256)) {
                    val width = (w * density).toInt()
                    val height = (h * density).toInt()
                    pad.measure(exact(width), exact(height))
                    pad.layout(0, 0, width, height)
                    val operators = keys.indices.filter { keys[it].operatorIndex >= 0 }.map { pad.getChildAt(it) }
                    for (i in 1..3) {
                        assertEquals(operators[i - 1].bottom, operators[i].top)
                        assertEquals(operators.first().right, operators[i].right)
                    }
                    assertEquals(pad.getChildAt(keys.indexOfFirst { it.code == "9" }).bottom, operators.last().bottom)
                    for (i in keys.indices) {
                        val a = pad.getChildAt(i)
                        assertTrue(a.width > 0 && a.height > 0)
                        for (j in 0 until i) {
                            val b = pad.getChildAt(j)
                            assertFalse(a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom)
                        }
                    }
                }
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    @Test
    fun everyPageHasStableNavigationAndPositiveTouchSizes() {
        for (language in Language.entries) for (skin in KeyboardSkin.entries) for (page in KeyPage.entries) {
            for (numbers in listOf(false, true)) for (native in listOf(false, true)) {
                val rows = keys(language, skin, page, numbers = numbers, native = native)
                val five = numbers && page == KeyPage.LETTERS ||
                    skin == KeyboardSkin.SAMSUNG && (page == KeyPage.SYMBOLS || page == KeyPage.MORE)
                assertEquals(if (five) 5 else 4, rows.size)
                assertTrue(rows.all { it.size <= 11 && it.isNotEmpty() })
                val keys = rows.flatten()
                assertTrue(keys.all { it.weight > 0 && it.code.isNotEmpty() })
                assertEquals(1, keys.count { it.code == "#enter" })
                assertEquals(1, keys.count { it.code == "#back" })
                if (page == KeyPage.NUMBERS || page == KeyPage.SYMBOLS || page == KeyPage.MORE) {
                    assertTrue(keys.any { it.code == "#letters" })
                }
                if (page == KeyPage.LETTERS || page == KeyPage.SYMBOLS || page == KeyPage.MORE) {
                    assertEquals(skin == KeyboardSkin.GOOGLE && page == KeyPage.LETTERS, keys.any { it.code == "#language" })
                    if (skin == KeyboardSkin.GOOGLE && page != KeyPage.LETTERS) assertTrue(keys.any { it.code == "#numbers" })
                    assertTrue(keys.single { it.code == "#space" }.weight >= 2f)
                }
            }
        }
    }
}
