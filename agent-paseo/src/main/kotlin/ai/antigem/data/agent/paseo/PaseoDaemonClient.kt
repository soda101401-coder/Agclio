package ai.antigem.data.agent.paseo

import ai.antigem.data.local.SharedHttpClient
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Thin transport adapter for Paseo's official WebSocket protocol. All session traffic is wrapped. */
class PaseoDaemonClient(context: Context, connectionProbe: Boolean = false) {
    private val prefs = context.applicationContext.getSharedPreferences("paseo_connection", Context.MODE_PRIVATE)
    private val clientId = if (connectionProbe) UUID.randomUUID().toString() else prefs.getString("client_id", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("client_id", it).apply()
    }
    private val http: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .dispatcher(Dispatcher())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val usageReports = ConcurrentHashMap<String, MutableList<JSONObject>>()
    private val expectedResponses = ConcurrentHashMap<String, String>()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var hello = CompletableDeferred<Boolean>()
    @Volatile private var isConnected = false
    @Volatile private var configuredConnection: PaseoLocalDaemonAccess.Connection? = null
    @Volatile private var lastError: String? = null
    @Volatile var serverId: String? = null
        private set
    @Volatile var serverInfo: PaseoServerInfo? = null
        private set
    @Volatile var onMessage: ((JSONObject) -> Unit)? = null
    @Volatile var onConnected: (() -> Unit)? = null
    @Volatile var onDisconnected: ((String) -> Unit)? = null

    val connected: Boolean get() = isConnected
    internal val activeConnection get() = configuredConnection.takeIf { isConnected }
    internal val discoveredLocally: Boolean get() = configuredConnection?.discoveredLocally == true
    internal fun captureConnectedSocket(): WebSocket? = socket?.takeIf { isConnected }
    internal fun ownsSocket(target: WebSocket): Boolean = isConnected && socket === target

    internal fun configure(connection: PaseoLocalDaemonAccess.Connection) {
        if (configuredConnection == connection && socket != null) return
        configuredConnection = connection
        val oldSocket = socket
        socket = null
        isConnected = false
        hello = CompletableDeferred()
        failPending(IllegalStateException("Paseo 连接配置已更改"))
        oldSocket?.close(1000, "Configuration changed")
    }

    fun connect() {
        if (socket != null) return
        val connection = configuredConnection ?: run {
            onDisconnected?.invoke("尚未取得本机 Paseo Daemon 地址")
            return
        }
        hello = CompletableDeferred()
        lastError = null
        fun diagnostic(raw: String): String {
            val redacted = connection.secret?.takeIf(String::isNotBlank)?.let { raw.replace(it, "[redacted]") } ?: raw
            return redacted.filterNot { it.isISOControl() }.take(512)
        }
        var authRejected = false
        val request = Request.Builder().url(connection.endpoint).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (socket !== webSocket) return
                val secret = connection.secret
                val authMode = connection.authMode
                if (authMode != PaseoAuthMode.NONE && secret.isNullOrBlank()) {
                    lastError = if (authMode == PaseoAuthMode.PASSWORD) "Paseo Daemon 密码不可用" else "Paseo 本机凭据不可用"
                    hello.complete(false)
                    onDisconnected?.invoke(lastError!!)
                    webSocket.close(1008, "Local credential unavailable")
                    return
                }
                val msg = JSONObject().put("type", "hello").put("clientId", clientId).put("clientType", "mobile")
                    .put("protocolVersion", 1).put("capabilities", JSONObject().put("hello_rejection", true)
                        .put("explicit_event_subscriptions", true).put("selective_agent_timeline", true)
                        .put("all_providers", true))
                when (authMode) {
                    PaseoAuthMode.LOCAL_CREDENTIAL -> msg.put("auth", JSONObject().put("kind", "localCredential").put("token", secret))
                    PaseoAuthMode.PASSWORD -> msg.put("auth", JSONObject().put("kind", "password").put("password", secret))
                    PaseoAuthMode.NONE -> Unit
                }
                webSocket.send(msg.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (root.optString("type")) {
                    "hello.rejected" -> {
                        isConnected = false
                        val reason = diagnostic(root.optString("reason"))
                        val lower = reason.lowercase()
                        val isAuthError = "credential" in lower || "auth" in lower || "password" in lower || "token" in lower
                        if (isAuthError) {
                            authRejected = true
                            if (configuredConnection === connection) configuredConnection = connection.copy(secret = null)
                        }
                        val detail = when {
                            "protocol" in lower || "version" in lower -> "Paseo 协议版本不兼容：$reason"
                            isAuthError -> "Paseo 本机凭据无效或 Daemon 已重启，请重新获取凭据（${reason.ifBlank { "auth rejected" }}）"
                            else -> "Paseo 握手被拒绝：${reason.ifBlank { "未知原因" }}"
                        }
                        lastError = detail
                        hello.complete(false)
                        onDisconnected?.invoke(detail)
                        webSocket.close(1008, "Hello rejected")
                    }
                    "session" -> {
                        val msg = root.optJSONObject("message") ?: return
                        val payload = msg.optJSONObject("payload") ?: msg
                        if (msg.optString("type") == "status" && payload.optString("status") == "server_info") {
                            serverId = payload.optString("serverId").takeIf(String::isNotBlank)
                            serverInfo = payload.toServerInfo()
                            isConnected = true
                            lastError = null
                            hello.complete(true)
                            onConnected?.invoke()
                        }
                        val requestId = payload.optString("requestId").takeIf { it.isNotBlank() }
                        val responseType = msg.optString("type")
                        if (responseType == "usage.list_reports.update" && requestId != null) {
                            payload.optJSONObject("report")?.let { usageReports[requestId]?.add(it) }
                        }
                        val expected = requestId?.let { expectedResponses[it] }
                        val status = payload.optString("status")
                        val accepted = when (expected) {
                            "agent_create_status" -> responseType == "status" && status in setOf("agent_created", "agent_create_failed")
                            "agent_resume_status" -> responseType == "status" && status == "agent_resumed"
                            else -> expected == responseType
                        }
                        if (requestId != null && accepted) {
                            expectedResponses.remove(requestId)
                            val request = pending.remove(requestId)
                            if (payload.optString("status") == "agent_create_failed") {
                                request?.completeExceptionally(IllegalStateException(
                                    payload.optString("message").ifBlank { payload.optString("error").ifBlank { "Paseo Agent 创建失败" } }
                                ))
                            } else request?.complete(msg)
                        } else if (requestId != null && responseType == "rpc_error" && expected != null) {
                            expectedResponses.remove(requestId)
                            val error = payload.optJSONObject("error") ?: msg.optJSONObject("error")
                            val errorMessage = error?.optString("message")?.takeIf { it.isNotBlank() }
                                ?: payload.optString("error").takeIf { it.isNotBlank() }
                                ?: payload.optString("message").takeIf { it.isNotBlank() }
                                ?: "Paseo 请求失败"
                            pending.remove(requestId)?.completeExceptionally(IllegalStateException(
                                errorMessage
                            ))
                        }
                        onMessage?.invoke(msg)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket !== webSocket) return
                socket = null
                isConnected = false
                val httpCode = response?.code
                val cause = diagnostic(t.message ?: t.javaClass.simpleName)
                lastError = lastError ?: when (httpCode) {
                    404, 400 -> "Paseo WebSocket 路径或协议版本不兼容（HTTP $httpCode）：$cause"
                    401, 403 -> "Paseo 本机凭据被拒绝（HTTP $httpCode）：$cause"
                    else -> "Paseo WebSocket 连接失败（HTTP ${httpCode ?: "无响应"}）：$cause"
                }
                hello.complete(false)
                if ((httpCode == 401 || httpCode == 403 || authRejected) && configuredConnection === connection) {
                    configuredConnection = connection.copy(secret = null)
                }
                failPending(t)
                onDisconnected?.invoke(lastError!!)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket !== webSocket) return
                socket = null
                isConnected = false
                val detail = diagnostic(reason).ifBlank { "Paseo 连接已关闭" }
                lastError = lastError?.let { "$it（WebSocket close=$code）" } ?: "$detail（WebSocket close=$code）"
                hello.complete(false)
                if (authRejected && configuredConnection === connection) {
                    configuredConnection = connection.copy(secret = null)
                }
                failPending(IllegalStateException(lastError!!))
                onDisconnected?.invoke(lastError!!)
            }
        })
    }

    internal suspend fun awaitHandshake(timeoutMs: Long = 12_000) {
        connect()
        val accepted = try {
            kotlinx.coroutines.withTimeout(timeoutMs) { hello.await() }
        } catch (t: kotlinx.coroutines.TimeoutCancellationException) {
            val reason = "Paseo WebSocket 握手超时，可能是服务版本不兼容或 Daemon 无响应"
            lastError = reason
            val oldSocket = socket
            socket = null
            isConnected = false
            oldSocket?.cancel()
            onDisconnected?.invoke(reason)
            throw IllegalStateException(reason, t)
        }
        if (!accepted)
            throw IllegalStateException(lastError ?: "Paseo WebSocket 握手超时或协议版本不兼容")
    }

    suspend fun request(
        type: String,
        fields: JSONObject = JSONObject(),
        timeoutMs: Long = 12_000,
        expectedResponseType: String? = null,
        expectedSocket: WebSocket? = null
    ): JSONObject = withContext(Dispatchers.IO) {
        if (expectedSocket == null) awaitHandshake(timeoutMs)
        val target = expectedSocket ?: socket ?: error("Paseo WebSocket 不可用")
        check(ownsSocket(target)) { "Paseo 连接已切换。" }
        val id = fields.optString("requestId").ifBlank { UUID.randomUUID().toString() }
        fields.put("requestId", id)
        val deferred = CompletableDeferred<JSONObject>()
        pending[id] = deferred
        expectedResponses[id] = expectedResponseType ?: expectedResponseType(type)
        val message = JSONObject().put("type", type).put("requestId", id)
        fields.keys().forEach { key -> if (key != "requestId") message.put(key, fields.get(key)) }
        if (!ownsSocket(target) || !target.send(JSONObject().put("type", "session").put("message", message).toString())) {
            pending.remove(id)
            expectedResponses.remove(id)
            throw IllegalStateException("Paseo WebSocket 不可用")
        }
        try {
            kotlinx.coroutines.withTimeout(timeoutMs) { deferred.await() }.also {
                check(ownsSocket(target)) { "Paseo 连接已切换，操作结果未确认。" }
            }
        } finally { pending.remove(id); expectedResponses.remove(id) }
    }

    suspend fun request(spec: PaseoRequestSpec, timeoutMs: Long = 12_000, expectedSocket: WebSocket? = null): JSONObject = request(
        type = spec.type,
        fields = spec.fields.toJsonObject(),
        timeoutMs = timeoutMs,
        expectedResponseType = spec.expectedResponseType,
        expectedSocket = expectedSocket
    )

    internal suspend fun listAgentUsage(agentId: String): List<JSONObject> {
        val id = UUID.randomUUID().toString()
        val reports = mutableListOf<JSONObject>()
        usageReports[id] = reports
        try {
            val response = request(
                "usage.list_reports.request",
                JSONObject().put("requestId", id).put("agentId", agentId),
                expectedResponseType = "usage.list_reports.response"
            )
            val payload = response.optJSONObject("payload") ?: response
            check(payload.isNull("error")) { payload.optString("error") }
            return reports.toList()
        } finally {
            usageReports.remove(id)
        }
    }

    suspend fun listHosts(observe: Boolean = false) = request(PaseoProtocol.hostList(observe))
    suspend fun addHost(input: PaseoHostInput) = request(PaseoProtocol.hostAdd(input))
    suspend fun updateHost(
        registrationId: String,
        label: String? = null,
        metadata: Map<String, String>? = null,
        enabled: Boolean? = null,
        connection: String? = null,
        replaceIdentity: Boolean? = null
    ) = request(PaseoProtocol.hostUpdate(registrationId, label, metadata, enabled, connection, replaceIdentity))
    suspend fun removeHost(registrationId: String) = request(PaseoProtocol.hostRemove(registrationId))

    suspend fun createWorkspace(input: PaseoWorkspaceCreate): PaseoWorkspace {
        val response = request(PaseoProtocol.workspaceCreate(input))
        val payload = response.optJSONObject("payload") ?: response
        if (!payload.isNull("error")) {
            error(payload.optString("error").ifBlank { "Paseo 未能创建工作区" })
        }
        return payload.optJSONObject("workspace")?.let(PaseoWorkspace::from)?.takeIf { it.id.isNotBlank() }
            ?: error("Paseo 未返回已创建的工作区")
    }
    suspend fun listWorkspaces(includeBackground: Boolean = false) = request(PaseoProtocol.workspaceList(includeBackground))
    suspend fun renameWorkspace(workspaceId: String, title: String?) = request(PaseoProtocol.workspaceRename(workspaceId, title))
    suspend fun archiveWorkspace(workspaceId: String) = request(PaseoProtocol.workspaceArchive(workspaceId))

    suspend fun createAgent(input: PaseoAgentCreate, expectedSocket: WebSocket): JSONObject = try {
        request(PaseoProtocol.agentCreate(input), expectedSocket = expectedSocket)
    } catch (error: IllegalStateException) {
        if (!error.isUnsupportedModernRequest()) throw error
        request(PaseoProtocol.legacyAgentCreate(input), expectedSocket = expectedSocket)
    }

    suspend fun sendPrompt(
        agentId: String,
        prompt: String,
        messageId: String? = null,
        activeTurnBehavior: String? = null,
        sourceAgentId: String? = null,
        sourceAgentServerId: String? = null,
        sessionMode: String? = null,
        images: List<Map<String, String>> = emptyList(),
        attachments: List<Map<String, Any?>> = emptyList(),
        expectedSocket: WebSocket
    ) = request(PaseoProtocol.sendPrompt(
        agentId, prompt, messageId, activeTurnBehavior, sourceAgentId, sourceAgentServerId, sessionMode, images, attachments
    ), expectedSocket = expectedSocket)

    suspend fun listCommands(agentId: String, draftConfig: Map<String, Any?>? = null, expectedSocket: WebSocket? = null) =
        request(PaseoProtocol.listCommands(agentId, draftConfig), expectedSocket = expectedSocket)

    internal suspend fun uploadFile(file: File, name: String, mime: String, expectedServer: String): JSONObject =
        withContext(Dispatchers.IO) {
            val target = socket ?: error("Paseo 未连接。")
            check(serverInfo?.features?.contains("binaryChunkingV1") == true) { "当前 Paseo Daemon 不支持二进制文件上传。" }
            val id = UUID.randomUUID().toString()
            val size = file.length()
            val modifiedAt = Instant.ofEpochMilli(file.lastModified()).toString()
            val message = JSONObject().put("type", "file.upload.request").put("requestId", id)
                .put("fileName", name).put("mimeType", mime).put("size", size).put("modifiedAt", modifiedAt)
            val metadata = JSONObject().put("fileName", name).put("mime", mime).put("size", size)
                .put("modifiedAt", modifiedAt).put("encoding", "binary").toString().encodeToByteArray()
            val response = CompletableDeferred<JSONObject>()
            fun checkConnection() {
                check(socket === target && connected && serverId == expectedServer) { "上传期间 Paseo 连接已切换。" }
            }
            suspend fun sendFrame(op: Int, bytes: ByteArray = byteArrayOf(), length: Int = bytes.size) {
                while (target.queueSize() > 1024 * 1024 && !response.isCompleted) {
                    checkConnection()
                    delay(20)
                }
                if (!response.isCompleted) {
                    checkConnection()
                    check(target.send(paseoFileFrame(op, id, bytes, length).toByteString())) { "Paseo 文件上传连接已关闭。" }
                }
            }
            pending[id] = response
            expectedResponses[id] = "file.upload.response"
            try {
                val reply = withTimeout(120_000) {
                    checkConnection()
                    check(target.send(JSONObject().put("type", "session").put("message", message).toString())) {
                        "Paseo 未接收文件上传请求。"
                    }
                    sendFrame(0x10, metadata)
                    file.inputStream().use { input ->
                        val bytes = ByteArray(128 * 1024)
                        while (!response.isCompleted) {
                            val count = input.read(bytes)
                            if (count < 0) break
                            sendFrame(0x11, bytes, count)
                        }
                    }
                    sendFrame(0x12)
                    response.await()
                }
                val payload = reply.optJSONObject("payload") ?: reply
                val uploaded = payload.optJSONObject("file") ?: error(
                    payload.optString("error").takeUnless { payload.isNull("error") || it.isBlank() } ?: "Paseo 未返回已上传文件。"
                )
                check(uploaded.optString("type") == "uploaded_file" && uploaded.optString("path").isNotBlank()) {
                    "Paseo 返回了无效的文件引用。"
                }
                uploaded
            } finally {
                pending.remove(id, response)
                expectedResponses.remove(id)
            }
        }

    suspend fun updateAgent(
        agentId: String,
        name: String? = null,
        labels: Map<String, String>? = null,
        settings: PaseoAgentSettings? = null,
        expectedSocket: WebSocket? = null
    ): List<JSONObject> = PaseoProtocol.agentUpdate(agentId, name, labels, settings).map { request(it, expectedSocket = expectedSocket) }

    suspend fun stopAgent(agentId: String, expectedSocket: WebSocket? = null) = request(PaseoProtocol.agentStop(agentId), expectedSocket = expectedSocket)
    suspend fun detachAgent(agentId: String) = request(PaseoProtocol.agentDetach(agentId))
    suspend fun archiveAgent(agentId: String) = request(PaseoProtocol.agentArchive(agentId))
    suspend fun killAgent(agentId: String) = request(PaseoProtocol.agentKill(agentId))
    suspend fun listProfiles() = request(PaseoProtocol.profileList())
    suspend fun getProvidersSnapshot(cwd: String? = null) = request(
        PaseoRequestSpec(
            type = "get_providers_snapshot_request",
            expectedResponseType = "get_providers_snapshot_response",
            fields = cwd?.let { mapOf("cwd" to it) }.orEmpty()
        )
    )
    suspend fun refreshProvidersSnapshot(cwd: String?) {
        val response = request(
            PaseoRequestSpec(
                type = "refresh_providers_snapshot_request",
                expectedResponseType = "refresh_providers_snapshot_response",
                fields = cwd?.let { mapOf("cwd" to it) }.orEmpty()
            ),
            timeoutMs = 120_000
        )
        check(response.optJSONObject("payload")?.optBoolean("acknowledged") == true) {
            "Paseo 未确认 Provider 快照刷新完成。"
        }
    }

    fun send(type: String, fields: JSONObject, expectedServerId: String? = null): Boolean {
        val target = socket ?: return false
        if (expectedServerId != null && (!isConnected || serverId != expectedServerId)) return false
        val message = JSONObject().put("type", type)
        fields.keys().forEach { key -> message.put(key, fields.get(key)) }
        return target.send(JSONObject().put("type", "session").put("message", message).toString())
    }

    internal fun resetConnection() {
        configuredConnection = null
        serverId = null
        serverInfo = null
        close()
        hello.complete(false)
    }

    fun close() {
        val oldSocket = socket
        socket = null
        isConnected = false
        oldSocket?.close(1000, "Agclio closed")
        failPending(IllegalStateException("Paseo client closed"))
    }

    private fun failPending(error: Throwable) {
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
        expectedResponses.clear()
    }

    private fun expectedResponseType(request: String): String = when (request) {
        "fetch_agents_request" -> "fetch_agents_response"
        "fetch_workspaces_request" -> "fetch_workspaces_response"
        "fetch_agent_timeline_request" -> "fetch_agent_timeline_response"
        "send_agent_message_request" -> "send_agent_message_response"
        "cancel_agent_request" -> "cancel_agent_response"
        "fetch_agent_request" -> "fetch_agent_response"
        "resume_agent_request" -> "agent_resume_status"
        "create_agent_request" -> "agent_create_status"
        "agent.timeline.set_subscription.request" -> "agent.timeline.set_subscription.response"
        "update_agent_request" -> "update_agent_response"
        "archive_agent_request" -> "agent_archived"
        "delete_agent_request" -> "agent_deleted"
        "agent.create.request" -> "agent.create.response"
        "workspace.create.request" -> "workspace.create.response"
        "workspace.title.set.request" -> "workspace.title.set.response"
        "archive_workspace_request" -> "archive_workspace_response"
        "agent.config.apply.request" -> "agent.config.apply.response"
        "agent.detach.request" -> "agent.detach.response"
        "get_daemon_config_request" -> "get_daemon_config_response"
        "daemon.get_status.request" -> "daemon.get_status.response"
        "diagnostics.request" -> "diagnostics.response"
        "provider.controls.list.request" -> "provider.controls.list.response"
        "hosts.list.request" -> "hosts.list.response"
        "hosts.add.request" -> "hosts.add.response"
        "hosts.update.request" -> "hosts.update.response"
        "hosts.remove.request" -> "hosts.remove.response"
        else -> "${request.removeSuffix("_request")}_response"
    }

    private fun Throwable.isUnsupportedModernRequest(): Boolean {
        val text = message.orEmpty().lowercase()
        return listOf("unsupported", "unknown message", "unknown request", "unrecognized", "not implemented")
            .any(text::contains)
    }

    private fun Map<String, Any?>.toJsonObject(): JSONObject = JSONObject().also { json ->
        forEach { (key, value) -> json.put(key, value.toJsonValue()) }
    }

    private fun Any?.toJsonValue(): Any? = when (this) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { json ->
            forEach { (key, value) -> if (key is String) json.put(key, value.toJsonValue()) }
        }
        is Iterable<*> -> JSONArray().also { array -> forEach { array.put(it.toJsonValue()) } }
        is Array<*> -> JSONArray().also { array -> forEach { array.put(it.toJsonValue()) } }
        else -> this
    }

    private fun JSONObject.toServerInfo(): PaseoServerInfo? {
        val id = optString("serverId").takeIf(String::isNotBlank) ?: return null
        val featuresObject = optJSONObject("features")
        val enabledFeatures = featuresObject?.let { features ->
            features.keys().asSequence().filter { features.optBoolean(it, false) }.toSet()
        }.orEmpty()
        val capabilitiesObject = optJSONObject("capabilities")
        val capabilities = capabilitiesObject?.let { capabilities ->
            capabilities.keys().asSequence().associateWith { capabilities.opt(it) }
        }.orEmpty()
        return PaseoServerInfo(
            serverId = id,
            protocolVersion = if (has("protocolVersion")) optInt("protocolVersion") else null,
            version = optString("version").takeIf(String::isNotBlank),
            features = enabledFeatures,
            capabilities = capabilities
        )
    }
}
