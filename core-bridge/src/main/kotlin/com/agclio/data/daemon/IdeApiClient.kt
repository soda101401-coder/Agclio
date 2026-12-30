package com.agclio.data.daemon

import android.util.Log
import com.agclio.data.local.RustPublicServices
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import com.agclio.domain.util.sha256Hex

data class ProjectItem(
    val name: String,
    val path: String,
    val isCustom: Boolean = false
)

fun mergeProjects(
    conversations: List<com.agclio.domain.model.Conversation> = emptyList(),
    daemonProjects: List<ProjectItem> = emptyList(),
    activeProject: ProjectItem? = null,
    normalizePath: (String) -> String = { it },
    normalizeFallbackPath: (String) -> String = normalizePath,
): List<ProjectItem> {
    val projects = LinkedHashMap<String, ProjectItem>()
    for (project in daemonProjects) {
        val path = normalizePath(project.path)
        if (path.isNotBlank()) projects.putIfAbsent(path, project.copy(path = path))
    }

    // The project registry owns named entries and order. History only supplements it.
    for (uri in conversations.asSequence().map { it.workspaceUri }.filter { it.isNotBlank() }.distinct()) {
        val raw = uri.removePrefix("file://").trimEnd('/')
        if (normalizePath(raw) in projects) continue
        val path = normalizeFallbackPath(raw)
        if (path.isNotBlank() && path !in projects) {
            val name = java.io.File(path).name.ifBlank { "Workspace" }
            projects[path] = ProjectItem(name, path)
        }
    }
    if (activeProject != null && normalizePath(activeProject.path) !in projects) {
        val path = normalizeFallbackPath(activeProject.path)
        if (path.isNotBlank()) projects.putIfAbsent(path, activeProject.copy(path = path))
    }
    return projects.values.toList()
}

data class FileReadResult(
    val content: String,
    val category: String = "text", // "text", "image", "binary"
    val mimeType: String = "text/plain",
    val homeMarker: String? = null,
    val hash: String = "",
    val editorScope: String? = null
)

sealed class FileSaveResult {
    data class Success(val path: String, val hash: String) : FileSaveResult()
    data class Conflict(val diskHash: String, val diskContent: String, val message: String) : FileSaveResult()
    data class Error(val message: String) : FileSaveResult()
}

fun computeSha256(content: String): String = sha256Hex(content)

object IdeApiClient {
    private const val TAG = "IdeApiClient"
    private class McpConfigGuard(val isCurrent: () -> Boolean)
    private val baseUrl: String get() = AuthPreferences.currentBridgeHttpUrl

    private var cachedClientBase: OkHttpClient? = null
    private var cachedClient: OkHttpClient? = null
    private val client: OkHttpClient
        get() {
            val base = com.agclio.data.remote.BridgeHttpClient.client
            return synchronized(this) {
                val recheck = cachedClient
                if (recheck != null && cachedClientBase === base) return@synchronized recheck
                base.newBuilder().apply {
                    if (!AuthPreferences.isRemoteEndpoint()) {
                        connectionPool(com.agclio.data.local.SharedHttpClient.loopbackConnectionPool)
                    }
                    retryOnConnectionFailure(false)
                    interceptors().add(0, okhttp3.Interceptor { chain ->
                        chain.proceed(chain.request().newBuilder()
                            .tag(com.agclio.data.local.RustPublicServices.IdeRequest::class.java,
                                com.agclio.data.local.RustPublicServices.IdeRequest).build())
                    })
                    // The inherited bridge interceptor has already resolved the Rust owner.
                    addInterceptor { chain ->
                        val request = chain.request()
                        request.tag(McpConfigGuard::class.java)?.let { requireMcpOwner(it.isCurrent) }
                        chain.proceed(request)
                    }
                }.build().also {
                    cachedClientBase = base
                    cachedClient = it
                }
            }
        }

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    suspend fun getProjects(scope: String, owner: String = RustPublicServices.projectRegistryOwner(), discover: Boolean = false): List<ProjectItem>? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$baseUrl/api/projects" + if (discover) "?discover=true" else "")
                .tag(RustPublicServices.EditorRequest::class.java, RustPublicServices.EditorRequest(scope))
                .tag(RustPublicServices.ProjectRegistryRequest::class.java, RustPublicServices.ProjectRegistryRequest(owner))
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string()?.trimStart() ?: return@withContext null
                val entries = if (body.startsWith("[")) JSONArray(body) else {
                    val envelope = JSONObject(body)
                    if (!envelope.optBoolean("success", true)) return@withContext null
                    envelope.getJSONArray("projects")
                }
                List(entries.length()) { index ->
                    val item = entries.getJSONObject(index)
                    ProjectItem(item.getString("name"), item.getString("path"), item.optBoolean("isCustom"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching projects", e)
            null
        }
    }

    suspend fun addSavedProject(path: String, name: String = "", scope: String = RustPublicServices.editorConnectionScope(), owner: String = RustPublicServices.projectRegistryOwner()): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("path", path)
                put("name", name)
            }.toString()
            if (scope != RustPublicServices.editorConnectionScope() || owner != RustPublicServices.projectRegistryOwner()) return@withContext false
            val request = Request.Builder()
                .url("$baseUrl/api/projects/add")
                .tag(RustPublicServices.EditorRequest::class.java, RustPublicServices.EditorRequest(scope))
                .tag(RustPublicServices.ProjectRegistryRequest::class.java, RustPublicServices.ProjectRegistryRequest(owner))
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.e(TAG, "addSavedProject failed: ${e.message}")
            false
        }
    }

    suspend fun createProject(name: String, template: String, path: String? = null): ProjectItem? = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("name", name)
                put("template", template)
                if (!path.isNullOrBlank()) {
                    put("path", path)
                }
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/api/projects/create")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bodyStr = response.body?.string() ?: return@withContext null
                val obj = JSONObject(bodyStr)
                val project = obj.optJSONObject("project") ?: obj
                ProjectItem(name = project.getString("name"), path = project.getString("path"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error creating project", e)
            null
        }
    }

    suspend fun readFileDetailed(path: String, knownHash: String? = null): FileReadResult? {
        val tab = IdeDaemonManager.openTabs.value.firstOrNull { it.path == path }
        val marker = tab?.homeMarker ?: ideHomeMarker(listOf(path))
        val editorScope = tab?.editorScope ?: com.agclio.data.local.RustPublicServices.editorConnectionScope()
        return withContext(Dispatchers.IO) {
        try {
            val url = "$baseUrl/api/file/read?path=${java.net.URLEncoder.encode(path, "UTF-8")}"
            val request = Request.Builder().url(url).apply {
                if (!knownHash.isNullOrBlank()) header("If-None-Match", "\"$knownHash\"")
                if (marker != null) header("X-Agclio-Home-Mutation", marker)
                tag(com.agclio.data.local.RustPublicServices.EditorRequest::class.java,
                    com.agclio.data.local.RustPublicServices.EditorRequest(editorScope))
            }.get().build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val hash = response.header("X-Agclio-Text-Sha256").orEmpty()
                    // OkHttp.string() strips a UTF-8 BOM. Rust text responses
                    // carry a hash of the original bytes, so decode UTF-8
                    // without consuming the BOM for lossless round trips.
                    val bodyStr = if (hash.isNotEmpty()) {
                        response.body?.bytes()?.toString(Charsets.UTF_8).orEmpty()
                    } else response.body?.string().orEmpty()
                    val category = response.header("X-File-Category") ?: run {
                        if (bodyStr.contains('\u0000')) "binary" else "text"
                    }
                    val mime = response.header("X-File-Mime") ?: response.header("Content-Type") ?: "text/plain"
                    FileReadResult(content = bodyStr, category = category, mimeType = mime, homeMarker = marker, hash = hash, editorScope = editorScope)
                } else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading file: $path", e)
            null
        }
        }
    }

    suspend fun readFile(path: String): String? = readFileDetailed(path)?.content

    private fun ideHomeMarker(paths: List<String>): String? =
        com.agclio.data.local.RustPublicServices.homeMutationMarker(paths.filter { it != "~" && !it.startsWith("~/") })

    suspend fun saveFileDetailed(
        path: String,
        content: String,
        expectedHash: String? = null,
        force: Boolean = false
    ): FileSaveResult {
        val tab = IdeDaemonManager.openTabs.value.firstOrNull { it.path == path }
        if (tab?.isReadOnly == true) return FileSaveResult.Error("此文件为只读。")
        val marker = tab?.homeMarker ?: ideHomeMarker(listOf(path))
        val editorScope = tab?.editorScope ?: com.agclio.data.local.RustPublicServices.editorConnectionScope()
        return withContext(Dispatchers.IO) {
        try {
            val payload = kotlinx.serialization.json.buildJsonObject {
                put("path", kotlinx.serialization.json.JsonPrimitive(path))
                put("content", kotlinx.serialization.json.JsonPrimitive(content))
                if (!expectedHash.isNullOrBlank()) {
                    put("expectedHash", kotlinx.serialization.json.JsonPrimitive(expectedHash))
                }
                if (force) {
                    put("force", kotlinx.serialization.json.JsonPrimitive(true))
                }
            }.toString()
            Log.d(TAG, "[saveFileDetailed] Sending save request: url=$baseUrl/api/file/save, path='$path', contentLength=${content.length}, force=$force, expectedHash=$expectedHash")
            val request = Request.Builder()
                .url("$baseUrl/api/file/save")
                .apply {
                    if (marker != null) header("X-Agclio-Home-Mutation", marker)
                    tag(com.agclio.data.local.RustPublicServices.EditorRequest::class.java,
                        com.agclio.data.local.RustPublicServices.EditorRequest(editorScope))
                }
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                Log.d(TAG, "[saveFileDetailed] Response code=${response.code}")
                if (response.code == 409) {
                    val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                    val diskHash = json.optString("diskHash")
                    val diskContent = json.optString("diskContent")
                    val msg = json.optString("message", "File on disk has been modified externally")
                    FileSaveResult.Conflict(diskHash = diskHash, diskContent = diskContent, message = msg)
                } else if (response.isSuccessful) {
                    val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                    val hash = json.optString("hash").ifBlank { computeSha256(content) }
                    FileSaveResult.Success(path = path, hash = hash)
                } else {
                    FileSaveResult.Error("Save failed with HTTP ${response.code}: $bodyStr")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving file: $path", e)
            FileSaveResult.Error(e.message ?: "Network error saving file")
        }
        }
    }

    suspend fun saveFile(
        path: String,
        content: String,
        expectedHash: String? = null,
        force: Boolean = false
    ): Boolean {
        return saveFileDetailed(path, content, expectedHash, force) is FileSaveResult.Success
    }

    suspend fun createFileOrDir(path: String, isDir: Boolean): Boolean {
        val marker = ideHomeMarker(listOf(path))
        return withContext(Dispatchers.IO) {
        com.agclio.data.remote.HubMediaResolver.invalidateDocument(path)
        try {
            val payload = JSONObject().apply {
                put("path", path)
                put("isDir", isDir)
            }.toString()
            val request = Request.Builder()
                .url("$baseUrl/api/file/create")
                .apply { if (marker != null) header("X-Agclio-Home-Mutation", marker) }
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
        }
    }

    // The Rust route selects the native AGY volume and returns its receipt.
    // A rejected request must never be retried through the generic file editor.
    suspend fun getMcpConfig(stillCurrent: () -> Boolean = { true }): String? =
        mcpConfigRequest(stillCurrent = stillCurrent).getString("content")

    suspend fun saveMcpConfig(
        content: String, expectedContent: String? = null, stillCurrent: () -> Boolean = { true },
    ): Boolean {
        mcpConfigRequest(content, expectedContent, stillCurrent)
        return true
    }

    /** One native row edit, persistence compare-and-swap and native reload receipt.
     * A distinct endpoint is intentional: an old raw-config server must never interpret an intent as file content. */
    suspend fun editMcpConfig(intent: JSONObject, stillCurrent: () -> Boolean): JSONObject = withContext(Dispatchers.IO) {
        requireMcpOwner(stillCurrent)
        val request = Request.Builder().url("$baseUrl/api/mcp/config/edit")
            .tag(McpConfigGuard::class.java, McpConfigGuard(stillCurrent))
            .post(intent.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        client.newCall(request).execute().use { response ->
            val receipt = runCatching { JSONObject(response.body?.string().orEmpty()) }
                .getOrElse { throw IOException("原生 MCP 编辑回执无效（HTTP ${response.code}）。", it) }
            requireMcpOwner(stillCurrent)
            if (!response.isSuccessful || !receipt.optBoolean("success") || !receipt.optBoolean("nativeConfirmed")) {
                throw IOException(receipt.optString("error").takeIf { it.isNotBlank() }
                    ?: "原生 MCP 编辑未确认，请刷新核对。")
            }
            receipt
        }
    }

    private fun requireMcpOwner(stillCurrent: () -> Boolean) {
        if (!stillCurrent()) throw IOException("MCP 配置所属连接已切换，请刷新。")
    }

    private suspend fun mcpConfigRequest(
        content: String? = null, expectedContent: String? = null, stillCurrent: () -> Boolean,
    ): JSONObject = withContext(Dispatchers.IO) {
            requireMcpOwner(stillCurrent)
            val request = Request.Builder().url("$baseUrl/api/mcp/config")
                .tag(McpConfigGuard::class.java, McpConfigGuard(stillCurrent)).apply {
                if (content == null) get()
                else {
                    val payload = JSONObject().put("content", content)
                    expectedContent?.let { payload.put("expectedContent", it) }
                    post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                }
            }.build()
            client.newCall(request).execute().use { response ->
                val receipt = try {
                    JSONObject(response.body?.string().orEmpty())
                } catch (e: org.json.JSONException) {
                    throw IOException("原生 MCP 配置响应无效（HTTP ${response.code}）。", e)
                }
                if (!response.isSuccessful || !receipt.optBoolean("success")) {
                    throw IOException(receipt.optString("error").takeIf { it.isNotBlank() }
                        ?: "原生 MCP 配置请求失败（HTTP ${response.code}）。")
                }
                if (content == null && receipt.opt("content") !is String) {
                    throw IOException("原生 MCP 配置回执缺少内容。")
                }
                requireMcpOwner(stillCurrent)
                receipt
            }
        }
}
