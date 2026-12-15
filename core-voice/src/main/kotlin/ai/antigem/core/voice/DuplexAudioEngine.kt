package ai.antigem.core.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex low-latency voice audio engine (minSdk 35).
 * Manages VOICE_COMMUNICATION capture with hardware AEC/NS/AGC, low-latency streaming
 * AudioTrack playback with instant barge-in flush, communication device routing,
 * exclusive transient audio focus, and guaranteed MODE_NORMAL restoration.
 */
class DuplexAudioEngine(
    context: Context,
    private val captureSampleRate: Int = 16_000,
    private val playbackSampleRate: Int = 24_000,
    private val hardwareAecEnabled: Boolean = true
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioSessionConfigured = false
    private var captureJob: Job? = null

    val captureFrameBytes: Int = (captureSampleRate / 50) * 2 // 20ms mono PCM16

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
    }

    fun isMuted(): Boolean = muted.get()

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        enablePlayback: Boolean = true,
        onCaptureFrame: (pcm16: ByteArray, rmsAmplitude: Float) -> Unit,
        onError: (Throwable) -> Unit = {}
    ) {
        synchronized(lock) {
            if (running.get()) return
            try {
                configureCommunicationAudio(onError)

                val minRecordBuf = AudioRecord.getMinBufferSize(
                    captureSampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val recordBufferSize = maxOf(minRecordBuf * 2, captureFrameBytes * 8)

                val record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    captureSampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recordBufferSize
                )
                audioRecord = record
                check(record.state == AudioRecord.STATE_INITIALIZED) {
                    "AudioRecord failed to initialize at ${captureSampleRate}Hz"
                }
                attachHardwareEffects(record.audioSessionId)

                if (enablePlayback) {
                    audioTrack = buildLowLatencyTrack(playbackSampleRate)
                    audioTrack?.play()
                }

                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone unavailable." }
                running.set(true)

                captureJob = scope.launch(Dispatchers.IO) {
                    val frameBuffer = ByteArray(captureFrameBytes)
                    try {
                        while (isActive && running.get()) {
                            val read = record.read(frameBuffer, 0, frameBuffer.size)
                            if (!running.get() || !isActive) break
                            if (read > 0) {
                                val slice = frameBuffer.copyOf(read)
                                if (muted.get()) {
                                    onCaptureFrame(ByteArray(read), 0f)
                                } else {
                                    val rms = WavEncoder.computeRmsAmplitude(slice, read)
                                    onCaptureFrame(slice, rms)
                                }
                            } else if (read < 0) {
                                error("Audio capture interrupted.")
                            }
                        }
                    } catch (t: Throwable) {
                        if (running.get()) onError(t)
                    }
                }
            } catch (t: Throwable) {
                stopInternal()
                throw t
            }
        }
    }

    fun writePlayback(pcm16: ByteArray): Float {
        if (pcm16.isEmpty()) return 0f
        val track = synchronized(lock) { audioTrack } ?: return 0f
        if (!running.get()) return 0f
        val rms = WavEncoder.computeRmsAmplitude(pcm16)
        runCatching {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            var offset = 0
            while (offset < pcm16.size && running.get()) {
                val written = track.write(
                    pcm16,
                    offset,
                    pcm16.size - offset,
                    AudioTrack.WRITE_BLOCKING
                )
                if (written <= 0) break
                offset += written
            }
        }
        return rms
    }

    /**
     * Immediately discards queued playback buffers for instant barge-in cutoff.
     */
    fun flushPlayback() {
        synchronized(lock) {
            val track = audioTrack ?: return
            runCatching {
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.pause()
                    track.flush()
                    if (running.get()) {
                        track.play()
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopInternal()
        }
    }

    fun release() {
        stop()
    }

    private fun stopInternal() {
        running.set(false)
        captureJob?.cancel()
        captureJob = null

        try {
            releaseHardwareEffects()
            audioRecord?.let { rec ->
                runCatching {
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        rec.stop()
                    }
                }
                runCatching { rec.release() }
            }
            audioRecord = null

            audioTrack?.let { track ->
                runCatching {
                    if (track.state == AudioTrack.STATE_INITIALIZED) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                }
                runCatching { track.release() }
            }
            audioTrack = null
        } finally {
            restoreCommunicationAudio()
        }
    }

    private fun configureCommunicationAudio(onError: (Throwable) -> Unit) {
        val am = audioManager ?: return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change < 0 && running.get()) onError(IllegalStateException("Audio focus lost."))
            }
            .build()
        focusRequest = request
        check(am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Audio busy." }
        if (appContext.checkSelfPermission(android.Manifest.permission.MODIFY_AUDIO_SETTINGS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        audioSessionConfigured = true

        selectPreferredCommunicationDevice(am)?.let { device ->
            runCatching { am.setCommunicationDevice(device) }
        }
    }

    private fun restoreCommunicationAudio() {
        val am = audioManager ?: return
        try {
            if (audioSessionConfigured) {
                runCatching { am.clearCommunicationDevice() }
            }
        } finally {
            try {
                focusRequest?.let { req ->
                    runCatching { am.abandonAudioFocusRequest(req) }
                }
                focusRequest = null
            } finally {
                if (audioSessionConfigured) {
                    runCatching { am.mode = AudioManager.MODE_NORMAL }
                    audioSessionConfigured = false
                }
            }
        }
    }

    private fun selectPreferredCommunicationDevice(am: AudioManager): AudioDeviceInfo? {
        val devices = am.availableCommunicationDevices
        val priority = intArrayOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )
        for (type in priority) {
            devices.firstOrNull { it.type == type }?.let { return it }
        }
        return devices.firstOrNull()
    }

    private fun attachHardwareEffects(audioSessionId: Int) {
        if (hardwareAecEnabled && AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(audioSessionId)?.also { effect ->
                    if (!effect.enabled) {
                        effect.enabled = true
                    }
                    aec = effect
                }
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(audioSessionId)?.also { effect ->
                    if (!effect.enabled) {
                        effect.enabled = true
                    }
                    noiseSuppressor = effect
                }
            }
        }
        if (AutomaticGainControl.isAvailable()) {
            runCatching {
                AutomaticGainControl.create(audioSessionId)?.also { effect ->
                    if (!effect.enabled) {
                        effect.enabled = true
                    }
                    agc = effect
                }
            }
        }
    }

    private fun releaseHardwareEffects() {
        runCatching { aec?.release() }
        aec = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { agc?.release() }
        agc = null
    }

    companion object {
        fun buildLowLatencyTrack(sampleRate: Int): AudioTrack {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferBytes = maxOf(minBuf * 2, (sampleRate / 50) * 2 * 6)
            return AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(bufferBytes)
                .build()
        }
    }
}
