package com.agclio.core.voice

import com.agclio.data.local.SharedHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed interface ClaudeVoiceEvent {
    data class Partial(val text: String) : ClaudeVoiceEvent
    data class Endpoint(val text: String?) : ClaudeVoiceEvent
    data class Error(val message: String) : ClaudeVoiceEvent
}

/**
 * Claude Code native streaming dictation client (`wss://api.anthropic.com/api/ws/speech_to_text/voice_stream`).
 * Streams 16 kHz mono PCM16 frames upstream and receives cumulative transcript frames over the same socket.
 */
class ClaudeVoiceClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null
    private var keepAliveJob: Job? = null

    fun connect(
        accessToken: String,
        language: String,
        scope: CoroutineScope,
        onEvent: (ClaudeVoiceEvent) -> Unit,
        onClosed: () -> Unit = {}
    ) {
        disconnect()
        val request = buildWebSocketRequest(accessToken, language)
        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (webSocket !== this@ClaudeVoiceClient.webSocket) return
                    webSocket.send(KEEP_ALIVE_FRAME)
                    keepAliveJob?.cancel()
                    keepAliveJob = scope.launch(Dispatchers.IO) {
                        while (isActive && webSocket === this@ClaudeVoiceClient.webSocket) {
                            delay(KEEP_ALIVE_INTERVAL_MS)
                            if (!webSocket.send(KEEP_ALIVE_FRAME)) break
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (webSocket !== this@ClaudeVoiceClient.webSocket) return
                    parseServerFrame(text)?.let(onEvent)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== this@ClaudeVoiceClient.webSocket) return
                    stopKeepAlive()
                    val code = response?.code
                    val detail = if (code != null) "Claude voice rejected the connection (HTTP $code)."
                    else t.message?.takeIf { it.isNotBlank() } ?: "Claude voice connection failed."
                    onEvent(ClaudeVoiceEvent.Error(detail))
                    onClosed()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== this@ClaudeVoiceClient.webSocket) return
                    stopKeepAlive()
                    onClosed()
                }
            }
        )
    }

    fun sendAudioPcm(pcmBytes: ByteArray): Boolean {
        val ws = webSocket ?: return false
        if (pcmBytes.isEmpty()) return false
        return ws.send(pcmBytes.toByteString())
    }

    fun finish() {
        stopKeepAlive()
        webSocket?.send(CLOSE_STREAM_FRAME)
    }

    fun disconnect() {
        stopKeepAlive()
        val ws = webSocket
        webSocket = null
        ws?.cancel()
    }

    private fun stopKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = null
    }

    companion object {
        private const val ENDPOINT_HTTPS = "https://api.anthropic.com/api/ws/speech_to_text/voice_stream"
        private const val KEEP_ALIVE_FRAME = """{"type":"KeepAlive"}"""
        private const val CLOSE_STREAM_FRAME = """{"type":"CloseStream"}"""
        private const val KEEP_ALIVE_INTERVAL_MS = 8_000L

        private val json = Json { ignoreUnknownKeys = true }

        fun buildWebSocketUrl(language: String): String {
            val lang = language.trim().ifEmpty { Locale.getDefault().toLanguageTag().ifBlank { "en" } }
            val built = ENDPOINT_HTTPS.toHttpUrl().newBuilder()
                .addQueryParameter("encoding", "linear16")
                .addQueryParameter("sample_rate", "16000")
                .addQueryParameter("channels", "1")
                .addQueryParameter("endpointing_ms", "300")
                .addQueryParameter("utterance_end_ms", "1000")
                .addQueryParameter("language", lang)
                .addQueryParameter("use_conversation_engine", "true")
                .build()
                .toString()
            return "wss://" + built.removePrefix("https://")
        }

        fun buildWebSocketRequest(accessToken: String, language: String): Request =
            Request.Builder()
                .url(buildWebSocketUrl(language))
                .header("Authorization", "Bearer ${accessToken.trim()}")
                .header("x-app", "cli")
                .header("anthropic-client-platform", "android")
                .build()

        fun parseServerFrame(text: String): ClaudeVoiceEvent? {
            val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "TranscriptInterim", "TranscriptText" ->
                    ClaudeVoiceEvent.Partial(obj["data"]?.jsonPrimitive?.contentOrNull.orEmpty())
                "TranscriptEndpoint" ->
                    ClaudeVoiceEvent.Endpoint(obj["data"]?.jsonPrimitive?.contentOrNull)
                "TranscriptError", "error" -> {
                    val msg = obj["description"]?.jsonPrimitive?.contentOrNull
                        ?: obj["message"]?.jsonPrimitive?.contentOrNull
                        ?: "Claude transcription error."
                    ClaudeVoiceEvent.Error(msg)
                }
                else -> null
            }
        }

        private fun defaultHttpClient(): OkHttpClient = SharedHttpClient.root.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
