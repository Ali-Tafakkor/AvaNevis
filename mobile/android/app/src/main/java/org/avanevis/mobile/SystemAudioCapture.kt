package org.avanevis.mobile

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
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
    private var lastFrame: Long? = null
    private var lastPlayback: Long? = null
    var heardMicrophone = false
    val hasAudio: Boolean get() = heardPlayback || heardMicrophone

    fun startPlayback(now: Long) {
        began = now
        lastFrame = null
        lastPlayback = null
    }

    fun observePlayback(data: ShortArray, offset: Int, count: Int, now: Long) {
        receivedPlaybackFrames = true
        lastFrame = now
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
            lastFrame?.let { now - it <= 3_000L } == true -> PlaybackSignal.QUIET
            else -> PlaybackSignal.NO_FRAMES
        }
    }

    fun disableMicrophone() {
        includeMicrophone = false
    }
}

internal fun hasSignal(data: ShortArray, offset: Int, count: Int, threshold: Int): Boolean {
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
    context: Context,
    projection: MediaProjection,
    private val session: SystemAudioSession,
    private val update: (SystemAudioStatus) -> Unit,
) : LiveInput {
    private val rate = AudioDecoder.SAMPLE_RATE
    private val channel = AudioFormat.CHANNEL_IN_MONO
    private val encoding = AudioFormat.ENCODING_PCM_16BIT
    private val bufferBytes = maxOf(AudioRecord.getMinBufferSize(rate, channel, encoding), rate * 4)
    private val format = AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding).setChannelMask(channel).build()
    private val manager = context.getSystemService(AudioManager::class.java)
    private val config = AudioPlaybackCaptureConfiguration.Builder(projection)
        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
        .addMatchingUsage(AudioAttributes.USAGE_GAME)
        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        .excludeUid(context.applicationInfo.uid)
        .build()
    private val playback = PlaybackStream(::outputs, { runCatching { manager.isMusicActive }.getOrDefault(false) },
        ::openPlayback)
    private val microphoneSamples = ShortArray(rate / 50) // Mix at most 20 ms per read.
    private var microphone: AudioRecord? = null
    private var microphoneState = CaptureMicrophone.OFF
    private var lastMicCheck = 0L
    private var micStarted = 0L
    private var micFailures = 0
    private var micRetryAt = 0L
    private var lastPlaybackFrame = 0L
    private var status: SystemAudioStatus? = null
    override val hasAudio: Boolean get() = session.hasAudio

    private fun outputs(): PlaybackOutputs = runCatching {
        // Query available endpoints only at start, on errors and prolonged silence.
        // Never initiate SCO, change communication mode or redirect device playback.
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> true
                else -> (android.os.Build.VERSION.SDK_INT >= 31 &&
                    (device.type == AudioDeviceInfo.TYPE_BLE_HEADSET || device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
                    (android.os.Build.VERSION.SDK_INT >= 33 && device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
            }
        }
        PlaybackOutputs(devices.map { it.id }.toSet(), devices.any { device ->
            val rates = device.sampleRates
            44_100 in rates && 48_000 !in rates
        } || manager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) == "44100")
    }.getOrDefault(PlaybackOutputs())

    private fun openPlayback(kind: PlaybackFormat): LiveInput {
        val mask = if (kind.channels == 2) AudioFormat.CHANNEL_IN_STEREO else channel
        val minimum = AudioRecord.getMinBufferSize(kind.rate, mask, encoding)
        val audioFormat = AudioFormat.Builder().setSampleRate(kind.rate).setEncoding(encoding).setChannelMask(mask).build()
        val recorder = AudioRecord.Builder().setAudioFormat(audioFormat)
            .setBufferSizeInBytes(maxOf(minimum, kind.rate * kind.channels * 4))
            .setAudioPlaybackCaptureConfig(config).build()
        return object : LiveInput {
            private val stereo = if (kind.channels == 2) StereoPlayback(kind.rate) else null
            private val raw = ShortArray(kind.rate * kind.channels / 50)
            override fun start() = recorder.startChecked()
            override fun stop() = recorder.stop()
            override fun close() = recorder.release()
            override fun read(buffer: ShortArray, offset: Int): Int {
                val limit = minOf(buffer.size - offset, microphoneSamples.size)
                if (stereo == null) return recorder.read(buffer, offset, limit, AudioRecord.READ_NON_BLOCKING)
                val count = recorder.read(raw, 0, stereo.inputSamples(limit), AudioRecord.READ_NON_BLOCKING)
                return if (count > 0) stereo.convert(raw, count, buffer, offset) else count
            }
        }
    }

    override fun start() {
        val now = SystemClock.elapsedRealtime()
        playback.start(now)
        lastPlaybackFrame = now
        session.startPlayback(now)
        micFailures = 0
        if (session.includeMicrophone) startMicrophone(now)
        // The UI can have missed the last status update while paused.
        status = null
        publish(now)
    }

    private fun startMicrophone(now: Long) {
        var recorder: AudioRecord? = null
        try {
            // VOICE_RECOGNITION is non-privacy-sensitive. Android decides who gets the mic.
            recorder = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(bufferBytes)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION).build()
            if (!session.includeMicrophone) {
                recorder.release()
                return
            }
            recorder.startChecked()
            microphone = recorder
            micStarted = now
            lastMicCheck = now - MIC_CHECK_INTERVAL
            microphoneState = CaptureMicrophone.STARTING
        } catch (error: Exception) {
            runCatching { recorder?.release() }
            unavailable(now, error)
        }
    }

    private fun unavailable(now: Long, error: Exception? = null) {
        releaseMicrophone()
        microphoneState = CaptureMicrophone.UNAVAILABLE
        if (error is SecurityException) micFailures = 3 else micFailures++
        micRetryAt = now + 500L * micFailures
    }

    private fun AudioRecord.startChecked() {
        startRecording()
        if (recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Audio input did not start")
    }

    override fun read(buffer: ShortArray, offset: Int) = read(buffer, offset, draining = false)
    override fun drain(buffer: ShortArray, offset: Int) = read(buffer, offset, draining = true)

    private fun read(buffer: ShortArray, offset: Int, draining: Boolean): Int {
        val now = SystemClock.elapsedRealtime()
        if (!session.includeMicrophone && microphoneState != CaptureMicrophone.OFF) {
            releaseMicrophone()
            microphoneState = CaptureMicrophone.OFF
        }
        val count = playback.read(buffer, offset, now, draining)
        if (!draining && session.includeMicrophone && microphone == null && micFailures < 3 && now >= micRetryAt) {
            startMicrophone(now)
        }
        if (count > 0) {
            lastPlaybackFrame = now
            session.observePlayback(buffer, offset, count, now)
            readMicrophone(buffer, offset, count, now)
        } else if (session.includeMicrophone && now - lastPlaybackFrame >= 150L) {
            // Only in mixed mode: a stalled system recorder must not discard the
            // independently authorized mic. Never mark this as playback.
            val capacity = minOf(buffer.size - offset, microphoneSamples.size)
            buffer.fill(0, offset, offset + capacity)
            val read = readMicrophone(buffer, offset, capacity, now)
            publish(now)
            return read
        }
        publish(now)
        return count
    }

    private fun readMicrophone(buffer: ShortArray, offset: Int, count: Int, now: Long): Int {
        val recorder = microphone ?: return 0
        if (now - lastMicCheck >= MIC_CHECK_INTERVAL) {
            lastMicCheck = now
            microphoneState = when (runCatching { recorder.activeRecordingConfiguration?.isClientSilenced }.getOrNull()) {
                false -> CaptureMicrophone.AVAILABLE
                true -> CaptureMicrophone.SILENCED
                null -> if (now - micStarted < 1000L) CaptureMicrophone.STARTING else CaptureMicrophone.UNAVAILABLE
            }
        }
        // Never delay system audio waiting for the optional mic.
        val read = try {
            recorder.read(microphoneSamples, 0, count, AudioRecord.READ_NON_BLOCKING)
        } catch (error: Exception) {
            unavailable(now, error)
            return 0
        }
        if (read < 0) {
            unavailable(now)
        } else if (session.includeMicrophone && read > 0 && microphoneState == CaptureMicrophone.AVAILABLE) {
            if (now - micStarted > 1000L) micFailures = 0
            if (hasSignal(microphoneSamples, 0, read, threshold = 48)) session.heardMicrophone = true
            mixMicrophone(buffer, offset, microphoneSamples, read)
            return read
        }
        return 0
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
        playback.close()
    }

    override fun close() = stop()

    private fun releaseMicrophone() {
        microphone?.let { recorder -> runCatching { recorder.release() } }
        microphone = null
    }

    private companion object {
        const val MIC_CHECK_INTERVAL = 250L
    }
}
