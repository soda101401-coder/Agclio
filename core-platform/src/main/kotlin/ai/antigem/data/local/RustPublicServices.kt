package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.buffer
import okio.sink
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Explicit compatibility routes for the app's shared local project tree.
 * A guest-private path is not an Android host path. Never forward it by accident.
 */
object RustPublicServices {
    object IdeRequest
    data class EditorRequest(val scope: String)
    object GitRequest
    data class GitConnection(val scope: String, val runtimeId: String? = null)
    fun gitConnectionScope(runtimeId: String? = null): String {
        val connection = editorConnectionScope()
        if (AuthPreferences.isRemoteEndpoint()) return connection
        val context = app ?: return "$connection:unavailable"
        val runtime = if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return "$connection:unavailable"
        val home = runCatching { persistenceHomeIdentity(context, runtime) }.getOrDefault("unavailable")
        return "$connection:${runtime.id}:$home:${LinuxEnvironmentManager.executorChanges.value}:${AgentPersistentStorage.activeProfile(context)}"
    }

    fun gitOwnsSharedProject(context: Context, path: String): Boolean {
        val root = LocalEnvironmentManager.getProjectsDir(context).absoluteFile.toPath()
        val canonical = File(context.filesDir.canonicalFile, "home/projects").toPath()
        val selected = File(RuntimeEnvironments.hostProjectPath(context, path.removePrefix("file://"))).toPath()
        return selected.isAbsolute && (selected.startsWith(root) || selected.startsWith(canonical))
    }

    private fun validateGitConnection(request: Request) {
        val scope = request.tag(GitConnection::class.java) ?: return
        if (scope.scope != gitConnectionScope(scope.runtimeId)) throw IOException("Git 所属连接或运行环境已切换，请刷新仓库。")
    }
    object ExplorerRequest
    data class MemoryRequest(val scope: String, val namespace: String = "default")
    data class ConversationRequest(val scope: String)
    data class CheckpointRequest(val scope: String)
    data class ModelCatalogRequest(val scope: String, val allowColdStart: Boolean = false)
    data class UsageLedgerRequest(val scope: String, val allowColdStart: Boolean = false)
    data class ConversationCatalogRequest(val scope: String, val allowColdStart: Boolean = false)
    data class ProtocolAdapterRequest(val scope: String, val allowColdStart: Boolean = false)
    data class TrajectoryRequest(val scope: String, val allowColdStart: Boolean = false)
    data class MemoryMcpEndpoint(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
    )
    data class TeamMcpEndpoint(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
    )
    object AttachmentRequest
    @Volatile internal var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }

    /** Local public files and Git belong to Rust, regardless of legacy assets.
     * Remote protocol compatibility is selected separately. */
    fun managesLocal(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && localServicesAvailable(context)

    // Persistence callers pass their own runtime rather than implicitly using
    // the currently selected environment. Host admission is shared.
    internal fun localServicesAvailable(context: Context, runtime: RuntimeEnvironment? = null): Boolean =
        LocalServerManager.rustHostAvailable(context) &&
            when (val target = runtime ?: RuntimeEnvironments.current(context)) {
                is RuntimeEnvironment.IndependentLinux -> target.isInstalled
                is RuntimeEnvironment.Termux -> target.isInstalled && RustProcessRuntime.packaged(context)
                else -> false
            }

    fun active(): Boolean = app?.let { managesLocal(it) } == true

    fun hasActiveCapability(capability: String): Boolean =
        app != null &&
            !AuthPreferences.isRemoteEndpoint() &&
            !LocalServerManager.rustHostPaused &&
            LocalServerManager.activeRustHost()?.capabilities?.contains(capability) == true

    /**
     * Resolves the real loopback HTTP endpoint and required auth/scope headers for external
     * local CLI processes (such as DSH and ACP) to reach the built-in `/api/mcp/memory` server.
     *
     * External CLI processes connect directly over TCP rather than through OkHttp's [route]
     * interceptor. When the Rust local bridge is active, it binds an ephemeral `--port 0` with
     * a per-launch framed auth header and requires `X-Agclio-Persistence-Environment` to target
     * the active runtime's HOME directory.
     */
    suspend fun localMemoryMcpEndpoint(
        context: Context,
        runtimeId: String? = null,
        readOnly: Boolean = false,
        namespace: String = "default",
    ): MemoryMcpEndpoint? = localMemoryMcpEndpointImpl(context, runtimeId, readOnly, namespace)

    /** Resolves the loopback `/api/mcp/team` endpoint and caller auth headers for local agents. */
    suspend fun localTeamMcpEndpoint(
        context: Context,
        callerSessionId: String,
        callerToken: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamMcpEndpoint? = localTeamMcpEndpointImpl(context, callerSessionId, callerToken, expectedHost)

    suspend fun registerTeamMcpToken(
        context: Context,
        sessionId: String,
        token: String,
        depth: Int,
        allowSpawn: Boolean,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean = registerTeamMcpTokenImpl(context, sessionId, token, depth, allowSpawn, expectedHost)

    suspend fun revokeTeamMcpToken(
        context: Context,
        sessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean = revokeTeamMcpTokenImpl(context, sessionId, expectedHost)

    suspend fun respondTeamMcpRequest(
        context: Context,
        requestId: String,
        ok: Boolean,
        text: String,
        structured: JSONObject? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean = respondTeamMcpRequestImpl(context, requestId, ok, text, structured, expectedHost)

    suspend fun listPendingTeamMcpRequests(
        context: Context,
        expectedHost: RustLocalBridge.Session? = null,
    ): List<JSONObject> = listPendingTeamMcpRequestsImpl(context, expectedHost)

    /** Queries the Rust Team Control Plane health summary (capability-gated on `team-control-v1`). */
    suspend fun teamControlHealth(
        context: Context,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlGetImpl(context, "/api/local/team/control/health", emptyMap(), expectedHost)

    /** Fetches an authoritative control-plane snapshot (optionally scoped to a `rootSessionId`). */
    suspend fun teamControlSnapshot(
        context: Context,
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlGetImpl(
        context,
        "/api/local/team/control/snapshot",
        rootSessionId?.takeIf { it.isNotBlank() }?.let { mapOf("root_id" to it) } ?: emptyMap(),
        expectedHost,
    )

    /** Replays control-plane events since `{epoch, sinceSeq}` or signals `resync_required`. */
    suspend fun teamControlEventsSince(
        context: Context,
        epoch: String? = null,
        sinceSeq: Long? = null,
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? {
        val params = buildMap<String, String> {
            epoch?.takeIf { it.isNotBlank() }?.let { put("epoch", it) }
            sinceSeq?.let { put("after_seq", it.toString()) }
            rootSessionId?.takeIf { it.isNotBlank() }?.let { put("root_id", it) }
        }
        return teamControlGetImpl(context, "/api/local/team/control/events", params, expectedHost)
    }

    suspend fun teamControlNodes(
        context: Context,
        body: JSONObject,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlPostImpl(context, "/api/local/team/control/nodes", body, expectedHost)

    suspend fun teamControlAdmission(context:Context,body:JSONObject,expectedHost:RustLocalBridge.Session?=null):JSONObject? = teamControlPostImpl(context,"/api/local/team/control/admission",body,expectedHost)

    suspend fun teamControlMailbox(
        context: Context,
        body: JSONObject,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlPostImpl(context, "/api/local/team/control/mailbox", body, expectedHost)

    suspend fun teamControlSubscriptions(
        context: Context,
        body: JSONObject,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlPostImpl(context, "/api/local/team/control/subscriptions", body, expectedHost)

    suspend fun teamControlTasks(
        context: Context,
        body: JSONObject,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlPostImpl(context, "/api/local/team/control/tasks", body, expectedHost)

    suspend fun teamControlCheckpoints(
        context: Context,
        body: JSONObject,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = teamControlPostImpl(context, "/api/local/team/control/checkpoints", body, expectedHost)

    /** Stable runtime-visible location for a new app-owned attachment. */
    fun chatUploadFolder(id: String, runtimeId: String? = null): String? {
        val context = app ?: return null
        if (AuthPreferences.isRemoteEndpoint()) return null
        require(id.matches(Regex("[0-9a-f]{16}")))
        val runtime = if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return null
        if (!localServicesAvailable(context, runtime)) return null
        val root = when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentManager.GUEST_PROJECTS
            is RuntimeEnvironment.Termux -> File(runtime.projectsPath).canonicalPath
            else -> return null
        }
        return root + "/.agclio/uploads/" + id
    }

    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private val reads = setOf("/api/health", "/api/projects", "/api/tree", "/api/file/read", "/api/fs/browse", "/api/search")
    private val writes = setOf("/api/projects/add", "/api/projects/remove", "/api/projects/create",
        "/api/file/save", "/api/file/patch", "/api/file/create", "/api/file/delete", "/api/file/rename", "/api/file/copy", "/api/fs/mkdir")

    internal fun projectPath(context: Context, input: String, allowRoot: Boolean): String =
        checkedProjectPath(context, File(RuntimeEnvironments.hostProjectPath(context, input)), allowRoot)

    internal fun checkedProjectPath(context: Context, file: File, allowRoot: Boolean): String {
        val root = File(context.filesDir.canonicalFile, "home/projects")
        if (root.canonicalFile != root) throw IOException("共享项目目录已被重定向。")
        if (!file.isAbsolute || file.toPath().normalize() != file.toPath()) {
            throw IOException("请选择共享项目目录内的绝对路径。")
        }
        // Accept the normal /data/data alias of the app directory, but do
        // not follow a project symlink for rename, delete or other writes.
        val configuredRoot = LocalEnvironmentManager.getProjectsDir(context).absoluteFile.toPath()
        val absolute = file.toPath()
        val relative = when {
            absolute.startsWith(configuredRoot) -> configuredRoot.relativize(absolute)
            absolute.startsWith(root.toPath()) -> root.toPath().relativize(absolute)
            else -> throw IOException("该路径不属于共享项目目录。")
        }
        val expected = root.toPath().resolve(relative).toFile()
        val canonical = expected.canonicalFile
        if (canonical != expected || !canonical.toPath().startsWith(root.toPath()) || (!allowRoot && canonical == root)) {
            throw IOException("该路径不属于共享项目目录，暂不支持通过 Rust 公共服务访问。")
        }
        return canonical.absolutePath
    }

    /** Classification only. Checkpoint writes still go through the host's path validation. */
    fun isSharedProjectRoot(path: String): Boolean {
        val context = app ?: return false
        return RuntimeEnvironments.hostProjectPath(context, path) ==
            LocalEnvironmentManager.getProjectsDir(context).absolutePath
    }

    /** Public history is scoped to the selected environment, not an Agent account.
     * Capture selection before opening an editor; never route a stale editor to a new store. */
    fun memoryScope(runtimeId: String? = null): String = memoryScopeImpl(runtimeId)

    /** Cross-environment app-owned shared memory scope, independent of active Linux distro or Termux. */
    fun sharedMemoryScope(): String = sharedMemoryScopeImpl()

    fun isPersistenceScopeCurrent(scope: String): Boolean = isPersistenceScopeCurrentImpl(scope)

    enum class ArchiveOperation(val restoring: Boolean) {
        BACKUP_PROJECTS(false), RESTORE_PROJECTS(true), BACKUP_CHATS(false), RESTORE_CHATS(true)
    }

    /** Native archive tools belong to the Android host, not the rendering dialog. */
    suspend fun executeArchiveOperation(context: Context, operation: ArchiveOperation, args: List<String>,
        onLine: suspend (String) -> Unit): LocalCommandResult =
        executeArchiveOperationImpl(context, operation, args, onLine)

    suspend fun restoreArchive(context: Context, kind: String, args: List<String>): LocalCommandResult =
        restoreArchiveImpl(context, kind, args)

    /** File ownership is a property of the path, not of a running CLI or the
     * selected execution environment. Managed editor files must retain their
     * file-service identity even when that service is temporarily unavailable. */
    fun isManagedFilePath(path: String): Boolean {
        if (path.startsWith("/@agclio-guest/")) return true
        val context = app ?: return false
        if (isAbsolutePrivateTermuxPath(context, path)) return true
        return runCatching {
            val candidate = File(path).toPath()
            val mapped = RuntimeEnvironments.hostProjectPath(context, path)
            val mappedPath = File(mapped).toPath()
            val projects = LocalEnvironmentManager.getProjectsDir(context).absoluteFile.toPath()
            val canonical = projects.toFile().canonicalFile.toPath()
            candidate.isAbsolute && (mappedPath.normalize().startsWith(projects) ||
                mappedPath.normalize().startsWith(canonical) ||
                candidate.normalize().startsWith(File(LinuxEnvironmentManager.GUEST_PROJECTS).toPath()))
        }.getOrDefault(false)
    }

    /** A host-readable file in the explicitly shared project mapping only.
     * Never interpret an arbitrary Guest-private path as a host path. */
    fun sharedReadableFile(path: String): File? {
        val context = app ?: return null
        if (AuthPreferences.isRemoteEndpoint()) return null
        return runCatching {
            File(projectPath(context, path, false)).takeIf { it.isFile && it.canRead() }
        }.getOrNull()
    }

    // Shared projects remain shared across local Termux/Linux selection, but
    // an editor from a different bridge connection must never save here.
    fun editorConnectionScope(): String {
        val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        return (if (AuthPreferences.isRemoteEndpoint()) "remote:" else "local:") + endpoint
    }

    /** Cache namespace only; do not probe or start an execution environment to render media. */
    fun mediaCacheScope(): String {
        val connection = editorConnectionScope()
        val environment = if (AuthPreferences.isRemoteEndpoint()) "" else
            app?.let { AuthPreferences.getInstance(it).getEnvironmentTypeSync() }.orEmpty()
        val auth = AuthPreferences.currentFramedHeader + "\n" + AuthPreferences.edgeHeader().toString()
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
            .digest(auth.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return "$connection\n${AuthPreferences.currentHubUrl}\n$environment\n$fingerprint"
    }

    internal fun validateEditorConnection(request: Request) {
        val editor = request.tag(EditorRequest::class.java) ?: return
        if (editor.scope != editorConnectionScope())
            throw IOException("编辑器所属连接已切换，请关闭并重新打开文件。")
        val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
            ?: throw IOException("无效编辑器连接。")
        if (configured.scheme != request.url.scheme || configured.host != request.url.host ||
            configured.port != request.url.port)
            throw IOException("编辑器请求连接已切换。")
    }

    /** Returns null only when the route is not owned by this service. */
    fun route(request: Request): Request? {
        validateEditorConnection(request)
        validateGitConnection(request)
        val ide = request.tag(IdeRequest::class.java) != null
        val git = request.tag(GitRequest::class.java) != null
        val explorer = request.tag(ExplorerRequest::class.java) != null
        val attachment = request.tag(AttachmentRequest::class.java) != null
        val fileRead = request.method == "GET" || request.method == "HEAD"
        val publicFile = fileRead && (request.url.encodedPath.startsWith("/attachments/project/") ||
            request.url.encodedPath.startsWith("/artifacts/"))
        val rawFile = fileRead && request.url.encodedPath == "/api/fs/raw"
        val cp = request.tag(CheckpointRequest::class.java)
        val conversation = request.tag(ConversationRequest::class.java)
        val modelCatalog = request.tag(ModelCatalogRequest::class.java)
        val usageLedger = request.tag(UsageLedgerRequest::class.java)
        val conversationCatalog = request.tag(ConversationCatalogRequest::class.java)
        val protocolAdapter = request.tag(ProtocolAdapterRequest::class.java)
        val trajectory = request.tag(TrajectoryRequest::class.java)
        val memory = request.tag(MemoryRequest::class.java) ?: cp?.let { MemoryRequest(it.scope) }
        val sessionV2 = request.url.encodedPath.startsWith("/api/v2/") ||
            request.url.encodedPath.startsWith("/api/local/team/control/")
        if (sessionV2) {
            if (AuthPreferences.isRemoteEndpoint()) return null
            val context = app ?: throw IOException("本地服务尚未初始化。")
            val profile = AgentPersistentStorage.activeProfile(context)
            val path = request.url.encodedPath
            if (path == "/api/v2/sessions" || path.startsWith("/api/v2/sessions/")) {
                val requestedProfile = request.header("X-Agclio-Persistence-Environment")?.removePrefix("shared:")
                if (requestedProfile != null && requestedProfile != profile) {
                    throw IOException("会话存储配置已切换，请重试。")
                }
            }
            val session = LocalServerManager.activeRustHost() ?: host(context)
            val address = session.baseUrl.toHttpUrl()
            val target = request.url.newBuilder()
                .scheme(address.scheme)
                .host(address.host)
                .port(address.port)
                .build()
            return request.newBuilder().url(target)
                .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
                .removeHeader("Authorization").removeHeader("Cookie")
                .header(session.authHeaderName, "1")
                .header("X-Agclio-Persistence-Environment", "shared:$profile")
                .build()
        }
        if (!ide && !git && !explorer && !attachment && !publicFile && !rawFile &&
            memory == null && conversation == null && modelCatalog == null && usageLedger == null &&
            conversationCatalog == null && protocolAdapter == null && trajectory == null) return null
        val context = app ?: if (memory != null || conversation != null || modelCatalog != null || usageLedger != null ||
            conversationCatalog != null || protocolAdapter != null || trajectory != null ||
            request.header("X-Agclio-Home-Mutation") != null ||
            (request.tag(EditorRequest::class.java) != null && !AuthPreferences.isRemoteEndpoint()))
            throw IOException("本地存储尚未初始化。") else return null
        if (conversationCatalog != null) {
            if (!isPersistenceScopeCurrent(conversationCatalog.scope)) throw IOException("会话目录存储配置已切换，请重试。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效会话目录连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("会话目录请求连接已切换。")
            if (url.encodedPath !in setOf("/api/catalog/conversations", "/api/catalog/conversations/upsert", "/api/catalog/conversations/mutate"))
                throw IOException("无效会话目录请求。")
            return sharedConversationCatalogRoute(context, request, conversationCatalog)
        }
        if (protocolAdapter != null) {
            if (!isPersistenceScopeCurrent(protocolAdapter.scope)) throw IOException("协议适配存储配置已切换，请重试。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效协议适配连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("协议适配请求连接已切换。")
            if (!url.encodedPath.startsWith("/api/protocols/"))
                throw IOException("无效协议适配请求。")
            return sharedProtocolAdapterRoute(context, request, protocolAdapter)
        }
        if (trajectory != null) {
            if (!isPersistenceScopeCurrent(trajectory.scope)) throw IOException("轨迹引擎存储配置已切换，请重试。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效轨迹引擎连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("轨迹引擎请求连接已切换。")
            if (!url.encodedPath.startsWith("/api/trajectory/"))
                throw IOException("无效轨迹引擎请求。")
            return sharedTrajectoryRoute(context, request, trajectory)
        }
        if (modelCatalog != null) {
            if (!isPersistenceScopeCurrent(modelCatalog.scope)) throw IOException("模型目录存储配置已切换，请重试。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效模型目录连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("模型目录请求连接已切换。")
            if (url.encodedPath !in setOf("/api/models/catalog", "/api/models/catalogs"))
                throw IOException("无效模型目录请求。")
            return sharedModelCatalogRoute(context, request, modelCatalog)
        }
        if (usageLedger != null) {
            if (!isPersistenceScopeCurrent(usageLedger.scope)) throw IOException("用量账本存储配置已切换，请重试。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效用量账本连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("用量账本请求连接已切换。")
            if (url.encodedPath !in setOf("/api/usage/list", "/api/usage/get", "/api/usage/record", "/api/usage/delete"))
                throw IOException("无效用量账本请求。")
            return sharedUsageLedgerRoute(context, request, usageLedger)
        }
        if (conversation != null) {
            if (!isPersistenceScopeCurrent(conversation.scope)) throw IOException("历史存储配置已切换，请重试。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效历史连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("历史请求连接已切换。")
            if (!url.encodedPath.startsWith("/api/conversations/")) throw IOException("无效历史存储请求。")
            return sharedConversationsRoute(context, request, conversation)
        }
        if (memory != null) {
            if (!isPersistenceScopeCurrent(memory.scope)) throw IOException("历史存储环境已切换，请重新打开页面。")
            val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                ?: throw IOException("无效历史连接。")
            val url = request.url
            if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port)
                throw IOException("历史请求连接已切换。")
            if (!url.encodedPath.startsWith(if (cp != null) "/api/checkpoints/" else "/api/memory/")) throw IOException("无效存储请求。")
            return memoryRoute(context, request, memory, checkpoint = cp != null)
        }
        val queryPaths = if (explorer || rawFile || ide) listOfNotNull(request.url.queryParameter("dir"), request.url.queryParameter("path")) else emptyList()
        val guestAlias = queryPaths.any { it.startsWith("/@agclio-guest/") }
        val termuxAlias = queryPaths.any { isAbsolutePrivateTermuxPath(context, it) }
        if ((guestAlias || termuxAlias) && AuthPreferences.isRemoteEndpoint())
            throw IOException("本地 HOME 所属连接已切换。")
        if (termuxAlias && RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux)
            throw IOException("Termux HOME 所属环境已切换。")
        val homeMarker = if (explorer || ide) request.header("X-Agclio-Home-Mutation") else null
        val scopedMutation = homeMarker != null
        if (AuthPreferences.isRemoteEndpoint()) {
            if (scopedMutation) throw IOException("HOME 所属环境已切换。")
            return null
        }
        val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
        val url = request.url
        if (configured == null || configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port) {
            if (scopedMutation || guestAlias || termuxAlias) throw IOException("HOME 所属连接已切换。")
            return null
        }
        val path = url.encodedPath
        // APP file/workspace operations only need the packaged public backend.
        // Guest HOME and Termux HOME routes independently check their own environment.
        val fileService = explorer || rawFile || attachment || publicFile || (ide && path != "/api/mcp/config")
        if (fileService) {
            if (!LocalServerManager.rustHostAvailable(context))
                throw IOException("本地文件服务不可用。")
        } else if (git && request.tag(GitConnection::class.java)?.runtimeId != null) {
            val runtime = RuntimeEnvironments.byId(context, checkNotNull(request.tag(GitConnection::class.java)?.runtimeId))
            if (runtime == null || !localServicesAvailable(context, runtime))
                throw IOException("绑定的 Git 运行环境不可用。")
        } else if (!managesLocal(context)) {
            throw IOException("Rust 公共服务不可用，请检查本地运行环境。")
        }
        if (homeMarker != null && homeMarker != "guest") validateTermuxMarker(context, homeMarker)
        if (attachment || publicFile) return attachmentRoute(context, request)
            ?: throw IOException("Rust 附件服务不支持此请求。")
        if (git) return gitRoute(context, request)
            ?: throw IOException("Rust Git 服务不支持此请求。")
        if (explorer || rawFile) {
            val routed = explorerRoute(context, request)
            if (routed != null) return routed
            // The transfer client also opens non-bridge media URLs. Never
            // forward an unsupported local filesystem operation to Go.
            if (path.startsWith("/api/fs/")) throw IOException("Rust 文件服务不支持此请求。")
            return null
        }
        if (ide && request.method == "GET") {
            val operation = when (path) {
                "/api/file/read" -> "ide-read"
                "/api/tree" -> "ide-tree"
                "/api/search" -> "ide-search"
                "/api/fs/browse" -> "browse"
                else -> null
            }
            val input = url.queryParameter("dir") ?: url.queryParameter("path")
            if (operation != null && input != null) {
                if (input.startsWith("/@agclio-guest/")) return guestExplorerRoute(context, request, operation, input)
                if (isReadOnlyTermuxPath(input) && input != "~" && !input.startsWith("~/"))
                    return termuxHomeRoute(context, request, operation, input, homeMarker)
            }
        }
        if (ide && scopedMutation && request.method == "POST") {
            val operation = when (path) {
                "/api/file/save" -> "ide-save"
                "/api/file/patch" -> "ide-patch"
                "/api/file/create", "/api/fs/mkdir" -> "ide-create"
                "/api/file/delete" -> "ide-delete"
                "/api/file/rename" -> "ide-rename"
                "/api/file/copy" -> "ide-copy"
                else -> throw IOException("此 HOME IDE 操作尚不支持。")
            }
            return scopedHomeMutation(context, request, operation, checkNotNull(request.header("X-Agclio-Home-Mutation")))
        }
        if (scopedMutation) throw IOException("HOME 所属范围已切换。")
        val read = request.method == "GET" && path in reads
        val write = request.method == "POST" && path in writes
        if (!read && !write) {
            if (path == "/api/mcp/config" && request.method in setOf("GET", "POST")) {
                return mcpConfigRoute(context, request)
            }
            throw IOException("Rust IDE 服务不支持此请求。")
        }
        val root = LocalEnvironmentManager.getProjectsDir(context).canonicalPath
        val target = url.newBuilder()
        val builder = request.newBuilder()
        if (read) {
            // Existing IDE tree and file reader use the legacy response shape.
            if (path in setOf("/api/tree", "/api/file/read", "/api/fs/browse")) target.setQueryParameter("android_compat", "true")
            when (path) {
                "/api/tree", "/api/fs/browse", "/api/search" -> {
                    val dir = url.queryParameter("dir") ?: url.queryParameter("path") ?: root
                    target.removeAllQueryParameters("dir").setQueryParameter("path", projectPath(context, dir, true))
                }
                "/api/file/read" -> {
                    val value = url.queryParameter("path") ?: throw IOException("缺少文件路径。")
                    target.setQueryParameter("path", projectPath(context, value, false))
                }
            }
            target.removeAllQueryParameters("project")
        } else {
            val body = request.body ?: throw IOException("缺少请求参数。")
            if (path in setOf("/api/file/save", "/api/file/patch")) {
                val rewritten = rewriteLargeJsonBody(
                    body = body,
                    maxBytes = 32L * 1024 * 1024,
                    tooLargeMessage = "请求内容过大。",
                    invalidMessage = "无效请求参数。",
                    pathKeys = setOf("path"),
                    requiredPathKeys = setOf("path"),
                    removeKeys = setOf("project", "paths"),
                    allowRoot = false,
                    context = context,
                )
                builder.method(request.method, rewritten)
            } else {
                val maxBody = 2L * 1024 * 1024
                if (body.contentLength() > maxBody) throw IOException("请求内容过大。")
                val buffer = Buffer()
                body.writeTo(buffer)
                if (buffer.size > maxBody) throw IOException("请求内容过大。")
                val payload = try { JSONObject(buffer.readUtf8()) } catch (e: Exception) {
                    throw IOException("无效请求参数。", e)
                }
                if (path == "/api/projects/create") {
                    val template = payload.optString("template")
                    if (template !in setOf("", "empty", "blank", "python", "node", "web", "cpp", "kotlin"))
                        throw IOException("不支持的项目模板。")
                    val parent = payload.optString("path")
                    val mapped = if (parent.isBlank()) root else projectPath(context, parent, true)
                    payload.put("path", mapped)
                    val name = payload.optString("name").trim()
                    if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name)
                        throw IOException("无效项目名称。")
                    val targetDir = if (File(mapped).name == name && mapped != root) File(mapped) else File(mapped, name)
                    projectPath(context, targetDir.absolutePath, false)
                } else {
                    val keys = when (path) {
                        "/api/file/rename" -> listOf("path", "newPath")
                        "/api/file/copy" -> listOf("sourcePath", "targetPath")
                        else -> listOf("path")
                    }
                    for (key in keys) {
                        val value = payload.optString(key)
                        if (value.isBlank()) throw IOException("缺少路径参数。")
                        payload.put(key, projectPath(context, value, false))
                    }
                    payload.remove("project")
                    // These are single-file IDE operations, not a bulk explorer API.
                    payload.remove("paths")
                }
                builder.method(request.method, payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            }
        }
        val session = host(context)
        validateEditorConnection(request)
        val host = session.baseUrl.toHttpUrl()
        return builder.url(target.scheme(host.scheme).host(host.host).port(host.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").build()
    }

    private fun attachmentRoute(context: Context, request: Request): Request? {
        val path = request.url.encodedPath
        val builder = request.newBuilder()
        if (request.method == "POST" && path == "/api/upload") {
            val body = request.body ?: throw IOException("缺少附件请求。")
            val rewritten = rewriteLargeJsonBody(
                body = body,
                maxBytes = 24L * 1024 * 1024,
                tooLargeMessage = "附件过大。",
                invalidMessage = "无效附件请求。",
                pathKeys = setOf("projectPath"),
                requiredPathKeys = emptySet(),
                removeKeys = emptySet(),
                allowRoot = true,
                context = context,
            )
            builder.post(rewritten)
        } else if (request.method !in setOf("GET", "HEAD") ||
            !(path.startsWith("/attachments/project/") || path.startsWith("/artifacts/"))) return null
        val session = host(context)
        val address = session.baseUrl.toHttpUrl()
        return builder.url(request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").build()
    }

    fun systemExplorerPath(context: Context, distro: LinuxTerminalRuntime, guestPath: String): String =
        systemExplorerPathImpl(context, distro, guestPath)

    /** Convert session-native paths to the existing file-service namespace, not the Android root.
     * The shared project mount is common; guest HOME/system paths carry the owning distro and identity. */
    fun chatFilePath(context: Context, path: String, runtimeId: String?): String =
        chatFilePathImpl(context, path, runtimeId)

    fun isReadOnlyTermuxPath(path: String): Boolean = isReadOnlyTermuxPathImpl(path)

    /** Explicit local-only request marker, captured before dispatch. */
    fun homeMutationMarker(paths: List<String>): String? = homeMutationMarkerImpl(paths)

    internal fun host(context: Context): RustLocalBridge.Session {
        if (!LocalServerManager.rustHostPaused) {
            LocalServerManager.activeRustHost()?.let { return it }
        }
        return try {
            runBlocking { LocalServerManager.ensureRustHost(context) }
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) { throw IOException(e.message ?: "Rust 公共服务不可用", e) }
    }

    /**
     * Bounded ByteArrayOutputStream that enforces [maxBytes] before growing and exposes
     * the backing array directly to avoid a second full-payload copy via `toByteArray()`.
     */
    private class DirectByteArrayOutputStream(
        initialCapacity: Int,
        private val maxBytes: Long,
        private val tooLargeMessage: String,
    ) : ByteArrayOutputStream(initialCapacity) {
        override fun write(b: Int) {
            if (count.toLong() + 1L > maxBytes) throw IOException(tooLargeMessage)
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len < 0) throw IndexOutOfBoundsException()
            if (count.toLong() + len.toLong() > maxBytes) throw IOException(tooLargeMessage)
            super.write(b, off, len)
        }

        fun backingArray(): ByteArray = buf
        fun length(): Int = count
    }

    private data class JsonTopLevelEntry(
        val key: String,
        val entryStart: Int,
        val valueStart: Int,
        val valueEnd: Int,
    )

    private sealed class BodyChunk {
        abstract val length: Int
        abstract fun writeTo(sink: BufferedSink)

        class Slice(private val bytes: ByteArray, private val offset: Int, override val length: Int) : BodyChunk() {
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes, offset, length)
            }
        }

        class Raw(private val bytes: ByteArray) : BodyChunk() {
            override val length: Int get() = bytes.size
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }
    }

    /**
     * Single-pass UTF-8 JSON object rewriter for large payloads (`/api/file/save`, `/api/file/patch`,
     * `/api/upload`). Validates and rewrites only small target path fields and drops disallowed
     * top-level keys without decoding/re-encoding multi-megabyte `content` or `base64Data` fields.
     */
    private fun rewriteLargeJsonBody(
        body: RequestBody,
        maxBytes: Long,
        tooLargeMessage: String,
        invalidMessage: String,
        pathKeys: Set<String>,
        requiredPathKeys: Set<String>,
        removeKeys: Set<String>,
        allowRoot: Boolean,
        context: Context,
    ): RequestBody {
        val declaredLen = body.contentLength()
        if (declaredLen > maxBytes) throw IOException(tooLargeMessage)
        val initialCap = if (declaredLen in 1L..maxBytes) declaredLen.toInt() else 8192
        val out = DirectByteArrayOutputStream(initialCap, maxBytes, tooLargeMessage)
        val sink = out.sink().buffer()
        body.writeTo(sink)
        sink.flush()

        val bytes = out.backingArray()
        val len = out.length()
        val entries = scanTopLevelJsonObject(bytes, len, invalidMessage)

        val seenRequired = mutableSetOf<String>()
        val replacements = arrayOfNulls<ByteArray>(entries.size)
        val removed = BooleanArray(entries.size)
        var mutated = false

        for (i in entries.indices) {
            val entry = entries[i]
            if (entry.key in removeKeys) {
                removed[i] = true
                mutated = true
                continue
            }
            if (entry.key in pathKeys) {
                val isNull = entry.valueEnd - entry.valueStart == 4 &&
                    bytes[entry.valueStart] == 'n'.code.toByte() &&
                    bytes[entry.valueStart + 1] == 'u'.code.toByte() &&
                    bytes[entry.valueStart + 2] == 'l'.code.toByte() &&
                    bytes[entry.valueStart + 3] == 'l'.code.toByte()
                val rawValue = when {
                    bytes[entry.valueStart] == '"'.code.toByte() ->
                        decodeJsonString(bytes, entry.valueStart, entry.valueEnd, invalidMessage)
                    isNull -> ""
                    else -> {
                        if (entry.key in requiredPathKeys) throw IOException("缺少路径参数。")
                        throw IOException(invalidMessage)
                    }
                }
                if (entry.key in requiredPathKeys) {
                    if (rawValue.isBlank()) throw IOException("缺少路径参数。")
                    seenRequired.add(entry.key)
                }
                if (rawValue.isNotBlank()) {
                    val mapped = projectPath(context, rawValue, allowRoot)
                    if (mapped != rawValue) {
                        replacements[i] = JSONObject.quote(mapped).toByteArray(Charsets.UTF_8)
                        mutated = true
                    }
                }
            }
        }
        if (seenRequired.size < requiredPathKeys.size) {
            throw IOException("缺少路径参数。")
        }
        if (!mutated) {
            return bytes.toRequestBody(JSON_MEDIA_TYPE, 0, len)
        }

        val chunks = ArrayList<BodyChunk>(entries.size * 3 + 2)
        val openBrace = byteArrayOf('{'.code.toByte())
        val closeBrace = byteArrayOf('}'.code.toByte())
        val comma = byteArrayOf(','.code.toByte())
        chunks.add(BodyChunk.Raw(openBrace))
        var firstKept = true
        for (i in entries.indices) {
            if (removed[i]) continue
            if (!firstKept) chunks.add(BodyChunk.Raw(comma))
            firstKept = false
            val entry = entries[i]
            val replacement = replacements[i]
            if (replacement == null) {
                chunks.add(BodyChunk.Slice(bytes, entry.entryStart, entry.valueEnd - entry.entryStart))
            } else {
                chunks.add(BodyChunk.Slice(bytes, entry.entryStart, entry.valueStart - entry.entryStart))
                chunks.add(BodyChunk.Raw(replacement))
            }
        }
        chunks.add(BodyChunk.Raw(closeBrace))

        var totalLength = 0L
        for (chunk in chunks) totalLength += chunk.length
        return object : RequestBody() {
            override fun contentType(): MediaType = JSON_MEDIA_TYPE
            override fun contentLength(): Long = totalLength
            override fun writeTo(sink: BufferedSink) {
                for (chunk in chunks) chunk.writeTo(sink)
            }
        }
    }

    private fun isJsonWhitespace(b: Int): Boolean =
        b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code

    private fun skipJsonWhitespace(bytes: ByteArray, len: Int, start: Int): Int {
        var p = start
        while (p < len && isJsonWhitespace(bytes[p].toInt())) p++
        return p
    }

    private fun scanJsonString(bytes: ByteArray, len: Int, start: Int, invalidMessage: String): Int {
        if (start >= len || bytes[start] != '"'.code.toByte()) throw IOException(invalidMessage)
        var p = start + 1
        while (p < len) {
            val b = bytes[p].toInt()
            when {
                b == '"'.code -> return p + 1
                b == '\\'.code -> {
                    if (p + 1 >= len) throw IOException(invalidMessage)
                    p += 2
                }
                b in 0..0x1F -> throw IOException(invalidMessage)
                else -> p++
            }
        }
        throw IOException(invalidMessage)
    }

    private fun scanJsonValue(bytes: ByteArray, len: Int, start: Int, invalidMessage: String): Int {
        if (start >= len) throw IOException(invalidMessage)
        return when (bytes[start].toInt()) {
            '"'.code -> scanJsonString(bytes, len, start, invalidMessage)
            '{'.code, '['.code -> {
                var p = start
                var depth = 0
                while (p < len) {
                    when (bytes[p].toInt()) {
                        '"'.code -> p = scanJsonString(bytes, len, p, invalidMessage)
                        '{'.code, '['.code -> { depth++; p++ }
                        '}'.code, ']'.code -> {
                            depth--
                            p++
                            if (depth == 0) return p
                        }
                        else -> p++
                    }
                }
                throw IOException(invalidMessage)
            }
            else -> {
                var p = start
                while (p < len) {
                    val b = bytes[p].toInt()
                    if (b == ','.code || b == '}'.code || b == ']'.code || isJsonWhitespace(b)) break
                    p++
                }
                if (p == start) throw IOException(invalidMessage)
                p
            }
        }
    }

    private fun decodeJsonString(bytes: ByteArray, start: Int, end: Int, invalidMessage: String): String {
        var hasEscape = false
        for (i in (start + 1) until (end - 1)) {
            if (bytes[i] == '\\'.code.toByte()) {
                hasEscape = true
                break
            }
        }
        if (!hasEscape) {
            return String(bytes, start + 1, end - start - 2, Charsets.UTF_8)
        }
        val literal = String(bytes, start, end - start, Charsets.UTF_8)
        return try {
            JSONTokener(literal).nextValue() as? String ?: throw IOException(invalidMessage)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(invalidMessage, e)
        }
    }

    private fun scanTopLevelJsonObject(bytes: ByteArray, len: Int, invalidMessage: String): List<JsonTopLevelEntry> {
        var p = skipJsonWhitespace(bytes, len, 0)
        if (p >= len || bytes[p] != '{'.code.toByte()) throw IOException(invalidMessage)
        p = skipJsonWhitespace(bytes, len, p + 1)
        if (p >= len) throw IOException(invalidMessage)
        if (bytes[p] == '}'.code.toByte()) {
            p = skipJsonWhitespace(bytes, len, p + 1)
            if (p != len) throw IOException(invalidMessage)
            return emptyList()
        }
        val entries = ArrayList<JsonTopLevelEntry>(8)
        while (true) {
            val entryStart = p
            val keyEnd = scanJsonString(bytes, len, entryStart, invalidMessage)
            val key = decodeJsonString(bytes, entryStart, keyEnd, invalidMessage)
            p = skipJsonWhitespace(bytes, len, keyEnd)
            if (p >= len || bytes[p] != ':'.code.toByte()) throw IOException(invalidMessage)
            val valueStart = skipJsonWhitespace(bytes, len, p + 1)
            val valueEnd = scanJsonValue(bytes, len, valueStart, invalidMessage)
            entries.add(JsonTopLevelEntry(key, entryStart, valueStart, valueEnd))
            p = skipJsonWhitespace(bytes, len, valueEnd)
            if (p >= len) throw IOException(invalidMessage)
            when (bytes[p].toInt()) {
                ','.code -> {
                    p = skipJsonWhitespace(bytes, len, p + 1)
                    if (p >= len || bytes[p] == '}'.code.toByte()) throw IOException(invalidMessage)
                }
                '}'.code -> {
                    p = skipJsonWhitespace(bytes, len, p + 1)
                    if (p != len) throw IOException(invalidMessage)
                    return entries
                }
                else -> throw IOException(invalidMessage)
            }
        }
    }

    private val gitReads = setOf("status", "config", "branches", "diff", "log",
        "commit/details", "commit/diff", "commit/content")
    private val gitWrites = setOf("init", "config", "checkout", "branch/create", "stage", "unstage", "discard",
        "commit", "push", "pull", "stash", "stash/pop", "clone")

    private fun gitProjectPath(context: Context, raw: String): String {
        val selected = File(projectPath(context, raw.removePrefix("file://"), false))
        // A user can select the metadata folder in the file browser. Git needs its work tree.
        val workTree = if (selected.name == ".git" && selected.isDirectory)
            File(projectPath(context, selected.parentFile!!.absolutePath, false)) else selected
        if (!workTree.isDirectory) throw IOException("Git 工作区不存在，请重新选择项目：$raw")
        return workTree.absolutePath
    }

    private fun gitRoute(context: Context, request: Request): Request? {
        val operation = request.url.encodedPath.removePrefix("/api/git/")
        if (request.url.encodedPath != "/api/git/$operation" ||
            !(request.method == "GET" && operation in gitReads ||
              request.method == "POST" && operation in gitWrites)) return null
        val url = request.url.newBuilder()
        val builder = request.newBuilder()
        if (request.method == "GET") {
            val project = request.url.queryParameter("project") ?: throw IOException("缺少 Git 工作区。")
            url.setQueryParameter("project", gitProjectPath(context, project))
        } else {
            val body = request.body ?: throw IOException("缺少 Git 请求参数。")
            if (body.contentLength() > 2 * 1024 * 1024) throw IOException("Git 请求内容过大。")
            val buffer = Buffer()
            body.writeTo(buffer)
            val json = try { JSONObject(buffer.readUtf8()) } catch (e: Exception) {
                throw IOException("无效 Git 请求。", e)
            }
            if (operation != "clone" || json.has("destination")) {
                if (operation == "clone") json.put("destination", projectPath(context, json.getString("destination"), false))
                else json.put("project", gitProjectPath(context, json.optString("project")))
            }
            builder.method(request.method, json.toString().toRequestBody("application/json".toMediaType()))
        }
        // Both environments use the same Rust Git request generation and
        // process supervisor. Only the launch prefix and project mapping vary.
        val binding = try {
            runBlocking(Dispatchers.IO) {
                val requested = request.tag(GitConnection::class.java)?.runtimeId
                fun selected() = if (requested == null) RuntimeEnvironments.current(context)
                    else RuntimeEnvironments.byId(context, requested) ?: throw IOException("Git 运行环境不可用。")
                val runtime = selected()
                check(runtime.isInstalled && runtime.supportsStdio)
                val identity = runtime.identity
                fun installedIdentity(): String = checkNotNull(when (runtime) {
                    is RuntimeEnvironment.IndependentLinux -> LinuxMaintenanceTransaction.environmentIdentity(context, runtime.distro)
                    is RuntimeEnvironment.Termux -> android.system.Os.stat(runtime.homePath).let { "${it.st_dev}:${it.st_ino}" }
                    else -> null
                }) { "Git 运行环境已变更。" }
                val capturedInstallIdentity = installedIdentity()
                fun cloneSelection(): JSONObject {
                    check(requested == null && RuntimeEnvironments.current(context).identity == identity) {
                        "Git 克隆所属运行环境已切换。"
                    }
                    return JSONObject().put("profile", AgentPersistentStorage.configuredProfile(context))
                        .put("runtime_id", runtime.id)
                        .put("install_identity", installedIdentity())
                        .put("executor_revision", LinuxEnvironmentManager.executorChanges.value)
                }
                val capturedCloneSelection = if (operation == "clone") cloneSelection() else null
                val executable = runtime.resolveExecutable("git", runtime.homePath)
                val overrides = mapOf("GIT_TERMINAL_PROMPT" to "0", "LC_ALL" to "C")
                val payload = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux -> {
                        val plan = runtime.plan(RuntimeLaunchRequest(listOf(executable), runtime.homePath, overrides))
                        JSONObject()
                            .put("argv", JSONArray(listOf(plan.executable) + plan.args.drop(1)))
                            .put("cwd", plan.cwd)
                            .put("env", JSONObject(plan.environment.associate { it.substringBefore('=') to it.substringAfter('=') }))
                            .put("guest_root", LinuxEnvironmentManager.GUEST_PROJECTS)
                    }
                    is RuntimeEnvironment.Termux -> {
                        val binary = File(executable)
                        check(!TermuxProcessEnvironment.isGlibcExecutable(binary)) { "请选择 Termux 原生 Git。" }
                        JSONObject()
                            .put("argv", JSONArray(listOf(executable)))
                            .put("cwd", runtime.homePath)
                            .put("env", JSONObject(TermuxProcessEnvironment.variables(context) + overrides))
                            .put("guest_root", File(runtime.projectsPath).canonicalPath)
                    }
                    else -> throw IOException("当前环境不能运行 Git。")
                }
                val leaseEnvironment = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentLease.preparePersistenceLease(context, runtime.distro).name
                    is RuntimeEnvironment.Termux -> LinuxEnvironmentLease.prepareTermuxPersistenceLease(context).name
                    else -> error("当前环境不能运行 Git。")
                }
                check(capturedInstallIdentity == installedIdentity()) { "Git 运行环境已变更。" }
                payload.put("lease_environment", leaseEnvironment).put("lease_identity", capturedInstallIdentity)
                val session = LocalServerManager.ensureRustHost(context)
                check("git-runtime-binding" in session.capabilities) { "Rust 宿主缺少 Git 运行绑定能力。" }
                check(!AuthPreferences.isRemoteEndpoint() && localServicesAvailable(context, runtime) && selected().identity == identity) {
                    "运行环境已切换，请重试。"
                }
                validateGitConnection(request)
                if (capturedCloneSelection != null) {
                    check(capturedCloneSelection.toString() == cloneSelection().toString()) { "克隆所属环境已切换。" }
                    builder.header("X-Agclio-Git-Clone-Selection",
                        capturedCloneSelection.put("owner_generation", session.generation).toString())
                }
                val generation = session.call("/api/local/git/bind", payload).getString("generation")
                validateGitConnection(request)
                session to generation
            }
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) { throw IOException(e.message ?: "Git 运行环境不可用，请安装 Git 工具。", e) }
        val (session, generation) = binding
        validateGitConnection(request)
        val address = session.baseUrl.toHttpUrl()
        return builder.url(url.scheme(address.scheme).host(address.host).port(address.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1")
            .header("X-Agclio-Git-Generation", generation).build()
    }
}
