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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex low-latency voice audio engine (minSdk 35).
 * Manages VOICE_COMMUNICATION (or VOICE_RECOGNITION for dictation-only) capture with
 * sample-rate fallback/resampling and hardware AEC/NS/AGC, non-blocking queued
 * AudioTrack playback with instant barge-in flush, communication device routing,
 * audio focus, and guaranteed MODE_NORMAL restoration.
 */
class DuplexAudioEngine(
    context: Context,
    private val captureSampleRate: Int = 16_000,
    private val playbackSampleRate: Int = 24_000,
    private val hardwareAecEnabled: Boolean = true,
    private val automaticGainControlEnabled: Boolean = false
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val focusPaused = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioSessionConfigured = false
    private var captureJob: Job? = null
    private var playbackChannel: Channel<ByteArray>? = null
    private var playbackJob: Job? = null

    private var onPlaybackAmplitudeCallback: ((Float) -> Unit)? = null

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
        onError: (Throwable) -> Unit = {},
        onFocusPaused: ((Boolean) -> Unit)? = null,
        onPlaybackAmplitude: ((Float) -> Unit)? = null
    ) {
        synchronized(lock) {
            if (running.get()) return
            onPlaybackAmplitudeCallback = onPlaybackAmplitude
            try {
                configureAudioSession(
                    enablePlayback = enablePlayback,
                    onError = onError,
                    onFocusPaused = onFocusPaused
                )

                val (record, actualCaptureRate, audioSource) = createAudioRecord(enablePlayback = enablePlayback)
                audioRecord = record
                attachHardwareEffects(
                    audioSessionId = record.audioSessionId,
                    enableAec = enablePlayback && hardwareAecEnabled,
                    audioSource = audioSource
                )

                if (enablePlayback) {
                    val track = buildLowLatencyTrack(playbackSampleRate)
                    audioTrack = track
                    track.play()
                    // 250 chunks = ~5s buffer at 20ms frames (10s at 40ms) to avoid mid-sentence drops while bounding memory.
                    val channel = Channel<ByteArray>(
                        capacity = PLAYBACK_CHANNEL_CAPACITY,
                        onBufferOverflow = BufferOverflow.DROP_OLDEST
                    )
                    playbackChannel = channel
                    playbackJob = scope.launch(Dispatchers.IO) {
                        for (pcm16 in channel) {
                            if (!isActive || !running.get()) break
                            val rms = WavEncoder.computeRmsAmplitude(pcm16)
                            onPlaybackAmplitudeCallback?.invoke(rms)
                            writeBlockingToTrack(track, pcm16)
                        }
                        onPlaybackAmplitudeCallback?.invoke(0f)
                    }
                }

                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone unavailable." }
                running.set(true)

                val hardwareFrameBytes = (actualCaptureRate / 50) * 2
                captureJob = scope.launch(Dispatchers.IO) {
                    val frameBuffer = ByteArray(hardwareFrameBytes)
                    val silenceBuffer = ByteArray(captureFrameBytes)
                    try {
                        while (isActive && running.get()) {
                            val read = record.read(frameBuffer, 0, frameBuffer.size)
                            if (!running.get() || !isActive) break
                            if (read > 0) {
                                if (muted.get() || focusPaused.get()) {
                                    val expectedBytes = if (actualCaptureRate != captureSampleRate) {
                                        (((read / 2).toLong() * captureSampleRate) / actualCaptureRate).toInt().coerceAtLeast(1) * 2
                                    } else {
                                        read
                                    }
                                    val mutedFrame = if (expectedBytes == silenceBuffer.size) silenceBuffer else ByteArray(expectedBytes)
                                    onCaptureFrame(mutedFrame, 0f)
                                } else {
                                    val normalizedSlice = if (actualCaptureRate != captureSampleRate) {
                                        WavEncoder.resamplePcm16Mono(frameBuffer, read, actualCaptureRate, captureSampleRate)
                                    } else {
                                        frameBuffer.copyOf(read)
                                    }
                                    val rms = WavEncoder.computeRmsAmplitude(normalizedSlice, normalizedSlice.size)
                                    onCaptureFrame(normalizedSlice, rms)
                                }
                            } else if (read < 0) {
                                error("Audio capture interrupted ($read).")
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

    /**
     * Non-blocking playback enqueue so WebSocket reader threads never stall waiting on
     * AudioTrack.WRITE_BLOCKING or RMS computation and barge-in signals can flush immediately.
     */
    fun writePlayback(pcm16: ByteArray): Float {
        if (pcm16.isEmpty() || !running.get()) return 0f
        val channel = synchronized(lock) { playbackChannel } ?: return 0f
        channel.trySend(pcm16)
        return 0f
    }

    /**
     * Immediately discards queued playback buffers and flushes AudioTrack for instant barge-in cutoff.
     */
    fun flushPlayback() {
        val ampCallback: ((Float) -> Unit)?
        synchronized(lock) {
            playbackChannel?.let { ch ->
                while (ch.tryReceive().isSuccess) {
                    // Drain stale queued audio frames.
                }
            }
            ampCallback = onPlaybackAmplitudeCallback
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
        ampCallback?.invoke(0f)
    }

    fun stop() {
        synchronized(lock) {
            stopInternal()
        }
    }

    fun release() {
        stop()
    }

    private fun writeBlockingToTrack(track: AudioTrack, pcm16: ByteArray) {
        if (pcm16.isEmpty() || !running.get()) return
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
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(enablePlayback: Boolean): Triple<AudioRecord, Int, Int> {
        val candidateRates = buildList {
            add(captureSampleRate)
            if (16_000 != captureSampleRate) add(16_000)
            if (48_000 != captureSampleRate) add(48_000)
        }
        val candidateSources = if (enablePlayback) {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        }
        var lastError: Throwable? = null
        for (rate in candidateRates) {
            val minRecordBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minRecordBuf <= 0) continue
            val frameBytes = (rate / 50) * 2
            val recordBufferSize = maxOf(minRecordBuf * 2, frameBytes * 8)
            for (source in candidateSources) {
                val candidate = runCatching {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recordBufferSize
                    )
                }.onFailure { lastError = it }.getOrNull() ?: continue
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return Triple(candidate, rate, source)
                }
                runCatching { candidate.release() }
            }
        }
        throw IllegalStateException(
            "AudioRecord failed to initialize at ${captureSampleRate}Hz",
            lastError
        )
    }

    private fun stopInternal() {
        running.set(false)
        focusPaused.set(false)
        captureJob?.cancel()
        captureJob = null
        playbackJob?.cancel()
        playbackJob = null
        playbackChannel?.close()
        playbackChannel = null
        onPlaybackAmplitudeCallback?.invoke(0f)
        onPlaybackAmplitudeCallback = null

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

    private fun configureAudioSession(
        enablePlayback: Boolean,
        onError: (Throwable) -> Unit,
        onFocusPaused: ((Boolean) -> Unit)? = null
    ) {
        val am = audioManager ?: return
        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (enablePlayback) AudioAttributes.USAGE_VOICE_COMMUNICATION
                else AudioAttributes.USAGE_ASSISTANT
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focusGain = if (enablePlayback) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
        } else {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }
        val request = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        if (running.get()) onError(IllegalStateException("Audio focus lost."))
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        if (running.get()) {
                            focusPaused.set(true)
                            synchronized(lock) {
                                audioTrack?.let { track ->
                                    runCatching {
                                        if (track.state == AudioTrack.STATE_INITIALIZED &&
                                            track.playState == AudioTrack.PLAYSTATE_PLAYING
                                        ) {
                                            track.pause()
                                        }
                                    }
                                }
                            }
                            onFocusPaused?.invoke(true)
                        }
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        if (focusPaused.compareAndSet(true, false)) {
                            synchronized(lock) {
                                if (running.get()) {
                                    audioTrack?.let { track ->
                                        runCatching {
                                            if (track.state == AudioTrack.STATE_INITIALIZED) {
                                                track.play()
                                            }
                                        }
                                    }
                                }
                            }
                            onFocusPaused?.invoke(false)
                        }
                    }
                }
            }
            .build()
        focusRequest = request
        check(am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Audio busy." }
        if (!enablePlayback) return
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

    private fun attachHardwareEffects(audioSessionId: Int, enableAec: Boolean, audioSource: Int) {
        if (enableAec && AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(audioSessionId)?.also { effect ->
                    if (!effect.enabled) {
                        effect.enabled = true
                    }
                    aec = effect
                }
            }
        }
        // Avoid double noise suppression when HAL multi-mic beamforming/NS is already active
        // (VOICE_COMMUNICATION) or during pure dictation (!enableAec / VOICE_RECOGNITION).
        if (enableAec && audioSource != MediaRecorder.AudioSource.VOICE_COMMUNICATION && NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(audioSessionId)?.also { effect ->
                    if (!effect.enabled) {
                        effect.enabled = true
                    }
                    noiseSuppressor = effect
                }
            }
        }
        // Only create/enable AGC when explicitly requested; creating it just to set enabled = false
        // can suppress built-in HAL gain on multi-mic Android phones.
        if (automaticGainControlEnabled && AutomaticGainControl.isAvailable()) {
            runCatching {
                AutomaticGainControl.create(audioSessionId)?.also { effect ->
                    effect.enabled = true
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
        // 250 frames = ~5s at 20ms chunks (10s at 40ms chunks), preventing mid-sentence drops while bounding memory.
        private const val PLAYBACK_CHANNEL_CAPACITY = 250

        fun buildLowLatencyTrack(sampleRate: Int): AudioTrack {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val safeMin = if (minBuf > 0) minBuf else (sampleRate / 50) * 2 * 4
            val bufferBytes = maxOf(safeMin * 2, (sampleRate / 50) * 2 * 6)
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
