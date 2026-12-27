package org.avanevis.mobile

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date
import java.util.Locale

/** Only a user-started, non-private dictation can have a recording and background ownership. */
internal class KeyboardSession(
    val file: File,
    val title: String,
    val owner: String,
    val created: Long,
    val allowLocked: Boolean,
) {
    val began = SystemClock.elapsedRealtime()
    @Volatile var foreground = false
    @Volatile var detached = false
    @Volatile var stoppedBySilence = false
    @Volatile var savedFrames = 0L
    var lastCheckpoint = 0L
    var text = ""
    var displayed = ""
    var leftEarly = false
    private val quiet = DictationSilence()

    fun wantsBackground(context: Context): Boolean = allowLocked && foreground &&
        (!context.getSystemService(PowerManager::class.java).isInteractive ||
            context.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked)

    fun silent(buffer: ShortArray, start: Int, count: Int): Boolean {
        if (!detached) return false
        if (!quiet.append(buffer, start, count)) return false
        stoppedBySilence = true
        return true
    }

    companion object {
        fun create(context: Context, owner: String, locked: Boolean): KeyboardSession {
            val now = System.currentTimeMillis()
            val name = runCatching {
                val manager = context.packageManager
                @Suppress("DEPRECATION")
                manager.getApplicationLabel(manager.getApplicationInfo(owner, 0)).toString()
            }.getOrNull()?.ifBlank { null } ?: owner.ifBlank { "کیبورد" }
            val label = name.replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|\\u202A-\\u202E\\u2066-\\u2069]"), " ")
                .trim().take(64)
            val date = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date(now))
            val folder = File(context.noBackupFilesDir, "media")
            if (!folder.isDirectory && !folder.mkdirs()) throw java.io.IOException("No storage")
            val file = File(folder, "${java.util.UUID.randomUUID()}.wav")
            return KeyboardSession(file, "$label $date", owner, now, locked)
        }
    }
}

/** Twenty-millisecond PCM energy windows, independent of recognizer callback rate and read size. */
internal class DictationSilence {
    private var sum = 0L
    private var size = 0
    private var quietFrames = 0
    private val window = AudioDecoder.SAMPLE_RATE / 50
    // A continuous, unmodulated tone (e.g. a fan or a held line) must not
    // keep the microphone open indefinitely. Restart on changes in energy.
    private var reference = 0L
    private var steadyFrames = 0
    fun append(pcm: ShortArray, offset: Int, count: Int): Boolean {
        for (i in offset until offset + count) {
            val sample = pcm[i].toLong()
            sum += sample * sample
            if (++size != window) continue
            quietFrames = if (sum < 210L * 210 * size) quietFrames + size else 0
            if (reference == 0L || sum < reference * 75 / 100 || sum > reference * 125 / 100) {
                reference = sum
                steadyFrames = 0
            }
            steadyFrames += size
            sum = 0L
            size = 0
            if (maxOf(quietFrames, steadyFrames) >= AudioDecoder.SAMPLE_RATE * 10) return true
        }
        return false
    }
}

/** Write from the audio thread, before inference. A pause or process death leaves a usable WAV. */
internal class KeyboardWav(private val entry: KeyboardSession) : java.io.Closeable {
    private val bytes = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
    private val data = RandomAccessFile(entry.file, "rw")
    private var frames = 0L
    private var published = 0L
    init {
        try { LiveWav.begin(data) } catch (e: Exception) { data.close(); throw e }
    }
    fun append(samples: ShortArray, offset: Int, count: Int) {
        bytes.clear()
        for (i in offset until offset + count) bytes.putShort(samples[i])
        data.write(bytes.array(), 0, count * 2)
        frames += count
        if (published == 0L || frames - published >= AudioDecoder.SAMPLE_RATE) checkpoint()
    }
    fun checkpoint() {
        if (published == frames) return
        LiveWav.finish(data, frames)
        data.seek(44L + frames * 2)
        published = frames
        entry.savedFrames = frames
    }
    override fun close() {
        try { checkpoint() } finally { data.close() }
    }
}
