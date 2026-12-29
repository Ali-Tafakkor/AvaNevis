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

    private var inputQueue: CaptureQueue? = null

    // Called only after the store has granted exclusive use of the mic. Reserve the audio
    // path immediately, independently of the recognition executor, model and archive.
    internal fun beginDictation(context: Context) {
        check(file == null && inputQueue == null)
        inputQueue = CaptureQueue(context.applicationContext).also { it.start() }
    }

    /**
     * Read on the audio thread even while the model is loading or busy. Dictation has
     * two minutes of bounded RAM headroom and an optional independent archive. In-app
     * recordings already have a private WAV. Its published prefix doubles as the queue,
     * so even a long recognition backlog cannot fill the AudioRecord ring or the heap.
     */
    private inner class CaptureQueue(context: Context) {
        private val blocks = if (file == null) ArrayBlockingQueue<ShortArray>(751) else null
        private val size = AudioDecoder.SAMPLE_RATE * (if (file == null) 160 else 320) / 1000
        private var reader: RandomAccessFile? = null
        private var consumed = 0L
        @Volatile var stored = 0L
            private set
        var hasAudio = false
            private set
        var ioFailure = false
            private set
        private val writer = keyboard?.takeIf { it.archive }?.let { KeyboardPcmWriter(context, it) }
        @Volatile private var closed = false
        @Volatile private var done = false
        @Volatile var failure: Exception? = null
            private set
        private val worker = Thread({ record() }, if (file == null) "ime-microphone" else "live-audio")

        fun start() = worker.start()

        fun next(): ShortArray? {
            while (action != Action.CANCEL) {
                if (blocks != null) {
                    if (done) return blocks.poll()
                    blocks.poll(40, TimeUnit.MILLISECONDS)?.let { return it }
                } else {
                    // Acquire done first, then the frame count, including any last short write.
                    val finished = done
                    val count = minOf(stored - consumed, size.toLong()).toInt()
                    if (count > 0) {
                        val wav = reader ?: RandomAccessFile(requireNotNull(file), "r").also {
                            reader = it
                            it.seek(LiveWav.HEADER_SIZE.toLong())
                        }
                        val bytes = ByteArray(count * 2)
                        wav.readFully(bytes)
                        consumed += count
                        return ShortArray(count).also {
                            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
                        }
                    }
                    if (finished) return null
                    SystemClock.sleep(20)
                }
            }
            throw CancellationException()
        }

        fun close() {
            closed = true
            var interrupted = false
            while (worker.isAlive) {
                try { worker.join() } catch (_: InterruptedException) { interrupted = true }
            }
            if (interrupted) Thread.currentThread().interrupt()
            runCatching { reader?.close() }
            blocks?.clear()
        }

        private fun record() {
            val rate = AudioDecoder.SAMPLE_RATE
            var pcm = ShortArray(size)
            var buffered = 0
            val packet = file?.let { ByteBuffer.allocate(size * 2).order(ByteOrder.LITTLE_ENDIAN) }
            var wav: RandomAccessFile? = null
            var sourceRef: LiveInput? = null
            fun publish() {
                if (buffered == 0) return
                val count = buffered
                buffered = 0
                if (blocks != null) {
                    val complete = if (count == size) pcm else pcm.copyOf(count)
                    writer?.append(complete)
                    blocks.add(complete)
                    if (blocks.remainingCapacity() == 0) throw IOException("Dictation buffer full")
                    pcm = ShortArray(size)
                } else {
                    ioFailure = true
                    requireNotNull(packet).asShortBuffer().put(pcm, 0, count)
                    requireNotNull(wav).write(packet.array(), 0, count * 2)
                    stored += count
                    ioFailure = false
                }
            }
            try {
                if (closed || action == Action.CANCEL || action == Action.SAVE) return
                if (file != null) {
                    ioFailure = true
                    wav = RandomAccessFile(file, "rw")
                    LiveWav.begin(wav)
                    ioFailure = false
                }
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
                inputFactory().use { source ->
                    sourceRef = source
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
                            val read = if (command == Action.RECORD) source.read(pcm, buffered)
                                else source.drain(pcm, buffered)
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
                                if (file == null) {
                                    var maximum = 0
                                    for (i in buffered until buffered + read) {
                                        maximum = maxOf(maximum, kotlin.math.abs(pcm[i].toInt()))
                                    }
                                    peak = maxOf(maximum, peak * 4 / 5)
                                }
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
                try {
                    if (action == Action.CANCEL) blocks?.clear()
                    else if (buffered > 0) publish()
                } catch (error: Exception) {
                    failure = error
                }
                try {
                    wav?.use {
                        // A failed disk write can leave a fraction of a packet in the file.
                        if (ioFailure) it.setLength(LiveWav.HEADER_SIZE + stored * 2)
                        LiveWav.finish(it, stored)
                    }
                    writer?.finish(action == Action.CANCEL)
                } catch (error: Exception) {
                    if (file != null) {
                        ioFailure = true
                        stored = 0L
                    }
                    failure = error
                } finally {
                    hasAudio = sourceRef?.hasAudio == true
                    done = true
                }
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
        var modelHandle = 0L
        var session = 0L
        if (file == null && inputQueue == null) beginDictation(context)
        val queue = inputQueue ?: CaptureQueue(context.applicationContext)
        var retain = false
        var modelKey = ""
        try {
            if (action == Action.CANCEL || (action == Action.SAVE && file != null)) throw CancellationException()
            if (file != null) queue.start()
            // InferenceProfile selects beam 2 under memory, battery and thermal pressure.
            retain = cache != null && keyboard != null && profile.beam > 2 &&
                !context.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice
            if (!retain) cache?.clear()
            modelKey = model.selected.keyFor(language)
            modelHandle = cache?.take(modelKey, profile.threads) ?: model.open(language, profile.threads)
            if (action == Action.CANCEL) throw CancellationException()
            session = NativeAva.openLive(modelHandle, language.code, profile.beam)
            var previous = ""
            while (true) {
                phase = if (file == null) "capture" else "finish"
                val pcm = queue.next() ?: break
                if (action == Action.CANCEL) throw CancellationException()
                frames += pcm.size
                phase = "transcribe"
                words.accept(NativeAva.pushLive(session, FloatArray(pcm.size) { pcm[it] / 32768f }))
                val text = words.text()
                if (action != Action.CANCEL && text.isNotBlank() && text != previous) {
                    previous = text
                    update(text)
                }
            }
            if (action != Action.CANCEL && (action == Action.SAVE || queue.failure != null) && frames > 0) {
                phase = "transcribe"
                words.accept(NativeAva.finishLive(session))
                if (file == null && action != Action.CANCEL) {
                    words.finalText().takeIf { it.isNotBlank() }?.let(update)
                }
            }
            if (action != Action.CANCEL) queue.failure?.let {
                phase = if (queue.ioFailure) "finish" else "capture"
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
            queue.close()
            if (file != null) frames = queue.stored
            if (session != 0L) NativeAva.closeLive(session)
        }
        try {
            var text = words.finalText()
            if (file != null && action != Action.CANCEL && text.isBlank() && frames > 0 &&
                modelHandle != 0L && queue.hasAudio) {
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
    const val HEADER_SIZE = 44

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
    // Pause and save may drain already captured samples, but must not reopen an input.
    fun drain(buffer: ShortArray, offset: Int): Int = read(buffer, offset)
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
