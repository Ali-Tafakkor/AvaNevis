package org.avanevis.mobile

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardLexiconInstrumentedTest {
    private fun dictionary(language: Language): KeyboardWordIndex {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val data = context.assets.open("keyboard/${language.code}.txt").bufferedReader().use { it.readText() }
        assertTrue(data.endsWith('\n'))
        assertTrue(data.count { it == '\n' } >= 20_000)
        return KeyboardWordIndex(language, data)
    }

    @Test
    fun prefixCaseAndArabicPersianVariants() {
        fun KeyboardWordIndex.suggest(input: String) = ArrayList<String>().also { complete(input, it) }
        val fa = dictionary(Language.PERSIAN)
        assertEquals("سلام", fa.suggest("سلا").first())
        assertEquals("کتاب", fa.suggest("كتاب").first())
        assertTrue("می‌خوام" in fa.suggest("ميخوا"))
        assertTrue("می‌خواهم" in fa.suggest("می‌خواه"))
        val ar = dictionary(Language.ARABIC)
        assertTrue("مرحبا" in ar.suggest("مَرْحَب"))
        val en = dictionary(Language.ENGLISH)
        assertEquals("Hello", en.suggest("Hell").first())
        assertEquals("KEYBOARD", en.suggest("KEYB").first())
        assertTrue("computer" in en.suggest("copmuter"))
        assertTrue("hello" in en.suggest("helo"))
        assertTrue(en.suggest("abc123").isEmpty())
    }

    @Test
    fun glideAcceptsCrossingsAndRepetitions() {
        val fa = dictionary(Language.PERSIAN)
        assertEquals("سلام", fa.glide("سیبلاتنم").first())
        assertEquals("خوبی", fa.glide("خموپدالبی").first())
        assertEquals("سلام", fa.glide("سیبلاتنم", KeyboardSkin.SAMSUNG).first())
        assertEquals("خوبی", fa.glide("خوبی", KeyboardSkin.SAMSUNG).first())
        val ar = dictionary(Language.ARABIC)
        assertEquals("مرحبا", ar.glide("منتوةىرىاتنخحخهعتالبلا").first())
        val en = dictionary(Language.ENGLISH)
        assertEquals("hello", en.glide("hgftrertyhjklo").first())
        assertEquals("world", en.glide("wertyuioiuytrtyuhjklkjhgfd").first())
        assertEquals("hello", en.glide("hellllo").first())
        assertTrue(en.glide("aaa").isEmpty())
        assertTrue(en.glide("a@b").isEmpty())
    }

    @Test
    fun glideMatchesRealLetterGeometryWithDriftAndRepeatedKeys() {
        for ((language, samples) in mapOf(
            Language.PERSIAN to "سلام دنیا حالت خوبی خوب گوشی میخوام کتاب موبایل کیبورد برای برنامه شما",
            Language.ARABIC to "مرحبا مصر هذا",
            Language.ENGLISH to "hello world keyboard"
        )) {
            val index = dictionary(language)
            for (skin in KeyboardSkin.entries) {
                val rows = KeyboardLayout.letterRows(language, skin)
                for (word in samples.split(' ')) {
                    val trace = KeyboardGlideTrace()
                    for ((i, c) in word.withIndex()) {
                        val row = rows.indexOfFirst { c in it }
                        val column = rows[row].indexOf(c) + (10 - rows[row].length).coerceAtLeast(0) * .5f
                        trace.add(column + if (i % 2 == 0) .14f else -.21f, row + if (i % 2 == 0) .22f else -.14f)
                    }
                    val match = index.glide(trace, skin).first()
                    assertEquals("$skin $language", if (word == "میخوام") "می‌خوام" else word, match)
                }
            }
        }
    }

    @Test
    fun glideBoundsLongStrokesAndRejectsJitter() {
        val trace = KeyboardGlideTrace()
        val index = dictionary(Language.ENGLISH)
        repeat(30) { trace.add(1f, 1f + it * .001f) }
        assertTrue(index.glide(trace, KeyboardSkin.GOOGLE).isEmpty())
        repeat(1500) { trace.add((it % 10).toFloat(), (it % 3).toFloat()) }
        assertTrue(trace.size <= 192)
        assertEquals(9f, trace.x[trace.size - 1], .001f)
        assertTrue(index.glide(trace, KeyboardSkin.GOOGLE).isEmpty())
    }

    @Test
    fun inputBoundsAndConservativeCorrections() {
        val lexicon = KeyboardLexicon(InstrumentationRegistry.getInstrumentation().targetContext)
        lexicon.warm(Language.ENGLISH)
        assertTrue(lexicon.suggestions(Language.ENGLISH, "a".repeat(2000)).isEmpty())
        assertTrue(lexicon.glide(Language.ENGLISH, "ab".repeat(100)).isEmpty())
        assertNull(lexicon.correction(Language.ENGLISH, "form"))
        assertNull(lexicon.correction(Language.ENGLISH, "TEH"))
        assertNull(lexicon.correction(Language.PERSIAN, "سالم"))
        assertNull(lexicon.correction(Language.ARABIC, "على"))
    }
}
