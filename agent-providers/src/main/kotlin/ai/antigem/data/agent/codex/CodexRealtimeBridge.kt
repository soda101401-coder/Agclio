package ai.antigem.data.agent.codex

import ai.antigem.core.voice.CodexRealtimeEvent
import ai.antigem.core.voice.CodexRealtimeTransport
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * Bridges Codex app-server experimental `thread/realtime` RPCs and notifications
 * onto [CodexRealtimeTransport] using an existing [CodexBridgeClient].
 */
class CodexRealtimeBridge(
    private val client: CodexBridgeClient,
    private val threadId: String,
    private val scope: CoroutineScope,
    private val binding: RustCodexRuntime.Binding
) : CodexRealtimeTransport {

    private var eventJob: Job? = null
    private var startDispatched = false
    @Volatile
    private var active = false

    override suspend fun start(onEvent: (CodexRealtimeEvent) -> Unit): Result<Unit> {
        stop()
        active = true
        val opened = CompletableDeferred<Boolean>()
        eventJob = scope.launch {
            try {
                client.eventsOnBinding(since = -1L, binding = binding).collect { ev ->
                    if (!active) return@collect
                    when (ev) {
                        is CodexSocketEvent.Frame -> handleFrame(ev.frame, onEvent)
                        is CodexSocketEvent.Closed -> if (active) {
                            onEvent(CodexRealtimeEvent.Closed(ev.error))
                        }
                        CodexSocketEvent.Opened -> opened.complete(true)
                    }
                }
            } finally {
                opened.complete(false)
                if (active && opened.await()) onEvent(CodexRealtimeEvent.Closed(null))
            }
        }
        if (withTimeoutOrNull(5_000L) { opened.await() } != true) {
            return Result.failure(IllegalStateException("Codex realtime event connection timed out."))
        }
        val params = buildJsonObject {
            put("threadId", threadId)
            put("outputModality", "audio")
            putJsonObject("transport") {
                put("type", "websocket")
            }
        }
        startDispatched = true
        val res = client.rpc("thread/realtime/start", params, timeoutMs = 15_000L, binding = binding)
        if (res.isFailure) {
            return Result.failure(res.exceptionOrNull() ?: IllegalStateException("Failed to start Codex realtime."))
        }
        return Result.success(Unit)
    }

    override suspend fun appendAudio(pcm24k: ByteArray) {
        if (!active || pcm24k.isEmpty()) return
        val encoded = Base64.getEncoder().encodeToString(pcm24k)
        val params = buildJsonObject {
            put("threadId", threadId)
            putJsonObject("audio") {
                put("data", encoded)
                put("sampleRate", SAMPLE_RATE)
                put("numChannels", 1)
                put("samplesPerChannel", pcm24k.size / 2)
            }
        }
        client.rpc("thread/realtime/appendAudio", params, timeoutMs = 5_000L, binding = binding)
    }

    override suspend fun stop() {
        val shouldStop = startDispatched
        startDispatched = false
        active = false
        eventJob?.cancel()
        eventJob = null
        if (shouldStop) {
            runCatching {
                client.rpc("thread/realtime/stop", buildJsonObject { put("threadId", threadId) },
                    timeoutMs = 4_000L, binding = binding)
            }
        }
    }

    private fun handleFrame(frame: JsonObject, onEvent: (CodexRealtimeEvent) -> Unit) {
        if (frame.str("type") != "bridge_line") return
        val data = frame.o("data") ?: return
        val method = data.str("method") ?: return
        if (!method.startsWith("thread/realtime/")) return
        val params = data.o("params") ?: return
        if (params.str("threadId") != threadId) return

        when (method) {
            "thread/realtime/started" -> onEvent(CodexRealtimeEvent.Started)
            "thread/realtime/outputAudio/delta" -> {
                val b64 = params.o("audio")?.str("data").orEmpty()
                if (b64.isNotEmpty()) {
                    val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        onEvent(CodexRealtimeEvent.OutputAudioDelta(bytes))
                    }
                }
            }
            "thread/realtime/transcript/delta" -> {
                val role = params.str("role").orEmpty()
                val delta = params.str("delta").orEmpty()
                if (delta.isNotEmpty()) onEvent(CodexRealtimeEvent.TranscriptDelta(role, delta))
            }
            "thread/realtime/transcript/done" -> {
                val role = params.str("role").orEmpty()
                val text = params.str("text").orEmpty()
                if (text.isNotEmpty()) onEvent(CodexRealtimeEvent.TranscriptDone(role, text))
            }
            "thread/realtime/error" -> {
                val msg = params.str("message") ?: "Codex realtime error."
                onEvent(CodexRealtimeEvent.Error(msg))
            }
            "thread/realtime/closed" -> {
                onEvent(CodexRealtimeEvent.Closed(params.str("reason")))
            }
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.o(key: String): JsonObject? =
        this[key] as? JsonObject

    companion object {
        const val SAMPLE_RATE = 24_000
    }
}
