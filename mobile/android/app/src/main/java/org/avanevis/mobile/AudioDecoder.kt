package org.avanevis.mobile

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min

internal class AudioDecoder(private val context: Context) {
    fun process(uri: Uri, cancelled: () -> Boolean, consume: (FloatArray, Long, Long?) -> Unit) {
        val extractor = MediaExtractor()
        var fallbackFile: File? = null
        try {
            try {
                extractor.setDataSource(context, uri, emptyMap())
            } catch (failure: IOException) {
                if (uri.scheme != "content") throw failure
                // Some document providers supply sequential pipes. MediaExtractor needs a seekable source.
                val local = File.createTempFile("decode-", ".media", context.cacheDir)
                fallbackFile = local
                context.contentResolver.openInputStream(uri)?.use { input ->
                    local.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkCancelled(cancelled)
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                } ?: throw IOException("Media is unavailable")
                extractor.setDataSource(local.absolutePath)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw NoAudioException()
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw NoAudioException()
            val duration = format.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
                ?.getLong(MediaFormat.KEY_DURATION)?.takeIf { it > 0 }
            val chunker = FloatChunks { pcm, processed -> consume(pcm, processed, duration) }
            val converter = PcmConverter(chunker::sample)
            if (mime == "audio/raw") decodeRaw(extractor, format, converter, cancelled)
            else decodeCompressed(extractor, mime, format, converter, cancelled)
            checkCancelled(cancelled)
            if (!chunker.hasSamples) throw NoAudioException()
            chunker.finish()
        } finally {
            extractor.release()
            fallbackFile?.delete()
        }
    }

    private fun decodeRaw(extractor: MediaExtractor, format: MediaFormat, converter: PcmConverter, cancelled: () -> Boolean) {
        converter.format(format)
        val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 8 * 1024 * 1024)
        } else 256 * 1024
        val buffer = ByteBuffer.allocateDirect(capacity)
        while (true) {
            checkCancelled(cancelled)
            buffer.clear()
            if (Build.VERSION.SDK_INT >= 28 && extractor.sampleSize > buffer.capacity()) throw IOException("PCM buffer exceeds decoder capacity")
            val bytes = extractor.readSampleData(buffer, 0)
            if (bytes < 0) break
            buffer.position(0)
            buffer.limit(bytes)
            converter.read(buffer)
            extractor.advance()
        }
    }

    private fun decodeCompressed(
        extractor: MediaExtractor,
        mime: String,
        format: MediaFormat,
        converter: PcmConverter,
        cancelled: () -> Boolean,
    ) {
        val decoder = MediaCodec.createDecoderByType(mime)
        try {
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var formatKnown = false
            var stalledSince = SystemClock.elapsedRealtime()
            while (true) {
                checkCancelled(cancelled)
                if (!inputEnded) {
                    val index = decoder.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index) ?: throw IOException("Cannot read codec input buffer")
                        buffer.clear()
                        val bytes = extractor.readSampleData(buffer, 0)
                        if (bytes < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(index, 0, bytes, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        stalledSince = SystemClock.elapsedRealtime()
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 5_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    converter.format(decoder.outputFormat)
                    formatKnown = true
                    stalledSince = SystemClock.elapsedRealtime()
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if (!formatKnown) {
                                converter.format(decoder.getOutputFormat(index))
                                formatKnown = true
                            }
                            val buffer = decoder.getOutputBuffer(index) ?: throw IOException("Cannot read codec output buffer")
                            buffer.limit(info.offset + info.size)
                            buffer.position(info.offset)
                            converter.read(buffer)
                        }
                    } finally {
                        decoder.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    stalledSince = SystemClock.elapsedRealtime()
                } else if (SystemClock.elapsedRealtime() - stalledSince > 20_000L) {
                    throw IOException("Audio codec stalled")
                }
            }
        } finally {
            decoder.release()
        }
    }

    class NoAudioException : IOException("No decodable audio track")

    companion object {
        const val SAMPLE_RATE = 16_000
    }

    private class PcmConverter(private val emit: (Float) -> Unit) {
        private var rate = 0
        private var channels = 1
        private var encoding = AudioFormat.ENCODING_PCM_16BIT
        private var frame = 0L
        private var nextSample = 0L
        private var previous = 0f

        fun format(format: MediaFormat) {
            val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (newRate < 1) throw IOException("Invalid audio sample rate")
            if (newRate != rate) {
                rate = newRate
                frame = 0
                nextSample = 0
            }
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else AudioFormat.ENCODING_PCM_16BIT
        }

        fun read(buffer: ByteBuffer) {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            val sampleBytes = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> throw IOException("Unsupported decoder PCM format: $encoding")
            }
            while (buffer.remaining() >= channels * sampleBytes) {
                var sample = 0f
                repeat(channels) {
                    sample += when (encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255) - 128) / 128f
                        AudioFormat.ENCODING_PCM_16BIT -> buffer.short / 32768f
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                            val low = buffer.get().toInt() and 255
                            val mid = buffer.get().toInt() and 255
                            ((buffer.get().toInt() shl 16) or (mid shl 8) or low) / 8388608f
                        }
                        AudioFormat.ENCODING_PCM_32BIT -> buffer.int / 2147483648f
                        else -> buffer.float
                    }
                }
                sample /= channels
                convert(if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f)
            }
        }

        private fun convert(sample: Float) {
            val position = frame * SAMPLE_RATE
            while (nextSample <= position) {
                val fraction = (nextSample - position + SAMPLE_RATE) / SAMPLE_RATE.toFloat()
                emit(if (frame == 0L) sample else previous + (sample - previous) * fraction)
                nextSample += rate
            }
            previous = sample
            frame++
        }
    }

    private class FloatChunks(private val consume: (FloatArray, Long) -> Unit) {
        private val buffer = FloatArray(25 * SAMPLE_RATE)
        private var size = 0
        private var consumed = 0L
        val hasSamples: Boolean get() = consumed != 0L || size != 0

        fun sample(sample: Float) {
            buffer[size++] = sample
            if (size == buffer.size) flush(cutAtQuietFrame())
        }

        fun finish() {
            if (size != 0) flush(size)
        }

        private fun flush(end: Int) {
            consume(buffer.copyOfRange(0, end), consumed)
            consumed += end
            buffer.copyInto(buffer, 0, end, size)
            size -= end
        }

        // Prefer a quieter splice near the end of the chunk so we cut fewer words in half.
        private fun cutAtQuietFrame(): Int {
            val step = SAMPLE_RATE / 10
            var chosen = 24 * SAMPLE_RATE
            var best = Double.POSITIVE_INFINITY
            for (center in 21 * SAMPLE_RATE until 24 * SAMPLE_RATE step step) {
                var energy = 0.0
                for (i in center - step / 2 until min(center + step / 2, size) step 4) {
                    energy += abs(buffer[i]).toDouble()
                }
                if (energy <= best) {
                    best = energy
                    chosen = center
                }
            }
            return chosen
        }
    }
}
