package org.avanevis.mobile

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

enum class Language(val code: String, val label: String) {
    PERSIAN("fa", "فارسی"),
    ENGLISH("en", "انگلیسی"),
    ARABIC("ar", "عربی"),
}

enum class SpeechModel(val key: String, val label: String) {
    AVA("tinyasr-en-fa", "آوا"),
    RIZEH("shenava-rizeh-v1.6", "شنوا ریزه ۱٫۶");

    fun supports(language: Language) = this == AVA || language != Language.ARABIC

    fun keyFor(language: Language) =
        if (this == AVA && language == Language.ARABIC) "tinyasr-ar" else key

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: AVA
    }
}

internal object NativeAva {
    init { System.loadLibrary("ava_native") }

    external fun open(asrPath: String, vadPath: String, maxThreads: Int): Long
    external fun start(handle: Long, pcm: FloatArray, language: String, beam: Int): Long
    external fun next(file: Long): String?
    external fun progress(file: Long): Float
    external fun closeFile(file: Long)
    external fun openLive(handle: Long, language: String, beam: Int): Long
    external fun pushLive(session: Long, pcm: FloatArray): String
    external fun finishLive(session: Long): String
    external fun closeLive(session: Long)
    external fun close(handle: Long)
}

internal data class InferenceProfile(val threads: Int, val beam: Int) {
    companion object {
        fun select(context: Context): InferenceProfile {
            val activity = context.getSystemService(ActivityManager::class.java)
            val power = context.getSystemService(PowerManager::class.java)
            val memory = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
            val cores = Runtime.getRuntime().availableProcessors()
            val thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else 0
            val warm = Build.VERSION.SDK_INT >= 29 && thermal >= PowerManager.THERMAL_STATUS_MODERATE
            val hot = Build.VERSION.SDK_INT >= 29 && thermal >= PowerManager.THERMAL_STATUS_SEVERE
            val constrained = memory.lowMemory || memory.availMem < 768L * 1024 * 1024 ||
                power.isPowerSaveMode || warm
            return when {
                constrained -> InferenceProfile(if (hot) 1 else cores.coerceIn(1, 2), 2)
                activity.isLowRamDevice || cores <= 4 -> InferenceProfile(cores.coerceIn(1, 3), 3)
                else -> InferenceProfile((cores - 2).coerceIn(1, 4), 4)
            }
        }
    }
}

internal class AvaModel(context: Context) {
    private data class Asset(
        val name: String,
        val bytes: Long,
        val sha256: String,
        val decodedBytes: Long,
        val decodedSha256: String,
    )

    private val directory = File(context.noBackupFilesDir, "ava-$REVISION")
    private val appContext = context.applicationContext
    private val preferences = context.getSharedPreferences("speech-model", Context.MODE_PRIVATE)
    private val rizeh by lazy { RizehPack(context) }

    // Both the app and the IME read this same selection. A missing model must never cause
    // an automatic switch to a different engine or a mislabeled transcript.
    var selected: SpeechModel
        get() = SpeechModel.fromKey(preferences.getString("selected", null))
        set(value) { preferences.edit().putString("selected", value.key).apply() }

    fun ready(language: Language): Boolean = when (selected) {
        SpeechModel.AVA -> marker(language).isFile && assets(language).all(::hasExpectedLength)
        SpeechModel.RIZEH -> SpeechModel.RIZEH.supports(language) && rizeh.ready()
    }

    fun open(language: Language, threads: Int): Long {
        if (selected == SpeechModel.RIZEH) {
            require(SpeechModel.RIZEH.supports(language))
            return rizeh.open(threads)
        }
        val (weights, vad) = assets(language)
        try {
            return NativeAva.open(installed(weights).absolutePath, installed(vad).absolutePath, threads)
        } catch (failure: Exception) {
            marker(language).delete()
            for (asset in listOf(weights, vad)) {
                val file = installed(asset)
                if (!hasExpectedLength(asset) || runCatching { modelChecksum(file) }.getOrNull() != asset.decodedSha256) {
                    file.delete()
                }
            }
            throw LoadException(failure)
        }
    }

    fun install(language: Language, cancelled: () -> Boolean, packageUri: Uri? = null, progress: (Int) -> Unit) {
        if (selected == SpeechModel.RIZEH) {
            require(SpeechModel.RIZEH.supports(language))
            return rizeh.install(packageUri, cancelled, progress)
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create model directory")
        // A cancelled or damaged installation can leave a file with the correct length.
        // Recheck its contents on install, off the UI thread, before reusing shared weights.
        val needed = assets(language).filterNot { asset ->
            checkCancelled(cancelled)
            hasExpectedLength(asset) && modelChecksum(installed(asset)) == asset.decodedSha256
        }
        val total = needed.sumOf { it.bytes }
        val added = mutableListOf<File>()
        var downloaded = 0L
        val local = packageUri?.let { File.createTempFile("ava-model-", ".zip", appContext.cacheDir) }
        try {
            if (packageUri != null && local != null) {
                val input = appContext.contentResolver.openInputStream(packageUri) ?: throw IOException("Model ZIP unavailable")
                input.use { from -> local.outputStream().use { to -> copyLimited(from, to, 48_000_000L, cancelled) } }
                ZipFile(local).use { zip ->
                    for (asset in assets(language)) {
                        val entry = zip.getEntry(asset.name) ?: throw IOException("Missing model file")
                        if (entry.isDirectory || entry.size != asset.bytes) throw IOException("Wrong model ZIP entry size")
                        val candidate = File.createTempFile("ava-weight-", ".gz", directory)
                        try {
                            zip.getInputStream(entry).use { from ->
                                candidate.outputStream().use { to -> copyLimited(from, to, asset.bytes, cancelled) }
                            }
                            if (candidate.length() != asset.bytes || modelChecksum(candidate) != asset.sha256) {
                                throw IOException("Wrong model ZIP entry hash")
                            }
                            if (asset in needed) {
                                unpack(asset, candidate, installed(asset), cancelled)
                                added += installed(asset)
                            }
                        } finally {
                            candidate.delete()
                        }
                        downloaded += asset.bytes
                        progress((90 * downloaded / assets(language).sumOf { it.bytes }).toInt())
                    }
                }
            }
            for (asset in needed) {
                if (packageUri != null) break
                val destination = installed(asset)
                download(asset, destination, cancelled) { bytes ->
                    progress(((downloaded + bytes) * 94 / total).toInt())
                }
                added += destination
                downloaded += asset.bytes
            }
            checkCancelled(cancelled)
            progress(96)
            NativeAva.close(open(language, InferenceProfile.select(appContext).threads))
            checkCancelled(cancelled)
            if (!marker(language).createNewFile() && !marker(language).isFile) throw IOException("Could not mark model ready")
            progress(100)
        } catch (failure: Exception) {
            if (failure !is CancellationException) added.forEach { it.delete() }
            throw failure
        } finally {
            local?.delete()
        }
    }

    private fun download(asset: Asset, destination: File, cancelled: () -> Boolean, received: (Long) -> Unit) {
        val archive = File(directory, "${asset.name}.download")
        checkCancelled(cancelled)
        if (archive.length() > asset.bytes) archive.delete()
        if (archive.length() < asset.bytes) fetchModelFile("$UPSTREAM/models/${asset.name}", asset.bytes, archive, cancelled, received)
        if (archive.length() != asset.bytes) throw IOException("Incomplete model download")
        received(asset.bytes)
        if (modelChecksum(archive) != asset.sha256) {
            archive.delete()
            throw IOException("Invalid model checksum")
        }
        unpack(asset, archive, destination, cancelled)
        archive.delete()
    }

    private fun unpack(asset: Asset, archive: File, destination: File, cancelled: () -> Boolean) {
        val decoded = File(directory, "${destination.name}.install")
        try {
            GZIPInputStream(archive.inputStream().buffered()).use { input ->
                decoded.outputStream().use { output ->
                    copyLimited(input, output, asset.decodedBytes, cancelled)
                    output.fd.sync()
                }
            }
            checkCancelled(cancelled)
            if (decoded.length() != asset.decodedBytes || modelChecksum(decoded) != asset.decodedSha256) {
                throw IOException("Invalid decoded model")
            }
            if (!decoded.renameTo(destination)) throw IOException("Could not save model")
        } finally {
            decoded.delete()
        }
    }

    private fun copyLimited(input: java.io.InputStream, output: java.io.OutputStream, limit: Long, cancelled: () -> Boolean) {
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            checkCancelled(cancelled)
            val read = input.read(buffer)
            if (read < 0) return
            count += read
            if (count > limit) throw IOException("Model file exceeds expected size")
            output.write(buffer, 0, read)
        }
    }

    companion object {
        private const val REVISION = "fd5849b95a9bc7512f0c834158451aae219191fe"
        private const val UPSTREAM = "https://raw.githubusercontent.com/dkaraush/tinyasr/$REVISION"
        private val EN_FA = Asset(
            "en-fa.tzf.gz", 30_111_631, "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411",
            34_619_127, "35464d05b0f542c898a1194fb7d5abcb99f2743760abcf4dc48934e08a0583c8",
        )
        private val ARABIC = Asset(
            "ar.tzf.gz", 31_288_207, "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4",
            47_732_701, "9d7104277ee5cb5e6e2b66ad135ea1eea841ea43b1eb4108227e1ad47bcfaf41",
        )
        private val VAD = Asset(
            "silero_vad.onnx.gz", 1_936_861, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
            2_204_103, "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
        )
    }

    private fun assets(language: Language): List<Asset> = listOf(if (language == Language.ARABIC) ARABIC else EN_FA, VAD)

    private fun installed(asset: Asset) = File(directory, asset.name.removeSuffix(".gz"))

    private fun hasExpectedLength(asset: Asset) = installed(asset).length() == asset.decodedBytes

    private fun marker(language: Language) = File(directory, "${assets(language).first().name}.ready")

    class LoadException(cause: Throwable) : IOException("Could not load speech model", cause)
}

internal fun checkCancelled(cancelled: () -> Boolean) {
    if (cancelled()) throw CancellationException()
}

internal fun fetchModelFile(url: String, bytes: Long, archive: File, cancelled: () -> Boolean, received: (Long) -> Unit) {
    var count = archive.length()
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 12_000
    connection.readTimeout = 12_000
    connection.setRequestProperty("Accept-Encoding", "identity")
    if (count > 0) connection.setRequestProperty("Range", "bytes=$count-")
    try {
        when (val status = connection.responseCode) {
            HttpURLConnection.HTTP_OK -> count = 0
            HttpURLConnection.HTTP_PARTIAL -> {
                val range = connection.getHeaderField("Content-Range")
                if (range != "bytes $count-${bytes - 1}/$bytes") {
                    archive.delete()
                    throw IOException("Unexpected model byte range")
                }
            }
            416 -> {
                if (count > 0) archive.delete()
                throw IOException("Model range unavailable")
            }
            else -> throw IOException("Model response $status")
        }
        val buffer = ByteArray(64 * 1024)
        received(count)
        connection.inputStream.use { input ->
            archive.outputStreamAtEnd(count).use { output ->
                while (true) {
                    checkCancelled(cancelled)
                    val read = input.read(buffer)
                    if (read < 0) break
                    count += read
                    if (count > bytes) throw IOException("Unexpected model size")
                    output.write(buffer, 0, read)
                    received(count)
                }
            }
        }
    } finally {
        connection.disconnect()
    }
}

private fun File.outputStreamAtEnd(position: Long) = java.io.FileOutputStream(this, position > 0).buffered()
internal fun modelChecksum(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().asHex()
}

private fun ByteArray.asHex(): String = joinToString("") { "%02x".format(it) }
