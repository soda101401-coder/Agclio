package com.agclio.data.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Device audio only. Signaling and account credentials belong to the provider binding. */
class RealtimeWebRtcAudio(
    context: Context,
    private val hardwareAec: Boolean,
    private val onMessage: (String) -> Unit,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val released = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val gathering = CompletableDeferred<Unit>()
    private val connected = CompletableDeferred<Unit>()
    private var factory: PeerConnectionFactory? = null
    private var connection: PeerConnection? = null
    private var source: AudioSource? = null
    private var microphone: AudioTrack? = null
    private var events: DataChannel? = null
    private var focus: AudioFocusRequest? = null
    private var previousAudioMode: Int? = null
    private var started = false
    private var muted = false

    suspend fun offer(): String {
        val pc = open()
        val offer = SdpOperation().let { op ->
            pc.createOffer(op, MediaConstraints())
            checkNotNull(op.await())
        }
        SdpOperation().also { pc.setLocalDescription(it, offer) }.await()
        if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) gathering.complete(Unit)
        withTimeout(8_000) { gathering.await() }
        return checkNotNull(pc.localDescription).description
    }

    suspend fun accept(answer: String) {
        val pc = synchronized(this) { checkNotNull(connection) }
        SdpOperation().also {
            pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer))
        }.await()
        withTimeout(15_000) { connected.await() }
    }

    @Synchronized
    private fun open(): PeerConnection {
        check(!released.get() && connection == null)
        check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Allow microphone access to start this call."
        }
        initialize(app)
        val audioDevice = JavaAudioDeviceModule.builder(app)
            .setUseHardwareAcousticEchoCanceler(hardwareAec)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(error: String?) = microphoneFailed()
                override fun onWebRtcAudioRecordStartError(
                    code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, error: String?,
                ) = microphoneFailed()
                override fun onWebRtcAudioRecordError(error: String?) = microphoneFailed()
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(error: String?) = playbackFailed()
                override fun onWebRtcAudioTrackStartError(
                    code: JavaAudioDeviceModule.AudioTrackStartErrorCode?, error: String?,
                ) = playbackFailed()
                override fun onWebRtcAudioTrackError(error: String?) = playbackFailed()
            })
            .createAudioDeviceModule()
        val rtcFactory = try {
            PeerConnectionFactory.builder().setAudioDeviceModule(audioDevice).createPeerConnectionFactory()
        } finally {
            audioDevice.release()
        }
        factory = rtcFactory
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        val pc = checkNotNull(rtcFactory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathering.complete(Unit)
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> connected.complete(Unit)
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> fail("WebRTC audio connection closed.")
                    else -> Unit
                }
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.FAILED) fail("WebRTC audio connection failed.")
            }
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceCandidate(candidate: IceCandidate?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        })) { "Unable to create the WebRTC audio peer." }
        connection = pc
        pc.setAudioPlayout(false)
        pc.setAudioRecording(false)
        val audioSource = rtcFactory.createAudioSource(MediaConstraints()).also { source = it }
        val track = rtcFactory.createAudioTrack("agclio-voice", audioSource).also { microphone = it }
        track.setEnabled(false)
        checkNotNull(pc.addTrack(track, listOf("agclio-call"))) { "Unable to attach the microphone." }
        events = checkNotNull(pc.createDataChannel("oai-events", DataChannel.Init())).also { channel ->
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {}
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (released.get() || buffer.binary || buffer.data.remaining() > 65_536) return
                    val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                    onMessage(bytes.toString(Charsets.UTF_8))
                }
            })
        }
        return pc
    }

    /** The provider accepted the call and the answer produced a connected media peer. */
    @Synchronized
    fun startMedia() {
        val pc = checkNotNull(connection)
        check(!released.get() && !failed.get() && connected.isCompleted)
        val manager = checkNotNull(audioManager) { "Android audio service is unavailable." }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    fail("Android audio focus was lost.")
                }
            }.build()
        check(manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Another app is using the audio device."
        }
        focus = request
        if (app.checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
            previousAudioMode = manager.mode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        started = true
        pc.setAudioRecording(!muted)
        microphone?.setEnabled(!muted)
        pc.setAudioPlayout(true)
    }

    @Synchronized
    fun setMuted(value: Boolean) {
        muted = value
        microphone?.setEnabled(started && !value)
        connection?.setAudioRecording(started && !value)
    }

    @Synchronized
    fun sendEvent(json: String): Boolean {
        val channel = events ?: return false
        if (released.get() || channel.state() != DataChannel.State.OPEN) return false
        return channel.send(DataChannel.Buffer(ByteBuffer.wrap(json.toByteArray(Charsets.UTF_8)), false))
    }

    private fun microphoneFailed() = fail("Android microphone could not start or stopped unexpectedly.")
    private fun playbackFailed() = fail("Android call playback could not start or stopped unexpectedly.")

    private fun fail(message: String) {
        if (released.get() || !failed.compareAndSet(false, true)) return
        val cause = IllegalStateException(message)
        gathering.completeExceptionally(cause)
        connected.completeExceptionally(cause)
        onFailure(message)
    }

    @Synchronized
    override fun close() {
        if (!released.compareAndSet(false, true)) return
        started = false
        gathering.cancel()
        connected.cancel()
        // A late native callback must never re-open the microphone or call a disposed peer.
        val pc = connection
        connection = null
        runCatching { microphone?.setEnabled(false) }
        runCatching { pc?.setAudioRecording(false) }
        runCatching { pc?.setAudioPlayout(false) }
        runCatching { events?.unregisterObserver() }
        runCatching { events?.dispose() }
        events = null
        runCatching { pc?.dispose() }
        runCatching { microphone?.dispose() }
        microphone = null
        runCatching { source?.dispose() }
        source = null
        runCatching { factory?.dispose() }
        factory = null
        previousAudioMode?.let { old ->
            runCatching {
                if (audioManager?.mode == AudioManager.MODE_IN_COMMUNICATION) audioManager.mode = old
            }
        }
        previousAudioMode = null
        focus?.let { runCatching { audioManager?.abandonAudioFocusRequest(it) } }
        focus = null
    }

    private class SdpOperation : SdpObserver {
        private val result = CompletableDeferred<SessionDescription?>()
        override fun onCreateSuccess(sdp: SessionDescription) { result.complete(sdp) }
        override fun onSetSuccess() { result.complete(null) }
        override fun onCreateFailure(error: String?) = fail()
        override fun onSetFailure(error: String?) = fail()
        private fun fail() { result.completeExceptionally(IllegalStateException("WebRTC audio negotiation failed.")) }
        suspend fun await(): SessionDescription? = withTimeout(10_000) { result.await() }
    }

    private companion object {
        private var initialized = false

        @Synchronized
        fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                    .setEnableInternalTracer(false).createInitializationOptions(),
            )
            initialized = true
        }
    }
}
