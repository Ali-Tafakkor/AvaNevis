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
    data class Saved(val queue: List<QueueItem>, val history: List<Transcript>, val language: Language)

    private val file = AtomicFile(File(context.noBackupFilesDir, "workspace.json"))

    fun read(): Saved {
        return try {
            val root = JSONObject(file.readFully().toString(Charsets.UTF_8))
            val queue = root.optJSONArray("queue").entries(::readQueue)
            val history = root.optJSONArray("history").entries(::readTranscript)
            Saved(queue, history, parseLanguage(root.optString("language")) ?: Language.PERSIAN)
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
        })
        val history = JSONArray()
        for (item in saved.history) history.put(JSONObject().apply {
            put("id", item.id)
            put("title", item.title)
            put("text", item.text)
            put("partial", item.partial)
            put("createdAt", item.createdAt)
            put("language", item.language.code)
            put("originalTitle", item.originalTitle)
            put("elapsedMillis", item.elapsedMillis)
            put("recordingSource", item.recordingSource?.toString())
        })
        val root = JSONObject()
            .put("version", 1)
            .put("language", saved.language.code)
            .put("queue", queue)
            .put("history", history)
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
        val source = obj.optional("source")?.let(Uri::parse)?.takeIf { it.scheme == "content" || it.scheme == "file" }
        return QueueItem(
            id, obj.optString("title", "فایل رسانه‌ای"), status, obj.optInt("progress").coerceIn(0, 100),
            obj.optString("text"), obj.optional("error"), source, parseLanguage(obj.optString("language")), obj.elapsed(),
        )
    }

    private fun readTranscript(obj: JSONObject): Transcript? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val text = obj.optString("text").takeIf { it.isNotBlank() } ?: return null
        val title = obj.optString("title", "فایل رسانه‌ای")
        return Transcript(
            id, title, text, obj.optBoolean("partial"),
            obj.optLong("createdAt"), parseLanguage(obj.optString("language")) ?: Language.PERSIAN,
            obj.optString("originalTitle", title), obj.elapsed(),
            obj.optional("recordingSource")?.let(Uri::parse)?.takeIf { it.scheme == "file" },
        )
    }

    private fun parseLanguage(code: String): Language? = Language.entries.firstOrNull { it.code == code }

    private fun JSONObject.optional(key: String) = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    private fun JSONObject.elapsed() = optLong("elapsedMillis", -1).takeIf { it >= 0 }

    private fun <T> JSONArray?.entries(transform: (JSONObject) -> T?): List<T> {
        val array = this ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) array.optJSONObject(index)?.let(transform)?.let(::add)
        }
    }
}
