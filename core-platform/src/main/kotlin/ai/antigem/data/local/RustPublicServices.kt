package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Explicit compatibility routes for the app's shared local project tree.
 * A guest-private path is not an Android host path. Never forward it by accident.
 */
object RustPublicServices {
    object IdeRequest
    data class EditorRequest(val scope: String)
    object GitRequest
    data class GitConnection(val scope: String)
    fun gitConnectionScope(): String {
        val connection = editorConnectionScope()
        if (AuthPreferences.isRemoteEndpoint()) return connection
        val context = app ?: return "$connection:unavailable"
        val runtime = RuntimeEnvironments.current(context)
        val home = runCatching { persistenceHomeIdentity(context, runtime) }.getOrDefault("unavailable")
        return "$connection:${runtime.id}:$home"
    }

    private fun validateGitConnection(request: Request) {
        val scope = request.tag(GitConnection::class.java) ?: return
        if (scope.scope != gitConnectionScope()) throw IOException("Git 所属连接或运行环境已切换，请刷新仓库。")
    }
    object ExplorerRequest
    data class MemoryRequest(val scope: String)
    data class ConversationRequest(val scope: String)
    data class CheckpointRequest(val scope: String)
    data class MemoryMcpEndpoint(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
    )
    object AttachmentRequest
    @Volatile private var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }

    /** Local public files and Git belong to Rust, regardless of legacy assets.
     * Remote protocol compatibility is selected separately. */
    fun managesLocal(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && localServicesAvailable(context)

    // Persistence callers pass their own runtime rather than implicitly using
    // the currently selected environment. Host admission is shared.
    private fun localServicesAvailable(context: Context, runtime: RuntimeEnvironment? = null): Boolean =
        LocalServerManager.rustHostAvailable(context) &&
            when (val target = runtime ?: RuntimeEnvironments.current(context)) {
                is RuntimeEnvironment.IndependentLinux -> target.isInstalled
                is RuntimeEnvironment.Termux -> target.isInstalled && RustProcessRuntime.packaged(context)
                else -> false
            }

    fun active(): Boolean = app?.let(::managesLocal) == true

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
    ): MemoryMcpEndpoint? {
        if (AuthPreferences.isRemoteEndpoint()) return null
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
            }
            return MemoryMcpEndpoint(
                url = session.baseUrl.trimEnd('/') + "/api/mcp/memory",
                headers = headers,
            )
        }
        val fallbackHeaders = if (readOnly) mapOf("X-Agclio-Memory-Access" to "read-only") else emptyMap()
        return MemoryMcpEndpoint(
            url = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/mcp/memory",
            headers = fallbackHeaders,
        )
    }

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
        return root + "/.antigem/uploads/" + id
    }

    private val reads = setOf("/api/health", "/api/projects", "/api/tree", "/api/file/read", "/api/fs/browse", "/api/search")
    private val writes = setOf("/api/projects/add", "/api/projects/remove", "/api/projects/create",
        "/api/file/save", "/api/file/patch", "/api/file/create", "/api/file/delete", "/api/file/rename", "/api/file/copy", "/api/fs/mkdir")

    private fun projectPath(context: Context, input: String, allowRoot: Boolean): String {
        val root = File(context.filesDir.canonicalFile, "home/projects")
        if (root.canonicalFile != root) throw IOException("共享项目目录已被重定向。")
        val mapped = RuntimeEnvironments.hostProjectPath(context, input)
        val file = File(mapped)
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

    /** Public history is scoped to the selected environment, not an Agent account.
     * Capture selection before opening an editor; never route a stale editor to a new store. */
    fun memoryScope(runtimeId: String? = null): String {
        val context = app
        val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        if (AuthPreferences.isRemoteEndpoint()) return if (runtimeId == null) "remote:$endpoint" else "unavailable"
        val runtime = context?.let {
            if (runtimeId == null) RuntimeEnvironments.current(it) else RuntimeEnvironments.byId(it, runtimeId)
        }
        val rust = context != null && runtime != null && localServicesAvailable(context, runtime)
        val identity = if (rust && context != null && runtime != null)
            runCatching { persistenceHomeIdentity(context, runtime) }.getOrDefault("unavailable")
        else ""
        val scope = "local:$endpoint:${runtime?.id.orEmpty()}:$rust:$identity"
        return if (runtimeId == null) scope else "session:$scope"
    }

    // A settings page remains selection-bound. A session request instead carries
    // the exact runtime and HOME identity captured by its caller.
    private fun persistenceRuntime(context: Context, scope: String): RuntimeEnvironment? {
        if (!scope.startsWith("session:")) return RuntimeEnvironments.current(context)
            .takeIf { scope == memoryScope() }
        if (AuthPreferences.isRemoteEndpoint()) return null
        val prefix = "session:local:" + AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + ":"
        if (!scope.startsWith(prefix)) return null
        val id = scope.removePrefix(prefix).substringBeforeLast(':').substringBeforeLast(':').substringBeforeLast(':')
        val runtime = RuntimeEnvironments.byId(context, id) ?: return null
        return runtime.takeIf { localServicesAvailable(context, it) &&
            scope == memoryScope(it.id) && !scope.endsWith(":unavailable") }
    }

    /** Cross-environment app-owned shared memory scope, independent of active Linux distro or Termux. */
    fun sharedMemoryScope(): String {
        val context = app
        val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        if (AuthPreferences.isRemoteEndpoint()) return "remote:$endpoint"
        if (context != null && LocalServerManager.rustHostAvailable(context)) {
            val profile = AgentPersistentStorage.activeProfile(context)
            return "shared-local:$endpoint:$profile"
        }
        return memoryScope()
    }

    fun isPersistenceScopeCurrent(scope: String): Boolean {
        if (scope.startsWith("shared-local:")) return scope == sharedMemoryScope()
        if (!scope.startsWith("session:")) return scope == memoryScope()
        val context = app ?: return false
        return persistenceRuntime(context, scope) != null
    }

    private fun persistenceHomeIdentity(context: Context, runtime: RuntimeEnvironment): String {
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

    suspend fun restoreArchive(context: Context, kind: String, args: List<String>): LocalCommandResult =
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

    private fun sharedMemoryRoute(context: Context, request: Request, tag: MemoryRequest): Request? {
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
        return request.newBuilder().url(target.build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1")
            .header("X-Agclio-Persistence-Environment", "shared:$profile")
            .header("X-Agclio-Persistence-Home-Identity", homeIdentity).build()
    }

    private fun sharedConversationsRoute(context: Context, request: Request, tag: ConversationRequest): Request? {
        if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("历史存储配置已切换，请重试。")
        if (AuthPreferences.isRemoteEndpoint()) return null
        if (!LocalServerManager.rustHostAvailable(context))
            throw IOException("当前 Rust 持久化服务不可用，请检查本地运行服务。")
        val operation = request.url.encodedPath.removePrefix("/api/conversations/")
        val reads = setOf("list", "get")
        val writes = setOf("upsert", "handoff", "delete")
        if (!(request.method == "GET" && operation in reads || request.method == "POST" && operation in writes))
            throw IOException("不支持此统一历史操作。")
        val profile = AgentPersistentStorage.activeProfile(context)
        AgentPersistentStorage.hostConversationsDir(context, profile)
        val session = host(context)
        if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("历史存储配置已切换，请重试。")
        val address = session.baseUrl.toHttpUrl()
        val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
        return request.newBuilder().url(target.build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1")
            .header("X-Agclio-Persistence-Environment", "shared:$profile")
            .build()
    }

    private fun memoryRoute(context: Context, request: Request, tag: MemoryRequest, checkpoint: Boolean = false): Request? {
        if (!checkpoint) return sharedMemoryRoute(context, request, tag)
        if (!isPersistenceScopeCurrent(tag.scope)) throw IOException("历史存储环境已切换，请重新打开页面。")
        if (AuthPreferences.isRemoteEndpoint()) return null
        val runtime = persistenceRuntime(context, tag.scope)
            ?: throw IOException("历史存储所属运行环境不可用。")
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

    private fun validateEditorConnection(request: Request) {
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
        val memory = request.tag(MemoryRequest::class.java) ?: cp?.let { MemoryRequest(it.scope) }
        if (!ide && !git && !explorer && !attachment && !publicFile && !rawFile && memory == null && conversation == null) return null
        val context = app ?: if (memory != null || conversation != null || request.header("X-Agclio-Home-Mutation") != null ||
            (request.tag(EditorRequest::class.java) != null && !AuthPreferences.isRemoteEndpoint()))
            throw IOException("本地存储尚未初始化。") else return null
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
            val maxBody = if (path in setOf("/api/file/save", "/api/file/patch")) 32L * 1024 * 1024 else 2L * 1024 * 1024
            if (body.contentLength() > maxBody) throw IOException("请求内容过大。")
            val buffer = Buffer()
            body.writeTo(buffer)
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
            builder.method(request.method, payload.toString().toRequestBody("application/json".toMediaType()))
        }
        val session = host(context)
        validateEditorConnection(request)
        val host = session.baseUrl.toHttpUrl()
        return builder.url(target.scheme(host.scheme).host(host.host).port(host.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").build()
    }

    private fun mcpConfigRoute(context: Context, request: Request): Request {
        val runtime = RuntimeEnvironments.current(context)
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val termux = runtime is RuntimeEnvironment.Termux
        if (!termux && distro == null) throw IOException("当前环境不支持本地 MCP 配置。")
        if (!runtime.isInstalled) throw IOException("当前运行环境尚未安装。")
        if (distro != null) {
            LinuxEnvironmentLease.preparePersistenceLease(context, distro)
        } else {
            LinuxEnvironmentLease.prepareTermuxPersistenceLease(context)
        }
        val homeIdentity = persistenceHomeIdentity(context, runtime)
        val environment = distro?.container ?: "termux"
        val session = host(context)
        val address = session.baseUrl.toHttpUrl()
        val target = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port).build()
        return request.newBuilder().url(target)
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1")
            .header("X-Agclio-Persistence-Environment", environment)
            .header("X-Agclio-Persistence-Home-Identity", homeIdentity)
            .build()
    }

    private fun attachmentRoute(context: Context, request: Request): Request? {
        val path = request.url.encodedPath
        val builder = request.newBuilder()
        if (request.method == "POST" && path == "/api/upload") {
            val body = request.body ?: throw IOException("缺少附件请求。")
            if (body.contentLength() > 24L * 1024 * 1024) throw IOException("附件过大。")
            val buffer = Buffer()
            body.writeTo(buffer)
            val payload = try { JSONObject(buffer.readUtf8()) } catch (e: Exception) {
                throw IOException("无效附件请求。", e)
            }
            val project = payload.optString("projectPath")
            if (project.isNotBlank()) payload.put("projectPath", projectPath(context, project, true))
            builder.post(payload.toString().toRequestBody("application/json".toMediaType()))
        } else if (request.method !in setOf("GET", "HEAD") ||
            !(path.startsWith("/attachments/project/") || path.startsWith("/artifacts/"))) return null
        val session = host(context)
        val address = session.baseUrl.toHttpUrl()
        return builder.url(request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").build()
    }

    /** Only the current local guest may open these read-only explorer scopes.
     * Guest symlinks are not mapped to host paths; use the terminal for them. */
    private val guestSystemScopes = mapOf("/etc" to "etc", "/var/log" to "logs",
        "/etc/apt" to "apt", "/etc/apk" to "apk", "/etc/yum.repos.d" to "rpm",
        "/root/.config" to "config", "/opt/agclio" to "tools")

    private fun guestRootIdentity(context: Context, runtime: RuntimeEnvironment.IndependentLinux): String {
        val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).absoluteFile
        require(root.canonicalFile == root && root.isDirectory) { "Guest rootfs unavailable" }
        val stat = android.system.Os.stat(root.absolutePath)
        return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
    }

    fun systemExplorerPath(context: Context, distro: LinuxTerminalRuntime, guestPath: String): String {
        require(!AuthPreferences.isRemoteEndpoint() && managesLocal(context)) { "本地文件服务暂不可用" }
        val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux
            ?: error("Select the independent Linux environment first")
        require(runtime.distro == distro && runtime.isInstalled) { "Select this distribution in runtime settings first" }
        return guestExplorerPath(context, runtime, guestPath)
    }

    private fun guestExplorerPath(context: Context, runtime: RuntimeEnvironment.IndependentLinux, guestPath: String): String {
        require(!AuthPreferences.isRemoteEndpoint() && localServicesAvailable(context, runtime)) { "本地文件服务暂不可用" }
        val distro = runtime.distro
        LinuxEnvironmentLease.use(context, distro).use {
            val base = "/@agclio-guest/" + distro.container + "/" + persistenceHomeIdentity(context, runtime)
            if (guestPath == "/root") return base + "/root"
            val scope = requireNotNull(guestSystemScopes[guestPath]) { "当前文件服务不支持访问此目录" }
            val root = LinuxEnvironmentManager.rootfs(context, distro).absoluteFile
            val target = File(root, guestPath.removePrefix("/"))
            require(target.canonicalFile == target && target.isDirectory) { "目录不存在或为符号链接，请在终端中打开" }
            return base + "/system/" + guestRootIdentity(context, runtime) + "/" + scope
        }
    }

    /** Convert session-native paths to the existing file-service namespace, not the Android root.
     * The shared project mount is common; guest HOME/system paths carry the owning distro and identity. */
    fun chatFilePath(context: Context, path: String, runtimeId: String?): String {
        if (AuthPreferences.isRemoteEndpoint()) throw IOException("会话所属本地连接已切换。")
        if (path.startsWith("/@agclio-guest/")) return path
        val cleanInput = if (path.startsWith("/") && !path.split('/').any { it == ".." }) {
            File(path).toPath().normalize().toString()
        } else path
        val mapped = RuntimeEnvironments.hostProjectPath(context, cleanInput)
        val projectRoot = LocalEnvironmentManager.getProjectsDir(context).absoluteFile.toPath()
        val canonicalProjectRoot = projectRoot.toFile().canonicalFile.toPath()
        val candidate = File(mapped).toPath()
        if (candidate.isAbsolute && candidate == candidate.normalize() &&
            (candidate.startsWith(projectRoot) || candidate.startsWith(canonicalProjectRoot))) return mapped
        // Direct readable Android local files (phone storage, app cache/attachments) open directly via FileProbe.
        if (candidate.isAbsolute && candidate == candidate.normalize() &&
            (mapped.startsWith("/storage/") || mapped.startsWith("/sdcard/") ||
                candidate.startsWith(context.cacheDir.absoluteFile.toPath()) ||
                candidate.startsWith(context.cacheDir.canonicalFile.toPath()) ||
                candidate.startsWith(context.filesDir.absoluteFile.toPath()) ||
                candidate.startsWith(context.filesDir.canonicalFile.toPath()))
        ) {
            val directFile = File(mapped)
            if (directFile.exists() && directFile.canRead()) return mapped
        }
        val runtime = (runtimeId?.let { RuntimeEnvironments.byId(context, it) }
            ?: RuntimeEnvironments.current(context).takeIf { it.isInstalled })
            ?: throw IOException("无法确认文件所属会话的运行环境。")
        if (!runtime.isInstalled) throw IOException("会话所属运行环境尚未安装。")
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        if (linux == null) {
            if (runtime.id != RuntimeEnvironments.current(context).id)
                throw IOException("请切换到会话所属环境后打开私有文件。")
            return cleanInput
        }
        if (cleanInput == "/workspace" || cleanInput.startsWith("/workspace/")) {
            val hostWorkspaceFile = RuntimeEnvironments.guestHostFile(context, linux, cleanInput)
            if (hostWorkspaceFile != null) {
                val hostPath = hostWorkspaceFile.absolutePath
                val hostCandidate = hostWorkspaceFile.toPath().normalize()
                if (hostCandidate.startsWith(projectRoot) || hostCandidate.startsWith(canonicalProjectRoot)) {
                    return hostPath
                }
                if (hostWorkspaceFile.exists() && hostWorkspaceFile.canRead()) return hostPath
            }
        }
        // HOME has the existing editable scope; system scopes retain their read-only policy.
        val root = linux.homePath.takeIf { cleanInput == it || cleanInput.startsWith(it + "/") }
            ?: guestSystemScopes.keys.filter { cleanInput == it || cleanInput.startsWith(it + "/") }.maxByOrNull { it.length }
            ?: throw IOException("此 Linux 路径不在现有文件服务范围内，请在会话终端打开。")
        return guestExplorerPath(context, linux, root) + cleanInput.removePrefix(root)
    }

    private fun guestRuntime(context: Context, input: String?): RuntimeEnvironment.IndependentLinux? {
        if (input == null || !input.startsWith("/@agclio-guest/"))
            return RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux
        val container = input.removePrefix("/@agclio-guest/").substringBefore('/')
        val distro = LinuxTerminalRuntime.entries.firstOrNull { it.container == container } ?: return null
        return RuntimeEnvironments.byId(context, "app:linux:${distro.container}") as? RuntimeEnvironment.IndependentLinux
    }

    private fun guestExplorerRoute(context: Context, request: Request, operation: String, input: String?): Request {
        val runtime = guestRuntime(context, input) ?: throw IOException("Linux 文件所属环境不可用。")
        if (!localServicesAvailable(context, runtime)) throw IOException("Linux 文件所属环境或 Rust 服务不可用。")
        val identity = persistenceHomeIdentity(context, runtime)
        val base = "/@agclio-guest/" + runtime.distro.container + "/" + identity
        val rootIdentity = if (input?.startsWith(base + "/system/") == true) guestRootIdentity(context, runtime) else null
        val systemBase = rootIdentity?.let { base + "/system/" + it + "/" }
        val systemScope = systemBase?.let { prefix ->
            require(input != null && input.startsWith(prefix)) { "Linux 运行环境已变化，请重新打开文件管理器" }
            input.removePrefix(prefix).substringBefore('/').also { require(it in guestSystemScopes.values) }
        }
        val prefix = if (systemScope != null) systemBase + systemScope else base + "/root"
        if (operation != "roots" && (input == null || input != prefix && !input.startsWith(prefix + "/"))) {
            throw IOException("Linux 文件所属环境已切换，请重新打开文件管理器。")
        }
        val mutation = request.method == "POST" && (operation in homeMutations || operation == "upload") && systemScope == null
        if (!mutation && (request.method !in setOf("GET","HEAD") || operation !in setOf("roots","browse","stat","search","raw","archive-list","ide-read","ide-tree","ide-search")))
            throw IOException("此 Linux 文件范围不支持该操作。")
        LinuxEnvironmentLease.preparePersistenceLease(context, runtime.distro)
        val session = host(context)
        validateEditorConnection(request)
        if (AuthPreferences.isRemoteEndpoint() || guestRuntime(context, input)?.identity != runtime.identity ||
            persistenceHomeIdentity(context, runtime) != identity || !localServicesAvailable(context, runtime) ||
            (rootIdentity != null && guestRootIdentity(context, runtime) != rootIdentity))
            throw IOException("Linux 文件所属环境已变化。")
        val address = session.baseUrl.toHttpUrl()
        val url = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
            .encodedPath("/api/fs/guest/" + operation).removeAllQueryParameters("dir")
        if (input != null) url.setQueryParameter("path", input)
        val builder = request.newBuilder().url(url.build()).removeHeader("Host")
            .removeHeader(AuthPreferences.currentFramedHeader).removeHeader("Authorization").removeHeader("Cookie")
            .removeHeader("X-Agclio-Guest-System-Scope").removeHeader("X-Agclio-Guest-Root-Identity")
            .header(session.authHeaderName, "1")
            .header("X-Agclio-Persistence-Environment", runtime.distro.container)
            .header("X-Agclio-Persistence-Home-Identity", identity)
        if (systemScope != null) builder.header("X-Agclio-Guest-System-Scope", systemScope)
            .header("X-Agclio-Guest-Root-Identity", checkNotNull(rootIdentity))
        return builder.build()
    }

    private fun termuxHomeRoot(context: Context): File {
        val root = File(context.filesDir.canonicalFile, "home")
        if (root.canonicalFile != root || !root.isDirectory) throw IOException("Termux HOME 不可用。")
        return root
    }

    // Lexical mapping only; the Rust reader independently checks every
    // component using directory descriptors, without following symlinks.
    private fun termuxHomePath(context: Context, input: String): String {
        val root = termuxHomeRoot(context).toPath()
        val configured = LocalEnvironmentManager.getHomeDir(context).absoluteFile.toPath()
        val expanded = when {
            input == "~" -> root.toString()
            input.startsWith("~/") -> root.resolve(input.removePrefix("~/")).toString()
            else -> input
        }
        val path = File(expanded).toPath()
        if (!path.isAbsolute || path.normalize() != path) throw IOException("无效 Termux 路径。")
        val relative = when {
            path.startsWith(configured) -> configured.relativize(path)
            path.startsWith(root) -> root.relativize(path)
            else -> throw IOException("此路径不属于 Termux HOME。")
        }
        return root.resolve(relative).toString()
    }

    fun isReadOnlyTermuxPath(path: String): Boolean {
        val context = app ?: return false
        if (!managesLocal(context) || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux) return false
        return runCatching {
            val candidate = File(termuxHomePath(context, path)).toPath()
            !candidate.startsWith(LocalEnvironmentManager.getProjectsDir(context).canonicalFile.toPath())
        }.getOrDefault(false)
    }

    private fun termuxHomeRoute(context: Context, request: Request, operation: String, input: String?, marker: String? = null): Request {
        val mutation = request.method == "POST" && (operation in homeMutations || operation == "upload")
        if (!mutation && (request.method !in setOf("GET","HEAD") || operation !in setOf("roots","browse","stat","search","raw","archive-list","ide-read","ide-tree","ide-search")))
            throw IOException("此 Termux 文件范围不支持该操作。")
        val root = termuxHomeRoot(context)
        fun identity(): String {
            val stat = android.system.Os.stat(root.absolutePath)
            return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
        }
        val before = identity()
        if (marker != null && marker != "termux:$before") throw IOException("Termux HOME 已被替换。")
        val mapped = input?.let { termuxHomePath(context, it) }
        val session = host(context)
        validateEditorConnection(request)
        if (!managesLocal(context) || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
            termuxHomeRoot(context) != root || identity() != before) throw IOException("Termux 环境已切换。")
        val address = session.baseUrl.toHttpUrl()
        val url = request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port)
            .encodedPath("/api/fs/termux/" + operation).removeAllQueryParameters("dir")
        if (mapped != null) url.setQueryParameter("path", mapped)
        return request.newBuilder().url(url.build()).removeHeader("Host")
            .removeHeader(AuthPreferences.currentFramedHeader).removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").header("X-Agclio-Termux-Home-Identity", before).build()
    }

    private val homeMutations = setOf("new", "rename", "chmod", "delete", "transfer", "compress", "extract", "ide-save", "ide-patch", "ide-create", "ide-delete", "ide-rename", "ide-copy")

    // Recognize only absolute paths under this application's native HOME.
    // Classification must not depend on the currently selected environment:
    // stale local paths must never be sent to a remote bridge.
    private fun isAbsolutePrivateTermuxPath(context: Context, input: String): Boolean = runCatching {
        val path = File(input).toPath()
        if (!path.isAbsolute) return@runCatching false
        val root = File(context.filesDir.canonicalFile, "home").toPath()
        val configured = LocalEnvironmentManager.getHomeDir(context).absoluteFile.toPath()
        val relative = when {
            path.startsWith(root) -> root.relativize(path)
            path.startsWith(configured) -> configured.relativize(path)
            else -> return@runCatching false
        }
        val candidate = root.resolve(relative)
        !candidate.startsWith(LocalEnvironmentManager.getProjectsDir(context).canonicalFile.toPath()) &&
            !candidate.startsWith(root.resolve("projects"))
    }.getOrDefault(false)

    private fun termuxIdentity(context: Context): String {
        val stat = android.system.Os.stat(termuxHomeRoot(context).absolutePath)
        return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
    }

    private fun validateTermuxMarker(context: Context, marker: String) {
        if (!marker.startsWith("termux:") || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
            !managesLocal(context) || marker != "termux:" + termuxIdentity(context))
            throw IOException("Termux HOME 所属环境已切换，请重新打开文件管理器。")
    }

    /** Explicit local-only request marker, captured before dispatch. */
    fun homeMutationMarker(paths: List<String>): String? {
        if (paths.any { it.startsWith("/@agclio-guest/") }) return "guest"
        val context = app ?: return null
        if (paths.any { isAbsolutePrivateTermuxPath(context, it) || isReadOnlyTermuxPath(it) })
            return "termux:" + runCatching { termuxIdentity(context) }.getOrDefault("unavailable")
        return null
    }

    private fun scopedHomeMutation(context: Context, request: Request, operation: String, marker: String): Request {
        if (operation !in homeMutations) throw IOException("此 HOME 操作尚不支持。")
        val body = request.body ?: throw IOException("缺少文件操作参数。")
        if (body.contentLength() > (if (operation in setOf("ide-save", "ide-patch")) 32L * 1024 * 1024 else 2L * 1024 * 1024)) throw IOException("请求内容过大。")
        val buffer = Buffer()
        body.writeTo(buffer)
        val payload = JSONObject(buffer.readUtf8())
        var homeInput: String? = null
        fun map(input: String, allowRoot: Boolean = false): String {
            val home = if (marker == "guest") {
                input.takeIf { it.startsWith("/@agclio-guest/") }
            } else if (marker.startsWith("termux:") && isReadOnlyTermuxPath(input)) {
                termuxHomePath(context, input)
            } else null
            if (home != null) {
                if (homeInput == null) homeInput = home
                return home
            }
            if (operation == "transfer" && !input.startsWith("/@agclio-guest/"))
                return projectPath(context, input, allowRoot)
            throw IOException("HOME 所属环境已切换，或文件不属于此范围。")
        }
        fun mapField(key: String): String = map(payload.getString(key), key == "targetDir").also { payload.put(key, it) }
        fun mapArray(key: String): String {
            val paths = payload.getJSONArray(key)
            if (paths.length() == 0) throw IOException("未选择文件。")
            val mapped = (0 until paths.length()).map { map(paths.getString(it)) }
            payload.put(key, JSONArray(mapped))
            return mapped.first()
        }
        when (operation) {
            "delete" -> mapArray("paths")
            "transfer" -> mapArray("sources").also { mapField("targetDir") }
            "compress" -> mapArray("sources").also { mapField("target") }
            "extract" -> mapField("path").also {
                if (payload.optString("targetDir").isNotBlank()) mapField("targetDir")
            }
            "new" -> mapField("dir")
            "ide-rename" -> mapField("path").also { mapField("newPath") }
            "ide-copy" -> mapField("sourcePath").also { mapField("targetPath") }
            "ide-create" -> mapField("path").also {
                if (request.url.encodedPath == "/api/fs/mkdir") payload.put("isDir", true)
            }
            else -> mapField("path")
        }
        val input = homeInput ?: throw IOException("缺少 HOME 路径。")
        val mapped = request.newBuilder().removeHeader("X-Agclio-Home-Mutation")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        return if (marker == "guest") guestExplorerRoute(context, mapped, operation, input)
        else {
            validateTermuxMarker(context, marker)
            termuxHomeRoute(context, mapped, operation, input, marker)
        }
    }

    private fun explorerRoute(context: Context, request: Request): Request? {
        val path = request.url.encodedPath
        val inputPath = request.url.queryParameter("dir") ?: request.url.queryParameter("path")
        val homeMarker = request.header("X-Agclio-Home-Mutation")
        if (homeMarker != null && path == "/api/fs/upload" && request.method == "POST") {
            val input = inputPath ?: throw IOException("缺少上传路径。")
            val clean = request.newBuilder().removeHeader("X-Agclio-Home-Mutation").build()
            return when {
                homeMarker == "guest" -> guestExplorerRoute(context, clean, "upload", input)
                homeMarker.startsWith("termux:") -> {
                    if (!isReadOnlyTermuxPath(input)) throw IOException("Termux HOME 环境已切换。")
                    termuxHomeRoute(context, clean, "upload", input, homeMarker)
                }
                else -> throw IOException("无效 HOME 范围。")
            }
        }
        if (homeMarker != null && request.method == "POST") return scopedHomeMutation(context, request, path.removePrefix("/api/fs/"), homeMarker)
        if (request.method in setOf("GET", "HEAD") &&
            (inputPath?.startsWith("/@agclio-guest/") == true ||
                path == "/api/fs/roots" && RuntimeEnvironments.current(context).let {
                    it is RuntimeEnvironment.IndependentLinux && it.isInstalled
                })) {
            return guestExplorerRoute(context, request, path.removePrefix("/api/fs/").replace("archive/list", "archive-list"), inputPath)
        }
        if (RuntimeEnvironments.current(context) is RuntimeEnvironment.Termux &&
            request.method in setOf("GET","HEAD") &&
            (path == "/api/fs/roots" && RuntimeEnvironments.current(context).isInstalled ||
                inputPath != null && inputPath != "~" && isReadOnlyTermuxPath(inputPath))) {
            return termuxHomeRoute(context, request, path.removePrefix("/api/fs/").replace("archive/list", "archive-list"), inputPath, homeMarker)
        }
        if (homeMarker != null) throw IOException("HOME 所属范围已切换。")
        val reads = setOf("/api/fs/roots", "/api/fs/browse", "/api/fs/stat", "/api/fs/search", "/api/fs/raw", "/api/fs/archive/list")
        val writes = setOf("/api/fs/new", "/api/fs/rename", "/api/fs/chmod", "/api/fs/delete", "/api/fs/transfer", "/api/fs/compress", "/api/fs/extract")
        val jsonWrite = request.method == "POST" && path in writes
        if (!(request.method in setOf("GET", "HEAD") && path in reads || request.method == "POST" && path == "/api/fs/upload" || jsonWrite)) return null
        val target = request.url.newBuilder()
        val builder = request.newBuilder()
        val root = LocalEnvironmentManager.getProjectsDir(context).canonicalPath
        if (jsonWrite) {
            val body = request.body ?: throw IOException("缺少文件操作参数。")
            if (body.contentLength() > 2 * 1024 * 1024) throw IOException("请求内容过大。")
            val buffer = Buffer()
            body.writeTo(buffer)
            val payload = try { JSONObject(buffer.readUtf8()) } catch (e: Exception) {
                throw IOException("无效文件操作参数。", e)
            }
            when (path) {
                "/api/fs/new" -> payload.put("dir", projectPath(context, payload.getString("dir"), true))
                "/api/fs/transfer" -> {
                    val sources = payload.getJSONArray("sources")
                    payload.put("sources", JSONArray((0 until sources.length()).map { projectPath(context, sources.getString(it), false) }))
                    payload.put("targetDir", projectPath(context, payload.getString("targetDir"), true))
                }
                "/api/fs/compress" -> {
                    val sources = payload.getJSONArray("sources")
                    payload.put("sources", JSONArray((0 until sources.length()).map { projectPath(context, sources.getString(it), false) }))
                    payload.put("target", projectPath(context, payload.getString("target"), false))
                }
                "/api/fs/extract" -> {
                    payload.put("path", projectPath(context, payload.getString("path"), false))
                    val targetDir = payload.optString("targetDir")
                    if (targetDir.isNotBlank()) payload.put("targetDir", projectPath(context, targetDir, true))
                }
                "/api/fs/delete" -> {
                    val paths = payload.getJSONArray("paths")
                    payload.put("paths", JSONArray((0 until paths.length()).map { projectPath(context, paths.getString(it), false) }))
                }
                else -> payload.put("path", projectPath(context, payload.getString("path"), false))
            }
            builder.method(request.method, payload.toString().toRequestBody("application/json".toMediaType()))
        } else if (path != "/api/fs/roots") {
            val isDirectory = path in setOf("/api/fs/browse", "/api/fs/search")
            val input = request.url.queryParameter("dir") ?: request.url.queryParameter("path")
            val value = if (isDirectory && (input.isNullOrBlank() || input == "~")) root else input
                ?: throw IOException("缺少文件路径。")
            target.removeAllQueryParameters("dir").setQueryParameter("path", projectPath(context, value, isDirectory || path == "/api/fs/stat"))
        }
        val session = host(context)
        val address = session.baseUrl.toHttpUrl()
        // Binary RequestBody is left untouched; only JSON operations are mapped.
        return builder.url(target.scheme(address.scheme).host(address.host).port(address.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").build()
    }

    private fun host(context: Context): RustLocalBridge.Session = try {
        runBlocking { LocalServerManager.ensureRustHost(context) }
    } catch (e: CancellationException) { throw e }
      catch (e: Exception) { throw IOException(e.message ?: "Rust 公共服务不可用", e) }

    private val gitReads = setOf("status", "config", "branches", "diff", "log",
        "commit/details", "commit/diff", "commit/content")
    private val gitWrites = setOf("init", "config", "checkout", "branch/create", "stage", "unstage", "discard",
        "commit", "push", "pull", "stash", "stash/pop")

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
            json.put("project", gitProjectPath(context, json.optString("project")))
            builder.method(request.method, json.toString().toRequestBody("application/json".toMediaType()))
        }
        // Both environments use the same Rust Git request generation and
        // process supervisor. Only the launch prefix and project mapping vary.
        val binding = try {
            runBlocking(Dispatchers.IO) {
                val runtime = RuntimeEnvironments.current(context)
                check(runtime.isInstalled && runtime.supportsStdio)
                val identity = runtime.identity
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
                val session = LocalServerManager.ensureRustHost(context)
                check("git-runtime-binding" in session.capabilities) { "Rust 宿主缺少 Git 运行绑定能力。" }
                check(managesLocal(context) && RuntimeEnvironments.current(context).identity == identity) {
                    "运行环境已切换，请重试。"
                }
                validateGitConnection(request)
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
