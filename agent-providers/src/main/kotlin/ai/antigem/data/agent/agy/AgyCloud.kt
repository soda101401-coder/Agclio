package ai.antigem.data.agent.agy

import android.content.Context
import android.content.SharedPreferences
import ai.antigem.data.remote.services.withAgyHubAccount
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.RemoteServerManager
import exa.language_server_pb.AuthMode
import exa.language_server_pb.AuthResult
import exa.language_server_pb.BackendType
import exa.language_server_pb.CreateProjectRequest
import exa.language_server_pb.DeleteProjectRequest
import exa.language_server_pb.DisconnectRemotePluginRequest
import exa.language_server_pb.FetchSandboxPortRequest
import exa.language_server_pb.FetchSandboxPortResponse
import exa.language_server_pb.GetAuthStatusRequest
import exa.language_server_pb.ListAvailableResourcesRequest
import exa.language_server_pb.ListProjectsRequest
import exa.language_server_pb.ListRemotePluginsRequest
import exa.language_server_pb.ListResourceProvidersRequest
import exa.language_server_pb.Project
import exa.language_server_pb.ReadProjectRequest
import exa.language_server_pb.RemoteAgentProxyPluginconnection_State
import exa.language_server_pb.RemoteResource
import exa.language_server_pb.Resource
import exa.language_server_pb.Resources
import exa.language_server_pb.SandboxHttpHeader
import exa.language_server_pb.UpdateProjectRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * Antigravity cloud agents (what Antigravity calls Remote Agents): chats that run in a Google-managed VM with the
 * project's GitHub repos cloned in, and keep working when the phone is off. Everything goes through the agy hub, the
 * same way the Antigravity app does it (requests marked with the remote backend); the app never calls Google itself.
 *
 * Needs Google AI Pro or Ultra on a personal account. The hub refuses the VM terminal for these chats, so commands
 * are run by asking the agent; a port the agent serves can be fetched for a preview ([fetchPort]).
 */
object AgyCloud {
    private val BACKEND = BackendType.BACKEND_TYPE_REMOTE_AICODE
    private const val WARM_UP_ENVIRONMENT_PATH = "/exa.language_server_pb.LanguageServerService/WarmUpEnvironment"
    private val GRPC_MEDIA_TYPE = "application/grpc".toMediaType()
    const val WEB_URL = "https://antigravity.google.com/remote"

    enum class CloudEnvironmentState { UNKNOWN, ACTIVE, PAUSED, RESUMING }

    data class CloudProject(val id: String, val name: String, val repos: List<RemoteResource>, val raw: Project)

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

    /** GitHub is not connected to the account's cloud agents yet (the repo list needs it). */
    class GitHubNotConnected : Exception("GitHub 还没连接到你的 Antigravity 云智能体。")

    /** Current Antigravity sign-in mode or license does not support cloud agents (fail fast, no retry). */
    class UnsupportedCloudAccountException(message: String) : Exception(message)

    private var sp: SharedPreferences? = null

    private val _projects = MutableStateFlow<List<CloudProject>>(emptyList())
    val projects: StateFlow<List<CloudProject>> = _projects.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** Why cloud projects could not be loaded (not signed in, not eligible, hub offline), or null. */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Per-conversation cloud VM lifecycle state (used to show paused notices and resume progress). */
    private val _environmentStates = MutableStateFlow<Map<String, CloudEnvironmentState>>(emptyMap())
    val environmentStates: StateFlow<Map<String, CloudEnvironmentState>> = _environmentStates.asStateFlow()

    /** Last actionable error when checking or resuming a conversation's cloud VM. */
    private val _environmentErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val environmentErrors: StateFlow<Map<String, String>> = _environmentErrors.asStateFlow()

    /** The cloud project new Antigravity chats start in; null = they run on the hub's machine (as before). */
    private val _selectedProjectId = MutableStateFlow<String?>(null)
    val selectedProjectId: StateFlow<String?> = _selectedProjectId.asStateFlow()

    /**
     * Settings → Antigravity → Cloud agents. Off (the default): the app never asks the hub for cloud projects or
     * cloud chats, and new chats run on the hub's machine.
     */
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Called when cloud agents are switched on or off: the chat list adds or drops its cloud part. */
    @Volatile var onEnabledChanged: ((Boolean) -> Unit)? = null

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("agy_cloud", Context.MODE_PRIVATE)
        sp = p
        _enabled.value = p.getBoolean("enabled", false)
        // a cloud project picked earlier counts only while cloud agents are on
        _selectedProjectId.value = if (_enabled.value) p.getString("selected_project", null) else null
    }

    fun setEnabled(on: Boolean) {
        if (_enabled.value == on) return
        _enabled.value = on
        sp?.edit()?.putBoolean("enabled", on)?.apply()
        if (!on) {
            // new chats run on the hub's machine again; nothing cloud is shown
            select(null)
            _projects.value = emptyList()
            _error.value = null
            _environmentStates.value = emptyMap()
            _environmentErrors.value = emptyMap()
        }
        onEnabledChanged?.invoke(on)
    }

    fun select(projectId: String?) {
        _selectedProjectId.value = projectId
        sp?.edit()?.apply { if (projectId == null) remove("selected_project") else putString("selected_project", projectId) }?.apply()
    }

    fun projectName(id: String?): String? = id?.let { pid -> _projects.value.firstOrNull { it.id == pid }?.name }

    // ------------------------------------------------------------------------------------------------ auth & warm-up guards

    /**
     * Evaluates the Hub's native [AuthResult] to fail fast on sign-in modes or licenses that cannot run cloud agents
     * (enterprise/classic, pay-as-you-go, ADC/WIF, GEMINI_API_KEY, unauthenticated, or ineligible accounts).
     */
    fun unsupportedAuthReason(auth: AuthResult?): String? {
        if (auth == null) return null
        if (!auth.has_valid_auth) {
            return "当前账号尚未完成 Antigravity 登录，无法使用云智能体。"
        }
        if (auth.wif_provider.isNotBlank()) {
            return "当前账号使用 Workforce Identity Federation (WIF) 登录，不支持云智能体。请改用开通 Google AI Pro 或 Ultra 的个人 Google 账号。"
        }
        when (auth.auth_mode) {
            AuthMode.AUTH_MODE_GEMINI_API_KEY ->
                return "当前使用 GEMINI_API_KEY 登录，不支持云智能体。请改用开通 Google AI Pro 或 Ultra 的个人 Google 账号。"
            AuthMode.AUTH_MODE_BUSINESS_AGENT_PLATFORM_PAYGO ->
                return "当前使用 Google Cloud 按量付费（Pay-as-you-go）模式，不支持云智能体。请改用开通 Google AI Pro 或 Ultra 的个人 Google 账号。"
            AuthMode.AUTH_MODE_BUSINESS_LICENSED_ENTERPRISE,
            AuthMode.AUTH_MODE_ENTERPRISE_GATEWAY ->
                return "当前为企业版授权（Gemini Enterprise / Enterprise Gateway），不支持云智能体。请改用开通 Google AI Pro 或 Ultra 的个人 Google 账号。"
            AuthMode.AUTH_MODE_PERSONAL_CONSUMER,
            AuthMode.AUTH_MODE_UNSPECIFIED -> Unit
        }
        if (auth.ineligible != null || auth.license_required != null || auth.tos_violation != null || auth.project_required != null) {
            val detail = auth.ui_message.trim()
            return if (detail.isNotEmpty()) detail
            else "当前账号暂不符合云智能体使用条件，需要开通 Google AI Pro 或 Ultra 的个人 Google 账号。"
        }
        return null
    }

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
        return m.contains("FAILED_PRECONDITION", true) || m.contains("not enabled", true) || m.contains("Precondition", true)
    }

    // ------------------------------------------------------------------------------------------------ projects

    /** Called when the cloud project list loaded: the chat list may (re)start its cloud part. */
    @Volatile var onAvailable: (() -> Unit)? = null

    suspend fun refreshProjects(): Result<List<CloudProject>> = withContext(Dispatchers.IO) {
        if (!_enabled.value) return@withContext Result.success(emptyList())
        val origin = resourceOrigin()
        _loading.value = true
        try {
            // Pre-flight license / auth-mode check so enterprise, pay-as-you-go, ADC/WIF, and GEMINI_API_KEY
            // sessions fail fast with an actionable error instead of retrying 30 times (90 s).
            val authCheck = withAgyHubAccount(origin.endpoint) { client ->
                checkOrigin(origin)
                client.GetAuthStatus().execute(GetAuthStatusRequest()).auth_result
            }
            if (!_enabled.value) return@withContext Result.success(emptyList())
            if (resourceOrigin() != origin)
                return@withContext Result.failure(IllegalStateException("云端账户或 Hub 已变化，请重新打开项目。"))
            authCheck.getOrNull()?.let { auth ->
                unsupportedAuthReason(auth)?.let { reason ->
                    _projects.value = emptyList()
                    _error.value = reason
                    return@withContext Result.failure(UnsupportedCloudAccountException(reason))
                }
            }

            // Retry only the original account's read-only feature-flag probe.
            // A failed or changed binding or non-retryable precondition is not a warm-up response.
            var tries = 0
            suspend fun load() = withAgyHubAccount(origin.endpoint) { client ->
                checkOrigin(origin)
                val ids = client.ListProjects().execute(ListProjectsRequest(backend = BACKEND)).project_ids
                val list = coroutineScope {
                    ids.map { id -> async {
                        checkOrigin(origin)
                        val p = client.ReadProject().execute(ReadProjectRequest(id = id)).project
                        p?.let { CloudProject(it.id.ifBlank { id }, it.name.ifBlank { "云端项目" }, repos(it), it) }
                    } }.awaitAll().filterNotNull()
                }.sortedByDescending { it.raw.updated_at?.seconds ?: 0L }
                checkOrigin(origin)
                list
            }
            var res = load()
            while (res.isFailure && isWarmingUp(rpcMessage(res.exceptionOrNull())) &&
                tries < 30 && _enabled.value && resourceOrigin() == origin) {
                kotlinx.coroutines.delay(3_000L)
                if (!_enabled.value || resourceOrigin() != origin) break
                tries++
                res = load()
            }
            if (!_enabled.value) return@withContext Result.success(emptyList())
            if (resourceOrigin() != origin)
                return@withContext Result.failure(IllegalStateException("云端账户或 Hub 已变化，请重新打开项目。"))
            val list = res.getOrElse { e ->
                val raw = rpcMessage(e)
                _error.value = friendlyError(raw)
                return@withContext if (isNonRetryablePrecondition(raw)) {
                    Result.failure(UnsupportedCloudAccountException(friendlyError(raw)))
                } else {
                    Result.failure(e)
                }
            }
            _projects.value = list
            val wasFailing = _error.value != null
            _error.value = null
            if (wasFailing || list.isNotEmpty()) onAvailable?.invoke()
            // a project deleted elsewhere is no longer where new chats start
            if (_selectedProjectId.value != null && list.none { it.id == _selectedProjectId.value }) select(null)
            Result.success(list)
        } finally {
            _loading.value = false
        }
    }

    private fun repos(p: Project): List<RemoteResource> =
        p.project_resources?.resources.orEmpty().mapNotNull { it.remote_resource }

    /**
     * Creates a cloud project with [repos]; returns its id. The id is made here: the hub refuses a project without one
     * ("project id "" is not a canonical lowercase UUID").
     */
    suspend fun createProject(name: String, repos: List<RemoteResource>,
        origin: ResourceOrigin = resourceOrigin()): Result<String> = withContext(Dispatchers.IO) {
        val project = Project(
            id = java.util.UUID.randomUUID().toString().lowercase(),
            name = name.trim().ifBlank { "云端项目" },
            backend_type = BACKEND,
            project_resources = Resources(resources = repos.map { Resource(remote_resource = it) })
        )
        val created = withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            require(repos.all { it.type.isNotBlank() && it.resource_id.isNotBlank() } &&
                repos.map(::resourceKey).distinct().size == repos.size)
            client.CreateProject().execute(CreateProjectRequest(project = project, backend = BACKEND))
            checkOrigin(origin)
            val actual = checkNotNull(client.ReadProject().execute(ReadProjectRequest(id = project.id)).project)
            check(actual.id == project.id && actual.backend_type == BACKEND)
            val keys = actual.project_resources?.resources.orEmpty().mapNotNull { it.remote_resource }.map(::resourceKey).toSet()
            check(repos.all { resourceKey(it) in keys }) { "项目资源尚未获原生确认" }
            project.id
        }
        if (created.isSuccess && resourceOrigin() == origin) refreshProjects()
        created
    }

    suspend fun rename(projectId: String, name: String): Result<Unit> = updateProject(projectId, rename = true) { it.copy(name = name.trim()) }

    private suspend fun updateProject(projectId: String, rename: Boolean = false, change: (Project) -> Project): Result<Unit> = withContext(Dispatchers.IO) {
        val origin = resourceOrigin()
        withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val current = checkNotNull(client.ReadProject().execute(ReadProjectRequest(id = projectId)).project) { "找不到这个项目。" }
            check(current.id == projectId && current.backend_type == BACKEND)
            checkOrigin(origin)
            client.UpdateProject().execute(UpdateProjectRequest(project = change(current), rename = rename))
            checkOrigin(origin)
        }.getOrElse { return@withContext Result.failure(Exception(friendlyError(rpcMessage(it)), it)) }
        if (!_enabled.value || resourceOrigin() != origin)
            return@withContext Result.failure(IllegalStateException("云端账户或 Hub 已变化。"))
        refreshProjects()
        Result.success(Unit)
    }

    /** Deletes the project with its cloud chats (in Google's cloud). */
    suspend fun deleteProject(projectId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val origin = resourceOrigin()
        withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val project = checkNotNull(client.ReadProject().execute(ReadProjectRequest(id = projectId)).project)
            check(project.id == projectId && project.backend_type == BACKEND)
            checkOrigin(origin)
            client.DeleteProject().execute(DeleteProjectRequest(id = projectId))
            checkOrigin(origin)
        }.getOrElse { return@withContext Result.failure(Exception(friendlyError(rpcMessage(it)), it)) }
        if (!_enabled.value || resourceOrigin() != origin)
            return@withContext Result.failure(IllegalStateException("云端账户或 Hub 已变化。"))
        if (_selectedProjectId.value == projectId) select(null)
        refreshProjects()
        Result.success(Unit)
    }

    // ------------------------------------------------------------------------------------------------ paused environment & resume

    fun environmentState(conversationId: String): CloudEnvironmentState =
        _environmentStates.value[conversationId] ?: CloudEnvironmentState.UNKNOWN

    fun isEnvironmentPaused(conversationId: String): Boolean =
        environmentState(conversationId) == CloudEnvironmentState.PAUSED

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

    fun clearEnvironmentState(conversationId: String) {
        if (conversationId.isBlank()) return
        _environmentStates.update { it - conversationId }
        _environmentErrors.update { it - conversationId }
    }

    /**
     * Resumes a paused cloud conversation environment via the verified Hub gRPC RPC
     * `exa.language_server_pb.LanguageServerService/WarmUpEnvironment` (`WarmUpEnvironmentRequest { cascade_id = 1 }`).
     *
     * Uses the bound Hub H2/gRPC transport directly until `WarmUpEnvironment` is added to the filtered
     * `protocol-agy-proto/src/main/proto/LanguageServerService.proto` Wire schema.
     */
    suspend fun resumeEnvironment(conversationId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val id = conversationId.trim()
        if (id.isEmpty()) return@withContext Result.failure(IllegalArgumentException("缺少云端会话 ID。"))
        if (!_enabled.value) return@withContext Result.failure(IllegalStateException("云智能体未开启。"))
        val origin = resourceOrigin()
        _environmentStates.update { it + (id to CloudEnvironmentState.RESUMING) }
        _environmentErrors.update { it - id }
        val result = runCatching {
            checkOrigin(origin)
            val rustOwned = LocalServerManager.ownsAgyHub()
            val remoteOwned = RemoteServerManager.usesManagedRustAgy()
            val rust = if (rustOwned) {
                LocalServerManager.agyHubRpcBindingForCascade(id)
                    ?: LocalServerManager.currentAgyHubRpcBinding()
                    ?: error("Rust Hub RPC 未确认")
            } else null
            val hubBase = (rust?.let { "http://127.0.0.1:${it.port}" } ?: origin.endpoint)
                .let { if (it.contains("://")) it else "http://$it" }
                .trimEnd('/')
                .toHttpUrl()
            require(hubBase.username.isEmpty() && hubBase.password.isEmpty() && hubBase.query == null && hubBase.fragment == null)
            val token = rust?.csrf
                ?: AgyBridgeService.instance.fetchServerStatus(origin.bridge)?.csrfToken?.takeIf { it.isNotBlank() }
                ?: error("无法确认当前 Hub 的认证状态。")
            val framedHeader = rust?.framedHeader?.takeIf { it.isNotBlank() } ?: AuthPreferences.currentFramedHeader
            val edge = AuthPreferences.edgeHeader()
            checkOrigin(origin)

            val clientBuilder = SharedHttpClient.root.newBuilder()
                .protocols(if (hubBase.isHttps) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) else listOf(Protocol.H2_PRIOR_KNOWLEDGE))
                .connectTimeout(15, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
            if (rustOwned || remoteOwned) clientBuilder.proxy(Proxy.NO_PROXY)

            val requestBuilder = Request.Builder()
                .url(hubBase.toString().trimEnd('/') + WARM_UP_ENVIRONMENT_PATH)
                .header("User-Agent", "antiGem-Android-Native")
                .header("X-Grpc-Web", "1")
                .header("TE", "trailers")
                .header(framedHeader, token)
                .post(encodeWarmUpEnvironmentGrpcFrame(id).toRequestBody(GRPC_MEDIA_TYPE))
            edge?.let { (name, value) -> requestBuilder.header(name, value) }

            clientBuilder.build().newCall(requestBuilder.build()).execute().use { response ->
                response.body?.bytes()
                val trailers = runCatching { response.trailers() }.getOrNull()
                val grpcStatus = response.header("grpc-status") ?: trailers?.get("grpc-status")
                val grpcMessage = (response.header("grpc-message") ?: trailers?.get("grpc-message"))
                    ?.let { raw -> runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw) }
                if (!response.isSuccessful) {
                    error(grpcMessage?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}")
                }
                if (grpcStatus != null && grpcStatus != "0") {
                    error(grpcMessage?.takeIf { it.isNotBlank() } ?: "gRPC status $grpcStatus")
                }
            }
            checkOrigin(origin)
        }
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

    /** Encodes a 5-byte gRPC frame containing `WarmUpEnvironmentRequest { string cascade_id = 1; }`. */
    private fun encodeWarmUpEnvironmentGrpcFrame(cascadeId: String): ByteArray {
        val utf8 = cascadeId.toByteArray(Charsets.UTF_8)
        val proto = ByteArrayOutputStream(utf8.size + 8)
        proto.write(0x0A) // field 1, wire type 2 (length-delimited)
        var len = utf8.size
        while (len > 0x7F) {
            proto.write((len and 0x7F) or 0x80)
            len = len ushr 7
        }
        proto.write(len)
        proto.write(utf8)
        val payload = proto.toByteArray()
        val frame = ByteArray(5 + payload.size)
        frame[0] = 0 // uncompressed gRPC frame
        frame[1] = ((payload.size ushr 24) and 0xFF).toByte()
        frame[2] = ((payload.size ushr 16) and 0xFF).toByte()
        frame[3] = ((payload.size ushr 8) and 0xFF).toByte()
        frame[4] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 5, payload.size)
        return frame
    }

    // ------------------------------------------------------------------------------------------------ remote resources

    data class ResourceProvider(val type: String, val name: String)
    data class ResourceKey(val type: String, val id: String)
    data class ResourceOrigin internal constructor(val endpoint: String, val bridge: String,
        val rust: Boolean, val host: String?, val generation: Long?, val account: Long, val execution: Long)
    fun resourceOrigin(): ResourceOrigin {
        val status = LocalServerManager.agyHubPreviewStatus.value
        return ResourceOrigin(AuthPreferences.currentHubUrl, AuthPreferences.currentBridgeHttpUrl,
            LocalServerManager.ownsAgyHub(), status.hostGeneration, status.generation,
            status.accountRevision, AgyAccounts.executionGeneration)
    }
    fun resourceKey(resource: RemoteResource) = ResourceKey(resource.type, resource.resource_id)
    private fun checkOrigin(origin: ResourceOrigin) {
        check(_enabled.value && resourceOrigin() == origin) { "云端账户或 Hub 已变化，请重新打开项目。" }
    }

    suspend fun resourceProviders(origin: ResourceOrigin): Result<List<ResourceProvider>> =
        withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val providers = client.ListResourceProviders().execute(ListResourceProvidersRequest(backend = BACKEND))
                .providers.groupBy { it.type }.values.mapNotNull { entries ->
                    val provider = entries.singleOrNull() ?: return@mapNotNull null
                    if (provider.type.isBlank() || provider.type.length > 128) return@mapNotNull null
                    ResourceProvider(provider.type, provider.display_name.ifBlank { provider.type }.take(256))
                }.take(64)
            checkOrigin(origin)
            providers
        }

    /** Exposes only resource descriptors. Picker OAuth tokens are deliberately
     * not passed to the app UI, browser or a separate credential store. */
    suspend fun resources(origin: ResourceOrigin, provider: ResourceProvider): Result<List<RemoteResource>> =
        withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val advertised = client.ListResourceProviders().execute(ListResourceProvidersRequest(backend = BACKEND))
                .providers.count { it.type == provider.type }
            check(advertised == 1) { "资源提供方已变化" }
            val response = client.ListAvailableResources().execute(
                ListAvailableResourcesRequest(backend = BACKEND, type = provider.type))
            checkOrigin(origin)
            // Use the native resource type, which may be more specific than
            // provider type. Preserve complete descriptors for attachment.
            val valid = response.resources.filter { it.type.isNotBlank() && it.resource_id.isNotBlank() }
            check(valid.size == response.resources.size && valid.size <= 2000 &&
                valid.map(::resourceKey).distinct().size == valid.size) { "资源清单不完整或身份不明确" }
            valid.sortedBy { it.display_name.lowercase() }
        }

    /** Update only the resources explicitly added/removed in this editor.
     * Preserve local folders, existing Resource wrappers and additions from
     * other clients. An edited/removed baseline resource is a conflict. */
    suspend fun setRemoteResources(projectId: String, baseline: List<RemoteResource>,
        selected: List<RemoteResource>, origin: ResourceOrigin): Result<Unit> {
        val result = withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            require(projectId.isNotBlank())
            val before = baseline.associateBy(::resourceKey)
            val desired = selected.associateBy(::resourceKey)
            check(before.size == baseline.size && desired.size == selected.size &&
                (baseline + selected).all { it.type.isNotBlank() && it.resource_id.isNotBlank() })
            val project = checkNotNull(client.ReadProject().execute(ReadProjectRequest(id = projectId)).project)
            check(project.id == projectId && project.backend_type == BACKEND)
            val resources = project.project_resources?.resources.orEmpty()
            val native = resources.mapNotNull { it.remote_resource }.groupBy(::resourceKey)
            check(native.values.all { it.size == 1 })
            val removals = before.keys - desired.keys
            val additions = desired.keys - before.keys
            // Do not remove a resource whose descriptor changed since the editor opened.
            check(removals.all { native[it]?.singleOrNull() == before[it] }) { "项目资源已变化，请刷新后重试。" }
            val retained = resources.filter { it.remote_resource?.let(::resourceKey) !in removals }
            val added = additions.filterNot { it in native }.map { Resource(remote_resource = desired.getValue(it)) }
            checkOrigin(origin)
            val updated = project.copy(project_resources = Resources(resources = retained + added))
            if (updated != project) client.UpdateProject().execute(UpdateProjectRequest(project = updated))
            checkOrigin(origin)
            val confirmed = checkNotNull(client.ReadProject().execute(ReadProjectRequest(id = projectId)).project)
            check(confirmed.id == projectId && confirmed.backend_type == BACKEND)
            val actual = confirmed.project_resources?.resources.orEmpty().mapNotNull { it.remote_resource }
                .map(::resourceKey).toSet()
            check(removals.none { it in actual } && additions.all { it in actual }) { "资源更新尚未获原生确认" }
            Unit
        }
        if (result.isSuccess && resourceOrigin() == origin) refreshProjects()
        return result
    }

    // ------------------------------------------------------------------------------------------------ GitHub and plugins

    private fun isConnected(value: exa.language_server_pb.PluginConnection) =
        value.state == RemoteAgentProxyPluginconnection_State.REMOTEAGENTPROXYPLUGINCONNECTION_STATE_CONNECTED

    private fun nativeConnections(plugin: exa.language_server_pb.PluginInfo): List<CloudConnection> {
        val rows = plugin.connections
        return rows.groupBy { it.connection_id }.values.mapNotNull { matches ->
            val connection = matches.singleOrNull() ?: return@mapNotNull null
            val account = connection.account
            val active = isConnected(connection)
            CloudConnection(connection.connection_id, account, connection.state.name, active,
                connection.state == RemoteAgentProxyPluginconnection_State.EXPIRED,
                active && connection.connection_id.isNotBlank() && account.isNotBlank() &&
                    rows.count { it.account == account } == 1)
        }
    }

    suspend fun plugins(): Result<List<CloudPlugin>> {
        val origin = resourceOrigin()
        return withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val response = client.ListRemotePlugins().execute(ListRemotePluginsRequest(backend = BACKEND))
            checkOrigin(origin)
            response.plugins.groupBy { it.plugin_id }.values.mapNotNull { group ->
                val p = group.singleOrNull() ?: return@mapNotNull null
                if (p.plugin_id.isBlank()) return@mapNotNull null
                val live = p.connections.firstOrNull(::isConnected)
                CloudPlugin(p.plugin_id, p.display_name.ifBlank { p.plugin_id }, p.description, p.logo_uri,
                    live != null,
                    live == null && p.connections.any { it.state == RemoteAgentProxyPluginconnection_State.EXPIRED },
                    live?.account.orEmpty(), nativeConnections(p), origin)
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
        withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            val p = client.ListRemotePlugins().execute(ListRemotePluginsRequest(backend = BACKEND))
                .plugins.singleOrNull { it.plugin_id == pluginId } ?: error("云端插件身份不明确")
            val page = httpsUrl(p.connect_uri)?.takeIf { it.host == "antigravity.google.com" }
            val destination = if (page != null) {
                val email = client.GetUserStatus().execute(
                    exa.language_server_pb.GetUserStatusRequest(metadata = exa.language_server_pb.Metadata()))
                    .user_status?.email?.takeIf { it.isNotBlank() && it != "null" }
                if (email == null) page.toString() else android.net.Uri.parse("https://accounts.google.com/AccountChooser")
                    .buildUpon().appendQueryParameter("Email", email)
                    .appendQueryParameter("continue", page.toString()).build().toString()
            } else httpsUrl(p.authorize_uri)?.toString()
                ?: error("未返回可确认的原生授权链接，请使用官方云端页面")
            checkOrigin(origin)
            destination
        }

    /** Disconnect one native account, not the first connection or the entire
     * plugin. The RPC accepts account rather than connection ID, so require
     * exact uniqueness and re-read the native list before and after mutation. */
    suspend fun disconnectPlugin(plugin: CloudPlugin, connection: CloudConnection): Result<Unit> {
        val origin = plugin.origin ?: return Result.failure(IllegalStateException("插件连接来源已失效"))
        return withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            check(connection in plugin.connections && connection.canDisconnect)
            val request = ListRemotePluginsRequest(backend = BACKEND)
            val before = client.ListRemotePlugins().execute(request).plugins
                .singleOrNull { it.plugin_id == plugin.id } ?: error("插件身份已变化")
            val matches = before.connections.filter { it.account == connection.account }
            check(matches.size == 1 && matches.single().connection_id == connection.id && isConnected(matches.single())) {
                "原生账户连接已变化"
            }
            checkOrigin(origin)
            client.DisconnectRemotePlugin().execute(DisconnectRemotePluginRequest(
                backend = BACKEND, plugin_id = plugin.id, account = connection.account))
            checkOrigin(origin)
            val after = client.ListRemotePlugins().execute(request).plugins
            check(after.count { it.plugin_id == plugin.id } <= 1)
            check(after.singleOrNull { it.plugin_id == plugin.id }?.connections.orEmpty()
                .none { it.account == connection.account && isConnected(it) }) { "断开尚未获原生确认" }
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
        body: ByteArray? = null
    ): Result<FetchSandboxPortResponse> = withContext(Dispatchers.IO) {
        val origin = resourceOrigin()
        withAgyHubAccount(origin.endpoint) { client ->
            checkOrigin(origin)
            client.FetchSandboxPort().execute(
            FetchSandboxPortRequest(
                conversation_id = conversationId,
                port = port,
                method = method,
                path = path.ifBlank { "/" },
                headers = headers.map { (k, v) -> SandboxHttpHeader(name = k, value_ = v) },
                body = body?.toByteString() ?: okio.ByteString.EMPTY
            )
            ).also { checkOrigin(origin) }
        }.onSuccess {
            markEnvironmentActive(conversationId)
        }.recoverCatching { err ->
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
