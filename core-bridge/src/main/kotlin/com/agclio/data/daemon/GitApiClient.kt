package com.agclio.data.daemon

import android.util.Log
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.local.RustPublicServices.GitConnection
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class GitFileStatus(
    val path: String,
    val oldPath: String? = null,
    val status: String, // "M", "A", "D", "U", "R"
    val staged: Boolean,
    val additions: Int = 0,
    val deletions: Int = 0,
)

data class GitStatusResponse(
    val isGitRepo: Boolean = true,
    val branch: String = "HEAD",
    val tracking: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0,
    val unpushedCount: Int = 0,
    val stagedFiles: List<GitFileStatus> = emptyList(),
    val unstagedFiles: List<GitFileStatus> = emptyList(),
    val untrackedFiles: List<GitFileStatus> = emptyList(),
    val hasStash: Boolean = false,
    val error: String? = null,
    val hasCommits: Boolean? = null,
) {
    val totalChangesCount: Int
        get() = stagedFiles.size + unstagedFiles.size + untrackedFiles.size

    val hasChanges: Boolean
        get() = totalChangesCount > 0
}

data class GitBranchInfo(
    val name: String,
    val isCurrent: Boolean,
    val isRemote: Boolean,
    val head: String = "",
)

data class GitCommitLog(
    val hash: String,
    val shortHash: String,
    val author: String,
    val date: String,
    val message: String,
    val isUnpushed: Boolean = false,
    val parents: List<String> = emptyList(),
    val refs: List<String> = emptyList(),
)

data class GitCommitFileChange(
    val path: String,
    val status: String,
    val oldPath: String? = null,
)

data class GitCommitDetails(
    val hash: String,
    val shortHash: String,
    val author: String,
    val date: String,
    val subject: String,
    val body: String,
    val changedFiles: List<GitCommitFileChange> = emptyList()
)

data class GitConfig(
    val userName: String = "",
    val userEmail: String = "",
    val pullRebase: String = "",
    val remoteUrl: String = ""
)

data class GitActionResult(
    val success: Boolean,
    val output: String = "",
    val error: String = "",
    val clonedPath: String? = null,
)

data class GitDiffResponse(
    val path: String,
    val staged: Boolean,
    val diff: String,
    val additions: Int,
    val deletions: Int
)

object GitApiClient {
    private const val TAG = "GitApiClient"
    var baseUrl: String
        get() = AuthPreferences.currentBridgeHttpUrl
        set(value) { AuthPreferences.currentBridgeHttpUrl = value }

    private var cachedClientBase: OkHttpClient? = null
    private var cachedClient: OkHttpClient? = null
    internal val client: OkHttpClient
        get() {
            val base = com.agclio.data.remote.BridgeHttpClient.client
            return synchronized(this) {
                val recheck = cachedClient
                if (recheck != null && cachedClientBase === base) return@synchronized recheck
                base.newBuilder().apply {
                    if (!AuthPreferences.isRemoteEndpoint()) {
                        connectionPool(SharedHttpClient.loopbackConnectionPool)
                    }
                    retryOnConnectionFailure(false)
                    interceptors().add(0, okhttp3.Interceptor { chain ->
                        val tagged = chain.request().newBuilder()
                            .tag(com.agclio.data.local.RustPublicServices.GitRequest::class.java,
                                com.agclio.data.local.RustPublicServices.GitRequest).build()
                        val response = if (com.agclio.data.local.RustPublicServices.active()) {
                            val seconds = if (tagged.url.encodedPath in setOf("/api/git/push", "/api/git/pull")) 620 else 110
                            chain.withReadTimeout(seconds, TimeUnit.SECONDS).proceed(tagged)
                        } else chain.proceed(tagged)
                        if (response.code == 409) com.agclio.data.local.RustPublicServices.onGitBindingConflict(response.request)
                        response
                    })
                }.build().also {
                    cachedClientBase = base
                    cachedClient = it
                }
            }
        }

    private val liveClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(SharedHttpClient.loopbackConnectionPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(620, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .tag(com.agclio.data.local.RustPublicServices.GitRequest::class.java,
                        com.agclio.data.local.RustPublicServices.GitRequest).build()
                val routed = com.agclio.data.local.RustPublicServices.route(request)
                    ?: throw java.io.IOException("运行环境已切换，请重新发起 Git 操作。")
                chain.proceed(routed).also { response ->
                    if (response.code == 409) com.agclio.data.local.RustPublicServices.onGitBindingConflict(response.request)
                }
            }.build()
    }

    fun supportsLiveRemote(): Boolean =
        com.agclio.data.local.RustPublicServices.active() && !AuthPreferences.isRemoteEndpoint()

    internal fun gitRequest(connection: GitConnection? = null): Request.Builder = Request.Builder()
        .tag(GitConnection::class.java, connection
            ?: GitConnection(com.agclio.data.local.RustPublicServices.gitConnectionScope()))
        .tag(com.agclio.data.local.RustPublicServices.EditorRequest::class.java,
            com.agclio.data.local.RustPublicServices.EditorRequest(com.agclio.data.local.RustPublicServices.editorConnectionScope()))

    internal val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    suspend fun getStatus(projectPath: String, stats: Boolean = false, connection: GitConnection? = null): GitStatusResponse? = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(projectPath, "UTF-8")
            val request = gitRequest(connection)
                .url("$baseUrl/api/git/status?project=$enc&stats=$stats")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: return@withContext null
                val json = JSONObject(bodyStr)
                if (!response.isSuccessful || !json.optBoolean("success", true)) {
                    val error = json.optString("error").ifBlank { "Git status read failed (" + response.code + ")" }
                    return@withContext GitStatusResponse(isGitRepo = true, error = error)
                }

                val isGitRepo = json.optBoolean("isGitRepo", true)
                val staged = parseFileList(json.optJSONArray("stagedFiles"), staged = true)
                val unstaged = parseFileList(json.optJSONArray("unstagedFiles"), staged = false)
                val untracked = parseFileList(json.optJSONArray("untrackedFiles"), staged = false)

                val ahead = json.optInt("ahead", 0)
                val unpushed = json.optInt("unpushedCount", ahead)

                GitStatusResponse(
                    isGitRepo = isGitRepo,
                    branch = json.optString("branch", "HEAD"),
                    tracking = json.optString("tracking").takeIf { it.isNotBlank() },
                    ahead = ahead,
                    behind = json.optInt("behind", 0),
                    unpushedCount = unpushed,
                    stagedFiles = staged,
                    unstagedFiles = unstaged,
                    untrackedFiles = untracked,
                    hasStash = json.optBoolean("hasStash", false),
                    error = json.optString("error").takeIf { it.isNotBlank() },
                    hasCommits = json.opt("hasCommits") as? Boolean,
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "getStatus failed: ${e.message}")
            null
        }
    }

    suspend fun initRepo(projectPath: String): GitActionResult = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
            }.toString()

            val request = gitRequest()
                .url("$baseUrl/api/git/init")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                GitActionResult(
                    success = response.isSuccessful && json.optBoolean("success", true),
                    output = json.optString("output", "Initialized Git repository"),
                    error = json.optString("error", "")
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "initRepo failed: ${e.message}")
            GitActionResult(success = false, error = e.message ?: "Init failed")
        }
    }

    suspend fun getConfig(projectPath: String): GitConfig? = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(projectPath, "UTF-8")
            val request = gitRequest()
                .url("$baseUrl/api/git/config?project=$enc")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bodyStr = response.body?.string() ?: return@withContext null
                val json = JSONObject(bodyStr)
                GitConfig(
                    userName = json.optString("userName", ""),
                    userEmail = json.optString("userEmail", ""),
                    pullRebase = json.optString("pullRebase", ""),
                    remoteUrl = json.optString("remoteUrl", "")
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "getConfig failed: ${e.message}")
            null
        }
    }

    suspend fun setConfig(
        projectPath: String,
        userName: String? = null,
        userEmail: String? = null,
        pullRebase: String? = null,
        remoteUrl: String? = null,
        isGlobal: Boolean = false
    ): GitActionResult = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                if (userName != null) put("userName", userName)
                if (userEmail != null) put("userEmail", userEmail)
                if (pullRebase != null) put("pullRebase", pullRebase)
                if (remoteUrl != null) put("remoteUrl", remoteUrl)
                put("isGlobal", isGlobal)
            }.toString()

            val request = gitRequest()
                .url("$baseUrl/api/git/config")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                GitActionResult(
                    success = response.isSuccessful && json.optBoolean("success", true),
                    output = json.optString("output", "Configuration updated"),
                    error = json.optString("error", "")
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "setConfig failed: ${e.message}")
            GitActionResult(success = false, error = e.message ?: "Failed to set config")
        }
    }

    private fun parseFileList(arr: JSONArray?, staged: Boolean): List<GitFileStatus> {
        if (arr == null) return emptyList()
        val list = mutableListOf<GitFileStatus>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(
                GitFileStatus(
                    path = obj.getString("path"),
                    oldPath = obj.optString("oldPath").takeIf { it.isNotBlank() },
                    status = obj.getString("status"),
                    additions = obj.optInt("additions"),
                    deletions = obj.optInt("deletions"),
                    staged = staged
                )
            )
        }
        return list
    }

    suspend fun getBranches(projectPath: String): List<GitBranchInfo> =
        getBranchesResult(projectPath).getOrDefault(emptyList())

    /** Preserve the distinction between an empty repository and a failed read. */
    suspend fun getBranchesResult(projectPath: String, connection: GitConnection? = null): Result<List<GitBranchInfo>> = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(projectPath, "UTF-8")
            val request = gitRequest(connection)
                .url("$baseUrl/api/git/branches?project=$enc")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Git branches read failed (${response.code})" }
                val bodyStr = checkNotNull(response.body?.string()) { "Missing Git response" }
                val json = JSONObject(bodyStr)
                check(json.optBoolean("success", true)) { json.optString("error").ifBlank { "Git branches read failed" } }
                val arr = checkNotNull(json.optJSONArray("branches")) { "Missing Git branches" }
                val list = mutableListOf<GitBranchInfo>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        GitBranchInfo(
                            name = obj.getString("name"),
                            isCurrent = obj.optBoolean("isCurrent", false),
                            isRemote = obj.optBoolean("isRemote", false),
                            head = obj.optString("head", ""),
                        )
                    )
                }
                Result.success(list)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "getBranches failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun checkoutBranch(projectPath: String, branch: String, create: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                put("branch", branch)
                put("create", create)
            }.toString()

            val request = gitRequest()
                .url("$baseUrl/api/git/checkout")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                response.isSuccessful && json.optBoolean("success", false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "checkoutBranch failed: ${e.message}")
            false
        }
    }

    suspend fun stage(projectPath: String, paths: List<String> = emptyList(), connection: GitConnection? = null): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                put("paths", JSONArray(paths))
            }.toString()

            val request = gitRequest(connection)
                .url("$baseUrl/api/git/stage")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                response.isSuccessful && json.optBoolean("success", false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "stage failed: ${e.message}")
            false
        }
    }

    suspend fun unstage(projectPath: String, paths: List<String> = emptyList()): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                put("paths", JSONArray(paths))
            }.toString()

            val request = gitRequest()
                .url("$baseUrl/api/git/unstage")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                response.isSuccessful && json.optBoolean("success", false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "unstage failed: ${e.message}")
            false
        }
    }

    suspend fun discard(projectPath: String, paths: List<String> = emptyList(), resetIndex: Boolean = false, connection: GitConnection? = null): Boolean =
        discardDetailed(projectPath, paths, resetIndex, connection).success

    suspend fun discardDetailed(projectPath: String, paths: List<String>, resetIndex: Boolean = false,
        connection: GitConnection? = null, expectedUntracked: Boolean? = null, expectedHead: String? = null, expectedStatus: String? = null
    ): GitActionResult = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                put("paths", JSONArray(paths))
                if (resetIndex) put("reset_index", true)
                expectedUntracked?.let { put("expected_untracked", it) }
                expectedHead?.let { put("expected_head", it) }
                expectedStatus?.let { put("expected_status", it) }
            }.toString()

            val request = gitRequest(connection)
                .url("$baseUrl/api/git/discard")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                val success = response.isSuccessful && json.optBoolean("success", false)
                GitActionResult(success, json.optString("output"), json.optString("error", if (success) "" else "Discard failed with HTTP ${response.code}"))
            }
        } catch (e: Exception) {
            Log.d(TAG, "discard failed: ${e.message}")
            GitActionResult(false, error = e.message ?: "Discard failed")
        }
    }

    suspend fun commit(projectPath: String, message: String): Boolean {
        return commitDetailed(projectPath, message).success
    }

    suspend fun commitDetailed(projectPath: String, message: String, connection: GitConnection? = null): GitActionResult = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                put("message", message)
            }.toString()

            val request = gitRequest(connection)
                .url("$baseUrl/api/git/commit")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                val isSuccess = response.isSuccessful && json.optBoolean("success", false)
                val errorMsg = json.optString("error", if (!isSuccess) "Commit failed with HTTP ${response.code}" else "")
                GitActionResult(
                    success = isSuccess,
                    output = json.optString("output", ""),
                    error = errorMsg
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "commit failed: ${e.message}")
            GitActionResult(success = false, error = e.message ?: "Commit network error")
        }
    }

    suspend fun push(projectPath: String): Boolean {
        return pushDetailed(projectPath).success
    }

    suspend fun pushDetailed(projectPath: String, onOutput: ((String) -> Unit)? = null): GitActionResult =
        remoteAction("push", projectPath, onOutput)

    suspend fun pushBound(projectPath: String, connection: GitConnection): GitActionResult =
        liveAction("push", JSONObject().put("project", projectPath), null, connection)

    suspend fun pull(projectPath: String): Boolean = pullDetailed(projectPath).success

    suspend fun pullDetailed(projectPath: String, onOutput: ((String) -> Unit)? = null): GitActionResult =
        remoteAction("pull", projectPath, onOutput)

    suspend fun cloneLocal(url: String, name: String, onOutput: (String) -> Unit): GitActionResult =
        liveAction("clone", JSONObject().put("url", url).put("name", name), onOutput)

    private suspend fun remoteAction(operation: String, projectPath: String, onOutput: ((String) -> Unit)?): GitActionResult =
        liveAction(operation, JSONObject().put("project", projectPath), onOutput)

    private suspend fun liveAction(operation: String, payload: JSONObject, onOutput: ((String) -> Unit)?,
        connection: GitConnection? = null): GitActionResult {
        if (onOutput != null && !supportsLiveRemote()) return GitActionResult(false, error = "运行环境已切换。")
        val request = gitRequest(connection).apply {
            if (onOutput != null) header("Accept", "application/x-ndjson")
        }
            .url("$baseUrl/api/git/$operation")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val captured = checkNotNull(request.tag(GitConnection::class.java))
        fun current() = runCatching {
            captured.scope == com.agclio.data.local.RustPublicServices.gitConnectionScope(captured.runtimeId)
        }.getOrDefault(false)
        val call = (if (onOutput != null) liveClient else client).newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(GitActionResult(success = false, error = e.message ?: "$operation failed"))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val result = try {
                        response.use {
                            val body = it.body ?: throw java.io.IOException("Git 未返回结果")
                            val json = if (onOutput != null && it.isSuccessful && body.contentType()?.subtype == "x-ndjson") {
                                val source = body.source()
                                var result: JSONObject? = null
                                while (cont.isActive) {
                                    val line = source.readUtf8Line() ?: break
                                    if (!current()) {
                                        call.cancel()
                                        throw java.io.IOException("Git 所属连接已切换，结果需在原工作区确认。")
                                    }
                                    val event = JSONObject(line)
                                    when (event.optString("type")) {
                                        "output" -> onOutput(event.getString("text"))
                                        "result" -> { result = event.getJSONObject("result"); break }
                                    }
                                }
                                result ?: throw java.io.IOException("Git 连接中断，操作结果未知，请刷新仓库。")
                            } else JSONObject(body.string())
                            val ok = it.isSuccessful && json.optBoolean("success", false)
                            GitActionResult(success = ok, output = json.optString("output"),
                                error = json.optString("error").ifBlank { if (ok) "" else "$operation failed (" + it.code + ")" },
                                clonedPath = json.optString("clonedPath").takeIf { ok && it.isNotBlank() })
                        }
                    } catch (e: Exception) {
                        GitActionResult(success = false, error = e.message ?: "Invalid Git response")
                    }
                    if (cont.isActive) cont.resume(if (current()) result else
                        GitActionResult(false, error = "Git 所属连接已切换，结果需在原工作区确认。"))
                }
            })
        }
    }

    suspend fun stash(projectPath: String, message: String = ""): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
                put("message", message)
            }.toString()

            val request = gitRequest()
                .url("$baseUrl/api/git/stash")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                response.isSuccessful && json.optBoolean("success", false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "stash failed: ${e.message}")
            false
        }
    }

    suspend fun stashPop(projectPath: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("project", projectPath)
            }.toString()

            val request = gitRequest()
                .url("$baseUrl/api/git/stash/pop")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val json = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                response.isSuccessful && json.optBoolean("success", false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "stashPop failed: ${e.message}")
            false
        }
    }

    suspend fun getDiff(projectPath: String, filePath: String, staged: Boolean = false, head: Boolean = false, connection: GitConnection? = null): GitDiffResponse? = withContext(Dispatchers.IO) {
        try {
            val encProj = URLEncoder.encode(projectPath, "UTF-8")
            val encFile = URLEncoder.encode(filePath, "UTF-8")
            val url = "$baseUrl/api/git/diff?project=$encProj&file=$encFile&staged=$staged&head=$head"

            val request = gitRequest(connection)
                .url(url)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bodyStr = response.body?.string() ?: return@withContext null
                val json = JSONObject(bodyStr)

                GitDiffResponse(
                    path = json.optString("path", filePath),
                    staged = json.optBoolean("staged", staged),
                    diff = json.optString("diff", ""),
                    additions = json.optInt("additions", 0),
                    deletions = json.optInt("deletions", 0)
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "getDiff failed: ${e.message}")
            null
        }
    }

    suspend fun getLog(projectPath: String, limit: Int = 20, skip: Int = 0): List<GitCommitLog> =
        getLogResult(projectPath, limit, skip).getOrDefault(emptyList())

    /** Preserve the distinction between an empty repository and a failed read. */
    suspend fun getLogResult(projectPath: String, limit: Int = 20, skip: Int = 0, connection: GitConnection? = null, all: Boolean = false): Result<List<GitCommitLog>> = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(projectPath, "UTF-8")
            val request = gitRequest(connection)
                .url("$baseUrl/api/git/log?project=$enc&limit=$limit&skip=$skip&all=$all")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Git log read failed (${response.code})" }
                val bodyStr = checkNotNull(response.body?.string()) { "Missing Git response" }
                val json = JSONObject(bodyStr)
                check(json.optBoolean("success", true)) { json.optString("error").ifBlank { "Git log read failed" } }
                val arr = checkNotNull(json.optJSONArray("commits")) { "Missing Git commits" }
                val list = mutableListOf<GitCommitLog>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        GitCommitLog(
                            hash = obj.getString("hash"),
                            shortHash = obj.getString("shortHash"),
                            author = obj.getString("author"),
                            date = obj.getString("date"),
                            message = obj.getString("message"),
                            isUnpushed = obj.optBoolean("isUnpushed", false),
                            parents = parseStringArray(obj.optJSONArray("parents")),
                            refs = parseStringArray(obj.optJSONArray("refs")),
                        )
                    )
                }
                Result.success(list)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "getLog failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun getCommitDetails(projectPath: String, hash: String): GitCommitDetails? = withContext(Dispatchers.IO) {
        try {
            val encProj = URLEncoder.encode(projectPath, "UTF-8")
            val encHash = URLEncoder.encode(hash, "UTF-8")
            val request = gitRequest()
                .url("$baseUrl/api/git/commit/details?project=$encProj&hash=$encHash")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bodyStr = response.body?.string() ?: return@withContext null
                val json = JSONObject(bodyStr)
                if (!response.isSuccessful || !json.optBoolean("success", true)) return@withContext null
                val filesArr = json.optJSONArray("changedFiles") ?: JSONArray()
                val changedFiles = mutableListOf<GitCommitFileChange>()
                for (i in 0 until filesArr.length()) {
                    val fo = filesArr.getJSONObject(i)
                    changedFiles.add(
                        GitCommitFileChange(
                            path = fo.getString("path"),
                            status = fo.optString("status", "M"),
                            oldPath = fo.optString("oldPath", "").takeIf { it.isNotBlank() },
                        )
                    )
                }
                GitCommitDetails(
                    hash = json.getString("hash"),
                    shortHash = json.optString("shortHash", hash.take(7)),
                    author = json.optString("author", ""),
                    date = json.optString("date", ""),
                    subject = json.optString("subject", ""),
                    body = json.optString("body", ""),
                    changedFiles = changedFiles
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "getCommitDetails failed: ${e.message}")
            null
        }
    }

    suspend fun getCommitFileDiff(projectPath: String, hash: String, filePath: String): String? = withContext(Dispatchers.IO) {
        try {
            val encProj = URLEncoder.encode(projectPath, "UTF-8")
            val encHash = URLEncoder.encode(hash, "UTF-8")
            val encFile = URLEncoder.encode(filePath, "UTF-8")
            val request = gitRequest()
                .url("$baseUrl/api/git/commit/diff?project=$encProj&hash=$encHash&file=$encFile")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bodyStr = response.body?.string() ?: return@withContext null
                val json = JSONObject(bodyStr)
                json.optString("diff", "")
            }
        } catch (e: Exception) {
            Log.d(TAG, "getCommitFileDiff failed: ${e.message}")
            null
        }
    }

    suspend fun getCommitFileContent(projectPath: String, hash: String, filePath: String): String? = withContext(Dispatchers.IO) {
        try {
            val encProj = URLEncoder.encode(projectPath, "UTF-8")
            val encHash = URLEncoder.encode(hash, "UTF-8")
            val encFile = URLEncoder.encode(filePath, "UTF-8")
            val request = gitRequest()
                .url("$baseUrl/api/git/commit/content?project=$encProj&hash=$encHash&file=$encFile")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bodyStr = response.body?.string() ?: return@withContext null
                val json = JSONObject(bodyStr)
                if (json.optBoolean("success", true) && json.has("content") && !json.isNull("content"))
                    json.getString("content") else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.d(TAG, "getCommitFileContent failed: ${e.message}")
            null
        }
    }

    private fun parseStringArray(arr: JSONArray?): List<String> = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }.filter(String::isNotBlank)

    suspend fun reviewPost(
        action: String,
        payload: JSONObject,
        connection: GitConnection? = null,
    ): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val request = gitRequest(connection)
                .url("$baseUrl/api/git/review/$action")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: return@withContext null
                JSONObject(bodyStr).also { if (!response.isSuccessful) it.put("success", false) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "reviewPost($action) failed: ${e.message}")
            null
        }
    }
}

