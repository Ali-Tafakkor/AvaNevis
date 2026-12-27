package org.avanevis.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class TimedWord(val start: Double, val end: Double, val text: String, val join: Boolean)

data class Conversation(
    val speakers: Map<Int, String>,
    val turns: List<Turn>,
    val rows: List<Row>,
    val merges: List<Pair<Int, Int>> = emptyList(),
) {
    data class Turn(val start: Double, val end: Double, val speaker: Int)
    data class Row(
        val id: Int, val start: Double, val end: Double, val text: String, val speaker: Int?,
        val join: Boolean, val flags: Int, val reviewed: Boolean = false,
    )

    fun speaker(id: Int?): Int? {
        var current = id
        repeat(merges.size) { current = merges.firstOrNull { it.first == current }?.second ?: return current }
        return current
    }

    fun name(id: Int?): String {
        val resolved = speaker(id) ?: return tr("نامشخص")
        val stored = speakers[resolved] ?: return tr("نامشخص")
        // Only the engine's original label is localized. Keep saved names and JSON unchanged.
        return if (resolved in 0..7 && stored == "گویندهٔ ${'۱' + resolved}") {
            trf("گویندهٔ {0}", uiNumber(resolved + 1))
        } else stored
    }
    fun visibleSpeakers() = speakers.keys.filter { speaker(it) == it }

    fun text(withTimes: Boolean): String = buildString {
        var previous: Int? = null
        for (row in rows) {
            if (row.text.isBlank()) continue
            val id = speaker(row.speaker)
            if (isEmpty() || withTimes || id != previous) {
                if (isNotEmpty()) append('\n')
                if (withTimes) append("[${speakerTime(row.start)}] ")
                append(name(id)).append(" — ")
            } else if (!row.join) append(' ')
            append(row.text)
            previous = id
        }
    }

    internal fun json() = JSONObject()
        .put("schema", 1)
        .put("engine", "nemotron-3-int8+eres2net")
        .put("speakers", JSONArray(speakers.map { JSONArray().put(it.key).put(it.value) }))
        .put("turns", JSONArray(turns.map { JSONArray().put(it.start).put(it.end).put(it.speaker) }))
        .put("rows", JSONArray(rows.map {
            JSONObject().put("id", it.id).put("start", it.start).put("end", it.end).put("text", it.text)
                .put("speaker", it.speaker ?: JSONObject.NULL).put("join", it.join)
                .put("flags", it.flags).put("reviewed", it.reviewed)
        }))
        .put("merges", JSONArray(merges.map { JSONArray().put(it.first).put(it.second) }))

    companion object {
        internal fun read(json: JSONObject?): Conversation? = runCatching {
            if (json == null || json.optInt("schema") != 1) return null
            val speakers = json.getJSONArray("speakers").items { getJSONArray(it).let { p -> p.getInt(0) to p.getString(1) } }.toMap()
            val turns = json.getJSONArray("turns").items { getJSONArray(it).let { t -> Turn(t.getDouble(0), t.getDouble(1), t.getInt(2)) } }
            val rows = json.getJSONArray("rows").items {
                val row = getJSONObject(it)
                Row(row.getInt("id"), row.getDouble("start"), row.getDouble("end"), row.getString("text"),
                    row.optInt("speaker", -1).takeIf(speakers::containsKey), row.optBoolean("join"),
                    row.optInt("flags"), row.optBoolean("reviewed"))
            }
            val merges = json.getJSONArray("merges").items { getJSONArray(it).let { p -> p.getInt(0) to p.getInt(1) } }
            Conversation(speakers, turns, rows, merges)
        }.getOrNull()

        private fun <T> JSONArray.items(read: JSONArray.(Int) -> T) = List(length()) { read(this, it) }
    }
}

internal fun speakerTime(seconds: Double): String {
    val ticks = (10 * seconds).toLong().coerceAtLeast(0)
    return String.format(Locale.ROOT, "%02d:%02d:%02d.%d", ticks / 36000, ticks / 600 % 60, ticks / 10 % 60, ticks % 10)
}
