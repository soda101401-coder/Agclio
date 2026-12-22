package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentCliJobResponse
import ai.antigem.data.agent.pollRemoteAgentCliJob
import ai.antigem.data.agent.startRemoteAgentCliJob
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.SharedHttpClient
import android.content.Context

import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.RemoteServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

val CodexJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; isLenient = true }

/** Codex is turned off on the bridge, or the bridge has no Codex support yet. */
class CodexUnavailableException(message: String, val disabled: Boolean = false, val outdated: Boolean = false) : Exception(message)

/** An error Codex answered (a JSON-RPC error), or the bridge could not reach Codex at all ([unavailable]). */
class CodexRpcException(
    message: String, val code: Int? = null, val unavailable: Boolean = false,
    val outcomeUnknown: Boolean = false
) : Exception(message)

@Serializable
data class CodexStatus(
    val success: Boolean = false,
    val installed: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val binary: String? = null,
    val version: String? = null,
    val error: String? = null,
    val logs: List<String>? = null,
    val uptime_seconds: Long? = null,
    /** Codex comes from the Termux package repository (`pkg install codex`). */
    val termux_package: Boolean = false
)

typealias CodexCliJob = ai.antigem.data.agent.AgentCliJob

@Serializable
private data class SimpleResponse(val success: Boolean = false, val error: String? = null)

/** A turn's model and token use as Codex recorded them (history has neither). */
data class CodexTurnMeta(
    val model: String?,
    val effort: String?,
    val usage: ai.antigem.domain.model.TokenUsage?,
    val durationMs: Long?
)

/** One frame of the bridge's Codex event stream (see the bridge's pkg/codex). */
sealed class CodexSocketEvent {
    data object Opened : CodexSocketEvent()
    /** `bridge_state` (attached / spawned / exited) or `bridge_line` (one Codex notification or request). */
    data class Frame(val frame: JsonObject) : CodexSocketEvent()
    data class Closed(val error: String?, val disabled: Boolean = false, val outdated: Boolean = false) : CodexSocketEvent()
}

/**
 * Routes Codex App Server calls and events through the public bridge.
 */
class CodexBridgeClient(
    private val bridge: AgyBridgeService = AgyBridgeService.instance,
    private val context: Context? = null,
) {
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/codex" + path

    /** A cold app-server start can take a while on a phone (the bridge waits up to 45 s). */
    private val clientDelegate = lazy { bridge.client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build() }
    private val client by clientDelegate

    private val directClientDelegate = lazy {
        SharedHttpClient.root.newBuilder().proxy(java.net.Proxy.NO_PROXY)
            .retryOnConnectionFailure(false).readTimeout(150, TimeUnit.SECONDS).build()
    }
    private val directClient by directClientDelegate

    // Keep the HTTP upgrade bounded; OkHttp handles idle reads after the handshake.
    private val directWsClient by lazy {
        directClient.newBuilder()
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS).build()
    }

    /** Drops idle keep-alive sockets after backgrounding or network switches so the next RPC uses a fresh connection. */
    fun evictIdleConnections() {
        bridge.evictIdleConnections()
        if (directClientDelegate.isInitialized()) {
            directClientDelegate.value.connectionPool.evictAll()
        }
        if (clientDelegate.isInitialized()) {
            clientDelegate.value.connectionPool.evictAll()
        }
    }

    internal fun usesRustRuntime(): Boolean = !AuthPreferences.isRemoteEndpoint()

    private suspend fun direct(restart: Boolean = false) = withContext(Dispatchers.IO) {
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        checkNotNull(context) { "Codex local runtime is not initialized" }.let {
            check(RustCodexRuntime.managesLocal(it)) { "Rust Codex 服务不可用，请检查本地运行环境。" }
            if (!RustCodexRuntime.isAgentEnabled(it)) {
                throw CodexUnavailableException("Codex 已在智能体设置中停用。", disabled = true)
            }
            RustCodexRuntime.binding(it, restart)
        }
    }

    private suspend fun directOrRequireInstalled(restart: Boolean = false): RustCodexRuntime.Binding? =
        direct(restart).also { if (it == null && usesRustRuntime()) error("Codex 本地运行绑定不可用。") }

    private val threadEnvironments by lazy {
        context?.applicationContext?.getSharedPreferences("codex_thread_environments", Context.MODE_PRIVATE)
    }

    private val draftEnvironments = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun pinDraftRuntime(threadId: String) {
        if (AuthPreferences.isRemoteEndpoint()) return
        val app = context ?: return
        draftEnvironments.putIfAbsent(threadId, ai.antigem.data.local.RuntimeEnvironments.current(app).id)
    }

    internal fun forgetDraftRuntime(threadId: String) { draftEnvironments.remove(threadId) }

    internal fun runtimeIdForThread(threadId: String?): String? =
        if (threadId == null || AuthPreferences.isRemoteEndpoint()) null
        else draftEnvironments[threadId] ?: threadEnvironments?.getString(threadId, null)

    internal fun rememberThreadBinding(threadId: String, binding: RustCodexRuntime.Binding?) {
        if (binding == null || AuthPreferences.isRemoteEndpoint()) return
        val targetId = binding.runtime.identity.id
        val prior = runtimeIdForThread(threadId)
        if (prior == null || (prior != targetId && draftEnvironments[threadId] == null &&
                ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(prior, targetId))) {
            threadEnvironments?.edit()?.putString(threadId, targetId)?.apply()
        }
    }

    // Only an exact authenticated thread/read can recover a missing owner.
    private suspend fun discoverThreadBinding(threadId: String): RustCodexRuntime.Binding {
        val app = checkNotNull(context)
        suspend fun contains(binding: RustCodexRuntime.Binding): Boolean {
            return try {
                val result = readOnBinding(binding, "thread/read",
                    buildJsonObject { put("threadId", threadId) }, timeoutMs = 12_000)
                RustCodexRuntime.isActiveBinding(app, binding) &&
                    result.obj().o("thread").str("id") == threadId
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { false }
        }
        val candidates = RustCodexRuntime.activeBindings(app)
        val matches = candidates.filter { contains(it) }.toMutableList()
        val selected = ai.antigem.data.local.RuntimeEnvironments.current(app).id
        if (matches.isEmpty() && candidates.none { it.runtime.id == selected }) {
            val current = try {
                RustCodexRuntime.bindForRuntime(app, selected)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
            if (current != null && contains(current)) matches.add(current)
        }
        val match = matches.singleOrNull() ?: if (matches.size > 1 &&
            matches.all { ai.antigem.data.local.AgentPersistentStorage.isIndependentLinuxRuntimeId(it.runtime.id) }) {
            matches.firstOrNull { it.runtime.id == selected } ?: matches.first()
        } else error(if (matches.isEmpty())
            "未在当前及已连接的 Codex 环境中找到此会话，请打开原运行环境后重试。"
            else "多个 Codex 环境包含相同会话，无法确认唯一归属。")
        rememberThreadBinding(threadId, match)
        check(ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(
            runtimeIdForThread(threadId), match.runtime.id)) { "Codex 会话归属已变化。" }
        return match
    }

    suspend fun captureLocalBinding(threadId: String? = null): RustCodexRuntime.Binding? {
        if (!usesRustRuntime()) return null
        if (threadId == null) return directOrRequireInstalled()
        if (threadId.startsWith("codex-new-")) return bindForNewSession(threadId)
        val app = checkNotNull(context)
        val runtimeId = runtimeIdForThread(threadId) ?: return discoverThreadBinding(threadId)
        val currentId = ai.antigem.data.local.RuntimeEnvironments.current(app).id
        val adoptable = runtimeId != currentId &&
            ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(runtimeId, currentId)
        if (adoptable && RustCodexRuntime.activeBindings(app).none { it.runtime.id == runtimeId }) {
            RustCodexRuntime.bindForRuntime(app, currentId)?.let { adopted ->
                rememberThreadBinding(threadId, adopted)
                return adopted
            }
        }
        return checkNotNull(RustCodexRuntime.bindForRuntime(app, runtimeId)) {
            "此会话所属的 Codex 环境不可用：$runtimeId"
        }
    }

    internal suspend fun bindForNewSession(draftId: String? = null): RustCodexRuntime.Binding? {
        if (!usesRustRuntime()) return null
        val app = checkNotNull(context) { "Codex local runtime is not initialized" }
        if (draftId != null) pinDraftRuntime(draftId)
        val runtimeId = draftId?.let { runtimeIdForThread(it) }
        return checkNotNull(if (runtimeId == null) RustCodexRuntime.bindForNewSession(app)
            else RustCodexRuntime.bindForRuntime(app, runtimeId)) { "Codex 本地运行绑定不可用。" }
    }

    private fun requirePinnedBinding(binding: RustCodexRuntime.Binding) {
        check(context?.let { RustCodexRuntime.isActiveBinding(it, binding) } == true) {
            "Codex 服务实例已切换，请重新操作。"
        }
    }

    private fun directRequest(request: Request, binding: RustCodexRuntime.Binding): Request {
        val session = binding.session
        val target = session.baseUrl.toHttpUrl()
        return request.newBuilder()
            .url(request.url.newBuilder().scheme(target.scheme).host(target.host).port(target.port).build())
            .header(session.authHeaderName, "1")
            .header("x-agclio-codex-generation", binding.generation.toString())
            .build()
    }

    private suspend fun execute(request: Request, http: OkHttpClient = client,
        localHttp: OkHttpClient = directClient, binding: RustCodexRuntime.Binding? = null,
        allowLocalStart: Boolean = true, expectedRemote: String? = null): String = withContext(Dispatchers.IO) {
        if (expectedRemote != null) check(AuthPreferences.isRemoteEndpoint() &&
            AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == expectedRemote.trimEnd('/')) {
            "Codex 所属连接已切换，请刷新。"
        }
        val path = request.url.encodedPath
        val local = if (binding != null) {
            requirePinnedBinding(binding)
            binding
        } else if (path in setOf("/api/codex/status", "/api/codex/rpc", "/api/codex/requests", "/api/codex/turns-meta") ||
            (path.startsWith("/api/codex/requests/") && path.endsWith("/reply"))) {
            if (allowLocalStart) directOrRequireInstalled() else {
                check(AuthPreferences.isRemoteEndpoint()) { "Codex 所属连接已切换，请刷新。" }
                null
            }
        } else null
        val call = if (local == null) http.newCall(request) else localHttp.newCall(directRequest(request, local))
        call.execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val isJson = text.trimStart().let { it.startsWith("{") || it.startsWith("[") }
            if (resp.code == 404 && !isJson) throw CodexUnavailableException("这个服务器还不支持 Codex，请更新并重启服务器。", outdated = true)
            if (resp.code == 503 && text.contains("\"disabled\":true")) {
                throw CodexUnavailableException("服务器启动时关掉了 Codex，请重启服务器后再用。", disabled = true)
            }
            if (!resp.isSuccessful && !isJson) error(text.trim().take(200).ifBlank { "HTTP ${resp.code}" })
            text
        }
    }

    private fun post(path: String, body: JsonElement, target: String = url(path)) =
        Request.Builder().url(target).post(CodexJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build()

    // ---- Codex protocol (relayed)

    private val accountHttp by lazy { client.newBuilder().retryOnConnectionFailure(false).build() }

    /** Calls one app-server method; its result (JsonNull when it has none). */
    suspend fun rpc(method: String, params: JsonElement? = null, timeoutMs: Long? = null,
        binding: RustCodexRuntime.Binding? = null): Result<JsonElement> =
        rpcEnvelope(method, params, timeoutMs, binding).map { it.result }

    /** Permission catalogs stay on the route captured for the requesting conversation. */
    internal suspend fun readPermissionPolicy(method: String, params: JsonObject,
        binding: RustCodexRuntime.Binding?, expectedRemote: String?): Result<JsonElement> =
        rpcEnvelope(method, params, binding = binding, allowLocalStart = expectedRemote == null,
            expectedRemote = expectedRemote).map { it.result }

    /** A settings preview must not turn an absent or replaced local binding into a launch. */
    internal suspend fun readMcpOverviewConfig(binding: RustCodexRuntime.Binding?): Result<JsonElement> =
        rpcEnvelope("config/read", buildJsonObject { put("includeLayers", false) },
            binding = binding, allowLocalStart = false).map { it.result }

    internal fun sessionClient(binding: RustCodexRuntime.Binding): ai.antigem.data.session.AgclioSessionClient =
        ai.antigem.data.session.AgclioSessionClient(
            baseUrlProvider = { binding.session.baseUrl },
            headersProvider = {
                mapOf(
                    binding.session.authHeaderName to "1",
                    ai.antigem.data.session.AgclioSessionClient.CODEX_GENERATION_HEADER to binding.generation.toString(),
                )
            },
            httpClient = directClient,
        )

    internal suspend fun cancelViaRustSession(threadId: String): Result<Unit>? {
        if (!usesRustRuntime()) return null
        val binding = runCatching { captureLocalBinding(threadId) }.getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            return Result.failure(it)
        } ?: return null
        val useV2 = ai.antigem.data.session.AgclioSessionClient.CAPABILITY in binding.session.capabilities
        if (!useV2 && "codex-session-v1" !in binding.session.capabilities) return null
        return runCatching {
            val (path, body) = if (useV2) {
                "/api/v2/sessions/command" to buildJsonObject {
                    put("command", "cancel")
                    put("provider", "codex")
                    put("conversationId", threadId)
                }
            } else {
                "/api/v1/codex/turns/cancel" to buildJsonObject { put("threadId", threadId) }
            }
            val request = post("/rpc", body, binding.session.baseUrl + path)
            val reply = execute(request, binding = binding)
            withContext(Dispatchers.Default) { decodeRpcEnvelope(reply) }
            Unit
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    internal data class RpcEnvelope(val result: JsonElement, val eventNextSeq: Long?)

    internal suspend fun rpcEnvelope(method: String, params: JsonElement? = null, timeoutMs: Long? = null,
        binding: RustCodexRuntime.Binding? = null,
        allowLocalStart: Boolean = true, expectedRemote: String? = null): Result<RpcEnvelope> = runCatching {
        val threadId = params.obj().str("threadId")
        val runtimeId = runtimeIdForThread(threadId)
        check(runtimeId == null || binding == null ||
            ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(runtimeId, binding.runtime.identity.id)) {
            "Codex 会话所属的运行环境与请求绑定不一致。"
        }
        if (threadId != null && binding != null) rememberThreadBinding(threadId, binding)
        val route = binding ?: when {
            threadId != null -> captureLocalBinding(threadId)
            method == "thread/start" -> bindForNewSession()
            else -> null
        }
        val useV2 = route != null && method == "turn/start" && threadId != null &&
            ai.antigem.data.session.AgclioSessionClient.CAPABILITY in route.session.capabilities
        val sessionUrl = route?.takeIf {
            !useV2 && method == "turn/start" && threadId != null && "codex-session-v1" in it.session.capabilities
        }?.session?.baseUrl
        val body = if (useV2) {
            buildJsonObject {
                put("command", "send")
                put("provider", "codex")
                put("conversationId", threadId!!)
                put("params", params ?: JsonObject(emptyMap()))
                timeoutMs?.let { put("timeoutMs", it) }
            }
        } else {
            buildJsonObject {
                if (sessionUrl == null) put("method", method)
                put("params", params ?: JsonObject(emptyMap()))
                timeoutMs?.let { put("timeout_ms", it) }
            }
        }
        val request = when {
            useV2 -> post("/rpc", body, route!!.session.baseUrl + "/api/v2/sessions/command")
            sessionUrl != null -> post("/rpc", body, sessionUrl + "/api/v1/codex/turns/start")
            expectedRemote != null -> post("/rpc", body, expectedRemote.trimEnd('/') + "/api/codex/rpc")
            else -> post("/rpc", body)
        }
        val account = method == "account/login/start" || method == "account/login/cancel" || method == "account/logout"
        val reply = if (!allowLocalStart) {
            execute(request, binding = route, allowLocalStart = false, expectedRemote = expectedRemote)
        } else if (account) {
            execute(request, accountHttp, binding = route)
        } else {
            // The local bridge accepts up to 600s RPCs. Its own deadline
            // must precede the HTTP read/call deadline, and mutations are not retried.
            if (timeoutMs != null) {
                val transportMs = timeoutMs.coerceIn(1L, 600_000L) + 5_000L
                val bounded = directClient.newBuilder().retryOnConnectionFailure(false)
                    .readTimeout(transportMs, TimeUnit.MILLISECONDS)
                    .callTimeout(transportMs, TimeUnit.MILLISECONDS).build()
                val remote = client.newBuilder().retryOnConnectionFailure(false)
                    .readTimeout(transportMs, TimeUnit.MILLISECONDS)
                    .callTimeout(transportMs, TimeUnit.MILLISECONDS).build()
                execute(request, http = remote, localHttp = bounded, binding = route)
            } else execute(request, binding = route)
        }
        val envelope = withContext(Dispatchers.Default) {
            val outer = decodeRpcEnvelope(reply)
            if (useV2) {
                val inner = outer.result.obj()
                if (inner != null && inner.bool("success") == true) {
                    RpcEnvelope(inner["result"] ?: JsonNull, inner.long("event_next_seq")?.takeIf { it >= 0 })
                } else {
                    outer
                }
            } else {
                outer
            }
        }
        if (method == "thread/start" || method == "thread/fork") {
            envelope.result.obj().o("thread").str("id")?.let { rememberThreadBinding(it, route) }
        }
        envelope
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Read-only RPC on an already leased local binding. Never reroute or restart the host. */
    internal suspend fun readOnBinding(binding: RustCodexRuntime.Binding, method: String,
        params: JsonElement, timeoutMs: Long): JsonElement = withContext(Dispatchers.IO) {
        require(method in setOf("config/read", "fs/readDirectory", "fs/getMetadata", "fs/readFile",
            "thread/read", "thread/turns/list", "mcpServerStatus/list", "account/read"))
        if (method == "account/read") require(params.obj()?.get("refreshToken") == JsonPrimitive(false))
        requirePinnedBinding(binding)
        val body = buildJsonObject {
            put("method", method)
            put("params", params)
            put("timeout_ms", timeoutMs)
        }
        val session = binding.session
        val request = Request.Builder().url(session.baseUrl + "/api/codex/rpc")
            .header(session.authHeaderName, "1")
            .header("x-agclio-codex-generation", binding.generation.toString())
            .post(CodexJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build()
        directClient.newBuilder().callTimeout(timeoutMs + 2_000, TimeUnit.MILLISECONDS).build()
            .newCall(request).execute().use { response ->
                decodeRpcReply(response.body?.string().orEmpty()).also { requirePinnedBinding(binding) }
            }
    }

    private fun decodeRpcReply(reply: String): JsonElement = decodeRpcEnvelope(reply).result

    private fun decodeRpcEnvelope(reply: String): RpcEnvelope {
        val o = CodexJson.parseToJsonElement(reply).obj() ?: error("bad answer from the server")
        if (o.bool("success") != true) {
            throw CodexRpcException(
                o.str("error")?.take(400) ?: "Codex 没有响应",
                code = o.long("code")?.toInt(),
                unavailable = o.bool("codex_unavailable") == true,
                outcomeUnknown = o.str("outcome") == "unknown"
            )
        }
        return RpcEnvelope(o["result"] ?: JsonNull, o.long("event_next_seq")?.takeIf { it >= 0 })
    }

    private val requestHttp by lazy {
        client.newBuilder().retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()
    }
    private val directRequestHttp by lazy {
        directClient.newBuilder().retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()
    }

    /** Authoritative pending-request snapshot from the current bridge, not replayed UI state. */
    suspend fun pendingRequests(binding: RustCodexRuntime.Binding? = null): Result<List<JsonObject>> = runCatching {
        val body = CodexJson.parseToJsonElement(execute(Request.Builder().url(url("/requests")).get().build(),
            requestHttp, directRequestHttp, binding)).obj()
            ?: error("Invalid Codex pending requests response")
        check(body.bool("success") == true) { body.str("error") ?: "Unable to read Codex requests" }
        val entries = body["requests"] as? kotlinx.serialization.json.JsonArray ?: error("Missing Codex requests")
        entries.map { entry ->
            val item = entry.obj() ?: error("Invalid pending request")
            check(!item.str("key").isNullOrBlank() && !item.str("method").isNullOrBlank() &&
                item.o("params") != null) { "Invalid pending request fields" }
            item
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Answers a waiting request (approval, question) with [result]. */
    suspend fun reply(key: String, result: JsonElement, binding: RustCodexRuntime.Binding? = null): Result<Unit> = runCatching {
        val o = CodexJson.parseToJsonElement(execute(post("/requests/$key/reply", buildJsonObject { put("result", result) }), requestHttp, directRequestHttp, binding)).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "Codex 没有接受这次回答")
    }

    /**
     * Codex's live events (every chat) from bridge sequence number [since] on (-1: only new ones). The flow ends when
     * the socket closes; the caller reconnects with the last sequence number it saw.
     */
    fun events(since: Long): Flow<CodexSocketEvent> = eventsOnBinding(since, null)

    internal fun eventsOnBinding(since: Long, binding: RustCodexRuntime.Binding?): Flow<CodexSocketEvent> = callbackFlow {
        val wsUrl = url("/ws?since=$since").replaceFirst("http", "ws")
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(CodexSocketEvent.Opened)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { CodexJson.parseToJsonElement(text).obj() }.getOrNull()
                if (frame == null) {
                    trySend(CodexSocketEvent.Closed("Codex 事件协议解析失败，正在重新连接"))
                    close()
                    webSocket.cancel()
                    return
                }
                if (trySend(CodexSocketEvent.Frame(frame)).isFailure) {
                    // Reconnect from the last applied sequence instead of silently
                    // dropping a completion or retaining an unbounded backlog.
                    close()
                    webSocket.cancel()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(CodexSocketEvent.Closed(null))
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = runCatching { response?.peekBody(4096)?.string() }.getOrNull().orEmpty()
                trySend(
                    CodexSocketEvent.Closed(
                        t.message ?: "connection failed",
                        disabled = response?.code == 503 && body.contains("\"disabled\":true"),
                        outdated = response?.code == 404
                    )
                )
                close()
            }
        }
        val request = Request.Builder().url(wsUrl).build()
        val local = try {
            if (binding != null) binding.also(::requirePinnedBinding) else directOrRequireInstalled()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            trySend(CodexSocketEvent.Closed(failure.message))
            close()
            return@callbackFlow
        }
        val ws = if (local == null) bridge.wsClient.newWebSocket(request, listener)
        else directWsClient.newWebSocket(directRequest(request, local), listener)
        awaitClose { ws.cancel() }
        // The server's sequence/replay contract repairs overflow on reconnect.
    }.buffer(512)

    /** Each turn's model, effort, token use and duration (read by the bridge from the thread's record on disk). */
    suspend fun turnsMeta(threadId: String, binding: RustCodexRuntime.Binding? = null): Result<Map<String, CodexTurnMeta>> = runCatching {
        val pinned = binding ?: captureLocalBinding(threadId)
        check(pinned == null || ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(
            runtimeIdForThread(threadId), pinned.runtime.identity.id)) {
            "Codex 会话所属的运行环境与请求绑定不一致。"
        }
        if (pinned != null) rememberThreadBinding(threadId, pinned)
        val o = CodexJson.parseToJsonElement(execute(Request.Builder().url(url("/turns-meta?thread=" + java.net.URLEncoder.encode(threadId, "UTF-8"))).get().build(),
            binding = pinned)).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "no turn data")
        parseTurnsMeta(o)
    }

    companion object {
        /** The bridge's turns-meta answer → turn id → model, effort, usage and duration. */
        fun parseTurnsMeta(o: JsonObject?): Map<String, CodexTurnMeta> =
            o.o("turns")?.mapValues { (_, v) ->
                val t = v.obj()
                val u = t.o("usage")
                val model = t.str("model")?.ifBlank { null }
                CodexTurnMeta(
                    model = model,
                    effort = t.str("effort")?.ifBlank { null },
                    usage = u?.let {
                        val input = it.long("input_tokens") ?: 0
                        val cached = it.long("cached_input_tokens") ?: 0
                        ai.antigem.domain.model.TokenUsage(
                            promptTokens = (input - cached).coerceAtLeast(0).toInt(),
                            outputTokens = (it.long("output_tokens") ?: 0).toInt(),
                            cachedTokens = cached.toInt(),
                            cacheCreationTokens = (it.long("cache_write_input_tokens") ?: 0).toInt(),
                            totalTokens = (it.long("total_tokens") ?: 0).toInt(),
                            durationMs = t.long("duration_ms") ?: 0L,
                            model = model
                        )
                    },
                    durationMs = t.long("duration_ms")
                )
            }.orEmpty()
    }

    // ---- bridge endpoints

    suspend fun status(): Result<CodexStatus> = runCatching {
        val binding = try {
            if (usesRustRuntime()) {
                val app = checkNotNull(context)
                val id = ai.antigem.data.local.RuntimeEnvironments.current(app).id
                RustCodexRuntime.existingBinding(app, id) ?: run {
                    check(ai.antigem.data.local.LocalAgentLifecycleSignal.isFocused(
                        ai.antigem.domain.model.AgentKind.CODEX, id)) { "Codex is not active" }
                    direct()
                }
            } else direct()
        } catch (_: RustCodexRuntime.CliNotInstalled) {
            return@runCatching CodexStatus(success = true, installed = false)
        }
        CodexJson.decodeFromString<CodexStatus>(execute(Request.Builder().url(url("/status")).get().build(),
            binding = binding))
    }

    suspend fun restart(): Result<Unit> = runCatching {
        if (directOrRequireInstalled(restart = true) != null) return@runCatching
        if (context != null && RemoteServerManager.usesManagedRustCodex(context)) {
            RemoteServerManager.restartManagedRustServer(context)
            return@runCatching
        }
        val r = CodexJson.decodeFromString<SimpleResponse>(execute(post("/restart", JsonObject(emptyMap()))))
        if (!r.success) error(r.error ?: "无法重启 Codex")
    }

    /** Starts installing ("install") or updating ("update") Codex on the server. */
    suspend fun startCliJob(action: String): Result<CodexCliJob> = startRemoteAgentCliJob(
        agent = "codex",
        displayName = "Codex",
        action = action,
        managedRemote = context != null && RemoteServerManager.usesManagedRustCodex(context),
        managedComponent = context != null && RemoteServerManager.usesManagedRustCodexComponent(context),
    ) {
        val r = CodexJson.decodeFromString<AgentCliJobResponse>(execute(post("/cli/$action", JsonObject(emptyMap()))))
        if (!r.success) error(r.error ?: "无法开始 $action")
        r.job ?: CodexCliJob(kind = action, running = true)
    }

    suspend fun cliJob(): Result<CodexCliJob?> = pollRemoteAgentCliJob(
        agent = "codex",
        managedRemote = context != null && RemoteServerManager.usesManagedRustCodex(context),
        managedComponent = context != null && RemoteServerManager.usesManagedRustCodexComponent(context),
        completedNotice = "\n已安装到远程组件库；请在任务结束后重启 Codex 服务以启用新版本。",
    ) {
        val r = CodexJson.decodeFromString<AgentCliJobResponse>(execute(Request.Builder().url(url("/cli/job")).get().build()))
        if (!r.success) error(r.error ?: "无法读取 CLI 任务")
        r.job
    }

    /** Stores the attachment in the active Codex runtime and returns its CLI-visible path. */
    suspend fun upload(fileName: String, base64: String, projectPath: String,
        binding: RustCodexRuntime.Binding? = null): Result<String> = runCatching {
        val local = binding ?: directOrRequireInstalled()
        if (local != null) {
            val target = local.session.baseUrl.toHttpUrl().newBuilder()
                .encodedPath("/api/codex/attachment").addQueryParameter("filename", fileName).build()
            val request = Request.Builder().url(target).header(local.session.authHeaderName, "1")
                .header("x-agclio-codex-generation", local.generation.toString())
                .post(android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    .toRequestBody("application/octet-stream".toMediaType())).build()
            val json = CodexJson.parseToJsonElement(execute(request, directClient, binding = local)).obj()
            return@runCatching json.str("path") ?: error(json.str("error") ?: "无法保存 Codex 附件")
        }
        if (context != null && RemoteServerManager.usesManagedRustCodex(context)) {
            val target = url("/attachment").toHttpUrl().newBuilder().addQueryParameter("filename", fileName).build()
            val request = Request.Builder().url(target)
                .post(android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    .toRequestBody("application/octet-stream".toMediaType())).build()
            val result = CodexJson.parseToJsonElement(execute(request)).obj()
            return@runCatching result.str("path") ?: error(result.str("error") ?: "无法保存远程 Codex 附件")
        }
        val body = buildJsonObject {
            put("filename", JsonPrimitive(fileName))
            put("base64Data", JsonPrimitive(base64))
            if (projectPath.isNotBlank()) put("projectPath", JsonPrimitive(projectPath))
        }
        val req = Request.Builder().url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/upload")
            .post(CodexJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build()
        CodexJson.parseToJsonElement(execute(req)).obj().str("path") ?: error("服务器没有保存文件")
    }
}
