package ai.antigem.core.voice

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
    val voiceName: String = "",
    val headers: Map<String, String> = emptyMap()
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
 * Structured failure categories for AGY native voice & dictation, mapping proto
 * `failure_reason` values as well as HTTP/gRPC/TLS/proxy transport errors to
 * actionable guidance and permanent-vs-retryable classification.
 */
enum class AgyVoiceFailureReason(val wireValue: Int, val isPermanent: Boolean) {
    UNSPECIFIED(0, false),
    AUTH_REQUIRED(1, true),
    QUOTA_EXCEEDED(2, true),
    HIGH_DEMAND(3, false),
    ACTIVE_STREAM_LIMIT(4, false),
    MODEL_UNAVAILABLE(5, true),
    NETWORK_OR_PROXY(6, false),
    CONVERSATION_NOT_FOUND(7, true),
    INTERNAL(8, false);

    companion object {
        fun fromWire(value: Int): AgyVoiceFailureReason =
            entries.firstOrNull { it.wireValue == value } ?: UNSPECIFIED
    }
}

sealed interface AgyVoiceEvent {
    data class OutputAudioChunk(val pcm24k: ByteArray) : AgyVoiceEvent
    data class Status(
        val state: AgyVoiceState,
        val failureReason: Int = 0,
        val message: String = "",
        val cascadeId: String = "",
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
 * Antigravity (AGY) Hub native voice WebSocket client (`jetski-voice-proto`).
 * Streams 16-bit mono PCM upstream (`VoiceClientMessage.mic_audio`) and receives
 * 24 kHz mono PCM, transcripts, barge-in (`ClearAudio`) and session status frames
 * (`VoiceServerMessage`) defined in `exa.remote_agent_proxy_pb`.
 */
class AgyVoiceClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null

    fun connect(
        target: AgyVoiceTarget,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        onEvent: (AgyVoiceEvent) -> Unit,
        onClosed: (String?) -> Unit = {}
    ) {
        disconnect()
        val request = buildWebSocketRequest(target, sampleRate)
        val client = if (isLoopbackHost(request.url.host)) {
            httpClient.newBuilder().proxy(Proxy.NO_PROXY).build()
        } else {
            httpClient
        }
        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (webSocket !== this@AgyVoiceClient.webSocket) return
                    parseServerMessage(bytes.toByteArray()).forEach(onEvent)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== this@AgyVoiceClient.webSocket) return
                    val code = response?.code
                    val bodySnippet = runCatching { response?.body?.string()?.take(512) }.getOrNull().orEmpty()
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
                        if (kind != AgyVoiceFailureReason.UNSPECIFIED) formatFailureMessage(kind, reason)
                        else reason
                    } else {
                        if (isChinese(Locale.getDefault())) "AGY 语音连接已关闭。" else "AGY voice connection closed."
                    }
                    onClosed(msg)
                }
            }
        )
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

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val SUBPROTOCOL = "jetski-voice-proto"

        private const val WIRE_VARINT = 0
        private const val WIRE_FIXED64 = 1
        private const val WIRE_LEN = 2
        private const val WIRE_FIXED32 = 5

        fun buildWebSocketUrl(target: AgyVoiceTarget, sampleRate: Int = DEFAULT_SAMPLE_RATE): String {
            val raw = target.hubUrl.trim().trimEnd('/')
            val httpEquivalent = when {
                raw.startsWith("wss://", ignoreCase = true) -> "https://" + raw.substring(6)
                raw.startsWith("ws://", ignoreCase = true) -> "http://" + raw.substring(5)
                else -> raw
            }
            val parsed = httpEquivalent.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid AGY Hub URL.")
            val built = parsed.newBuilder()
                .encodedPath("/voice/ws")
                .query(null)
                .addQueryParameter("conversation_id", target.conversationId.trim())
                .addQueryParameter("plan_model", target.planModelNumber.coerceAtLeast(0).toString())
                .addQueryParameter("sample_rate", sampleRate.toString())
                .apply {
                    val voice = target.voiceName.trim()
                    if (voice.isNotEmpty()) addQueryParameter("voice", voice)
                }
                .build()
                .toString()
            return when {
                built.startsWith("https://") -> "wss://" + built.substring(8)
                built.startsWith("http://") -> "ws://" + built.substring(7)
                else -> built
            }
        }

        fun buildWebSocketRequest(target: AgyVoiceTarget, sampleRate: Int = DEFAULT_SAMPLE_RATE): Request {
            val wsUrl = buildWebSocketUrl(target, sampleRate)
            return Request.Builder()
                .url(wsUrl)
                .header("Sec-WebSocket-Protocol", SUBPROTOCOL)
                .apply {
                    if (target.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                        header("User-Agent", "antiGem-Android-Native")
                    }
                    target.headers.forEach { (name, value) ->
                        if (name.isNotBlank() && value.isNotBlank()) header(name, value)
                    }
                }
                .build()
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

            // 1. Inspect explicit message/exception signals first for high-precision classification.
            when {
                containsAny(text, "active stream", "active_stream", "concurrent stream", "too many streams", "stream limit", "session limit") ->
                    return AgyVoiceFailureReason.ACTIVE_STREAM_LIMIT
                containsAny(text, "no dictation model", "dictation not available", "voice not enabled", "not enabled for", "gemini_api_key", "api key mode", "unimplemented") ->
                    return AgyVoiceFailureReason.MODEL_UNAVAILABLE
                containsAny(text, "resource_exhausted", "quota", "billing", "ai credit", "credits exhausted", "daily limit", "rate limit", "too many requests") ->
                    return AgyVoiceFailureReason.QUOTA_EXCEEDED
                containsAny(text, "high demand", "overloaded", "capacity", "unavailable", "deadline_exceeded", "temporarily unavailable") ->
                    return AgyVoiceFailureReason.HIGH_DEMAND
                containsAny(text, "permission_denied", "unauthenticated", "unauthorized", "forbidden", "csrf", "not logged in", "sign in", "invalid token") ->
                    return AgyVoiceFailureReason.AUTH_REQUIRED
                containsAny(text, "not_found", "trajectory not found", "cascade not found", "conversation not found") ->
                    return AgyVoiceFailureReason.CONVERSATION_NOT_FOUND
                isProxyOrTlsThrowable(throwable) || containsAny(
                    text,
                    "ssl", "tls", "certificate", "certpath", "handshake", "proxy", "http/2", "http2",
                    "alpn", "goaway", "protocol_error", "streamreset", "failed to connect", "connection refused",
                    "unknownhost", "unable to resolve host", "timeout", "timed out", "unexpected end of stream"
                ) -> return AgyVoiceFailureReason.NETWORK_OR_PROXY
            }

            // 2. Structured wire failure_reason enum.
            val fromWire = AgyVoiceFailureReason.fromWire(failureReason)
            if (fromWire != AgyVoiceFailureReason.UNSPECIFIED) return fromWire

            // 3. HTTP status code fallback.
            return when (httpCode) {
                401, 403 -> AgyVoiceFailureReason.AUTH_REQUIRED
                404 -> AgyVoiceFailureReason.CONVERSATION_NOT_FOUND
                407, 426 -> AgyVoiceFailureReason.NETWORK_OR_PROXY
                429 -> AgyVoiceFailureReason.QUOTA_EXCEEDED
                502, 503, 504 -> AgyVoiceFailureReason.HIGH_DEMAND
                in 500..599 -> AgyVoiceFailureReason.INTERNAL
                else -> AgyVoiceFailureReason.UNSPECIFIED
            }
        }

        /**
         * Formats an actionable user-facing error message in Chinese or English, replacing
         * raw HTTP/gRPC/TLS/proxy errors with concrete next steps.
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
            return when (resolved) {
                AgyVoiceFailureReason.NETWORK_OR_PROXY -> if (zh) {
                    "语音连接受阻（可能是代理、HTTP/2 或 TLS 检查拦截，或无法连上 AGY Hub）。请检查代理/VPN 设置、关闭 TLS 解密，或确认 Hub 正在运行。"
                } else {
                    "Voice connection was blocked (proxy, HTTP/2, or TLS inspection, or AGY Hub unreachable). Check proxy/VPN settings, disable TLS inspection, or verify the Hub is running."
                }
                AgyVoiceFailureReason.QUOTA_EXCEEDED -> if (zh) {
                    "当前账号的语音配额或账单额度已用尽，请检查套餐与额度状态，或稍后再试。"
                } else {
                    "Voice quota or billing limits have been reached for this account. Check your plan/credits or try again later."
                }
                AgyVoiceFailureReason.HIGH_DEMAND -> if (zh) {
                    "语音服务当前负载较高或暂时不可用，请稍后重试。"
                } else {
                    "Voice service is experiencing high demand or is temporarily unavailable. Please try again shortly."
                }
                AgyVoiceFailureReason.ACTIVE_STREAM_LIMIT -> if (zh) {
                    "当前账号同时开启的语音流已达上限，请先关闭其他设备或窗口中的语音会话后重试。"
                } else {
                    "Active voice stream limit reached. Close other active voice sessions on this account and try again."
                }
                AgyVoiceFailureReason.AUTH_REQUIRED -> if (zh) {
                    "AGY Hub 语音认证失败或权限不足，请重新登录 AGY 账号并确认 Hub 连接有效。"
                } else {
                    "AGY Hub voice authentication or permission failed. Sign in to your AGY account again and verify the Hub connection."
                }
                AgyVoiceFailureReason.MODEL_UNAVAILABLE -> if (zh) {
                    "当前账号未启用 AGY 语音/听写模型，或当前连接方式不支持语音功能。可在语音设置中改用系统离线或其他识别服务。"
                } else {
                    "No AGY voice or dictation models are enabled for this account or connection mode. Switch to System Offline or another provider in Voice Settings."
                }
                AgyVoiceFailureReason.CONVERSATION_NOT_FOUND -> if (zh) {
                    "当前 AGY 会话尚未就绪或 Hub 未开启语音接口，请打开或新建 AGY 对话后重试。"
                } else {
                    "The AGY conversation is not ready or this Hub does not expose the voice endpoint. Open or create an AGY chat and try again."
                }
                AgyVoiceFailureReason.INTERNAL, AgyVoiceFailureReason.UNSPECIFIED -> {
                    val clean = rawMessage.trim()
                    val looksRaw = clean.isEmpty() ||
                        containsAny(clean.lowercase(Locale.ROOT), "rpc error:", "grpc", "status{", "http ", "exception", "ioexception", "hub 请求未获确认")
                    if (!looksRaw && clean.length <= 160) clean
                    else if (zh) "AGY 语音会话连接失败，请检查 Hub 状态与网络连接后重试。"
                    else "AGY voice session failed. Check your Hub status and network connection, then try again."
                }
            }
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
            // Business / Enterprise / Teams / Pro licenses are supported as of CLI v1.6.0,
            // provided at least one dictation-capable model is enabled when the catalog is loaded.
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
                    field == 6 && wireType == WIRE_LEN ->
                        cascadeId = reader.readString() ?: break
                    else -> if (!reader.skip(wireType)) break
                }
            }
            val kind = classifyFailure(failureReason = failureReason, rawMessage = message)
            return AgyVoiceEvent.Status(state, failureReason, message, cascadeId, kind)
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
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
