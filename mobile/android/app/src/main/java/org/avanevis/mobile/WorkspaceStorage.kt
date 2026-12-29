package org.avanevis.mobile

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.Writer

internal class WorkspaceStorage(context: Context) {
    data class Saved(val queue: List<QueueItem>, val history: List<Transcript>, val language: Language,
        val recordings: List<SavedRecording> = emptyList())

    private val path = File(context.noBackupFilesDir, "workspace.json")
    private val file = AtomicFile(path)
    private val mediaDir = File(context.noBackupFilesDir, "media")
    var unreadable = false
        private set

    fun read(): Saved {
        unreadable = false
        return try {
            JsonReader(file.openRead().reader(Charsets.UTF_8)).use(::readWorkspace)
        } catch (_: FileNotFoundException) {
            unreadable = path.exists() || File(path.path + ".bak").exists()
            Saved(emptyList(), emptyList(), Language.PERSIAN)
        } catch (_: Exception) {
            unreadable = true
            Log.w("AvaNevis", "Workspace could not be read")
            Saved(emptyList(), emptyList(), Language.PERSIAN)
        }
    }

    // Keep only one JSON row in memory alongside the actual domain objects. In
    // particular, avoid making full UTF-8 and UTF-16 copies of the entire history.
    private fun readWorkspace(reader: JsonReader): Saved {
        var version = 1
        var language = Language.PERSIAN
        var queue = emptyList<QueueItem>()
        var history = emptyList<Transcript>()
        var recordings = emptyList<SavedRecording>()
        val seen = hashSetOf<String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (!seen.add(name)) {
                unreadable = true
                reader.skipValue()
                continue
            }
            when (name) {
                "version" -> {
                    version = reader.nextString().toInt()
                    require(version == 1 || version == 2)
                }
                "language" -> if (reader.peek() == JsonToken.STRING) {
                    language = parseLanguage(reader.nextString()) ?: Language.PERSIAN
                } else reader.skipValue()
                "queue" -> queue = reader.entries(QueueItem::id, ::readQueue)
                "history" -> history = reader.entries(Transcript::id, ::readTranscript)
                "recordings" -> recordings = reader.entries(SavedRecording::id, ::readRecording)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        if ("queue" !in seen && "history" !in seen && "recordings" !in seen) unreadable = true
        if (version == 1) {
            val queueById = queue.associateBy(QueueItem::id)
            history = history.map { record ->
                val oldItem = queueById[record.id]
                if (record.recordingSource == null && oldItem?.source != null) {
                    record.copy(recordingSource = oldItem.source, kind = oldItem.kind)
                } else record
            }
            recordings = migrateRecordings(queue, history)
        }
        return Saved(queue, history, language, recordings)
    }

    private fun writeWorkspace(out: Writer, saved: Saved) {
        out.write("{\"version\":2,\"language\":" + JSONObject.quote(saved.language.code))
        out.rows("queue", saved.queue) { item ->
            put("id", item.id)
            put("title", item.title)
            put("status", item.status.name)
            put("progress", item.progress)
            put("text", item.text)
            put("error", item.error)
            put("source", item.source?.toString())
            put("language", item.language?.code)
            put("elapsedMillis", item.elapsedMillis)
            put("kind", item.kind.name)
            put("durationMillis", item.durationMillis)
            put("separateSpeakers", item.separateSpeakers)
        }
        out.rows("history", saved.history) { item ->
            put("id", item.id)
            put("title", item.title)
            put("text", item.text)
            put("partial", item.partial)
            put("createdAt", item.createdAt)
            put("language", item.language.code)
            put("modelLabel", item.modelLabel)
            put("originalTitle", item.originalTitle)
            put("elapsedMillis", item.elapsedMillis)
            put("speakerElapsedMillis", item.speakerElapsedMillis)
            put("recordingSource", item.recordingSource?.toString())
            put("conversation", item.conversation?.json())
            put("kind", item.kind.name)
            put("durationMillis", item.durationMillis)
        }
        out.rows("recordings", saved.recordings) { recording ->
            put("id", recording.id)
            put("source", recording.source.toString())
            put("kind", recording.kind.name)
            put("audioTitle", recording.audioTitle)
            put("textTitle", recording.textTitle)
            put("createdAt", recording.createdAt)
            put("durationMillis", recording.durationMillis)
        }
        out.write('}'.code)
        out.flush()
    }

    private fun <T> Writer.rows(key: String, items: List<T>, populate: JSONObject.(T) -> Unit) {
        write("," + JSONObject.quote(key) + ":[")
        for ((index, item) in items.withIndex()) {
            if (index > 0) write(','.code)
            val row = JSONObject()
            row.populate(item)
            write(row.toString())
        }
        write(']'.code)
    }

    fun write(saved: Saved) {
        // A failed read must never turn a later preference change into deletion of the original.
        // Keep the readable portion in place until the replacement succeeds.
        if (unreadable) {
            val recovery = File(path.parentFile, "workspace-recovery-${java.util.UUID.randomUUID()}.json")
            if (!path.isFile || File(path.path + ".bak").exists()) {
                throw IOException("Could not preserve the previous workspace")
            }
            try {
                path.inputStream().use { input ->
                    recovery.outputStream().use { copy ->
                        input.copyTo(copy)
                        copy.fd.sync()
                    }
                }
            } catch (failure: IOException) {
                recovery.delete()
                throw failure
            }
            unreadable = false
        }
        val output = file.startWrite()
        try {
            writeWorkspace(output.bufferedWriter(Charsets.UTF_8), saved)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun readQueue(obj: JSONObject): QueueItem? {
        val id = obj.nonBlankString("id") ?: return null
        val status = JobStatus.entries.firstOrNull { it.name == obj.optString("status") } ?: return null
        val source = obj.source("source")
        val title = obj.optString("title", "فایل رسانه‌ای")
        return QueueItem(
            id, title, status, obj.optInt("progress").coerceIn(0, 100),
            obj.optString("text"), obj.optional("error"), source, parseLanguage(obj.optString("language")), obj.elapsed(),
            obj.kind() ?: legacyKind(source, title), obj.millis("durationMillis"),
            obj.optional("separateSpeakers")?.toBooleanStrictOrNull(),
        )
    }

    private fun readTranscript(obj: JSONObject): Transcript? {
        val id = obj.nonBlankString("id") ?: return null
        val text = obj.nonBlankString("text") ?: return null
        val title = obj.optString("title", "فایل رسانه‌ای")
        val original = obj.optString("originalTitle", title)
        val source = obj.source("recordingSource")
        val conversation = Conversation.read(obj.optJSONObject("conversation"))
        if (!obj.isNull("conversation") && conversation == null) unreadable = true
        return Transcript(
            id, title, text, obj.optBoolean("partial"),
            obj.optLong("createdAt"), parseLanguage(obj.optString("language")) ?: Language.PERSIAN,
            original, obj.elapsed(), source, obj.kind() ?: legacyKind(source, original), obj.millis("durationMillis"),
            conversation,
            obj.optional("modelLabel") ?: "آوا",
            conversation?.let { obj.millis("speakerElapsedMillis") },
        )
    }

    private fun readRecording(obj: JSONObject): SavedRecording? {
        val id = obj.nonBlankString("id") ?: return null
        val source = obj.source("source") ?: return null
        val kind = obj.kind()?.takeIf { it != InputKind.FILE } ?: return null
        val localFormat = when (kind) {
            InputKind.SYSTEM, InputKind.KEYBOARD -> InputKind.LIVE
            else -> kind
        }
        if (legacyKind(source, "") != localFormat) return null
        return SavedRecording(id, source, kind, obj.optString("audioTitle", kind.label),
            obj.optString("textTitle", kind.label), obj.optLong("createdAt"), obj.millis("durationMillis"))
    }

    private fun migrateRecordings(queue: List<QueueItem>, history: List<Transcript>): List<SavedRecording> =
        (history.mapNotNull { item ->
            item.recordingSource?.takeIf { legacyKind(it, "") != InputKind.FILE }?.let {
                SavedRecording(item.id, it, item.kind, item.originalTitle, item.title, item.createdAt, item.durationMillis)
            }
        } + queue.mapNotNull { item ->
            item.source?.takeIf { legacyKind(it, "") != InputKind.FILE }?.let {
                SavedRecording(item.id, it, item.kind, item.title, item.title,
                    it.path?.let { path -> File(path).lastModified() } ?: 0L, item.durationMillis)
            }
        }).distinctBy(SavedRecording::id)

    private fun legacyKind(source: Uri?, title: String): InputKind {
        if (source != null) {
            val local = source.path?.let(::File)?.takeIf { source.scheme == "file" && it.parentFile == mediaDir }
            return when (local?.extension) {
                "m4a" -> InputKind.MICROPHONE
                "wav" -> InputKind.LIVE
                else -> InputKind.FILE
            }
        }
        return when {
            title.startsWith("ضبط زنده ") -> InputKind.LIVE
            title.startsWith("ضبط میکروفون ") -> InputKind.MICROPHONE
            else -> InputKind.FILE
        }
    }

    private fun parseLanguage(code: String): Language? = Language.entries.firstOrNull { it.code == code }

    private fun JSONObject.nonBlankString(key: String) = (opt(key) as? String)?.takeIf(String::isNotBlank)
    private fun JSONObject.optional(key: String) = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    private fun JSONObject.elapsed() = millis("elapsedMillis")
    private fun JSONObject.millis(key: String) = optLong(key, -1).takeIf { it >= 0 }
    private fun JSONObject.kind() = InputKind.entries.firstOrNull { it.name == optString("kind") }
    private fun JSONObject.source(key: String) = optional(key)?.let(Uri::parse)?.takeIf { it.scheme == "content" || it.scheme == "file" }

    private fun <T> JsonReader.entries(id: (T) -> String, transform: (JSONObject) -> T?): List<T> {
        if (peek() != JsonToken.BEGIN_ARRAY) {
            skipValue()
            unreadable = true
            return emptyList()
        }
        val seen = hashSetOf<String>()
        return buildList {
            beginArray()
            while (hasNext()) {
                val value = (readValue() as? JSONObject)?.let(transform)
                if (value == null || !seen.add(id(value))) unreadable = true else add(value)
            }
            endArray()
        }
    }

    // The existing conversation and migration readers take org.json objects.
    private fun JsonReader.readValue(depth: Int = 0): Any {
        if (depth > 12) {
            skipValue()
            unreadable = true
            return JSONObject.NULL
        }
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().also { obj ->
                beginObject()
                while (hasNext()) obj.put(nextName(), readValue(depth + 1))
                endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().also { array ->
                beginArray()
                while (hasNext()) array.put(readValue(depth + 1))
                endArray()
            }
            JsonToken.STRING -> nextString()
            JsonToken.NUMBER -> nextString().let { it.toLongOrNull() ?: it.toDouble() }
            JsonToken.BOOLEAN -> nextBoolean()
            JsonToken.NULL -> { nextNull(); JSONObject.NULL }
            else -> throw IOException("Missing workspace value")
        }
    }
}
