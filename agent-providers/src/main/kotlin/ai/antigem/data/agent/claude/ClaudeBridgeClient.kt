package ai.antigem.data.agent.claude

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import ai.antigem.data.local.RustClaudeRuntime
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
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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
            val raw = RustClaudeRuntime.read(operation, cwd, sessionId, targetRuntimeId) ?: error("Claude 目标运行环境不可用。")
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

    suspend fun logout(targetRuntimeId: String? = null): Result<BridgeSimpleResponse> = nativeManage<BridgeSimpleResponse>("logout", targetRuntimeId = targetRuntimeId) ?: post("/auth/logout")

    suspend fun listSessions(): Result<ClaudeSessionListResponse> {
        if (AuthPreferences.isRemoteEndpoint()) {
            return nativeManage<ClaudeSessionListResponse>("history-list") ?: get("/sessions")
        }
        return try {
            val raw = RustClaudeRuntime.historyList() ?: error("Claude 目标运行环境不可用。")
            Result.success(ClaudeJson.decodeFromString<ClaudeSessionListResponse>(raw))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }
    }

    /**
     * A chat's transcript. [full]: everything written so far, also while its process is live (for reading a chat
     * without attaching to it); otherwise a live process' part is left to the session's event stream.
     */
    suspend fun prepareSend(id: String, spawn: BridgeConfigFrame, existing: Boolean): Result<Boolean> =
        try {
            if (managedRemote()) {
                val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                val header = AuthPreferences.currentFramedHeader
                val options = JSONObject(ClaudeJson.encodeToString(spawn)).apply { remove("type") }
                val state = JSONObject(call<kotlinx.serialization.json.JsonObject>(
                    Request.Builder().url("$base/api/claude/sessions/$id/prepare")
                        .post(options.toString().toRequestBody(jsonType)).build(), slowClient
                ).getOrThrow().toString())
                val binding = remoteBinding(state, base, header)
                check(binding.isCurrent() && managedRemote()) { "Claude 远程环境已切换" }
                remoteBindings[id] = binding
                Result.success(state.getBoolean("newGeneration"))
            } else Result.success(RustClaudeRuntime.prepareSend(id, JSONObject(ClaudeJson.encodeToString(spawn)), existing))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }

    fun ownsRustChat(id: String) = !AuthPreferences.isRemoteEndpoint() || managedRemote()

    /** Read the existing native route without binding or starting anything. */
    internal fun currentControlOwner(id: String): Any? =
        if (managedRemote()) remoteBindings[id]?.takeIf { it.isCurrent() }
        else if (!AuthPreferences.isRemoteEndpoint()) runCatching { RustClaudeRuntime.chatBinding(id) }.getOrNull()
        else null

    suspend fun requestControl(id: String, body: ClaudeControlRequestBody, timeoutMs: Long): Result<ClaudeControlResponseInner> {
        return try {
            val request = JSONObject(ClaudeJson.encodeToString(body))
            val raw = if (managedRemote()) {
                val binding = checkNotNull(remoteBindings[id]) { "Claude 会话尚未连接" }
                check(binding.isCurrent()) { "Claude 会话所属服务已切换" }
                val payload = JSONObject().put("generation", binding.generation)
                    .put("request", request).put("timeout_ms", timeoutMs)
                val target = Request.Builder().url(binding.base + "/api/claude/sessions/$id/control")
                    .post(payload.toString().toRequestBody(jsonType)).build()
                val controlClient = slowClient.newBuilder().readTimeout(timeoutMs + 15_000, TimeUnit.MILLISECONDS).build()
                val result = call<kotlinx.serialization.json.JsonObject>(target, controlClient).getOrThrow()
                check(binding.isCurrent() && remoteBindings[id] == binding) { "Claude 会话已切换" }
                JSONObject(result.toString())
            } else {
                checkNotNull(RustClaudeRuntime.chatBinding(id)).requestControl(request, timeoutMs)
            }
            if (raw.optBoolean("success", true) == false)
                error(raw.optString("error", "Claude 原生控制失败"))
            val native = raw.getJSONObject("response")
            Result.success(ClaudeJson.decodeFromString<ClaudeControlResponseInner>(native.toString()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    suspend fun history(sessionId: String, full: Boolean = false): Result<ClaudeHistoryResponse> {
        if (AuthPreferences.isRemoteEndpoint())
            return get("/sessions/$sessionId/history" + if (full) "?full=1" else "")
        return try {
            val binding = RustClaudeRuntime.recoverBinding(sessionId)
            if (binding != null) Result.success(ClaudeJson.decodeFromString<ClaudeHistoryResponse>(binding.history(full)))
            else nativeManage<ClaudeHistoryResponse>("offline-history", args = org.json.JSONObject().put("id", sessionId))
                ?: Result.failure(IllegalStateException("Claude native history unavailable."))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    private suspend fun nativeHistoryMutation(id: String, operation: String, args: org.json.JSONObject = org.json.JSONObject()): Result<BridgeSimpleResponse>? =
        try {
            if (managedRemote()) call(Request.Builder().url(url("/sessions/$id/mutate/$operation"))
                .post(args.toString().toRequestBody(jsonType)).build(), slowClient)
            else if (AuthPreferences.isRemoteEndpoint()) null
            else nativeManage<BridgeSimpleResponse>(operation, args = args.put("id", id))
                ?: Result.failure(IllegalStateException("Claude native history management unavailable."))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }

    suspend fun rename(sessionId: String, title: String): Result<BridgeSimpleResponse> =
        nativeHistoryMutation(sessionId, "rename", org.json.JSONObject().put("title", title)) ?: post("/sessions/$sessionId/title", ClaudeJson.encodeToString(ClaudeTitleRequest(title)))

    /** Archives / unarchives a chat (the bridge keeps the list; the transcript is untouched). */
    suspend fun archive(sessionId: String, archived: Boolean): Result<BridgeSimpleResponse> =
        nativeHistoryMutation(sessionId, "archive", org.json.JSONObject().put("archived", archived)) ?: post("/sessions/$sessionId/archive", ClaudeJson.encodeToString(ClaudeArchiveRequest(archived)))

    private suspend fun nativeStop(id: String, restart: Boolean): Result<BridgeSimpleResponse>? {
        return try {
            if (managedRemote()) {
                val state = remoteState(id)
                if (!state.optBoolean("exists") || state.optBoolean("reaped"))
                    return Result.success(BridgeSimpleResponse(success = true))
                val action = if (restart) "restart-native" else "stop"
                return post("/sessions/$id/$action", JSONObject().put("generation", state.getLong("generation")).toString())
            }
            if (AuthPreferences.isRemoteEndpoint()) return null
            Result.success(ClaudeJson.decodeFromString<BridgeSimpleResponse>(RustClaudeRuntime.stopIdleOrBound(id, restart)))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }
    }

    suspend fun kill(sessionId: String): Result<BridgeSimpleResponse> =
        nativeStop(sessionId, false) ?: post("/sessions/$sessionId/kill")

    /** Cuts the chat right before the prompt [beforeUuid]; the next message continues from there. */
    suspend fun rewind(sessionId: String, beforeUuid: String): Result<BridgeSimpleResponse> =
        nativeHistoryMutation(sessionId, "rewind", org.json.JSONObject().put("before", beforeUuid)) ?: post("/sessions/$sessionId/rewind", ClaudeJson.encodeToString(ClaudeRewindRequest(beforeUuid)))

    /** Copies the chat under [newId] (written to disk right away). */
    suspend fun fork(sessionId: String, newId: String, title: String): Result<BridgeSimpleResponse> =
        nativeHistoryMutation(sessionId, "fork", org.json.JSONObject().put("new_id", newId).put("title", title)) ?: post("/sessions/$sessionId/fork", ClaudeJson.encodeToString(ClaudeForkRequest(newId, title)))

    suspend fun delete(sessionId: String): Result<BridgeSimpleResponse> =
        nativeHistoryMutation(sessionId, "delete") ?: call(Request.Builder().url(url("/sessions/$sessionId")).delete().build())

    suspend fun usage(refresh: Boolean = false, sessionId: String? = null, targetRuntimeId: String? = null): Result<ClaudeUsageResponse> =
        rustRead<ClaudeUsageResponse>("usage", sessionId = sessionId, targetRuntimeId = targetRuntimeId) ?: get(if (refresh) "/usage?refresh=1" else "/usage")

    // ---- login
    private data class LoginOrigin(val scope: String, val runtimeId: String?)
    private val loginOrigins = java.util.concurrent.ConcurrentHashMap<String, LoginOrigin>()

    suspend fun startLogin(method: String, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeLoginResponse> {
        val origin = LoginOrigin(settingsScope(), targetRuntimeId)
        if (targetRuntimeId != null && AuthPreferences.isRemoteEndpoint())
            return Result.failure(IllegalStateException("Claude 登录目标已切换。"))
        val result = nativeManage<ClaudeLoginResponse>("login-start", args = org.json.JSONObject().put("method", method), targetRuntimeId = targetRuntimeId)
            ?: post("/auth/login", ClaudeJson.encodeToString(ClaudeLoginStartRequest(method)))
        result.getOrNull()?.login?.login_id?.let { loginOrigins[it] = origin }
        return result
    }

    // Rust login IDs are numeric; legacy Go uses UUIDs. Never dispatch a
    // callback to a different backend after runtime/host selection changes.
    private suspend inline fun <reified T> nativeLogin(operation: String, id: String, code: String? = null): Result<T>? {
        val origin = loginOrigins[id] ?: return Result.failure(IllegalStateException("Claude 登录事务归属无法确认，请重新登录。"))
        if (origin.runtimeId == null && origin.scope != settingsScope() || origin.runtimeId != null && AuthPreferences.isRemoteEndpoint())
            return Result.failure(IllegalStateException("Claude 登录连接已变化，请重新登录。"))
        if (AuthPreferences.isRemoteEndpoint()) {
            if (managedRemote() && id.toLongOrNull() == null)
                return Result.failure(IllegalStateException("旧 Claude 登录事务已失效，请重新登录。"))
            if (!managedRemote() && id.toLongOrNull() != null)
                return Result.failure(IllegalStateException("Claude 登录运行环境已变化，请重新登录。"))
            return null
        }
        if (id.toLongOrNull() == null) return Result.failure(IllegalStateException("旧 Claude 登录事务已失效，请重新登录。"))
        return nativeManage<T>(operation, args = org.json.JSONObject().put("id", id).apply {
            if (code != null) put("code", code)
        }, targetRuntimeId = origin.runtimeId) ?: Result.failure(IllegalStateException("Claude 登录运行环境已变化，请重新登录。"))
    }

    suspend fun loginState(loginId: String): Result<ClaudeLoginResponse> =
        nativeLogin<ClaudeLoginResponse>("login-state", loginId) ?: get("/auth/login/$loginId")

    suspend fun submitLoginCode(loginId: String, code: String): Result<ClaudeLoginResponse> =
        nativeLogin<ClaudeLoginResponse>("login-code", loginId, code)
            ?: post("/auth/login/$loginId/code", ClaudeJson.encodeToString(ClaudeLoginCodeRequest(code)))

    suspend fun cancelLogin(loginId: String): Result<BridgeSimpleResponse> =
        nativeLogin<BridgeSimpleResponse>("login-cancel", loginId)
            ?: call(Request.Builder().url(url("/auth/login/$loginId")).delete().build())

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
        nativeManage<ClaudeSettingsResponse>("settings", targetRuntimeId = targetRuntimeId) ?: get("/settings")

    suspend fun saveSettings(settings: kotlinx.serialization.json.JsonObject, targetRuntimeId: String? = settingsRuntimeId()): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("save-settings", args = org.json.JSONObject().put("settings", org.json.JSONObject(settings.toString())), targetRuntimeId = targetRuntimeId) ?: call(Request.Builder().url(url("/settings")).put(ClaudeJson.encodeToString(ClaudeSettingsPut(settings)).toRequestBody(jsonType)).build())

    suspend fun saveChatDefault(change: kotlinx.serialization.json.JsonObject, targetRuntimeId: String?): Result<ClaudeSettingsResponse> =
        nativeManage<ClaudeSettingsResponse>("save-chat-default",
            args = JSONObject().put("chat_default", JSONObject(change.toString())), targetRuntimeId = targetRuntimeId)
            ?: Result.failure(IllegalStateException("Claude 原生聊天默认设置不可用。"))

    // ---- custom providers
    suspend fun providers(): Result<ClaudeProvidersResponse> = nativeManage<ClaudeProvidersResponse>("providers") ?: get("/providers")

    /** Adds [provider] (blank id) or updates it. */
    suspend fun saveProvider(provider: ClaudeProvider): Result<ClaudeProviderResponse> {
        nativeManage<ClaudeProviderResponse>("save-provider", args = org.json.JSONObject().put("id", provider.id)
            .put("provider", org.json.JSONObject(ClaudeJson.encodeToString(provider))))?.let { return it }
        val body = ClaudeJson.encodeToString(provider).toRequestBody(jsonType)
        return call(
            if (provider.id.isBlank()) Request.Builder().url(url("/providers")).post(body).build()
            else Request.Builder().url(url("/providers/${provider.id}")).put(body).build()
        )
    }

    suspend fun deleteProvider(id: String): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("delete-provider", args = org.json.JSONObject().put("id", id)) ?: call(Request.Builder().url(url("/providers/$id")).delete().build())

    /** The provider's model list; [freeOnly] (OpenRouter) keeps free models that can call tools. */
    suspend fun fetchProviderModels(id: String, freeOnly: Boolean): Result<ClaudeFetchModelsResponse> =
        nativeManage<ClaudeFetchModelsResponse>("provider-fetch", args = org.json.JSONObject().put("id", id).put("free_only", freeOnly)) ?: call(Request.Builder().url(url("/providers/$id/fetch-models")).post(ClaudeJson.encodeToString(ClaudeFetchModelsRequest(freeOnly)).toRequestBody(jsonType)).build(), slowClient)

    /** The model list fetched with the editor form's values (saved or not). */
    suspend fun fetchFormModels(provider: ClaudeProvider, freeOnly: Boolean): Result<ClaudeFetchModelsResponse> {
        nativeManage<ClaudeFetchModelsResponse>("provider-fetch", args = org.json.JSONObject()
            .put("provider", org.json.JSONObject(ClaudeJson.encodeToString(provider))).put("free_only", freeOnly))?.let { return it }
        val json = buildJsonObject {
            ClaudeJson.encodeToJsonElement(ClaudeProvider.serializer(), provider).jsonObject.forEach { (k, v) -> put(k, v) }
            put("free_only", freeOnly)
        }
        return call(Request.Builder().url(url("/providers/_fetch")).post(json.toString().toRequestBody(jsonType)).build(), slowClient)
    }

    /** Stops the chat's process (when idle); its next message starts one with the current settings. */
    suspend fun restartSession(id: String): Result<BridgeSimpleResponse> =
        nativeStop(id, true) ?: post("/sessions/$id/restart")

    /** Restarts the idle running chats of provider [id]. */
    suspend fun restartProviderSessions(id: String): Result<ClaudeRestartProviderResponse> =
        nativeManage<ClaudeRestartProviderResponse>("provider-restart", args = org.json.JSONObject().put("id", id))
            ?: post("/providers/$id/restart-sessions")

    /** One tiny request to [model] with the form's values (saved or not), sent like the CLI would. */
    suspend fun testProvider(provider: ClaudeProvider, model: String): Result<ClaudeProviderTestResponse> {
        nativeManage<ClaudeProviderTestResponse>("provider-test", args = org.json.JSONObject()
            .put("provider", org.json.JSONObject(ClaudeJson.encodeToString(provider))).put("model", model))?.let { return it }
        val json = buildJsonObject {
            ClaudeJson.encodeToJsonElement(ClaudeProvider.serializer(), provider).jsonObject.forEach { (k, v) -> put(k, v) }
            put("model", model)
        }
        return call(Request.Builder().url(url("/providers/_test")).post(json.toString().toRequestBody(jsonType)).build(), slowClient)
    }

    /** Moves the endpoint configured in settings.json into a provider (settings.json then uses the Claude login). */
    suspend fun importSettingsProvider(): Result<ClaudeProviderResponse> = nativeManage<ClaudeProviderResponse>("provider-import") ?: post("/providers/import-settings")

    private fun memoryQuery(scope: String, cwd: String?) =
        "/memory?scope=$scope" + (cwd?.let { "&cwd=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")

    suspend fun memory(scope: String, cwd: String? = null, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeMemoryResponse> =
        nativeManage<ClaudeMemoryResponse>("memory", cwd, org.json.JSONObject().put("scope", scope), targetRuntimeId) ?: get(memoryQuery(scope, cwd))

    suspend fun saveMemory(scope: String, cwd: String?, content: String, targetRuntimeId: String? = settingsRuntimeId()): Result<BridgeSimpleResponse> =
        nativeManage<BridgeSimpleResponse>("save-memory", cwd, org.json.JSONObject().put("scope", scope).put("content", content), targetRuntimeId) ?: call(Request.Builder().url(url(memoryQuery(scope, cwd))).put(ClaudeJson.encodeToString(ClaudeMemoryPut(content)).toRequestBody(jsonType)).build())

    private fun autoMemoryQuery(cwd: String?) = "/memory/auto" + (cwd?.let { "?cwd=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")

    /** Notes Claude saved by itself for the project [cwd] (null = the default workspace). */
    suspend fun autoMemory(cwd: String?, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeAutoMemoryResponse> =
        nativeManage<ClaudeAutoMemoryResponse>("auto-memory", cwd, targetRuntimeId = targetRuntimeId) ?: get(autoMemoryQuery(cwd))

    suspend fun deleteAutoMemory(cwd: String?, name: String, targetRuntimeId: String? = settingsRuntimeId()): Result<BridgeSimpleResponse> {
        nativeManage<BridgeSimpleResponse>("delete-auto-memory", cwd, org.json.JSONObject().put("name", name), targetRuntimeId)?.let { return it }
        val q = autoMemoryQuery(cwd) + (if (cwd == null) "?" else "&") + "name=" + java.net.URLEncoder.encode(name, "UTF-8")
        return call(Request.Builder().url(url(q)).delete().build())
    }

    suspend fun mcpServers(cwd: String? = null, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeMcpResponse> =
        rustRead<ClaudeMcpResponse>("mcp", cwd, targetRuntimeId = targetRuntimeId) ?: get("/mcp" + (cwd?.let { "?cwd=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""))

    suspend fun addMcpServer(req: ClaudeMcpAddRequest, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeCommandOutput> =
        nativeManage<ClaudeCommandOutput>("mcp-add", req.cwd, org.json.JSONObject(ClaudeJson.encodeToString(req)), targetRuntimeId) ?: post("/mcp", ClaudeJson.encodeToString(req))

    suspend fun removeMcpServer(name: String, scope: String?, cwd: String?, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeCommandOutput> {
        nativeManage<ClaudeCommandOutput>("mcp-remove", cwd, org.json.JSONObject().put("name", name).put("scope", scope.orEmpty()), targetRuntimeId)?.let { return it }
        val q = buildString {
            append("/mcp?name=").append(java.net.URLEncoder.encode(name, "UTF-8"))
            scope?.let { append("&scope=").append(it) }
            cwd?.let { append("&cwd=").append(java.net.URLEncoder.encode(it, "UTF-8")) }
        }
        return call(Request.Builder().url(url(q)).delete().build())
    }

    suspend fun plugins(targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudePluginsResponse> =
        nativeManage<ClaudePluginsResponse>("plugins", targetRuntimeId = targetRuntimeId) ?: get("/plugins")

    /** action: install | uninstall | enable | disable | update | marketplace-add | marketplace-remove | marketplace-update */
    suspend fun pluginAction(action: String, body: ClaudePluginAction, targetRuntimeId: String? = settingsRuntimeId()): Result<ClaudeCommandOutput> =
        nativeManage<ClaudeCommandOutput>("plugin", args = org.json.JSONObject().put("action", action).put("body", org.json.JSONObject(ClaudeJson.encodeToString(body))), targetRuntimeId = targetRuntimeId)
            ?: post("/plugins/$action", ClaudeJson.encodeToString(body))

    suspend fun cliJob(): Result<ClaudeCliJob?> = pollRemoteAgentCliJob(
        agent = "claude",
        managedRemote = managedRemote(),
        managedComponent = true,
        completedNotice = "\n请在任务结束后重启远程服务以启用新版本。",
    ) {
        get<ClaudeCliJobResponse>("/cli/job").getOrThrow().let {
            check(it.success) { it.error ?: "CLI 任务不可用" }
            it.job
        }
    }

    suspend fun sandbox(): Result<ClaudeSandboxInfo> = nativeManage<ClaudeSandboxInfo>("sandbox")
        ?: call(Request.Builder().url(url("/sandbox")).get().build(), slowClient)

    /** action: install | update */
    suspend fun startCliJob(action: String): Result<ClaudeCliJob> = startRemoteAgentCliJob(
        agent = "claude",
        displayName = "Claude",
        action = action,
        managedRemote = managedRemote(),
        managedComponent = context?.let(RemoteServerManager::usesManagedRustClaudeComponent) == true,
    ) {
        post<ClaudeCliJobResponse>("/cli/$action").getOrThrow().let {
            check(it.success) { it.error ?: (if (action == "install") "安装" else "更新") + "无法启动" }
            checkNotNull(it.job) { "CLI 未返回组件任务" }
        }
    }

    /**
     * Attaches to a session's WebSocket. Frames with `seq >= since` still in the bridge buffer are replayed first
     * (`since = -1`: no replay). Spawn options apply when the bridge starts the process for the first message.
     */
    fun connect(sessionId: String, since: Long, spawn: BridgeConfigFrame): Flow<ClaudeSocketEvent> =
        if (AuthPreferences.isRemoteEndpoint() && !managedRemote()) connectLegacy(sessionId, since, spawn)
        else connectRust(sessionId, since)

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
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!current()) {
                    webSocket.cancel()
                    trySend(ClaudeSocketEvent.Closed("Claude Rust binding changed", terminal = true))
                    close()
                    return
                }
                trySend(ClaudeSocketEvent.Opened(ClaudeSocket(webSocket, current)))
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!current()) {
                    webSocket.cancel()
                    trySend(ClaudeSocketEvent.Closed("Claude Rust binding changed", terminal = true))
                    close()
                    return
                }
                val frame = try {
                    ClaudeJson.decodeFromString<BridgeFrame>(text)
                } catch (_: Exception) {
                    terminal.set(true)
                    webSocket.cancel()
                    trySend(ClaudeSocketEvent.Closed("Invalid Claude Rust stream frame", terminal = true))
                    close()
                    return
                }
                if (frame.type == "bridge_error" || frame.type == "bridge_state" && frame.event == "exited") terminal.set(true)
                if (trySend(ClaudeSocketEvent.Frame(frame)).isFailure) {
                    webSocket.cancel()
                    close(IllegalStateException("Claude Rust receive queue closed"))
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(ClaudeSocketEvent.Closed(null, terminal.get()))
                close()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                trySend(ClaudeSocketEvent.Closed(t.message.takeUnless { terminal.get() }, terminal.get() || !current() || response?.code in setOf(401, 403, 404, 409)))
                close()
            }
        }
        val ws = try {
            connectSocket(listener)
        } catch (failure: Exception) {
            trySend(ClaudeSocketEvent.Closed(failure.message, terminal = !current() || failure is TerminalSessionException))
            close()
            return@callbackFlow
        }
        awaitClose { ws.close(1000, null) }
    }.buffer(Channel.UNLIMITED)

    private fun connectLegacy(sessionId: String, since: Long, spawn: BridgeConfigFrame): Flow<ClaudeSocketEvent> = callbackFlow {
        val httpUrl = url("/session").toHttpUrl().newBuilder()
            .addQueryParameter("id", sessionId)
            .addQueryParameter("since", since.toString())
            .apply {
                spawn.cwd?.let { addQueryParameter("cwd", it) }
                spawn.model?.let { addQueryParameter("model", it) }
                spawn.permission_mode?.let { addQueryParameter("permission_mode", it) }
                spawn.effort?.let { addQueryParameter("effort", it) }
                spawn.fork_from?.let { addQueryParameter("fork_from", it) }
                spawn.resume_session_at?.let { addQueryParameter("resume_session_at", it) }
                spawn.thinking?.let { addQueryParameter("thinking", it) }
            }
            .build()
        val request = Request.Builder().url(httpUrl.toString().replaceFirst("http", "ws")).build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(ClaudeSocketEvent.Opened(ClaudeSocket(webSocket)))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { ClaudeJson.decodeFromString<BridgeFrame>(text) }
                    .onSuccess { trySend(ClaudeSocketEvent.Frame(it)) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(ClaudeSocketEvent.Closed(null))
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                trySend(ClaudeSocketEvent.Closed(t.message ?: "connection failed"))
                close()
            }
        }
        val ws = bridge.wsClient.newWebSocket(request, listener)
        awaitClose { ws.close(1000, null) }
        // never drop a frame: a lost `result` would leave the turn running forever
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
        val serverStarting = ai.antigem.data.local.LocalServerManager.status.value is ai.antigem.data.local.LocalServerStatus.Starting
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
