package org.avanevis.mobile

import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ModelDownloadInstrumentedTest {
    private class Response(
        val status: Int,
        body: String = "",
        val range: String? = null,
        val retry: String? = null,
        val input: InputStream = ByteArrayInputStream(body.toByteArray()),
    ) : HttpURLConnection(URL("https://example.invalid/model")) {
        var closed = false
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { closed = true }
        override fun getResponseCode(): Int = if (status == -1) throw SocketTimeoutException() else status
        override fun getInputStream(): InputStream = input
        override fun getHeaderField(name: String): String? = when (name) {
            "Content-Range" -> range
            "Retry-After" -> retry
            else -> null
        }
    }

    private class Fixture(private vararg val responses: Response) {
        val progress = mutableListOf<Long>()
        var attempts = 0
        var waited = 0L
        var cancel = false
        var cancelAt = Long.MAX_VALUE
        val client = ModelDownload(
            open = { responses[attempts++] },
            sleep = {
                assertTrue(responses[attempts - 1].closed)
                waited += it
                if (waited >= cancelAt) cancel = true
            },
        )

        fun fetch(file: File) = client.file("test", 6, file, { cancel }) { progress += it }
    }

    private fun withArchive(test: (File) -> Unit) {
        val file = File.createTempFile("download-test", ".partial", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try { test(file) } finally { file.delete() }
    }

    @Test fun resumesFromBytesActuallyWrittenAfterEarlyEndAndTemporaryOutage() = withArchive { file ->
        val first = Response(200, "abc")
        val outage = Response(503, retry = "3")
        val resumed = Response(206, "def", "bytes 3-5/6")
        val fixture = Fixture(first, outage, resumed)
        fixture.fetch(file)
        assertEquals("abcdef", file.readText())
        assertEquals(listOf(0L, 3L, 6L), fixture.progress)
        assertEquals(4000L, fixture.waited)
        for (request in listOf(first, outage, resumed)) {
            assertTrue(request.closed)
            assertEquals("identity", request.getRequestProperty("Accept-Encoding"))
        }
        assertNull(first.getRequestProperty("Range"))
        assertEquals("bytes=3-", outage.getRequestProperty("Range"))
        assertEquals("bytes=3-", resumed.getRequestProperty("Range"))
    }

    @Test fun continuesAfterSocketTimeoutAndRetainsLastPrefixOnCancellation() = withArchive { file ->
        val interrupted = object : ByteArrayInputStream("ab".toByteArray()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (available() == 0) throw SocketTimeoutException()
                return super.read(buffer, offset, length)
            }
        }
        val resumed = Response(206, "cd", "bytes 2-5/6")
        val fixture = Fixture(Response(200, input = interrupted), resumed)
        fixture.cancelAt = 1100
        assertThrows(CancellationException::class.java) { fixture.fetch(file) }
        assertEquals("abcd", file.readText())
        assertEquals("bytes=2-", resumed.getRequestProperty("Range"))
        val finish = Response(206, "ef", "bytes 4-5/6")
        Fixture(finish).fetch(file)
        assertEquals("bytes=4-", finish.getRequestProperty("Range"))
        assertEquals("abcdef", file.readText())
    }

    @Test fun restartsIfRangeIsUnavailableOrIgnored() = withArchive { file ->
        for (status in listOf(200, 416)) {
            file.writeText("stale")
            val full = Response(200, "abcdef")
            val initial = if (status == 200) full else Response(status)
            val fixture = if (status == 200) Fixture(full) else Fixture(initial, full)
            fixture.fetch(file)
            assertEquals("abcdef", file.readText())
            assertEquals("bytes=5-", initial.getRequestProperty("Range"))
            if (status == 416) assertNull(full.getRequestProperty("Range"))
            assertTrue(initial.closed && full.closed)
        }
    }

    @Test fun refusesMismatchedRangeAndOversizeData() = withArchive { file ->
        file.writeText("abc")
        val wrong = Response(206, "abc", "bytes 0-2/6")
        assertThrows(IOException::class.java) { Fixture(wrong).fetch(file) }
        assertFalse(file.exists())
        val oversized = Response(200, "abcdefg")
        assertThrows(IOException::class.java) { Fixture(oversized).fetch(file) }
        assertTrue(file.length() < 6)
        assertTrue(wrong.closed && oversized.closed)
    }

    @Test fun doesNotRepeatForbiddenRateLimitedOrDeferredRequests() = withArchive { file ->
        for (response in listOf(Response(403), Response(404), Response(429), Response(503, retry = "30"),
            Response(503, retry = "Wed, 21 Oct 2037 07:28:00 GMT"), Response(503, retry = "invalid"))) {
            val fixture = Fixture(response)
            assertThrows(IOException::class.java) { fixture.fetch(file) }
            assertTrue(response.closed)
            assertEquals(0L, fixture.waited)
            assertEquals(1, fixture.attempts)
        }
    }

    @Test fun limitsAttemptsAndAllowsCancellationDuringBackoff() = withArchive { file ->
        val failing = Fixture(Response(-1), Response(502), Response(503))
        assertThrows(IOException::class.java) { failing.fetch(file) }
        assertEquals(3, failing.attempts)
        assertEquals(3000L, failing.waited)
        val stopped = Fixture(Response(503))
        stopped.cancelAt = 100
        assertThrows(CancellationException::class.java) { stopped.fetch(file) }
        assertEquals(1, stopped.attempts)
        assertEquals(100L, stopped.waited)
        val never = Fixture()
        never.cancel = true
        assertThrows(CancellationException::class.java) { never.fetch(file) }
        assertEquals(0, never.attempts)
    }

    @Test fun retriesSpeakerConnectionWithoutReplayingExtraction() {
        val fixture = Fixture(Response(504), Response(200, "zip"))
        var calls = 0
        fixture.client.stream("test", { false }) {
            calls++
            assertEquals("zip", it.reader().readText())
        }
        assertEquals(2, fixture.attempts)
        assertEquals(1, calls)
        val interrupted = Fixture(Response(200, "broken"))
        assertThrows(EOFException::class.java) {
            interrupted.client.stream("test", { false }) { throw EOFException() }
        }
        assertEquals(1, interrupted.attempts)
    }
}
