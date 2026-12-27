package org.avanevis.mobile

import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardTypingInstrumentedTest {
    private val regular = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
    private val pin = KeyboardField(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0, false)

    @Test
    fun editorPrivacyAndKeyboardSelection() {
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            val password = KeyboardField(InputType.TYPE_CLASS_TEXT or variation, 0, false)
            assertTrue(password.secret && password.privateEditor && password.ascii)
            assertFalse(password.voice || password.suggest)
        }
        assertTrue(pin.secret && pin.page == KeyPage.NUMBERS)
        assertFalse(pin.voice || pin.suggest)
        assertFalse(regular.copy(locked = true).voice)
        assertFalse(regular.copy(options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING).suggest)
        assertFalse(KeyboardField(0, 0, false).voice)
        assertTrue(regular.voice && regular.suggest)
        assertTrue(regular.copy(options = EditorInfo.IME_FLAG_FORCE_ASCII).ascii)
    }

    private fun withEditor(block: (KeyboardTyping, BaseInputConnection) -> Unit) {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val options = KeyboardOptions(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences("isolated-keyboard-test", Context.MODE_PRIVATE)
        })
        options.setFlag("correct", true)
        val lexicon = KeyboardLexicon(context)
        lexicon.warm(Language.PERSIAN)
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                val input = BaseInputConnection(View(context), true)
                block(KeyboardTyping(lexicon, options), input)
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    @Test
    fun copyAllSelectsFirstAndDelegatesClipboardToCurrentEditorOnly() = withEditor { type, _ ->
        val events = mutableListOf<Int>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val host = object : BaseInputConnection(View(context), true) {
            var accept = true
            override fun performContextMenuAction(id: Int): Boolean {
                events += id
                return accept
            }
        }
        assertTrue(type.editText(host, regular, "#all", false))
        assertTrue(type.editText(host, regular, "#copyAll", false))
        assertTrue(type.editText(host, regular, "#paste", false))
        assertEquals(listOf(android.R.id.selectAll, android.R.id.selectAll, android.R.id.copy, android.R.id.paste), events)
        events.clear()
        for (action in listOf("#copyAll", "#paste", "#all")) {
            assertFalse(type.editText(host, pin, action, false))
            assertFalse(type.editText(host, regular.copy(options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING), action, false))
            assertFalse(type.editText(host, regular, action, true))
        }
        assertTrue(events.isEmpty())
        host.accept = false
        assertFalse(type.editText(host, regular, "#copyAll", false))
        assertEquals(listOf(android.R.id.selectAll), events)
    }

    @Test
    fun suggestionsVerifyTheSuffixAndRespectSensitiveEditors() = withEditor { type, input ->
        val fa = Language.PERSIAN
        type.reset(0)
        "سلا".forEachIndexed { index, c ->
            type.insert(input, c.toString(), fa, regular)
            type.selection(index + 1, index + 1)
        }
        assertTrue("سلام" in type.candidates)
        type.insert(input, "ن", fa, regular)
        type.selection(4, 4)
        assertFalse(type.backspace(input, fa))
        input.deleteSurroundingText(1, 0)
        type.selection(3, 3)
        assertTrue("سلام" in type.candidates)
        assertTrue(type.choose(input, type.candidates.indexOf("سلام")))
        assertEquals("سلام ", input.editable.toString())
        "سلا".forEach { type.insert(input, it.toString(), fa, regular) }
        input.commitText("!", 1)
        assertFalse(type.choose(input, 1))
        assertEquals("سلام سلا!", input.editable.toString())
        type.insert(input, "ا", fa, pin)
        assertTrue(type.candidates.isEmpty())
        assertFalse(type.learn(fa))
    }

    @Test
    fun correctingSpaceCanBeUndoneAndGlideRetainsBoundaries() = withEditor { type, input ->
        val fa = Language.PERSIAN
        "میخواهم".forEach { type.insert(input, it.toString(), fa, regular) }
        type.space(input, fa, regular)
        assertEquals("می‌خواهم ", input.editable.toString())
        assertTrue(type.backspace(input, fa))
        assertEquals("میخواهم", input.editable.toString())
        input.commitText(" ", 1)
        repeat(2) { assertTrue(type.glide(input, "سیبلاتنم", fa, 0)) }
        assertEquals("میخواهم سلام سلام ", input.editable.toString())
        assertTrue(type.backspace(input, fa))
        assertEquals("میخواهم سلام ", input.editable.toString())
    }

    @Test
    fun previewDoesNotEditAndGlideSpacesAreSmart() = withEditor { type, input ->
        val fa = Language.PERSIAN
        val path = KeyboardGlideTrace().apply {
            add(1.12f, .9f)
            add(4.2f, 1.15f)
            add(7.92f, .9f)
        }
        fun swipe() { assertTrue(type.glide(input, path, fa, 0)) }
        fun typeKey(c: String) = type.insert(input, c, fa, regular)
        type.previewGlide(path, fa, 0)
        assertEquals("سلام", type.candidates.first())
        assertEquals("", input.editable.toString())
        type.previewGlide(null, fa, 0)
        assertTrue(type.candidates.isEmpty())
        swipe()
        assertEquals("سلام ", input.editable.toString())
        typeKey("م")
        assertEquals("سلام م", input.editable.toString())
        swipe()
        type.space(input, fa, regular)
        assertEquals("سلام م سلام ", input.editable.toString())
        swipe()
        typeKey("،")
        assertEquals("سلام م سلام سلام،", input.editable.toString())
        type.space(input, fa, regular)
        swipe()
        typeKey("\u200c")
        typeKey("ه")
        typeKey("ا")
        assertEquals("سلام م سلام سلام، سلام‌ها", input.editable.toString())
        swipe()
        assertTrue(type.choose(input, 0))
        assertEquals("سلام م سلام سلام، سلام‌ها سلام ", input.editable.toString())
        typeKey("؟")
        assertEquals("سلام م سلام سلام، سلام‌ها سلام؟", input.editable.toString())
    }
}
