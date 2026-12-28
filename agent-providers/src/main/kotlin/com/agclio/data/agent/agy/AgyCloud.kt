package com.agclio.data.agent.agy

import com.agclio.data.session.AgyCloudProjectV2
import com.agclio.data.session.AgyCloudOwnerV2
import com.agclio.data.session.AgyCloudResourceV2
import com.agclio.data.session.AgyCloudMutationV2
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.data.remote.RemoteServerManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.agclio.data.remote.services.withAgyHubJsonAccount
import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyAccounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Antigravity cloud agents (what Antigravity calls Remote Agents): chats that run in a Google-managed VM with the
 * project's GitHub repos cloned in, and keep working when the phone is off. Everything goes through the agy hub, the
 * same way the Antigravity app does it (requests marked with the remote backend); the app never calls Google itself.
 *
 * Needs Google AI Pro or Ultra on a personal account. The hub refuses the VM terminal for these chats, so commands
 * are run by asking the agent; a port the agent serves can be fetched for a preview ([fetchPort]).
 */
object AgyCloud {
    private const val BACKEND = "BACKEND_TYPE_REMOTE_AICODE"
    private const val STATE_UNSPECIFIED = "REMOTEAGENTPROXYPLUGINCONNECTION_STATE_STATE_UNSPECIFIED"
    private const val STATE_CONNECTED = "REMOTEAGENTPROXYPLUGINCONNECTION_STATE_CONNECTED"
    private const val STATE_EXPIRED = "EXPIRED"
    private val CONNECTION_STATES_BY_NUMBER = mapOf(
        0 to STATE_UNSPECIFIED,
        1 to STATE_CONNECTED,
        2 to STATE_EXPIRED,
    )
    const val WEB_URL = "https://antigravity.google.com/remote"

    enum class CloudEnvironmentState { UNKNOWN, ACTIVE, PAUSED, RESUMING }

    data class CloudProject(val id: String, val name: String, val repos: List<AgyCloudResourceV2>, val owner: AgyCloudOwnerV2)

    data class SandboxPortHeader(val name: String, val value: String)

    class SandboxPortResponse(
        val statusCode: Int,
        val headers: List<SandboxPortHeader>,
        val body: ByteArray,
        val truncated: Boolean,
    )

    data class CloudConnection(val id: String, val account: String, val state: String,
        val connected: Boolean, val expired: Boolean, val canDisconnect: Boolean)

    data class CloudPlugin(
        val id: String,
        val name: String,
        val description: String,
        val logoUrl: String,
        val connected: Boolean,
        val expired: Boolean,
        val account: String,
        val connections: List<CloudConnection> = emptyList(),
        val origin: ResourceOrigin? = null
    )

    /** Current Antigravity sign-in mode or license does not support cloud agents (fail fast, no retry). */
    class UnsupportedCloudAccountException(message: String) : Exception(message)

    /** Project picker projection; the reviewed native directory has only one owner. */
    fun projectRows(rows: List<AgyCloudProjectV2>): List<CloudProject> =
        RustBridgeControlStore.currentAgyCloudOwner()?.let { owner -> rows.map { it.toCloudProject(owner) } }.orEmpty()

    val loading: StateFlow<Boolean> get() = RustBridgeControlStore.agyCloudLoading
    val error: StateFlow<String?> get() = RustBridgeControlStore.agyCloudError

    /** Per-conversation cloud VM lifecycle state (used to show paused notices and resume progress). */
    private val _environmentStates = MutableStateFlow<Map<String, CloudEnvironmentState>>(emptyMap())
    val environmentStates: StateFlow<Map<String, CloudEnvironmentState>> = _environmentStates.asStateFlow()

    /** Last actionable error when checking or resuming a conversation's cloud VM. */
    private val _environmentErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val environmentErrors: StateFlow<Map<String, String>> = _environmentErrors.asStateFlow()

    /** The cloud project new Antigravity chats start in; null = they run on the hub's machine (as before). */
    val selectedProjectId: StateFlow<String?> get() = RustBridgeControlStore.selectedAgyCloudProjectId

    /**
     * Settings → Antigravity → Cloud agents. Off (the default): the app never asks the hub for cloud projects or
     * cloud chats, and new chats run on the hub's machine.
     */
    val enabled: StateFlow<Boolean> get() = RustBridgeControlStore.agyCloudEnabled

    fun setEnabled(on: Boolean) {
        if (RustBridgeControlStore.agyCloudEnabled.value == on) return
        RustBridgeControlStore.setAgyCloudEnabled(on)
        if (!on) {
            // new chats run on the hub's machine again; nothing cloud is shown
            _environmentStates.value = emptyMap()
            _environmentErrors.value = emptyMap()
        }
    }

    fun select(projectId: String?) {
        RustBridgeControlStore.selectAgyCloudProject(projectId)
    }

    fun projectName(id: String?): String? =
        RustBridgeControlStore.agyCloudProjectName(id)

    // ------------------------------------------------------------------------------------------------ auth & warm-up guards

    /**
     * Explicit non-retryable FAILED_PRECONDITION / eligibility / auth-mode / admin-policy errors that must fail fast
     * instead of waiting through the 90s warm-up retry loop.
     */
    fun isNonRetryablePrecondition(message: String?): Boolean {
        val m = message.orEmpty()
        if (m.isBlank()) return false
        return NON_RETRYABLE_PRECONDITION_MARKERS.any { m.contains(it, ignoreCase = true) }
    }

    /**
     * The hub refuses cloud calls with FAILED_PRECONDITION ("cloud conversations are not enabled") for about a minute
     * after it starts: its account feature switch for cloud agents (`enable-remote-ai`) only turns on with its first
     * feature-flag poll, ~60 s after start (tested with agy 1.5.3; the hub's own web UI waits the same way).
     * Non-retryable license/auth-mode/admin preconditions are excluded so ineligible accounts fail fast.
     */
    fun isWarmingUp(message: String?): Boolean {
        val m = message.orEmpty()
        if (m.isBlank() || isNonRetryablePrecondition(m)) return false
        return m.replace("%20", " ").contains("cloud conversations are not enabled", ignoreCase = true)
    }

    // ------------------------------------------------------------------------------------------------ projects

    private fun JSONObject.jsonString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private fun JSONObject.jsonBool(key: String): Boolean =
        !isNull(key) && optBoolean(key, false)

    private fun JSONArray?.jsonObjects(): List<JSONObject> {
        val array = this ?: return emptyList()
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let(::add)
            }
        }
    }

    private fun JSONObject.toCloudResource() = AgyCloudResourceV2(
        type = jsonString("type"),
        resourceId = jsonString("resourceId"),
        displayName = jsonString("displayName"),
        iconUrl = jsonString("iconUrl"),
        url = jsonString("url"),
        isPrivate = jsonBool("isPrivate"),
        defaultBranch = jsonString("defaultBranch"),
    )

    private fun AgyCloudProjectV2.toCloudProject(owner: AgyCloudOwnerV2): CloudProject =
        CloudProject(id = id, name = name.ifBlank { "云端项目" }, repos = resources, owner = owner)

    suspend fun refreshProjects(): Result<List<CloudProject>> = withContext(Dispatchers.IO) {
        if (!enabled.value) return@withContext Result.success(emptyList())
        val result = RustBridgeControlStore.refreshAgyCloudProjects(prepare = true)
        if (!enabled.value) return@withContext Result.success(emptyList())
        val list = result.getOrElse { failure ->
            val raw = rpcMessage(failure)
            return@withContext if (isNonRetryablePrecondition(raw)) {
                Result.failure(UnsupportedCloudAccountException(friendlyError(raw)))
            } else Result.failure(failure)
        }
        val owner = RustBridgeControlStore.currentAgyCloudOwner()
            ?: return@withContext Result.failure(IllegalStateException("云端项目来源未确认。"))
        val mapped = list.map { it.toCloudProject(owner) }
        Result.success(mapped)
    }

    private suspend fun submitProject(command: AgyCloudMutationV2, origin: ResourceOrigin): Result<String> {
        if (origin.cloudOwner != command.owner || projectOrigin() != origin || !enabled.value)
            return Result.failure(IllegalStateException("云端账户或 Hub 已变化，请重新打开项目。"))
        val result = RustBridgeControlStore.mutateAgyCloudProject(command) { enabled.value && projectOrigin() == origin }
        if (result.isSuccess && projectOrigin() == origin) refreshProjects()
        else if (result.isFailure && resourceOrigin() == origin.copy(cloudOwner = null)) refreshProjects()
        return result.recoverCatching { failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            throw IllegalStateException(friendlyError(rpcMessage(failure)), failure)
        }
    }

    suspend fun createProject(name: String, repos: List<AgyCloudResourceV2>, origin: ResourceOrigin = projectOrigin(),
        projectId: String = java.util.UUID.randomUUID().toString()): Result<String> {
        val owner = origin.cloudOwner ?: return Result.failure(IllegalStateException("云端账户未确认，请刷新。"))
        return submitProject(AgyCloudMutationV2(owner, "create", projectId, name.trim().ifBlank { "云端项目" },
            resources = repos), origin)
    }

    suspend fun rename(projectId: String, name: String, expectedOwner: AgyCloudOwnerV2? = null): Result<Unit> {
        val origin = projectOrigin()
        val owner = expectedOwner ?: origin.cloudOwner ?: return Result.failure(IllegalStateException("云端账户未确认，请刷新。"))
        return submitProject(AgyCloudMutationV2(owner, "rename", projectId, name.trim()), origin).map { Unit }
    }

    /** Deletes the project with its cloud chats only on its reviewed native account. */
    suspend fun deleteProject(projectId: String, expectedOwner: AgyCloudOwnerV2? = null): Result<Unit> {
        val origin = projectOrigin()
        val owner = expectedOwner ?: origin.cloudOwner ?: return Result.failure(IllegalStateException("云端账户未确认，请刷新。"))
        return submitProject(AgyCloudMutationV2(owner, "delete", projectId), origin).map {
            if (projectOrigin() == origin && selectedProjectId.value == projectId) select(null)
        }
    }

    // ------------------------------------------------------------------------------------------------ paused environment & resume

    /**
     * Detects Hub / remote-agent responses indicating that a cloud conversation's VM environment is paused,
     * hibernated, or stopped (matching Antigravity CLI 1.6.0 paused-environment handling across viewers and preview).
     */
    fun isPausedEnvironmentError(message: String?): Boolean {
        val m = message.orEmpty()
        if (m.isBlank()) return false
        if (PAUSED_ENVIRONMENT_CODES.any { m.contains(it, ignoreCase = true) }) return true
        val hasEnvSubject = m.contains("environment", true) || m.contains("sandbox", true) ||
            m.contains("workspace", true) || m.contains("vm", true) || m.contains("环境")
        val hasPausedVerb = m.contains("paused", true) || m.contains("suspended", true) ||
            m.contains("hibernat", true) || m.contains("stopped", true) ||
            m.contains("sleeping", true) || m.contains("not running", true) || m.contains("已暂停")
        return hasEnvSubject && hasPausedVerb
    }

    fun markEnvironmentPaused(conversationId: String, detail: String? = null) {
        if (conversationId.isBlank()) return
        _environmentStates.update { current ->
            if (current[conversationId] == CloudEnvironmentState.RESUMING) current
            else current + (conversationId to CloudEnvironmentState.PAUSED)
        }
        val clean = detail?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            _environmentErrors.update { it + (conversationId to clean) }
        }
    }

    fun markEnvironmentActive(conversationId: String) {
        if (conversationId.isBlank()) return
        _environmentStates.update { it + (conversationId to CloudEnvironmentState.ACTIVE) }
        _environmentErrors.update { it - conversationId }
    }

    /**
     * Resumes a paused cloud conversation environment via
     * `LanguageServerService/WarmUpEnvironment`.
     */
    suspend fun resumeEnvironment(conversationId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val id = conversationId.trim()
        if (id.isEmpty()) return@withContext Result.failure(IllegalArgumentException("缺少云端会话 ID。"))
        if (!enabled.value) return@withContext Result.failure(IllegalStateException("云智能体未开启。"))
        val origin = RustBridgeControlStore.captureAgySessionScope()
        _environmentStates.update { it + (id to CloudEnvironmentState.RESUMING) }
        _environmentErrors.update { it - id }
        val result = RustBridgeControlStore.agySessionAction(origin, id, "WarmUpEnvironment", JsonObject(emptyMap()))
        if (RustBridgeControlStore.captureAgySessionScope() != origin) return@withContext result.map { Unit }
        result.fold(
            onSuccess = {
                markEnvironmentActive(id)
                Result.success(Unit)
            },
            onFailure = { err ->
                val friendly = friendlyError(rpcMessage(err))
                _environmentStates.update { it + (id to CloudEnvironmentState.PAUSED) }
                _environmentErrors.update { it + (id to friendly) }
                Result.failure(Exception(friendly, err))
            }
        )
    }

    // ------------------------------------------------------------------------------------------------ remote resources

    data class ResourceProvider(val type: String, val name: String)
    data class ResourceKey(val type: String, val id: String)
    data class ResourceOrigin internal constructor(val endpoint: String, val bridge: String,
        val rust: Boolean, val host: String?, val generation: Long?, val account: Long, val execution: Long,
        val cloudOwner: AgyCloudOwnerV2? = null, val runtimeId: String? = null)
    fun resourceOrigin(): ResourceOrigin {
        val status = LocalServerManager.agyHubPreviewStatus.value
        return ResourceOrigin(AuthPreferences.currentHubUrl, AuthPreferences.currentBridgeHttpUrl,
            LocalServerManager.ownsAgyHub(), status.hostGeneration, status.generation,
            status.accountRevision, AgyAccounts.executionGeneration, runtimeId = status.runtimeId.takeIf { LocalServerManager.ownsAgyHub() })
    }
    fun projectOrigin(): ResourceOrigin = resourceOrigin().copy(cloudOwner = RustBridgeControlStore.currentAgyCloudOwner())
    fun resourceKey(resource: AgyCloudResourceV2) = ResourceKey(resource.type, resource.resourceId)
    private fun checkOrigin(origin: ResourceOrigin) {
        check(enabled.value && resourceOrigin() == origin.copy(cloudOwner = null) &&
            (origin.cloudOwner == null || projectOrigin() == origin)) { "云端账户或 Hub 已变化，请重新打开项目。" }
    }

    // Old standalone remote Hubs have no Rust SessionRuntime. Preserve that explicit contract,
    // never fall back to the direct Hub protocol for a managed connection or failed operation.
    private fun legacyRemote() = AuthPreferences.isRemoteEndpoint() && !RemoteServerManager.usesManagedRustAgy()

    private suspend fun cloudExtension(origin: ResourceOrigin, operation: String,
        projectOwned: Boolean = false, arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}
    ): Result<Pair<AgyCloudOwnerV2, JsonElement>> = runCatching {
        fun sameOrigin() = enabled.value && resourceOrigin() == origin.copy(cloudOwner = null) &&
            (!projectOwned || projectOrigin() == origin)
        check(sameOrigin()) { "云端账户或 Hub 已变化，请重新打开项目。" }
        val scope = RustBridgeControlStore.captureAgySessionScope()
        val reviewed = origin.cloudOwner
        val runtime = reviewed?.runtimeId ?: origin.runtimeId
        val generation = reviewed?.generation ?: origin.generation.takeIf { origin.rust }
        val params = buildJsonObject {
            put("operation", operation)
            reviewed?.let { put("owner", SessionRuntimeJson.encodeToJsonElement(AgyCloudOwnerV2.serializer(), it)) }
            generation?.let { put("generation", it) }
            arguments()
        }
        val receipt = RustBridgeControlStore.agySessionAction(scope, "provider-defaults",
            "cloud_extensions", params, runtimeId = runtime).getOrThrow().jsonObject
        check(sameOrigin()) { "云端连接已变化，请刷新核对。" }
        val owner = SessionRuntimeJson.decodeFromString(AgyCloudOwnerV2.serializer(), checkNotNull(receipt["owner"]).toString())
        check(owner.profile == scope.profile && (runtime == null || owner.runtimeId == runtime) &&
            (generation == null || owner.generation == generation) && (reviewed == null || owner == reviewed))
        owner to checkNotNull(receipt["value"])
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun resourceProviders(origin: ResourceOrigin): Result<List<ResourceProvider>> =
        if (legacyRemote()) legacyResourceProviders(origin)
        else cloudExtension(origin, "providers", projectOwned = true).mapCatching { (_, data) ->
            JSONArray(data.toString()).jsonObjects().map { ResourceProvider(it.getString("type"), it.getString("name")) }
        }

    suspend fun resources(origin: ResourceOrigin, provider: ResourceProvider): Result<List<AgyCloudResourceV2>> =
        if (legacyRemote()) legacyResources(origin, provider)
        else cloudExtension(origin, "resources", projectOwned = true) { put("providerType", provider.type) }
            .mapCatching { (_, data) -> JSONArray(data.toString()).jsonObjects().map { it.toCloudResource() } }

    private suspend fun legacyResourceProviders(origin: ResourceOrigin): Result<List<ResourceProvider>> =
        withAgyHubJsonAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val response = client.unary(
                method = "ListResourceProviders",
                body = JSONObject().put("backend", BACKEND),
                requireBody = true,
            )
            val providers = response.optJSONArray("providers").jsonObjects()
                .groupBy { it.jsonString("type") }.values.mapNotNull { entries ->
                    val provider = entries.singleOrNull() ?: return@mapNotNull null
                    val type = provider.jsonString("type")
                    if (type.isBlank() || type.length > 128) return@mapNotNull null
                    ResourceProvider(type, provider.jsonString("displayName").ifBlank { type }.take(256))
                }.take(64)
            checkOrigin(origin)
            providers
        }

    /** Exposes only resource descriptors. Picker OAuth tokens are deliberately
     * not passed to the app UI, browser or a separate credential store. */
    private suspend fun legacyResources(origin: ResourceOrigin, provider: ResourceProvider): Result<List<AgyCloudResourceV2>> =
        withAgyHubJsonAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val advertised = client.unary(
                method = "ListResourceProviders",
                body = JSONObject().put("backend", BACKEND),
                requireBody = true,
            ).optJSONArray("providers").jsonObjects().count { it.jsonString("type") == provider.type }
            check(advertised == 1) { "资源提供方已变化" }
            val rawResources = client.unary(
                method = "ListAvailableResources",
                body = JSONObject().put("backend", BACKEND).put("type", provider.type),
                requireBody = true,
            ).optJSONArray("resources").jsonObjects()
            checkOrigin(origin)
            // Use the native resource type, which may be more specific than
            // provider type. Preserve complete descriptors for attachment.
            val valid = rawResources.map { it.toCloudResource() }
                .filter { it.type.isNotBlank() && it.resourceId.isNotBlank() }
            check(valid.size == rawResources.size && valid.size <= 2000 &&
                valid.map(::resourceKey).distinct().size == valid.size) { "资源清单不完整或身份不明确" }
            valid.sortedBy { it.displayName.lowercase() }
        }

    /** Rust edits the reviewed native resources without replacing third-party or local folders. */
    suspend fun setRemoteResources(projectId: String, baseline: List<AgyCloudResourceV2>,
        selected: List<AgyCloudResourceV2>, origin: ResourceOrigin): Result<Unit> {
        val owner = origin.cloudOwner ?: return Result.failure(IllegalStateException("云端账户未确认，请刷新。"))
        return submitProject(AgyCloudMutationV2(owner, "resources", projectId,
            baseline = baseline, selected = selected), origin).map { Unit }
    }

    // ------------------------------------------------------------------------------------------------ GitHub and plugins

    private fun connectionStateName(connection: JSONObject): String {
        val raw = connection.opt("state") ?: return STATE_UNSPECIFIED
        if (raw === JSONObject.NULL) return STATE_UNSPECIFIED
        return when (raw) {
            is Number -> CONNECTION_STATES_BY_NUMBER[raw.toInt()] ?: STATE_UNSPECIFIED
            is String -> raw.trim().let { text ->
                if (text.isEmpty()) STATE_UNSPECIFIED
                else text.toIntOrNull()?.let { CONNECTION_STATES_BY_NUMBER[it] } ?: text
            }
            else -> STATE_UNSPECIFIED
        }
    }

    private fun isConnectedState(state: String): Boolean =
        state == STATE_CONNECTED || state == "CONNECTED" || state == "STATE_CONNECTED"

    private fun isExpiredState(state: String): Boolean =
        state == STATE_EXPIRED || state.endsWith("_EXPIRED")

    private fun isConnected(value: JSONObject): Boolean = isConnectedState(connectionStateName(value))

    private fun nativeConnections(plugin: JSONObject): List<CloudConnection> {
        val rows = plugin.optJSONArray("connections").jsonObjects()
        return rows.groupBy { it.jsonString("connectionId") }.values.mapNotNull { matches ->
            val connection = matches.singleOrNull() ?: return@mapNotNull null
            val connectionId = connection.jsonString("connectionId")
            val account = connection.jsonString("account")
            val state = connectionStateName(connection)
            val active = isConnectedState(state)
            CloudConnection(
                id = connectionId,
                account = account,
                state = state,
                connected = active,
                expired = isExpiredState(state),
                canDisconnect = active && connectionId.isNotBlank() && account.isNotBlank() &&
                    rows.count { it.jsonString("account") == account } == 1,
            )
        }
    }

    suspend fun plugins(): Result<List<CloudPlugin>> {
        if (legacyRemote()) return legacyPlugins()
        val origin = resourceOrigin()
        return cloudExtension(origin, "plugins").mapCatching { (owner, data) ->
            val reviewed = origin.copy(cloudOwner = owner)
            JSONArray(data.toString()).jsonObjects().map { plugin ->
                CloudPlugin(plugin.getString("id"), plugin.getString("name"), plugin.jsonString("description"),
                    plugin.jsonString("logoUrl"), plugin.getBoolean("connected"), plugin.getBoolean("expired"),
                    plugin.jsonString("account"), plugin.getJSONArray("connections").jsonObjects().map { item ->
                        CloudConnection(item.getString("id"), item.getString("account"), item.getString("state"),
                            item.getBoolean("connected"), item.getBoolean("expired"), item.getBoolean("canDisconnect"))
                    }, reviewed)
            }
        }
    }

    private suspend fun legacyPlugins(): Result<List<CloudPlugin>> {
        val origin = resourceOrigin()
        return withAgyHubJsonAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val response = client.unary(
                method = "ListRemotePlugins",
                body = JSONObject().put("backend", BACKEND),
                requireBody = true,
            )
            checkOrigin(origin)
            response.optJSONArray("plugins").jsonObjects()
                .groupBy { it.jsonString("pluginId") }.values.mapNotNull { group ->
                    val p = group.singleOrNull() ?: return@mapNotNull null
                    val pluginId = p.jsonString("pluginId")
                    if (pluginId.isBlank()) return@mapNotNull null
                    val connections = p.optJSONArray("connections").jsonObjects()
                    val live = connections.firstOrNull(::isConnected)
                    CloudPlugin(
                        id = pluginId,
                        name = p.jsonString("displayName").ifBlank { pluginId },
                        description = p.jsonString("description"),
                        logoUrl = p.jsonString("logoUri"),
                        connected = live != null,
                        expired = live == null && connections.any { isExpiredState(connectionStateName(it)) },
                        account = live?.jsonString("account").orEmpty(),
                        connections = nativeConnections(p),
                        origin = origin,
                    )
                }
        }
    }

    private fun httpsUrl(value: String): android.net.Uri? {
        val url = runCatching { android.net.Uri.parse(value) }.getOrNull() ?: return null
        return url.takeIf { value.length in 1..8192 && it.scheme == "https" &&
            !it.host.isNullOrBlank() && it.userInfo == null && (it.port == -1 || it.port == 443) }
    }

    /** The official Google account chooser is only used for Google's own
     * Antigravity page. A provider's native HTTPS authorization URL is opened
     * unchanged, without attaching our signed-in Google email. */
    suspend fun connectUrl(pluginId: String, origin: ResourceOrigin = resourceOrigin()): Result<String> =
        if (legacyRemote()) legacyConnectUrl(pluginId, origin)
        else cloudExtension(origin, "authorize") { put("pluginId", pluginId) }
            .mapCatching { (_, data) -> (data as kotlinx.serialization.json.JsonPrimitive).content }

    private suspend fun legacyConnectUrl(pluginId: String, origin: ResourceOrigin): Result<String> =
        withAgyHubJsonAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val p = client.unary(
                method = "ListRemotePlugins",
                body = JSONObject().put("backend", BACKEND),
                requireBody = true,
            ).optJSONArray("plugins").jsonObjects()
                .singleOrNull { it.jsonString("pluginId") == pluginId } ?: error("云端插件身份不明确")
            val page = httpsUrl(p.jsonString("connectUri"))?.takeIf { it.host == "antigravity.google.com" }
            val destination = if (page != null) {
                val email = client.unary("GetUserStatus", JSONObject().put("metadata", JSONObject()))
                    .optJSONObject("userStatus")?.jsonString("email")
                    ?.takeIf { it.isNotBlank() && it != "null" }
                if (email == null) page.toString() else android.net.Uri.parse("https://accounts.google.com/AccountChooser")
                    .buildUpon().appendQueryParameter("Email", email)
                    .appendQueryParameter("continue", page.toString()).build().toString()
            } else httpsUrl(p.jsonString("authorizeUri"))?.toString()
                ?: error("未返回可确认的原生授权链接，请使用官方云端页面")
            checkOrigin(origin)
            destination
        }

    /** Disconnect one native account, not the first connection or the entire
     * plugin. The RPC accepts account rather than connection ID, so require
     * exact uniqueness and re-read the native list before and after mutation. */
    suspend fun disconnectPlugin(plugin: CloudPlugin, connection: CloudConnection): Result<Unit> {
        if (legacyRemote()) return legacyDisconnect(plugin, connection)
        val origin = plugin.origin ?: return Result.failure(IllegalStateException("插件连接来源已失效"))
        if (connection !in plugin.connections) return Result.failure(IllegalStateException("插件连接来源已变化"))
        return cloudExtension(origin, "disconnect") {
            put("pluginId", plugin.id); put("account", connection.account); put("connectionId", connection.id)
        }.mapCatching { (_, data) -> check(data.toString() == "true") { "原生断开结果未确认" } }
    }

    private suspend fun legacyDisconnect(plugin: CloudPlugin, connection: CloudConnection): Result<Unit> {
        val origin = plugin.origin ?: return Result.failure(IllegalStateException("插件连接来源已失效"))
        return withAgyHubJsonAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            check(connection in plugin.connections && connection.canDisconnect)
            val request = JSONObject().put("backend", BACKEND)
            val before = client.unary("ListRemotePlugins", request, requireBody = true)
                .optJSONArray("plugins").jsonObjects()
                .singleOrNull { it.jsonString("pluginId") == plugin.id } ?: error("插件身份已变化")
            val matches = before.optJSONArray("connections").jsonObjects()
                .filter { it.jsonString("account") == connection.account }
            check(matches.size == 1 && matches.single().jsonString("connectionId") == connection.id && isConnected(matches.single())) {
                "原生账户连接已变化"
            }
            checkOrigin(origin)
            client.unary(
                method = "DisconnectRemotePlugin",
                body = JSONObject()
                    .put("backend", BACKEND)
                    .put("pluginId", plugin.id)
                    .put("account", connection.account),
            )
            checkOrigin(origin)
            val after = client.unary("ListRemotePlugins", request, requireBody = true)
                .optJSONArray("plugins").jsonObjects()
            check(after.count { it.jsonString("pluginId") == plugin.id } <= 1)
            check(after.singleOrNull { it.jsonString("pluginId") == plugin.id }
                ?.optJSONArray("connections").jsonObjects()
                .none { it.jsonString("account") == connection.account && isConnected(it) }) { "断开尚未获原生确认" }
            checkOrigin(origin)
        }
    }

    // ------------------------------------------------------------------------------------------------ preview

    /** One HTTP request to [port] inside the chat's cloud VM (for the web preview). */
    suspend fun fetchPort(
        conversationId: String,
        port: Int,
        path: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        origin: RustBridgeControlStore.AgySessionScope = RustBridgeControlStore.captureAgySessionScope(),
    ): Result<SandboxPortResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val headersArray = JSONArray()
            headers.forEach { (k, v) ->
                headersArray.put(JSONObject().put("name", k).put("value", v))
            }
            val request = JSONObject()
                .put("conversationId", conversationId)
                .put("port", port)
                .put("method", method)
                .put("path", path.ifBlank { "/" })
                .put("headers", headersArray)
            if (body != null && body.isNotEmpty()) {
                request.put("body", Base64.getEncoder().encodeToString(body))
            }
            val params = com.agclio.data.session.SessionRuntimeJson.parseToJsonElement(request.toString()).jsonObject
            val receipt = RustBridgeControlStore.agySessionAction(origin, conversationId, "FetchSandboxPort", params).getOrThrow()
            val response = JSONObject(receipt.toString())
            val encodedBody = response.jsonString("body")
            SandboxPortResponse(
                statusCode = if (response.isNull("statusCode")) 0 else response.optInt("statusCode", 0),
                headers = response.optJSONArray("headers").jsonObjects().map { h ->
                    SandboxPortHeader(name = h.jsonString("name"), value = h.jsonString("value"))
                },
                body = if (encodedBody.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(encodedBody),
                truncated = response.jsonBool("truncated"),
            )
        }.onSuccess {
            markEnvironmentActive(conversationId)
        }.recoverCatching { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            val raw = rpcMessage(err)
            val friendly = friendlyError(raw)
            if (isPausedEnvironmentError(raw)) {
                markEnvironmentPaused(conversationId, friendly)
            }
            throw Exception(friendly, err)
        }
    }

    // ------------------------------------------------------------------------------------------------ errors

    private val NON_RETRYABLE_PRECONDITION_MARKERS = listOf(
        "enterprise",
        "pay-as-you-go",
        "paygo",
        "application default credentials",
        "agy_adc_auth",
        "adc",
        "workforce identity",
        "wif",
        "gemini_api_key",
        "api key",
        "api_key",
        "unsupported license",
        "unsupported auth",
        "unsupported sign-in",
        "sign-in mode",
        "auth mode",
        "organization policy",
        "disabled by admin",
        "administrator",
        "admin policy",
        "admin control",
        "not eligible",
        "ineligible",
        "license required",
        "consumer account",
        "personal account",
        "permission_denied",
        "unimplemented",
        "unauthenticated",
    )

    private val PAUSED_ENVIRONMENT_CODES = listOf(
        "ENVIRONMENT_PAUSED",
        "REMOTE_AGENT_ENVIRONMENT_PAUSED",
        "SANDBOX_PAUSED",
        "VM_PAUSED",
        "ENVIRONMENT_STOPPED",
        "ENV_PAUSED",
    )

    private fun rpcMessage(error: Throwable?): String? =
        generateSequence(error) { it.cause }.take(8).mapNotNull { it.message }.joinToString(": ").ifBlank { null }

    /** Google's limits and refusals in plain words (the hub passes their reason codes through). */
    fun friendlyError(raw: String?): String {
        val m = raw.orEmpty()
        return when {
            isPausedEnvironmentError(m) -> "云端环境已暂停，点击“恢复环境”即可继续。"
            m.contains("organization policy", true) || m.contains("disabled by admin", true) ||
                m.contains("administrator", true) || m.contains("admin policy", true) || m.contains("admin control", true) ->
                "云智能体已被组织管理员策略禁用。"
            isNonRetryablePrecondition(m) && !m.contains("PERMISSION_DENIED", true) && !m.contains("unimplemented", true) ->
                "当前登录方式或授权（企业版 / 按量付费 / ADC / WIF / GEMINI_API_KEY）不支持云智能体，请改用开通 Google AI Pro 或 Ultra 的个人 Google 账号。"
            isWarmingUp(m) && m.contains("not enabled", true) ->
                "Antigravity 服务器启动后，云智能体大约要一分钟才能用，稍等一下再试。"
            m.contains("REMOTE_AGENT_AT_CAPACITY") -> "云智能体现在很忙，过几分钟再试。"
            m.contains("REMOTE_AGENT_ENVIRONMENT_TIME_EXHAUSTED") -> "今天的云端机器时长用完了，明天会重置。"
            m.contains("REMOTE_AGENT_ENVIRONMENT_LIMIT") -> "同时运行的云端环境太多了，等一个跑完再试。"
            m.contains("REMOTE_AGENT_ACTIVE_CONVERSATION_LIMIT") -> "今天的云聊天次数用完了，明天会重置。"
            m.contains("REMOTE_AGENT_CONVERSATION_LIMIT") -> "云聊天数量到上限了，删掉旧的才能开新的。"
            m.contains("PERMISSION_DENIED", true) && m.contains("terminal", true) -> "云端机器上没有给应用用的终端，让智能体去执行这条命令。"
            m.contains("PERMISSION_DENIED", true) || m.contains("not eligible", true) ->
                "云智能体需要个人 Google 账号开通 Google AI Pro 或 Ultra（还需要 agy 1.5 或更新版本）。"
            m.contains("unimplemented", true) -> "这个 agy 还不支持云智能体。请到 设置 → Antigravity → 账号与 CLI 里更新。"
            m.isBlank() -> "云智能体出了问题。"
            else -> m.substringAfterLast("): ").ifBlank { m }.take(300)
        }
    }
}
