package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

private val jsonMediaType = "application/json".toMediaType()

private fun Request.Builder.forwardToLocalFileService(
    target: HttpUrl.Builder,
    session: RustLocalBridge.Session,
): Request.Builder {
    val address = session.baseUrl.toHttpUrl()
    return url(target.scheme(address.scheme).host(address.host).port(address.port).build())
        .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
        .removeHeader("Authorization").removeHeader("Cookie")
        .header(session.authHeaderName, "1")
}

/** Only the current local guest may open these read-only explorer scopes.
 * Guest symlinks are not mapped to host paths; use the terminal for them. */
private val guestSystemScopes = mapOf("/etc" to "etc", "/var/log" to "logs",
    "/etc/apt" to "apt", "/etc/apk" to "apk", "/etc/yum.repos.d" to "rpm",
    "/root/.config" to "config", "/opt/agclio" to "tools")

private fun guestPathPrefix(runtime: RuntimeEnvironment.IndependentLinux, homeIdentity: String): String =
    "/@agclio-guest/" + runtime.distro.container + "/" + homeIdentity

private fun guestRootIdentity(context: Context, runtime: RuntimeEnvironment.IndependentLinux): String {
    val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).absoluteFile
    require(root.canonicalFile == root && root.isDirectory) { "Guest rootfs unavailable" }
    return statFileIdentity(root)
}

internal fun RustPublicServices.systemExplorerPathImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    guestPath: String,
): String {
    require(!AuthPreferences.isRemoteEndpoint() && managesLocal(context)) { "本地文件服务暂不可用" }
    val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux
        ?: error("Select the independent Linux environment first")
    require(runtime.distro == distro && runtime.isInstalled) { "Select this distribution in runtime settings first" }
    return guestExplorerPath(context, runtime, guestPath)
}

private fun RustPublicServices.guestExplorerPath(
    context: Context,
    runtime: RuntimeEnvironment.IndependentLinux,
    guestPath: String,
): String {
    require(!AuthPreferences.isRemoteEndpoint() && localServicesAvailable(context, runtime)) { "本地文件服务暂不可用" }
    val distro = runtime.distro
    LinuxEnvironmentLease.use(context, distro).use {
        val base = guestPathPrefix(runtime, persistenceHomeIdentity(context, runtime))
        if (guestPath == "/root") return base + "/root"
        val scope = requireNotNull(guestSystemScopes[guestPath]) { "当前文件服务不支持访问此目录" }
        val root = LinuxEnvironmentManager.rootfs(context, distro).absoluteFile
        val target = File(root, guestPath.removePrefix("/"))
        require(target.canonicalFile == target && target.isDirectory) { "目录不存在或为符号链接，请在终端中打开" }
        return base + "/system/" + guestRootIdentity(context, runtime) + "/" + scope
    }
}

internal fun RustPublicServices.chatFilePathImpl(context: Context, path: String, runtimeId: String?): String {
    if (AuthPreferences.isRemoteEndpoint()) throw IOException("会话所属本地连接已切换。")
    if (!path.startsWith("/") || ".." in path.split('/') || '\u0000' in path)
        throw IOException("无法确定文件位置，请使用完整路径。")
    val cleanInput = File(path).toPath().normalize().toString()
    val mapped = RuntimeEnvironments.hostProjectPath(context, cleanInput)
    val file = File(mapped)
    val projects = LocalEnvironmentManager.getProjectsDir(context).absoluteFile
    if (file.toPath().startsWith(projects.toPath()) || file.toPath().startsWith(projects.canonicalFile.toPath()))
        return checkedProjectPath(context, file, allowRoot = true)
    chatPhoneFile(file)?.let { return it }
    if (isChatDirectFile(file, context.filesDir, context.cacheDir)) return mapped

    val runtime = runtimeId?.let { RuntimeEnvironments.byId(context, it) }
        ?: throw IOException("无法确认文件所属环境，请重新连接原会话后再打开。")
    if (!runtime.isInstalled) throw IOException("会话所属运行环境尚未安装。")
    val linux = runtime as? RuntimeEnvironment.IndependentLinux
    if (linux == null) {
        if (runtime.id != RuntimeEnvironments.current(context).id || runtime !is RuntimeEnvironment.Termux)
            throw IOException("请切换到会话所属环境后打开私有文件。")
        return termuxHomePath(context, cleanInput)
    }
    if (RuntimePrimaryStorage.isGuestPath(cleanInput))
        return chatPrimaryStorageFile(cleanInput, RuntimePrimaryStorage.authorized(context))
    if (cleanInput.startsWith("/@agclio-guest/")) {
        val owner = guestPathPrefix(linux, persistenceHomeIdentity(context, linux)) + "/"
        if (!cleanInput.startsWith(owner)) throw IOException("文件不属于当前会话，请切回原会话后打开。")
        return cleanInput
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

internal fun RustPublicServices.guestExplorerRoute(
    context: Context,
    request: Request,
    operation: String,
    input: String?,
): Request {
    val runtime = guestRuntime(context, input) ?: throw IOException("Linux 文件所属环境不可用。")
    if (!localServicesAvailable(context, runtime)) throw IOException("Linux 文件所属环境或 Rust 服务不可用。")
    val identity = persistenceHomeIdentity(context, runtime)
    val base = guestPathPrefix(runtime, identity)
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
    if (!mutation && (request.method !in homeReadMethods || operation !in homeReadOperations))
        throw IOException("此 Linux 文件范围不支持该操作。")
    LinuxEnvironmentLease.preparePersistenceLease(context, runtime.distro)
    val session = host(context)
    validateEditorConnection(request)
    if (AuthPreferences.isRemoteEndpoint() || guestRuntime(context, input)?.identity != runtime.identity ||
        persistenceHomeIdentity(context, runtime) != identity || !localServicesAvailable(context, runtime) ||
        (rootIdentity != null && guestRootIdentity(context, runtime) != rootIdentity))
        throw IOException("Linux 文件所属环境已变化。")
    val target = request.url.newBuilder()
        .encodedPath("/api/fs/guest/" + operation).removeAllQueryParameters("dir")
    if (input != null) target.setQueryParameter("path", input)
    val builder = request.newBuilder().forwardToLocalFileService(target, session)
        .removeHeader("X-Agclio-Guest-System-Scope").removeHeader("X-Agclio-Guest-Root-Identity")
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

internal fun RustPublicServices.isReadOnlyTermuxPathImpl(path: String): Boolean {
    val context = app ?: return false
    if (!managesLocal(context) || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux) return false
    return runCatching {
        val candidate = File(termuxHomePath(context, path)).toPath()
        !candidate.startsWith(LocalEnvironmentManager.getProjectsDir(context).canonicalFile.toPath())
    }.getOrDefault(false)
}

internal fun RustPublicServices.termuxHomeRoute(
    context: Context,
    request: Request,
    operation: String,
    input: String?,
    marker: String? = null,
): Request {
    val mutation = request.method == "POST" && (operation in homeMutations || operation == "upload")
    if (!mutation && (request.method !in homeReadMethods || operation !in homeReadOperations))
        throw IOException("此 Termux 文件范围不支持该操作。")
    val root = termuxHomeRoot(context)
    val before = statFileIdentity(root)
    if (marker != null && marker != "termux:$before") throw IOException("Termux HOME 已被替换。")
    val mapped = input?.let { termuxHomePath(context, it) }
    val session = host(context)
    validateEditorConnection(request)
    if (!managesLocal(context) || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
        termuxHomeRoot(context) != root || statFileIdentity(root) != before) throw IOException("Termux 环境已切换。")
    val target = request.url.newBuilder()
        .encodedPath("/api/fs/termux/" + operation).removeAllQueryParameters("dir")
    if (mapped != null) target.setQueryParameter("path", mapped)
    return request.newBuilder().forwardToLocalFileService(target, session)
        .header("X-Agclio-Termux-Home-Identity", before).build()
}

private val homeReadMethods = setOf("GET", "HEAD")
private val homeReadOperations = setOf("roots", "browse", "stat", "search", "raw", "archive-list", "ide-read", "ide-tree", "ide-search")
private val homeMutations = setOf("new", "rename", "chmod", "delete", "transfer", "compress", "extract", "ide-save", "ide-patch", "ide-create", "ide-delete", "ide-rename", "ide-copy")

// Recognize only absolute paths under this application's native HOME.
// Classification must not depend on the currently selected environment:
// stale local paths must never be sent to a remote bridge.
internal fun isAbsolutePrivateTermuxPath(context: Context, input: String): Boolean = runCatching {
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

private fun statFileIdentity(root: File): String {
    val stat = android.system.Os.stat(root.absolutePath)
    return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
}

internal fun RustPublicServices.validateTermuxMarker(context: Context, marker: String) {
    if (!marker.startsWith("termux:") || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
        !managesLocal(context) || marker != "termux:" + statFileIdentity(termuxHomeRoot(context)))
        throw IOException("Termux HOME 所属环境已切换，请重新打开文件管理器。")
}

internal fun RustPublicServices.homeMutationMarkerImpl(paths: List<String>): String? {
    if (paths.any { it.startsWith("/@agclio-guest/") }) return "guest"
    val context = app ?: return null
    if (paths.any { isAbsolutePrivateTermuxPath(context, it) || isReadOnlyTermuxPath(it) })
        return "termux:" + runCatching { statFileIdentity(termuxHomeRoot(context)) }.getOrDefault("unavailable")
    return null
}

internal fun RustPublicServices.scopedHomeMutation(
    context: Context,
    request: Request,
    operation: String,
    marker: String,
): Request {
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
        .post(payload.toString().toRequestBody(jsonMediaType)).build()
    return if (marker == "guest") guestExplorerRoute(context, mapped, operation, input)
    else {
        validateTermuxMarker(context, marker)
        termuxHomeRoute(context, mapped, operation, input, marker)
    }
}

internal fun RustPublicServices.explorerRoute(context: Context, request: Request): Request? {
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
        builder.method(request.method, payload.toString().toRequestBody(jsonMediaType))
    } else if (path != "/api/fs/roots") {
        val isDirectory = path in setOf("/api/fs/browse", "/api/fs/search")
        val input = request.url.queryParameter("dir") ?: request.url.queryParameter("path")
        val value = if (isDirectory && (input.isNullOrBlank() || input == "~")) root else input
            ?: throw IOException("缺少文件路径。")
        target.removeAllQueryParameters("dir").setQueryParameter("path", projectPath(context, value, isDirectory || path == "/api/fs/stat"))
    }
    // Binary RequestBody is left untouched; only JSON operations are mapped.
    return builder.forwardToLocalFileService(target, host(context)).build()
}

private val editorReads = setOf("/api/health", "/api/projects", "/api/tree", "/api/file/read", "/api/fs/browse", "/api/search")
private val editorWrites = setOf(
    "/api/projects/add", "/api/projects/remove", "/api/projects/create",
    "/api/file/save", "/api/file/patch", "/api/file/create", "/api/file/delete", "/api/file/rename", "/api/file/copy", "/api/fs/mkdir",
)

internal fun RustPublicServices.workspaceEditorRoute(
    context: Context,
    request: Request,
    homeMarker: String?,
): Request {
    val url = request.url
    val path = url.encodedPath
    if (request.method == "GET") {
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
    if (homeMarker != null && request.method == "POST") {
        val operation = when (path) {
            "/api/file/save" -> "ide-save"
            "/api/file/patch" -> "ide-patch"
            "/api/file/create", "/api/fs/mkdir" -> "ide-create"
            "/api/file/delete" -> "ide-delete"
            "/api/file/rename" -> "ide-rename"
            "/api/file/copy" -> "ide-copy"
            else -> throw IOException("此 HOME IDE 操作尚不支持。")
        }
        return scopedHomeMutation(context, request, operation, homeMarker)
    }
    if (homeMarker != null) throw IOException("HOME 所属范围已切换。")
    val read = request.method == "GET" && path in editorReads
    val write = request.method == "POST" && path in editorWrites
    if (!read && !write) {
        if ((path == "/api/mcp/config" && request.method in setOf("GET", "POST")) ||
            (path == "/api/mcp/config/edit" && request.method == "POST")) {
            return mcpConfigRoute(context, request)
        }
        throw IOException("Rust IDE 服务不支持此请求。")
    }
    val root = LocalEnvironmentManager.getProjectsDir(context).canonicalPath
    val target = url.newBuilder()
    val builder = request.newBuilder()
    if (read) {
        // Preserve the IDE tree shape and the editor's byte-preserving file response.
        if (path == "/api/tree" || path == "/api/file/read") target.setQueryParameter("android_compat", "true")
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
            } else if (path == "/api/projects/add" || path == "/api/projects/remove") {
                // Registration only names a workspace. It never authorizes a file
                // read/write; those routes continue to validate the actual owner.
                val raw = payload.optString("path").removePrefix("file://")
                if (!raw.startsWith('/') || raw.split('/').contains("..") || '\u0000' in raw)
                    throw IOException("无效项目路径。")
                payload.put("path", RuntimeEnvironments.workspaceIdentityPath(context, raw))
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
            builder.method(request.method, payload.toString().toRequestBody(jsonMediaType))
        }
    }
    val session = host(context)
    validateEditorConnection(request)
    return builder.forwardToLocalFileService(target, session).build()
}
