package ai.antigem.data.automation.skydive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * WebRTC SDP signaling exchange against OpenAI's Skydive realtime endpoint
 * (`POST https://chatgpt.com/realtime/sd`), reusing Agclio's Codex OAuth credentials.
 */
internal class SkydiveSignaling(
    private val client: OkHttpClient = defaultClient(),
    private val endpoint: String = DEFAULT_ENDPOINT,
) {
    data class Answer(val sessionId: String, val sdp: String)

    class SignalingException(
        val statusCode: Int,
        val category: String,
        message: String,
    ) : IOException(message) {
        val accessDenied: Boolean
            get() = statusCode == 401 || statusCode == 403 || (statusCode == 400 && category == "entitlement")
        val usageLimited: Boolean
            get() = category == "usage_limit" || statusCode == 429
    }

    @Throws(IOException::class)
    fun exchangeOffer(
        sdpOffer: String,
        credentials: SkydiveCredentials,
        enableInk: Boolean = true,
        platformWire: String = DEFAULT_PLATFORM,
    ): Answer {
        if (credentials.accessToken.isBlank()) {
            throw SignalingException(401, "access", "请先在 Agclio 中登录 Codex 账号。")
        }
        val payload = buildOfferBody(sdpOffer, platformWire, enableInk).toString()
        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer ${credentials.accessToken}")
            .header("User-Agent", "Agclio-Android/1")
            .header("Content-Type", "application/json")
        credentials.accountId?.let { reqBuilder.header("ChatGPT-Account-Id", it) }

        client.newCall(reqBuilder.build()).execute().use { response ->
            val code = response.code
            val body = response.body?.string().orEmpty()
            if (code !in 200..299) {
                val category = classifyError(code, body)
                throw SignalingException(code, category, friendlyErrorMessage(code, category))
            }
            if (body.length > MAX_ANSWER_BYTES) {
                throw IOException("Skydive 信令响应过大")
            }
            return parseAnswer(JSONObject(body))
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://chatgpt.com/realtime/sd"
        const val DEFAULT_PLATFORM = "macos"
        private const val MAX_ANSWER_BYTES = 131_072
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()

        internal fun buildOfferBody(
            sdpOffer: String,
            platformWire: String = DEFAULT_PLATFORM,
            enableInk: Boolean = true,
        ): JSONObject {
            val drawing = JSONArray().apply {
                if (enableInk) {
                    put("ink")
                    put("annotations.clear")
                }
            }
            val computer = JSONObject()
                .put("platform", platformWire)
                .put("reasoning_effort", "low")
                .put("command_extensions", JSONArray().put("hangup"))
                .put(
                    "timing",
                    JSONObject()
                        .put("sleep_mode", "relative")
                        .put("client_monotonic", true)
                        .put("client_action_freshness", true),
                )
                .put(
                    "keyboard",
                    JSONObject()
                        .put("keys", JSONArray())
                        .put("symbolic_hotkeys", JSONArray()),
                )
                .put("drawing", JSONObject().put("supported", drawing))
                .put("previews", JSONArray())
            return JSONObject()
                .put(
                    "session",
                    JSONObject()
                        .put("type", "skydive")
                        .put("computer", computer)
                        .put("input", JSONArray()),
                )
                .put(
                    "transport",
                    JSONObject()
                        .put("type", "webrtc")
                        .put("dcid", 0)
                        .put("sdp", sdpOffer),
                )
        }

        internal fun parseAnswer(body: JSONObject): Answer {
            val session = body.optJSONObject("session") ?: throw IOException("缺少 session 字段")
            val transport = body.optJSONObject("transport") ?: throw IOException("缺少 transport 字段")
            val id = session.optString("id").trim()
            val sdp = transport.optString("sdp")
            if (transport.optString("type") != "webrtc" || id.isEmpty() || id.length > 256 || !sdp.startsWith("v=0")) {
                throw IOException("无效的 Skydive WebRTC 应答")
            }
            return Answer(sessionId = id, sdp = sdp)
        }

        internal fun classifyError(code: Int, body: String): String {
            if (code == 401 || code == 403) return "access"
            val lower = body.lowercase(Locale.ROOT)
            runCatching {
                val root = JSONObject(body)
                val err = root.optJSONObject("error") ?: root
                val errCode = err.optString("code")
                val errType = err.optString("type")
                if (errCode == "rate_limit_exceeded" || errCode == "usage_limit_reached" ||
                    errType == "rate_limit_exceeded" || errType == "usage_limit_reached"
                ) return "usage_limit"
            }
            if (code == 429) return "usage_limit"
            val words = lower.replace('_', ' ').replace('-', ' ')
            if (words.contains("entitlement") || words.contains("not entitled") ||
                words.contains("no access") || words.contains("skydive not enabled") ||
                words.contains("skydive access required")
            ) return "entitlement"
            if (lower.contains("platform") || lower.contains("macos") || lower.contains("android")) return "platform"
            if (lower.contains("sdp") || lower.contains("webrtc")) return "transport"
            return "http_$code"
        }

        private fun friendlyErrorMessage(code: Int, category: String): String = when {
            category == "usage_limit" -> "当前 ChatGPT 账号的 Skydive 额度已用完，请等待额度重置或切换账号。"
            category == "entitlement" || code == 403 -> "当前账号未开通 Skydive 权限（需 ChatGPT Pro、Business Premium 或限时 Plus 活动资格）。"
            code == 401 -> "Codex / ChatGPT 登录凭证已过期，请先重新登录 Codex 账号。"
            else -> "Skydive 信令连接失败（HTTP $code / $category）。"
        }
    }
}
