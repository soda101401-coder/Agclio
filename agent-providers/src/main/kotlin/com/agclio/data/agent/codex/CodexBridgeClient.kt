package com.agclio.data.agent.codex

import com.agclio.data.agent.pollRemoteAgentCliJob
import com.agclio.data.agent.startRemoteAgentCliJob
import com.agclio.data.local.RustCodexRuntime
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import android.content.Context

import com.agclio.data.agent.opencode.bool
import com.agclio.data.agent.opencode.long
import com.agclio.data.agent.opencode.o
import com.agclio.data.agent.opencode.obj
import com.agclio.data.agent.opencode.str
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyBridgeService
import com.agclio.data.remote.RemoteServerManager
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.ProviderId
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

typealias CodexCliJob = com.agclio.data.agent.AgentCliJob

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
    internal var projectedRuntimeId: (String)->String? = { null }
    private fun scopedThreadKey(threadId:String):String = "${context?.let { com.agclio.data.local.AgentPersistentStorage.activeProfile(it) } ?: "default"}:$threadId"

    internal fun pinDraftRuntime(threadId: String) {
        if (AuthPreferences.isRemoteEndpoint()) return
        val app = context ?: return
        draftEnvironments.putIfAbsent(threadId, com.agclio.data.local.RuntimeEnvironments.current(app).id)
    }

    internal fun forgetDraftRuntime(threadId: String) { draftEnvironments.remove(threadId) }

    internal fun runtimeIdForThread(threadId: String?): String? =
        if (threadId == null || AuthPreferences.isRemoteEndpoint()) null
        else draftEnvironments[threadId] ?: projectedRuntimeId(threadId) ?: threadEnvironments?.getString(scopedThreadKey(threadId), null)

    internal fun rememberThreadBinding(threadId: String, binding: RustCodexRuntime.Binding?) {
        if (binding == null || AuthPreferences.isRemoteEndpoint()) return
        val targetId = binding.runtime.identity.id
        if (projectedRuntimeId(threadId) != null) return
        val prior = runtimeIdForThread(threadId)
        if (prior == null || (prior != targetId && draftEnvironments[threadId] == null &&
                com.agclio.data.local.AgentPersistentStorage.canAdoptHistoricalSession(prior, targetId))) {
            threadEnvironments?.edit()?.putString(scopedThreadKey(threadId), targetId)?.apply()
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
        val profile=com.agclio.data.local.AgentPersistentStorage.activeProfile(app)
        val candidates = RustCodexRuntime.activeBindings(app).filter { it.profile==profile }
        val matches = candidates.filter { contains(it) }.toMutableList()
        val selected = com.agclio.data.local.RuntimeEnvironments.current(app).id
        val legacyHint=threadEnvironments?.getString(threadId,null)
        val targets=listOfNotNull(legacyHint,selected).distinct()
        if(matches.isEmpty())for (wanted in targets.filter { id->candidates.none { it.runtime.id==id } }){
            val current=try{RustCodexRuntime.bindForRuntime(app,wanted)}catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}catch(_:Exception){null}
            if(current!=null && current.profile==profile && contains(current))matches.add(current)
            if(matches.isNotEmpty())break
        }
        val match = matches.singleOrNull() ?: error(if (matches.isEmpty())
            "未在当前及已连接的 Codex 环境中找到此会话，请打开原运行环境后重试。"
            else "多个 Codex 环境包含相同会话，无法确认唯一归属。")
        rememberThreadBinding(threadId, match)
        check(com.agclio.data.local.AgentPersistentStorage.canAdoptHistoricalSession(
            runtimeIdForThread(threadId), match.runtime.id)) { "Codex 会话归属已变化。" }
        return match
    }

    suspend fun captureLocalBinding(threadId: String? = null): RustCodexRuntime.Binding? {
        if (!usesRustRuntime()) return null
        if (threadId == null) return directOrRequireInstalled()
        if (threadId.startsWith("codex-new-")) return bindForNewSession(threadId)
        val app = checkNotNull(context)
        projectedRuntimeId(threadId)?.let { original ->
            return checkNotNull(RustCodexRuntime.bindForRuntime(app,original)) { "Codex 原运行环境不可用。" }
        }
        val runtimeId = runtimeIdForThread(threadId) ?: return discoverThreadBinding(threadId)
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
        allowLocalStart: Boolean = true, expectedRemote: String? = null,
        allowRebindRetry: Boolean = true): String = withContext(Dispatchers.IO) {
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
            if (resp.code == 409 && local != null && (text.contains("codex_unavailable") || text.contains("stale"))) {
                RustCodexRuntime.invalidateBinding(local)
                if (allowLocalStart && allowRebindRetry) {
                    return@withContext execute(
                        request = request,
                        http = http,
                        localHttp = localHttp,
                        binding = null,
                        allowLocalStart = true,
                        expectedRemote = expectedRemote,
                        allowRebindRetry = false,
                    )
                }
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

    private fun bindingHeaders(binding: RustCodexRuntime.Binding): Map<String, String> = mapOf(
        binding.session.authHeaderName to "1",
        AgclioSessionClient.CODEX_GENERATION_HEADER to binding.generation.toString(),
    )

    internal fun sessionClient(
        binding: RustCodexRuntime.Binding,
        http: OkHttpClient = directClient,
    ): AgclioSessionClient =
        AgclioSessionClient(
            baseUrlProvider = { binding.session.baseUrl },
            headersProvider = { bindingHeaders(binding) },
            httpClient = http,
        )

    private val localMcpHttp by lazy { mcpConfigHttp(directClient) }
    private val remoteMcpHttp by lazy { mcpConfigHttp(SharedHttpClient.root) }

    private fun mcpConfigHttp(http: OkHttpClient): OkHttpClient = http.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(265, TimeUnit.SECONDS).callTimeout(265, TimeUnit.SECONDS).build()

    /** One explicit configuration intent on a frozen local binding or remote endpoint. */
    internal suspend fun nativeMcpConfig(
        binding: RustCodexRuntime.Binding?,
        action: String,
        params: JsonObject,
        verify: () -> Unit = {},
    ): JsonElement = scopedNativeAction(binding, "mcp-settings", action, params, verify)

    internal suspend fun readNativeHistory(
        binding: RustCodexRuntime.Binding?, threadId: String,
        params: JsonObject = JsonObject(emptyMap()), verify: () -> Unit = {},
    ): JsonObject {
        val result = checkNotNull(scopedNativeAction(binding, threadId, "thread/history/read", params, verify).obj()) {
            "Codex 未返回历史记录"
        }
        val key = result.o("key")
        check(key.str("profile") == (binding?.profile ?: "default") &&
            key.str("provider") == ProviderId.CODEX.wire && key.str("conversationId") == threadId) {
            "Codex 历史所属会话已变化"
        }
        return result
    }

    internal suspend fun nativeInventory(
        binding: RustCodexRuntime.Binding?, threadId: String, action: String,
        params: JsonObject = JsonObject(emptyMap()), verify: () -> Unit,
    ): JsonObject {
        val result = scopedNativeAction(binding, threadId, action, params, verify).obj()
            ?: error("Codex 未返回原生目录回执。")
        val key = result.o("key")
        check(key.str("profile") == (binding?.profile ?: "default") &&
            key.str("provider") == ProviderId.CODEX.wire && key.str("conversationId") == threadId) {
            "Codex 原生目录所属会话已变化。"
        }
        return result
    }

    private suspend fun scopedNativeAction(
        binding: RustCodexRuntime.Binding?, conversationId: String, action: String,
        params: JsonObject, verify: () -> Unit,
    ): JsonElement {
        var checkRoute: () -> Unit = { binding?.let(::requirePinnedBinding); Unit }
        val session = if (binding != null) sessionClient(binding, localMcpHttp) else {
            check(AuthPreferences.isRemoteEndpoint()) { "Codex 所属连接已切换，请刷新。" }
            val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
            val header = AuthPreferences.currentFramedHeader
            val edge = AuthPreferences.edgeHeader()
            val owner = RustPublicServices.sharedBridgeScope()
            checkRoute = {
                check(AuthPreferences.isRemoteEndpoint() &&
                    AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == endpoint &&
                    AuthPreferences.currentFramedHeader == header &&
                    AuthPreferences.edgeHeader() == edge &&
                    RustPublicServices.sharedBridgeScope() == owner
                ) { "Codex 所属连接已切换，请刷新。" }
            }
            AgclioSessionClient(
                baseUrlProvider = { endpoint },
                headersProvider = {
                    buildMap {
                        put(header, "true")
                        edge?.let { (name, value) -> put(name, value) }
                    }
                },
                requestAuthorizer = { request ->
                    checkRoute()
                    request
                },
                httpClient = remoteMcpHttp,
            )
        }
        return session.nativeAction(
            com.agclio.data.session.SessionKey(binding?.profile ?: "default", ProviderId.CODEX, conversationId),
            action,
            params,
            runtimeId = binding?.runtime?.id,
            mayDispatch = { checkRoute(); verify(); true },
            prepareHostTransport = false,
        ).getOrThrow().also { checkRoute(); verify() }
    }

    /** Read native account state without waking, rediscovering, or switching hosts. */
    internal suspend fun readAccountOnBinding(
        binding: RustCodexRuntime.Binding,
        timeoutMs: Long = 120_000,
        transportGraceMs: Long = 30_000,
        ownerCurrent: () -> Boolean = { true },
    ): Result<JsonElement> = readAuthOnBinding(binding, "status", buildJsonObject {
        put("refreshToken", false)
        put("timeoutMs", timeoutMs)
    }, timeoutMs + transportGraceMs, ownerCurrent)

    internal suspend fun readRateLimitsOnBinding(
        binding: RustCodexRuntime.Binding,
        ownerCurrent: () -> Boolean,
    ): Result<JsonElement> = readAuthOnBinding(binding, "rate_limits", buildJsonObject {
        put("timeoutMs", 10_000)
    }, 15_000, ownerCurrent)

    private suspend fun readAuthOnBinding(
        binding: RustCodexRuntime.Binding,
        action: String,
        params: JsonObject,
        transportMs: Long,
        ownerCurrent: () -> Boolean,
    ): Result<JsonElement> {
        val runtimeId = binding.runtime.id
        val http = directClient.newBuilder().readTimeout(transportMs, TimeUnit.MILLISECONDS)
            .callTimeout(transportMs, TimeUnit.MILLISECONDS).build()
        return AgclioV2ServicesClient(
            baseUrlProvider = { binding.session.baseUrl },
            headersProvider = { bindingHeaders(binding) },
            httpClient = http,
        ).providerAuthAction(
            ProviderId.CODEX, action, params, profile = binding.profile, runtimeId = runtimeId,
            mayDispatch = { context?.let { RustCodexRuntime.isActiveBinding(it, binding) } == true && ownerCurrent() },
            allowHostWake = false,
        ).mapCatching { nativeAuthReadResult(it, runtimeId) }
    }

    internal data class RpcEnvelope(val result: JsonElement, val eventNextSeq: Long?)

    internal suspend fun rpcEnvelope(method: String, params: JsonElement? = null, timeoutMs: Long? = null,
        binding: RustCodexRuntime.Binding? = null,
        allowLocalStart: Boolean = true, expectedRemote: String? = null): Result<RpcEnvelope> = runCatching {
        val threadId = params.obj().str("threadId")
        val runtimeId = runtimeIdForThread(threadId)
        check(runtimeId == null || binding == null ||
            com.agclio.data.local.AgentPersistentStorage.canAdoptHistoricalSession(runtimeId, binding.runtime.identity.id)) {
            "Codex 会话所属的运行环境与请求绑定不一致。"
        }
        val route = binding ?: when {
            threadId != null -> captureLocalBinding(threadId)
            method == "thread/start" -> bindForNewSession()
            else -> null
        }
        val remoteV2Scope = if (route == null && AuthPreferences.isRemoteEndpoint() &&
            method == "turn/start" && threadId != null &&
            RustPublicServices.hasSharedBridgeCapability(com.agclio.data.session.AgclioSessionClient.CAPABILITY)
        ) {
            RustPublicServices.sharedBridgeScope()
        } else {
            null
        }
        val useV2 = (route != null && method == "turn/start" && threadId != null &&
            com.agclio.data.session.AgclioSessionClient.CAPABILITY in route.session.capabilities) ||
            remoteV2Scope != null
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
                put("method", method)
                put("params", params ?: JsonObject(emptyMap()))
                timeoutMs?.let { put("timeout_ms", it) }
            }
        }
        val request = when {
            route != null && useV2 -> post("/rpc", body, route.session.baseUrl + "/api/v2/sessions/command")
            remoteV2Scope != null -> {
                val targetBase = (expectedRemote ?: AuthPreferences.currentBridgeHttpUrl).trimEnd('/')
                RustPublicServices.routeSharedBridge(
                    post("/rpc", body, "$targetBase/api/v2/sessions/command"),
                    remoteV2Scope,
                    com.agclio.data.session.AgclioSessionClient.CAPABILITY,
                )
            }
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
        if (method == "thread/start" || method == "thread/fork" || method == "thread/read" || method == "thread/resume") {
            envelope.result.obj().o("thread").str("id")?.let { rememberThreadBinding(it, route) }
        }
        envelope
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Read-only RPC on an already leased local binding. Never reroute or restart the host. */
    internal suspend fun readOnBinding(binding: RustCodexRuntime.Binding, method: String,
        params: JsonElement, timeoutMs: Long): JsonElement = withContext(Dispatchers.IO) {
        require(method in setOf("config/read", "fs/readDirectory", "fs/getMetadata", "fs/readFile",
            "thread/read", "thread/turns/list", "mcpServerStatus/list", "skills/list", "plugin/list"))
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

    internal fun eventsOnBinding(since: Long, binding: RustCodexRuntime.Binding?): Flow<CodexSocketEvent> = callbackFlow {
        val wsUrl = url("/ws?since=$since").replaceFirst("http", "ws")
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finishOnce(event: CodexSocketEvent.Closed? = null) {
            if (finished.compareAndSet(false, true)) {
                event?.let { trySend(it) }
                close()
            }
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(CodexSocketEvent.Opened)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { CodexJson.parseToJsonElement(text).obj() }.getOrNull()
                if (frame == null) {
                    finishOnce(CodexSocketEvent.Closed("Codex 事件协议解析失败，正在重新连接"))
                    webSocket.cancel()
                    return
                }
                if (trySend(CodexSocketEvent.Frame(frame)).isFailure) {
                    // Reconnect from the last applied sequence instead of silently
                    // dropping a completion or retaining an unbounded backlog.
                    finishOnce()
                    webSocket.cancel()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Never echo 1005/1006/1015 which OkHttp rejects with IllegalArgumentException.
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finishOnce(CodexSocketEvent.Closed(null))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = runCatching { response?.peekBody(4096)?.string() }.getOrNull().orEmpty()
                finishOnce(
                    CodexSocketEvent.Closed(
                        t.message ?: "connection failed",
                        disabled = response?.code == 503 && body.contains("\"disabled\":true"),
                        outdated = response?.code == 404
                    )
                )
            }
        }
        val request = Request.Builder().url(wsUrl).build()
        val local = try {
            if (binding != null) binding.also(::requirePinnedBinding) else directOrRequireInstalled()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            finishOnce(CodexSocketEvent.Closed(failure.message))
            return@callbackFlow
        }
        val ws = if (local == null) bridge.wsClient.newWebSocket(request, listener)
        else directWsClient.newWebSocket(directRequest(request, local), listener)
        awaitClose {
            finished.set(true)
            if (!ws.close(1000, null)) ws.cancel()
        }
        // The server's sequence/replay contract repairs overflow on reconnect.
    }.buffer(512)

    // ---- bridge endpoints

    suspend fun status(): Result<CodexStatus> = runCatching {
        val binding = try {
            if (usesRustRuntime()) {
                val app = checkNotNull(context)
                val id = com.agclio.data.local.RuntimeEnvironments.current(app).id
                RustCodexRuntime.existingBinding(app, id) ?: run {
                    check(com.agclio.data.local.LocalAgentLifecycleSignal.isFocused(
                        com.agclio.domain.model.AgentKind.CODEX, id)) { "Codex is not active" }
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
        val ctx = checkNotNull(context) { "远程服务未启用托管 Rust Codex，不支持旧版 Go-bridge 重启。" }
        check(RemoteServerManager.usesManagedRustCodex(ctx)) {
            "远程服务未启用托管 Rust Codex，不支持旧版 Go-bridge 重启。"
        }
        check(RemoteServerManager.usesSshManagedRust(ctx)) {
            "直连远程 Rust 服务不支持从手机端重启，请在目标主机上重启服务。"
        }
        RemoteServerManager.restartManagedRustServer(ctx)
    }

    /** Starts installing ("install") or updating ("update") Codex on the server. */
    suspend fun startCliJob(action: String): Result<CodexCliJob> = startRemoteAgentCliJob(
        agent = "codex",
        displayName = "Codex",
        action = action,
        managedRemote = context != null && RemoteServerManager.usesManagedRustCodex(context),
        managedComponent = context != null && RemoteServerManager.usesManagedRustCodexComponent(context),
    )

    suspend fun cliJob(): Result<CodexCliJob?> = pollRemoteAgentCliJob(
        agent = "codex",
        managedRemote = context != null && RemoteServerManager.usesManagedRustCodex(context),
        managedComponent = context != null && RemoteServerManager.usesManagedRustCodexComponent(context),
        completedNotice = "\n已安装到远程组件库；请在任务结束后重启 Codex 服务以启用新版本。",
    )
}
