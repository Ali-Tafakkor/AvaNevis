package org.avanevis.mobile

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL

/** GET only. The installer remains responsible for hashing and loading the result. */
internal class ModelDownload(
    private val open: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    fun file(url: String, bytes: Long, archive: File, cancelled: () -> Boolean, received: (Long) -> Unit) {
        require(bytes > 0)
        checkCancelled(cancelled)
        if (archive.length() > bytes && !archive.delete()) throw IOException("Cannot reset model file")
        if (archive.length() == bytes) return
        var reported = -1L
        request(url, 12_000, cancelled, archive, bytes) { input, offset ->
            var count = offset
            fun progress() {
                if (count > reported) {
                    reported = count
                    received(count)
                }
            }
            val buffer = ByteArray(64 * 1024)
            java.io.FileOutputStream(archive, offset > 0).buffered().use { output ->
                progress()
                while (true) {
                    checkCancelled(cancelled)
                    val read = input.read(buffer)
                    if (read < 0) break
                    count += read
                    if (count > bytes) throw IOException("Unexpected model size")
                    output.write(buffer, 0, read)
                    progress()
                }
            }
            if (count != bytes) throw EOFException("Incomplete model download")
        }
    }

    // Speaker weights are extracted directly. Do not replay an extractor after it has started.
    fun stream(url: String, cancelled: () -> Boolean, extract: (InputStream) -> Unit) {
        request(url, 20_000, cancelled, null, 0) { input, _ -> extract(input) }
    }

    private class Retry(message: String, val waitMillis: Long = 0) : IOException(message)

    private fun request(url: String, timeout: Int, cancelled: () -> Boolean, archive: File?, bytes: Long,
                        consume: (InputStream, Long) -> Unit) {
        var retries = 0
        while (true) {
            checkCancelled(cancelled)
            val offset = archive?.length() ?: 0L
            val connection = open(url)
            var reading = false
            val delay = try {
                connection.connectTimeout = timeout
                connection.readTimeout = timeout
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                val start = when (val status = connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> 0L // A server can ignore Range and send the whole file.
                    HttpURLConnection.HTTP_PARTIAL -> {
                        if (archive == null || connection.getHeaderField("Content-Range") != "bytes $offset-${bytes - 1}/$bytes") {
                            archive?.delete()
                            throw IOException("Unexpected model byte range")
                        }
                        offset
                    }
                    416 -> {
                        if (offset > 0 && archive?.delete() == true) throw Retry("Restarting model download")
                        throw IOException("Model range unavailable")
                    }
                    408, 500, 502, 503, 504 -> {
                        val hint = connection.getHeaderField("Retry-After")?.trim()
                        val seconds = hint?.toLongOrNull()?.takeIf { it in 0..5 }
                        // Longer, dated or unrecognized server delays require a later manual attempt.
                        if (hint != null && seconds == null) throw IOException("Model response $status")
                        throw Retry("Model response $status", (seconds ?: 0L) * 1000)
                    }
                    else -> throw IOException("Model response $status")
                }
                checkCancelled(cancelled)
                connection.inputStream.use {
                    reading = true
                    consume(it, start)
                }
                checkCancelled(cancelled)
                return
            } catch (failure: IOException) {
                checkCancelled(cancelled)
                val transient = failure is Retry || failure is SocketTimeoutException ||
                    failure is SocketException || failure is EOFException
                if (!transient || retries >= 2 || (reading && archive == null)) throw failure
                if (reading && archive?.length() == bytes) return
                maxOf((failure as? Retry)?.waitMillis ?: 0L, 1000L shl retries)
            } finally {
                connection.disconnect()
            }
            retries++
            // A cancellation during backoff must not open another connection.
            var remaining = delay
            while (remaining > 0) {
                checkCancelled(cancelled)
                val interval = minOf(remaining, 100L)
                sleep(interval)
                remaining -= interval
            }
        }
    }
}

internal fun fetchModelFile(url: String, bytes: Long, archive: File, cancelled: () -> Boolean, received: (Long) -> Unit) =
    ModelDownload().file(url, bytes, archive, cancelled, received)
