package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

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
        val base = "/@agclio-guest/" + distro.container + "/" + persistenceHomeIdentity(context, runtime)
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

internal fun RustPublicServices.guestExplorerRoute(
    context: Context,
    request: Request,
    operation: String,
    input: String?,
): Request {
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

private fun termuxIdentity(context: Context): String {
    val stat = android.system.Os.stat(termuxHomeRoot(context).absolutePath)
    return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
}

internal fun RustPublicServices.validateTermuxMarker(context: Context, marker: String) {
    if (!marker.startsWith("termux:") || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
        !managesLocal(context) || marker != "termux:" + termuxIdentity(context))
        throw IOException("Termux HOME 所属环境已切换，请重新打开文件管理器。")
}

internal fun RustPublicServices.homeMutationMarkerImpl(paths: List<String>): String? {
    if (paths.any { it.startsWith("/@agclio-guest/") }) return "guest"
    val context = app ?: return null
    if (paths.any { isAbsolutePrivateTermuxPath(context, it) || isReadOnlyTermuxPath(it) })
        return "termux:" + runCatching { termuxIdentity(context) }.getOrDefault("unavailable")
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
        .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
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
