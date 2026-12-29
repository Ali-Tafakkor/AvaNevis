package org.avanevis.mobile

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

internal class SpeakerModels(private val context: Context) {
    private val destination = File(context.noBackupFilesDir, "speaker-models-v1")

    fun ready() = File(destination, ".verified").isFile &&
        files.all { (name, spec) -> File(destination, name).length() == spec.bytes }

    fun model() = File(destination, MODEL)
    fun embedding() = File(destination, EMBEDDING)

    fun install(uri: Uri?, cancelled: () -> Boolean, progress: (Int) -> Unit) {
        if (ready()) return
        context.noBackupFilesDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("speaker-install-") }
            ?.forEach { it.deleteRecursively() }
        val staging = java.nio.file.Files.createTempDirectory(context.noBackupFilesDir.toPath(), "speaker-install-").toFile()
        try {
            if (uri != null) {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    extract(ZipInputStream(input.buffered()), staging, cancelled, progress)
                }
            } else {
                val connection = URL(DOWNLOAD).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 20_000
                    connection.readTimeout = 20_000
                    if (connection.responseCode != 200) throw IOException("Model download failed")
                    connection.inputStream.use { input -> extract(ZipInputStream(input.buffered()), staging, cancelled, progress) }
                } finally {
                    connection.disconnect()
                }
            }
            checkCancelled(cancelled)
            speakerSession(File(staging, MODEL), 1).use { check("attention_mask" in it.inputNames) }
            checkCancelled(cancelled)
            speakerSession(File(staging, EMBEDDING), 1).use { check(it.inputNames == setOf("x")) }
            checkCancelled(cancelled)
            File(staging, ".verified").writeText("1")
            if (!ready()) {
                if (destination.exists() && !destination.deleteRecursively()) throw IOException("Model directory unavailable")
                if (!staging.renameTo(destination)) throw IOException("Installing model failed")
            }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun extract(zip: ZipInputStream, staging: File, cancelled: () -> Boolean, progress: (Int) -> Unit) {
        val expectedBytes = files.values.sumOf { it.bytes }
        val installed = mutableSetOf<String>()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        var lastPercent = -1
        var skippedBytes = 0L
        zip.use {
            while (installed.size < files.size) {
                checkCancelled(cancelled)
                val entry = zip.nextEntry ?: break
                val spec = files[entry.name]
                if (spec == null) {
                    while (true) {
                        checkCancelled(cancelled)
                        val read = zip.read(buffer)
                        if (read < 0) break
                        skippedBytes += read
                        if (skippedBytes > 2 * 1024 * 1024) throw IOException("Unexpected ZIP contents")
                    }
                    continue
                }
                check(!entry.isDirectory && installed.add(entry.name))
                val destination = File(staging, entry.name)
                destination.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                destination.outputStream().buffered().use { out ->
                    while (true) {
                        checkCancelled(cancelled)
                        val read = zip.read(buffer)
                        if (read < 0) break
                        size += read
                        if (size > spec.bytes) throw IOException("Unexpected model size")
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                        total += read
                        val percent = (total * 99 / expectedBytes).toInt()
                        if (percent != lastPercent) {
                            lastPercent = percent
                            progress(percent)
                        }
                    }
                }
                check(size == spec.bytes && digest.digest().joinToString("") { "%02x".format(it) } == spec.hash)
            }
        }
        check(installed == files.keys)
    }

    private data class FileSpec(val bytes: Long, val hash: String)

    companion object {
        private const val MODEL = "nemo/onnx/model_quantized.onnx"
        private const val EMBEDDING = "embedding.onnx"
        private const val DOWNLOAD =
            "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/AvaNevis-Diarization-Windows.zip"
        private val files = mapOf(
            MODEL to FileSpec(364375, "fff7d18c7439c9fdc1c6c4dfec924cb42d3344264ca879780dfaf7ee886e6c1e"),
            "${MODEL}_data" to FileSpec(120479872, "002d7483e1c865c35c82220fdb378f185ff213c6d35922b38ae421c8ec72c338"),
            EMBEDDING to FileSpec(26485264, "c4947caf150b8502fdd75bbe4089b971ab1ec42e90ee3ba547faca2cde44d9ee"),
        )
    }
}

internal fun speakerSession(path: File, threads: Int): OrtSession = OrtSession.SessionOptions().use { options ->
    options.setIntraOpNumThreads(threads.coerceIn(1, 4))
    options.setInterOpNumThreads(1)
    // The first window has no speaker cache. The later, larger windows
    // otherwise keep the earlier arena allocations alive for the entire file.
    options.setCPUArenaAllocator(false)
    options.addConfigEntry("session.intra_op.allow_spinning", "0")
    OrtEnvironment.getEnvironment().createSession(path.absolutePath, options)
}
