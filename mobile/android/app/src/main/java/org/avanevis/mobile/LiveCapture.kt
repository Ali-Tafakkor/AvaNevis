package org.avanevis.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class LiveWords {
    private val committed = StringBuilder()
    private var preview = ""
    private var lastVisible = ""

    fun accept(json: String) {
        val events = JSONArray(json)
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            when (event.getString("type")) {
                "replace" -> {
                    committed.setLength(0)
                    appendWords(committed, event.optJSONArray("words"))
                    preview = ""
                }
                "commit" -> {
                    appendWords(committed, event.optJSONArray("words"))
                    preview = ""
                }
                "partial" -> preview = buildString {
                    appendWords(this, event.optJSONArray("open"))
                    appendWords(this, event.optJSONArray("tail"))
                }
            }
        }
        text().takeIf(String::isNotBlank)?.let { lastVisible = it }
    }

    fun text(): String = listOf(committed.toString(), preview).filter(String::isNotEmpty).joinToString(" ")

    fun finalText(): String = text().ifBlank { lastVisible }

    companion object {
        fun appendWords(output: StringBuilder, words: JSONArray?) {
            if (words == null) return
            for (index in 0 until words.length()) {
                val word = words.getJSONObject(index)
                val text = word.optString("text").trim()
                if (text.isEmpty()) continue
                if (output.isNotEmpty() && !word.optBoolean("join") && text.first() !in ".,!?:;؟،؛…»٪") output.append(' ')
                output.append(text)
            }
        }
    }
}

/**
 * Confined to the same single recognition thread as every use of a native model.
 * The cache only owns idle weights. Every dictation opens and closes its own native
 * session (decoder, VAD state and speech), even when it borrows the same weights.
 */
internal class KeyboardModelCache(
    private val worker: ScheduledExecutorService,
    private val idleMillis: Long = 20_000,
    private val dispose: (Long) -> Unit = { NativeAva.close(it) },
) {
    private class Idle(val key: String, val threads: Int, val handle: Long)
    private var idle: Idle? = null
    private var expiry: ScheduledFuture<*>? = null

    fun take(key: String, threads: Int): Long? {
        val current = idle ?: return null
        expiry?.cancel(false)
        expiry = null
        idle = null
        if (current.key == key && current.threads == threads) return current.handle
        dispose(current.handle)
        return null
    }

    fun release(key: String, threads: Int, handle: Long) {
        check(idle == null)
        val entry = Idle(key, threads, handle)
        idle = entry
        expiry = worker.schedule({ if (idle === entry) clear() }, idleMillis, TimeUnit.MILLISECONDS)
    }

    fun clear() {
        val previous = idle ?: return
        expiry?.cancel(false)
        expiry = null
        idle = null
        dispose(previous.handle)
    }
}

internal class LiveCapture(val id: String, private val file: File?, private val inputFactory: () -> LiveInput = ::microphone) {
    enum class Action { RECORD, PAUSE, SAVE, CANCEL }

    @Volatile var action = Action.RECORD
    internal var keyboard: KeyboardSession? = null
    // Only the IME renders these counters. No audio is retained by the indicator.
    @Volatile var samplesRead = 0L
        private set
    @Volatile var peak = 0
        private set
    data class Result(val text: String, val samples: Long, val interrupted: Boolean,
        val error: String? = null, val failurePhase: String? = null)

    private var inputQueue: DictationQueue? = null

    // Called only after the store has granted exclusive use of the mic. Reserve the audio
    // path immediately, independently of the recognition executor, model and archive.
    internal fun beginDictation(context: Context) {
        check(file == null && inputQueue == null)
        inputQueue = DictationQueue(context.applicationContext).also { it.start() }
    }

    /** Two minutes of bounded headroom (750 × 160 ms, 3.7 MiB) for a cold or slow model.
     * The final slot is reserved for the last, possibly incomplete packet. */
    private inner class DictationQueue(context: Context) {
        private val blocks = ArrayBlockingQueue<ShortArray>(751)
        private val writer = keyboard?.takeIf { it.archive }?.let { KeyboardPcmWriter(context, it) }
        @Volatile private var closed = false
        @Volatile private var done = false
        @Volatile var failure: Exception? = null
            private set
        private val worker = Thread({ record() }, "ime-microphone")

        fun start() = worker.start()

        fun next(): ShortArray? {
            while (action != Action.CANCEL) {
                if (done) return blocks.poll()
                blocks.poll(40, TimeUnit.MILLISECONDS)?.let { return it }
            }
            throw CancellationException()
        }

        fun close() {
            closed = true
            try {
                worker.join()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            blocks.clear()
        }

        private fun record() {
            val rate = AudioDecoder.SAMPLE_RATE
            val size = rate * 160 / 1000
            var pcm = ShortArray(size)
            var buffered = 0
            fun publish() {
                if (buffered == 0) return
                val complete = if (buffered == size) pcm else pcm.copyOf(buffered)
                buffered = 0
                writer?.append(complete)
                blocks.add(complete)
                if (blocks.remainingCapacity() == 0) throw IOException("Dictation buffer full")
                pcm = ShortArray(size)
            }
            try {
                if (closed || action == Action.CANCEL || action == Action.SAVE) return
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
                inputFactory().use { source ->
                    var recording = false
                    var lastData = SystemClock.elapsedRealtime()
                    var draining = 0
                    try {
                        while (!closed) {
                            val command = action
                            if (command == Action.CANCEL) break
                            if (!recording && command == Action.PAUSE) {
                                SystemClock.sleep(20)
                                continue
                            }
                            if (!recording) {
                                if (command == Action.SAVE) break
                                source.start()
                                lastData = SystemClock.elapsedRealtime()
                                recording = true
                            }
                            // READ_NON_BLOCKING. A final read can fill a nearly complete block and
                            // leave several more packets in the hardware buffer. Drain up to its
                            // capacity, without waiting for any new speech, before releasing it.
                            val read = source.read(pcm, buffered)
                            if (read < 0) throw IOException("Audio input ended")
                            if (read == 0 && keyboard?.detached == true &&
                                SystemClock.elapsedRealtime() - lastData >= 10_000) {
                                if (action == Action.RECORD) action = Action.SAVE
                                break
                            }
                            if (read > 0) {
                                lastData = SystemClock.elapsedRealtime()
                                if (keyboard?.silent(pcm, buffered, read) == true && action == Action.RECORD)
                                    action = Action.SAVE
                                var maximum = 0
                                for (i in buffered until buffered + read) {
                                    maximum = maxOf(maximum, kotlin.math.abs(pcm[i].toInt()))
                                }
                                peak = maxOf(maximum, peak * 4 / 5)
                                samplesRead += read
                                buffered += read
                            }
                            if (closed || action == Action.CANCEL) break
                            if (buffered == size) publish()
                            if (command == Action.SAVE || command == Action.PAUSE) {
                                draining += read
                                if (read > 0 && draining < rate * 2) continue
                                publish()
                                if (command == Action.SAVE) break
                                source.stop()
                                recording = false
                                writer?.pause()
                            }
                            draining = 0
                            if (samplesRead >= rate * 7200L && action == Action.RECORD) action = Action.SAVE
                            if (read == 0) SystemClock.sleep(12)
                        }
                    } finally {
                        if (recording) source.stop()
                    }
                }
            } catch (error: Exception) {
                failure = error
            } finally {
                if (action == Action.CANCEL) blocks.clear()
                else if (buffered > 0) {
                    val tail = pcm.copyOf(buffered)
                    writer?.append(tail)
                    blocks.offer(tail)
                }
                writer?.finish(action == Action.CANCEL)
                done = true
            }
        }
    }

    fun run(context: Context, model: AvaModel, language: Language,
            cache: KeyboardModelCache? = null, update: (String) -> Unit): Result {
        val words = LiveWords()
        val profile by lazy { InferenceProfile.select(context) }
        var frames = 0L
        var failure: String? = null
        var phase = "load"
        var input: LiveInput? = null
        var capturing = false
        var modelHandle = 0L
        var session = 0L
        val rate = AudioDecoder.SAMPLE_RATE
        if (file == null && inputQueue == null) beginDictation(context)
        val dictation = inputQueue
        var retain = false
        var modelKey = ""
        try {
            if (action == Action.CANCEL || (action == Action.SAVE && dictation == null)) throw CancellationException()
            // InferenceProfile selects beam 2 under memory, battery and thermal pressure.
            retain = cache != null && keyboard != null && profile.beam > 2 &&
                !context.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice
            if (!retain) cache?.clear()
            modelKey = model.selected.keyFor(language)
            modelHandle = cache?.take(modelKey, profile.threads) ?: model.open(language, profile.threads)
            if (action == Action.CANCEL) throw CancellationException()
            session = NativeAva.openLive(modelHandle, language.code, profile.beam)
            if (action == Action.CANCEL || (dictation == null && action == Action.SAVE)) throw CancellationException()
            phase = "capture"
            if (dictation != null) {
                var previous = ""
                while (true) {
                    val pcm = dictation.next() ?: break
                    if (action == Action.CANCEL) throw CancellationException()
                    frames += pcm.size
                    phase = "transcribe"
                    words.accept(NativeAva.pushLive(session, FloatArray(pcm.size) { pcm[it] / 32768f }))
                    val text = words.text()
                    if (action != Action.CANCEL && text.isNotBlank() && text != previous) {
                        previous = text
                        update(text)
                    }
                    phase = "capture"
                }
            } else {
                val source = inputFactory()
                input = source
                val pcm = ShortArray(rate * 320 / 1000)
                val packet = file?.let { ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN) }
                phase = "finish"
                file?.let { RandomAccessFile(it, "rw") }.use { wav ->
                    wav?.let(LiveWav::begin)
                    var buffered = 0
                    fun writeAudio(count: Int) {
                        if (count == 0) return
                        phase = "finish"
                        if (wav != null && packet != null) {
                            packet.clear()
                            for (index in 0 until count) packet.putShort(pcm[index])
                            wav.write(packet.array(), 0, count * 2)
                        }
                        frames += count
                        phase = "transcribe"
                        words.accept(NativeAva.pushLive(session, FloatArray(count) { pcm[it] / 32768f }))
                        phase = "capture"
                    }
                    try {
                        while (true) {
                            val command = action
                            if (command == Action.CANCEL || command == Action.SAVE) break
                            phase = "capture"
                            if (command == Action.PAUSE) {
                                if (capturing) {
                                    source.stop()
                                    capturing = false
                                }
                                SystemClock.sleep(40)
                                continue
                            }
                            if (!capturing) {
                                source.start()
                                capturing = true
                            }
                            val read = source.read(pcm, buffered)
                            if (read < 0) {
                                writeAudio(buffered)
                                throw IOException("Audio input ended")
                            }
                            if (read == 0) {
                                SystemClock.sleep(12)
                                continue
                            }
                            buffered += read
                            if (buffered < pcm.size) continue
                            writeAudio(buffered)
                            update(words.text())
                            buffered = 0
                            if (frames >= rate * 7200L && action == Action.RECORD) action = Action.SAVE
                        }
                        if (action == Action.SAVE) {
                            phase = "capture"
                            if (capturing && buffered < pcm.size) {
                                buffered += source.read(pcm, buffered).coerceAtLeast(0)
                            }
                            writeAudio(buffered)
                        }
                    } finally {
                        wav?.let { LiveWav.finish(it, frames) }
                    }
                }
            }
            if (action != Action.CANCEL && (action == Action.SAVE || dictation?.failure != null) && frames > 0) {
                phase = "transcribe"
                words.accept(NativeAva.finishLive(session))
                if (dictation != null && action != Action.CANCEL) {
                    words.finalText().takeIf { it.isNotBlank() }?.let(update)
                }
            }
            if (action != Action.CANCEL) dictation?.failure?.let {
                phase = "capture"
                throw it
            }
        } catch (_: CancellationException) {
            // Nothing to finalize for a discarded session or a stop before recording began.
        } catch (error: Exception) {
            Log.w("AvaNevis", "Live capture interrupted", error)
            failure = when (phase) {
                "load", "transcribe" -> "model_error"
                "capture" -> if (error is SecurityException) "permission_denied" else "capture_error"
                else -> "io_error"
            }
        } catch (_: UnsatisfiedLinkError) {
            failure = "model_error"
        } finally {
            dictation?.close()
            runCatching { input?.close() }.onFailure { Log.w("AvaNevis", "Could not release audio input", it) }
            if (session != 0L) NativeAva.closeLive(session)
        }
        try {
            var text = words.finalText()
            if (file != null && action != Action.CANCEL && text.isBlank() && frames > 0 &&
                modelHandle != 0L && input?.hasAudio == true) {
                // Short clips and interrupted sessions can leave no streaming result. The WAV is already complete.
                val recovered = StringBuilder()
                try {
                    AudioDecoder(context).process(Uri.fromFile(file), { action == Action.CANCEL }) { pcm, _, _ ->
                        val batch = NativeAva.start(modelHandle, pcm, language.code, profile.beam)
                        try {
                            while (true) {
                                val segment = NativeAva.next(batch) ?: break
                                LiveWords.appendWords(recovered, JSONArray(segment))
                            }
                        } finally {
                            NativeAva.closeFile(batch)
                        }
                    }
                } catch (error: Exception) {
                    Log.w("AvaNevis", "Could not recover text from the live recording", error)
                    if (action != Action.CANCEL && failure == null) {
                        phase = "transcribe"
                        failure = "model_error"
                    }
                }
                text = recovered.toString()
            }
            return Result(text, frames, failure != null, failure, phase.takeIf { failure != null })
        } finally {
            if (modelHandle != 0L) {
                if (retain && failure == null && action == Action.SAVE && cache != null) {
                    cache.release(modelKey, profile.threads, modelHandle)
                } else NativeAva.close(modelHandle)
            }
        }
    }
}

/** Only the mono PCM files written by LiveCapture. Imported media uses AudioDecoder. */
internal object LiveWav {
    private const val HEADER_SIZE = 44

    fun begin(wav: RandomAccessFile) {
        wav.setLength(HEADER_SIZE.toLong())
        // Extending a file leaves its write cursor at zero.
        wav.seek(HEADER_SIZE.toLong())
    }

    fun finish(wav: RandomAccessFile, samples: Long) {
        wav.seek(0)
        wav.write(header(samples))
    }

    fun read(file: File, consume: (ShortArray, Int) -> Unit) {
        java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            val bytes = file.length() - HEADER_SIZE
            if (bytes <= 0 || bytes % 2 != 0L) throw IOException("Incomplete recording")
            val signature = ByteArray(HEADER_SIZE)
            input.readFully(signature)
            // Older builds overwrote the first 22 samples but counted them in the header.
            if (!signature.contentEquals(header(bytes / 2)) &&
                !signature.contentEquals(header((bytes + HEADER_SIZE) / 2))) throw IOException("Invalid recording")
            val samples = ShortArray(8192)
            val packet = ByteArray(samples.size * 2)
            val shorts = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var remaining = bytes
            while (remaining > 0) {
                val count = minOf(remaining, packet.size.toLong()).toInt()
                input.readFully(packet, 0, count)
                shorts.rewind()
                shorts.get(samples, 0, count / 2)
                consume(samples, count / 2)
                remaining -= count
            }
        }
    }

    private fun header(samples: Long): ByteArray = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
        val rate = AudioDecoder.SAMPLE_RATE
        val bytes = (samples * 2).toInt()
        put("RIFF".toByteArray(Charsets.US_ASCII))
        putInt(bytes + 36)
        put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(rate)
        putInt(rate * 2)
        putShort(2)
        putShort(16)
        put("data".toByteArray(Charsets.US_ASCII))
        putInt(bytes)
    }.array()
}

internal interface LiveInput : AutoCloseable {
    val hasAudio: Boolean get() = true
    fun start()
    fun stop()
    fun read(buffer: ShortArray, offset: Int): Int
}

@SuppressLint("MissingPermission") // The activity obtains RECORD_AUDIO before starting the capture.
private fun microphone(): LiveInput {
    val rate = AudioDecoder.SAMPLE_RATE
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(rate, channel, encoding)
    if (minimum <= 0) throw IOException("Unsupported microphone format")
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, encoding,
        maxOf(minimum, rate * 4))
    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
        recorder.release()
        throw IOException("Microphone failed to initialize")
    }
    return object : LiveInput {
        override fun start() {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone did not start")
        }
        override fun stop() = recorder.stop()
        override fun read(buffer: ShortArray, offset: Int): Int =
            recorder.read(buffer, offset, buffer.size - offset, AudioRecord.READ_NON_BLOCKING)
        override fun close() = recorder.release()
    }
}
