package org.avanevis.mobile

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.SystemClock
import java.io.IOException

enum class PlaybackSignal(val label: String) {
    WAITING("در انتظار صدای سیستم"),
    RECEIVING("صدای سیستم دریافت می‌شود"),
    QUIET("از پخش فعلی صدای قابل‌ضبطی دریافت نمی‌شود"),
    NO_FRAMES("اندروید هنوز داده‌ای از صدای سیستم نداده است");

    val needsAttention get() = this == QUIET || this == NO_FRAMES
}

enum class CaptureMicrophone(val label: String) {
    OFF("میکروفون آوانویس خاموش است"),
    STARTING("در انتظار میکروفون"),
    AVAILABLE("میکروفون آوانویس در دسترس است"),
    SILENCED("اندروید ورودی میکروفون آوانویس را قطع کرده است"),
    UNAVAILABLE("میکروفون در دسترس نیست"),
}

data class SystemAudioStatus(val playback: PlaybackSignal, val microphone: CaptureMicrophone)

internal class SystemAudioSession(includeMicrophone: Boolean) {
    @Volatile
    var includeMicrophone = includeMicrophone
        private set

    var heardPlayback = false
        private set
    var receivedPlaybackFrames = false
        private set
    private var began = 0L
    private var receivedSinceStart = false
    private var lastPlayback: Long? = null
    var heardMicrophone = false
    val hasAudio: Boolean get() = heardPlayback || heardMicrophone

    fun startPlayback(now: Long) {
        began = now
        receivedSinceStart = false
        lastPlayback = null
    }

    fun observePlayback(data: ShortArray, offset: Int, count: Int, now: Long) {
        receivedPlaybackFrames = true
        receivedSinceStart = true
        // Playback is digital PCM. Allow quiet samples without counting near-zero noise as signal.
        if (hasSignal(data, offset, count, threshold = 8)) {
            heardPlayback = true
            lastPlayback = now
        }
    }

    fun playbackSignal(now: Long): PlaybackSignal {
        val last = lastPlayback
        return when {
            last != null && now - last < 3_000L -> PlaybackSignal.RECEIVING
            now - began < 3_000L -> PlaybackSignal.WAITING
            receivedSinceStart -> PlaybackSignal.QUIET
            else -> PlaybackSignal.NO_FRAMES
        }
    }

    fun disableMicrophone() {
        includeMicrophone = false
    }
}

private fun hasSignal(data: ShortArray, offset: Int, count: Int, threshold: Int): Boolean {
    for (index in offset until offset + count) {
        if (data[index] > threshold || data[index] < -threshold) return true
    }
    return false
}

internal fun mixMicrophone(playback: ShortArray, offset: Int, microphone: ShortArray, count: Int) {
    for (index in 0 until count) {
        val mixed = playback[offset + index].toInt() + microphone[index]
        playback[offset + index] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}

@TargetApi(29)
@SuppressLint("MissingPermission") // CaptureService requires an approved projection and RECORD_AUDIO.
internal class SystemAudioInput(
    projection: MediaProjection,
    uid: Int,
    private val session: SystemAudioSession,
    private val update: (SystemAudioStatus) -> Unit,
) : LiveInput {
    private val rate = AudioDecoder.SAMPLE_RATE
    private val channel = AudioFormat.CHANNEL_IN_MONO
    private val encoding = AudioFormat.ENCODING_PCM_16BIT
    private val bufferBytes = maxOf(AudioRecord.getMinBufferSize(rate, channel, encoding), rate * 4)
    private val format = AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding).setChannelMask(channel).build()
    private val playback = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(bufferBytes)
        .setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(uid)
            .build()).build()
    private val microphoneSamples = ShortArray(rate / 50) // Mix at most 20 ms per read.
    private var microphone: AudioRecord? = null
    private var microphoneState = CaptureMicrophone.OFF
    private var lastMicCheck = 0L
    private var began = 0L
    private var status: SystemAudioStatus? = null
    override val hasAudio: Boolean get() = session.hasAudio

    override fun start() {
        playback.startChecked()
        began = SystemClock.elapsedRealtime()
        session.startPlayback(began)
        lastMicCheck = began - MIC_CHECK_INTERVAL
        if (session.includeMicrophone) {
            microphone = openMicrophone()
            microphoneState = if (microphone == null) CaptureMicrophone.UNAVAILABLE else CaptureMicrophone.STARTING
        }
        publish(began)
    }

    private fun openMicrophone(): AudioRecord? {
        var recorder: AudioRecord? = null
        return try {
            // VOICE_RECOGNITION is non-privacy-sensitive. Android decides who gets the mic.
            recorder = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(bufferBytes)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION).build()
            recorder.startChecked()
            recorder
        } catch (_: Exception) {
            runCatching { recorder?.release() }
            null
        }
    }

    private fun AudioRecord.startChecked() {
        startRecording()
        if (recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Audio input did not start")
    }

    override fun read(buffer: ShortArray, offset: Int): Int {
        val now = SystemClock.elapsedRealtime()
        if (!session.includeMicrophone && microphoneState != CaptureMicrophone.OFF) {
            releaseMicrophone()
            microphoneState = CaptureMicrophone.OFF
        }
        val count = playback.read(buffer, offset, minOf(buffer.size - offset, microphoneSamples.size), AudioRecord.READ_NON_BLOCKING)
        if (count > 0) {
            session.observePlayback(buffer, offset, count, now)
            readMicrophone(buffer, offset, count, now)
        }
        publish(now)
        return count
    }

    private fun readMicrophone(buffer: ShortArray, offset: Int, count: Int, now: Long) {
        val recorder = microphone ?: return
        if (now - lastMicCheck >= MIC_CHECK_INTERVAL) {
            lastMicCheck = now
            microphoneState = when (runCatching { recorder.activeRecordingConfiguration?.isClientSilenced }.getOrNull()) {
                false -> CaptureMicrophone.AVAILABLE
                true -> CaptureMicrophone.SILENCED
                null -> if (now - began < 1000L) CaptureMicrophone.STARTING else CaptureMicrophone.UNAVAILABLE
            }
        }
        // Keep both streams on the playback sample clock. A short or silenced mic read contributes
        // silence to the remaining frames. Never delay the system stream waiting for the microphone.
        val read = runCatching { recorder.read(microphoneSamples, 0, count, AudioRecord.READ_NON_BLOCKING) }.getOrDefault(-1)
        if (read < 0) {
            releaseMicrophone()
            microphoneState = CaptureMicrophone.UNAVAILABLE
        } else if (session.includeMicrophone && read > 0 && microphoneState == CaptureMicrophone.AVAILABLE) {
            if (hasSignal(microphoneSamples, 0, read, threshold = 48)) session.heardMicrophone = true
            mixMicrophone(buffer, offset, microphoneSamples, read)
        }
    }

    private fun publish(now: Long) {
        val next = SystemAudioStatus(session.playbackSignal(now), microphoneState)
        if (status != next) {
            status = next
            update(next)
        }
    }

    override fun stop() {
        releaseMicrophone()
        microphoneState = CaptureMicrophone.OFF
        playback.stop()
    }

    override fun close() {
        releaseMicrophone()
        playback.release()
    }

    private fun releaseMicrophone() {
        microphone?.let { recorder -> runCatching { recorder.release() } }
        microphone = null
    }

    private companion object {
        const val MIC_CHECK_INTERVAL = 250L
    }
}
