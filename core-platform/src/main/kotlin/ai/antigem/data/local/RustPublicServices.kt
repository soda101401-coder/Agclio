package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONArray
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
    ): MemoryMcpEndpoint? = localMemoryMcpEndpointImpl(context, runtimeId, readOnly)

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

    internal fun projectPath(context: Context, input: String, allowRoot: Boolean): String {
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
    fun memoryScope(runtimeId: String? = null): String = memoryScopeImpl(runtimeId)

    /** Cross-environment app-owned shared memory scope, independent of active Linux distro or Termux. */
    fun sharedMemoryScope(): String = sharedMemoryScopeImpl()

    fun isPersistenceScopeCurrent(scope: String): Boolean = isPersistenceScopeCurrentImpl(scope)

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

    fun systemExplorerPath(context: Context, distro: LinuxTerminalRuntime, guestPath: String): String =
        systemExplorerPathImpl(context, distro, guestPath)

    /** Convert session-native paths to the existing file-service namespace, not the Android root.
     * The shared project mount is common; guest HOME/system paths carry the owning distro and identity. */
    fun chatFilePath(context: Context, path: String, runtimeId: String?): String =
        chatFilePathImpl(context, path, runtimeId)

    fun isReadOnlyTermuxPath(path: String): Boolean = isReadOnlyTermuxPathImpl(path)

    /** Explicit local-only request marker, captured before dispatch. */
    fun homeMutationMarker(paths: List<String>): String? = homeMutationMarkerImpl(paths)

    internal fun host(context: Context): RustLocalBridge.Session = try {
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
