package ai.antigem.data.agent.claude

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.sharedBridgeScope
import kotlinx.coroutines.CancellationException
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.agent.pollRemoteAgentCliJob
import ai.antigem.data.agent.startRemoteAgentCliJob
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Talks to the bridge's `/api/claude/` endpoints. The bridge runs the `claude` processes; this client never touches
 * Claude's files or runs commands itself.
 */
class ClaudeBridgeClient(
    private val bridge: AgyBridgeService = AgyBridgeService.instance,
    private val context: Context? = null,
) {
    private val jsonType = "application/json".toMediaType()
    private fun managedRemote() = context?.let(RemoteServerManager::usesManagedRustClaude) == true
    private data class RemoteBinding(val base: String, val header: String, val generation: Long, val first: Long) {
        fun isCurrent() = AuthPreferences.isRemoteEndpoint() &&
            AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == base &&
            AuthPreferences.currentFramedHeader == header
    }
    private val remoteBindings = java.util.concurrent.ConcurrentHashMap<String, RemoteBinding>()

    private suspend fun remoteState(id: String): JSONObject =
        get<kotlinx.serialization.json.JsonObject>("/sessions/$id/binding").getOrThrow().let {
            JSONObject(it.toString()).also { state ->
                check(state.optBoolean("success")) { state.optString("error", "Claude 会话状态不可用") }
            }
        }

    private class TerminalSessionException(message: String) : IllegalStateException(message)

    private fun remoteBinding(state: JSONObject, base: String, header: String): RemoteBinding {
        if (!state.optBoolean("success")) {
            error(state.optString("error", "Claude 远程进程未就绪"))
        }
        if (!state.optBoolean("live") || state.optBoolean("reaped") || (state.has("exists") && !state.optBoolean("exists"))) {
            throw TerminalSessionException(state.optString("error", "Claude 远程进程未就绪"))
        }
        return RemoteBinding(base, header, state.getLong("generation"), state.getLong("bufferStartSeq"))
    }

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/claude" + path

    private suspend inline fun <reified T> get(path: String): Result<T> = call(Request.Builder().url(url(path)).get().build())

    private suspend inline fun <reified T> post(path: String, body: String = "{}"): Result<T> =
        call(Request.Builder().url(url(path)).post(body.toRequestBody(jsonType)).build())

    /** For calls that run the CLI on the bridge and can outlast the default 30 s read timeout. */
    private val slowClient by lazy { bridge.client.newBuilder().readTimeout(60, TimeUnit.SECONDS).build() }

    private suspend inline fun <reified T> call(request: Request, http: OkHttpClient = bridge.client): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            check(AuthPreferences.isRemoteEndpoint()) {
                "Claude 本地 Rust 服务不可用，或旧会话所有权尚未释放。"
            }
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val isJson = text.trimStart().startsWith("{")
                // the bridge's Claude routes always answer JSON; a plain 404 means a bridge without them, and a 503
                // "disabled" one that was started with --no-claude (Claude was off when the server started)
                if (resp.code == 404 && !isJson) throw ClaudeBridgeOutdatedException()
                if (resp.code == 503 && text.contains("\"disabled\":true")) {
                    throw ClaudeBridgeOutdatedException("本地服务启动时关掉了 Claude Code，重启本地服务后才能用 Claude。")
                }
                if (!resp.isSuccessful && !isJson) error("HTTP ${resp.code}" + text.trim().take(120).let { if (it.isBlank()) "" else ": $it" })
                ClaudeJson.decodeFromString<T>(text)
            }
        }
    }

    private suspend inline fun <reified T> rustRead(operation: String, cwd: String? = null,
        sessionId: String? = null, targetRuntimeId: String? = null): Result<T>? {
        return try {
            if (AuthPreferences.isRemoteEndpoint()) {
                check(targetRuntimeId == null) { "Claude 查询目标运行环境已切换。" }
                return null
            }
            val profile = context?.let(AgentPersistentStorage::activeProfile)
            val raw = RustClaudeRuntime.read(operation, cwd, sessionId, targetRuntimeId, expectedProfile = profile)
                ?: error("Claude 目标运行环境不可用。")
            Result.success(ClaudeJson.decodeFromString<T>(raw))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    fun settingsRuntimeId(): String? = if (AuthPreferences.isRemoteEndpoint()) null
        else context?.let { ai.antigem.data.local.RuntimeEnvironments.current(it).id }
    fun settingsScope(): String = if (AuthPreferences.isRemoteEndpoint()) {
        "remote:" + AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + ":" +
            ai.antigem.data.local.RustPublicServices.sharedBridgeScope()
    } else {
        val profile = context?.let(ai.antigem.data.local.AgentPersistentStorage::activeProfile).orEmpty()
        "local:${settingsRuntimeId().orEmpty()}:$profile"
    }

    fun quotaHostGeneration(): String? =
        if (AuthPreferences.isRemoteEndpoint()) null else LocalServerManager.rustHostConnection().generation

    fun observeQuotaScope(): Flow<Pair<String, String?>> {
        val app = context ?: return flowOf(settingsScope() to quotaHostGeneration())
        val prefs = AuthPreferences.getInstance(app)
        val endpoint = combine(prefs.observeBridgeEndpoints(), prefs.observeRemoteRequestHeaders(), prefs.observeRemoteMode()) { _, _, _ -> Unit }
        return combine(endpoint, AgentPersistentStorage.observeActiveProfile(app),
            RuntimeEnvironments.observeCurrent(app), LocalServerManager.rustHostStatus) { _, _, _, _ ->
            settingsScope() to quotaHostGeneration()
        }.distinctUntilChanged()
    }

    suspend fun status(sessionId: String? = null, targetRuntimeId: String? = null): Result<ClaudeCliStatus> =
        rustRead<ClaudeCliStatus>("status", sessionId = sessionId, targetRuntimeId = targetRuntimeId)
            ?: call(Request.Builder().url(url("/status")).get().build(), slowClient)

    /** Models, commands and skills; [cwd]: the project whose own skills and commands to include (default: the home folder). */
    suspend fun info(refresh: Boolean = false, cwd: String? = null, sessionId: String? = null,
        targetRuntimeId: String? = null): Result<ClaudeInfoResponse> {
        rustRead<ClaudeInfoResponse>("info", cwd, sessionId, targetRuntimeId)?.let { return it }
        val q = listOfNotNull(
            if (refresh) "refresh=1" else null,
            cwd?.takeIf { it.isNotBlank() }?.let { "cwd=" + java.net.URLEncoder.encode(it, "UTF-8") }
        ).joinToString("&")
        return get(if (q.isEmpty()) "/info" else "/info?$q")
    }

    private fun unmanagedRemoteError() = IllegalStateException("仅支持本地或托管远程 Rust Claude 服务，已停用旧版远程 Go 桥接回退。")

    suspend fun logout(targetRuntimeId: String? = null): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("logout", targetRuntimeId = targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    private suspend fun nativeStop(id: String): Result<BridgeSimpleResponse> {
        return try {
            if (managedRemote()) {
                val state = remoteState(id)
                if (!state.optBoolean("exists") || state.optBoolean("reaped"))
                    return Result.success(BridgeSimpleResponse(success = true))
                return post("/sessions/$id/restart-native", JSONObject().put("generation", state.getLong("generation")).toString())
            }
            if (AuthPreferences.isRemoteEndpoint()) return Result.failure(unmanagedRemoteError())
            Result.success(ClaudeJson.decodeFromString<BridgeSimpleResponse>(RustClaudeRuntime.stopIdleOrBound(id, true)))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }
    }

    suspend fun usage(refresh: Boolean = false, sessionId: String? = null, targetRuntimeId: String? = null): Result<ClaudeUsageResponse> =
        rustRead<ClaudeUsageResponse>("usage", sessionId = sessionId, targetRuntimeId = targetRuntimeId)
            ?: if (managedRemote()) get(if (refresh) "/usage?refresh=1" else "/usage")
            else Result.failure(unmanagedRemoteError())

    // ---- login
    private data class LoginOrigin(val scope:String,val runtimeId:String?,val hostGeneration:String?)
    private val loginOrigins = java.util.concurrent.ConcurrentHashMap<String, LoginOrigin>()

    suspend fun startLogin(method: String, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeLoginResponse> {
        val originalScope=settingsScope()
        if (targetRuntimeId != null && AuthPreferences.isRemoteEndpoint())
            return Result.failure(IllegalStateException("Claude 登录目标已切换。"))
        val result = nativeManage<ClaudeLoginResponse>("login-start", args = org.json.JSONObject().put("method", method), targetRuntimeId = targetRuntimeId)
            ?: return Result.failure(unmanagedRemoteError())
        if(originalScope!=settingsScope())return Result.failure(IllegalStateException("Claude 登录连接已变化，请重新登录。"))
        val generation=if(AuthPreferences.isRemoteEndpoint())null else ai.antigem.data.local.LocalServerManager.rustHostConnection().generation
        result.getOrNull()?.login?.login_id?.let { loginOrigins[it] = LoginOrigin(originalScope,targetRuntimeId,generation) }
        return result
    }

    // Rust login IDs are numeric; never dispatch a callback to a different backend
    // after runtime/host selection changes.
    private suspend inline fun <reified T> nativeLogin(operation: String, id: String, code: String? = null): Result<T> {
        val origin = loginOrigins[id] ?: return Result.failure(IllegalStateException("Claude 登录事务归属无法确认，请重新登录。"))
        if(origin.scope!=settingsScope()||origin.runtimeId!=null&&AuthPreferences.isRemoteEndpoint()||origin.hostGeneration!=null&&origin.hostGeneration!=ai.antigem.data.local.LocalServerManager.rustHostConnection().generation)
            return Result.failure(IllegalStateException("Claude 登录连接已变化，请重新登录。"))
        if (AuthPreferences.isRemoteEndpoint()) {
            if (!managedRemote()) return Result.failure(unmanagedRemoteError())
            if (id.toLongOrNull() == null)
                return Result.failure(IllegalStateException("旧 Claude 登录事务已失效，请重新登录。"))
            return nativeManage<T>(operation, args = JSONObject().put("id", id).apply { if (code != null) put("code", code) })
                ?: Result.failure(IllegalStateException("Claude native auth unavailable"))
        }
        if (id.toLongOrNull() == null) return Result.failure(IllegalStateException("旧 Claude 登录事务已失效，请重新登录。"))
        return nativeManage<T>(operation, args = org.json.JSONObject().put("id", id).apply {
            if (code != null) put("code", code)
        }, targetRuntimeId = origin.runtimeId) ?: Result.failure(IllegalStateException("Claude 登录运行环境已变化，请重新登录。"))
    }

    suspend fun loginState(loginId: String): Result<ClaudeLoginResponse> =
        nativeLogin("login-state", loginId)

    suspend fun submitLoginCode(loginId: String, code: String): Result<ClaudeLoginResponse> =
        nativeLogin("login-code", loginId, code)

    suspend fun cancelLogin(loginId: String): Result<BridgeSimpleResponse> =
        nativeLogin("login-cancel", loginId)

    // Remote management shares the native Rust handlers. Keep revisions bound
    // to the selected endpoint and token, so stale forms cannot overwrite files.
    private data class RemoteRevision(val base: String, val header: String, val value: JSONObject)
    private val remoteRevisions = java.util.concurrent.ConcurrentHashMap<String, RemoteRevision>()
    private val managementClient by lazy {
        bridge.client.newBuilder().retryOnConnectionFailure(false).readTimeout(330, TimeUnit.SECONDS).build()
    }
    private suspend fun remoteManage(operation: String, cwd: String?, args: JSONObject): String? {
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val header = AuthPreferences.currentFramedHeader
        fun verify() = check(managedRemote() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
            header == AuthPreferences.currentFramedHeader) { "Claude 远程环境已切换" }
        suspend fun request(path: String, body: JSONObject): JSONObject {
            verify()
            val value = call<kotlinx.serialization.json.JsonObject>(Request.Builder()
                .url("$base/api/claude/manage/$path")
                .post(body.toString().toRequestBody(jsonType)).build(), managementClient).getOrThrow()
            verify()
            return JSONObject(value.toString()).also {
                check(it.optBoolean("success")) { it.optString("error", "Claude 远程管理请求未确认") }
            }
        }
        suspend fun manage(group: String, op: String, body: JSONObject = JSONObject()) =
            request("$group/$op", JSONObject().put("cwd", cwd ?: JSONObject.NULL).put("args", body))
        fun remember(key: String, value: JSONObject): JSONObject =
            value.also { remoteRevisions[key] = RemoteRevision(base, header, it) }
        fun prior(key: String): JSONObject = remoteRevisions[key]?.takeIf { it.base == base && it.header == header }?.value
            ?: error("配置版本已变化，请重新加载后保存。")
        fun patch(old: JSONObject, next: JSONObject): JSONObject {
            val out = JSONObject()
            for (key in old.keys()) if (!next.has(key)) out.put(key, JSONObject.NULL)
            for (key in next.keys()) {
                val a = old.opt(key)
                val b = next.get(key)
                if (a is JSONObject && b is JSONObject) {
                    val p = patch(a, b)
                    if (p.length() > 0) out.put(key, p)
                } else if (!old.has(key) || a.toString() != b.toString()) out.put(key, b)
            }
            return out
        }
        val result = when (operation) {
            "settings" -> remember("settings", manage("config", operation))
            "save-settings" -> {
                val old = prior("settings")
                val desired = args.getJSONObject("settings")
                manage("config", operation, JSONObject().put("expected_revision", old.getString("revision"))
                    .put("patch", patch(old.getJSONObject("settings"), desired))).also {
                    remember("settings", JSONObject().put("revision", it.getString("revision")).put("settings", desired))
                }
            }
            "save-chat-default" -> manage("config", operation, JSONObject()
                .put("expected_revision", prior("settings").getString("revision"))
                .put("chat_default", args.getJSONObject("chat_default"))).also { remember("settings", it) }
            "mcp-add", "mcp-remove", "plugin", "plugins" -> manage("config", operation, args)
            "providers" -> remember("providers", manage("storage", operation))
            "save-provider", "delete-provider" -> {
                val body = JSONObject(args.toString()).put("expected_revision", prior("providers").getString("revision"))
                if (body.optString("id").isBlank() && operation == "save-provider")
                    body.put("id", "p-" + java.util.UUID.randomUUID().toString().replace("-", ""))
                manage("storage", operation, body).also { remember("providers", manage("storage", "providers")) }
            }
            "memory", "save-memory" -> {
                val key = "memory:" + args.getString("scope") + ":" + cwd.orEmpty()
                if (operation == "memory") remember(key, manage("storage", operation, args))
                else manage("storage", operation, JSONObject(args.toString()).put("expected_revision", prior(key).getString("revision")))
                    .also { remember(key, it) }
            }
            "auto-memory", "delete-auto-memory" -> {
                val key = "auto-memory:" + cwd.orEmpty()
                if (operation == "auto-memory") remember(key, manage("storage", operation, args))
                else {
                    val files = prior(key).getJSONArray("files")
                    val name = args.getString("name")
                    val row = (0 until files.length()).map { files.getJSONObject(it) }
                        .singleOrNull { it.optString("name") == name }
                        ?: error("记忆文件已变化，请刷新。")
                    check(!row.isNull("revision")) { "请使用 Claude 原生文件管理删除大文件。" }
                    manage("storage", operation, JSONObject().put("name", name).put("expected_revision", row.getString("revision")))
                        .also { remoteRevisions.remove(key) }
                }
            }
            "provider-fetch", "provider-test", "provider-restart", "provider-import" -> {
                val data = request("models/" + operation.removePrefix("provider-"), args)
                if (operation == "provider-import") {
                    remoteRevisions.remove("providers")
                    remoteRevisions.remove("settings")
                }
                if (operation == "provider-fetch") data.getJSONObject("data") else data
            }
            else -> return null
        }
        return result.toString()
    }

    // ---- configuration
    private suspend inline fun <reified T> nativeManage(operation: String, cwd: String? = null, args: org.json.JSONObject = org.json.JSONObject(), targetRuntimeId: String? = null): Result<T>? {
        return try {
            check(targetRuntimeId == null || !AuthPreferences.isRemoteEndpoint()) { "Claude 操作目标运行环境已切换。" }
            val authOperation=operation in setOf("login-start","login-state","login-code","login-cancel","logout")
            if(authOperation&&(!AuthPreferences.isRemoteEndpoint()||managedRemote())){
                val scope=settingsScope();val app=context
                val profile=if(AuthPreferences.isRemoteEndpoint())"default" else ai.antigem.data.local.AgentPersistentStorage.activeProfile(checkNotNull(app))
                val runtimeId=if(AuthPreferences.isRemoteEndpoint())null else targetRuntimeId?:settingsRuntimeId()
                if(!AuthPreferences.isRemoteEndpoint())ai.antigem.data.local.LocalServerManager.prepareLocalChatHost(checkNotNull(app))
                val generation=if(AuthPreferences.isRemoteEndpoint())null else ai.antigem.data.local.LocalServerManager.rustHostConnection().generation
                val current:()->Boolean={scope==settingsScope()&&(generation==null||generation==ai.antigem.data.local.LocalServerManager.rustHostConnection().generation)}
                check(current()){"Claude authentication owner changed"}
                val data=ai.antigem.data.session.AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 90L).providerAuthAction(ai.antigem.data.session.ProviderId.CLAUDE,operation,
                    ai.antigem.data.session.SessionRuntimeJson.parseToJsonElement(args.toString()).jsonObject,profile,runtimeId,mayDispatch=current).getOrThrow()
                return Result.success(ClaudeJson.decodeFromString<T>(data.toString()))
            }
            val raw = if (targetRuntimeId == null && managedRemote()) remoteManage(operation, cwd, args) ?: return null
                else if (targetRuntimeId == null && AuthPreferences.isRemoteEndpoint()) return null
                else RustClaudeRuntime.manage(operation, cwd, args, targetRuntimeId) ?: error("Claude 目标运行环境不可用。")
            Result.success(ClaudeJson.decodeFromString<T>(raw))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    suspend fun settings(targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeSettingsResponse> =
        nativeManage<ClaudeSettingsResponse>("settings", targetRuntimeId = targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun saveSettings(settings: kotlinx.serialization.json.JsonObject, targetRuntimeId: String? = settingsRuntimeId()): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("save-settings", args = org.json.JSONObject().put("settings", org.json.JSONObject(settings.toString())), targetRuntimeId = targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun saveChatDefault(change: kotlinx.serialization.json.JsonObject, targetRuntimeId: String?): Result<ClaudeSettingsResponse> =
        nativeManage<ClaudeSettingsResponse>("save-chat-default",
            args = JSONObject().put("chat_default", JSONObject(change.toString())), targetRuntimeId = targetRuntimeId)
            ?: Result.failure(IllegalStateException("Claude 原生聊天默认设置不可用。"))

    // ---- custom providers
    suspend fun providers(): Result<ClaudeProvidersResponse> =
        nativeManage<ClaudeProvidersResponse>("providers")
            ?: Result.failure(unmanagedRemoteError())

    /** Adds [provider] (blank id) or updates it. */
    suspend fun saveProvider(provider: ClaudeProvider): Result<ClaudeProviderResponse> =
        nativeManage<ClaudeProviderResponse>("save-provider", args = org.json.JSONObject().put("id", provider.id)
            .put("provider", org.json.JSONObject(ClaudeJson.encodeToString(provider))))
            ?: Result.failure(unmanagedRemoteError())

    suspend fun deleteProvider(id: String): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("delete-provider", args = org.json.JSONObject().put("id", id))
            ?: Result.failure(unmanagedRemoteError())

    /** The model list fetched with the editor form's values (saved or not). */
    suspend fun fetchFormModels(provider: ClaudeProvider, freeOnly: Boolean): Result<ClaudeFetchModelsResponse> =
        nativeManage<ClaudeFetchModelsResponse>("provider-fetch", args = org.json.JSONObject()
            .put("provider", org.json.JSONObject(ClaudeJson.encodeToString(provider))).put("free_only", freeOnly))
            ?: Result.failure(unmanagedRemoteError())

    /** Stops the chat's process (when idle); its next message starts one with the current settings. */
    suspend fun restartSession(id: String): Result<BridgeSimpleResponse> =
        nativeStop(id)

    /** Restarts the idle running chats of provider [id]. */
    suspend fun restartProviderSessions(id: String): Result<ClaudeRestartProviderResponse> =
        nativeManage<ClaudeRestartProviderResponse>("provider-restart", args = org.json.JSONObject().put("id", id))
            ?: Result.failure(unmanagedRemoteError())

    /** One tiny request to [model] with the form's values (saved or not), sent like the CLI would. */
    suspend fun testProvider(provider: ClaudeProvider, model: String): Result<ClaudeProviderTestResponse> =
        nativeManage<ClaudeProviderTestResponse>("provider-test", args = org.json.JSONObject()
            .put("provider", org.json.JSONObject(ClaudeJson.encodeToString(provider))).put("model", model))
            ?: Result.failure(unmanagedRemoteError())

    /** Moves the endpoint configured in settings.json into a provider (settings.json then uses the Claude login). */
    suspend fun importSettingsProvider(): Result<ClaudeProviderResponse> =
        nativeManage<ClaudeProviderResponse>("provider-import")
            ?: Result.failure(unmanagedRemoteError())

    suspend fun memory(scope: String, cwd: String? = null, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeMemoryResponse> =
        nativeManage<ClaudeMemoryResponse>("memory", cwd, org.json.JSONObject().put("scope", scope), targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun saveMemory(scope: String, cwd: String?, content: String, targetRuntimeId: String? = settingsRuntimeId()): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("save-memory", cwd, org.json.JSONObject().put("scope", scope).put("content", content), targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    /** Notes Claude saved by itself for the project [cwd] (null = the default workspace). */
    suspend fun autoMemory(cwd: String?, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeAutoMemoryResponse> =
        nativeManage<ClaudeAutoMemoryResponse>("auto-memory", cwd, targetRuntimeId = targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun deleteAutoMemory(cwd: String?, name: String, targetRuntimeId: String? = settingsRuntimeId()): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("delete-auto-memory", cwd, org.json.JSONObject().put("name", name), targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun mcpServers(cwd: String? = null, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeMcpResponse> =
        rustRead<ClaudeMcpResponse>("mcp", cwd, targetRuntimeId = targetRuntimeId) ?: get("/mcp" + (cwd?.let { "?cwd=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""))

    suspend fun addMcpServer(req: ClaudeMcpAddRequest, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeCommandOutput> =
        nativeManage<ClaudeCommandOutput>("mcp-add", req.cwd, org.json.JSONObject(ClaudeJson.encodeToString(req)), targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun removeMcpServer(name: String, scope: String?, cwd: String?, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeCommandOutput> =
        nativeManage<ClaudeCommandOutput>("mcp-remove", cwd, org.json.JSONObject().put("name", name).put("scope", scope.orEmpty()), targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun plugins(targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudePluginsResponse> =
        nativeManage<ClaudePluginsResponse>("plugins", targetRuntimeId = targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    /** action: install | uninstall | enable | disable | update | marketplace-add | marketplace-remove | marketplace-update */
    suspend fun pluginAction(action: String, body: ClaudePluginAction, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeCommandOutput> =
        nativeManage<ClaudeCommandOutput>("plugin", args = org.json.JSONObject().put("action", action).put("body", org.json.JSONObject(ClaudeJson.encodeToString(body))), targetRuntimeId = targetRuntimeId)
            ?: Result.failure(unmanagedRemoteError())

    suspend fun cliJob(): Result<ClaudeCliJob?> = pollRemoteAgentCliJob(
        agent = "claude",
        managedRemote = managedRemote(),
        managedComponent = true,
        completedNotice = "\n请在任务结束后重启远程服务以启用新版本。",
    )

    suspend fun sandbox(): Result<ClaudeSandboxInfo> = nativeManage<ClaudeSandboxInfo>("sandbox")
        ?: call(Request.Builder().url(url("/sandbox")).get().build(), slowClient)

    /** action: install | update */
    suspend fun startCliJob(action: String): Result<ClaudeCliJob> = startRemoteAgentCliJob(
        agent = "claude",
        displayName = "Claude",
        action = action,
        managedRemote = managedRemote(),
        managedComponent = context?.let(RemoteServerManager::usesManagedRustClaudeComponent) == true,
    )

    /**
     * Attaches to a session's WebSocket. Frames with `seq >= since` still in the bridge buffer are replayed first
     * (`since = -1`: no replay). Spawn options apply when the bridge starts the process for the first message.
     */
    fun connect(sessionId: String, since: Long, spawn: BridgeConfigFrame): Flow<ClaudeSocketEvent> =
        connectRust(sessionId, since)

    private fun connectRust(sessionId: String, since: Long): Flow<ClaudeSocketEvent> = callbackFlow {
        val current: () -> Boolean
        val connectSocket: (WebSocketListener) -> WebSocket
        try {
            if (managedRemote()) {
                val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                val header = AuthPreferences.currentFramedHeader
                val binding = remoteBinding(remoteState(sessionId), base, header)
                val previous = remoteBindings[sessionId]
                if (previous != null && since >= 0 &&
                    !(previous.base == binding.base && previous.header == binding.header && previous.generation == binding.generation)) {
                    throw TerminalSessionException("Claude 远程会话代际已切换，请重新加载历史。")
                }
                remoteBindings[sessionId] = binding
                current = { binding.isCurrent() && managedRemote() && remoteBindings[sessionId]?.generation == binding.generation }
                val target = "$base/api/claude/sessions/$sessionId/socket".toHttpUrl().newBuilder()
                    .addQueryParameter("generation", binding.generation.toString())
                    .addQueryParameter("since", (if (since < 0) binding.first else since).toString()).build()
                connectSocket = { listener -> bridge.wsClient.newWebSocket(Request.Builder().url(target).build(), listener) }
            } else if (AuthPreferences.isRemoteEndpoint()) {
                throw TerminalSessionException("仅支持本地或托管远程 Rust Claude 会话，已停用旧版远程 Go 桥接连接。")
            } else {
                val binding = RustClaudeRuntime.chatBinding(sessionId)
                    ?: throw TerminalSessionException("Claude 本地会话已结束")
                current = binding::isCurrent
                connectSocket = { listener -> binding.connect(since, listener) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val msg = failure.message.orEmpty()
            val isTerminal = failure is TerminalSessionException ||
                failure is ClaudeBridgeOutdatedException ||
                msg.contains("HTTP 404") ||
                msg.contains("HTTP 410") ||
                msg.contains("HTTP 401") ||
                msg.contains("HTTP 403")
            trySend(ClaudeSocketEvent.Closed(failure.message, terminal = isTerminal))
            close()
            return@callbackFlow
        }
        val terminal = java.util.concurrent.atomic.AtomicBoolean(false)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finishOnce(error: String?, isTerminal: Boolean) {
            if (finished.compareAndSet(false, true)) {
                trySend(ClaudeSocketEvent.Closed(error, terminal = isTerminal))
                close()
            }
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!current()) {
                    webSocket.cancel()
                    finishOnce("Claude Rust binding changed", isTerminal = true)
                    return
                }
                trySend(ClaudeSocketEvent.Opened(ClaudeSocket(webSocket, current)))
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!current()) {
                    webSocket.cancel()
                    finishOnce("Claude Rust binding changed", isTerminal = true)
                    return
                }
                val frame = try {
                    ClaudeJson.decodeFromString<BridgeFrame>(text)
                } catch (_: Exception) {
                    terminal.set(true)
                    webSocket.cancel()
                    finishOnce("Invalid Claude Rust stream frame", isTerminal = true)
                    return
                }
                if (frame.type == "bridge_error" || frame.type == "bridge_state" && frame.event == "exited") terminal.set(true)
                if (trySend(ClaudeSocketEvent.Frame(frame)).isFailure) {
                    finished.set(true)
                    webSocket.cancel()
                    close(IllegalStateException("Claude Rust receive queue closed"))
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Never echo 1005/1006/1015 which OkHttp rejects with IllegalArgumentException.
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finishOnce(null, isTerminal = terminal.get() || code in setOf(1008, 4401, 4403))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finishOnce(
                    t.message.takeUnless { terminal.get() },
                    isTerminal = terminal.get() || !current() || response?.code in setOf(401, 403, 404, 409)
                )
            }
        }
        val ws = try {
            connectSocket(listener)
        } catch (failure: Exception) {
            finishOnce(failure.message, isTerminal = !current() || failure is TerminalSessionException)
            return@callbackFlow
        }
        awaitClose {
            finished.set(true)
            if (!ws.close(1000, null)) ws.cancel()
        }
    }.buffer(Channel.UNLIMITED)
}

/** Nothing answered at the bridge address (not running yet, stopped, or unreachable). */
fun Throwable.isBridgeUnreachable(): Boolean =
    this is java.net.ConnectException || this is java.net.NoRouteToHostException || this is java.net.UnknownHostException ||
        // OkHttp reports a connect timeout as SocketTimeoutException("failed to connect …")
        (this is java.net.SocketTimeoutException && message.orEmpty().contains("connect", ignoreCase = true))

/**
 * The app has just started (or the local server is starting): an unreachable bridge is expected for a few seconds,
 * so callers wait and retry instead of reporting it offline. Like AGY's start-up grace period.
 */
object BridgeStartup {
    private val appStart = System.currentTimeMillis()
    @Volatile private var reached = false

    /** Retry only during the existing bridge startup grace period, never on native runtime calls. */
    internal suspend fun <T> readStatus(
        retry: Boolean = true,
        onWaiting: () -> Unit = {},
        read: suspend () -> Result<T>,
    ): Result<T> {
        var result = read()
        while (retry && result.exceptionOrNull()?.isBridgeUnreachable() == true && isStartingUp()) {
            onWaiting()
            delay(2_000)
            result = read()
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    fun markReached() {
        reached = true
    }

    fun isStartingUp(): Boolean {
        if (reached) return false
        val elapsed = System.currentTimeMillis() - appStart
        val serverStarting = ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Starting ||
            ai.antigem.data.local.LocalServerManager.status.value is ai.antigem.data.local.LocalServerStatus.Starting
        return elapsed < 20_000 || (serverStarting && elapsed < 60_000)
    }
}

/** The bridge answered but has no `/api/claude` routes: an older bridge binary is still running. */
class ClaudeBridgeOutdatedException(
    message: String = "正在运行的桥接服务还不支持 Claude Code，重启本地服务加载新版本。"
) : IllegalStateException(message)

class ClaudeSocket internal constructor(private val ws: WebSocket, private val current: (() -> Boolean)? = null) {
    fun isCurrent(): Boolean = current?.invoke() == true
    fun send(text: String): Boolean = current?.invoke() != false && ws.send(text)
    fun close() {
        ws.close(1000, null)
    }
}

sealed interface ClaudeSocketEvent {
    data class Opened(val socket: ClaudeSocket) : ClaudeSocketEvent
    data class Frame(val frame: BridgeFrame) : ClaudeSocketEvent
    data class Closed(val error: String?, val terminal: Boolean = false) : ClaudeSocketEvent
}
