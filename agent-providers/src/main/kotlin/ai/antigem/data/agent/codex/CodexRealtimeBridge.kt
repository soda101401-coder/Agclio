package ai.antigem.data.agent.codex

import ai.antigem.core.voice.CodexRealtimeEvent
import ai.antigem.core.voice.CodexRealtimeTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
    private val scope: CoroutineScope
) : CodexRealtimeTransport {

    private var eventJob: Job? = null
    @Volatile
    private var active = false

    override suspend fun start(onEvent: (CodexRealtimeEvent) -> Unit): Result<Unit> {
        stop()
        active = true
        eventJob = scope.launch(Dispatchers.IO) {
            client.events(since = -1L).collect { ev ->
                if (!active) return@collect
                when (ev) {
                    is CodexSocketEvent.Frame -> handleFrame(ev.frame, onEvent)
                    is CodexSocketEvent.Closed -> if (active) {
                        onEvent(CodexRealtimeEvent.Closed(ev.error))
                    }
                    CodexSocketEvent.Opened -> Unit
                }
            }
        }
        val params = buildJsonObject {
            put("threadId", threadId)
            put("outputModality", "audio")
            putJsonObject("transport") {
                put("type", "websocket")
            }
        }
        val res = client.rpc("thread/realtime/start", params)
        if (res.isFailure) {
            stop()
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
        client.rpc("thread/realtime/appendAudio", params)
    }

    override suspend fun stop() {
        val wasActive = active
        active = false
        eventJob?.cancel()
        eventJob = null
        if (wasActive) {
            runCatching {
                client.rpc("thread/realtime/stop", buildJsonObject { put("threadId", threadId) })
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
