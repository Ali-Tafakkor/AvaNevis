package org.avanevis.mobile

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipFile

/** TinyASR accepts these original quantized weights for both batch and streaming decoding.
 * The file has the same size and installed name as Ava. Never reuse Ava's directory or marker. */
internal class RizehPack(private val context: Context) {
    private val base = context.noBackupFilesDir
    private val directory = File(base, "${SpeechModel.RIZEH.key}-$REVISION")
    private val partial = File(base, "${directory.name}.download")
    private val backup = File(base, "${directory.name}.previous")

    fun ready() = File(directory, VERIFIED).isFile &&
        files.all { File(directory, it.name).length() == it.bytes }

    private fun load(path: File, threads: Int): Long {
        try {
            return NativeAva.open(File(path, model.name).absolutePath, File(path, vad.name).absolutePath, threads)
        } catch (failure: Exception) {
            File(path, VERIFIED).delete()
            throw AvaModel.LoadException(failure)
        }
    }

    fun open(threads: Int): Long {
        if (!ready()) throw AvaModel.LoadException(IOException("Shenava Rizeh is not ready"))
        return load(directory, threads)
    }

    fun install(uri: Uri?, cancelled: () -> Boolean, progress: (Int) -> Unit) {
        checkCancelled(cancelled)
        if (!directory.exists() && backup.isDirectory) backup.renameTo(directory)
        if (uri == null && ready()) return
        val staging = Files.createTempDirectory(base.toPath(), "rizeh-install-").toFile()
        var lastProgress = -1
        fun notify(value: Int) {
            if (value > lastProgress) {
                lastProgress = value
                progress(value)
            }
        }
        try {
            if (uri == null) {
                val archive = runCatchingDownload(cancelled, ::notify)
                if (archive != null) {
                    extract(archive, staging, cancelled, ::notify)
                } else {
                    // A blocked or interrupted GitHub mirror must not prevent direct installation.
                    var copied = 0L
                    for (spec in files) {
                        val target = File(staging, spec.name)
                        checkCancelled(cancelled)
                        fetchModelFile("$SOURCE/${spec.upstream}", spec.bytes, target, cancelled) { bytes ->
                            notify(((copied + bytes) * 92 / (model.bytes + vad.bytes)).toInt())
                        }
                        copied += spec.bytes
                    }
                }
            } else {
                val temp = File.createTempFile("rizeh-", ".zip", context.cacheDir)
                try {
                    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("ZIP unavailable")
                    stream.use { source ->
                        copy(source, temp, ZIP_LIMIT, cancelled) { notify((it * 78 / ZIP_LIMIT).toInt()) }
                    }
                    extract(temp, staging, cancelled, ::notify)
                } finally {
                    temp.delete()
                }
            }

            // Always validate both decoded files, including side-loaded archives.
            for (spec in files) {
                checkCancelled(cancelled)
                val file = File(staging, spec.name)
                if (file.length() != spec.bytes || modelChecksum(file) != spec.hash) {
                    throw IOException("Wrong Shenava Rizeh file")
                }
            }
            checkCancelled(cancelled)
            notify(96)
            NativeAva.close(load(staging, InferenceProfile.select(context).threads))
            checkCancelled(cancelled)
            if (!File(staging, VERIFIED).createNewFile()) throw IOException("Could not save model marker")
            if (backup.exists() && !backup.deleteRecursively()) throw IOException("Old model backup is busy")
            if (directory.exists() && !directory.renameTo(backup)) throw IOException("Old model is busy")
            if (!staging.renameTo(directory)) {
                if (backup.exists()) backup.renameTo(directory)
                throw IOException("Could not install Shenava Rizeh")
            }
            backup.deleteRecursively()
            partial.delete()
            notify(100)
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun runCatchingDownload(cancelled: () -> Boolean, progress: (Int) -> Unit): File? {
        checkCancelled(cancelled)
        try {
            if (partial.length() > ZIP_SIZE) partial.delete()
            if (partial.length() < ZIP_SIZE) {
                fetchModelFile(DOWNLOAD, ZIP_SIZE, partial, cancelled) {
                    progress((it * 78 / ZIP_SIZE).toInt())
                }
            }
            checkCancelled(cancelled)
            if (partial.length() == ZIP_SIZE && modelChecksum(partial) == ZIP_HASH) return partial
            if (partial.length() >= ZIP_SIZE) partial.delete()
        } catch (_: IOException) {
            checkCancelled(cancelled)
        }
        return null
    }

    private fun extract(archive: File, path: File, cancelled: () -> Boolean, progress: (Int) -> Unit) {
        ZipFile(archive).use { zip ->
            var completed = 0L
            for (spec in files) {
                val entry = zip.getEntry(spec.name) ?: throw IOException("Missing Shenava Rizeh file")
                if (entry.isDirectory || entry.size != spec.bytes) throw IOException("Bad model size")
                zip.getInputStream(entry).use { source ->
                    copy(source, File(path, spec.name), spec.bytes, cancelled) { bytes ->
                        progress(78 + ((completed + bytes) * 14 / (model.bytes + vad.bytes)).toInt())
                    }
                }
                completed += spec.bytes
            }
        }
    }

    private fun copy(input: java.io.InputStream, destination: File, limit: Long,
                     cancelled: () -> Boolean, progress: (Long) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        destination.outputStream().use { output ->
            var size = 0L
            while (true) {
                checkCancelled(cancelled)
                val read = input.read(buffer)
                if (read < 0) break
                size += read
                if (size > limit) throw IOException("Model file exceeds expected size")
                output.write(buffer, 0, read)
                progress(size)
            }
            output.fd.sync()
        }
    }

    private data class Part(val name: String, val bytes: Long, val hash: String, val upstream: String = name)

    companion object {
        const val REVISION = "ba40e475ebb59484ef5ffbfdd7cb030848525e34"
        const val DOWNLOAD =
            "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Shenava-Rizeh-v1.6-TinyASR.zip"
        const val ZIP_HASH = "ceb783e0ceeb38a750a9d9630e159988886a63c7ca3a24ed18f725da8f2d8ac0"
        const val ZIP_SIZE = 31_996_663L
        private const val ZIP_LIMIT = 40_000_000L
        private const val SOURCE = "https://huggingface.co/Reza2kn/Shenava-Rizeh-v1.6/resolve/$REVISION"
        private const val VERIFIED = ".verified"
        private val model = Part("en-fa.tzf", 34_619_127,
            "df181fd7664592c013d0b8346f41331be16c50ddc7ddea8c38bbc3abe9965fc1", "shenava-rizeh-v1.6.tzf")
        private val vad = Part("silero_vad.onnx", 2_204_103,
            "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31")
        private val files = listOf(model, vad)
    }
}
