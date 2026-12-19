package org.avanevis.mobile

import kotlin.math.*

// Nemotron uses Slaney mel filters and centered Hann frames. ERes2Net follows the
// desktop sherpa-onnx feature defaults: reflected edges, Povey window and per-bin CMN.
internal class SpeakerFeatures(private val embedding: Boolean) {
    val bands = if (embedding) 80 else 128
    private val bins = if (embedding) 256 else 257
    private val window = DoubleArray(400) {
        val hann = 0.5 - 0.5 * cos(2 * PI * it / 399)
        if (embedding) hann.pow(.85) else hann
    }
    private val reverse = IntArray(512) { Integer.reverse(it) ushr 23 }
    private val cosines = DoubleArray(256) { cos(-2 * PI * it / 512) }
    private val sines = DoubleArray(256) { sin(-2 * PI * it / 512) }
    private val filters = buildFilters()

    private fun buildFilters(): List<Pair<Int, DoubleArray>> {
        fun kaldi(frequency: Double) = 1127 * ln1p(frequency / 700)
        val step = ln(6.4) / 27
        val edges = DoubleArray(bands + 2) {
            if (embedding) kaldi(20.0) + (kaldi(7600.0) - kaldi(20.0)) * it / (bands + 1)
            else {
                val mel = (15 + ln(8.0) / step) * it / (bands + 1)
                if (mel < 15) mel * 200 / 3 else 1000 * exp((mel - 15) * step)
            }
        }
        return List(bands) { band ->
            val values = DoubleArray(bins) {
                val hz = 16000.0 * it / 512
                val x = if (embedding) kaldi(hz) else hz
                val triangle = min((x - edges[band]) / (edges[band + 1] - edges[band]),
                    (edges[band + 2] - x) / (edges[band + 2] - edges[band + 1])).coerceAtLeast(0.0)
                if (embedding) triangle else triangle * 2 / (edges[band + 2] - edges[band])
            }
            val first = values.indexOfFirst { it > 0 }
            first to values.copyOfRange(first, values.indexOfLast { it > 0 } + 1)
        }
    }

    fun compute(audio: FloatArray, frames: Int, paddedFrames: Int = frames, firstFrame: Int = 0,
                cancelled: () -> Boolean): FloatArray {
        val features = FloatArray(paddedFrames * bands)
        val real = DoubleArray(512)
        val imaginary = DoubleArray(512)
        val frame = DoubleArray(400)
        val power = DoubleArray(bins)
        val sums = DoubleArray(bands)
        for (time in 0 until frames) {
            if (time % 64 == 0) checkCancelled(cancelled)
            val start = (firstFrame + time) * 160 - if (embedding) 120 else 200
            for (i in frame.indices) {
                val sample = start + i
                frame[i] = if (embedding) {
                    val reflected = when {
                        sample < 0 -> -sample - 1
                        sample >= audio.size -> 2 * audio.size - sample - 1
                        else -> sample
                    }
                    audio[reflected].toDouble()
                } else if (sample in audio.indices) {
                    audio[sample] - .97 * if (sample > 0) audio[sample - 1] else 0f
                } else 0.0
            }
            if (embedding) {
                val mean = frame.average()
                for (i in frame.indices.reversed()) {
                    frame[i] = (frame[i] - mean) - .97 * (frame[max(0, i - 1)] - mean)
                }
            }
            real.fill(0.0)
            imaginary.fill(0.0)
            val offset = if (embedding) 0 else 56
            for (i in frame.indices) real[reverse[i + offset]] = frame[i] * window[i]
            fft(real, imaginary)
            for (i in power.indices) power[i] = real[i] * real[i] + imaginary[i] * imaginary[i]
            filters.forEachIndexed { band, (first, weights) ->
                var energy = 0.0
                for (i in weights.indices) energy += power[first + i] * weights[i]
                val value = ln(if (embedding) max(energy, 1.1920928955078125e-7) else energy + 5.960464477539063e-8)
                features[time * bands + band] = value.toFloat()
                sums[band] += value
            }
        }
        if (embedding) for (i in features.indices) features[i] -= (sums[i % bands] / frames).toFloat()
        return features
    }

    private fun fft(real: DoubleArray, imaginary: DoubleArray) {
        var width = 2
        while (width <= 512) {
            val half = width / 2
            for (base in 0 until 512 step width) for (i in 0 until half) {
                val a = base + i
                val b = a + half
                val k = 512 / width * i
                val re = real[b] * cosines[k] - imaginary[b] * sines[k]
                val im = real[b] * sines[k] + imaginary[b] * cosines[k]
                real[b] = real[a] - re
                imaginary[b] = imaginary[a] - im
                real[a] += re
                imaginary[a] += im
            }
            width *= 2
        }
    }
}
