package com.agclio.data.files

import android.util.Log
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.remote.BridgeHttpClient
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** One file or folder as the Files screen shows it. */
data class ExplorerEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long = 0,
    val modTime: Long = 0,
    val ext: String = "",
    val hidden: Boolean = name.startsWith("."),
    val symlink: Boolean = false,
    val mode: String = "",
    /** Folders: how many entries are inside (capped at 1001); 0 when empty or unknown. */
    val childCount: Int = 0
) {
    val kind: FileKind get() = if (isDir) FileKind.FOLDER else FileKinds.of(name)
}

data class ExplorerListing(
    val path: String,
    val parent: String,
    val home: String,
    val entries: List<ExplorerEntry>
)

data class ExplorerRoot(val name: String, val path: String, val kind: String, val total: Long, val free: Long)

data class ExplorerStat(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modTime: Long,
    val mode: String,
    val modeOctal: String,
    val symlinkTarget: String,
    val mime: String,
    val readable: Boolean,
    val writable: Boolean,
    val executable: Boolean,
    val files: Int,
    val dirs: Int,
    val partial: Boolean,
    /** Files: "text", "image" or "binary", judged from the first bytes by the bridge. Blank from older bridges. */
    val category: String = "",
    /** Files: the type read from the content, not the name. Blank from older bridges. */
    val sniffedMime: String = ""
)

data class ArchiveEntry(val name: String, val size: Long, val isDir: Boolean)

/** The result of an action: ok, with an optional path it produced and a message for the user when it failed. */
data class FsResult(val ok: Boolean, val path: String? = null, val error: String? = null, val failed: Int = 0, val count: Int = 0, val completedPaths: Set<String> = emptySet(), val skipped: Int = 0)

data class FsTransferProgress(val processed: Int, val total: Int, val bytesCopied: Long)

enum class ConflictPolicy(val wire: String) { RENAME("rename"), OVERWRITE("overwrite"), SKIP("skip") }

/**
 * Files screen client. Every action runs on the IDE bridge, so the same explorer works for the phone, a Linux distro and a
 * remote server. Large transfers use their own client (no network inspector buffering, long timeouts).
 */
object FileExplorerApi {
    private const val TAG = "FileExplorerApi"
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val OCTET = "application/octet-stream".toMediaType()

    private val base: String get() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    private var cachedClientBase: OkHttpClient? = null
    private var cachedClient: OkHttpClient? = null
    private val client: OkHttpClient
        get() {
            val baseClient = BridgeHttpClient.client
            return synchronized(this) {
                val recheck = cachedClient
                if (recheck != null && cachedClientBase === baseClient) return@synchronized recheck
                baseClient.newBuilder().apply {
                    if (!AuthPreferences.isRemoteEndpoint()) {
                        connectionPool(SharedHttpClient.loopbackConnectionPool)
                    }
                    retryOnConnectionFailure(false)
                    interceptors().add(0, okhttp3.Interceptor { chain ->
                        val request = chain.request()
                        // Workspace selection still has the original IDE project/HOME scope.
                        chain.proceed(if (request.tag(RustPublicServices.IdeRequest::class.java) != null) request
                        else request.newBuilder().tag(
                            RustPublicServices.ExplorerRequest::class.java, RustPublicServices.ExplorerRequest).build())
                    })
                }.build().also {
                    cachedClientBase = baseClient
                    cachedClient = it
                }
            }
        }

    private fun buildTransferClient(local: Boolean): OkHttpClient =
        SharedHttpClient.root.newBuilder()
            .apply {
                if (local) connectionPool(SharedHttpClient.loopbackConnectionPool)
            }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(10, TimeUnit.MINUTES)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder().tag(
                    com.agclio.data.local.RustPublicServices.ExplorerRequest::class.java,
                    com.agclio.data.local.RustPublicServices.ExplorerRequest).build()
                com.agclio.data.local.RustPublicServices.route(request)?.let { return@addInterceptor chain.proceed(it) }
                if (request.url.encodedPath in setOf("/api/fs/transfer", "/api/fs/compress", "/api/fs/extract") &&
                    request.header("Accept") == "application/x-ndjson") {
                    throw java.io.IOException("运行环境已切换，取消本地文件传输。")
                }
                // Public media URLs may be external. Never send bridge credentials
                // to an unrelated origin (or let an external redirect inherit them).
                if (!AuthPreferences.isBridgeUrl(request.url.toString())) return@addInterceptor chain.proceed(request)
                val b = request.newBuilder().header(AuthPreferences.currentFramedHeader, "true")
                AuthPreferences.edgeHeader()?.let { (n, v) -> b.header(n, v) }
                chain.proceed(b.build())
            }
            .build()

    private val localTransferClient: OkHttpClient by lazy { buildTransferClient(local = true) }
    private val remoteTransferClient: OkHttpClient by lazy { buildTransferClient(local = false) }

    /** For big uploads / downloads: auth header only, nothing that reads bodies into memory. */
    val transferClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteTransferClient else localTransferClient

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** URL that streams a file's bytes (Coil adds the security header for the bridge address on its own). */
    fun rawUrl(path: String): String = "$base/api/fs/raw?path=${enc(path)}"

    /** True when the bridge runs on this phone and the app can read the file itself (no download needed). */
    fun isLocallyReadable(path: String): Boolean =
        com.agclio.data.local.RustPublicServices.sharedReadableFile(path)?.let { shared ->
            runCatching { File(path).canonicalFile == shared.canonicalFile }.getOrDefault(false)
        } == true

    /** 将本地/远程文件桥接或底层系统返回的英文错误文案统一转换为中文提示。 */
    fun localizeError(raw: String?, fallback: String = "操作失败"): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return fallback
        if (text.any { it in '\u4E00'..'\u9FFF' }) return text
        val lower = text.lowercase()
        return when {
            "no such file or directory" in lower || "file not found" in lower || "not found" in lower ->
                "文件或目录不存在"
            "permission denied" in lower ->
                "没有访问权限"
            "not a directory" in lower ->
                "路径不是有效目录"
            "is a directory" in lower ->
                "目标是文件夹，无法作为文件打开"
            "not a regular file" in lower ->
                "目标不是普通文件"
            "outside shared projects" in lower ->
                "路径不在共享项目目录范围内，请在终端中查看"
            "guest environment changed" in lower || "rootfs changed" in lower || "termux home changed" in lower ->
                "运行环境已变化，请重新打开文件管理器或刷新会话"
            "missing guest identity" in lower || "invalid guest identity" in lower || "missing rootfs" in lower || "invalid rootfs" in lower ->
                "运行环境标识无效，请重新打开会话"
            "local file service unavailable" in lower ->
                "本地文件服务暂不可用"
            "unsupported guest directory" in lower || "unsupported system scope" in lower || "unsupported guest operation" in lower ->
                "当前文件服务不支持访问此目录"
            "directory missing or linked" in lower || "linked or mounted directory" in lower || "mounted system scope" in lower || "mounted home subtree" in lower ->
                "目录不存在或为挂载/符号链接目录，请在终端中打开"
            "read-only" in lower ->
                "此路径为只读目录，无法修改"
            "file too large" in lower || "exceeds editor limit" in lower ->
                "文件过大，无法在编辑器中打开"
            "invalid guest path" in lower || "invalid path" in lower || "invalid directory path" in lower ||
                "file path required" in lower || "missing file path" in lower || "missing guest path" in lower ->
                "文件路径无效"
            "directory has too many entries" in lower ->
                "目录文件过多，请使用搜索功能"
            "unsupported file type" in lower || "unsupported source type" in lower ->
                "不支持的文件类型"
            "already exists" in lower ->
                "目标文件或目录已存在"
            "failed to connect" in lower || "connection refused" in lower || "connect timed out" in lower ||
                "timed out" in lower || "timeout" in lower ->
                "连接文件服务失败或超时，请稍后重试"
            "unexpected end of stream" in lower || "broken pipe" in lower || "connection reset" in lower ->
                "文件服务连接中断，请重试"
            else -> fallback
        }
    }

    private fun errorOf(code: Int, body: String?): String {
        val msg = runCatching { JSONObject(body ?: "").optString("error") }.getOrNull().orEmpty()
        val fallback = when (code) {
            404 -> "文件不存在或当前文件服务不支持此操作。"
            401 -> "文件服务拒绝了请求（安全令牌）。"
            else -> "请求失败（$code）"
        }
        return if (msg.isNotBlank()) localizeError(msg, fallback) else fallback
    }

    private fun mutationMarker(path: String, body: JSONObject): String? {
        fun array(key: String) = body.optJSONArray(key)?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }.orEmpty()
        val inputs = when (path) {
            "/api/fs/new" -> listOf(body.optString("dir"))
            "/api/fs/rename", "/api/fs/chmod" -> listOf(body.optString("path"))
            "/api/fs/delete" -> array("paths")
            "/api/fs/transfer" -> array("sources") + body.optString("targetDir")
            "/api/fs/compress" -> array("sources") + body.optString("target")
            "/api/fs/extract" -> listOf(body.optString("path"), body.optString("targetDir")).filter { it.isNotBlank() }
            else -> emptyList()
        }
        return com.agclio.data.local.RustPublicServices.homeMutationMarker(inputs)
    }

    private fun Request.Builder.bindFileRequest(scope: String?, marker: String?, workspacePicker: Boolean) {
        if (marker != null) header("X-Agclio-Home-Mutation", marker)
        if (scope != null) tag(RustPublicServices.EditorRequest::class.java, RustPublicServices.EditorRequest(scope))
        if (workspacePicker) tag(RustPublicServices.IdeRequest::class.java, RustPublicServices.IdeRequest)
    }

    private suspend fun post(
        path: String,
        body: JSONObject,
        scope: String? = null,
        marker: String? = mutationMarker(path, body),
        workspacePicker: Boolean = false,
    ): Pair<Int, JSONObject?> {
        return withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("$base$path").apply {
                bindFileRequest(scope, marker, workspacePicker)
            }.post(body.toString().toRequestBody(JSON)).build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string()
                resp.code to (runCatching { JSONObject(raw ?: "") }.getOrNull() ?: JSONObject().put("error", errorOf(resp.code, raw)))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "POST $path failed: ${e.message}")
            val message = if (AuthPreferences.isRemoteEndpoint()) "远程文件操作失败" else "本地文件操作失败"
            val detail = localizeError(e.message, "")
            0 to JSONObject().put("error", if (detail.isNotBlank()) "$message：$detail" else message)
        }
        }
    }

    private suspend fun get(
        path: String, c: OkHttpClient = client, scope: String? = null, marker: String? = null,
        workspacePicker: Boolean = false,
    ): Pair<Int, JSONObject?> =
        suspendCancellableCoroutine { cont ->
            val call = c.newCall(Request.Builder().url("$base$path").apply {
                bindFileRequest(scope, marker, workspacePicker)
            }.get().build())
            fun failure(e: Exception): Pair<Int, JSONObject?> {
                if (!call.isCanceled()) Log.w(TAG, "GET $path failed: ${e.message}")
                val message = if (AuthPreferences.isRemoteEndpoint()) "远程文件服务请求失败"
                    else "本地文件服务请求失败"
                val detail = localizeError(e.message, "")
                return 0 to JSONObject().put("error", if (detail.isNotBlank()) "$message：$detail" else message)
            }
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val result = try {
                        response.use { resp ->
                            val raw = resp.body?.string()
                            resp.code to (runCatching { JSONObject(raw ?: "") }.getOrNull()
                                ?: JSONObject().put("error", errorOf(resp.code, raw)))
                        }
                    } catch (e: Exception) { failure(e) }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    private fun JSONObject.err(code: Int) = optString("error").takeIf { it.isNotBlank() }?.let { localizeError(it, errorOf(code, null)) } ?: errorOf(code, null)

    private fun parseEntry(o: JSONObject) = ExplorerEntry(
        name = o.optString("name"),
        path = o.optString("path"),
        isDir = o.optBoolean("isDir"),
        size = o.optLong("size"),
        modTime = o.optLong("modTime"),
        ext = o.optString("ext"),
        hidden = o.optBoolean("hidden", o.optString("name").startsWith(".")),
        symlink = o.optBoolean("symlink"),
        mode = o.optString("mode"),
        childCount = o.optInt("childCount")
    )

    /** Lists a folder. Returns the error text on failure. */
    suspend fun list(dir: String): Result<ExplorerListing> = listScoped(dir, null, null)

    suspend fun listScoped(dir: String, scope: String?, marker: String?): Result<ExplorerListing> =
        listDirectory(dir, scope, marker, workspacePicker = false)

    suspend fun listWorkspaceFolders(dir: String?, scope: String): Result<ExplorerListing> =
        listDirectory(dir.orEmpty(), scope, null, workspacePicker = true)

    private suspend fun listDirectory(
        dir: String, scope: String?, marker: String?, workspacePicker: Boolean,
    ): Result<ExplorerListing> {
        val q = if (dir.isBlank()) "" else "?dir=${enc(dir)}"
        val (code, o) = get("/api/fs/browse$q", scope = scope, marker = marker, workspacePicker = workspacePicker)
        if (code != 200 || o == null || !o.has("currentPath")) {
            return Result.failure(Exception(o?.err(code) ?: "无法打开文件夹"))
        }
        return Result.success(withContext(Dispatchers.Default) { decodeListing(o, workspacePicker) })
    }

    internal fun decodeListing(body: JSONObject, workspacePicker: Boolean): ExplorerListing {
        val dirs = if (workspacePicker) body.optJSONArray("directories") else null
        val arr = dirs ?: body.optJSONArray("items") ?: JSONArray()
        val entries = (0 until arr.length()).mapNotNull { index ->
            val item = parseEntry(arr.getJSONObject(index))
            if (dirs != null) item.copy(isDir = true)
            else item.takeIf { !workspacePicker || item.isDir }
        }
        return ExplorerListing(body.optString("currentPath"), body.optString("parentPath"), body.optString("homePath"), entries)
    }

    /** Same idempotent mkdir route (not the explorer's different /api/fs/new). */
    suspend fun createWorkspaceFolder(path: String, scope: String): Boolean {
        val marker = RustPublicServices.homeMutationMarker(listOf(path))
        // The existing scoped HOME bridge maps mkdir to the typed IDE create
        // operation, which needs a directory flag (shared mkdir ignores it).
        val body = JSONObject().put("path", path).put("isDir", true)
        val (code, _) = post("/api/fs/mkdir", body, scope, marker, workspacePicker = true)
        return code in 200..299
    }

    suspend fun roots(): Pair<String, List<ExplorerRoot>> {
        val (code, o) = get("/api/fs/roots")
        if (code != 200 || o == null) return "" to emptyList()
        val arr = o.optJSONArray("roots") ?: JSONArray()
        return o.optString("home") to (0 until arr.length()).map {
            val r = arr.getJSONObject(it)
            ExplorerRoot(r.optString("name"), r.optString("path"), r.optString("kind"), r.optLong("total"), r.optLong("free"))
        }
    }

    suspend fun stat(path: String): Result<ExplorerStat> = stat(path, null)

    suspend fun stat(path: String, scope: String?): Result<ExplorerStat> {
        val (code, o) = get("/api/fs/stat?path=${enc(path)}", scope = scope)
        if (code != 200 || o == null || !o.optBoolean("success")) return Result.failure(Exception(o?.err(code) ?: "无法获取详情"))
        return Result.success(
            ExplorerStat(
                name = o.optString("name"), path = o.optString("path"), isDir = o.optBoolean("isDir"), size = o.optLong("size"),
                modTime = o.optLong("modTime"), mode = o.optString("mode"), modeOctal = o.optString("modeOctal"),
                symlinkTarget = o.optString("symlinkTarget"), mime = o.optString("mime"), readable = o.optBoolean("readable"),
                writable = o.optBoolean("writable"), executable = o.optBoolean("executable"), files = o.optInt("files"),
                dirs = o.optInt("dirs"), partial = o.optBoolean("partial"),
                category = o.optString("category"), sniffedMime = o.optString("sniffedMime")
            )
        )
    }

    private fun simple(code: Int, o: JSONObject?): FsResult =
        if (code == 200 && o?.optBoolean("success") == true) FsResult(true, o.optString("path").ifBlank { null }, count = o.optInt("files"))
        else FsResult(false, error = o?.err(code) ?: "失败")

    suspend fun create(dir: String, name: String, isDir: Boolean): FsResult =
        post("/api/fs/new", JSONObject().put("dir", dir).put("name", name).put("isDir", isDir)).let { (c, o) -> simple(c, o) }

    suspend fun createScoped(dir: String, name: String, isDir: Boolean, scope: String, marker: String?): FsResult =
        post("/api/fs/new", JSONObject().put("dir", dir).put("name", name).put("isDir", isDir), scope, marker).let { (c, o) -> simple(c, o) }

    suspend fun rename(path: String, newName: String): FsResult =
        post("/api/fs/rename", JSONObject().put("path", path).put("newName", newName)).let { (c, o) -> simple(c, o) }

    suspend fun chmod(path: String, mode: String): FsResult =
        post("/api/fs/chmod", JSONObject().put("path", path).put("mode", mode)).let { (c, o) -> simple(c, o) }

    private fun batch(code: Int, o: JSONObject?, total: Int): FsResult {
        if (o == null || !o.has("results")) return FsResult(false, error = o?.err(code) ?: "失败", failed = total)
        val results = o.optJSONArray("results") ?: JSONArray()
        val rows = List(results.length(), results::getJSONObject)
        val firstError = rows.firstOrNull { it.optString("error").isNotBlank() }
            ?.let { "${File(it.optString("source")).name}: ${it.optString("error")}" }
        val failed = o.optInt("failed")
        val skipped = rows.count { it.optBoolean("skipped") }
        val completed = rows
            .filter { it.optString("error").isBlank() && it.optBoolean("success", true) && !it.optBoolean("skipped") }
            .mapNotNull { it.optString("source").takeIf(String::isNotBlank) }.toSet()
        return FsResult(code in 200..299 && o.optBoolean("success", failed == 0) && failed == 0, error = firstError, failed = failed, count = results.length() - failed - skipped, completedPaths = completed, skipped = skipped)
    }

    suspend fun transfer(
        sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy,
        onProgress: ((FsTransferProgress) -> Unit)? = null,
        overwriteNames: Set<String>? = null
    ): FsResult {
        val payload = JSONObject().put("sources", JSONArray(sources)).put("targetDir", targetDir)
            .put("move", move).put("conflict", conflict.wire)
        if (overwriteNames != null) payload.put("overwriteNames", JSONArray(overwriteNames))
        if (onProgress == null) {
            return post("/api/fs/transfer", payload).let { (c, o) -> batch(c, o, sources.size) }
        }
        return progressOperation("/api/fs/transfer", payload, onProgress) { c, o -> batch(c, o, sources.size) }
    }

    private suspend fun progressOperation(
        path: String, payload: JSONObject, onProgress: (FsTransferProgress) -> Unit,
        decode: (Int, JSONObject?) -> FsResult
    ): FsResult {
        if (AuthPreferences.isRemoteEndpoint()) {
            return FsResult(false, error = "文件所属连接已切换，请重新发起操作。")
        }
        val marker = mutationMarker(path, payload)
        val connection = com.agclio.data.local.RustPublicServices.editorConnectionScope()
        val request = Request.Builder().url(base + path).apply {
            if (marker != null) header("X-Agclio-Home-Mutation", marker)
            tag(com.agclio.data.local.RustPublicServices.EditorRequest::class.java,
                com.agclio.data.local.RustPublicServices.EditorRequest(connection))
        }.header("Accept", "application/x-ndjson").post(payload.toString().toRequestBody(JSON)).build()
        val call = transferClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(FsResult(false, error = e.message ?: "文件传输失败"))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val result = try {
                        response.use { resp ->
                            val body = resp.body ?: throw java.io.IOException("文件传输未返回结果")
                            if (!resp.isSuccessful || body.contentType()?.subtype != "x-ndjson") {
                                val raw = body.string()
                                decode(resp.code, runCatching { JSONObject(raw) }.getOrElse {
                                    JSONObject().put("error", errorOf(resp.code, raw))
                                })
                            } else {
                                val stream = body.source()
                                var finalResult: FsResult? = null
                                while (cont.isActive) {
                                    val line = stream.readUtf8Line() ?: break
                                    val event = JSONObject(line)
                                    when (event.optString("type")) {
                                        "progress" -> onProgress(FsTransferProgress(
                                            event.getInt("processed"), event.getInt("total"), event.getLong("bytesCopied")))
                                        "result" -> {
                                            finalResult = decode(resp.code, event.getJSONObject("result"))
                                            break
                                        }
                                    }
                                }
                                finalResult ?: FsResult(false, error = "传输连接已中断，部分文件可能已完成，请刷新目录确认。")
                            }
                        }
                    } catch (e: Exception) {
                        FsResult(false, error = e.message ?: "文件传输失败")
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
    }

    suspend fun delete(paths: List<String>): FsResult = deleteScoped(paths, null)

    suspend fun deleteScoped(paths: List<String>, scope: String?): FsResult =
        post("/api/fs/delete", JSONObject().put("paths", JSONArray(paths)), scope).let { (c, o) -> batch(c, o, paths.size) }

    suspend fun compress(sources: List<String>, target: String,
        onProgress: ((FsTransferProgress) -> Unit)? = null): FsResult {
        val payload = JSONObject().put("sources", JSONArray(sources)).put("target", target)
        return if (onProgress != null) progressOperation("/api/fs/compress", payload, onProgress, ::simple)
        else post("/api/fs/compress", payload).let { (c, o) -> simple(c, o) }
    }

    suspend fun extract(path: String, targetDir: String? = null,
        onProgress: ((FsTransferProgress) -> Unit)? = null): FsResult {
        val payload = JSONObject().put("path", path).put("targetDir", targetDir ?: "")
        fun decode(c: Int, o: JSONObject?): FsResult =
            if (c == 200 && o?.optBoolean("success") == true) FsResult(true, o.optString("targetDir"), count = o.optInt("files"))
            else FsResult(false, error = o?.err(c) ?: "解压失败")
        return if (onProgress != null) progressOperation("/api/fs/extract", payload, onProgress, ::decode)
        else post("/api/fs/extract", payload).let { (c, o) -> decode(c, o) }
    }

    suspend fun archiveEntries(path: String): Result<Pair<List<ArchiveEntry>, Boolean>> {
        val (code, o) = get("/api/fs/archive/list?path=${enc(path)}")
        if (code != 200 || o == null || !o.optBoolean("success")) return Result.failure(Exception(o?.err(code) ?: "无法读取压缩包"))
        val arr = o.optJSONArray("entries") ?: JSONArray()
        return Result.success(
            (0 until arr.length()).map { arr.getJSONObject(it).let { e -> ArchiveEntry(e.optString("name"), e.optLong("size"), e.optBoolean("isDir")) } } to
                o.optBoolean("truncated")
        )
    }

    suspend fun search(dir: String, query: String, includeHidden: Boolean): Result<Pair<List<ExplorerEntry>, Boolean>> =
        searchScoped(dir, query, includeHidden, null, null)

    suspend fun searchScoped(dir: String, query: String, includeHidden: Boolean, scope: String?, marker: String?): Result<Pair<List<ExplorerEntry>, Boolean>> {
        val (code, o) = get("/api/fs/search?dir=${enc(dir)}&q=${enc(query)}&hidden=${if (includeHidden) 1 else 0}", transferClient, scope, marker)
        if (code != 200 || o == null || !o.optBoolean("success")) return Result.failure(Exception(o?.err(code) ?: "搜索失败"))
        val arr = o.optJSONArray("items") ?: JSONArray()
        return withContext(Dispatchers.Default) {
            Result.success((0 until arr.length()).map { parseEntry(arr.getJSONObject(it)) } to o.optBoolean("truncated"))
        }
    }

    /**
     * Files (and folders unless [filesOnly]) below [dir] whose name contains [query] (with a "/" in it: whose path
     * below [dir] does), at most [limit]: for the chat's `@` suggestions. Hidden ones only when the query
     * starts with ".". Cancelling the calling coroutine cancels the HTTP call (and the bridge then stops walking).
     * Empty on any failure.
     */
    suspend fun searchFileNames(dir: String, query: String, limit: Int = 50, filesOnly: Boolean = true): List<ExplorerEntry> {
        val hidden = if (query.startsWith(".") || query.contains("/.")) 1 else 0
        val files = if (filesOnly) 1 else 0
        val call = client.newCall(
            Request.Builder()
                .url("$base/api/fs/search?dir=${enc(dir)}&q=${enc(query)}&hidden=$hidden&files=$files&limit=$limit")
                .get().build()
        )
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (!call.isCanceled()) Log.w(TAG, "File name search failed: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val found = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use emptyList()
                            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("items") ?: JSONArray()
                            (0 until arr.length()).map { parseEntry(arr.getJSONObject(it)) }.filter { !filesOnly || !it.isDir }
                        }
                    }.getOrDefault(emptyList())
                    if (cont.isActive) cont.resume(found)
                }
            })
        }
    }

    /**
     * Streams [input] into [targetPath] on the bridge machine. [onProgress] gets bytes sent so far.
     * conflict: "rename" (default, keeps both), "overwrite" or "fail". Cancelling the calling coroutine stops the
     * transfer; the bridge then removes the partly written file.
     */
    suspend fun upload(
        input: () -> InputStream,
        length: Long,
        targetPath: String,
        conflict: String = "rename",
        onProgress: (Long) -> Unit = {}
    ): FsResult = uploadScoped(input, length, targetPath, conflict, null,
        com.agclio.data.local.RustPublicServices.homeMutationMarker(listOf(targetPath)), onProgress)

    suspend fun uploadScoped(input: () -> InputStream, length: Long, targetPath: String, conflict: String,
        scope: String?, marker: String?, onProgress: (Long) -> Unit = {}): FsResult {
        return withContext(Dispatchers.IO) {
        val job = coroutineContext[kotlinx.coroutines.Job]
        val body = object : RequestBody() {
            override fun contentType() = OCTET
            override fun contentLength() = if (length >= 0) length else -1
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                input().use { stream ->
                    val src = stream.source()
                    var sent = 0L
                    while (true) {
                        if (job?.isActive == false) throw java.io.IOException("上传已取消")
                        val n = src.read(sink.buffer, 64 * 1024)
                        if (n == -1L) break
                        sent += n
                        sink.emitCompleteSegments()
                        onProgress(sent)
                    }
                }
            }
        }
        try {
            val req = Request.Builder().url("$base/api/fs/upload?path=${enc(targetPath)}&conflict=$conflict")
                .apply {
                    if (marker != null) header("X-Agclio-Home-Mutation", marker)
                    if (scope != null) tag(com.agclio.data.local.RustPublicServices.EditorRequest::class.java,
                        com.agclio.data.local.RustPublicServices.EditorRequest(scope))
                }.post(body).build()
            val call = transferClient.newCall(req)
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (cont.isActive) cont.resume(FsResult(false, error = e.message ?: "上传失败"))
                    }
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val result = try {
                            response.use { resp ->
                                val raw = resp.body?.string()
                                val o = runCatching { JSONObject(raw ?: "") }.getOrNull()
                                if (resp.code == 200 && o?.optBoolean("success") == true) FsResult(true, o.optString("path"))
                                else FsResult(false, error = o?.optString("error")?.ifBlank { null } ?: errorOf(resp.code, raw))
                            }
                        } catch (e: Exception) { FsResult(false, error = e.message ?: "上传失败") }
                        if (cont.isActive) cont.resume(result)
                    }
                })
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FsResult(false, error = e.message ?: "上传失败")
        }
        }
    }

    /** Downloads a bridge file into [dest] (used to hand files to other apps when the bridge is not on this phone). */
    suspend fun download(path: String, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): FsResult =
        downloadScoped(path, dest, com.agclio.data.local.RustPublicServices.homeMutationMarker(listOf(path)), onProgress = onProgress)

    suspend fun downloadScoped(path: String, dest: File, homeMarker: String?, editorScope: String? = null, overwrite: Boolean = true, onProgress: (Long, Long) -> Unit = { _, _ -> }): FsResult {
        val url = rawUrl(path)
        return withContext(Dispatchers.IO) {
        var temporary: File? = null
        try {
            val request = Request.Builder().url(url).apply {
                if (homeMarker != null) header("X-Agclio-Home-Mutation", homeMarker)
                if (editorScope != null) tag(com.agclio.data.local.RustPublicServices.EditorRequest::class.java,
                    com.agclio.data.local.RustPublicServices.EditorRequest(editorScope))
            }.get().build()
            transferClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext FsResult(false, error = errorOf(resp.code, resp.body?.string()))
                val body = resp.body ?: return@withContext FsResult(false, error = "响应为空")
                val total = body.contentLength()
                dest.parentFile?.mkdirs()
                val tmp = File.createTempFile(".agclio-download-", ".part", dest.absoluteFile.parentFile)
                temporary = tmp
                body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false)
                                throw kotlinx.coroutines.CancellationException("下载已取消")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                        if (total >= 0 && done != total) throw java.io.IOException("下载不完整")
                        out.fd.sync()
                    }
                }
                if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false)
                    throw kotlinx.coroutines.CancellationException("下载已取消")
                if (overwrite) android.system.Os.rename(tmp.absolutePath, dest.absolutePath)
                else java.nio.file.Files.move(tmp.toPath(), dest.toPath())
                FsResult(true, dest.absolutePath)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FsResult(false, error = localizeError(e.message, "下载失败"))
        } finally {
            temporary?.delete()
        }
        }
    }
}
