package ai.antigem.data.automation.skydive

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebRTC transport for GPT Skydive: streams H.264 screen video with `STIME v3` SEI
 * frame timestamps + optional voice microphone + pre-negotiated DataChannel (`id=0`, label `""`).
 */
internal class SkydivePeer(
    private val context: Context,
    private val taskPrompt: String,
    private val projectionData: Intent,
    initialCaptureSize: Pair<Int, Int>,
    private val currentGeneration: () -> Long,
    private val onEncodedFrame: (generation: Long, ntpMs: Long, width: Int, height: Int) -> Boolean,
    private val onConnected: (voiceMode: Boolean) -> Unit,
    private val onAction: (
        action: SkydiveCommandTranslator.Action,
        windowGeneration: Long,
        done: (ok: Boolean, interrupted: Boolean) -> Unit,
    ) -> Unit,
    private val onEnded: (reason: String?, accessDenied: Boolean) -> Unit,
    private val onCaptureResized: () -> Unit = {},
) {
    private val voiceMode: Boolean = taskPrompt.isBlank()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Agclio-Skydive-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    @Volatile private var live = false
    private val translator = SkydiveCommandTranslator()
    private val signaling = SkydiveSignaling()

    private var captureSize: Pair<Int, Int> = initialCaptureSize
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var micTrack: AudioTrack? = null

    private var expectedSessionId: String? = null
    private var pendingTaskEventId: String? = null
    private var captureActivated = false

    fun start() {
        scope.launch {
            if (closed.get()) return@launch
            var stage = "WebRTC"
            try {
                val credentials = SkydiveCredentials.loadFromCodex(context)
                    ?: throw SkydiveSignaling.SignalingException(401, "access", "未找到 Codex 登录凭证，请先登录 Codex 账号。")
                ensureFactoryInitialized(context.applicationContext)

                val egl = EglBase.create().also { eglBase = it }
                val encoderFactory = SkydiveVideoEncoderFactory(
                    eglContext = egl.eglBaseContext,
                    currentGeneration = currentGeneration,
                    onEncodedFrame = { gen, ntpMs, w, h ->
                        if (live && !closed.get()) {
                            main.post {
                                if (!closed.get() && onEncodedFrame(gen, ntpMs, w, h)) {
                                    scope.launch {
                                        if (!closed.get()) {
                                            translator.recordFrame(gen, ntpMs, w, h)
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onEncodingFailed = { fail("H.264 视频编码失败", false) },
                )
                stage = "H.264"
                check(encoderFactory.supportedCodecs.isNotEmpty()) { "设备不支持硬件 H.264 编码器" }

                val pcfBuilder = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                val adm = if (voiceMode) {
                    JavaAudioDeviceModule.builder(context.applicationContext)
                        .setUseHardwareAcousticEchoCanceler(true)
                        .setUseHardwareNoiseSuppressor(true)
                        .createAudioDeviceModule()
                } else {
                    null
                }
                val pcf = try {
                    if (adm != null) pcfBuilder.setAudioDeviceModule(adm)
                    pcfBuilder.createPeerConnectionFactory()
                } finally {
                    adm?.release()
                }
                factory = pcf

                val iceGathered = CompletableDeferred<Unit>()
                val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                }
                val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE) {
                            iceGathered.complete(Unit)
                        }
                    }
                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                        if (newState == PeerConnection.PeerConnectionState.FAILED ||
                            newState == PeerConnection.PeerConnectionState.DISCONNECTED ||
                            newState == PeerConnection.PeerConnectionState.CLOSED
                        ) {
                            fail("WebRTC 连接已断开", false)
                        }
                    }
                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        if (state == PeerConnection.IceConnectionState.FAILED ||
                            state == PeerConnection.IceConnectionState.CLOSED
                        ) {
                            fail("WebRTC 连接已断开", false)
                        }
                    }
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                    override fun onIceCandidate(candidate: IceCandidate?) {}
                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                    override fun onAddStream(stream: MediaStream?) {}
                    override fun onRemoveStream(stream: MediaStream?) {}
                    override fun onDataChannel(dc: DataChannel?) {}
                    override fun onRenegotiationNeeded() {}
                }) ?: throw IllegalStateException("无法创建 PeerConnection")
                peerConnection = pc
                pc.setAudioPlayout(false)
                pc.setAudioRecording(false)

                // 1. Audio transceiver: SEND_RECV in voice mode, SEND_ONLY placeholder in typed mode
                if (voiceMode) {
                    val aSrc = pcf.createAudioSource(MediaConstraints()).also { audioSource = it }
                    val aTrack = pcf.createAudioTrack("mic", aSrc).apply { setEnabled(false) }
                    micTrack = aTrack
                    pc.addTransceiver(
                        aTrack,
                        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
                    )
                } else {
                    pc.addTransceiver(
                        MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
                    )
                }

                // 2. Video track (SEND_ONLY, H.264, MAINTAIN_RESOLUTION); capture starts only after session ready
                val vSrc = pcf.createVideoSource(true).also { videoSource = it }
                vSrc.adaptOutputFormat(captureSize.first, captureSize.second, SkydiveVideoEncoderFactory.MAX_FPS)
                val vTrack = pcf.createVideoTrack("screen", vSrc).also { videoTrack = it }
                val videoSender = pc.addTransceiver(
                    vTrack,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
                ).sender
                runCatching {
                    val params = videoSender.parameters
                    params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    params.encodings.forEach { encoding ->
                        encoding.maxBitrateBps = SkydiveVideoEncoderFactory.MAX_BITRATE_BPS
                        encoding.maxFramerate = SkydiveVideoEncoderFactory.MAX_FPS
                    }
                    videoSender.parameters = params
                }

                // 3. Pre-negotiated DataChannel (id=0, empty label "")
                val dc = pc.createDataChannel(
                    "",
                    DataChannel.Init().apply {
                        negotiated = true
                        id = 0
                    },
                ) ?: throw IllegalStateException("无法创建 Skydive DataChannel")
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previousAmount: Long) {}
                    override fun onStateChange() {
                        scope.launch {
                            if (!closed.get() && dc.state() == DataChannel.State.CLOSED) {
                                fail("Skydive 数据通道已关闭", false)
                            }
                        }
                    }
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        if (buffer.binary || buffer.data.remaining() > MAX_DC_MESSAGE_BYTES) {
                            fail("收到无效的 Skydive 信令消息", false)
                            return
                        }
                        val raw = Charsets.UTF_8.decode(buffer.data).toString()
                        scope.launch { if (!closed.get()) handleDataChannelMessage(raw) }
                    }
                })
                dataChannel = dc

                // 4. Create SDP offer -> setLocalDescription -> await ICE gathering complete -> signal -> setRemoteDescription
                stage = "Offer"
                val offer = AwaitingSdpObserver().also { pc.createOffer(it, MediaConstraints()) }.await()
                    ?: throw IllegalStateException("WebRTC Offer 为空")
                AwaitingSdpObserver().also { pc.setLocalDescription(it, offer) }.await()
                withTimeout(ICE_GATHER_TIMEOUT_MS) { iceGathered.await() }
                val gatheredSdp = pc.localDescription?.description.orEmpty()
                check(gatheredSdp.contains("H264/")) { "本地 SDP 缺少 H.264 编码协商" }
                if (closed.get()) return@launch

                stage = "Signaling"
                val answer = withContext(Dispatchers.IO) {
                    signaling.exchangeOffer(
                        sdpOffer = gatheredSdp,
                        credentials = credentials,
                        enableInk = true,
                    )
                }
                if (closed.get()) return@launch

                stage = "Answer"
                expectedSessionId = answer.sessionId
                AwaitingSdpObserver().also {
                    pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
                }.await()
            } catch (e: SkydiveSignaling.SignalingException) {
                Log.w(TAG, "Skydive signaling failed: ${e.statusCode}/${e.category}", e)
                fail(e.message ?: "Skydive 连接失败", e.accessDenied)
            } catch (t: Throwable) {
                Log.w(TAG, "Skydive $stage failed", t)
                fail(t.message ?: "Skydive $stage 失败", false)
            }
        }
    }

    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed.get() || next == captureSize) return@launch
            captureSize = next
            runCatching {
                videoSource?.adaptOutputFormat(next.first, next.second, SkydiveVideoEncoderFactory.MAX_FPS)
                capturer?.changeCaptureFormat(next.first, next.second, SkydiveVideoEncoderFactory.MAX_FPS)
            }
        }
    }

    fun interrupt(keepCursor: Boolean = false) {
        scope.launch {
            val cancelledDrag = translator.interrupt(keepCursor)
            if (cancelledDrag != null) {
                onAction(
                    SkydiveCommandTranslator.Action.DragPhase(cancelledDrag, "cancel", 0, 0, 1, 1),
                    -1L,
                ) { _, _ -> }
            }
        }
    }

    fun setRecording(enabled: Boolean) {
        scope.launch {
            if (closed.get() || !voiceMode) return@launch
            runCatching {
                if (enabled) peerConnection?.setAudioRecording(true)
                micTrack?.setEnabled(enabled)
                if (!enabled) peerConnection?.setAudioRecording(false)
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        live = false
        scope.launch {
            runCatching {
                sendJson(
                    JSONObject()
                        .put("type", "session.close")
                        .put("event_id", UUID.randomUUID().toString()),
                )
            }
            runCatching { micTrack?.setEnabled(false) }
            runCatching { peerConnection?.setAudioRecording(false) }
            runCatching { capturer?.stopCapture() }
            runCatching { capturer?.dispose() }
            runCatching { dataChannel?.unregisterObserver() }
            runCatching { dataChannel?.close() }
            runCatching { dataChannel?.dispose() }
            runCatching { peerConnection?.close() }
            runCatching { peerConnection?.dispose() }
            runCatching { videoTrack?.dispose() }
            runCatching { micTrack?.dispose() }
            runCatching { audioSource?.dispose() }
            runCatching { videoSource?.dispose() }
            runCatching { textureHelper?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { eglBase?.release() }
            capturer = null
            textureHelper = null
            videoTrack = null
            videoSource = null
            micTrack = null
            audioSource = null
            dataChannel = null
            peerConnection = null
            factory = null
            eglBase = null
            scope.cancel()
            worker.close()
        }
    }

    private fun activateCapture() {
        if (closed.get() || captureActivated) return
        captureActivated = true
        try {
            val egl = eglBase ?: return
            val vSrc = videoSource ?: return
            val screenCapturer = ScreenCapturerAndroid(
                projectionData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        fail(null, false)
                    }
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (!closed.get()) onCaptureResized() }
                    }
                },
            )
            val helper = SurfaceTextureHelper.create("AgclioSkydiveCapture", egl.eglBaseContext)
            textureHelper = helper
            val sink = vSrc.capturerObserver
            screenCapturer.initialize(
                helper,
                context.applicationContext,
                object : CapturerObserver by sink {
                    override fun onFrameCaptured(frame: VideoFrame) {
                        if (live && !closed.get() && currentGeneration() >= 0L) {
                            sink.onFrameCaptured(frame)
                        }
                    }
                },
            )
            capturer = screenCapturer
            live = true
            screenCapturer.startCapture(captureSize.first, captureSize.second, SkydiveVideoEncoderFactory.MAX_FPS)
            if (voiceMode) {
                runCatching {
                    peerConnection?.setAudioRecording(true)
                    micTrack?.setEnabled(true)
                }
            }
            main.post { if (!closed.get()) onConnected(voiceMode) }
        } catch (t: Throwable) {
            Log.w(TAG, "Screen capture activation failed", t)
            fail("启动屏幕采集失败", false)
        }
    }

    private fun handleDataChannelMessage(raw: String) {
        val event = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (event.optString("type")) {
            "session.created" -> {
                val id = event.optJSONObject("session")?.optString("id").orEmpty()
                if (expectedSessionId != null && id != expectedSessionId) {
                    fail("Skydive 会话标识不匹配", false)
                    return
                }
                if (voiceMode) {
                    activateCapture()
                } else if (pendingTaskEventId == null && taskPrompt.isNotBlank()) {
                    val eventId = UUID.randomUUID().toString()
                    val submissionId = UUID.randomUUID().toString()
                    pendingTaskEventId = eventId
                    sendJson(
                        JSONObject()
                            .put("type", "input.text.append")
                            .put("source", "typed")
                            .put("text", taskPrompt)
                            .put("event_id", eventId)
                            .put("submission_id", submissionId),
                    )
                }
            }
            "input.accepted" -> {
                if (!voiceMode &&
                    event.optString("delivery") == "inference_transport" &&
                    event.optString("client_event_id") == pendingTaskEventId
                ) {
                    activateCapture()
                }
            }
            "computer.safety.started" -> {
                translator.onSafetyStarted()
            }
            "computer.safety.finished" -> {
                val allowed = event.optString("outcome") == "allowed"
                if (!translator.onSafetyFinished(allowed)) {
                    fail("安全策略已中止本次操控", false)
                }
            }
            "computer.label.updated" -> {
                val label = (
                    event.optJSONObject("label")?.optString("text")?.takeIf { it.isNotBlank() }
                        ?: event.optString("label").takeIf { it.isNotBlank() }
                        ?: event.optString("text")
                    ).trim()
                if (label.isNotEmpty()) {
                    onAction(SkydiveCommandTranslator.Action.AnnounceLabel(label), currentGeneration()) { _, _ -> }
                }
            }
            "computer.commands" -> {
                val updates = event.optJSONArray("updates") ?: return
                val translated = translator.processCommandBatch(updates)
                if (translated.isNotEmpty()) {
                    executeBatch(translated)
                }
            }
            "tool.call" -> {
                val callId = event.optString("call_id").trim()
                if (callId.isNotEmpty()) {
                    sendJson(
                        JSONObject()
                            .put("type", "tool.result.submit")
                            .put("call_id", callId)
                            .put("status", "failed")
                            .put("output", "Tool not declared by Skydive.")
                            .put("event_id", UUID.randomUUID().toString()),
                    )
                }
            }
            "closed" -> {
                val reason = event.optString("reason")
                if (reason == "server_closed") {
                    fail(null, false)
                } else {
                    fail("Skydive 会话已结束", false)
                }
            }
            "error" -> {
                val errObj = event.optJSONObject("error")
                val code = errObj?.optString("code").orEmpty()
                val msg = errObj?.optString("message").orEmpty()
                val isLimit = code == "rate_limit_exceeded" || code == "usage_limit_reached"
                val finalMsg = when {
                    isLimit -> "当前 ChatGPT 账号的 Skydive 额度已用完，请等待重置或切换账号。"
                    msg.isNotBlank() -> msg
                    else -> "Skydive 会话发生错误"
                }
                fail(finalMsg, false)
            }
        }
    }

    private fun executeBatch(items: List<SkydiveCommandTranslator.TranslatedCommand>) {
        scope.launch {
            val results = JSONArray()
            for (item in items) {
                if (closed.get()) break
                val action = item.action
                if (action == null) {
                    results.put(
                        JSONObject()
                            .put("command_id", item.commandId)
                            .put("status", item.status ?: "skipped")
                            .apply { item.code?.let { put("code", it) } },
                    )
                    continue
                }
                when (action) {
                    is SkydiveCommandTranslator.Action.Noop -> {
                        results.put(JSONObject().put("command_id", item.commandId).put("status", "succeeded"))
                    }
                    is SkydiveCommandTranslator.Action.Sleep -> {
                        delay(action.ms)
                        results.put(JSONObject().put("command_id", item.commandId).put("status", "succeeded"))
                    }
                    is SkydiveCommandTranslator.Action.StopSession -> {
                        results.put(JSONObject().put("command_id", item.commandId).put("status", "succeeded"))
                        sendCommandResults(results)
                        if (action.hangup || !voiceMode) {
                            fail(null, false)
                            return@launch
                        }
                    }
                    else -> {
                        val (ok, interrupted) = awaitAction(action, item.windowGeneration)
                        val status = when {
                            interrupted -> "skipped"
                            ok -> "succeeded"
                            else -> "failed"
                        }
                        results.put(
                            JSONObject()
                                .put("command_id", item.commandId)
                                .put("status", status)
                                .apply {
                                    if (interrupted) put("code", "stale_context")
                                    else if (!ok) put("code", "invalid_command")
                                },
                        )
                    }
                }
            }
            if (results.length() > 0 && !closed.get()) {
                sendCommandResults(results)
            }
        }
    }

    private suspend fun awaitAction(
        action: SkydiveCommandTranslator.Action,
        windowGeneration: Long,
    ): Pair<Boolean, Boolean> = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        onAction(action, windowGeneration) { ok, interrupted ->
            if (cont.isActive) cont.resumeWith(Result.success(ok to interrupted))
        }
    }

    private fun sendCommandResults(results: JSONArray) {
        sendJson(
            JSONObject()
                .put("type", "computer.command.results")
                .put("event_id", UUID.randomUUID().toString())
                .put("results", results)
                .put("held_modifiers", JSONArray()),
        )
    }

    private fun sendJson(payload: JSONObject) {
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    private fun fail(reason: String?, accessDenied: Boolean) {
        close()
        main.post { onEnded(reason, accessDenied) }
    }

    private class AwaitingSdpObserver : SdpObserver {
        private val deferred = CompletableDeferred<SessionDescription?>()
        override fun onCreateSuccess(sdp: SessionDescription) {
            deferred.complete(sdp)
        }
        override fun onSetSuccess() {
            deferred.complete(null)
        }
        override fun onCreateFailure(error: String?) {
            deferred.completeExceptionally(IllegalStateException(error ?: "SDP create failed"))
        }
        override fun onSetFailure(error: String?) {
            deferred.completeExceptionally(IllegalStateException(error ?: "SDP set failed"))
        }
        suspend fun await(): SessionDescription? = withTimeout(SDP_TIMEOUT_MS) { deferred.await() }
    }

    companion object {
        private const val TAG = "AgclioSkydivePeer"
        private const val ICE_GATHER_TIMEOUT_MS = 5_000L
        private const val SDP_TIMEOUT_MS = 10_000L
        private const val MAX_DC_MESSAGE_BYTES = 65_536
        private val webrtcInitialized = AtomicBoolean(false)

        private fun ensureFactoryInitialized(appContext: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions(),
                )
            }
        }
    }
}
