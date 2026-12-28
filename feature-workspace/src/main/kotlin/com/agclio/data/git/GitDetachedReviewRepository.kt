package com.agclio.data.git

import android.content.Context
import com.agclio.core.resources.R
import com.agclio.data.daemon.GitApiClient
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RustPublicServices.GitConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Manual checkout and review only. Never assigns a worktree to an Agent. */
internal object GitDetachedReviewRepository {
    class Review internal constructor(
        internal val project: String,
        internal val runtimeId: String,
        internal val root: String,
        val path: String,
        val base: String,
        internal val commonDir: String,
        internal val adminDir: String,
    )

    private fun connection(runtimeId: String): GitConnection =
        GitConnection(RustPublicServices.gitConnectionScope(runtimeId))

    private fun parseReview(project: String, runtimeId: String, json: JSONObject): Review {
        check(json.optBoolean("success", false))
        val root = json.getString("root")
        val path = json.getString("path")
        val base = json.getString("base")
        val commonDir = json.getString("commonDir")
        val adminDir = json.getString("adminDir")
        check(root.isNotBlank() && path.isNotBlank() && GitReviewIdentity.validOid(base))
        return Review(project, runtimeId, root, path, base, commonDir, adminDir)
    }

    suspend fun create(
        context: Context,
        workspacePath: String,
        runtime: RuntimeEnvironment,
        expectedRoot: String,
        expectedHead: String,
    ): Result<Review> = guarded(context) {
        val project = workspacePath.removePrefix("file://")
        val payload = JSONObject()
            .put("project", project)
            .put("expectedRoot", expectedRoot)
            .put("expectedHead", expectedHead)
        val reply = checkNotNull(GitApiClient.reviewPost("create", payload, connection(runtime.id)))
        parseReview(project, runtime.id, reply)
    }

    suspend fun open(
        context: Context,
        workspacePath: String,
        runtime: RuntimeEnvironment,
        expectedRoot: String,
        path: String,
    ): Result<Review> = guarded(context) {
        val project = workspacePath.removePrefix("file://")
        val payload = JSONObject()
            .put("project", project)
            .put("expectedRoot", expectedRoot)
            .put("path", path)
        val reply = checkNotNull(GitApiClient.reviewPost("open", payload, connection(runtime.id)))
        parseReview(project, runtime.id, reply)
    }

    suspend fun inspect(context: Context, review: Review): Result<GitRepoSnapshot> = guarded(context) {
        val payload = JSONObject()
            .put("project", review.project)
            .put("root", review.root)
            .put("path", review.path)
            .put("base", review.base)
            .put("commonDir", review.commonDir)
            .put("adminDir", review.adminDir)
        val reply = checkNotNull(GitApiClient.reviewPost("inspect", payload, connection(review.runtimeId)))
        check(reply.optBoolean("success", false))
        val array = reply.optJSONArray("changes")
        val changes = buildList {
            if (array != null) {
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    add(
                        GitFileChange(
                            path = item.getString("path"),
                            status = item.getString("status"),
                            staged = item.optBoolean("staged", false),
                            untracked = item.optBoolean("untracked", false),
                        )
                    )
                }
            }
        }
        GitRepoSnapshot(review.path, "", 0, 0, changes.sortedBy { it.path }, emptyList())
    }

    suspend fun diff(context: Context, review: Review, change: GitFileChange): Result<String> = guarded(context) {
        check(!change.untracked)
        val payload = JSONObject()
            .put("project", review.project)
            .put("root", review.root)
            .put("path", review.path)
            .put("base", review.base)
            .put("commonDir", review.commonDir)
            .put("adminDir", review.adminDir)
            .put("file", change.path)
        val reply = checkNotNull(GitApiClient.reviewPost("diff", payload, connection(review.runtimeId)))
        check(reply.optBoolean("success", false))
        reply.optString("diff", "").ifBlank { context.getString(R.string.agclio_git_workbench_no_text_diff) }
    }

    private suspend fun <T> guarded(context: Context, block: suspend () -> T): Result<T> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(block())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Result.failure(IllegalStateException(context.getString(R.string.git_review_unconfirmed)))
            }
        }
}
