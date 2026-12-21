package ai.antigem.data.agent.dsh

import ai.antigem.data.local.SharedHttpClient
import ai.antigem.protocol.dsh.DshCookie
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshProtocolException
import ai.antigem.protocol.dsh.DshRpcOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import java.io.EOFException
import java.net.Proxy
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Physical HTTP + WebSocket carrier for one `dsh web` host.
 *
 * Enforces the DSH host security fence:
 * - Always sends the exact `Host` header bound to the cookie authority.
 * - Never sends an `Origin` header (host rejects cross-origin requests).
 * - Exchanges the one-time launch token via `GET /?token=...` for the 30-day
 *   signed session cookie (`dsh-auth-<base64url(sha256(authority))>`).
 */
class DshConnection(
    baseUrl: String,
    hostHeader: String? = null,
    initialCookie: DshCookie? = null,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    val baseUrl: String = baseUrl.trimEnd('/')
    val authority: String = hostHeader?.takeIf { it.isNotBlank() } ?: extractAuthority(this.baseUrl)

    @Volatile
    var cookie: DshCookie? = initialCookie
        private set

    enum class Health { OK, UNAUTHORIZED, UNREACHABLE }

    class HttpStatusException(val statusCode: Int, message: String) : IOException("HTTP $statusCode: $message")

    /**
     * Exchanges the one-time launch token printed by `dsh web` for a signed
     * authority-bound session cookie (`GET /?token=<token>` without redirects).
     */
    suspend fun loginWithLaunchToken(launchToken: String): DshCookie = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(launchToken, "UTF-8")
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val candidates = listOf(
            "$baseUrl/?token=$encoded",
            "$baseUrl/connect?token=$encoded&interactions=none",
        )
        var lastStatus = 0
        var lastHeaderCount = 0
        for (url in candidates) {
            val req = baseRequestBuilder(url).get().build()
            val parsed = executeWithEofRetry {
                noRedirectClient.newCall(req).execute().use { resp ->
                    lastStatus = resp.code
                    val setCookies = resp.headers("Set-Cookie")
                    lastHeaderCount = setCookies.size
                    parseAuthCookie(setCookies, authority)
                }
            }
            if (parsed != null) {
                cookie = parsed
                return@withContext parsed
            }
        }
        throw DshProtocolException(
            "dsh web 未返回有效会话 Cookie (status=$lastStatus, headers=$lastHeaderCount)"
        )
    }

    /** Checks reachability and cookie validity (`GET /`). */
    suspend fun checkHealth(): Health = withContext(Dispatchers.IO) {
        val req = baseRequestBuilder("$baseUrl/").get().build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 200..299 -> Health.OK
                    401, 403 -> Health.UNAUTHORIZED
                    else -> Health.UNREACHABLE
                }
            }
        } catch (_: IOException) {
            Health.UNREACHABLE
        }
    }

    /** Sends a unary Typert Remote RPC call (`POST /api/<endpoint>`). */
    suspend fun callRpc(
        endpoint: String,
        args: JsonObject,
        replaySafe: Boolean = true
    ): DshRpcOutcome = withContext(Dispatchers.IO) {
        val body = DshProtocol.encodeRpcRequest(endpoint, args).toRequestBody(JSON_MEDIA_TYPE)
        val req = baseRequestBuilder("$baseUrl/api/$endpoint")
            .post(if (replaySafe) body else object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            })
            .header("Accept", "application/json")
            .build()

        fun execute(): DshRpcOutcome =
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    throw HttpStatusException(resp.code, "DSH 会话未鉴权或已过期")
                }
                if (resp.code !in 200..299) {
                    throw HttpStatusException(resp.code, text.take(240).ifBlank { resp.message })
                }
                DshProtocol.decodeRpcResponse(text)
            }
        if (replaySafe) executeWithEofRetry(::execute) else execute()
    }

    /**
     * Streams raw bytes to an authenticated Host HTTP route (e.g. `POST /api/session/uploadFileBinary`).
     * Returns `(statusCode, responseText)` so callers can detect 404 fallback cleanly.
     */
    suspend fun postBytes(
        path: String,
        bytes: ByteArray,
        query: Map<String, String> = emptyMap()
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val qs = if (query.isEmpty()) "" else {
            query.entries.joinToString("&", prefix = "?") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
        }
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        val uploadClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .writeTimeout(10, TimeUnit.MINUTES)
            .readTimeout(10, TimeUnit.MINUTES)
            .build()
        val req = baseRequestBuilder("$baseUrl$normalizedPath$qs")
            .post(bytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()
        uploadClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    private val wsClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    /** Opens an authenticated WebSocket to `/api/remote.mux`. */
    fun openMuxWebSocket(listener: WebSocketListener): WebSocket {
        val wsUrl = when {
            baseUrl.startsWith("https://") -> "wss://${baseUrl.removePrefix("https://")}${DshProtocol.REMOTE_MUX_PATH}"
            baseUrl.startsWith("http://") -> "ws://${baseUrl.removePrefix("http://")}${DshProtocol.REMOTE_MUX_PATH}"
            else -> throw IllegalArgumentException("Unsupported DSH baseUrl: $baseUrl")
        }
        val req = baseRequestBuilder(wsUrl).build()
        return wsClient.newWebSocket(req, listener)
    }

    private fun baseRequestBuilder(url: String): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Host", authority)
            .removeHeader("Origin")
        cookie?.let { builder.header("Cookie", it.header) }
        return builder
    }

    private fun parseAuthCookie(setCookieHeaders: List<String>, authority: String): DshCookie? {
        val expectedName = DshProtocol.expectedCookieName(authority)
        var fallback: DshCookie? = null
        for (raw in setCookieHeaders) {
            val parts = raw.split(';').map { it.trim() }
            val first = parts.firstOrNull() ?: continue
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            val name = first.substring(0, eq).trim()
            val value = first.substring(eq + 1).trim()
            if (!name.startsWith("dsh-auth-") || value.isEmpty()) continue
            val expiresAtMs = parseCookieExpiry(parts.drop(1))
            val parsed = DshCookie(name = name, value = value, authority = authority, expiresAtMs = expiresAtMs)
            if (name == expectedName) return parsed
            if (fallback == null) fallback = parsed
        }
        return fallback
    }

    private fun parseCookieExpiry(attrs: List<String>): Long? {
        var maxAgeSec: Long? = null
        var expiresMs: Long? = null
        for (attr in attrs) {
            val eq = attr.indexOf('=')
            if (eq <= 0) continue
            val key = attr.substring(0, eq).trim().lowercase(Locale.ROOT)
            val value = attr.substring(eq + 1).trim()
            when (key) {
                "max-age" -> maxAgeSec = value.toLongOrNull()
                "expires" -> expiresMs = parseHttpDate(value)
            }
        }
        return maxAgeSec?.let { System.currentTimeMillis() + it * 1000L } ?: expiresMs
    }

    private fun parseHttpDate(value: String): Long? {
        for (pattern in HTTP_DATE_PATTERNS) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsed = runCatching { sdf.parse(value)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private val HTTP_DATE_PATTERNS = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd-MMM-yy HH:mm:ss zzz"
        )

        fun extractAuthority(baseUrl: String): String {
            val uri = URI(baseUrl)
            val host = uri.host ?: throw IllegalArgumentException("Invalid baseUrl: $baseUrl")
            return if (uri.port > 0) "$host:${uri.port}" else host
        }

        private inline fun <T> executeWithEofRetry(block: () -> T): T {
            return try {
                block()
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                val isStaleSocket = e is EOFException ||
                    msg.contains("unexpected end of stream", ignoreCase = true) ||
                    msg.contains("connection reset", ignoreCase = true)
                if (!isStaleSocket) throw e
                block()
            }
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            SharedHttpClient.root.newBuilder()
                .proxy(Proxy.NO_PROXY)
                // Keep idle timeout below Node.js http.Server's 5s keepAliveTimeout to avoid
                // stale keep-alive sockets raising "unexpected end of stream" on loopback.
                .connectionPool(ConnectionPool(5, 3, TimeUnit.SECONDS))
                .retryOnConnectionFailure(true)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .pingInterval(45, TimeUnit.SECONDS)
                .build()
        }

        fun defaultHttpClient(): OkHttpClient = sharedHttpClient
    }
}
