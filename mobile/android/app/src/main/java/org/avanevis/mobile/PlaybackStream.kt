package org.avanevis.mobile

import java.io.IOException

/** A projection always produces speech-rate mono PCM for both WAV and recognition.
 * Some devices only deliver playback in their media mixer format, especially after
 * an external output is attached. Never select a physical input as a substitute. */
internal enum class PlaybackFormat(val rate: Int, val channels: Int) {
    SPEECH(AudioDecoder.SAMPLE_RATE, 1),
    MEDIA(48_000, 2),
    MEDIA_44(44_100, 2),
}

internal data class PlaybackOutputs(val external: Set<Int> = emptySet(), val prefer44: Boolean = false) {
    fun formats(): List<PlaybackFormat> = when {
        external.isEmpty() -> listOf(PlaybackFormat.SPEECH, PlaybackFormat.MEDIA, PlaybackFormat.MEDIA_44)
        prefer44 -> listOf(PlaybackFormat.MEDIA_44, PlaybackFormat.MEDIA, PlaybackFormat.SPEECH)
        else -> listOf(PlaybackFormat.MEDIA, PlaybackFormat.MEDIA_44, PlaybackFormat.SPEECH)
    }
}

/** Integrate stereo frame values over 16 kHz output intervals. Integer phase carries
 * across short nonblocking reads, including 44.1 kHz where the ratio is fractional. */
internal class StereoPlayback(private val rate: Int) {
    private val target = AudioDecoder.SAMPLE_RATE
    private var weight = 0
    private var sum = 0L

    fun inputSamples(limit: Int): Int = 2 * ((limit * rate - weight + target - 1) / target)

    fun convert(samples: ShortArray, size: Int, output: ShortArray, offset: Int): Int {
        require(size % 2 == 0 && size <= samples.size)
        var written = 0
        var position = 0
        while (position < size) {
            val stereo = samples[position++].toLong() + samples[position++]
            val part = minOf(target, rate - weight)
            sum += stereo * part
            weight += part
            if (weight == rate) {
                output[offset + written++] = (sum / (rate * 2)).toInt().toShort()
                weight = target - part
                sum = stereo * weight
            }
        }
        return written
    }
}

/**
 * Own exactly one started playback reader at a time. External-device IDs are observed
 * locally, not treated as proof of the active route. A device change alone must never
 * interrupt a healthy stream. All recovery is confined to the audio worker.
 */
internal class PlaybackStream(
    private val outputs: () -> PlaybackOutputs,
    private val mediaPlaying: () -> Boolean,
    private val open: (PlaybackFormat) -> LiveInput,
) {
    private var current: LiveInput? = null
    private var route = PlaybackOutputs()
    private var format = PlaybackFormat.SPEECH
    private var lastFrame = 0L
    private var lastSignal = 0L
    private var nextCheck = 0L
    private var retryAt = 0L
    private var errors = 0
    private var probes = 0
    private var firstFrame: Long? = null

    fun start(now: Long) {
        route = outputs()
        errors = 0
        probes = 0
        lastSignal = now
        retryAt = now
        replace(now, route.formats())
    }

    private fun replace(now: Long, candidates: List<PlaybackFormat>) {
        close()
        var failure: Exception? = null
        for (candidate in candidates) {
            var stream: LiveInput? = null
            try {
                stream = open(candidate)
                stream.start()
                current = stream
                format = candidate
                firstFrame = null
                lastFrame = now
                nextCheck = now + PROBE_DELAY
                return
            } catch (error: Exception) {
                runCatching { stream?.close() }
                if (error is SecurityException) throw error
                failure = error
            }
        }
        retry(now, failure)
    }

    private fun retry(now: Long, cause: Exception? = null) {
        close()
        if (++errors > 3) throw IOException("Playback input unavailable", cause)
        retryAt = now + errors * 200L
    }

    fun read(buffer: ShortArray, offset: Int, now: Long, draining: Boolean): Int {
        if (current == null && !draining && now >= retryAt) {
            route = outputs()
            replace(now, route.formats())
        }
        val stream = current ?: return 0
        val count = try {
            stream.read(buffer, offset)
        } catch (error: Exception) {
            if (error is SecurityException) throw error
            if (!draining) retry(now, error)
            return 0
        }
        if (count < 0) {
            // Includes ERROR_DEAD_OBJECT. Android requires a new AudioRecord.
            if (!draining) retry(now)
            return 0
        }
        if (draining) return count
        if (count > 0) {
            lastFrame = now
            if (firstFrame == null) firstFrame = now
            if (now - requireNotNull(firstFrame) >= 1_000L) errors = 0
            if (hasSignal(buffer, offset, count, 8)) {
                lastSignal = now
                probes = 0
                nextCheck = now + PROBE_DELAY
                return count
            }
        }
        if (now < nextCheck) return count
        nextCheck = now + CHECK_INTERVAL
        val observed = outputs()
        val changed = route != observed
        if (changed) {
            route = observed
            probes = 0
        }
        val stalled = now - lastFrame >= PROBE_DELAY
        val quietExternal = route.external.isNotEmpty() && now - lastSignal >= QUIET_DELAY && mediaPlaying()
        // Silence may simply mean a pause or protected media. Bound probes per
        // disruption, and never broaden capture policy or query another app.
        if (probes < 2 && (changed || stalled || quietExternal)) {
            probes++
            val ordered = route.formats()
            val next = if (changed) ordered else {
                val index = ordered.indexOf(format) + 1
                ordered.drop(index) + ordered.take(index)
            }
            replace(now, next)
        }
        return count
    }

    fun close() {
        val old = current ?: return
        current = null
        runCatching { old.stop() }
        runCatching { old.close() }
    }

    private companion object {
        const val CHECK_INTERVAL = 1_000L
        const val PROBE_DELAY = 1_500L
        const val QUIET_DELAY = 3_000L
    }
}
