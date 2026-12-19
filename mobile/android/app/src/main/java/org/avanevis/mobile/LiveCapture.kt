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
import java.util.concurrent.CancellationException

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

internal class LiveCapture(val id: String, private val file: File?, private val inputFactory: () -> LiveInput = ::microphone) {
    enum class Action { RECORD, PAUSE, SAVE, CANCEL }

    @Volatile var action = Action.RECORD
    data class Result(val text: String, val samples: Long, val interrupted: Boolean)

    fun run(context: Context, model: AvaModel, language: Language, update: (String) -> Unit): Result {
        val words = LiveWords()
        val profile = InferenceProfile.select(context)
        var frames = 0L
        var interrupted = false
        var input: LiveInput? = null
        var capturing = false
        var modelHandle = 0L
        var session = 0L
        val rate = AudioDecoder.SAMPLE_RATE
        try {
            modelHandle = model.open(language, profile.threads)
            session = NativeAva.openLive(modelHandle, language.code, profile.beam)
            if (action == Action.CANCEL || action == Action.SAVE) throw CancellationException()
            val source = inputFactory()
            input = source
            val pcm = ShortArray(rate * 320 / 1000)
            val packet = file?.let { ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN) }
            file?.let { RandomAccessFile(it, "rw") }.use { wav ->
                wav?.setLength(44)
                var buffered = 0
                fun writeAudio(count: Int) {
                    if (count == 0) return
                    if (wav != null && packet != null) {
                        packet.clear()
                        for (index in 0 until count) packet.putShort(pcm[index])
                        wav.write(packet.array(), 0, count * 2)
                    }
                    frames += count
                    words.accept(NativeAva.pushLive(session, FloatArray(count) { pcm[it] / 32768f }))
                }
                try {
                    while (action == Action.RECORD || action == Action.PAUSE) {
                        if (action == Action.PAUSE) {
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
                            throw IOException("Microphone input ended")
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
                        if (capturing && buffered < pcm.size) {
                            buffered += source.read(pcm, buffered).coerceAtLeast(0)
                        }
                        writeAudio(buffered)
                    }
                } finally {
                    wav?.seek(0)
                    wav?.write(header(frames, rate))
                }
            }
            if (action == Action.SAVE && frames > 0) words.accept(NativeAva.finishLive(session))
        } catch (_: CancellationException) {
            // A stop while the model is still loading has no recorded samples to finalize.
        } catch (failure: Exception) {
            Log.w("AvaNevis", "Live capture interrupted", failure)
            interrupted = true
        } catch (_: UnsatisfiedLinkError) {
            interrupted = true
        } finally {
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
                } catch (failure: Exception) {
                    Log.w("AvaNevis", "Could not recover text from the live recording", failure)
                    interrupted = true
                }
                text = recovered.toString()
            }
            return Result(text, frames, interrupted)
        } finally {
            if (modelHandle != 0L) NativeAva.close(modelHandle)
        }
    }

    private fun header(samples: Long, rate: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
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
