package org.avanevis.mobile

import android.content.Context
import java.io.IOException

/**
 * Load on a worker thread. Keystrokes only consult immutable, in-memory snapshots.
 * The personal dictionary is modified only on explicit user requests.
 */
internal class KeyboardLexicon(context: Context) {
    private val app = context.applicationContext
    private val options = KeyboardOptions(app)
    private val preferences get() = app.getSharedPreferences("keyboard-words", Context.MODE_PRIVATE)

    fun warm(language: Language) {
        synchronized(lock) {
            if (language !in personal) {
                val saved = preferences.getString(language.code, "").orEmpty()
                personal = personal + (language to saved.split('\n').filter { it.isNotEmpty() }.take(MAX_PERSONAL))
            }
        }
        if (language in indexes) return
        val index = try {
            app.assets.open("keyboard/${language.code}.txt").bufferedReader().use {
                KeyboardWordIndex(language, it.readText())
            }
        } catch (_: IOException) {
            // A missing optional dictionary must never prevent basic typing.
            return
        }
        synchronized(lock) { indexes = indexes + (language to index) }
    }

    fun suggestions(language: Language, word: String): List<String> {
        if (word.length !in 1..MAX_LENGTH) return emptyList()
        val result = ArrayList<String>(3)
        val personalWords = personal[language].orEmpty()
        for (entry in personalWords) {
            if (entry.startsWith(word, ignoreCase = true) && !entry.equals(word, ignoreCase = true)) {
                result.add(entry)
                if (result.size == 3) return result
            }
        }
        if (personalWords.none { it.equals(word, ignoreCase = true) }) {
            explicitCorrection(language, word)?.let { if (it !in result) result.add(it) }
        }
        if (result.size < 3) indexes[language]?.complete(word, result)
        return result
    }

    fun correction(language: Language, word: String): String? {
        if (word.length !in 2..MAX_LENGTH || personal[language]?.any { it.equals(word, ignoreCase = true) } == true)
            return null
        return explicitCorrection(language, word)
    }

    fun glide(language: Language, path: String): List<String> =
        if (path.length in 3..96) indexes[language]?.glide(path, options.skin).orEmpty() else emptyList()

    fun glide(language: Language, trace: KeyboardGlideTrace): List<String> =
        indexes[language]?.glide(trace, options.skin, personal[language].orEmpty()).orEmpty()

    fun addWord(language: Language, word: String) {
        if (word.length !in 2..MAX_LENGTH || !word.first().isLetter() || !word.last().isLetter() ||
            word.any { !it.isLetter() && it != '\u200c' && it != '\'' }) return
        synchronized(lock) {
            val saved = preferences
            val existing = personal[language] ?: saved.getString(language.code, "").orEmpty().split('\n')
            val words = listOf(word) + existing.filter { it.isNotBlank() && !it.equals(word, ignoreCase = true) }
                .take(MAX_PERSONAL - 1)
            personal = personal + (language to words)
            saved.edit().putString(language.code, words.joinToString("\n")).apply()
        }
    }

    fun clearWords() {
        synchronized(lock) {
            personal = emptyMap()
            preferences.edit().clear().apply()
        }
    }

    private companion object {
        const val MAX_LENGTH = 36
        const val MAX_PERSONAL = 256
        val lock = Any()
        @Volatile var indexes: Map<Language, KeyboardWordIndex> = emptyMap()
        @Volatile var personal: Map<Language, List<String>> = emptyMap()
    }
}

// Automatic replacements deliberately exclude approximate matches, names, and ambiguous homophones.
private fun explicitCorrection(language: Language, word: String): String? {
    val replacement = when (language) {
        Language.PERSIAN -> when (word) {
            "میخواهم" -> "می‌خواهم"
            "میخوام" -> "می‌خوام"
            "میتوانم" -> "می‌توانم"
            "میتونم" -> "می‌تونم"
            "میتوانید" -> "می‌توانید"
            "میتونید" -> "می‌تونید"
            "میکنم" -> "می‌کنم"
            "میکنی" -> "می‌کنی"
            "میکنیم" -> "می‌کنیم"
            "میکنید" -> "می‌کنید"
            "میکند" -> "می‌کند"
            "میکنند" -> "می‌کنند"
            "میشه" -> "می‌شه"
            "میشود" -> "می‌شود"
            "میشوند" -> "می‌شوند"
            "نمیشود" -> "نمی‌شود"
            "نمیشه" -> "نمی‌شه"
            "نمیدانم" -> "نمی‌دانم"
            "نمیدونم" -> "نمی‌دونم"
            "میروم" -> "می‌روم"
            "میرم" -> "می‌رم"
            "خاهش" -> "خواهش"
            "سپاسگذارم" -> "سپاسگزارم"
            "سلاام" -> "سلام"
            else -> null
        }
        Language.ARABIC -> when (word) {
            "هاذا" -> "هذا"
            "هاذه" -> "هذه"
            "لاكن" -> "لكن"
            "اللذي" -> "الذي"
            "اللتي" -> "التي"
            "ذالك" -> "ذلك"
            else -> null
        }
        Language.ENGLISH -> when (word.lowercase()) {
            "teh", "hte" -> "the"
            "thier" -> "their"
            "adn" -> "and"
            "recieve" -> "receive"
            "beleive" -> "believe"
            "becuase", "beacuse" -> "because"
            "definately" -> "definitely"
            "tomorow" -> "tomorrow"
            "woudl" -> "would"
            "shoudl" -> "should"
            "helllo" -> "hello"
            "dont" -> "don't"
            "wasnt" -> "wasn't"
            "doesnt" -> "doesn't"
            "didnt" -> "didn't"
            "isnt" -> "isn't"
            "couldnt" -> "couldn't"
            "wouldnt" -> "wouldn't"
            "shouldnt" -> "shouldn't"
            "youre" -> "you're"
            else -> null
        }
    } ?: return null
    if (language == Language.ENGLISH && word.drop(1).any { it.isUpperCase() }) return null
    return replacement.withCase(word)
}

private fun String.withCase(typed: String): String = when {
    !typed.first().isUpperCase() -> this
    typed.length > 1 && typed.all { it.isUpperCase() } -> uppercase()
    else -> replaceFirstChar { it.uppercaseChar() }
}

private fun foldLetter(char: Char, language: Language): Char = when (char) {
    'آ', 'أ', 'إ', 'ٱ' -> 'ا'
    'ي', 'ی' -> if (language == Language.PERSIAN) 'ی' else 'ي'
    'ى' -> if (language == Language.PERSIAN) 'ی' else char
    'ك', 'ک' -> if (language == Language.PERSIAN) 'ک' else 'ك'
    in 'A'..'Z' -> char.lowercaseChar()
    else -> char
}

private fun ignored(char: Char) = char == '\u200c' || char == '\'' || char == '’' ||
    char == '\u0640' || char in '\u064B'..'\u065F'

/** Two frequency-ordered indexes, one for prefixes and one for the ends of a gesture.
 * Offsets refer to a single string. A lookup never allocates a String per candidate.
 */
internal class KeyboardWordIndex(private val language: Language, private val data: String) {
    private val count = data.count { it == '\n' }
    private val offsets = IntArray(count + 1)
    private val keys = CharArray(data.length)
    private val lengths = ByteArray(count)
    private val byPrefix = IntArray(4096) { -1 }
    private val byEnds = IntArray(4096) { -1 }
    private val nextPrefix = IntArray(count)
    private val nextEnds = IntArray(count)
    private val centers = coordinates(KeyboardSkin.GOOGLE)
    private val samsungCenters = if (language == Language.PERSIAN) coordinates(KeyboardSkin.SAMSUNG) else centers

    private fun coordinates(skin: KeyboardSkin): IntArray {
        val points = IntArray(2048) { -1 }
        // Half-key units. Short rows between shift and delete start 1.5 keys in.
        KeyboardLayout.letterRows(language, skin).forEachIndexed { row, letters ->
            val inset = (10 - letters.length).coerceAtLeast(0)
            letters.forEachIndexed { column, char ->
                points[foldLetter(char, language).code] = (row * 2 shl 8) or (column * 2 + inset)
            }
        }
        fun alias(c: Char, base: Char) {
            if (points[c.code] < 0) points[c.code] = points[base.code]
        }
        // The extra letters shown above Samsung's Persian keys share their base key.
        if (language == Language.PERSIAN && skin == KeyboardSkin.SAMSUNG) {
            alias('ض', 'ص')
            alias('غ', 'ع')
            alias('ظ', 'ط')
            alias('ژ', 'ز')
            alias('ذ', 'د')
            alias('ء', 'گ')
        }
        if (language != Language.ENGLISH) {
            alias('ئ', if (language == Language.PERSIAN) 'ی' else 'ي')
            alias('ؤ', 'و')
            if (language == Language.PERSIAN) alias('ة', 'ه')
        }
        return points
    }

    init {
        var index = 0
        var start = 0
        var position = 0
        for (i in data.indices) {
            val char = data[i]
            if (char == '\n') {
                lengths[index] = (position - start).toByte()
                start = i + 1
                position = start
                offsets[++index] = start
            } else if (!ignored(char) && char != '\r') keys[position++] = foldLetter(char, language)
        }
        for (i in count - 1 downTo 0) {
            val at = offsets[i]
            val length = lengths[i].toInt()
            if (length < 2) continue
            val prefix = bucket(keys[at], keys[at + 1])
            val ends = bucket(keys[at], keys[at + length - 1])
            nextPrefix[i] = byPrefix[prefix]
            byPrefix[prefix] = i
            nextEnds[i] = byEnds[ends]
            byEnds[ends] = i
        }
    }

    private fun bucket(a: Char, b: Char) = (a.code * 71 + b.code) and 4095
    private fun word(i: Int) = data.substring(offsets[i], offsets[i + 1] - 1).trimEnd('\r')

    private fun normalized(input: String): String = buildString(input.length) {
        for (ch in input) {
            if (ignored(ch)) continue
            append(foldLetter(ch, language))
        }
    }

    fun complete(typed: String, result: MutableList<String>) {
        val key = normalized(typed)
        if (key.isEmpty()) return
        val single = key.length == 1
        var i = if (single) 0 else byPrefix[bucket(key.first(), key[1])]
        val limit = if (single) minOf(count, 4096) else count
        while (i in 0 until limit && result.size < 3) {
            val n = lengths[i].toInt()
            if (n >= key.length && matches(offsets[i], key)) {
                val candidate = word(i).withCase(typed)
                if (candidate != typed && candidate !in result) result.add(candidate)
            }
            i = if (single) i + 1 else nextPrefix[i]
        }
        // Offer one-edit neighbours only when there are free slots, never auto-replace them.
        if (key.length < 4 || result.size == 3) return
        i = byEnds[bucket(key.first(), key.last())]
        while (i >= 0 && result.size < 3) {
            val start = offsets[i]
            val n = lengths[i].toInt()
            if (keys[start] == key.first() && keys[start + n - 1] == key.last() &&
                kotlin.math.abs(n - key.length) <= 1 && oneEdit(start, n, key)) {
                val candidate = word(i).withCase(typed)
                if (candidate != typed && candidate !in result) result.add(candidate)
            }
            i = nextEnds[i]
        }
    }

    private fun matches(start: Int, prefix: String): Boolean {
        for (j in prefix.indices) if (keys[start + j] != prefix[j]) return false
        return true
    }

    private fun oneEdit(start: Int, n: Int, typed: String): Boolean {
        var j = 0
        while (j < minOf(typed.length, n) && keys[start + j] == typed[j]) j++
        if (j == n && j == typed.length) return false
        val swap = n == typed.length && j + 1 < n && keys[start + j] == typed[j + 1] && keys[start + j + 1] == typed[j]
        var a = j + if (n < typed.length) 0 else if (swap) 2 else 1
        var b = j + if (n > typed.length) 0 else if (swap) 2 else 1
        while (a < n && b < typed.length) if (keys[start + a++] != typed[b++]) return false
        return true
    }

    fun glide(trace: KeyboardGlideTrace, skin: KeyboardSkin, personal: List<String> = emptyList()): List<String> {
        if (trace.size < 2 || trace.distance !in .85f..96f) return emptyList()
        val decoder = KeyboardGlideDecoder(trace, if (skin == KeyboardSkin.SAMSUNG) samsungCenters else centers)
        val first = decoder.nearby(true)
        val last = decoder.nearby(false)
        if (first.isEmpty() || last.isEmpty()) return emptyList()
        for (i in personal.indices) {
            val text = personal[i]
            if (text.isEmpty() || foldLetter(text.first(), language) !in first ||
                foldLetter(text.last(), language) !in last) continue
            val key = normalized(text).toCharArray()
            decoder.consider(-1 - i, key, 0, key.size)
        }
        for (a in first) for (b in last) {
            var i = byEnds[bucket(a, b)]
            while (i >= 0) {
                val start = offsets[i]
                val n = lengths[i].toInt()
                if (keys[start] == a && keys[start + n - 1] == b) decoder.consider(i, keys, start, n)
                i = nextEnds[i]
            }
        }
        return decoder.results().map { if (it < 0) personal[-it - 1] else word(it) }.distinct()
    }

    fun glide(path: String, skin: KeyboardSkin = KeyboardSkin.GOOGLE): List<String> {
        val layout = if (skin == KeyboardSkin.SAMSUNG) samsungCenters else centers
        if (path.length !in 2..96) return emptyList()
        val trace = KeyboardGlideTrace()
        for (c in normalized(path)) {
            val point = layout.getOrElse(c.code) { -1 }
            if (point < 0) return emptyList()
            trace.add((point and 255) * .5f, (point shr 8) * .5f)
        }
        return glide(trace, skin).map { it.withCase(path) }
    }
}
