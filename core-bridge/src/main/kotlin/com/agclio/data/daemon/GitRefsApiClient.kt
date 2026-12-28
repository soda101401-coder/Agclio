package com.agclio.data.daemon

import android.util.Log
import com.agclio.data.local.RustPublicServices.GitConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

data class GitTagInfo(
    val name: String,
    val shortHash: String,
    val message: String = "",
    val date: String = "",
)

data class GitStashInfo(
    val stashRef: String,
    val branch: String = "",
    val message: String = "",
    val date: String = "",
)

/**
 * Extended Git refs (branch CRUD, tags, stash list/apply/pop/drop) backed by Rust endpoints under `/api/git/`.
 */
object GitRefsApiClient {
    private const val TAG = "GitRefsApiClient"

    suspend fun checkoutBranchDetailed(
        projectPath: String,
        branch: String,
        create: Boolean = false,
        startPoint: String = "",
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/checkout",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("branch", branch)
            put("create", create)
            if (startPoint.isNotBlank()) put("startPoint", startPoint)
        },
        connection = connection,
    )

    suspend fun deleteBranch(
        projectPath: String,
        branch: String,
        force: Boolean = false,
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/branch/delete",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("branch", branch)
            put("force", force)
        },
        connection = connection,
    )

    suspend fun renameBranch(
        projectPath: String,
        oldName: String,
        newName: String,
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/branch/rename",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("oldName", oldName)
            put("newName", newName)
        },
        connection = connection,
    )

    suspend fun mergeBranch(
        projectPath: String,
        branch: String,
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/branch/merge",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("branch", branch)
        },
        connection = connection,
    )

    suspend fun getTagsResult(
        projectPath: String,
        connection: GitConnection? = null,
    ): Result<List<GitTagInfo>> = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(projectPath, "UTF-8")
            val json = getJson("/api/git/tags?project=$enc", connection)
            val arr = json.optJSONArray("tags") ?: JSONArray()
            val tags = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        GitTagInfo(
                            name = obj.optString("name"),
                            shortHash = obj.optString("shortHash"),
                            message = obj.optString("message"),
                            date = obj.optString("date"),
                        ),
                    )
                }
            }
            Result.success(tags)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "getTagsResult failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun createTag(
        projectPath: String,
        name: String,
        target: String = "",
        message: String = "",
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/tag/create",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("name", name)
            if (target.isNotBlank()) put("target", target)
            if (message.isNotBlank()) put("message", message)
        },
        connection = connection,
    )

    suspend fun deleteTag(
        projectPath: String,
        name: String,
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/tag/delete",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("name", name)
        },
        connection = connection,
    )

    suspend fun getStashesResult(
        projectPath: String,
        connection: GitConnection? = null,
    ): Result<List<GitStashInfo>> = withContext(Dispatchers.IO) {
        try {
            val enc = URLEncoder.encode(projectPath, "UTF-8")
            val json = getJson("/api/git/stashes?project=$enc", connection)
            val arr = json.optJSONArray("stashes") ?: JSONArray()
            val stashes = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        GitStashInfo(
                            stashRef = obj.optString("stashRef"),
                            branch = obj.optString("branch"),
                            message = obj.optString("message"),
                            date = obj.optString("date"),
                        ),
                    )
                }
            }
            Result.success(stashes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "getStashesResult failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun stashPush(
        projectPath: String,
        message: String = "",
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/stash",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("message", message)
        },
        connection = connection,
    )

    suspend fun stashApply(
        projectPath: String,
        stashRef: String = "",
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/stash/apply",
        payload = JSONObject().apply {
            put("project", projectPath)
            if (stashRef.isNotBlank()) put("stashRef", stashRef)
        },
        connection = connection,
    )

    suspend fun stashPopRef(
        projectPath: String,
        stashRef: String = "",
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/stash/pop",
        payload = JSONObject().apply {
            put("project", projectPath)
            if (stashRef.isNotBlank()) put("stashRef", stashRef)
        },
        connection = connection,
    )

    suspend fun stashDrop(
        projectPath: String,
        stashRef: String,
        connection: GitConnection? = null,
    ): GitActionResult = postAction(
        path = "/api/git/stash/drop",
        payload = JSONObject().apply {
            put("project", projectPath)
            put("stashRef", stashRef)
        },
        connection = connection,
    )

    private fun getJson(pathAndQuery: String, connection: GitConnection? = null): JSONObject {
        val req = GitApiClient.gitRequest(connection).url("${GitApiClient.baseUrl}$pathAndQuery").get().build()
        GitApiClient.client.newCall(req).execute().use { res ->
            check(res.isSuccessful) { "Git request failed (${res.code})" }
            val json = JSONObject(checkNotNull(res.body?.string()) { "Missing Git response" })
            check(json.optBoolean("success", true)) { json.optString("error").ifBlank { "Git request failed" } }
            return json
        }
    }

    private fun postActionJson(path: String, payload: JSONObject, connection: GitConnection? = null): GitActionResult {
        val req = GitApiClient.gitRequest(connection)
            .url("${GitApiClient.baseUrl}$path")
            .post(payload.toString().toRequestBody(GitApiClient.JSON_MEDIA_TYPE))
            .build()
        GitApiClient.client.newCall(req).execute().use { res ->
            val json = try { JSONObject(res.body?.string().orEmpty()) } catch (_: Exception) { JSONObject() }
            return GitActionResult(
                success = res.isSuccessful && json.optBoolean("success", false),
                output = json.optString("output", ""),
                error = json.optString("error", if (res.isSuccessful) "" else "Git request failed (${res.code})"),
            )
        }
    }

    private suspend fun postAction(
        path: String,
        payload: JSONObject,
        connection: GitConnection?,
    ): GitActionResult = withContext(Dispatchers.IO) {
        try {
            postActionJson(path, payload, connection)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "postAction($path) failed: ${e.message}")
            GitActionResult(success = false, error = e.message ?: "Git action failed")
        }
    }
}
