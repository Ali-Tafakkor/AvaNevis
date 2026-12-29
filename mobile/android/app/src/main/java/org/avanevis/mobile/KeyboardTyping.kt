package org.avanevis.mobile

import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/** Enter can be a host action, a newline, or the end of dictation. Only a newline
 * immediately after punctuation from the symbol pages returns to letters. */
internal class KeyboardEnter {
    private var punctuation = false

    fun reset() { punctuation = false }

    fun typed(page: KeyPage, value: String) {
        punctuation = (page == KeyPage.SYMBOLS || page == KeyPage.MORE) && when (value.singleOrNull()?.category) {
            CharCategory.OTHER_PUNCTUATION, CharCategory.DASH_PUNCTUATION, CharCategory.START_PUNCTUATION,
            CharCategory.END_PUNCTUATION, CharCategory.INITIAL_QUOTE_PUNCTUATION,
            CharCategory.FINAL_QUOTE_PUNCTUATION -> true
            else -> false
        }
    }

    fun press(input: InputConnection, field: KeyboardField, info: EditorInfo?, newline: () -> Unit): Boolean {
        val restore = punctuation && field.page == KeyPage.LETTERS && !field.raw
        reset()
        val action = if (info?.actionLabel != null && field.options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0)
            info.actionId else field.action
        if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED &&
            input.performEditorAction(action)) return false
        newline()
        return restore
    }
}

/**
 * Only the fragment typed by this keyboard in the current editor is kept. The host editor
 * owns the text. Recheck a suffix before replacing it, even if selection callbacks lag.
 */
internal class KeyboardTyping(private val lexicon: KeyboardLexicon, private val options: KeyboardOptions) {
    private var word = ""
    var candidates = emptyList<String>()
        private set
    private var cursor = -1
    private val pending = ArrayDeque<Int>()
    private var undo: Pair<String, String>? = null
    private var lastSpace = 0L
    private var afterGlide = false
    private var beforePreview: List<String>? = null
    private var canEndSentence = false

    // Let the host editor perform the operation. In particular copy-all must not
    // read a truncated prefix into the IME or replace a selection with clipboard data.
    fun editText(input: InputConnection, field: KeyboardField, code: String, locked: Boolean): Boolean {
        if (field.privateEditor || locked) return false
        fun action(id: Int) = input.performContextMenuAction(id)
        return when (code) {
            "#copyAll" -> action(android.R.id.selectAll) && action(android.R.id.copy)
            "#all" -> action(android.R.id.selectAll)
            "#copy" -> action(android.R.id.copy)
            "#cut" -> action(android.R.id.cut)
            "#paste" -> action(android.R.id.paste)
            else -> false
        }
    }

    fun reset(at: Int = -1) {
        word = ""
        beforePreview = null
        candidates = emptyList()
        pending.clear()
        cursor = at
        undo = null
        lastSpace = 0
        afterGlide = false
        canEndSentence = false
    }

    fun selection(start: Int, end: Int) {
        if (start == end) {
            if (cursor < 0 && word.isNotEmpty()) {
                cursor = start
                return
            }
            val index = pending.indexOf(start)
            if (index >= 0) {
                repeat(index + 1) { pending.removeFirst() }
                return
            }
            if (start == cursor) return
        }
        reset(minOf(start, end))
    }

    private fun advance(count: Int) {
        if (cursor >= 0) {
            cursor += count
            if (pending.size >= 24) pending.removeFirst()
            pending.addLast(cursor)
        }
    }

    private fun replace(input: InputConnection, suffix: String, replacement: String): Boolean {
        if (suffix.isEmpty() || !input.getSelectedText(0).isNullOrEmpty() ||
            input.getTextBeforeCursor(suffix.length, 0)?.toString() != suffix) return false
        input.beginBatchEdit()
        try {
            if (!input.deleteSurroundingText(suffix.length, 0)) return false
            if (!input.commitText(replacement, 1)) {
                input.commitText(suffix, 1)
                return false
            }
            advance(replacement.length - suffix.length)
            return true
        } finally {
            input.endBatchEdit()
        }
    }

    fun insert(input: InputConnection, value: String, language: Language, field: KeyboardField) {
        if (!field.suggest) {
            reset()
            input.commitText(value, 1)
            return
        }
        val character = value.singleOrNull()
        val isLetter = character?.isLetter() == true
        // A gesture inserts a visible space. Punctuation and نیم‌فاصله consume only
        // that verified automatic suffix, never a space belonging to another edit.
        val consume = afterGlide && character != null && character in ".,!?;:،؛؟…»)]}٪%\u200c'" &&
            replace(input, "$word ", word + value)
        if (!consume) {
            if (!input.commitText(value, 1)) return reset()
            advance(value.length)
        }
        if (afterGlide && !consume) word = ""
        undo = null
        lastSpace = 0
        afterGlide = false
        canEndSentence = character?.isLetterOrDigit() == true
        val join = word.isNotEmpty() && (character == '\u200c' || character == '\'')
        word = if ((isLetter || join) && word.length < 36 && (options.flag("suggestions") || options.flag("correct")))
            word + value else ""
        refresh(language)
    }

    fun refresh(language: Language) {
        if (!afterGlide && beforePreview == null) candidates = if (word.isEmpty() || !options.flag("suggestions")) emptyList()
            else listOf(word) + lexicon.suggestions(language, word).take(2)
    }

    fun space(input: InputConnection, language: Language, field: KeyboardField): Boolean {
        if (!field.suggest) {
            reset()
            input.commitText(" ", 1)
            return false
        }
        val now = SystemClock.uptimeMillis()
        if (afterGlide && input.getTextBeforeCursor(word.length + 1, 0)?.toString() == "$word ") {
            reset(cursor)
            lastSpace = now
            return false
        }
        val period = lastSpace != 0L && now - lastSpace < 420 && options.flag("doubleSpace") &&
            replace(input, " ", ". ")
        val correction = if (!period && !afterGlide && options.flag("correct"))
            lexicon.correction(language, word) else null
        undo = when {
            period -> ". " to " "
            correction != null && replace(input, word, "$correction ") -> "$correction " to word
            else -> {
                if (input.commitText(" ", 1)) advance(1)
                null
            }
        }
        lastSpace = if (canEndSentence) now else 0
        word = ""
        candidates = emptyList()
        canEndSentence = false
        afterGlide = false
        return period
    }

    fun backspace(input: InputConnection, language: Language): Boolean {
        val change = undo
        if (change == null && word.length > 1 && !afterGlide) {
            // Let the editor delete its own grapheme. Drop our prefix on selection disagreement.
            word = word.dropLast(1)
            advance(-1)
            canEndSentence = word.last().isLetterOrDigit()
            refresh(language)
            return false
        }
        val restored = change != null && replace(input, change.first, change.second)
        reset()
        return restored
    }

    fun choose(input: InputConnection, index: Int): Boolean {
        val chosen = candidates.getOrNull(index) ?: return false
        val swiped = afterGlide
        val done = replace(input, if (afterGlide) "$word " else word, "$chosen ")
        reset(cursor)
        if (done && swiped) {
            word = chosen
            afterGlide = true
            canEndSentence = true
            undo = "$chosen " to ""
        } else if (done) lastSpace = SystemClock.uptimeMillis()
        return done
    }

    fun learn(language: Language): Boolean {
        if (word.length !in 2..36 || !word.first().isLetter() || !word.last().isLetter()) return false
        lexicon.addWord(language, word)
        reset(cursor)
        return true
    }

    private fun cased(matches: List<String>, shift: Int) = matches.map {
        when (shift) {
            2 -> it.uppercase()
            1 -> it.replaceFirstChar { c -> c.uppercase() }
            else -> it
        }
    }

    fun previewGlide(path: KeyboardGlideTrace?, language: Language, shift: Int) {
        if (path == null) {
            beforePreview?.let { candidates = it }
            beforePreview = null
            return
        }
        if (beforePreview == null) beforePreview = candidates
        candidates = cased(lexicon.glide(language, path), shift)
    }

    fun glide(input: InputConnection, path: KeyboardGlideTrace, language: Language, shift: Int): Boolean =
        commitGlide(input, cased(lexicon.glide(language, path), shift))

    fun glide(input: InputConnection, path: String, language: Language, shift: Int): Boolean =
        commitGlide(input, cased(lexicon.glide(language, path), shift))

    private fun commitGlide(input: InputConnection, words: List<String>): Boolean {
        val match = words.firstOrNull() ?: return false
        val value = if (!afterGlide && canEndSentence) " $match " else "$match "
        if (!input.commitText(value, 1)) return false
        advance(value.length)
        undo = value to ""
        lastSpace = 0
        word = match
        candidates = words.take(3)
        afterGlide = true
        canEndSentence = true
        return true
    }
}
