package org.avanevis.mobile

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MobileSupportInstrumentedTest {
    private val at = "2026-01-01T00:00:00+00:00"
    private val preview = """
        {"schema":2,"code":"manual_report","version":"0.0.0","logical_cpus":4,
        "id":"0123456789abcdef0123456789abcdef","at":"$at","phase":"request",
        "details":{"conversions":[
          {"at":"$at","input":"system_audio","model":"tinyasr-en-fa","status":"failed","error":"no_audio_frames"},
          {"at":"$at","input":"keyboard","model":"shenava-rizeh-v1.6","status":"completed"},
          {"at":"$at","input":"file","model":"shenava-rizeh-v1.6","status":"completed"}
        ],"activity":[
          {"at":"$at","area":"update","phase":"update","event":"failed","error":"rate_limit","http_status":429},
          {"at":"$at","area":"system_audio","event":"rejected","phase":"permission"},
          {"at":"$at","area":"export","phase":"request","event":"failed","format":"mp3",
           "error":"media_error","audio_action":"share","audio_source":"keyboard"},
          {"at":"$at","area":"export","phase":"request","event":"completed","format":"docx"}
        ]}}
    """.trimIndent()

    @Test
    fun fullReportAndFeedbackGoUnchangedOnce() {
        val message = "پیشنهاد آزمایشی 🎤"
        val feedback = MobileDiagnostics(InstrumentationRegistry.getInstrumentation().targetContext).feedback(message)
        val parsed = JSONObject(feedback)
        assertEquals(1, parsed.getInt("schema"))
        assertEquals(message, parsed.getString("message"))
        assertFalse(parsed.has("details"))
        for (body in listOf(preview, feedback)) {
            val requests = mutableListOf<String>()
            val delivery = MobileSupport.sendWith(body) { requests.add(it); 201 }
            assertEquals(ReportDelivery.COMPLETE, delivery)
            assertEquals(listOf(body), requests)
        }
        checkRejected(feedback, 400, 1)
    }

    @Test
    fun schemaRejectionRetainsOriginalIdAndOnlyExistingValues() {
        val requests = mutableListOf<String>()
        val delivery = MobileSupport.sendWith(preview) {
            requests.add(it)
            if (requests.size == 1) 400 else 201
        }
        assertEquals(ReportDelivery.PARTIAL, delivery)
        assertEquals(2, requests.size)
        assertEquals(preview, requests.first())
        val original = JSONObject(preview)
        val reduced = JSONObject(requests.last())
        val before = original.getJSONObject("details")
        val after = reduced.getJSONObject("details")
        original.remove("details")
        reduced.remove("details")
        assertEquals(original.toString(), reduced.toString())
        assertEquals(1, after.getJSONArray("conversions").length())
        assertEquals(before.getJSONArray("conversions").getJSONObject(2).toString(),
            after.getJSONArray("conversions").getJSONObject(0).toString())
        val events = after.getJSONArray("activity")
        assertEquals(3, events.length())
        assertFalse(events.getJSONObject(0).has("error"))
        assertEquals(429, events.getJSONObject(0).getInt("http_status"))
        assertEquals("media_error", events.getJSONObject(1).getString("error"))
        for (key in listOf("format", "audio_source", "audio_action")) assertFalse(events.getJSONObject(1).has(key))
        assertEquals("docx", events.getJSONObject(2).getString("format"))
    }

    @Test
    fun noBlindRetryAndNoEmptyReplacement() {
        for (status in listOf(302, 401, 413, 429, 500, 503)) checkRejected(preview, status, 1)
        checkRejected(preview, 400, 2)
        val only = JSONObject(preview)
        val details = only.getJSONObject("details")
        details.remove("activity")
        val conversions = details.getJSONArray("conversions")
        conversions.remove(2)
        checkRejected(only.toString(), 400, 1)
        conversions.remove(1)
        conversions.remove(0)
        checkRejected(only.toString(), 400, 1)
        var calls = 0
        val error = runCatching { MobileSupport.sendWith(preview) { calls++; throw IOException() } }
        assertTrue(error.exceptionOrNull() is IOException)
        assertEquals(1, calls)
    }

    private fun checkRejected(body: String, status: Int, expectedCalls: Int) {
        var calls = 0
        val outcome = runCatching { MobileSupport.sendWith(body) { calls++; status } }
        assertTrue(outcome.exceptionOrNull() is IOException)
        assertEquals(expectedCalls, calls)
    }
}
