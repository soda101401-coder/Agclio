package ai.antigem.core.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class AgyVoiceTarget(
    val hubUrl: String,
    val conversationId: String,
    val planModelNumber: Int = 0,
    val voiceName: String = VoiceSettings.DEFAULT_AGY_VOICE,
    val acceptLanguage: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isCurrent: () -> Boolean = { true },
)

enum class AgyVoiceState(val wireValue: Int) {
    UNSPECIFIED(0),
    STARTING(1),
    LISTENING(2),
    RETRYING(3),
    STOPPING(4),
    FAILED(5);

    companion object {
        fun fromWire(value: Int): AgyVoiceState = entries.firstOrNull { it.wireValue == value } ?: UNSPECIFIED
    }
}

/**
 * Failure categories for AGY native voice & dictation.
 *
 * Wire values 0..9 match `exa.remote_agent_proxy_pb.VoiceServerMessage.SessionStatus.FailureReason`
 * from `agy` 1.5+ / 1.6.0 verbatim so transient retry reasons (`SERVER_UNAVAILABLE`, `THROTTLED`,
 * `SETUP_STALLED`, `CONNECTION_FAILED`, `TIMEOUT`, `OTHER`, `VOICE_STALLED`) are never misread
 * as permanent failures during `RETRYING`.
 *
 * Negative values represent client-side transport, pre-check, or dictation-only categories.
 */
enum class AgyVoiceFailureReason(val wireValue: Int, val isPermanent: Boolean) {
    UNSPECIFIED(0, false),
    SERVER_UNAVAILABLE(1, false),
    THROTTLED(2, false),
    SETUP_STALLED(3, false),
    CONNECTION_FAILED(4, false),
    ACCESS_DENIED(5, true),
    TIMEOUT(6, false),
    OTHER(7, false),
    VOICE_STALLED(8, false),
    CONVERSATION_GONE(9, true),

    // Client-side / HTTP / dictation categories (never collide with wire values 0..9)
    NETWORK_OR_PROXY(-1, false),
    QUOTA_EXCEEDED(-2, true),
    ACTIVE_STREAM_LIMIT(-3, false),
    MODEL_UNAVAILABLE(-4, true),
    CLOUD_CHAT_UNSUPPORTED(-5, true),
    HUB_VOICE_UNAVAILABLE(-6, true);

    companion object {
        fun fromWire(value: Int): AgyVoiceFailureReason =
            if (value >= 0) entries.firstOrNull { it.wireValue == value } ?: UNSPECIFIED
            else UNSPECIFIED
    }
}

sealed interface AgyVoiceHealth {
    data object Ready : AgyVoiceHealth
    data object Missing : AgyVoiceHealth
    data class Unreachable(val message: String) : AgyVoiceHealth
    data class Busy(val httpCode: Int) : AgyVoiceHealth
}

sealed interface AgyVoiceEvent {
    data class OutputAudioChunk(val pcm24k: ByteArray) : AgyVoiceEvent
    data class Status(
        val state: AgyVoiceState,
        val failureReason: Int = 0,
        val message: String = "",
        val cascadeId: String = "",
        val attempt: Int = 0,
        val maxAttempts: Int = 0,
        val failureKind: AgyVoiceFailureReason = AgyVoiceClient.classifyFailure(
            failureReason = failureReason,
            rawMessage = message
        )
    ) : AgyVoiceEvent {
        fun userFacingError(locale: Locale = Locale.getDefault()): String =
            AgyVoiceClient.formatFailureMessage(
                reason = failureKind,
                rawMessage = message,
                locale = locale
            )
    }

    data class OutputTranscript(val text: String, val seq: Int) : AgyVoiceEvent
    data class InputTranscript(val text: String, val seq: Int, val interim: Boolean) : AgyVoiceEvent
    data object ClearAudio : AgyVoiceEvent
    data class Error(
        val message: String,
        val failureKind: AgyVoiceFailureReason = AgyVoiceFailureReason.UNSPECIFIED,
        val isPermanent: Boolean = failureKind.isPermanent
    ) : AgyVoiceEvent
}

/**
 * Antigravity (AGY) Hub native voice WebSocket client (`jetski-voice-proto`, `agy` 1.5+ / 1.6.0).
 * Streams 16-bit mono PCM upstream (`VoiceClientMessage.mic_audio`) and receives
 * 24 kHz mono PCM, transcripts, barge-in (`ClearAudio`) and session status frames
 * (`VoiceServerMessage`) defined in `exa.remote_agent_proxy_pb`.
 */
class AgyVoiceClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null

    /**
     * Checks `GET /voice/health` before opening `/voice/ws`, polling briefly on HTTP 503 while
     * the AGY Hub voice proxy warms up (matching Antigravity desktop and AntiGem).
     */
    suspend fun checkHealth(
        target: AgyVoiceTarget,
        maxAttempts: Int = 12,
        retryDelayMs: Long = 1_000L
    ): AgyVoiceHealth = withContext(Dispatchers.IO) {
        val request = runCatching { buildHealthRequest(target) }
            .getOrElse { return@withContext AgyVoiceHealth.Unreachable(it.message ?: "Invalid Hub URL") }
        val baseClient = clientForHost(request.url.host)
        val healthClient = baseClient.newBuilder()
            .callTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
        repeat(maxAttempts.coerceAtLeast(1)) { attempt ->
            val result = runCatching {
                healthClient.newCall(request).execute().use { it.code }
            }
            val code = result.getOrElse { err ->
                return@withContext AgyVoiceHealth.Unreachable(err.message ?: err.javaClass.simpleName)
            }
            when (code) {
                200 -> return@withContext AgyVoiceHealth.Ready
                404 -> return@withContext AgyVoiceHealth.Missing
                503 -> if (attempt + 1 < maxAttempts) {
                    val delayMs = when (attempt) {
                        0 -> 300L
                        1 -> 450L
                        2 -> 650L
                        else -> retryDelayMs
                    }
                    delay(delayMs)
                }
                else -> return@withContext AgyVoiceHealth.Busy(code)
            }
        }
        AgyVoiceHealth.Busy(503)
    }

    /**
     * Performs a single lightweight `GET /voice/health` check with a 4s timeout to silently
     * warm up the AGY Hub voice proxy in the background. Returns `true` only on HTTP 200.
     */
    suspend fun prewarmHealth(target: AgyVoiceTarget): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val request = buildHealthRequest(target)
            val baseClient = clientForHost(request.url.host)
            val healthClient = baseClient.newBuilder()
                .callTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
            healthClient.newCall(request).execute().use { it.code == 200 }
        }.getOrDefault(false)
    }

    fun connect(
        target: AgyVoiceTarget,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        onOpen: () -> Unit = {},
        onEvent: (AgyVoiceEvent) -> Unit,
        onClosed: (String?) -> Unit = {}
    ) {
        disconnect()
        val request = buildWebSocketRequest(target, sampleRate)
        val client = clientForHost(request.url.host)
        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (webSocket !== this@AgyVoiceClient.webSocket) return
                    onOpen()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (webSocket !== this@AgyVoiceClient.webSocket) return
                    parseServerMessage(bytes.toByteArray()).forEach(onEvent)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== this@AgyVoiceClient.webSocket) return
                    val code = response?.code
                    val bodySnippet = runCatching { response?.body?.string()?.trim()?.take(512) }.getOrNull().orEmpty()
                    val rawDetail = bodySnippet.ifBlank { t.message.orEmpty() }
                    val kind = classifyFailure(
                        failureReason = 0,
                        rawMessage = rawDetail,
                        httpCode = code,
                        throwable = t
                    )
                    val detail = formatFailureMessage(
                        reason = kind,
                        rawMessage = rawDetail,
                        httpCode = code,
                        throwable = t
                    )
                    onEvent(AgyVoiceEvent.Error(detail, kind, kind.isPermanent))
                    onClosed(detail)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== this@AgyVoiceClient.webSocket) return
                    val msg = if (reason.isNotBlank()) {
                        val kind = classifyFailure(0, reason)
                        formatFailureMessage(kind, reason)
                    } else {
                        if (isChinese(Locale.getDefault())) "AGY 语音连接已关闭。" else "AGY voice connection closed."
                    }
                    onClosed("$msg (WS $code)")
                }
            }
        )
    }

    internal fun fetchVoicePreview(target: AgyVoiceTarget, voice: String): ByteArray {
        check(target.isCurrent()) { "The original AGY voice connection is no longer active." }
        val request = buildVoicePreviewRequest(target, voice)
        val client = clientForHost(request.url.host).newBuilder()
            .followRedirects(false).followSslRedirects(false).build()
        return client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "AGY voice sample unavailable (HTTP ${response.code})." }
            val body = checkNotNull(response.body)
            val out = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(out.size() + count <= 2 * 1024 * 1024) { "AGY voice sample is too large." }
                    out.write(buffer, 0, count)
                }
            }
            check(out.size() > 0 && target.isCurrent()) { "AGY voice sample unavailable." }
            out.toByteArray()
        }
    }

    fun sendAudioPcm(pcmBytes: ByteArray): Boolean {
        val ws = webSocket ?: return false
        if (pcmBytes.isEmpty()) return false
        return ws.send(encodeMicAudio(pcmBytes))
    }

    fun disconnect() {
        val ws = webSocket
        webSocket = null
        ws?.cancel()
    }

    private fun clientForHost(host: String): OkHttpClient =
        if (isLoopbackHost(host)) httpClient.newBuilder().proxy(Proxy.NO_PROXY).build()
        else httpClient

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val SUBPROTOCOL = "jetski-voice-proto"

        private const val WIRE_VARINT = 0
        private const val WIRE_FIXED64 = 1
        private const val WIRE_LEN = 2
        private const val WIRE_FIXED32 = 5

        /**
         * Ensures the voice parameter sent to `/voice/ws` is a valid AGY voice name.
         * Legacy Gemini Live names (e.g. "Puck", "Aoede") or blanks are normalized to `Fola`.
         */
        fun sanitizeVoiceName(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return VoiceSettings.DEFAULT_AGY_VOICE
            return VoiceSettings.AGY_OFFICIAL_VOICES.firstOrNull { it.equals(trimmed, ignoreCase = true) }
                ?: VoiceSettings.DEFAULT_AGY_VOICE
        }

        /** Builds an HTTP `Accept-Language` header matching how AGY Hub selects spoken language. */
        fun buildAcceptLanguage(configuredLanguage: String?, fallbackLocale: Locale = Locale.getDefault()): String {
            val tag = configuredLanguage?.trim().orEmpty()
            if (tag.isNotEmpty() && !tag.equals("auto", ignoreCase = true)) {
                return if (tag.startsWith("en", ignoreCase = true)) tag else "$tag,en;q=0.5"
            }
            val localeTag = fallbackLocale.toLanguageTag().takeIf { it.isNotBlank() && it != "und" } ?: "en-US"
            return if (localeTag.startsWith("en", ignoreCase = true)) localeTag else "$localeTag,en;q=0.5"
        }

        fun buildHealthUrl(target: AgyVoiceTarget): String {
            val parsed = parseHttpBaseUrl(target.hubUrl)
            return parsed.newBuilder()
                .encodedPath("/voice/health")
                .query(null)
                .build()
                .toString()
        }

        fun buildHealthRequest(target: AgyVoiceTarget): Request {
            val url = buildHealthUrl(target)
            return Request.Builder()
                .url(url)
                .get()
                .applyHubHeaders(target.headers)
                .build()
        }

        fun buildWebSocketUrl(target: AgyVoiceTarget, sampleRate: Int = DEFAULT_SAMPLE_RATE): String {
            val parsed = parseHttpBaseUrl(target.hubUrl)
            val voice = sanitizeVoiceName(target.voiceName)
            val built = parsed.newBuilder()
                .encodedPath("/voice/ws")
                .query(null)
                .addQueryParameter("conversation_id", target.conversationId.trim())
                .addQueryParameter("plan_model", target.planModelNumber.coerceAtLeast(0).toString())
                .addQueryParameter("sample_rate", sampleRate.toString())
                .addQueryParameter("voice", voice)
                .build()
                .toString()
            return when {
                built.startsWith("https://") -> "wss://" + built.substring(8)
                built.startsWith("http://") -> "ws://" + built.substring(7)
                else -> built
            }
        }

        internal fun buildVoicePreviewRequest(target: AgyVoiceTarget, voice: String): Request {
            val name = sanitizeVoiceName(voice).lowercase(Locale.ROOT)
            val url = parseHttpBaseUrl(target.hubUrl).newBuilder()
                .encodedPath("/voices/${name}_1.mp3").query(null).build()
            return Request.Builder().url(url).applyHubHeaders(target.headers).build()
        }

        fun buildWebSocketRequest(target: AgyVoiceTarget, sampleRate: Int = DEFAULT_SAMPLE_RATE): Request {
            val wsUrl = buildWebSocketUrl(target, sampleRate)
            val acceptLang = target.acceptLanguage.trim().ifEmpty { buildAcceptLanguage(null) }
            return Request.Builder()
                .url(wsUrl)
                .header("Sec-WebSocket-Protocol", SUBPROTOCOL)
                .header("Accept-Language", acceptLang)
                .applyHubHeaders(target.headers)
                .build()
        }

        private fun parseHttpBaseUrl(rawHubUrl: String): okhttp3.HttpUrl {
            val raw = rawHubUrl.trim().trimEnd('/')
            val httpEquivalent = when {
                raw.startsWith("wss://", ignoreCase = true) -> "https://" + raw.substring(6)
                raw.startsWith("ws://", ignoreCase = true) -> "http://" + raw.substring(5)
                else -> raw
            }
            return httpEquivalent.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid AGY Hub URL.")
        }

        private fun Request.Builder.applyHubHeaders(headers: Map<String, String>): Request.Builder {
            if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                header("User-Agent", "antiGem-Android-Native")
            }
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) header(name, value)
            }
            return this
        }

        fun encodeMicAudio(pcmBytes: ByteArray): ByteString {
            val out = ByteArrayOutputStream(pcmBytes.size + 8)
            writeVarint(out, (2L shl 3) or WIRE_LEN.toLong())
            writeVarint(out, pcmBytes.size.toLong())
            out.write(pcmBytes)
            return out.toByteArray().toByteString()
        }

        fun parseServerMessage(bytes: ByteArray): List<AgyVoiceEvent> {
            val events = mutableListOf<AgyVoiceEvent>()
            val reader = ProtoReader(bytes, 0, bytes.size)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint() ?: break
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (wireType) {
                    WIRE_LEN -> {
                        val slice = reader.readLengthDelimited() ?: break
                        when (field) {
                            1 -> events += AgyVoiceEvent.OutputAudioChunk(
                                bytes.copyOfRange(slice.start, slice.end)
                            )
                            2 -> parseSessionStatus(bytes, slice.start, slice.end)?.let(events::add)
                            7 -> parseVoiceTranscript(bytes, slice.start, slice.end)?.let(events::add)
                            8 -> parseUserSpeech(bytes, slice.start, slice.end)?.let(events::add)
                            9 -> events += AgyVoiceEvent.ClearAudio
                        }
                    }
                    else -> if (!reader.skip(wireType)) break
                }
            }
            return events
        }

        /**
         * Classifies an AGY voice/dictation failure from structured proto `failureReason`,
         * raw server/gRPC message, HTTP status code, and/or transport [Throwable].
         */
        fun classifyFailure(
            failureReason: Int = 0,
            rawMessage: String = "",
            httpCode: Int? = null,
            throwable: Throwable? = null
        ): AgyVoiceFailureReason {
            val text = buildString {
                if (rawMessage.isNotBlank()) append(rawMessage)
                var cur = throwable
                var depth = 0
                while (cur != null && depth < 4) {
                    if (isNotEmpty()) append(' ')
                    append(cur.javaClass.simpleName)
                    cur.message?.let { append(' ').append(it) }
                    cur = cur.cause
                    depth++
                }
            }.lowercase(Locale.ROOT)

            // 1. Structured wire failure_reason enum (exact match to Voice.proto 1..9).
            val fromWire = AgyVoiceFailureReason.fromWire(failureReason)
            if (fromWire != AgyVoiceFailureReason.UNSPECIFIED) return fromWire

            // 2. Explicit message/exception signals.
            when {
                containsAny(text, "cloud_chat_no_voice", "cloud chat", "云端对话不支持") ->
                    return AgyVoiceFailureReason.CLOUD_CHAT_UNSUPPORTED
                containsAny(text, "active stream", "active_stream", "concurrent stream", "too many streams", "stream limit", "session limit") ->
                    return AgyVoiceFailureReason.ACTIVE_STREAM_LIMIT
                containsAny(text, "no dictation model", "dictation not available", "voice not enabled", "not enabled for", "gemini_api_key", "api key mode", "unimplemented") ->
                    return AgyVoiceFailureReason.MODEL_UNAVAILABLE
                containsAny(text, "resource_exhausted", "quota", "billing", "ai credit", "credits exhausted", "daily limit", "rate limit", "too many requests") ->
                    return AgyVoiceFailureReason.QUOTA_EXCEEDED
                containsAny(text, "high demand", "overloaded", "capacity", "unavailable", "deadline_exceeded", "temporarily unavailable") ->
                    return AgyVoiceFailureReason.SERVER_UNAVAILABLE
                containsAny(text, "permission_denied", "unauthenticated", "unauthorized", "forbidden", "csrf", "not logged in", "sign in", "invalid token", "access_denied") ->
                    return AgyVoiceFailureReason.ACCESS_DENIED
                containsAny(text, "not_found", "trajectory not found", "cascade not found", "conversation not found", "conversation_gone") ->
                    return AgyVoiceFailureReason.CONVERSATION_GONE
                isProxyOrTlsThrowable(throwable) || containsAny(
                    text,
                    "ssl", "tls", "certificate", "certpath", "handshake", "proxy", "http/2", "http2",
                    "alpn", "goaway", "protocol_error", "streamreset", "failed to connect", "connection refused",
                    "unknownhost", "unable to resolve host", "timeout", "timed out", "unexpected end of stream"
                ) -> return AgyVoiceFailureReason.NETWORK_OR_PROXY
            }

            // 3. HTTP status code fallback.
            return when (httpCode) {
                401, 403 -> AgyVoiceFailureReason.ACCESS_DENIED
                404 -> AgyVoiceFailureReason.CONVERSATION_GONE
                407, 426 -> AgyVoiceFailureReason.NETWORK_OR_PROXY
                429 -> AgyVoiceFailureReason.THROTTLED
                502, 503, 504 -> AgyVoiceFailureReason.SERVER_UNAVAILABLE
                in 500..599 -> AgyVoiceFailureReason.OTHER
                else -> AgyVoiceFailureReason.UNSPECIFIED
            }
        }

        /**
         * Formats an actionable user-facing error message in Chinese or English, preserving
         * concrete diagnostic context (such as HTTP code or server detail) when available.
         */
        fun formatFailureMessage(
            reason: AgyVoiceFailureReason,
            rawMessage: String = "",
            httpCode: Int? = null,
            throwable: Throwable? = null,
            locale: Locale = Locale.getDefault()
        ): String {
            val resolved = if (reason != AgyVoiceFailureReason.UNSPECIFIED) {
                reason
            } else {
                classifyFailure(0, rawMessage, httpCode, throwable)
            }
            val zh = isChinese(locale)
            val base = when (resolved) {
                AgyVoiceFailureReason.CLOUD_CHAT_UNSUPPORTED -> if (zh) {
                    "AGY 原生语音通话暂不支持云端项目对话，请切到本地项目对话，或改用听写与级联语音。"
                } else {
                    "AGY native voice calls are only supported on local project chats, not cloud chats."
                }
                AgyVoiceFailureReason.HUB_VOICE_UNAVAILABLE -> if (zh) {
                    "当前 AGY Hub 未暴露原生语音接口（/voice/health 返回 404），请确认 agy 版本 ≥ 1.5 且 Hub 运行正常。"
                } else {
                    "This AGY Hub does not expose native voice (/voice/health returned 404). Make sure agy is 1.5+ and running."
                }
                AgyVoiceFailureReason.NETWORK_OR_PROXY -> if (zh) {
                    "语音连接受阻（可能是代理、TLS 检查拦截或无法连上 AGY Hub）。请检查代理/VPN 设置或确认 Hub 正在运行。"
                } else {
                    "Voice connection was blocked (proxy, TLS inspection, or AGY Hub unreachable). Check proxy/VPN settings or verify the Hub is running."
                }
                AgyVoiceFailureReason.QUOTA_EXCEEDED -> if (zh) {
                    "当前账号的语音配额或账单额度已用尽，请检查套餐与额度状态，或稍后再试。"
                } else {
                    "Voice quota or billing limits have been reached for this account. Check your plan/credits or try again later."
                }
                AgyVoiceFailureReason.THROTTLED -> if (zh) {
                    "当前语音请求过于频繁或触发限流，请稍后再试。"
                } else {
                    "Too many voice requests right now. Please wait a moment and try again."
                }
                AgyVoiceFailureReason.SERVER_UNAVAILABLE -> if (zh) {
                    "AGY 语音服务暂时不可用或负载较高，请稍后重试。"
                } else {
                    "The AGY voice service is temporarily unavailable or overloaded. Please try again shortly."
                }
                AgyVoiceFailureReason.SETUP_STALLED -> if (zh) {
                    "AGY 语音助手启动超时，请重试或检查网络连接。"
                } else {
                    "The AGY voice agent did not finish starting in time. Please try again."
                }
                AgyVoiceFailureReason.CONNECTION_FAILED -> if (zh) {
                    "与 AGY 语音服务的连接中断，请检查网络后重试。"
                } else {
                    "Lost connection to the AGY voice service. Check your network and try again."
                }
                AgyVoiceFailureReason.TIMEOUT -> if (zh) {
                    "AGY 语音通话超时，请重新发起。"
                } else {
                    "The AGY voice call timed out. Please start again."
                }
                AgyVoiceFailureReason.VOICE_STALLED -> if (zh) {
                    "AGY 语音助手停止响应，请重试。"
                } else {
                    "The AGY voice agent stopped responding. Please try again."
                }
                AgyVoiceFailureReason.ACTIVE_STREAM_LIMIT -> if (zh) {
                    "当前账号同时开启的语音流已达上限，请先关闭其他设备或窗口中的语音会话后重试。"
                } else {
                    "Active voice stream limit reached. Close other active voice sessions on this account and try again."
                }
                AgyVoiceFailureReason.ACCESS_DENIED -> if (zh) {
                    "当前 AGY 账号无原生语音权限或认证已失效，请重新登录 AGY 账号后重试。"
                } else {
                    "This AGY account cannot use native voice or authentication expired. Sign in to AGY again and retry."
                }
                AgyVoiceFailureReason.MODEL_UNAVAILABLE -> if (zh) {
                    "当前账号未启用 AGY 语音/听写模型，或当前连接方式不支持该功能。"
                } else {
                    "No AGY voice or dictation models are enabled for this account or connection mode."
                }
                AgyVoiceFailureReason.CONVERSATION_GONE -> if (zh) {
                    "当前 AGY 对话尚未在 Hub 就绪或已不存在（云端对话不支持原生语音），请打开或新建本地 AGY 对话后重试。"
                } else {
                    "This AGY conversation is not available on the Hub for native voice (cloud chats are unsupported). Open a local AGY chat and try again."
                }
                AgyVoiceFailureReason.OTHER, AgyVoiceFailureReason.UNSPECIFIED -> {
                    if (zh) {
                        "AGY 语音会话连接失败，请检查 Hub 状态与网络连接后重试。"
                    } else {
                        "AGY voice session failed. Check your Hub status and network connection, then try again."
                    }
                }
            }
            // The body is used for classification only. It may contain credentials or
            // private provider output; keep the actionable native class and HTTP status.
            val diagnostic = listOfNotNull(
                httpCode?.let { "HTTP $it" }, resolved.name,
                throwable?.javaClass?.simpleName
            ).distinct().joinToString(" · ")
            return "$base ($diagnostic)"
        }

        /**
         * Determines whether AGY Hub native dictation should be exposed for the active account.
         * Supports both consumer and Business/Enterprise-licensed accounts (Antigravity CLI v1.6.0+),
         * and hides AGY native dictation when unauthenticated, offline, API-key-only, or when no
         * dictation-capable models are enabled on the account.
         */
        fun isAgyDictationAvailable(
            isLoggedIn: Boolean,
            isOffline: Boolean,
            teamsTier: String = "",
            userTier: String = "",
            planName: String = "",
            enabledModelIds: List<String> = emptyList(),
            modelsLoaded: Boolean = false,
            isApiKeyOnly: Boolean = false
        ): Boolean {
            if (isApiKeyOnly || !isLoggedIn || isOffline) return false
            if (!modelsLoaded) return true
            if (enabledModelIds.isEmpty()) return false
            return enabledModelIds.any { id ->
                val lower = id.lowercase(Locale.ROOT)
                containsAny(lower, "gemini", "flash", "pro", "audio", "speech", "transcribe", "chirp", "usm", "voice")
            }
        }

        private fun isProxyOrTlsThrowable(t: Throwable?): Boolean {
            var cur = t
            var depth = 0
            while (cur != null && depth < 4) {
                if (cur is SSLException ||
                    cur is ConnectException ||
                    cur is UnknownHostException ||
                    cur is SocketTimeoutException ||
                    cur.javaClass.simpleName.contains("StreamReset", ignoreCase = true) ||
                    cur.javaClass.simpleName.contains("CertPath", ignoreCase = true)
                ) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        private fun containsAny(haystack: String, vararg needles: String): Boolean =
            needles.any { haystack.contains(it) }

        private fun isChinese(locale: Locale): Boolean =
            locale.language.equals("zh", ignoreCase = true)

        private fun parseSessionStatus(bytes: ByteArray, start: Int, end: Int): AgyVoiceEvent.Status? {
            val reader = ProtoReader(bytes, start, end)
            var state = AgyVoiceState.UNSPECIFIED
            var failureReason = 0
            var message = ""
            var attempt = 0
            var maxAttempts = 0
            var cascadeId = ""
            while (reader.hasRemaining()) {
                val tag = reader.readVarint() ?: break
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when {
                    field == 1 && wireType == WIRE_VARINT ->
                        state = AgyVoiceState.fromWire((reader.readVarint() ?: break).toInt())
                    field == 2 && wireType == WIRE_VARINT ->
                        failureReason = (reader.readVarint() ?: break).toInt()
                    field == 3 && wireType == WIRE_LEN ->
                        message = reader.readString() ?: break
                    field == 4 && wireType == WIRE_VARINT ->
                        attempt = (reader.readVarint() ?: break).toInt()
                    field == 5 && wireType == WIRE_VARINT ->
                        maxAttempts = (reader.readVarint() ?: break).toInt()
                    field == 6 && wireType == WIRE_LEN ->
                        cascadeId = reader.readString() ?: break
                    else -> if (!reader.skip(wireType)) break
                }
            }
            val kind = classifyFailure(failureReason = failureReason, rawMessage = message)
            return AgyVoiceEvent.Status(state, failureReason, message, cascadeId, attempt, maxAttempts, kind)
        }

        private fun parseVoiceTranscript(bytes: ByteArray, start: Int, end: Int): AgyVoiceEvent.OutputTranscript? {
            val reader = ProtoReader(bytes, start, end)
            var text = ""
            var seq = 0
            while (reader.hasRemaining()) {
                val tag = reader.readVarint() ?: break
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when {
                    field == 1 && wireType == WIRE_LEN -> text = reader.readString() ?: break
                    field == 2 && wireType == WIRE_VARINT -> seq = (reader.readVarint() ?: break).toInt()
                    else -> if (!reader.skip(wireType)) break
                }
            }
            return if (text.isNotEmpty()) AgyVoiceEvent.OutputTranscript(text, seq) else null
        }

        private fun parseUserSpeech(bytes: ByteArray, start: Int, end: Int): AgyVoiceEvent.InputTranscript? {
            val reader = ProtoReader(bytes, start, end)
            var text = ""
            var seq = 0
            var interim = false
            while (reader.hasRemaining()) {
                val tag = reader.readVarint() ?: break
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when {
                    field == 1 && wireType == WIRE_LEN -> text = reader.readString() ?: break
                    field == 2 && wireType == WIRE_VARINT -> seq = (reader.readVarint() ?: break).toInt()
                    field == 3 && wireType == WIRE_VARINT -> interim = (reader.readVarint() ?: break) != 0L
                    else -> if (!reader.skip(wireType)) break
                }
            }
            return if (text.isNotEmpty()) AgyVoiceEvent.InputTranscript(text, seq, interim) else null
        }

        internal fun writeVarint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while ((v and 0x7FL.inv()) != 0L) {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
            out.write(v.toInt() and 0x7F)
        }

        private class Slice(val start: Int, val end: Int)

        private class ProtoReader(
            private val buf: ByteArray,
            private var pos: Int,
            private val end: Int
        ) {
            fun hasRemaining(): Boolean = pos < end

            fun readVarint(): Long? {
                var result = 0L
                var shift = 0
                while (shift < 64 && pos < end) {
                    val b = buf[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) return result
                    shift += 7
                }
                return null
            }

            fun readLengthDelimited(): Slice? {
                val lenLong = readVarint() ?: return null
                if (lenLong < 0L || lenLong > (end - pos).toLong()) return null
                val start = pos
                val sliceEnd = start + lenLong.toInt()
                pos = sliceEnd
                return Slice(start, sliceEnd)
            }

            fun readString(): String? {
                val slice = readLengthDelimited() ?: return null
                return String(buf, slice.start, slice.end - slice.start, StandardCharsets.UTF_8)
            }

            fun skip(wireType: Int): Boolean = when (wireType) {
                WIRE_VARINT -> readVarint() != null
                WIRE_FIXED64 -> if (pos + 8 <= end) { pos += 8; true } else false
                WIRE_LEN -> readLengthDelimited() != null
                WIRE_FIXED32 -> if (pos + 4 <= end) { pos += 4; true } else false
                else -> false
            }
        }

        internal fun isLoopbackHost(host: String): Boolean {
            val h = host.trim().lowercase()
            return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
        }

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
