package ai.antigem.core.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

sealed interface RealtimeServerEvent {
    data object SessionReady : RealtimeServerEvent
    data object SpeechStarted : RealtimeServerEvent
    data object SpeechStopped : RealtimeServerEvent
    data class InputTranscriptCompleted(val transcript: String) : RealtimeServerEvent
    data class OutputAudioDelta(val pcm24k: ByteArray) : RealtimeServerEvent
    data class OutputTranscriptDelta(val delta: String) : RealtimeServerEvent
    data object ResponseDone : RealtimeServerEvent
    data class Error(val message: String) : RealtimeServerEvent
}

/**
 * GA OpenAI Realtime API WebSocket client (no OpenAI-Beta header).
 * Streams 24kHz PCM16 bidirectionally with server_vad and barge-in interruption support.
 */
class OpenAiRealtimeClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null

    fun connect(
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String,
        instructions: String,
        bargeInEnabled: Boolean,
        onEvent: (RealtimeServerEvent) -> Unit,
        onClosed: (String?) -> Unit = {}
    ) {
        disconnect()
        val request = buildWebSocketRequest(baseUrl = baseUrl, model = model, apiKey = apiKey)
        val sessionUpdatePayload = buildSessionUpdatePayload(
            voice = voice,
            instructions = instructions,
            bargeInEnabled = bargeInEnabled
        )

        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (webSocket !== this@OpenAiRealtimeClient.webSocket) return
                    webSocket.send(sessionUpdatePayload)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (webSocket !== this@OpenAiRealtimeClient.webSocket) return
                    parseServerEvent(text)?.let(onEvent)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== this@OpenAiRealtimeClient.webSocket) return
                    val detail = "Voice connection failed"
                    onEvent(RealtimeServerEvent.Error(detail))
                    onClosed(detail)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== this@OpenAiRealtimeClient.webSocket) return
                    onClosed("Voice connection closed")
                }
            }
        )
    }

    fun sendAudioPcm24k(pcmBytes: ByteArray): Boolean {
        val ws = webSocket ?: return false
        if (pcmBytes.isEmpty()) return false
        return ws.send(buildAudioAppendPayload(pcmBytes))
    }

    fun cancelResponse() {
        val ws = webSocket ?: return
        ws.send("""{"type":"response.cancel"}""")
        ws.send("""{"type":"output_audio_buffer.clear"}""")
    }

    fun disconnect() {
        val ws = webSocket
        webSocket = null
        ws?.cancel()
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun buildWebSocketUrl(baseUrl: String, model: String): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            require(cleanBase.startsWith("wss://")) { "Enter a secure WebSocket endpoint." }
            OpenAiAudioClient.normalizeBaseUrl("https://" + cleanBase.removePrefix("wss://"))
            val encodedModel = URLEncoder.encode(model.ifBlank { "gpt-realtime-2.1-mini" }, "UTF-8")
            val separator = if (cleanBase.contains('?')) '&' else '?'
            return "$cleanBase${separator}model=$encodedModel"
        }

        fun buildWebSocketRequest(baseUrl: String, model: String, apiKey: String): Request =
            Request.Builder()
                .url(buildWebSocketUrl(baseUrl, model))
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .build()

        fun buildSessionUpdatePayload(
            voice: String,
            instructions: String,
            bargeInEnabled: Boolean
        ): String {
            val root = buildJsonObject {
                put("type", "session.update")
                put("session", buildJsonObject {
                    put("type", "realtime")
                    put("output_modalities", buildJsonArray {
                        add(JsonPrimitive("audio"))
                    })
                    if (instructions.isNotBlank()) {
                        put("instructions", instructions.trim())
                    }
                    put("audio", buildJsonObject {
                        put("input", buildJsonObject {
                            put("format", buildJsonObject {
                                put("type", "audio/pcm")
                                put("rate", 24000)
                            })
                            put("transcription", buildJsonObject {
                                put("model", "gpt-4o-mini-transcribe")
                            })
                            put("turn_detection", buildJsonObject {
                                put("type", "server_vad")
                                put("create_response", true)
                                put("interrupt_response", bargeInEnabled)
                            })
                        })
                        put("output", buildJsonObject {
                            put("format", buildJsonObject {
                                put("type", "audio/pcm")
                                put("rate", 24000)
                            })
                            put("voice", voice.ifBlank { "marin" })
                        })
                    })
                })
            }
            return root.toString()
        }

        fun buildAudioAppendPayload(pcmBytes: ByteArray): String {
            val encoded = Base64.getEncoder().encodeToString(pcmBytes)
            return buildJsonObject {
                put("type", "input_audio_buffer.append")
                put("audio", encoded)
            }.toString()
        }

        fun parseServerEvent(rawJson: String): RealtimeServerEvent? {
            val obj: JsonObject = runCatching {
                json.parseToJsonElement(rawJson).jsonObject
            }.getOrNull() ?: return null

            return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "session.updated" -> RealtimeServerEvent.SessionReady
                "input_audio_buffer.speech_started" -> RealtimeServerEvent.SpeechStarted
                "input_audio_buffer.speech_stopped" -> RealtimeServerEvent.SpeechStopped
                "conversation.item.input_audio_transcription.completed" -> {
                    val transcript = obj["transcript"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    if (transcript.isNotEmpty()) {
                        RealtimeServerEvent.InputTranscriptCompleted(transcript)
                    } else {
                        null
                    }
                }

                "response.output_audio.delta", "response.audio.delta" -> {
                    val deltaB64 = obj["delta"]?.jsonPrimitive?.contentOrNull ?: return null
                    val decoded = runCatching { Base64.getDecoder().decode(deltaB64) }.getOrNull()
                        ?: return null
                    RealtimeServerEvent.OutputAudioDelta(decoded)
                }

                "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
                    val delta = obj["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (delta.isNotEmpty()) RealtimeServerEvent.OutputTranscriptDelta(delta) else null
                }

                "response.done" -> RealtimeServerEvent.ResponseDone
                "error" -> {
                    RealtimeServerEvent.Error("Realtime API error")
                }

                else -> null
            }
        }

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
