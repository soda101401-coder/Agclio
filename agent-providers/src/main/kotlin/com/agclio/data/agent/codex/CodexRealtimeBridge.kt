package com.agclio.data.agent.codex

import com.agclio.core.voice.CodexRealtimeEvent
import com.agclio.core.voice.CodexRealtimeTransport
import com.agclio.data.audio.RealtimeWebRtcAudio
import com.agclio.data.local.RustCodexRuntime
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Same Rust app-server binding for account/read, signaling, events and stop. No credentials leave it. */
class CodexRealtimeBridge internal constructor(
    private val threadId: String,
    private val scope: CoroutineScope,
    override val usesPeerAudio: Boolean,
    private val rpc: suspend (String, JsonObject, Long) -> Unit,
    private val events: () -> Flow<CodexSocketEvent>,
    private val mediaFactory: ((String) -> Unit, (String) -> Unit) -> Media,
    private val mayStart: () -> Boolean = { true },
) : CodexRealtimeTransport {
    internal interface Media : AutoCloseable {
        suspend fun offer(): String
        suspend fun accept(answer: String)
        fun enable()
        fun mute(value: Boolean)
        fun send(message: String): Boolean
    }

    private var eventJob: Job? = null
    private var startDispatched = false
    @Volatile private var active = false
    @Volatile private var muted = false
    @Volatile private var media: Media? = null
    private val mediaReady = AtomicBoolean(false)
    private val responding = AtomicBoolean(false)

    override suspend fun start(onEvent: (CodexRealtimeEvent) -> Unit): Result<Unit> = runCatching {
        stop()
        active = true
        val opened = CompletableDeferred<Unit>()
        val nativeStarted = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<String>()
        val terminal = AtomicBoolean(false)
        fun finish(result: CodexRealtimeEvent, message: String) {
            if (!active || !terminal.compareAndSet(false, true)) return
            val failure = IllegalStateException(message)
            opened.completeExceptionally(failure)
            nativeStarted.completeExceptionally(failure)
            answer.completeExceptionally(failure)
            onEvent(result)
        }
        eventJob = scope.launch {
            try {
                events().collect { event ->
                    if (!active || terminal.get()) return@collect
                    when (event) {
                        is CodexSocketEvent.Frame -> handleFrame(
                            event.frame,
                            onReady = {
                                nativeStarted.complete(Unit)
                                if (!usesPeerAudio) onEvent(CodexRealtimeEvent.Started)
                            },
                            onAnswer = { answer.complete(it) },
                            onEvent = {
                                when (it) {
                                    is CodexRealtimeEvent.Error -> finish(it, it.message)
                                    is CodexRealtimeEvent.Closed -> finish(it, it.reason ?: "Codex voice ended.")
                                    else -> onEvent(it)
                                }
                            },
                        )
                        is CodexSocketEvent.Closed -> finish(
                            CodexRealtimeEvent.Closed("Codex voice event connection closed."),
                            "Codex voice event connection closed.",
                        )
                        CodexSocketEvent.Opened -> opened.complete(Unit)
                    }
                }
            } finally {
                finish(CodexRealtimeEvent.Closed(null), "Codex voice event connection closed.")
            }
        }
        // Prepare the local offer while the existing native event socket opens.
        // The start RPC still requires both, so SDP events cannot be lost.
        val peer = if (usesPeerAudio) mediaFactory(
            { event -> if (active && mediaReady.get() && !terminal.get()) mediaEvent(event, onEvent) },
            { error -> finish(CodexRealtimeEvent.Error(error), error) },
        ).also { media = it } else null
        val sdp = peer?.let { withContext(Dispatchers.IO) { it.offer() } }
        withTimeout(5_000) { opened.await() }
        check(!terminal.get()) { "Codex voice ended during connection." }
        check(mayStart()) { "The original voice conversation is no longer active." }
        startDispatched = true
        rpc("thread/realtime/start", codexVoiceStartParams(threadId, sdp), 20_000L)
        if (peer != null) {
            val remote = withTimeout(15_000) { answer.await() }
            peer.accept(remote)
            withTimeout(8_000) { nativeStarted.await() }
            check(!terminal.get()) { "Codex voice ended during connection." }
            check(mayStart()) { "The original voice conversation is no longer active." }
            peer.mute(muted)
            peer.enable()
            mediaReady.set(true)
            onEvent(CodexRealtimeEvent.Started)
        }
    }.onFailure {
        // A handshake timeout is a failed call, not cancellation of the user's enclosing call job.
        if (it is CancellationException && it !is kotlinx.coroutines.TimeoutCancellationException) throw it
    }.recoverCatching {
        if (it is kotlinx.coroutines.TimeoutCancellationException) error("Codex voice handshake timed out.")
        throw it
    }

    override suspend fun appendAudio(pcm24k: ByteArray) {
        if (!active || usesPeerAudio || pcm24k.isEmpty()) return
        val params = buildJsonObject {
            put("threadId", threadId)
            putJsonObject("audio") {
                put("data", Base64.getEncoder().encodeToString(pcm24k))
                put("sampleRate", 24_000)
                put("numChannels", 1)
                put("samplesPerChannel", pcm24k.size / 2)
            }
        }
        rpc("thread/realtime/appendAudio", params, 5_000L)
    }

    override fun setMuted(value: Boolean) {
        muted = value
        media?.mute(value)
    }

    override fun interruptOutput() {
        val peer = media ?: return
        if (responding.getAndSet(false)) peer.send("{\"type\":\"response.cancel\"}")
        peer.send("{\"type\":\"output_audio_buffer.clear\"}")
    }

    override suspend fun stop() {
        val shouldStop = startDispatched
        startDispatched = false
        active = false
        mediaReady.set(false)
        responding.set(false)
        eventJob?.cancel()
        eventJob = null
        media.also { media = null }?.close()
        if (shouldStop) {
            runCatching { rpc("thread/realtime/stop", buildJsonObject { put("threadId", threadId) }, 4_000L) }
        }
    }

    private fun mediaEvent(raw: String, onEvent: (CodexRealtimeEvent) -> Unit) {
        val event = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
        when (event.voiceString("type")) {
            "response.created" -> responding.set(true)
            "response.done" -> responding.set(false)
            "input_audio_buffer.speech_started" -> onEvent(CodexRealtimeEvent.PeerListening)
            "input_audio_buffer.speech_stopped" -> onEvent(CodexRealtimeEvent.PeerThinking)
            "output_audio_buffer.started" -> onEvent(CodexRealtimeEvent.PeerSpeaking)
            "output_audio_buffer.stopped", "output_audio_buffer.cleared" ->
                onEvent(CodexRealtimeEvent.PeerListening)
        }
    }

    private fun handleFrame(
        frame: JsonObject,
        onReady: () -> Unit,
        onAnswer: (String) -> Unit,
        onEvent: (CodexRealtimeEvent) -> Unit,
    ) {
        if (frame.voiceString("type") != "bridge_line") return
        val data = frame["data"] as? JsonObject ?: return
        val params = data["params"] as? JsonObject ?: return
        if (params.voiceString("threadId") != threadId) return
        when (data.voiceString("method")) {
            "thread/realtime/sdp" -> if (usesPeerAudio) {
                params.voiceString("sdp")?.takeIf { it.isNotBlank() }?.let(onAnswer)
            }
            "thread/realtime/started" -> onReady()
            "thread/realtime/outputAudio/delta" -> if (!usesPeerAudio) {
                val b64 = (params["audio"] as? JsonObject)?.voiceString("data").orEmpty()
                val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) onEvent(CodexRealtimeEvent.OutputAudioDelta(bytes))
            }
            "thread/realtime/transcript/delta" -> {
                val role = params.voiceString("role").orEmpty()
                params.voiceString("delta")?.takeIf { it.isNotEmpty() }?.let {
                    onEvent(CodexRealtimeEvent.TranscriptDelta(role, it))
                }
            }
            "thread/realtime/transcript/done" -> {
                val role = params.voiceString("role").orEmpty()
                params.voiceString("text")?.takeIf { it.isNotEmpty() }?.let {
                    onEvent(CodexRealtimeEvent.TranscriptDone(role, it))
                }
            }
            "thread/realtime/error" -> onEvent(CodexRealtimeEvent.Error(
                params.voiceString("message")?.take(400) ?: "Codex voice error.",
            ))
            "thread/realtime/closed" -> onEvent(CodexRealtimeEvent.Closed(params.voiceString("reason")?.take(200)))
        }
    }

    companion object {
        suspend fun bind(
            context: Context,
            target: CodexVoiceTarget,
            scope: CoroutineScope,
            hardwareAec: Boolean,
        ): CodexRealtimeTransport {
            check(target.isCurrent()) { "The original voice conversation is no longer active." }
            val client = target.client
            val binding = target.binding
            val account = client.readOnBinding(binding, "account/read", buildJsonObject {
                put("refreshToken", false)
            }, 8_000L) as? JsonObject
            check(target.isCurrent()) { "The original voice conversation is no longer active." }
            return CodexRealtimeBridge(
                target.threadId, scope, codexUsesPeerAudio(account),
                rpc = { method, params, timeout ->
                    client.rpc(method, params, timeout, binding).getOrThrow()
                },
                mayStart = target.isCurrent,
                events = { client.eventsOnBinding(-1L, binding) },
                mediaFactory = { onMessage, onFailure ->
                    val audio = RealtimeWebRtcAudio(context, hardwareAec, onMessage, onFailure)
                    object : Media {
                        override suspend fun offer() = audio.offer()
                        override suspend fun accept(answer: String) = audio.accept(answer)
                        override fun enable() = audio.startMedia()
                        override fun mute(value: Boolean) = audio.setMuted(value)
                        override fun send(message: String) = audio.sendEvent(message)
                        override fun close() = audio.close()
                    }
                },
            )
        }
    }
}

internal fun codexUsesPeerAudio(accountRead: JsonObject?): Boolean {
    val accountType = (accountRead?.get("account") as? JsonObject)?.voiceString("type")
    return when (accountType) {
        "chatgpt" -> true
        "apiKey" -> false
        null -> error("Sign in to Codex before starting native voice.")
        else -> error("Codex native voice is unavailable for this account type.")
    }
}

internal fun codexVoiceStartParams(threadId: String, offer: String?): JsonObject = buildJsonObject {
    put("threadId", threadId)
    put("outputModality", "audio")
    if (offer != null) put("version", "v3")
    putJsonObject("transport") {
        put("type", if (offer == null) "websocket" else "webrtc")
        if (offer != null) put("sdp", offer)
    }
}

private fun JsonObject.voiceString(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
