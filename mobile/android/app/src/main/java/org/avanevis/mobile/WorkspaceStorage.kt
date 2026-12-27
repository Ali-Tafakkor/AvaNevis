package org.avanevis.mobile

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal class WorkspaceStorage(context: Context) {
    data class Saved(val queue: List<QueueItem>, val history: List<Transcript>, val language: Language,
        val recordings: List<SavedRecording> = emptyList())

    private val file = AtomicFile(File(context.noBackupFilesDir, "workspace.json"))
    private val mediaDir = File(context.noBackupFilesDir, "media")

    fun read(): Saved {
        return try {
            val root = JSONObject(file.readFully().toString(Charsets.UTF_8))
            val queue = root.optJSONArray("queue").entries(::readQueue)
            val queueById = queue.associateBy(QueueItem::id)
            val legacy = root.optInt("version", 1) == 1
            val history = root.optJSONArray("history").entries(::readTranscript).map { record ->
                val oldItem = queueById[record.id]
                if (legacy && record.recordingSource == null && oldItem?.source != null) {
                    record.copy(recordingSource = oldItem.source, kind = oldItem.kind)
                } else record
            }
            val recordings = if (legacy) migrateRecordings(queue, history)
                else root.optJSONArray("recordings").entries(::readRecording)
            Saved(queue, history, parseLanguage(root.optString("language")) ?: Language.PERSIAN, recordings)
        } catch (_: FileNotFoundException) {
            Saved(emptyList(), emptyList(), Language.PERSIAN)
        } catch (failure: Exception) {
            Log.w("AvaNevis", "Workspace could not be read", failure)
            Saved(emptyList(), emptyList(), Language.PERSIAN)
        }
    }

    fun write(saved: Saved) {
        val queue = JSONArray()
        for (item in saved.queue) queue.put(JSONObject().apply {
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
        })
        val history = JSONArray()
        for (item in saved.history) history.put(JSONObject().apply {
            put("id", item.id)
            put("title", item.title)
            put("text", item.text)
            put("partial", item.partial)
            put("createdAt", item.createdAt)
            put("language", item.language.code)
            put("modelLabel", item.modelLabel)
            put("originalTitle", item.originalTitle)
            put("elapsedMillis", item.elapsedMillis)
            put("recordingSource", item.recordingSource?.toString())
            put("conversation", item.conversation?.json())
            put("kind", item.kind.name)
            put("durationMillis", item.durationMillis)
        })
        val recordings = JSONArray()
        for (recording in saved.recordings) recordings.put(JSONObject().apply {
            put("id", recording.id)
            put("source", recording.source.toString())
            put("kind", recording.kind.name)
            put("audioTitle", recording.audioTitle)
            put("textTitle", recording.textTitle)
            put("createdAt", recording.createdAt)
            put("durationMillis", recording.durationMillis)
        })
        val root = JSONObject()
            .put("version", 2)
            .put("language", saved.language.code)
            .put("queue", queue)
            .put("history", history)
            .put("recordings", recordings)
        val output = file.startWrite()
        try {
            output.write(root.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun readQueue(obj: JSONObject): QueueItem? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val status = JobStatus.entries.firstOrNull { it.name == obj.optString("status") } ?: JobStatus.WAITING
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
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val text = obj.optString("text").takeIf { it.isNotBlank() } ?: return null
        val title = obj.optString("title", "فایل رسانه‌ای")
        val original = obj.optString("originalTitle", title)
        val source = obj.source("recordingSource")
        return Transcript(
            id, title, text, obj.optBoolean("partial"),
            obj.optLong("createdAt"), parseLanguage(obj.optString("language")) ?: Language.PERSIAN,
            original, obj.elapsed(), source, obj.kind() ?: legacyKind(source, original), obj.millis("durationMillis"),
            Conversation.read(obj.optJSONObject("conversation")),
            obj.optional("modelLabel") ?: "آوا",
        )
    }

    private fun readRecording(obj: JSONObject): SavedRecording? {
        val id = obj.optional("id") ?: return null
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

    private fun JSONObject.optional(key: String) = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    private fun JSONObject.elapsed() = millis("elapsedMillis")
    private fun JSONObject.millis(key: String) = optLong(key, -1).takeIf { it >= 0 }
    private fun JSONObject.kind() = InputKind.entries.firstOrNull { it.name == optString("kind") }
    private fun JSONObject.source(key: String) = optional(key)?.let(Uri::parse)?.takeIf { it.scheme == "content" || it.scheme == "file" }

    private fun <T> JSONArray?.entries(transform: (JSONObject) -> T?): List<T> {
        val array = this ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) array.optJSONObject(index)?.let(transform)?.let(::add)
        }
    }
}
