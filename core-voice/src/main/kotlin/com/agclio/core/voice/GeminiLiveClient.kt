package com.agclio.core.voice

import com.agclio.data.local.SharedHttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.Base64
import java.util.concurrent.TimeUnit

sealed interface GeminiLiveEvent {
    data object SetupComplete : GeminiLiveEvent
    data object Interrupted : GeminiLiveEvent
    data object TurnComplete : GeminiLiveEvent
    data class InputTranscript(val text: String) : GeminiLiveEvent
    data class OutputTranscript(val text: String) : GeminiLiveEvent
    data class OutputAudioChunk(val pcm24k: ByteArray) : GeminiLiveEvent
    data class ToolCall(val id: String, val name: String, val instruction: String) : GeminiLiveEvent
    data class Error(val message: String) : GeminiLiveEvent
}

/**
 * Gemini Live API BidiGenerateContent WebSocket client.
 * Streams 16kHz PCM16 upstream via realtimeInput.audio and receives 24kHz PCM16 audio
 * plus barge-in interruption signals from serverContent.
 */
class GeminiLiveClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null

    fun connect(
        apiKey: String,
        model: String,
        voiceName: String,
        systemPrompt: String,
        bargeInEnabled: Boolean,
        enableAgentBridge: Boolean = false,
        onEvent: (GeminiLiveEvent) -> Unit,
        onClosed: (String?) -> Unit = {}
    ) {
        disconnect()
        val request = buildWebSocketRequest(apiKey)
        val setupPayload = buildSetupPayload(
            model = model,
            voiceName = voiceName,
            systemPrompt = systemPrompt,
            bargeInEnabled = bargeInEnabled,
            enableAgentBridge = enableAgentBridge
        )

        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (webSocket !== this@GeminiLiveClient.webSocket) return
                    webSocket.send(setupPayload)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (webSocket !== this@GeminiLiveClient.webSocket) return
                    parseServerMessage(text).forEach(onEvent)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (webSocket !== this@GeminiLiveClient.webSocket) return
                    parseServerMessage(bytes.utf8()).forEach(onEvent)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== this@GeminiLiveClient.webSocket) return
                    val code = response?.code
                    val detail = when {
                        code == 401 || code == 403 -> "Gemini Live authentication failed (HTTP $code). Check your API key."
                        code == 429 -> "Gemini Live quota or rate limit exceeded (HTTP 429)."
                        code != null -> "Gemini Live connection failed (HTTP $code)."
                        !t.message.isNullOrBlank() -> "Gemini Live connection failed: ${t.message}"
                        else -> "Voice connection failed"
                    }
                    onEvent(GeminiLiveEvent.Error(detail))
                    onClosed(detail)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== this@GeminiLiveClient.webSocket) return
                    onClosed(reason.ifBlank { "Voice connection closed" })
                }
            }
        )
    }

    fun sendAudioPcm16k(pcmBytes: ByteArray): Boolean {
        val ws = webSocket ?: return false
        if (pcmBytes.isEmpty()) return false
        return ws.send(buildRealtimeAudioPayload(pcmBytes))
    }

    fun sendToolResponse(callId: String, name: String, output: String): Boolean {
        val ws = webSocket ?: return false
        return ws.send(buildToolResponsePayload(callId, name, output))
    }

    fun disconnect() {
        val ws = webSocket
        webSocket = null
        ws?.cancel()
    }

    companion object {
        private const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        private val json = Json { ignoreUnknownKeys = true }

        fun buildWebSocketRequest(apiKey: String): Request =
            Request.Builder().url(ENDPOINT).header("x-goog-api-key", apiKey.trim()).build()

        fun buildSetupPayload(
            model: String,
            voiceName: String,
            systemPrompt: String,
            bargeInEnabled: Boolean = true,
            enableAgentBridge: Boolean = false
        ): String {
            val normalizedModel = model.trim().let {
                when {
                    it.isEmpty() -> "models/gemini-2.5-flash-native-audio-preview-12-2025"
                    it.startsWith("models/") -> it
                    else -> "models/$it"
                }
            }
            val activityHandling = if (bargeInEnabled) {
                "START_OF_ACTIVITY_INTERRUPTS"
            } else {
                "NO_INTERRUPTION"
            }

            return buildJsonObject {
                put("setup", buildJsonObject {
                    put("model", normalizedModel)
                    put("generationConfig", buildJsonObject {
                        put("responseModalities", buildJsonArray {
                            add(JsonPrimitive("AUDIO"))
                        })
                        put("speechConfig", buildJsonObject {
                            put("voiceConfig", buildJsonObject {
                                put("prebuiltVoiceConfig", buildJsonObject {
                                    put("voiceName", voiceName.ifBlank { "Puck" })
                                })
                            })
                        })
                    })
                    if (systemPrompt.isNotBlank()) {
                        put("systemInstruction", buildJsonObject {
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("text", systemPrompt.trim())
                                })
                            })
                        })
                    }
                    put("realtimeInputConfig", buildJsonObject {
                        put("automaticActivityDetection", buildJsonObject {
                            put("disabled", false)
                            put("silenceDurationMs", 450)
                        })
                        put("activityHandling", activityHandling)
                    })
                    put("inputAudioTranscription", buildJsonObject {})
                    put("outputAudioTranscription", buildJsonObject {})
                    if (enableAgentBridge) {
                        put("tools", buildJsonArray {
                            add(buildJsonObject {
                                put("functionDeclarations", buildJsonArray {
                                    add(buildJsonObject {
                                        put("name", AGENT_TASK_TOOL_NAME)
                                        put("description", AGENT_TASK_TOOL_DESCRIPTION)
                                        put("parameters", buildJsonObject {
                                            put("type", "OBJECT")
                                            put("properties", buildJsonObject {
                                                put("instruction", buildJsonObject {
                                                    put("type", "STRING")
                                                    put("description", "Clear, self-contained task for the agent, including phone, app, or workspace actions.")
                                                })
                                            })
                                            put("required", buildJsonArray { add(JsonPrimitive("instruction")) })
                                        })
                                    })
                                })
                            })
                        })
                    }
                })
            }.toString()
        }

        fun buildRealtimeAudioPayload(pcm16kBytes: ByteArray): String {
            val encoded = Base64.getEncoder().encodeToString(pcm16kBytes)
            return buildJsonObject {
                put("realtimeInput", buildJsonObject {
                    put("audio", buildJsonObject {
                        put("mimeType", "audio/pcm;rate=16000")
                        put("data", encoded)
                    })
                })
            }.toString()
        }

        fun buildToolResponsePayload(callId: String, name: String, output: String): String =
            buildJsonObject {
                put("toolResponse", buildJsonObject {
                    put("functionResponses", buildJsonArray {
                        add(buildJsonObject {
                            put("id", callId)
                            put("name", name)
                            put("response", buildJsonObject {
                                put("result", output)
                            })
                        })
                    })
                })
            }.toString()

        fun parseServerMessage(rawJson: String): List<GeminiLiveEvent> {
            val root: JsonObject = runCatching {
                json.parseToJsonElement(rawJson).jsonObject
            }.getOrNull() ?: return emptyList()

            if (root.containsKey("error")) {
                val errMsg = (root["error"] as? JsonObject)
                    ?.get("message")?.jsonPrimitive?.contentOrNull
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Gemini Live API error"
                return listOf(GeminiLiveEvent.Error(errMsg))
            }
            val events = mutableListOf<GeminiLiveEvent>()
            if (root.containsKey("setupComplete")) {
                events.add(GeminiLiveEvent.SetupComplete)
            }

            val functionCalls = root["toolCall"]?.jsonObject?.get("functionCalls")?.jsonArray
            functionCalls?.forEach { el ->
                val call = el.jsonObject
                val id = call["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val name = call["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val instruction = call["args"]?.jsonObject?.get("instruction")?.jsonPrimitive?.contentOrNull.orEmpty()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    events.add(GeminiLiveEvent.ToolCall(id, name, instruction))
                }
            }

            val serverContent = root["serverContent"]?.jsonObject ?: return events

            if (serverContent["interrupted"]?.jsonPrimitive?.booleanOrNull == true) {
                events.add(GeminiLiveEvent.Interrupted)
            }

            val inputText = serverContent["inputTranscription"]
                ?.jsonObject
                ?.get("text")
                ?.jsonPrimitive
                ?.contentOrNull
            if (!inputText.isNullOrEmpty()) {
                events.add(GeminiLiveEvent.InputTranscript(inputText))
            }

            val outputText = serverContent["outputTranscription"]
                ?.jsonObject
                ?.get("text")
                ?.jsonPrimitive
                ?.contentOrNull
            if (!outputText.isNullOrEmpty()) {
                events.add(GeminiLiveEvent.OutputTranscript(outputText))
            }

            val parts = serverContent["modelTurn"]?.jsonObject?.get("parts")?.jsonArray
            parts?.forEach { partElement ->
                val inlineData = partElement.jsonObject["inlineData"]?.jsonObject ?: return@forEach
                val mime = inlineData["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val data = inlineData["data"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                if (mime.startsWith("audio/pcm", ignoreCase = true)) {
                    runCatching { Base64.getDecoder().decode(data) }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { events.add(GeminiLiveEvent.OutputAudioChunk(it)) }
                }
            }

            if (serverContent["turnComplete"]?.jsonPrimitive?.booleanOrNull == true) {
                events.add(GeminiLiveEvent.TurnComplete)
            }

            return events
        }

        private fun defaultHttpClient(): OkHttpClient = SharedHttpClient.root.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
