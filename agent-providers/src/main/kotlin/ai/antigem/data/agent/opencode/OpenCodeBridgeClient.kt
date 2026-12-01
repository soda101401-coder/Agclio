package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentCliJobResponse
import ai.antigem.data.agent.remoteComponentJob
import ai.antigem.data.agent.startLocalAgentCliJob
import ai.antigem.data.agent.readLocalAgentCliJob
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.RustOpenCodeRuntime
import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.buffer
import okhttp3.Call
import okhttp3.Response
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.RemoteServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** OpenCode is turned off on the bridge, or the bridge has no OpenCode support yet. */
class OpenCodeUnavailableException(message: String, val disabled: Boolean = false, val outdated: Boolean = false) : Exception(message)

class OpenCodeLocationChangedException(message: String) : java.io.IOException(message)

@Serializable
data class OpenCodeStatus(
    val success: Boolean = false,
    val installed: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val binary: String? = null,
    val version: String? = null,
    val error: String? = null,
    val logs: List<String>? = null,
    val uptime_seconds: Long? = null
)

@Serializable
data class OpenCodeCustomModel(
    val id: String,
    val name: String? = null,
    val context_length: Long? = null,
    val max_output_tokens: Long? = null,
    val reasoning: Boolean = false,
    val no_tools: Boolean = false,
    val images: Boolean = false,
    /** Fetched models only: where the bridge found what the model can do ("endpoint", "ollama", "models.dev"); never saved. */
    val detected: String? = null
)

@Serializable
data class OpenCodeCustomProvider(
    val id: String = "",
    val name: String = "",
    /** "openai" (chat/completions) or "anthropic" (messages). */
    val kind: String = "openai",
    val base_url: String = "",
    /** Only sent when saving (blank keeps the saved key, "-" clears it); the bridge never returns it. */
    val api_key: String? = null,
    val has_api_key: Boolean = false,
    val api_key_hint: String? = null,
    val headers: Map<String, String>? = null,
    val models: List<OpenCodeCustomModel> = emptyList()
)

@Serializable
private data class CustomProvidersResponse(
    val success: Boolean = false,
    val error: String? = null,
    val providers: List<OpenCodeCustomProvider> = emptyList()
)

@Serializable
private data class CustomProviderResponse(val success: Boolean = false, val error: String? = null, val provider: OpenCodeCustomProvider? = null)

@Serializable
private data class FetchModelsResponse(val success: Boolean = false, val error: String? = null, val models: List<OpenCodeCustomModel> = emptyList())

@Serializable
private data class FetchModelsRequest(val kind: String, val base_url: String, val api_key: String, val id: String)

typealias OpenCodeCliJob = ai.antigem.data.agent.AgentCliJob

@Serializable
private data class SimpleResponse(val success: Boolean = false, val error: String? = null)

/**
 * Talks to the bridge's `/api/opencode/` endpoints. `/x/...` is OpenCode's own v2 API relayed by the bridge (which
 * runs `opencode serve` and adds its password); the rest is the bridge's own (status, custom providers).
 */
class OpenCodeBridgeClient(private val bridge: AgyBridgeService = AgyBridgeService.instance,
    context: Context? = null) {
    private val app = context?.applicationContext
    private fun managedRemote() = app?.let(RemoteServerManager::usesManagedRustOpenCode) == true
    internal suspend fun usesRustRuntime(): Boolean = withContext(Dispatchers.IO) {
        !AuthPreferences.isRemoteEndpoint()
    }

    private val directClient by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(75, TimeUnit.SECONDS).build()
    }
    private val statusClient by lazy {
        directClient.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    }

    private val directStreamClient by lazy {
        directClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
    }

    private fun directRequest(request: Request, connection: RustOpenCodeRuntime.Connection): Request {
        val session = connection.host
        val target = session.baseUrl.toHttpUrl()
        return request.newBuilder().url(request.url.newBuilder()
            .scheme(target.scheme).host(target.host).port(target.port).build())
            .header(session.authHeaderName, "1")
            .header("X-Agclio-OpenCode-Generation", connection.generation).build()
    }

    private fun nativeContext(): Context = checkNotNull(app).also {
        if (!RustOpenCodeRuntime.isAgentEnabled(it)) {
            throw OpenCodeUnavailableException("OpenCode 已在智能体设置中停用。", disabled = true)
        }
    }

    private suspend fun nativeSession(): RustOpenCodeRuntime.Connection =
        RustOpenCodeRuntime.session(nativeContext())

    private val sessionEnvironments by lazy {
        app?.getSharedPreferences("opencode_session_environments", Context.MODE_PRIVATE)
    }

    internal fun sessionRuntimeId(id: String?): String? =
        if (id == null || AuthPreferences.isRemoteEndpoint()) null else sessionEnvironments?.getString(id, null)

    internal fun rememberSessionRuntime(id: String, runtimeId: String?) {
        if (runtimeId != null && !AuthPreferences.isRemoteEndpoint() && sessionRuntimeId(id) == null) {
            sessionEnvironments?.edit()?.putString(id, runtimeId)?.apply()
        }
    }

    internal suspend fun activeLocations(): List<McpLocation> =
        if (usesRustRuntime()) RustOpenCodeRuntime.activeConnections(nativeContext()).map {
            McpLocation(null, it.host.baseUrl, true, it.runtimeId, it)
        } else listOf(mcpLocation(null))
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/opencode" + path

    /** Cold starts of `opencode serve` can take a while on a phone. */
    private val client by lazy { bridge.client.newBuilder().readTimeout(75, TimeUnit.SECONDS).build() }

    /** The event stream: OpenCode sends a heartbeat every 15 s, so a minute of silence means the connection is dead. */
    private val streamClient by lazy { bridge.client.newBuilder().readTimeout(60, TimeUnit.SECONDS).retryOnConnectionFailure(true).build() }

    /** Close the actual socket when the calling coroutine is cancelled, even
     * while the IO thread is blocked in a native response or SSE read. */
    private suspend fun <T> readCall(call: Call, block: suspend (Response) -> T): T = coroutineScope {
        val cancelWatch = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response -> block(response) }
        } finally {
            cancelWatch.cancel()
        }
    }

    private suspend fun execute(
        request: Request, binding: RustOpenCodeRuntime.Connection? = null,
        nativeHttp: OkHttpClient = directClient,
        scopedNative: Boolean? = null,
        maxResponseBytes: Long? = null,
        runtimeId: String? = null
    ): String = withContext(Dispatchers.IO) {
        val path = request.url.encodedPath
        val native = scopedNative ?: usesRustRuntime()
        val direct = binding != null || (native && (path == "/api/opencode/x" || path.startsWith("/api/opencode/x/")))
        if ((native || managedRemote()) && !direct) {
            val relative = path.removePrefix("/api/opencode")
            val segments = request.url.pathSegments.drop(2)
            val id = segments.getOrNull(1).orEmpty()
            val action = when {
                relative == "/mcp" && request.method == "GET" -> "mcp.list"
                segments.size == 2 && segments.first() == "mcp" && request.method == "PUT" -> "mcp.put"
                segments.size == 2 && segments.first() == "mcp" && request.method == "DELETE" -> "mcp.delete"
                relative == "/custom-providers/fetch-models" && request.method == "POST" -> "models.fetch"
                relative == "/custom-providers" && request.method == "GET" -> "providers.list"
                relative == "/custom-providers" && request.method == "POST" -> "providers.add"
                segments.size == 2 && segments.first() == "custom-providers" && request.method == "PUT" -> "providers.update"
                segments.size == 2 && segments.first() == "custom-providers" && request.method == "DELETE" -> "providers.delete"
                else -> null
            }
            if (action != null) {
                val body = request.body?.let {
                    val buffer = okio.Buffer()
                    it.writeTo(buffer)
                    org.json.JSONObject(buffer.readUtf8())
                }
                if (native) return@withContext RustOpenCodeRuntime.config(nativeContext(), action, id, body, runtimeId).toString()
                val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                val header = AuthPreferences.currentFramedHeader
                fun verify() = check(managedRemote() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                    header == AuthPreferences.currentFramedHeader) { "OpenCode 远程连接已切换" }
                verify()
                val payload = org.json.JSONObject().put("action", action).put("id", id).put("value", body ?: org.json.JSONObject.NULL)
                val http = client.newBuilder().retryOnConnectionFailure(false).build()
                val result = readCall(http.newCall(Request.Builder().url("$base/api/opencode/config")
                    .post(payload.toString().toRequestBody(jsonType)).build())) { response ->
                    val value = org.json.JSONObject(response.body?.string().orEmpty())
                    check(response.isSuccessful && value.optBoolean("success")) { value.optString("error", "OpenCode 配置请求失败") }
                    value.toString()
                }
                verify()
                if (action !in setOf("providers.list", "mcp.list", "models.fetch")) {
                    try {
                        readCall(http.newCall(Request.Builder().url("$base/api/opencode/x/location/reload")
                            .post("{}".toRequestBody(jsonType)).build())) { response -> check(response.isSuccessful) }
                        verify()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { throw java.io.IOException("配置已保存，但 OpenCode 尚未重新加载；请重启后检查。", failure) }
                }
                return@withContext result
            }
            // Local v2 must never silently fall through to a different backend.
            // Install/update is handled explicitly by LocalCliJobs; only
            // remote connections use the old HTTP management routes.
            if (native) throw OpenCodeUnavailableException("当前原生 OpenCode 不支持此管理请求。")
        }
        val call = if (direct) nativeHttp.newCall(directRequest(request, binding ?: nativeSession()))
            else client.newCall(request)
        readCall(call) { resp ->
            val text = if (maxResponseBytes != null) {
                val bytes = resp.peekBody(maxResponseBytes + 1).bytes()
                require(bytes.size.toLong() <= maxResponseBytes) { "OpenCode 响应超过读取上限。" }
                bytes.toString(Charsets.UTF_8)
            } else resp.body?.string().orEmpty()
            val isJson = text.trimStart().let { it.startsWith("{") || it.startsWith("[") }
            if (resp.code == 404 && !isJson) throw OpenCodeUnavailableException("这个服务器还不支持 OpenCode，请更新并重启服务器。", outdated = true)
            if (resp.code == 503 && text.contains("\"disabled\":true")) {
                throw OpenCodeUnavailableException("服务器启动时关掉了 OpenCode，请重启服务器后再用。", disabled = true)
            }
            if (!resp.isSuccessful) {
                val msg = runCatching { OpenCodeJson.parseToJsonElement(text).obj() }.getOrNull()
                    ?.let { it.str("error") ?: it.str("message") }
                    ?: text.trim().take(200)
                error(msg.ifBlank { "HTTP ${resp.code}" })
            }
            text
        }
    }

    /** Explicit model-free diagnostic of the official PTY service. Never starts a replacement
     * server or routes an uncertain create/remove to another generation. */
    suspend fun inspectNativePty(): OpenCodeNativePtyReport {
        check(usesRustRuntime()) { "Native PTY probe requires local Rust OpenCode" }
        val binding = requireNotNull(RustOpenCodeRuntime.activeConnection(nativeContext())) {
            "OpenCode server is not running"
        }
        check(binding.operations.containsAll(setOf("pty.create", "pty.get", "pty.remove"))) {
            "当前 OpenCode 未声明完整的原生 PTY 诊断能力。"
        }
        val probeHttp = directClient.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
        return OpenCodeNativePtyProbe.inspect(binding.generation, call = { method, path, body ->
            val rb = body?.let { OpenCodeJson.encodeToString(JsonElement.serializer(), it).toRequestBody(jsonType) }
            val request = Request.Builder().url(url("/x$path")).method(method, rb).build()
            val text = execute(request, binding, probeHttp)
            if (text.isBlank()) JsonNull else OpenCodeJson.parseToJsonElement(text)
        })
    }

    /** Full native PTY transport fixture: ticket, replay cursor, text/binary input, resize and exit. */
    suspend fun inspectNativePtyTransport(): OpenCodeNativePtyReport {
        check(usesRustRuntime()) { "Native PTY probe requires local Rust OpenCode" }
        val context = nativeContext()
        val binding = requireNotNull(RustOpenCodeRuntime.activeConnection(context)) {
            "OpenCode server is not running"
        }
        check(binding.operations.containsAll(RustOpenCodeRuntime.nativePtyManagementOperations +
            RustOpenCodeRuntime.nativePtySocketOperations)) { "当前 OpenCode 未声明完整的原生 PTY 交互能力。" }
        val probeHttp = directClient.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
        suspend fun call(method: String, path: String, body: kotlinx.serialization.json.JsonObject?): JsonElement {
            val rb = body?.let { OpenCodeJson.encodeToString(JsonElement.serializer(), it).toRequestBody(jsonType) }
            val builder = Request.Builder().url(url("/x$path")).method(method, rb)
            if (path.substringBefore('?').endsWith("/connect-token")) builder.header("x-opencode-ticket", "1")
            val text = execute(builder.build(), binding, probeHttp)
            return if (text.isBlank()) JsonNull else OpenCodeJson.parseToJsonElement(text)
        }
        return OpenCodeNativePtyProbe.inspect(binding.generation, ::call) { id, directory ->
            OpenCodeNativePtyTransport.inspect(id, directory, ::call) { ticket, listener ->
                val request = RustOpenCodeRuntime.nativePtySocketRequest(context, binding, id, directory, ticket)
                directClient.newWebSocket(request, listener)
            }
        }
    }

    /** Use the existing local v2 binding, without starting or replacing a server.
     * The native location response supplies the canonical directory. */
    suspend fun nativePtyManager(directory: String? = null): OpenCodePtyManager {
        val location = mcpLocation(directory)
        check(location.native && location.connection != null) { "OpenCode native service is not running" }
        check(location.connection.operations.containsAll(RustOpenCodeRuntime.nativePtyManagementOperations +
            RustOpenCodeRuntime.nativePtySocketOperations)) { "当前 OpenCode 版本未声明完整的原生终端协议。" }
        val first = api("GET", "/pty", location = location).getOrThrow()
        val canonical = OpenCodePtyProtocol.directory(first)
        val pinned = McpLocation(canonical, location.base, location.native, location.runtimeId, location.connection)
        checkLocation(pinned, requireRunning = true)
        val binding = checkNotNull(location.connection)
        return OpenCodePtyManager(canonical, binding.generation, connect = { id, listener ->
            checkLocation(pinned, requireRunning = true)
            val target = (pinned.base + "/api/opencode/x/pty/$id/connect-token").toHttpUrl()
                .newBuilder().addQueryParameter("location[directory]", canonical).build()
            val tokenRequest = Request.Builder().url(target).header("x-opencode-ticket", "1")
                .post("{}".toRequestBody(jsonType)).build()
            val response = OpenCodeJson.parseToJsonElement(execute(tokenRequest, binding,
                directClient.newBuilder().callTimeout(5, TimeUnit.SECONDS).build(), scopedNative = true))
            val ticket = OpenCodePtyProtocol.ticket(response, canonical)
            checkLocation(pinned, requireRunning = true)
            val request = RustOpenCodeRuntime.nativePtySocketRequest(nativeContext(), binding, id, canonical, ticket)
            directClient.newWebSocket(request, listener)
        }) { method, route, body ->
            api(method, route, body, pinned).getOrThrow()
        }
    }

    // ---- OpenCode API (relayed)

    /** Location-owned operations must not jump to another runtime generation or server. */
    class McpLocation internal constructor(
        val directory: String?,
        internal val base: String,
        internal val native: Boolean,
        internal val runtimeId: String?,
        internal val connection: RustOpenCodeRuntime.Connection?
    ) {
        val isNative: Boolean get() = native
        val isNativeConnected: Boolean get() = native && connection != null
        fun supportsNativeOperation(id: String): Boolean = native && connection?.operations?.contains(id) == true
    }

    suspend fun mcpLocation(directory: String?, sessionId: String? = null): McpLocation = withContext(Dispatchers.IO) {
        require(directory == null || (directory.startsWith("/") && '\u0000' !in directory))
        val native = usesRustRuntime()
        val context = if (native) nativeContext() else null
        val runtimeId = sessionRuntimeId(sessionId)
        check(!native || sessionId == null || runtimeId != null) {
            "OpenCode 会话所属运行环境尚未确认，请刷新原生会话列表后重试。"
        }
        val connection = context?.let {
            if (runtimeId != null) RustOpenCodeRuntime.bindForRuntime(it, runtimeId)
            else RustOpenCodeRuntime.activeConnection(it)
        }
        McpLocation(directory, connection?.host?.baseUrl ?: AuthPreferences.currentBridgeHttpUrl.trimEnd('/'), native,
            connection?.runtimeId ?: runtimeId ?: context?.let { ai.antigem.data.local.RuntimeEnvironments.current(it).id },
            connection)
    }

    /** Pin the full catalogue query to one authenticated generation, including cold start. */
    internal suspend fun catalogLocation(sessionId: String? = null): McpLocation = withContext(Dispatchers.IO) {
        if (!usesRustRuntime()) return@withContext mcpLocation(null)
        val context = nativeContext()
        val owner = sessionRuntimeId(sessionId)
        check(sessionId == null || owner != null) { "OpenCode 会话所属运行环境尚未确认。" }
        val binding = if (owner == null) nativeSession()
            else RustOpenCodeRuntime.bindForRuntime(context, owner)
        McpLocation(null, binding.host.baseUrl, true, binding.runtimeId, binding)
    }

    /** A catalog query must pin its receiving server before reading any of its endpoints. */
    internal suspend fun catalogLocation(runtimeId: String?): McpLocation = withContext(Dispatchers.IO) {
        if (!usesRustRuntime()) {
            check(runtimeId == null) { "OpenCode 连接已切换。" }
            return@withContext mcpLocation(null)
        }
        val id = checkNotNull(runtimeId) { "无法确认 OpenCode 运行环境。" }
        val connection = RustOpenCodeRuntime.bindForRuntime(nativeContext(), id)
        McpLocation(null, connection.host.baseUrl, true, connection.runtimeId, connection)
    }

    internal suspend fun verifyLocation(location: McpLocation) = checkLocation(location, requireRunning = true)

    internal fun sameServer(a: McpLocation?, b: McpLocation): Boolean =
        a != null && a.base == b.base && a.native == b.native && a.runtimeId == b.runtimeId && a.connection == b.connection

    private suspend fun checkLocation(location: McpLocation, requireRunning: Boolean) {
        if (location.native != usesRustRuntime() ||
            (!location.native && location.base != AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))) throw OpenCodeLocationChangedException("OpenCode 连接已切换，请刷新。")
        if (location.native) {
            val context = nativeContext()
            if (location.connection == null &&
                ai.antigem.data.local.RuntimeEnvironments.current(context).id != location.runtimeId)
                throw OpenCodeLocationChangedException("OpenCode 运行环境已切换，请刷新。")
            val active = RustOpenCodeRuntime.activeConnection(context, location.runtimeId)
            if (active != location.connection || (requireRunning && active == null))
                throw OpenCodeLocationChangedException("OpenCode 服务已变化，请刷新后重试。")
        }
    }

    private fun segment(value: String): String {
        require(value.isNotBlank() && value != "." && value != "..")
        return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }

    /** One request to OpenCode's `/api{path}`; the JSON answer (JsonNull for an empty one). */
    // Optional native operations are gated by the authenticated schema of the
    // actual server generation. Older remote bridges keep their existing wire path.
    private fun optionalOperation(method: String, path: String): String? {
        val p = path.substringBefore('?').split('/').filter { it.isNotEmpty() }
        if (p.size >= 2 && p[0] == "session") {
            return when {
                p.size == 2 && p[1] != "active" && method == "PATCH" -> "session.update"
                p.size == 2 && p[1] != "active" && method == "DELETE" -> "session.remove"
                p.size == 3 && p[2] == "fork" && method == "POST" -> "session.fork"
                p.size == 3 && p[2] == "agent" && method == "POST" -> "session.switchAgent"
                p.size == 3 && p[2] == "model" && method == "POST" -> "session.switchModel"
                p.size == 3 && p[2] == "command" && method == "POST" -> "session.command"
                p.size == 3 && p[2] == "permission" && method == "GET" -> "session.permission.list"
                p.size == 5 && p[2] == "permission" && p[4] == "reply" && method == "POST" -> "session.permission.reply"
                p.size == 3 && p[2] == "form" && method == "GET" -> "session.form.list"
                p.size == 5 && p[2] == "form" && p[4] == "reply" && method == "POST" -> "session.form.reply"
                p.size == 4 && p[2] == "form" && method == "DELETE" -> "session.form.cancel"
                p.size == 3 && p[2] == "move" && method == "POST" -> "session.move"
                p.size == 3 && p[2] == "context" && method == "GET" -> "session.context"
                p.size == 3 && p[2] == "compact" && method == "POST" -> "session.compact"
                p.size == 3 && p[2] == "inbox" && method == "GET" -> "session.inbox.list"
                p.size == 4 && p[2] == "inbox" && method == "DELETE" -> "session.inbox.cancel"
                p.size == 4 && p[2] == "inbox" && method == "PATCH" -> "session.inbox.update"
                p.size == 4 && p[2] == "revert" && p[3] == "stage" && method == "POST" -> "session.revert.stage"
                p.size == 3 && p[2] == "revert" && method == "DELETE" -> "session.revert.clear"
                p.size == 4 && p[2] == "revert" && p[3] == "commit" && method == "POST" -> "session.revert.commit"
                else -> null
            }
        }
        return when {
            p == listOf("config") && method == "GET" -> "config.get"
            p == listOf("experimental", "generate", "text") && method == "POST" -> "experimental.generate.text"
            p == listOf("pty") && method == "GET" -> "pty.list"
            p == listOf("pty") && method == "POST" -> "pty.create"
            p.size == 2 && p[0] == "pty" && method == "GET" -> "pty.get"
            p.size == 2 && p[0] == "pty" && method == "PUT" -> "pty.update"
            p.size == 2 && p[0] == "pty" && method == "DELETE" -> "pty.remove"
            p.size == 3 && p[0] == "pty" && p[2] == "connect-token" && method == "POST" -> "pty.connect.token"
            p.size == 3 && p[0] == "pty" && p[2] == "connect" && method == "GET" -> "pty.connect"
            p == listOf("experimental", "session", "import") && method == "POST" -> "experimental.session.import"
            p == listOf("plugin") && method == "GET" -> "plugin.list"
            p == listOf("plugin", "check") && method == "POST" -> "plugin.check"
            p == listOf("plugin", "update") && method == "POST" -> "plugin.update"
            p == listOf("mcp") && method == "GET" -> "mcp.list"
            p == listOf("mcp", "resource") && method == "GET" -> "mcp.resource.catalog"
            p == listOf("permission", "saved") && method == "GET" -> "permission.saved.list"
            p.size == 3 && p[0] == "permission" && p[1] == "saved" && method == "PATCH" -> "permission.saved.update"
            p.size == 3 && p[0] == "permission" && p[1] == "saved" && method == "DELETE" -> "permission.saved.remove"
            p.size == 4 && p[0] == "experimental" && p[1] == "mcp" && method == "POST" ->
                when (p[3]) {
                    "connect" -> "experimental.mcp.connect"
                    "disconnect" -> "experimental.mcp.disconnect"
                    else -> null
                }
            p.size == 2 && p[0] == "integration" && method == "GET" -> "integration.get"
            else -> null
        }
    }

    suspend fun api(method: String, path: String, body: JsonElement? = null,
        location: McpLocation? = null): Result<JsonElement> = runCatching {
        if (location != null) checkLocation(location, requireRunning = true)
        val rb = when {
            body != null -> OpenCodeJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)
            method == "POST" || method == "PUT" || method == "PATCH" -> "{}".toRequestBody(jsonType)
            else -> null
        }
        val target = (location?.base?.let { "$it/api/opencode/x$path" } ?: url("/x$path")).toHttpUrl()
            .newBuilder().apply { location?.directory?.let { addQueryParameter("location[directory]", it) } }.build()
        val native = location?.native ?: usesRustRuntime()
        val segments = target.pathSegments
        val sessionId = segments.getOrNull(4)?.takeIf { segments.getOrNull(3) == "session" }
        val runtimeId = if (native) sessionRuntimeId(sessionId) else null
        // A scoped read may discover a session from that server's authenticated list.
        // An unscoped session operation must never start the currently selected guest.
        check(!native || sessionId == null || sessionId == "active" || runtimeId != null ||
            (location != null && method == "GET")) {
            "OpenCode 会话所属运行环境尚未确认，请刷新原生会话列表后重试。"
        }
        check(runtimeId == null || location == null || location.runtimeId == runtimeId) {
            "OpenCode 会话所属的运行环境与请求绑定不一致。"
        }
        val binding = when {
            !native -> null
            location?.connection != null -> location.connection
            method == "POST" && path == "/session" -> RustOpenCodeRuntime.bindForNewSession(nativeContext()).also {
                check(location == null || location.connection == it) { "OpenCode 服务已变化，请刷新后重试。" }
            }
            runtimeId != null -> RustOpenCodeRuntime.bindForRuntime(nativeContext(), runtimeId)
            else -> nativeSession()
        }
        val operation = optionalOperation(method, path)
        if (binding != null && operation != null && operation !in binding.operations)
            error("当前 OpenCode 版本未声明此能力：$operation。")
        val text = execute(Request.Builder().url(target).method(method, rb).build(), binding,
            scopedNative = native)
        if (location != null) checkLocation(location, requireRunning = true)
        val result = if (text.isBlank()) JsonNull else OpenCodeJson.parseToJsonElement(text)
        if (binding != null && (path == "/session" && method == "POST" ||
                sessionId != null && (segments.size == 5 && method == "GET" || path.endsWith("/fork") && method == "POST"))) {
            result.obj().o("data").str("id")?.let { rememberSessionRuntime(it, binding.runtimeId) }
        }
        result
    }.onFailure { if (it is CancellationException) throw it }

    internal data class CursorPage(val items: List<JsonObject>, val complete: Boolean)

    /** v2 cursors carry the original filters and order. Do not rebuild them or
     * pretend a failed/truncated traversal is an authoritative full snapshot. */
    internal suspend fun readCursorPages(path: String, scope: McpLocation, maxPages: Int): Result<CursorPage> = runCatching {
        require(maxPages > 0)
        val items = linkedMapOf<String, JsonObject>()
        val seen = hashSetOf<String>()
        var nextPath = path
        repeat(maxPages) {
            val body = get(nextPath, scope).getOrThrow().obj() ?: error("OpenCode 未返回分页对象。")
            val page = body.a("data") ?: error("OpenCode 未返回分页数据。")
            for (entry in page) {
                val item = entry.obj() ?: error("OpenCode 分页记录无效。")
                val id = item.str("id") ?: error("OpenCode 分页记录缺少 ID。")
                items[id] = item
            }
            val next = body.o("cursor").str("next")
            if (next.isNullOrBlank()) return@runCatching CursorPage(items.values.toList(), true)
            if (page.isEmpty() || !seen.add(next)) return@runCatching CursorPage(items.values.toList(), false)
            val route = path.substringBefore('?')
            // The cursor owns filters/order; limit is a separate request option.
            val limit = path.substringAfter('?', "").split('&').firstOrNull { it.startsWith("limit=") }
            nextPath = "$route?cursor=${java.net.URLEncoder.encode(next, "UTF-8")}" + (limit?.let { "&$it" } ?: "")
        }
        CursorPage(items.values.toList(), false)
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun get(path: String, location: McpLocation? = null) = api("GET", path, location = location)
    suspend fun post(path: String, body: JsonElement? = null, location: McpLocation? = null) = api("POST", path, body, location)

    /**
     * OpenCode's live events (every session), reconnecting until the collector stops. [onConnected] runs after each
     * (re)connection so the caller can resync what it may have missed.
     */
    fun events(onConnected: suspend (McpLocation) -> Unit, onDisconnected: suspend (Throwable?) -> Unit,
        pinned: McpLocation? = null): Flow<JsonObject> = flow {
        var backoff = 1_000L
        while (currentCoroutineContext().isActive) {
            var failure: Throwable? = null
            try {
                // Capture the exact generation that owns the stream, including cold starts.
                val native = usesRustRuntime()
                val binding = if (native) pinned?.connection ?: nativeSession() else null
                val location = pinned ?: mcpLocation(null)
                check(location.native == native && location.connection == binding) { "OpenCode 事件连接已变化。" }
                checkLocation(location, requireRunning = true)
                val req = Request.Builder().url("${location.base}/api/opencode/x/event")
                    .header("Accept", "text/event-stream").get().build()
                val call = if (binding != null) directStreamClient.newCall(directRequest(req, binding))
                    else streamClient.newCall(req)
                readCall(call) { resp ->
                    if (resp.code == 503 && resp.peekBody(4096).string().contains("\"disabled\":true")) {
                        throw OpenCodeUnavailableException("服务器上的 OpenCode 已停用。", disabled = true)
                    }
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val source = resp.body?.source() ?: error("响应为空")
                    backoff = 1_000L
                    checkLocation(location, requireRunning = true)
                    onConnected(location)
                    val data = StringBuilder()
                    while (currentCoroutineContext().isActive) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.isEmpty() -> {
                                if (data.isNotEmpty()) {
                                    val event = OpenCodeJson.parseToJsonElement(data.toString()).obj()
                                        ?: throw java.io.IOException("Invalid OpenCode event payload")
                                    // A config reload invalidates location-owned permissions and forms.
                                    // Reopen the stream and run the existing authoritative resync instead
                                    // of treating the previous location snapshot as current.
                                    if (event.str("type") == "location.shutdown") {
                                        throw java.io.IOException("OpenCode location reloaded")
                                    }
                                    emit(event)
                                    data.setLength(0)
                                }
                            }
                            line.startsWith("data:") -> {
                                if (data.isNotEmpty()) data.append('\n')
                                data.append(line.removePrefix("data:").removePrefix(" "))
                                if (data.length > 16 * 1024 * 1024) throw java.io.IOException("OpenCode event exceeds limit")
                            }
                            // ": heartbeat" comments and other fields are ignored
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: OpenCodeUnavailableException) {
                onDisconnected(e)
                if (e.disabled || e.outdated) delay(60_000) else delay(backoff)
                continue
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failure = e
            }
            onDisconnected(failure)
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(15_000L)
        }
    }.flowOn(Dispatchers.IO).buffer(0)

    // ---- bridge endpoints

    suspend fun status(): Result<OpenCodeStatus> = runCatching {
        if (usesRustRuntime()) {
            val status = RustOpenCodeRuntime.status(nativeContext())
            OpenCodeStatus(success = true, installed = status.installed, running = status.running,
                binary = status.binary, version = status.version, error = status.error)
        } else OpenCodeJson.decodeFromString<OpenCodeStatus>(execute(Request.Builder().url(url("/status")).get().build()))
    }.onFailure { if (it is CancellationException) throw it }

    internal suspend fun nativeSessionRunning(id: String): Boolean? {
        val runtimeId = sessionRuntimeId(id) ?: return null
        val context = checkNotNull(app)
        val binding = RustOpenCodeRuntime.activeConnection(context, runtimeId) ?: return false
        return runCatching {
            val request = Request.Builder().url(url("/status")).get().build()
            val status = OpenCodeJson.decodeFromString<OpenCodeStatus>(execute(request, binding,
                nativeHttp = statusClient))
            status.success && status.running && RustOpenCodeRuntime.activeConnection(context, runtimeId) == binding
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun restart(): Result<Unit> = runCatching {
        if (usesRustRuntime()) {
            RustOpenCodeRuntime.session(nativeContext(), restart = true)
            return@runCatching
        }
        if (app?.let(RemoteServerManager::usesManagedRustOpenCode) == true) {
            RemoteServerManager.restartManagedRustServer(checkNotNull(app))
            return@runCatching
        }
        val r = OpenCodeJson.decodeFromString<SimpleResponse>(execute(Request.Builder().url(url("/restart")).post("{}".toRequestBody(jsonType)).build()))
        if (!r.success) error(r.error ?: "OpenCode 没有重启")
    }

    /** Local install/update is app-owned. Only a remote server owns its own job. */
    suspend fun startCliJob(action: String): Result<OpenCodeCliJob> = runCatching {
        require(action in setOf("install", "update"))
        if (!AuthPreferences.isRemoteEndpoint()) return@runCatching startLocalAgentCliJob(app, "opencode", action)
        if (app?.let(RemoteServerManager::usesManagedRustOpenCode) == true) {
            check(app?.let(RemoteServerManager::usesManagedRustOpenCodeComponent) == true) { "自定义 OpenCode 路径由服务器管理员更新。" }
            return@runCatching checkNotNull(remoteComponentJob("opencode", action)) { "服务器未返回组件任务。" }
        }
        val r = OpenCodeJson.decodeFromString<AgentCliJobResponse>(execute(Request.Builder().url(url("/cli/$action")).post("{}".toRequestBody(jsonType)).build()))
        if (!r.success) error(r.error ?: "无法开始 $action")
        r.job ?: OpenCodeCliJob(kind = action, running = true)
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun cliJob(): Result<OpenCodeCliJob?> = runCatching {
        if (!AuthPreferences.isRemoteEndpoint()) return@runCatching readLocalAgentCliJob(app, "opencode")
        if (app?.let(RemoteServerManager::usesManagedRustOpenCode) == true) {
            if (app?.let(RemoteServerManager::usesManagedRustOpenCodeComponent) != true) return@runCatching null
            return@runCatching remoteComponentJob("opencode")?.let { job ->
                if (!job.running && job.exit_code == 0)
                    job.copy(log = job.log + "\n请在所有远程任务结束后重启 Rust 服务以启用新版本。")
                else job
            }
        }
        val r = OpenCodeJson.decodeFromString<AgentCliJobResponse>(execute(Request.Builder().url(url("/cli/job")).get().build()))
        if (!r.success) error(r.error ?: "无法读取 CLI 任务")
        r.job
    }.onFailure { if (it is CancellationException) throw it }

    // ---- provider sign-in

    suspend fun integrations(): Result<List<OpenCodeAuth.Integration>> =
        get("/integration").map { OpenCodeAuth.integrations(it.obj().a("data")) }

    /** Starts an OAuth sign-in ([answer]: the method's form). */
    suspend fun startOAuth(integrationId: String, methodId: String, answer: Map<String, JsonElement>,
        location: McpLocation? = null): Result<OpenCodeAuth.Attempt> =
        post("/integration/${segment(integrationId)}/connect/oauth", kotlinx.serialization.json.buildJsonObject {
            put("methodID", kotlinx.serialization.json.JsonPrimitive(methodId))
            if (answer.isNotEmpty()) put("answer", JsonObject(answer))
            put("label", kotlinx.serialization.json.JsonPrimitive("Added from AntiGem"))
        }, location).mapCatching { OpenCodeAuth.attempt(it.obj()) ?: error("OpenCode 没有开始登录") }

    suspend fun oauthStatus(integrationId: String, attemptId: String, location: McpLocation? = null): Result<OpenCodeAuth.AttemptStatus> =
        get("/integration/${segment(integrationId)}/connect/oauth/${segment(attemptId)}", location).map { OpenCodeAuth.status(it.obj()) }

    /** Finishes a sign-in that gave a code to paste. */
    suspend fun completeOAuth(integrationId: String, attemptId: String, code: String, location: McpLocation? = null): Result<Unit> =
        post("/integration/${segment(integrationId)}/connect/oauth/${segment(attemptId)}/complete", kotlinx.serialization.json.buildJsonObject {
            put("code", kotlinx.serialization.json.JsonPrimitive(code))
        }, location).map { }

    suspend fun cancelOAuth(integrationId: String, attemptId: String, location: McpLocation? = null): Result<Unit> =
        api("DELETE", "/integration/${segment(integrationId)}/connect/oauth/${segment(attemptId)}", location = location).map { }

    /** Uses credentials already on the server (Claude Code's login, an AWS profile, gcloud). */
    suspend fun connectExternal(integrationId: String, methodId: String, answer: Map<String, JsonElement>, location: McpLocation? = null): Result<Unit> =
        post("/integration/${segment(integrationId)}/connect/external", kotlinx.serialization.json.buildJsonObject {
            put("methodID", kotlinx.serialization.json.JsonPrimitive(methodId))
            if (answer.isNotEmpty()) put("answer", JsonObject(answer))
            put("label", kotlinx.serialization.json.JsonPrimitive("Added from AntiGem"))
        }, location).map { }

    suspend fun connectKey(integrationId: String, key: String, answer: Map<String, JsonElement> = emptyMap(), label: String = "Added from AntiGem",
        location: McpLocation? = null): Result<Unit> =
        post("/integration/${segment(integrationId)}/connect/key", kotlinx.serialization.json.buildJsonObject {
            put("key", kotlinx.serialization.json.JsonPrimitive(key))
            if (answer.isNotEmpty()) put("answer", JsonObject(answer))
            put("label", kotlinx.serialization.json.JsonPrimitive(label))
        }, location).map { }

    /** The saved accounts (the bridge leaves their secrets out). */
    suspend fun credentials(): Result<List<OpenCodeAuth.Credential>> = runCatching {
        if (usesRustRuntime()) {
            // Match the legacy response's allowlist. Never expose credential values.
            val data = get("/credential").getOrThrow().obj().a("data").orEmpty()
            val safe = data.mapNotNull { it.obj() }.map { item ->
                JsonObject(item.filterKeys { it in setOf("id", "integrationID", "label", "active") } +
                    listOfNotNull(item.o("value")?.get("type")?.let { "type" to it }).toMap())
            }
            return@runCatching OpenCodeAuth.credentials(kotlinx.serialization.json.JsonArray(safe))
        }
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/credentials")).get().build())).obj()
        if (o.bool("success") == false) error(o.str("error") ?: "Could not list the accounts")
        OpenCodeAuth.credentials(o.a("credentials"))
    }

    suspend fun activateCredential(id: String): Result<Unit> = post("/credential/$id/activate").map { }
    suspend fun removeCredential(id: String): Result<Unit> = api("DELETE", "/credential/$id").map { }

    /** Server mode: hands the 127.0.0.1 address a browser sign-in came back to over to the server (see the bridge). */
    suspend fun forwardOAuthCallback(callbackUrl: String, location: McpLocation? = null): Result<Unit> = runCatching {
        if (location != null) checkLocation(location, requireRunning = true)
        if (location?.native ?: usesRustRuntime()) {
            withContext(Dispatchers.IO) {
                checkNotNull(RustOpenCodeRuntime.activeConnection(nativeContext(), location?.runtimeId)) {
                    "OpenCode 服务已停止，请重新开始登录。"
                }
                // The provider callback belongs to this device, not the legacy
                // bridge. Accept only an explicit loopback OAuth callback.
                val raw = callbackUrl.trim()
                val uri = java.net.URI(raw)
                val target = raw.toHttpUrlOrNull()
                require(target != null && uri.scheme == "http" && uri.port in 1..65535 &&
                    uri.rawUserInfo == null && target.host in setOf("127.0.0.1", "localhost", "::1") &&
                    target.encodedPath.contains("callback", ignoreCase = true) &&
                    (!target.queryParameter("code").isNullOrBlank() ||
                        !target.queryParameter("state").isNullOrBlank())) {
                    "请粘贴浏览器返回的完整本地登录回调地址。"
                }
                val request = Request.Builder().url(target.newBuilder().host("127.0.0.1")
                    .fragment(null).build()).get().build()
                val callbackClient = directClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
                readCall(callbackClient.newCall(request)) { response ->
                    check(response.code in 200..399) { "登录回调失败：HTTP ${response.code}" }
                }
            }
            return@runCatching
        }
        val body = OpenCodeJson.encodeToString(JsonElement.serializer(), kotlinx.serialization.json.buildJsonObject {
            put("url", kotlinx.serialization.json.JsonPrimitive(callbackUrl))
        }).toRequestBody(jsonType)
        val callbackEndpoint = location?.base?.let { "$it/api/opencode/oauth-callback" } ?: url("/oauth-callback")
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(callbackEndpoint).post(body).build(),
            scopedNative = location?.native)).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "The server could not finish the sign-in")
    }

    /** Names of the MCP servers the app added (kept in the bridge's OpenCode config). */
    suspend fun mcpServers(): Result<Set<String>> = runCatching {
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/mcp")).get().build())).obj()
        if (o.bool("success") == false) error(o.str("error") ?: "Could not list the MCP servers")
        o.o("servers")?.keys ?: emptySet()
    }

    /** One MCP server as Settings shows it. [saved]: added from the app (it can be removed there). */
    data class McpServer(val name: String, val saved: Boolean, val config: JsonObject?, val status: String?, val error: String?,
        val integrationId: String? = null, val title: String? = null)

    data class OpenCodeMcpResource(
        val server: String, val name: String, val uri: String,
        val description: String? = null, val mimeType: String? = null
    )
    data class OpenCodeMcpResourceTemplate(
        val server: String, val name: String, val uriTemplate: String,
        val description: String? = null, val mimeType: String? = null
    )
    data class OpenCodeMcpResourceCatalog(
        val resources: List<OpenCodeMcpResource>,
        val templates: List<OpenCodeMcpResourceTemplate>
    )

    /** Read the native resource catalogue; this is discovery only, not resource content. */
    suspend fun mcpResourceCatalog(location: McpLocation): Result<OpenCodeMcpResourceCatalog> =
        get("/mcp/resource", location).mapCatching { response ->
            val data = response.obj().o("data") ?: error("OpenCode 未返回 MCP 资源目录。")
            val rawResources = data.a("resources") ?: error("OpenCode MCP 资源目录缺少 resources。")
            require(rawResources.size <= 2000) { "MCP 资源目录超过安全读取上限。" }
            val resources = rawResources.mapIndexed { index, raw ->
                val item = raw.obj() ?: error("MCP 资源记录 #${index + 1} 无效。")
                OpenCodeMcpResource(
                    server = item.str("server").orEmpty(),
                    name = item.str("name")?.takeIf { it.isNotBlank() } ?: error("MCP 资源缺少名称。"),
                    uri = item.str("uri")?.takeIf { it.isNotBlank() } ?: error("MCP 资源缺少 URI。"),
                    description = item.str("description"),
                    mimeType = item.str("mimeType")
                )
            }
            val rawTemplates = data.a("templates").orEmpty()
            require(rawTemplates.size <= 2000) { "MCP 资源模板目录超过安全读取上限。" }
            val templates = rawTemplates.mapIndexed { index, raw ->
                val item = raw.obj() ?: error("MCP 资源模板 #${index + 1} 无效。")
                OpenCodeMcpResourceTemplate(
                    server = item.str("server").orEmpty(),
                    name = item.str("name")?.takeIf { it.isNotBlank() } ?: error("MCP 资源模板缺少名称。"),
                    uriTemplate = item.str("uriTemplate")?.takeIf { it.isNotBlank() } ?: error("MCP 资源模板缺少 URI 模板。"),
                    description = item.str("description"),
                    mimeType = item.str("mimeType")
                )
            }
            OpenCodeMcpResourceCatalog(resources, templates)
        }.onFailure { if (it is CancellationException) throw it }

    data class OpenCodeSavedPermission(
        val id: String, val projectId: String, val action: String, val resource: String
    )

    suspend fun savedPermissions(location: McpLocation): Result<List<OpenCodeSavedPermission>> =
        get("/permission/saved", location).mapCatching { response ->
            val entries = response.obj().a("data") ?: error("OpenCode 未返回已保存权限规则。")
            require(entries.size <= 2000) { "已保存权限规则超过安全读取上限。" }
            entries.mapIndexed { index, raw ->
                val item = raw.obj() ?: error("权限规则 #${index + 1} 无效。")
                OpenCodeSavedPermission(
                    id = item.str("id")?.takeIf { it.isNotBlank() } ?: error("权限规则缺少 ID。"),
                    projectId = item.str("projectID")?.takeIf { it.isNotBlank() } ?: error("权限规则缺少项目身份。"),
                    action = item.str("action")?.takeIf { it.isNotBlank() } ?: error("权限规则缺少操作。"),
                    resource = item.str("resource").orEmpty()
                )
            }
        }.onFailure { if (it is CancellationException) throw it }

    suspend fun updateSavedPermission(
        id: String, action: String, resource: String, location: McpLocation
    ): Result<Unit> = api("PATCH", "/permission/saved/${segment(id)}", buildJsonObject {
        put("action", kotlinx.serialization.json.JsonPrimitive(action))
        put("resource", kotlinx.serialization.json.JsonPrimitive(resource))
    }, location).mapCatching { response ->
        val updated = response.obj().o("data") ?: error("OpenCode 未确认权限规则更新。")
        check(updated.str("id") == id && updated.str("action") == action && updated.str("resource") == resource) {
            "OpenCode 返回的权限规则与提交内容不一致。"
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun removeSavedPermission(id: String, location: McpLocation): Result<Unit> =
        api("DELETE", "/permission/saved/${segment(id)}", location = location).map { }

    /** Server-generated projected transcript; never reconstruct from display messages. */
    internal suspend fun exportNativeSession(id: String, sanitize: Boolean, location: McpLocation): Result<String> = runCatching {
        check(location.native && location.connection?.operations?.contains("experimental.session.export") == true) {
            "当前原生 OpenCode 版本未声明兼容的会话导出接口。"
        }
        verifyLocation(location)
        val target = "${location.base}/api/opencode/x/experimental/session/${segment(id)}/export"
            .toHttpUrl().newBuilder().addQueryParameter("sanitize", sanitize.toString()).build()
        val text = execute(Request.Builder().url(target).get().build(), location.connection,
            scopedNative = true, maxResponseBytes = 16L * 1024 * 1024)
        val data = OpenCodeJson.parseToJsonElement(text).obj().o("data") ?: error("OpenCode 未返回原生会话归档。")
        check(data.o("info").str("id") == id && data.a("messages") != null) {
            "OpenCode 原生会话归档身份或结构不匹配。"
        }
        verifyLocation(location)
        text
    }.onFailure { if (it is CancellationException) throw it }

    internal suspend fun importNativeSession(
        info: JsonObject, messages: kotlinx.serialization.json.JsonArray, destination: String, location: McpLocation
    ): Result<String> = runCatching {
        check(location.native && location.connection?.operations?.contains("experimental.session.import") == true) {
            "当前原生 OpenCode 版本未声明兼容的会话导入接口。"
        }
        val id = info.str("id") ?: error("归档缺少会话 ID。")
        require(destination.startsWith("/") && '\u0000' !in destination)
        val payload = buildJsonObject {
            put("info", info)
            put("messages", messages)
            put("location", buildJsonObject { put("directory", JsonPrimitive(destination)) })
        }
        require(payload.toString().toByteArray(Charsets.UTF_8).size <= 16 * 1024 * 1024) { "导入请求超过 16 MiB 上限。" }
        val result = post("/experimental/session/import", payload, location).getOrThrow().obj().o("data")
        check(result.str("id") == id && result.o("location").str("directory") == destination) {
            "导入后的会话或目标位置尚未确认，请刷新历史检查，不要直接重试。"
        }
        id
    }.onFailure { if (it is CancellationException) throw it }

    /** A 204 only acknowledges admission; the native runner may move at a later boundary. */
    internal suspend fun moveNativeSession(id: String, directory: String, location: McpLocation): Result<Unit> =
        runCatching {
            check(location.supportsNativeOperation("session.move")) { "当前原生 OpenCode 不支持会话移动。" }
            require(directory.startsWith("/") && '\u0000' !in directory)
            post("/session/${segment(id)}/move", buildJsonObject {
                put("directory", JsonPrimitive(directory))
                put("delivery", JsonPrimitive("queue"))
            }, location).getOrThrow()
            Unit
        }.onFailure { if (it is CancellationException) throw it }

    data class NativePlugin(
        val id: String?, val sourceType: String, val target: String?, val path: String?,
        val version: String?, val outdated: Boolean, val updating: Boolean,
        val state: String, val failure: String?, val features: List<String>
    )

    private fun decodePlugins(response: JsonElement, location: McpLocation): List<NativePlugin> {
        val body = response.obj() ?: error("OpenCode 未返回插件目录。")
        val directory = body.o("location").str("directory") ?: error("插件目录缺少原生工作区。")
        check(directory == location.directory) { "插件目录工作区不匹配，请刷新。" }
        val entries = body.a("data") ?: error("插件目录缺少数据。")
        require(entries.size <= 512) { "插件目录超过读取上限。" }
        return entries.map { raw ->
            val item = raw.obj() ?: error("无效的插件记录。")
            val source = item.o("source") ?: error("插件缺少来源。")
            val state = item.o("state") ?: error("插件缺少状态。")
            val features = item.o("features") ?: error("插件缺少能力描述。")
            val sourceType = source.str("type") ?: error("插件来源缺少类型。")
            val status = state.str("status") ?: error("插件状态缺少类型。")
            val target = source.str("target")
            check(sourceType != "package" || !target.isNullOrBlank()) { "包插件缺少官方更新目标。" }
            NativePlugin(item.str("id"), sourceType, target, source.str("path"),
                source.str("version"), source.bool("outdated") == true, source.bool("updating") == true,
                status, state.str("error")?.take(500),
                listOf("server", "tui", "rpc", "gui").filter { features.bool(it) == true })
        }
    }

    internal suspend fun listNativePlugins(location: McpLocation, checkUpdates: Boolean = false): Result<List<NativePlugin>> =
        runCatching {
            val operation = if (checkUpdates) "plugin.check" else "plugin.list"
            check(location.supportsNativeOperation(operation)) { "当前 OpenCode 未声明 $operation 能力。" }
            val response = if (checkUpdates) post("/plugin/check", buildJsonObject { }, location)
                else get("/plugin", location)
            decodePlugins(response.getOrThrow(), location)
        }.onFailure { if (it is CancellationException) throw it }

    internal suspend fun updateNativePlugin(target: String, location: McpLocation): Result<Unit> =
        runCatching {
            check(location.supportsNativeOperation("plugin.update")) { "当前 OpenCode 不支持插件更新。" }
            post("/plugin/update", buildJsonObject {
                put("targets", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(target))))
            }, location).getOrThrow()
            Unit
        }.onFailure { if (it is CancellationException) throw it }

    /** Runtime-only controls, deliberately distinct from persisted app assignments. */
    suspend fun setMcpConnected(name: String, enabled: Boolean, location: McpLocation): Result<Unit> =
        post("/experimental/mcp/${segment(name)}/${if (enabled) "connect" else "disconnect"}", location = location).map { }

    suspend fun mcpIntegration(integrationId: String, location: McpLocation): Result<OpenCodeAuth.Integration> =
        get("/integration/${segment(integrationId)}", location).mapCatching { body ->
            val item = body.obj().o("data") ?: error("OpenCode 未返回认证方式。")
            OpenCodeAuth.integrations(kotlinx.serialization.json.JsonArray(listOf(item)))
                .singleOrNull()?.takeIf { it.id == integrationId } ?: error("MCP 认证身份不匹配。")
        }

    /** The servers the app added plus every server OpenCode reports (the user's own config included), with their status. */
    suspend fun mcpList(location: McpLocation? = null): Result<List<McpServer>> = runCatching {
        if (location != null) checkLocation(location, requireRunning = false)
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/mcp")).get().build(),
            runtimeId = location?.runtimeId)).obj()
        if (o.bool("success") == false) error(o.str("error") ?: "Could not list the MCP servers")
        val saved = o.o("servers") ?: JsonObject(emptyMap())
        val liveStatus = if (managedRemote()) get("/mcp", location).getOrThrow().obj()
        else if (location != null) {
            if (location.native && location.connection == null) null
            else if (!location.native && o.o("status") == null) null
            else get("/mcp", location).getOrThrow().obj()
        } else if (usesRustRuntime()) {
            val binding = RustOpenCodeRuntime.activeConnection(nativeContext())
            binding?.let {
                OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/x/mcp")).get().build(), it)).obj()
            }
        } else o.o("status")
        if (location != null) checkLocation(location, requireRunning = false)
        val live = liveStatus.a("data").orEmpty().mapNotNull { it.obj() }.associateBy { it.str("name").orEmpty() }
        (saved.keys + live.keys).filter { it.isNotBlank() }.distinct().sorted().map { name ->
            val st = live[name]?.o("status")
            McpServer(name, name in saved.keys, saved[name]?.obj(), st.str("status"), st.str("error"),
                live[name].str("integrationID"), live[name].str("title"))
        }
    }.onFailure { if (it is CancellationException) throw it }

    /** Adds (or replaces) a local MCP server (a command OpenCode starts) for every OpenCode chat. */
    suspend fun addLocalMcp(name: String, command: List<String>, env: Map<String, String>): Result<Unit> = runCatching {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("type", kotlinx.serialization.json.JsonPrimitive("local"))
            put("command", kotlinx.serialization.json.JsonArray(command.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            if (env.isNotEmpty()) put("environment", JsonObject(env.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
        }
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/mcp/$name"))
            .put(OpenCodeJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build())).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "Could not add the MCP server")
    }

    suspend fun removeMcp(name: String): Result<Unit> = runCatching {
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/mcp/$name")).delete().build())).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "Could not remove the MCP server")
    }

    /** Adds (or replaces) a remote MCP server for every OpenCode chat. */
    suspend fun addRemoteMcp(name: String, url: String, headers: Map<String, String>): Result<Unit> = runCatching {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("type", kotlinx.serialization.json.JsonPrimitive("remote"))
            put("url", kotlinx.serialization.json.JsonPrimitive(url))
            if (headers.isNotEmpty()) put("headers", kotlinx.serialization.json.JsonObject(headers.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
        }
        val o = OpenCodeJson.parseToJsonElement(execute(Request.Builder().url(url("/mcp/$name"))
            .put(OpenCodeJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build())).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "Could not add the MCP server")
    }

    suspend fun customProviders(): Result<List<OpenCodeCustomProvider>> = runCatching {
        val r = OpenCodeJson.decodeFromString<CustomProvidersResponse>(execute(Request.Builder().url(url("/custom-providers")).get().build()))
        if (!r.success) error(r.error ?: "无法读取自定义提供商")
        r.providers
    }

    /** Adds [p] (blank id) or updates it. */
    suspend fun saveCustomProvider(p: OpenCodeCustomProvider): Result<OpenCodeCustomProvider> = runCatching {
        val body = OpenCodeJson.encodeToString(p).toRequestBody(jsonType)
        val req = if (p.id.isBlank()) Request.Builder().url(url("/custom-providers")).post(body).build()
        else Request.Builder().url(url("/custom-providers/${p.id}")).put(body).build()
        val r = OpenCodeJson.decodeFromString<CustomProviderResponse>(execute(req))
        if (!r.success) error(r.error ?: "无法保存提供商")
        r.provider ?: p
    }

    suspend fun deleteCustomProvider(id: String): Result<Unit> = runCatching {
        val r = OpenCodeJson.decodeFromString<SimpleResponse>(execute(Request.Builder().url(url("/custom-providers/$id")).delete().build()))
        if (!r.success) error(r.error ?: "无法移除提供商")
    }

    /** Legacy server compatibility only. Normal chat uses the shared FileExplorerApi
     * streaming attachment path; never upload a native guest file to the old bridge. */
    suspend fun upload(fileName: String, base64: String, projectPath: String): Result<String> = runCatching {
        check(!usesRustRuntime()) { "原生 OpenCode 附件请使用公共文件上传服务。" }
        val body = kotlinx.serialization.json.buildJsonObject {
            put("filename", kotlinx.serialization.json.JsonPrimitive(fileName))
            put("base64Data", kotlinx.serialization.json.JsonPrimitive(base64))
            if (projectPath.isNotBlank()) put("projectPath", kotlinx.serialization.json.JsonPrimitive(projectPath))
        }
        val req = Request.Builder().url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/upload")
            .post(OpenCodeJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build()
        OpenCodeJson.parseToJsonElement(execute(req)).obj().str("path") ?: error("the server did not save the file")
    }

    /** The model ids an endpoint lists (`GET {base}/models`). [savedId]: use that provider's saved key when [apiKey] is blank. */
    suspend fun fetchModels(kind: String, baseUrl: String, apiKey: String, savedId: String = ""): Result<List<OpenCodeCustomModel>> = runCatching {
        val body = OpenCodeJson.encodeToString(FetchModelsRequest(kind, baseUrl, apiKey, savedId)).toRequestBody(jsonType)
        val r = OpenCodeJson.decodeFromString<FetchModelsResponse>(execute(Request.Builder().url(url("/custom-providers/fetch-models")).post(body).build()))
        if (!r.success) error(r.error ?: "无法获取模型列表")
        r.models
    }
}
