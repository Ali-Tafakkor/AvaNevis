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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture

/** Lock-screen handoff is independent of the optional archive. Private editors have no session. */
internal class KeyboardSession(
    val file: File,
    title: String,
    val owner: String,
    val created: Long,
    val allowLocked: Boolean,
    val archive: Boolean = true,
) {
    @Volatile var title = title
        private set
    @Volatile var archiveFailed = false
    val archiveFinished = CompletableFuture<Unit>()
    val began = SystemClock.elapsedRealtime()
    @Volatile var foreground = false
    @Volatile var detached = false
    @Volatile var stoppedBySilence = false
    @Volatile var savedFrames = 0L
    // Installed before starting the microphone. The disk writer reports a usable
    // header separately from recognition, including a flush at every pause.
    @Volatile var onAudioReady: ((paused: Boolean) -> Unit)? = null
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

    // PackageManager IPC, date formatting, and storage preparation stay off the mic and IME threads.
    fun prepareArchive(context: Context) {
        check(archive)
        val name = runCatching {
            val manager = context.packageManager
            @Suppress("DEPRECATION")
            manager.getApplicationLabel(manager.getApplicationInfo(owner, 0)).toString()
        }.getOrNull()?.ifBlank { null } ?: owner.ifBlank { tr("کیبورد") }
        val label = name.replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|\\u202A-\\u202E\\u2066-\\u2069]"), " ")
            .trim().take(64)
        val date = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date(created))
        title = "$label $date"
        val folder = requireNotNull(file.parentFile)
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw java.io.IOException("No storage")
    }

    companion object {
        fun create(context: Context, owner: String, locked: Boolean, archive: Boolean = true): KeyboardSession {
            val file = File(context.noBackupFilesDir, "media/${java.util.UUID.randomUUID()}.wav")
            return KeyboardSession(file, owner, owner, System.currentTimeMillis(), locked, archive)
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

/**
 * PCM blocks are immutable once dispatched, so inference and archiving can share them.
 * The mic never waits for disk. Reserve a slot for close, and fail only the archive if
 * storage falls more than two minutes behind. Even then the recognizer keeps running.
 */
internal class KeyboardPcmWriter(private val context: Context, private val entry: KeyboardSession) {
    private val blocks = ArrayBlockingQueue<ShortArray>(751)
    private val checkpoint = ShortArray(0)
    private val end = ShortArray(0)
    private var started = false
    @Volatile private var cancelled = false

    fun append(pcm: ShortArray) {
        if (entry.archiveFailed) return
        if (!started) {
            started = true
            Thread({ write() }, "ime-audio-archive").start()
        }
        if (blocks.remainingCapacity() > 1) blocks.add(pcm)
        else entry.archiveFailed = true
    }

    fun pause() {
        if (started && blocks.remainingCapacity() > 1) blocks.add(checkpoint)
    }

    fun finish(discard: Boolean) {
        cancelled = discard
        if (!started) entry.archiveFinished.complete(Unit)
        else blocks.offer(end)
    }

    private fun write() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            entry.prepareArchive(context)
            KeyboardWav(entry).use { wav ->
                while (!cancelled) {
                    val block = blocks.take()
                    if (block === end) break
                    if (block === checkpoint) {
                        wav.checkpoint()
                        entry.onAudioReady?.invoke(true)
                    } else {
                        val first = entry.savedFrames == 0L
                        wav.append(block, 0, block.size)
                        if (first) entry.onAudioReady?.invoke(false)
                    }
                }
            }
        } catch (_: Exception) {
            entry.archiveFailed = true
        } finally {
            blocks.clear()
            if (entry.savedFrames == 0L) entry.file.delete()
            entry.archiveFinished.complete(Unit)
        }
    }
}

/** A pause or process death leaves a usable WAV. */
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
