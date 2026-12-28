package org.avanevis.mobile

internal enum class HistoryFilter(val label: String) {
    ALL("همهٔ متن‌ها"), PARTIAL("متن‌های ناتمام"), CONVERSATION("گفت‌وگوها")
}

/** Search is local. Keep the saved spelling and the displayed text intact. */
internal data class HistoryQuery(val text: String = "", val filter: HistoryFilter = HistoryFilter.ALL) {
    private val words = fold(text).split(whitespace).filter(String::isNotEmpty).distinct()
    val active get() = words.isNotEmpty() || filter != HistoryFilter.ALL

    fun matches(record: Transcript): Boolean {
        if (filter == HistoryFilter.PARTIAL && !record.partial) return false
        if (filter == HistoryFilter.CONVERSATION && record.conversation == null) return false
        if (words.isEmpty()) return true
        val remaining = words.toMutableList()
        fun containsAll(value: String): Boolean {
            val folded = fold(value)
            remaining.removeAll { it in folded }
            return remaining.isEmpty()
        }
        if (containsAll(record.title) || containsAll(record.originalTitle) || containsAll(record.text)) return true
        val conversation = record.conversation ?: return false
        return conversation.visibleSpeakers().any { containsAll(conversation.name(it)) } ||
            conversation.rows.any { containsAll(it.text) }
    }

    /** Preserve the original spelling, including combining marks, when showing a match deep in a transcript. */
    fun preview(record: Transcript): String {
        if (words.isNotEmpty()) {
            fun snippet(value: String): String? {
                val folded = fold(value)
                var index = -1
                for (word in words) {
                    val at = folded.indexOf(word)
                    if (at >= 0 && (index == -1 || at < index)) index = at
                    if (index == 0) break
                }
                if (index == -1) return null
                var start = 0
                var remaining = index
                while (remaining > 0 && start < value.length) {
                    if (normalized(value[start++]) != SKIP) remaining--
                }
                return excerpt(value, start)
            }
            snippet(record.text)?.let { return it }
            record.conversation?.let { conversation ->
                for (row in conversation.rows) snippet(row.text)?.let { return it }
                for (id in conversation.visibleSpeakers()) snippet(conversation.name(id))?.let { return it }
            }
            if (record.originalTitle != record.title) snippet(record.originalTitle)?.let { return it }
        }
        return excerpt(record.text, 0)
    }

    private fun excerpt(value: String, match: Int): String {
        var start = (match - 14).coerceAtLeast(0)
        if (start > 0 && value[start].isLowSurrogate()) start--
        var end = (start + 240).coerceAtMost(value.length)
        if (end < value.length && value[end].isLowSurrogate()) end--
        val body = value.substring(start, end).replace('\n', ' ').replace('\r', ' ').trim()
        return (if (start > 0) "… " else "") + body + (if (end < value.length) "…" else "")
    }

    // Most characters in a transcript already match. Avoid boxing each Arabic
    // letter and copy only when the spelling actually needs normalization.
    private fun fold(value: String): String {
        var buffer: StringBuilder? = null
        var start = 0
        for (index in value.indices) {
            val c = value[index]
            val replacement = normalized(c)
            if (replacement == c && c != SKIP) continue
            if (buffer == null) buffer = StringBuilder(value.length)
            buffer.append(value, start, index)
            if (replacement != SKIP) buffer.append(replacement)
            start = index + 1
        }
        return buffer?.append(value, start, value.length)?.toString() ?: value
    }

    private fun normalized(c: Char): Char = when (c) {
        'ي', 'ى' -> 'ی'
        'ك' -> 'ک'
        'أ', 'إ', 'ٱ' -> 'ا'
        in '۰'..'۹' -> '0' + (c - '۰')
        in '٠'..'٩' -> '0' + (c - '٠')
        '\u200c', '\u200d', '\u0640', in '\u064b'..'\u065f', '\u0670' -> SKIP
        in '\u0600'..'\u06ff', in 'a'..'z', in '\u0000'..'@' -> c
        else -> c.lowercaseChar()
    }

    private companion object {
        const val SKIP = '\u0000'
        val whitespace = Regex("\\s+")
    }
}

/** Page boundaries apply to rendering only. Selection spans the entire filtered section. */
internal class HistoryBrowser {
    var query = HistoryQuery()
        private set
    var page = 0
        private set
    private var previous: List<Transcript>? = null
    private var section: HistorySection? = null
    private var locale: String? = null
    private var results = emptyList<Transcript>()

    fun applyQuery(next: HistoryQuery = HistoryQuery()) {
        page = 0
        query = next
        previous = null
        results = emptyList()
    }

    fun showPage(requested: Int) { page = requested.coerceIn(0, lastPage) }
    val lastPage get() = (results.size - 1).coerceAtLeast(0) / PAGE_SIZE
    val visible get() = results.subList(page * PAGE_SIZE, minOf((page + 1) * PAGE_SIZE, results.size))

    fun find(history: List<Transcript>, scope: HistorySection): List<Transcript> {
        if (previous != history || section != scope || locale != UiPrefs.language) {
            locale = UiPrefs.language
            section = scope
            previous = history
            results = history.filter { scope.includes(it.kind) && query.matches(it) }
                .sortedByDescending(Transcript::createdAt)
            showPage(page)
        }
        return results
    }

    companion object { const val PAGE_SIZE = 15 }
}
