package org.avanevis.mobile

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUpdateCheckInstrumentedTest {
    @Test
    fun keepsTheValidatorOnAnUnchangedReleaseList() {
        val unchanged = Response(304)
        val cached = AndroidReleases.check("0.5.1", "last-etag", unchanged)
        assertTrue(cached.unchanged)
        assertEquals("last-etag", unchanged.getRequestProperty("If-None-Match"))
        assertTrue(unchanged.disconnected)
    }

    @Test
    fun parsesFreshReleaseLists() {
        val fresh = AndroidReleases.check("0.5.1", null, Response(200, mapOf("ETag" to "new-etag"), "[]"))
        assertFalse(fresh.unchanged)
        assertNull(fresh.release)
        assertEquals("new-etag", fresh.etag)
    }

    @Test
    fun distinguishesTransientFailuresFromServerCooldown() {
        val timeout = failure(Response(200, timeout = true))
        assertEquals("timeout", timeout.code)
        assertTrue(timeout.retryable)

        val unavailable = failure(Response(503))
        assertEquals("http_status", unavailable.code)
        assertEquals(503, unavailable.httpStatus)
        assertTrue(unavailable.retryable)

        val retryAfter = failure(Response(503, mapOf("Retry-After" to "120")))
        assertFalse(retryAfter.retryable)
        assertTrue(requireNotNull(retryAfter.retryAtMillis) > System.currentTimeMillis() + 100_000L)

        val reset = System.currentTimeMillis() / 1000 + 300
        val limit = failure(Response(403, mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to reset.toString())))
        assertEquals("rate_limit", limit.code)
        assertEquals(reset * 1000L, limit.retryAtMillis)
        assertFalse(limit.retryable)

        val secondaryLimit = failure(Response(429))
        assertEquals("rate_limit", secondaryLimit.code)
        assertTrue(requireNotNull(secondaryLimit.retryAtMillis) > System.currentTimeMillis())
        assertFalse(secondaryLimit.retryable)
    }

    @Test
    fun doesNotRetryAnInvalidReleaseList() {
        for (body in listOf("", "<html>", "[null, {}, 14]", "[{\"tag_name\":false}]", "[{", "[] trailing")) {
            val invalid = failure(Response(200, body = body))
            assertEquals("invalid_response", invalid.code)
            assertFalse(invalid.retryable)
        }
        val mixed = Response(200, body = "[null, {\"tag_name\":\"v2.0.0\"}]")
        assertNull(AndroidReleases.check("1.0.1", null, mixed).release)
        assertTrue(mixed.disconnected)
    }

    @Test
    fun largeResponseIsBoundedEvenIfThereIsNoContentLength() {
        val spaces = object : InputStream() {
            var read = 0
            override fun read(): Int { read++; return 32 }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (read > 5 * 1024 * 1024) return -1
                buffer.fill(32, offset, offset + length)
                read += length
                return length
            }
        }
        assertEquals("invalid_response", failure(Response(200, stream = spaces)).code)
        assertTrue(spaces.read in 4 * 1024 * 1024..5 * 1024 * 1024)
    }

    @Test
    fun streamsTheAndroidAssetAmongOtherPlatformsAndNestedFields() {
        val name = "AvaNevis-2.0.0-Android-arm64.apk"
        val url = "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/android-v2.0.0/$name"
        val hash = "f".repeat(64)
        val data = """[{"tag_name":"v2.1.0","assets":[null,{"name":"setup.exe"}]},
            {"assets":[{},{"name":"$name","browser_download_url":"$url","size":23456,"digest":"sha256:$hash",
            "uploader":{"id":17},"state":"uploaded"}],"draft":false,"prerelease":false,
            "body":"${"متن".repeat(1200)}","tag_name":"android-v2.0.0"}]"""
        val result = AndroidReleases.check("1.0.1", null, Response(200, body = data))
        assertEquals(AndroidRelease("2.0.0", url, 23456, hash), result.release)
        val preview = data.replace("\"prerelease\":false", "\"prerelease\":true")
        assertNull(AndroidReleases.check("1.0.1", null, Response(200, body = preview)).release)
    }

    private fun failure(response: Response): UpdateCheckFailure =
        assertThrows(UpdateCheckFailure::class.java) { AndroidReleases.check("0.5.1", null, response) }
            .also { assertTrue(response.disconnected) }

    private class Response(
        private val status: Int,
        private val headers: Map<String, String> = emptyMap(),
        private val body: String = "",
        private val timeout: Boolean = false,
        private val stream: InputStream? = null,
    ) : HttpURLConnection(URL("https://example.invalid")) {
        var disconnected = false
            private set

        override fun getResponseCode(): Int {
            if (timeout) throw SocketTimeoutException()
            return status
        }

        override fun getHeaderField(name: String): String? = headers[name]
        override fun getInputStream() = stream ?: ByteArrayInputStream(body.toByteArray())
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
    }
}
