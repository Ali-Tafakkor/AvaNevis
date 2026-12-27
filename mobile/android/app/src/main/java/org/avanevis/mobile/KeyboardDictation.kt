package org.avanevis.mobile

/** The editor holds one composing span. Manual corrections freeze the words already seen,
 * so delayed recognizer callbacks cannot replace a correction or insert the same words twice. */
internal class KeyboardDictation {
    private var spoken = ""
    private var acceptedWords = 0
    private var fixed = ""
    private var manual = ""
    private var manualAtEnd = 0
    var text = ""
        private set

    private fun tail(value: String, skip: Int): String {
        if (skip == 0) return value
        var position = 0
        repeat(skip) {
            val end = value.indexOf(' ', position)
            if (end < 0) return ""
            position = end + 1
        }
        return value.substring(position)
    }

    fun recognize(value: String): String {
        if (value.isBlank() || spoken == value) return text
        spoken = value
        val rest = tail(spoken, acceptedWords)
        if (rest.isNotEmpty()) manualAtEnd = 0
        text = if (fixed.isNotEmpty() && rest.isNotEmpty() && !fixed.last().isWhitespace() &&
            fixed.last() != '\u200c' && rest.first() !in ".,:!?،؛؟") "$fixed $rest" else fixed + rest
        return text
    }

    fun key(value: String): String {
        if (value == "#back") {
            if (text.isEmpty()) return ""
            if (manualAtEnd > 0) {
                manual = manual.withoutLast()
                manualAtEnd--
            }
            fixed = text.withoutLast()
        } else {
            fixed = text + value
            manual += value
            manualAtEnd += value.codePointCount(0, value.length)
        }
        acceptedWords = if (spoken.isEmpty()) 0 else spoken.count { it == ' ' } + 1
        text = fixed
        return text
    }

    fun cancel(originalSelection: String) = manual.ifEmpty { originalSelection }

    private fun String.withoutLast(): String = substring(0, offsetByCodePoints(length, -1))
}

/** Keyboard height is constrained by the editor's visible space. Width is based on the IME
 * window itself, including split-screen and tablet windows. Values here are in dp. */
internal data class KeyboardDimensions(
    val row: Int, val toolbar: Int, val left: Int, val right: Int,
) {
    companion object {
        fun compute(width: Int, height: Int, count: Int, scale: Int, side: Int): KeyboardDimensions {
            val landscape = width > height
            val tablet = minOf(width, height) >= 600
            val toolbar = when {
                height < 360 -> 36
                height < 485 -> 40
                tablet -> 50
                else -> 46
            }
            val ratio = when {
                tablet && landscape -> .50
                tablet -> .39
                landscape -> .60
                height < 600 -> .55
                else -> .47
            }
            val requested = when {
                tablet -> 59
                landscape -> 43
                width < 360 -> 47
                else -> 51
            } + scale * 6
            val limit = ((height * ratio - toolbar) / count.coerceAtLeast(1)).toInt()
            val row = requested.coerceAtMost(limit.coerceAtLeast(24))
            val used = if (side == 0) width.coerceAtMost(if (tablet) 1000 else 880)
                else (width * .82f).toInt().coerceIn(minOf(width, 296), 396)
            val gap = (width - used).coerceAtLeast(0)
            val left = when (side) { 1 -> gap; -1 -> 0; else -> gap / 2 }
            return KeyboardDimensions(row, toolbar, left, gap - left)
        }
    }
}
