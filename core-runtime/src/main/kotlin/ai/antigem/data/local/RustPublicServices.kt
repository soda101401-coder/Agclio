package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.runBlocking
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
    @Volatile private var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }

    fun managesLocal(context: Context): Boolean =
        LocalServerManager.rustHostAvailable(context) &&
            RuntimeEnvironments.independentDistro(RuntimeEnvironments.current(context)) != null &&
            !LocalServerManager.hasServerScript(context)

    fun active(): Boolean = app?.let(::managesLocal) == true

    private val reads = setOf("/api/projects", "/api/tree", "/api/file/read", "/api/fs/browse")
    private val writes = setOf("/api/projects/add", "/api/projects/remove", "/api/projects/create",
        "/api/file/save", "/api/file/create", "/api/file/delete", "/api/file/rename", "/api/file/copy", "/api/fs/mkdir")

    private fun projectPath(context: Context, input: String, allowRoot: Boolean): String {
        val root = LocalEnvironmentManager.getProjectsDir(context).canonicalFile
        val mapped = RuntimeEnvironments.projectPathForRuntime(context, RuntimeEnvironments.appRuntime(context), input)
        val file = File(mapped)
        if (!file.isAbsolute || file.toPath().normalize() != file.toPath()) {
            throw IOException("请选择共享项目目录内的绝对路径。")
        }
        val canonical = file.canonicalFile
        if (!canonical.toPath().startsWith(root.toPath()) || (!allowRoot && canonical == root)) {
            throw IOException("该路径不属于共享项目目录，暂不支持通过 Rust 公共服务访问。")
        }
        return canonical.absolutePath
    }

    /** Returns null only when the route is not owned by this service. */
    fun route(request: Request): Request? {
        if (request.tag(IdeRequest::class.java) == null) return null
        val context = app ?: return null
        if (!managesLocal(context)) return null
        val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull() ?: return null
        val url = request.url
        if (configured.scheme != url.scheme || configured.host != url.host || configured.port != url.port) return null
        val path = url.encodedPath
        val read = request.method == "GET" && path in reads
        val write = request.method == "POST" && path in writes
        if (!read && !write) return null
        val root = LocalEnvironmentManager.getProjectsDir(context).canonicalPath
        val target = url.newBuilder()
        val builder = request.newBuilder()
        if (read) {
            // Existing IDE tree and file reader use the legacy response shape.
            if (path == "/api/tree" || path == "/api/file/read") target.setQueryParameter("android_compat", "true")
            when (path) {
                "/api/tree", "/api/fs/browse" -> {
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
            if (body.contentLength() > 2 * 1024 * 1024) throw IOException("请求内容过大。")
            val buffer = Buffer()
            body.writeTo(buffer)
            val payload = try { JSONObject(buffer.readUtf8()) } catch (e: Exception) {
                throw IOException("无效请求参数。", e)
            }
            if (path == "/api/projects/create") {
                // The Rust project endpoint currently creates an empty project.
                // Reject unsupported templates or custom parents, never silently ignore them.
                val template = payload.optString("template")
                if (template !in setOf("", "empty", "blank")) throw IOException("此项目模板尚未迁移。")
                val parent = payload.optString("path")
                if (parent.isNotBlank() && projectPath(context, parent, true) != root)
                    throw IOException("暂仅支持在共享项目根目录创建项目。")
                val name = payload.optString("name").trim()
                if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name)
                    throw IOException("无效项目名称。")
                projectPath(context, File(root, name).absolutePath, false)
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
        val session = runBlocking { LocalServerManager.ensureRustHost(context) }
        val host = session.baseUrl.toHttpUrl()
        return builder.url(target.scheme(host.scheme).host(host.host).port(host.port).build())
            .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization").removeHeader("Cookie")
            .header(session.authHeaderName, "1").build()
    }
}
