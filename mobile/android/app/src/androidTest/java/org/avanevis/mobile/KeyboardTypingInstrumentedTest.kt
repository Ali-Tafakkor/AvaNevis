package org.avanevis.mobile

import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputBinding
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardTypingInstrumentedTest {
    private val regular = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
    private val pin = KeyboardField(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0, false)

    @Test
    fun symbolPunctuationAndNewlineRestoreLettersWithoutSwallowingEnter() = withEditor { _, input ->
        val enter = KeyboardEnter()
        val multiline = regular.copy(type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            options = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION)
        var newlineCount = 0
        val host = object : InputConnectionWrapper(input, false) {
            val actions = mutableListOf<Int>()
            override fun performEditorAction(actionCode: Int): Boolean = actions.add(actionCode)
        }
        fun press(field: KeyboardField = multiline, info: EditorInfo? = null) =
            enter.press(host, field, info) { newlineCount++ }
        for (skin in KeyboardSkin.entries) for (language in Language.entries) {
            val symbols = KeyboardLayout.rows(language, skin, KeyPage.SYMBOLS, 0, true, true,
                multiline.type, multiline.enterLabel).flatten()
            val codes = symbols.flatMap { it.alternatives + it.code }
            assertTrue(symbols.any { it.code == "#enter" && it.label == "↵" })
            for (mark in if (language == Language.ENGLISH) "?,!:" else "؟،!:") {
                assertTrue(mark.toString() in codes)
                enter.typed(KeyPage.SYMBOLS, mark.toString())
                assertTrue(press())
                assertFalse(press())
            }
        }
        assertEquals(48, newlineCount)
        assertTrue(host.actions.isEmpty())
        enter.typed(KeyPage.MORE, "…")
        assertTrue(press())
        for (page in listOf(KeyPage.NUMBERS, KeyPage.LETTERS, KeyPage.DATE, KeyPage.PHONE)) {
            enter.typed(page, ".")
            assertFalse(press())
        }
        for (field in listOf(pin, KeyboardField(InputType.TYPE_CLASS_PHONE, 0, false),
            KeyboardField(InputType.TYPE_CLASS_DATETIME, 0, false))) {
            enter.typed(KeyPage.SYMBOLS, ":")
            assertFalse(press(field))
        }
        enter.typed(KeyPage.SYMBOLS, "؟")
        enter.typed(KeyPage.SYMBOLS, "۳")
        assertFalse(press())
        enter.typed(KeyPage.SYMBOLS, "؟")
        enter.reset()
        assertFalse(press())
        val before = newlineCount
        for (action in listOf(EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_SEARCH)) {
            enter.typed(KeyPage.SYMBOLS, "!")
            assertFalse(press(regular.copy(options = action)))
            assertEquals(action, host.actions.last())
        }
        val custom = EditorInfo().apply { actionLabel = "Confirm"; actionId = 908 }
        enter.typed(KeyPage.SYMBOLS, "!")
        assertFalse(press(regular, custom))
        assertEquals(908, host.actions.last())
        assertEquals(before, newlineCount)
    }

    @Test
    fun sharingRecoversOneTransientFailureOnlyForTheOriginalSelection() = withEditor { _, input ->
        val text = "آزمایشِ نیم‌فاصله ؟ 🎙️\nمرحبا"
        val host = object : InputConnectionWrapper(input, false) {
            var reads = 0
            override fun getSelectedText(flags: Int): CharSequence? {
                assertEquals(0, flags)
                return if (++reads == 1) null else text
            }
        }
        val selection = KeyboardSelection()
        selection.update(12 + text.length, 12)
        val work = mutableListOf<Runnable>()
        val delivered = mutableListOf<String?>()
        fun request() = selection.request(host, regular, { host }, { work.add(it) }) { delivered.add(it) }
        request()
        assertTrue(delivered.isEmpty())
        assertEquals(1, host.reads)
        work.single().run()
        work.single().run()
        assertEquals(2, host.reads)
        assertEquals(listOf(text), delivered)
        work.clear()
        request()
        assertTrue(work.isEmpty())
        assertEquals(listOf(text, text), delivered)
    }

    @Test
    fun sharingNeverReusesASelectionAfterLockEditSwitchOrSecondCommand() = withEditor { _, input ->
        for (change in listOf("private", "pin", "move", "new", "switch", "lock", "close")) {
            val host = object : InputConnectionWrapper(input, false) {
                var reads = 0
                override fun getSelectedText(flags: Int) = if (++reads == 1) null else "sensitive"
            }
            var current: InputConnection? = host
            val selection = KeyboardSelection()
            val work = mutableListOf<Runnable>()
            selection.update(1, 10)
            val field = when (change) {
                "private" -> regular.copy(options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
                "pin" -> pin
                else -> regular
            }
            selection.request(host, field, { current }, { work.add(it) }) { fail("Unexpected delivery after $change") }
            if (field.privateEditor) {
                assertEquals(0, host.reads)
                assertTrue(work.isEmpty())
                continue
            }
            when (change) {
                "switch" -> current = input
                "move" -> selection.update(2, 11)
                "lock" -> current = null
                "new" -> selection.request(input, field, { null }, { fail() }) { fail() }
                "close" -> selection.cancel()
            }
            work.single().run()
            assertEquals(1, host.reads)
        }
    }

    @Test
    fun shareFallbackNeverIncludesTextOutsideTheSelectedRange() = withEditor { _, input ->
        if (android.os.Build.VERSION.SDK_INT < 31) return@withEditor
        val host = object : InputConnectionWrapper(input, false) {
            var offset = 10
            var size = 5
            override fun getSelectedText(flags: Int): CharSequence? = null
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int):
                android.view.inputmethod.SurroundingText {
                assertEquals(0, beforeLength)
                assertEquals(0, afterLength)
                assertEquals(0, flags)
                return android.view.inputmethod.SurroundingText("preHELLOpost", 3 + size, 3, offset)
            }
        }
        val selection = KeyboardSelection()
        selection.update(13, 18)
        val received = mutableListOf<String?>()
        fun share() = selection.request(host, regular, { host }, { it.run() }) { received.add(it) }
        share()
        host.offset = 9
        share()
        host.offset = 10
        host.size = 4
        share()
        assertEquals(listOf("HELLO", null, null), received)
    }

    @Test
    fun shareRestartRequiresSameNonAnonymousFieldOwnerConnectionAndRange() = withEditor { _, input ->
        val token = android.os.Binder()
        val binding = InputBinding(input, token, 11, 12)
        val info = EditorInfo().apply {
            packageName = "org.avanevis.test"
            fieldId = 47
            inputType = InputType.TYPE_CLASS_TEXT
            initialSelStart = 21
            initialSelEnd = 15
        }
        val selection = KeyboardSelection()
        selection.update(15, 21)
        selection.remember(binding, info, true)
        val ticket = selection.restart(binding, info, true)!!
        assertTrue(ticket.translate)
        assertFalse(ticket.matches(binding, info, false))
        assertFalse(ticket.matches(InputBinding(input, android.os.Binder(), 11, 12), info, true))
        assertFalse(ticket.matches(InputBinding(input, token, 13, 12), info, true))
        assertFalse(ticket.matches(InputBinding(input, token, 11, 14), info, true))
        info.packageName = "org.avanevis.other"
        assertFalse(ticket.matches(binding, info, true))
        info.packageName = "org.avanevis.test"
        info.initialSelEnd = 16
        assertFalse(ticket.matches(binding, info, true))
        info.initialSelEnd = 15
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        assertFalse(ticket.matches(binding, info, true))
        selection.cancel()
        selection.remember(binding, info, true)
        assertNull(selection.restart(binding, info, true))
        info.inputType = InputType.TYPE_CLASS_TEXT
        info.fieldId = 68
        assertFalse(ticket.matches(binding, info, true))
        for (id in listOf(0, View.NO_ID)) {
            info.fieldId = id
            selection.remember(binding, info, true)
            assertNull(selection.restart(binding, info, true))
        }
    }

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
