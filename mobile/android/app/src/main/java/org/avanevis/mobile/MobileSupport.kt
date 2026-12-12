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
    private val saved = context.getSharedPreferences("technical_events", Context.MODE_PRIVATE)
    private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    @Synchronized
    fun conversion(input: String, language: Language, outcome: JobStatus, elapsed: Long) {
        val status = when (outcome) {
            JobStatus.COMPLETE -> "completed"
            JobStatus.PARTIAL -> "interrupted"
            JobStatus.WAITING -> "cancelled"
            else -> "failed"
        }
        record("conversions", 3, JSONObject().put("at", now()).put("input", input)
            .put("model", modelKey(language)).put("language", language.code).put("status", status)
            .put("device", "cpu").put("mode", "auto").put("elapsed_ms", elapsed))
    }

    @Synchronized
    fun event(area: String, action: String, phase: String, source: String? = null, format: String? = null) {
        record("activity", 18, JSONObject().put("at", now()).put("area", area).put("event", action)
            .put("phase", phase).put("source", source).put("format", format))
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
        for (index in (recent.length() - limit + 1).coerceAtLeast(0) until recent.length()) bounded.put(recent.getJSONObject(index))
        bounded.put(event)
        saved.edit().putString(key, bounded.toString()).apply()
    }

    private fun read(key: String) = JSONArray(saved.getString(key, "[]"))
    private fun modelKey(language: Language) = if (language == Language.ARABIC) "tinyasr-ar" else "tinyasr-en-fa"
    private fun now() = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString().replace("Z", "+00:00")
}

internal object MobileSupport {
    private const val REPORT_URL = "https://avanevis-report-intake.ali-tafakori-b-1381.workers.dev/v1/reports"
    fun send(report: String) {
        val connection = connect(REPORT_URL)
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(report.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in listOf(200, 201)) throw IOException("Report rejected")
            val received = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            if (received.optString("id") != JSONObject(report).getString("id")) throw IOException("Unknown report result")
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
