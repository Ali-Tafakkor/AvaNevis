package org.avanevis.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

internal class MobileDiagnostics(context: Context) {
    private val recognizer = AvaModel(context)
    private val saved = context.getSharedPreferences("technical_events", Context.MODE_PRIVATE)
    private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    @Synchronized
    fun conversion(input: String, language: Language, outcome: JobStatus, elapsed: Long,
        audioMillis: Long? = null, phase: String? = null, error: String? = null) {
        val status = when (outcome) {
            JobStatus.COMPLETE -> "completed"
            JobStatus.PARTIAL -> "interrupted"
            JobStatus.WAITING -> "cancelled"
            else -> "failed"
        }
        record("conversions", 3, JSONObject().put("at", now()).put("input", input)
            .put("model", modelKey(language)).put("language", language.code).put("status", status)
            .put("device", "cpu").put("mode", "auto").put("elapsed_ms", elapsed)
            .put("audio_ms", audioMillis).put("last_phase", phase).put("error", error))
    }

    @Synchronized
    fun event(area: String, action: String, phase: String, source: String? = null, format: String? = null,
        error: String? = null, httpStatus: Int? = null) {
        record("activity", 18, JSONObject().put("at", now()).put("area", area).put("event", action)
            .put("phase", phase).put("source", source).put("format", format)
            .put("error", error).put("http_status", httpStatus))
    }

    @Synchronized
    fun audioExport(kind: InputKind, action: AudioExport.Action, format: String, status: String, phase: String,
        failure: Throwable? = null) {
        val source = if (kind == InputKind.SYSTEM) "system_audio" else kind.name.lowercase()
        val code = failure?.let {
            when {
                it is SecurityException -> "permission_denied"
                it is OutOfMemoryError -> "low_memory"
                it is AudioExport.EncoderUnavailable || it is LinkageError -> "unsupported"
                it is java.io.FileNotFoundException || it is android.content.ActivityNotFoundException -> "unavailable"
                generateSequence(it) { cause -> cause.cause }.take(6).any { cause ->
                    cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOSPC
                } -> "disk_full"
                it is AudioDecoder.NoAudioException || it is android.media.MediaCodec.CodecException -> "media_error"
                it is IOException -> "io_error"
                else -> "unexpected_error"
            }
        }
        record("activity", 18, JSONObject().put("at", now()).put("area", "export").put("event", status)
            .put("phase", phase).put("format", format).put("audio_action", action.name.lowercase())
            .put("audio_source", source).put("error", code))
    }

    @Synchronized
    fun report(): String {
        return saved.getString("pending", null) ?: base("manual_report", 2)
            .put("logical_cpus", Runtime.getRuntime().availableProcessors())
            .put("details", JSONObject().put("conversions", read("conversions")).put("activity", read("activity")))
            .toString(2).also { saved.edit().putString("pending", it).apply() }
    }

    @Synchronized
    fun sent(report: String) {
        if (saved.getString("pending", null) == report) saved.edit().remove("pending").apply()
    }

    fun feedback(message: String): String = base("feedback", 1).put("message", message.trim()).toString()

    private fun base(code: String, schema: Int) = JSONObject().put("schema", schema)
        .put("id", UUID.randomUUID().toString().replace("-", "")).put("version", version)
        .put("at", now()).put("code", code).put("phase", "request")

    private fun record(key: String, limit: Int, event: JSONObject) {
        val recent = read(key)
        val bounded = JSONArray()
        for (index in (recent.length() - limit + 1).coerceAtLeast(0) until recent.length()) {
            recent.optJSONObject(index)?.let { bounded.put(it) }
        }
        bounded.put(event)
        // A dismissed or unsent preview must not hide a later export failure.
        saved.edit().putString(key, bounded.toString()).remove("pending").apply()
    }

    private fun read(key: String) = runCatching { JSONArray(saved.getString(key, "[]")) }.getOrElse { JSONArray() }
    private fun modelKey(language: Language) = recognizer.selected.keyFor(language)
    private fun now() = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString().replace("Z", "+00:00")
}

internal enum class ReportDelivery { COMPLETE, PARTIAL }

internal object MobileSupport {
    private const val REPORT_URL = "https://avanevis-report-intake.ali-tafakori-b-1381.workers.dev/v1/reports"
    fun send(report: String): ReportDelivery = sendWith(report, ::post)

    internal fun sendWith(report: String, submit: (String) -> Int): ReportDelivery {
        when (val status = submit(report)) {
            200, 201 -> return ReportDelivery.COMPLETE
            // The deployed intake rejects unknown fields with an empty HTTP 400.
            // Never retry on a timeout, unverified receipt, rate limit or server error.
            400 -> {
                val subset = compatibilityReport(report) ?: throw IOException("Report rejected")
                if (submit(subset) in listOf(200, 201)) return ReportDelivery.PARTIAL
                throw IOException("Compatibility report rejected")
            }
            else -> throw IOException("Report rejected (HTTP $status)")
        }
    }

    // Schema 2 predates system capture, keyboard and audio export diagnostics.
    // Keep the approved envelope and ID. Never relabel a recording or send a
    // substitute error code. This copy does not change the local preview.
    private fun compatibilityReport(report: String): String? {
        val copy = JSONObject(report)
        if (copy.optInt("schema") != 2 || copy.optString("code") != "manual_report") return null
        val details = copy.optJSONObject("details") ?: return null
        val before = details.toString()
        var retained = 0
        for (key in listOf("conversions", "activity")) {
            val entries = details.optJSONArray(key) ?: continue
            for (index in entries.length() - 1 downTo 0) {
                val entry = entries.optJSONObject(index) ?: return null
                val category = entry.optString(if (key == "conversions") "input" else "area")
                if (category == "keyboard" || category == "system_audio") {
                    entries.remove(index)
                    continue
                }
                when (entry.optString("error")) {
                    "projection_ended", "no_audio_frames", "no_audio_signal", "no_transcript",
                    "timeout", "rate_limit", "invalid_response" -> entry.remove("error")
                }
                if (key == "activity") {
                    entry.remove("audio_source")
                    entry.remove("audio_action")
                    when (entry.optString("format")) {
                        "mp3", "wav", "m4a" -> entry.remove("format")
                    }
                }
                retained++
            }
        }
        return if (retained > 0 && before != details.toString()) copy.toString() else null
    }

    private fun post(report: String): Int {
        val connection = connect(REPORT_URL)
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(report.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status != 200 && status != 201) return status
            val received = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            if (received.optString("id") != JSONObject(report).getString("id")) throw IOException("Unknown report result")
            return status
        } finally {
            connection.disconnect()
        }
    }

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 12_000
        readTimeout = 12_000
        setRequestProperty("User-Agent", "AvaNevis-Android")
    }
}
