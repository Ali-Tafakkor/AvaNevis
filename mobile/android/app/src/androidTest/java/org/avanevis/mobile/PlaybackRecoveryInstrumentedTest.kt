package org.avanevis.mobile

import android.media.AudioRecord
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryInstrumentedTest {
    private class Input : LiveInput {
        var started = false
        var closed = false
        var signal: Short = 0
        var count = 8
        var failure: Exception? = null
        override fun start() { check(!closed); started = true }
        override fun stop() { check(started); started = false }
        override fun close() { check(!started && !closed); closed = true }
        override fun read(buffer: ShortArray, offset: Int): Int {
            check(started)
            failure?.let { throw it }
            if (count > 0) buffer.fill(signal, offset, offset + count)
            return count
        }
    }

    private class Route {
        var playing = false
        var devices = PlaybackOutputs()
        val inputs = mutableListOf<Input>()
        val formats = mutableListOf<PlaybackFormat>()
        val current get() = inputs.last()
        val buffer = ShortArray(16)
        val playback = PlaybackStream({ devices }, { playing }) { format ->
            check(inputs.all { it.closed })
            formats.add(format)
            Input().also(inputs::add)
        }

        fun read(now: Long, draining: Boolean = false) = playback.read(buffer, 3, now, draining)
    }

    @Test
    fun headphonesPresentAtStartTryMediaThenAlternativesOnceOnActiveSilence() {
        val route = Route()
        route.devices = PlaybackOutputs(setOf(22))
        route.playback.start(0)
        assertEquals(PlaybackFormat.MEDIA, route.formats.single())
        route.read(4_000)
        assertEquals(1, route.inputs.size)
        route.playing = true
        for (now in 5_000L..60_000L step 500L) route.read(now)
        assertEquals(listOf(PlaybackFormat.MEDIA, PlaybackFormat.MEDIA_44, PlaybackFormat.SPEECH), route.formats)
        route.current.signal = 500
        assertEquals(8, route.read(60_010))
        assertEquals(500, route.buffer[3].toInt())
        route.playback.close()
        assertTrue(route.inputs.all { it.closed })
    }

    @Test
    fun routeSwitchDoesNotCutHealthyAudioAndResumeOpensFreshReader() {
        val route = Route()
        route.playback.start(0)
        route.devices = PlaybackOutputs(setOf(12), prefer44 = true)
        route.current.signal = 100
        assertEquals(8, route.read(3_200))
        assertEquals(PlaybackFormat.SPEECH, route.formats.single())
        route.current.count = 0
        route.read(4_699)
        assertEquals(1, route.inputs.size)
        route.read(4_700)
        assertEquals(PlaybackFormat.MEDIA_44, route.formats.last())
        route.playback.close()
        assertTrue(route.current.closed)
        route.devices = PlaybackOutputs()
        route.playback.start(6_000)
        assertEquals(PlaybackFormat.SPEECH, route.formats.last())
        route.current.signal = -900
        route.read(6_100)
        assertEquals(-900, route.buffer[3].toInt())
        route.playback.close()
    }

    @Test
    fun deadObjectIsRecreatedAfterBackoffButNeverWhileStopping() {
        val route = Route()
        route.playback.start(0)
        route.current.count = AudioRecord.ERROR_DEAD_OBJECT
        assertEquals(0, route.read(100))
        assertTrue(route.current.closed)
        route.read(299)
        assertEquals(1, route.inputs.size)
        route.read(300, draining = true)
        assertEquals(1, route.inputs.size)
        route.devices = PlaybackOutputs(setOf(7))
        route.read(301)
        assertEquals(PlaybackFormat.MEDIA, route.formats.last())
        route.current.signal = 100
        assertEquals(8, route.read(320))
        route.current.count = AudioRecord.ERROR_DEAD_OBJECT
        route.read(330, draining = true)
        route.playback.close()
        assertEquals(2, route.inputs.size)
        assertTrue(route.inputs.all { it.closed })
    }

    @Test
    fun permissionRevocationIsNotRetriedAndRepeatedErrorsTerminate() {
        val denied = Route()
        denied.playback.start(0)
        denied.current.failure = SecurityException()
        assertTrue(runCatching { denied.read(4_000) }.exceptionOrNull() is SecurityException)
        denied.playback.close()
        assertEquals(1, denied.inputs.size)
        val broken = Route()
        broken.playback.start(0)
        val failure = runCatching {
            for (index in 0..8) {
                broken.current.failure = IllegalStateException()
                broken.read(index * 1_000L)
                broken.read(index * 1_000L + 700L)
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(4, broken.inputs.size)
        assertTrue(broken.inputs.all { it.closed })
    }

    @Test
    fun unsupportedStereoFallsBackToPlaybackOnly() {
        val tried = mutableListOf<PlaybackFormat>()
        val input = Input()
        val stream = PlaybackStream({ PlaybackOutputs(setOf(1)) }, { false }) {
            tried.add(it)
            if (it.channels > 1) throw UnsupportedOperationException()
            input
        }
        stream.start(0)
        assertEquals(listOf(PlaybackFormat.MEDIA, PlaybackFormat.MEDIA_44, PlaybackFormat.SPEECH), tried)
        assertTrue(input.started)
        stream.close()
        assertTrue(input.closed)

        var calls = 0
        val denied = PlaybackStream({ PlaybackOutputs() }, { true }) {
            calls++
            throw SecurityException()
        }
        assertTrue(runCatching { denied.start(0) }.exceptionOrNull() is SecurityException)
        assertEquals(1, calls)
    }

    @Test
    fun interruptedFramesAreDistinguishedFromDigitalSilence() {
        val session = SystemAudioSession(includeMicrophone = true)
        session.startPlayback(0)
        session.observePlayback(shortArrayOf(800), 0, 1, 200)
        assertEquals(PlaybackSignal.RECEIVING, session.playbackSignal(500))
        assertEquals(PlaybackSignal.NO_FRAMES, session.playbackSignal(3_201))
        session.observePlayback(shortArrayOf(0), 0, 1, 3_205)
        assertEquals(PlaybackSignal.QUIET, session.playbackSignal(3_205))
        session.disableMicrophone()
        session.startPlayback(4_000)
        assertTrue(session.heardPlayback && !session.includeMicrophone)
    }

    @Test
    fun stereoConversionPreservesChannelsAndDurationAcrossShortReads() {
        for (rate in listOf(44_100, 48_000)) {
            val stereo = ShortArray(rate * 2) { if (it % 2 == 0) 28_000 else 8_000 }
            val converter = StereoPlayback(rate)
            val output = ShortArray(16_002) { -30_000 }
            var frames = 0
            var consumed = 0
            var turn = 0
            while (consumed < stereo.size) {
                val limit = minOf(320, 16_000 - frames)
                val count = minOf(stereo.size - consumed, converter.inputSamples(limit), 2 * (1 + turn++ % 143))
                assertTrue(count > 0)
                val n = converter.convert(stereo.copyOfRange(consumed, consumed + count), count, output, frames + 1)
                assertTrue(n in 0..limit)
                frames += n
                consumed += count
            }
            assertEquals(16_000, frames)
            assertEquals(-30_000, output.first().toInt())
            assertEquals(-30_000, output.last().toInt())
            assertTrue((1..frames).all { output[it].toInt() == 18_000 })
        }
    }
}
