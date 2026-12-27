package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal fun sanitizeMemoryNamespaceHeader(raw: String?): String? {
    val clean = raw?.trim()?.lowercase().orEmpty()
    if (clean.isEmpty() || clean == "default" || clean.length > 24) return null
    return clean.takeIf { it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-' } }
}

internal suspend fun RustPublicServices.localMemoryMcpEndpointImpl(
    context: Context,
    runtimeId: String? = null,
    readOnly: Boolean = false,
    namespace: String = "default",
): RustPublicServices.MemoryMcpEndpoint? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val nsHeader = sanitizeMemoryNamespaceHeader(namespace)
    val appContext = context.applicationContext
    if (LocalServerManager.rustHostAvailable(appContext)) {
        val profile = AgentPersistentStorage.activeProfile(appContext)
        AgentPersistentStorage.ensureSharedMemoryMigrated(appContext, profile)
        val session = LocalServerManager.ensureRustHost(appContext)
        val headers = linkedMapOf(
            session.authHeaderName to "1",
            "X-Agclio-Persistence-Environment" to "shared:$profile",
        ).apply {
            if (readOnly) {
                put("X-Agclio-Memory-Access", "read-only")
            }
            if (nsHeader != null) {
                put("X-Memory-Namespace", nsHeader)
            }
        }
        return RustPublicServices.MemoryMcpEndpoint(
            url = session.baseUrl.trimEnd('/') + "/api/mcp/memory",
            headers = headers,
        )
    }
    val fallbackHeaders = buildMap {
        if (readOnly) put("X-Agclio-Memory-Access", "read-only")
        if (nsHeader != null) put("X-Memory-Namespace", nsHeader)
    }
    return RustPublicServices.MemoryMcpEndpoint(
        url = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/mcp/memory",
        headers = fallbackHeaders,
    )
}

internal fun RustPublicServices.memoryScopeImpl(runtimeId: String? = null): String {
    val context = app
    val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    if (AuthPreferences.isRemoteEndpoint()) return if (runtimeId == null) "remote:$endpoint" else "unavailable"
    val runtime = context?.let {
        if (runtimeId == null) RuntimeEnvironments.current(it) else RuntimeEnvironments.byId(it, runtimeId)
    }
    val scope = localPersistenceScope(context, runtime, endpoint)
    return if (runtimeId == null) scope else "session:$scope"
}

private fun RustPublicServices.localPersistenceScope(
    context: Context?,
    runtime: RuntimeEnvironment?,
    endpoint: String,
): String {
    val rust = context != null && runtime != null && localServicesAvailable(context, runtime)
    val identity = if (rust && context != null && runtime != null)
        runCatching { persistenceHomeIdentity(context, runtime) }.getOrDefault("unavailable")
    else ""
    return "local:$endpoint:${runtime?.id.orEmpty()}:$rust:$identity"
}

// A settings page remains selection-bound. A session request instead carries
// the exact runtime and HOME identity captured by its caller.
private fun RustPublicServices.persistenceRuntime(context: Context, scope: String): RuntimeEnvironment? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    if (!scope.startsWith("session:")) return RuntimeEnvironments.current(context)
        .takeIf { scope == localPersistenceScope(context, it, endpoint) }
    val prefix = "session:local:$endpoint:"
    if (!scope.startsWith(prefix) || scope.endsWith(":unavailable")) return null
    val id = scope.removePrefix(prefix).substringBeforeLast(':').substringBeforeLast(':').substringBeforeLast(':')
    val runtime = RuntimeEnvironments.byId(context, id) ?: return null
    return runtime.takeIf { localServicesAvailable(context, it) &&
        scope == "session:${localPersistenceScope(context, it, endpoint)}" }
}

internal fun RustPublicServices.sharedMemoryScopeImpl(): String {
    val context = app
    val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    if (AuthPreferences.isRemoteEndpoint()) return "remote:$endpoint"
    if (context != null && LocalServerManager.rustHostAvailable(context)) {
        val profile = AgentPersistentStorage.activeProfile(context)
        return "shared-local:$endpoint:$profile"
    }
    return memoryScope()
}

internal fun RustPublicServices.isPersistenceScopeCurrentImpl(scope: String): Boolean {
    if (scope.startsWith(RemoteRustCapabilities.SCOPE_PREFIX)) return scope == RemoteRustCapabilities.instance.scope()
    if (scope.startsWith("shared-local:")) return scope == sharedMemoryScope()
    if (!scope.startsWith("session:")) return scope == memoryScope()
    val context = app ?: return false
    return persistenceRuntime(context, scope) != null
}

internal fun RustPublicServices.persistenceHomeIdentity(context: Context, runtime: RuntimeEnvironment): String {
    val home = when (runtime) {
        is RuntimeEnvironment.IndependentLinux -> File(LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile, "root")
        is RuntimeEnvironment.Termux -> File(context.filesDir.canonicalFile, "home").also {
            if (File(runtime.homePath).canonicalFile != it) throw IOException("Termux HOME 不匹配。")
        }
        else -> throw IOException("不支持此存储环境。")
    }
    if (home.canonicalFile != home || !home.isDirectory) throw IOException("无法确认历史存储目录。")
    val stat = android.system.Os.stat(home.absolutePath)
    return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
}

/** Archives replace user data, so use the same exclusive native
 * persistence worker as checkpoint restore, without a shared child lease.
 * A restore is not reported cancelled while the worker can still write. */
private fun hostHomeIdentity(context: Context): String {
    val home = File(context.filesDir.canonicalFile, "home")
    if (!home.exists()) home.mkdirs()
    if (home.canonicalFile != home || !home.isDirectory) throw IOException("无法确认本地数据存储目录。")
    val stat = android.system.Os.stat(home.absolutePath)
    return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
}

/** The existing supervised native component and exclusive Rust restore route are reused.
 * Keep password/paths in argv (no shell interpolation) and stop only the backup operation. */
internal suspend fun RustPublicServices.executeArchiveOperationImpl(
    context: Context,
    operation: RustPublicServices.ArchiveOperation,
    args: List<String>,
    onLine: suspend (String) -> Unit,
): LocalCommandResult {
    val host = context.applicationContext
    try {
        return when (operation) {
            RustPublicServices.ArchiveOperation.RESTORE_PROJECTS,
            RustPublicServices.ArchiveOperation.RESTORE_CHATS -> {
                onLine("Waiting for exclusive restore admission...")
                val kind = if (operation == RustPublicServices.ArchiveOperation.RESTORE_PROJECTS) "project" else "chat"
                restoreArchive(host, kind, args).also { restored ->
                    for (line in restored.output.lineSequence().filter { it.isNotBlank() }) onLine(line)
                }
            }
            RustPublicServices.ArchiveOperation.BACKUP_PROJECTS,
            RustPublicServices.ArchiveOperation.BACKUP_CHATS -> {
                val command = if (operation == RustPublicServices.ArchiveOperation.BACKUP_PROJECTS) "project-backup" else "chat-backup"
                RuntimeEnvironments.native(host).executeArgvLive(
                    listOf(RustLocalBridge.componentExecutable(host).absolutePath, command) + args,
                    onLine = onLine,
                )
            }
        }
    } finally {
        if (operation == RustPublicServices.ArchiveOperation.BACKUP_PROJECTS && args.size == 4 && args[2] == "--paths-file") {
            val targets = File(args[3])
            if (targets.parentFile == host.cacheDir && targets.name.startsWith("backup_targets_")) targets.delete()
        }
    }
}

internal suspend fun RustPublicServices.restoreArchiveImpl(
    context: Context,
    kind: String,
    args: List<String>,
): LocalCommandResult =
    kotlinx.coroutines.withContext(Dispatchers.IO) {
        require(kind == "project" || kind == "chat")
        check(!AuthPreferences.isRemoteEndpoint()) { "请先切换到本地连接再恢复备份数据。" }
        val identity = hostHomeIdentity(context)
        val started = System.nanoTime()
        val session = LocalServerManager.ensureRustHost(context)
        check("archive-restore-idle-v1" in session.capabilities) { "Rust host lacks exclusive archive restore." }
        LinuxEnvironmentLease.prepareSharedRestore(context)
        check(!AuthPreferences.isRemoteEndpoint() &&
            hostHomeIdentity(context) == identity) { "本地数据目录已变更，请重新打开恢复设置。" }
        val result = session.call("/api/local/archive/restore",
            JSONObject().put("kind", kind).put("args", JSONArray(args)),
            timeoutSeconds = 0L, headers = mapOf(
                "x-agclio-persistence-environment" to "termux",
                "x-agclio-persistence-home-identity" to identity,
            ))
        val lines = result.optJSONArray("lines") ?: JSONArray()
        val output = (0 until lines.length()).map { lines.getString(it) }.joinToString("\n")
        LocalCommandResult(0, output, elapsedRuntimeMillis(started))
    }

private fun RustPublicServices.sharedMemoryRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.MemoryRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("记忆存储配置已切换，请重新打开页面。")
    if (AuthPreferences.isRemoteEndpoint()) return null
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    val operation = request.url.encodedPath.removePrefix("/api/memory/")
    val reads = setOf("list", "search", "applied", "history/list", "history/get", "history/export")
    val writes = setOf("context", "sync", "save", "delete", "history/save", "history/delete", "history/clear", "history/import", "undo/preview", "undo")
    if (!(request.method == "GET" && operation in reads || request.method == "POST" && operation in writes))
        throw IOException("此旧版自动记忆操作已停用。")
    val profile = AgentPersistentStorage.activeProfile(context)
    AgentPersistentStorage.ensureSharedMemoryMigrated(context, profile)
    val memoryHome = AgentPersistentStorage.hostMemoryHome(context, profile).canonicalFile
    if (memoryHome.canonicalFile != memoryHome || !memoryHome.isDirectory)
        throw IOException("无法确认共享记忆存储目录。")
    val stat = android.system.Os.stat(memoryHome.absolutePath)
    val homeIdentity = java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
    val session = if (operation == "context") {
        LocalServerManager.activeRustHost() ?: throw IOException("记忆服务尚未运行。")
    } else {
        host(context)
    }
    if ("memory-runtime-scope-v1" !in session.capabilities) throw IOException("Rust 宿主缺少历史存储绑定能力。")
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("记忆存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    val nsHeader = sanitizeMemoryNamespaceHeader(tag.namespace)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .header("X-Agclio-Persistence-Home-Identity", homeIdentity)
        .apply { if (nsHeader != null) header("X-Memory-Namespace", nsHeader) }
        .build()
}

internal fun RustPublicServices.sharedConversationsRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.ConversationRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("历史存储配置已切换，请重试。")
    val operation = request.url.encodedPath.removePrefix("/api/conversations/")
    if (AuthPreferences.isRemoteEndpoint()) {
        if (operation == "cleanup" || operation == "references") throw IOException("此历史操作需要本地 Rust 服务。")
        return null
    }
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    val reads = setOf("list", "get", "references")
    val writes = setOf("upsert", "handoff", "delete", "cleanup")
    if (!(request.method == "GET" && operation in reads || request.method == "POST" && operation in writes))
        throw IOException("不支持此统一历史操作。")
    val profile = if (operation == "cleanup") {
        val captured = tag.scope.substringAfterLast(':')
        if (!tag.scope.startsWith("shared-local:") || captured != AgentPersistentStorage.configuredProfile(context))
            throw IOException("统一历史清理需要本机存储配置。")
        captured
    } else AgentPersistentStorage.activeProfile(context)
    AgentPersistentStorage.hostConversationsDir(context, profile)
    val session = host(context)
    if (!isPersistenceScopeCurrent(tag.scope) ||
        operation == "cleanup" && profile != AgentPersistentStorage.configuredProfile(context))
        throw IOException("历史存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .build()
}

internal fun RustPublicServices.sharedModelCatalogRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.ModelCatalogRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("模型目录存储配置已切换，请重试。")
    if (AuthPreferences.isRemoteEndpoint()) return null
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    val path = request.url.encodedPath
    val allowed = (request.method == "GET" && (path == "/api/models/catalog" || path == "/api/models/catalogs")) ||
        (request.method == "POST" && path == "/api/models/catalog") ||
        (request.method == "DELETE" && path == "/api/models/catalog")
    if (!allowed) throw IOException("不支持此模型目录操作。")
    val profile = AgentPersistentStorage.activeProfile(context)
    val session = if (tag.allowColdStart) {
        host(context)
    } else {
        LocalServerManager.activeRustHost() ?: throw IOException("Rust 模型目录服务尚未运行。")
    }
    if ("model-catalog-v1" !in session.capabilities)
        throw IOException("Rust 宿主缺少模型目录服务能力。")
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("模型目录存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .build()
}

internal fun RustPublicServices.sharedUsageLedgerRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.UsageLedgerRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("用量账本存储配置已切换，请重试。")
    if (AuthPreferences.isRemoteEndpoint()) return null
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    val path = request.url.encodedPath
    val allowed = (request.method == "GET" && (path == "/api/usage/list" || path == "/api/usage/get")) ||
        (request.method == "POST" && path == "/api/usage/record") ||
        (request.method == "DELETE" && path == "/api/usage/delete")
    if (!allowed) throw IOException("不支持此用量账本操作。")
    val profile = AgentPersistentStorage.activeProfile(context)
    val session = if (tag.allowColdStart) {
        host(context)
    } else {
        LocalServerManager.activeRustHost() ?: throw IOException("Rust 用量账本服务尚未运行。")
    }
    if ("usage-ledger-v1" !in session.capabilities)
        throw IOException("Rust 宿主缺少用量账本服务能力。")
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("用量账本存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .build()
}

internal fun RustPublicServices.sharedConversationCatalogRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.ConversationCatalogRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("会话目录存储配置已切换，请重试。")
    if (AuthPreferences.isRemoteEndpoint()) return null
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    val path = request.url.encodedPath
    val allowed = (request.method == "GET" && path == "/api/catalog/conversations") ||
        (request.method == "POST" && (path == "/api/catalog/conversations/upsert" || path == "/api/catalog/conversations/mutate"))
    if (!allowed) throw IOException("不支持此会话目录操作。")
    val profile = AgentPersistentStorage.activeProfile(context)
    val session = if (tag.allowColdStart) {
        host(context)
    } else {
        LocalServerManager.activeRustHost() ?: throw IOException("Rust 会话目录服务尚未运行。")
    }
    if ("conversation-catalog-v1" !in session.capabilities)
        throw IOException("Rust 宿主缺少会话目录服务能力。")
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("会话目录存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .build()
}

internal fun RustPublicServices.sharedProtocolAdapterRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.ProtocolAdapterRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("协议适配存储配置已切换，请重试。")
    if (AuthPreferences.isRemoteEndpoint()) return null
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    if (request.method != "POST" || !request.url.encodedPath.startsWith("/api/protocols/"))
        throw IOException("不支持此协议适配操作。")
    val profile = AgentPersistentStorage.activeProfile(context)
    val session = if (tag.allowColdStart) {
        host(context)
    } else {
        LocalServerManager.activeRustHost() ?: throw IOException("Rust 协议适配服务尚未运行。")
    }
    if ("protocols-v1" !in session.capabilities)
        throw IOException("Rust 宿主缺少协议适配服务能力。")
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("协议适配存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .build()
}

internal fun RustPublicServices.sharedTrajectoryRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.TrajectoryRequest,
): Request? {
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("轨迹引擎存储配置已切换，请重试。")
    if (AuthPreferences.isRemoteEndpoint()) return null
    if (!LocalServerManager.rustHostAvailable(context))
        throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
    val path = request.url.encodedPath
    val allowed = (request.method == "GET" && (path == "/api/trajectory/get" || path == "/api/trajectory/metrics")) ||
        (request.method == "POST" && (path == "/api/trajectory/ingest" || path == "/api/trajectory/project" || path == "/api/trajectory/reset"))
    if (!allowed) throw IOException("不支持此轨迹引擎操作。")
    val profile = AgentPersistentStorage.activeProfile(context)
    val session = if (tag.allowColdStart) {
        host(context)
    } else {
        LocalServerManager.activeRustHost() ?: throw IOException("Rust 轨迹引擎服务尚未运行。")
    }
    if ("trajectory-engine-v1" !in session.capabilities)
        throw IOException("Rust 宿主缺少轨迹引擎服务能力。")
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("轨迹引擎存储配置已切换，请重试。")
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    return request.newBuilder().url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .build()
}

internal fun RustPublicServices.memoryRoute(
    context: Context,
    request: Request,
    tag: RustPublicServices.MemoryRequest,
    checkpoint: Boolean = false,
): Request? {
    if (!checkpoint) return sharedMemoryRoute(context, request, tag)
    if (AuthPreferences.isRemoteEndpoint()) {
        if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("历史存储环境已切换，请重新打开页面。")
        return null
    }
    // Bind validation to the very runtime we will use. Do not resolve the currently
    // selected runtime again between validation and acquiring the persistence lease.
    val runtime = persistenceRuntime(context, tag.scope)
        ?: throw IOException("历史存储环境已切换或暂未就绪，请重试。")
    if (!localServicesAvailable(context, runtime))
        throw IOException("当前运行环境或 Rust 持久化服务不可用，请检查本地运行服务。")
    val distro = RuntimeEnvironments.independentDistro(runtime)
    val termux = runtime is RuntimeEnvironment.Termux
    if (!termux && distro == null) throw IOException("当前环境不支持 Rust 历史存储。")
    val operation = request.url.encodedPath.removePrefix(if (checkpoint) "/api/checkpoints/" else "/api/memory/")
    val reads = if (checkpoint) setOf("settings", "project", "projects", "history") else setOf("list", "search", "applied", "history/list", "history/get", "history/export")
    val writes = if (checkpoint) setOf("settings", "project", "turn", "lookup", "bind", "preview", "diff", "delete", "restore") else setOf("context", "sync", "save", "delete", "history/save", "history/delete", "history/clear", "history/import", "undo/preview", "undo")
    if (!(request.method == "GET" && operation in reads || request.method == "POST" && operation in writes))
        throw IOException(if (checkpoint) "此检查点操作尚未开放。" else "此旧版自动记忆操作已停用。")
    if (!runtime.isInstalled) throw IOException("当前 Linux 环境尚未安装。")
    val recallHost = if (!checkpoint && operation == "context")
        LocalServerManager.activeRustHost() ?: throw IOException("记忆服务尚未运行。")
    else null
    if (distro != null) {
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        val home = LinuxSystemBindings.guestIdentity(root, emptyMap()).getValue("HOME")
        if (home != "/root" || !File(root, "root").isDirectory || File(root, "root").canonicalFile != File(root, "root"))
            throw IOException("无法确认独立 Linux 的历史存储目录。")
        LinuxEnvironmentLease.preparePersistenceLease(context, distro)
    } else {
        LinuxEnvironmentLease.prepareTermuxPersistenceLease(context)
    }
    val homeIdentity = persistenceHomeIdentity(context, runtime)
    val environment = distro?.container ?: "termux"
    val session = recallHost ?: host(context)
    if ((if (checkpoint) "checkpoint-runtime-scope-v1" else "memory-runtime-scope-v1") !in session.capabilities) throw IOException("Rust 宿主缺少历史存储绑定能力。")
    if (!isPersistenceScopeCurrent(tag.scope) || !tag.scope.endsWith(":$homeIdentity") || !localServicesAvailable(context, runtime))
        throw IOException("历史存储环境已切换，请重试。")
    if (termux && "termux-persistence-scope-v1" !in session.capabilities) throw IOException("Rust 宿主缺少 Termux 存储能力。")
    if (checkpoint && operation == "restore") {
        if ("checkpoint-restore-idle-v1" !in session.capabilities)
            throw IOException("Rust 宿主缺少安全恢复能力。")
        // Reuse Runtime Core's attested ticket recovery before the request.
        // The Rust worker still takes exclusive leases and checks ownership;
        // this preflight does not authorize a restore or bypass active tasks.
        try {
            LinuxEnvironmentLease.prepareSharedRestore(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IOException("无法确认所有本地执行已结束：${failure.message ?: "请停止任务并重试"}", failure)
        }
    }
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
    val builder = request.newBuilder()
    if (checkpoint) {
        // Keep the legacy guest project identity for storage hashing.
        fun guest(value: String): String = if (termux) projectPath(context, value, false)
            else RuntimeEnvironments.projectPathForRuntime(context, runtime, value)
        if (request.method == "GET") {
            for (key in listOf("path", "project")) request.url.queryParameter(key)?.let { target.setQueryParameter(key, guest(it)) }
        } else {
            val body = request.body ?: throw IOException("缺少检查点请求。")
            if (body.contentLength() > 2 * 1024 * 1024) throw IOException("检查点请求过大。")
            val buffer = Buffer()
            body.writeTo(buffer)
            val json = JSONObject(buffer.readUtf8())
            val key = if (operation == "project") "path" else "project"
            if (json.has(key)) json.put(key, guest(json.getString(key)))
            builder.method(request.method, json.toString().toRequestBody("application/json".toMediaType()))
        }
        if (operation !in setOf("settings", "history", "lookup", "bind")) {
            val generation = try {
                runBlocking(Dispatchers.IO) {
                    val git = runtime.resolveExecutable("git", runtime.homePath)
                    val env = runtime.resolveExecutable("env", runtime.homePath)
                    val overrides = mapOf("GIT_TERMINAL_PROMPT" to "0", "LC_ALL" to "C")
                    val payload = when (runtime) {
                        is RuntimeEnvironment.IndependentLinux -> {
                            val plan = runtime.plan(RuntimeLaunchRequest(listOf(env), runtime.homePath, overrides))
                            JSONObject()
                                .put("argv", JSONArray(listOf(plan.executable) + plan.args.drop(1)))
                                .put("cwd", plan.cwd)
                                .put("env", JSONObject(plan.environment.associate { it.substringBefore('=') to it.substringAfter('=') }))
                                .put("guest_root", LinuxEnvironmentManager.GUEST_PROJECTS)
                        }
                        is RuntimeEnvironment.Termux -> {
                            check(!TermuxProcessEnvironment.isGlibcExecutable(File(git)) &&
                                !TermuxProcessEnvironment.isGlibcExecutable(File(env))) { "请选择 Termux 原生 Git 和 env。" }
                            JSONObject().put("argv", JSONArray(listOf(env)))
                                .put("cwd", runtime.homePath)
                                .put("env", JSONObject(TermuxProcessEnvironment.variables(context) + overrides))
                                .put("guest_root", File(runtime.projectsPath).canonicalPath)
                        }
                        else -> throw IOException("不支持此检查点运行环境。")
                    }
                    session.call("/api/local/checkpoint/git/bind", payload
                        .put("persistence", JSONObject().put("environment", environment)
                            .put("home_identity", homeIdentity).put("git", git))).getString("generation")
                }
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { throw IOException("检查点 Git 环境不可用", e) }
            builder.header("X-Agclio-Git-Generation", generation)
        }
    }
    if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("存储环境已切换，请重新打开页面。")
    return builder.url(target.build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", environment)
        .header("X-Agclio-Persistence-Home-Identity", homeIdentity).build()
}

internal fun RustPublicServices.mcpConfigRoute(context: Context, request: Request): Request {
    val runtime = RuntimeEnvironments.current(context)
    val profile = AgentPersistentStorage.configuredProfile(context)
    val distro = RuntimeEnvironments.independentDistro(runtime)
    val termux = runtime is RuntimeEnvironment.Termux
    if (!runtime.isInstalled || (!termux && distro == null)) {
        throw IOException("当前运行环境不支持本地 MCP 配置。")
    }
    if (termux) LinuxEnvironmentLease.prepareTermuxPersistenceLease(context)
    else LinuxEnvironmentLease.preparePersistenceLease(context, checkNotNull(distro))
    val session = host(context)
    if (AuthPreferences.isRemoteEndpoint() || RuntimeEnvironments.current(context).identity != runtime.identity ||
        AgentPersistentStorage.configuredProfile(context) != profile || !LocalServerManager.isCurrentRustHost(session)) {
        throw IOException("MCP 配置所属运行环境已切换，请刷新。")
    }
    val address = session.baseUrl.toHttpUrl()
    val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port).build()
    return request.newBuilder().url(target)
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
        .header("X-Agclio-Persistence-Environment", "shared:$profile")
        .header("X-Agclio-AGY-MCP-Runtime", runtime.id)
        .build()
}
