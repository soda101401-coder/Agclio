package ai.antigem.data.git

import ai.antigem.core.resources.R
import ai.antigem.data.local.SharedProjectGitScope
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** Manual checkout and review only. Never assigns a worktree to an Agent. */
internal object GitDetachedReviewRepository {
    class Review internal constructor(
        internal val scope: SharedProjectGitScope,
        internal val root: String,
        internal val commonIdentity: String,
        internal val worktreeIdentity: String,
        val path: String,
        val base: String,
    )

    private suspend fun SharedProjectGitScope.read(args: List<String>, cwd: String = directory): String {
        val result = git(args, cwd)
        check(result.exitCode == 0)
        return result.output.removeSuffix("\n")
    }

    private suspend fun SharedProjectGitScope.common(cwd: String) =
        identity(read(listOf("rev-parse", "--path-format=absolute", "--git-common-dir"), cwd))

    /** Git may call clean/process while diffing worktree files even with textconv disabled. */
    private suspend fun SharedProjectGitScope.filtersOff(cwd: String): List<String> {
        val filters = git(listOf("config", "--name-only", "--get-regexp",
            "^filter\\..*\\.(process|clean|smudge|required)$"), cwd)
        check(filters.exitCode in 0..1)
        val driver = Regex("filter\\.([a-zA-Z0-9_.-]{1,80})\\.(?:process|clean|smudge|required)")
        val names = if (filters.exitCode == 1) emptyList() else filters.output.lineSequence()
            .filter { it.isNotBlank() }.map { checkNotNull(driver.matchEntire(it)).groupValues[1] }.distinct().toList()
        check(names.size <= 64)
        return names.flatMap { name -> listOf("-c", "filter.$name.process=", "-c", "filter.$name.clean=",
            "-c", "filter.$name.smudge=", "-c", "filter.$name.required=false") }
    }

    suspend fun create(context: Context, scope: SharedProjectGitScope, expectedRoot: String, expectedHead: String): Result<Review> =
        guarded(context) {
            val root = scope.read(listOf("rev-parse", "--show-toplevel"))
            check(root == expectedRoot)
            val common = scope.common(root)
            val source = scope.identity(root)
            val head = scope.read(listOf("rev-parse", "--verify", "HEAD^{commit}"), root)
            check(GitReviewIdentity.validOid(expectedHead) && head == expectedHead)
            val path = GitReviewIdentity.sibling(root, head, UUID.randomUUID().toString().replace("-", "").take(12))
            check(!scope.hostPath(path).exists())
            val filtersOff = scope.filtersOff(root)
            scope.verify()
            check(scope.identity(root) == source && scope.common(root) == common &&
                scope.read(listOf("rev-parse", "--verify", "HEAD^{commit}"), root) == head)
            val added = scope.git(filtersOff + listOf("worktree", "add", "--detach", "--", path, head), root, timeout = 45)
            check(added.exitCode == 0)
            // A timeout or failed proof never triggers retry, cleanup, merge or checkout of any branch.
            val review = bind(scope, root, path, common)
            check(scope.read(listOf("rev-parse", "--verify", "HEAD^{commit}"), path) == head)
            review
        }

    suspend fun open(context: Context, scope: SharedProjectGitScope, expectedRoot: String, path: String): Result<Review> =
        guarded(context) {
            val root = scope.read(listOf("rev-parse", "--show-toplevel"))
            check(root == expectedRoot)
            bind(scope, root, path, scope.common(root))
        }

    private suspend fun bind(scope: SharedProjectGitScope, root: String, path: String, common: String): Review {
        val base = checkNotNull(GitReviewIdentity.base(path))
        check(path.substringBeforeLast('/') == root.substringBeforeLast('/'))
        val registration = scope.read(listOf("worktree", "list", "--porcelain", "-z"), root)
        check(GitReviewIdentity.registeredDetached(registration, path))
        check(scope.read(listOf("rev-parse", "--show-toplevel"), path) == path &&
            scope.common(path) == common &&
            scope.read(listOf("rev-parse", "--verify", "$base^{commit}"), path) == base)
        return Review(scope, root, common, scope.identity(path), path, base)
    }

    suspend fun inspect(context: Context, review: Review): Result<GitRepoSnapshot> = guarded(context) {
        val current = bind(review.scope, review.root, review.path, review.commonIdentity)
        check(current.worktreeIdentity == review.worktreeIdentity)
        val tracked = review.scope.read(review.scope.filtersOff(review.path) +
            listOf("diff", "--no-ext-diff", "--no-textconv", "--no-renames",
            "--name-status", "-z", review.base, "--"), review.path)
            .split('\u0000').filter { it.isNotEmpty() }
        check(tracked.size % 2 == 0)
        val untracked = review.scope.read(listOf("ls-files", "--others", "--exclude-standard", "-z"), review.path)
            .split('\u0000').filter { it.isNotEmpty() }
        val changes = tracked.chunked(2).map { (status, path) -> GitFileChange(path, status, false, false) } +
            untracked.map { GitFileChange(it, "?", false, true) }
        check(bind(review.scope, review.root, review.path, review.commonIdentity).worktreeIdentity == review.worktreeIdentity)
        GitRepoSnapshot(review.path, "", 0, 0, changes.sortedBy { it.path }, emptyList())
    }

    suspend fun diff(context: Context, review: Review, change: GitFileChange): Result<String> = guarded(context) {
        check(!change.untracked)
        check(bind(review.scope, review.root, review.path, review.commonIdentity).worktreeIdentity == review.worktreeIdentity)
        val diff = review.scope.read(review.scope.filtersOff(review.path) + listOf("diff", "--no-color", "--no-ext-diff", "--no-textconv", "--no-renames", review.base, "--", change.path),
            review.path)
        check(bind(review.scope, review.root, review.path, review.commonIdentity).worktreeIdentity == review.worktreeIdentity)
        diff.ifBlank { context.getString(R.string.agclio_git_workbench_no_text_diff) }
    }

    private suspend fun <T> guarded(context: Context, block: suspend () -> T): Result<T> =
        withContext(Dispatchers.IO) {
            try { Result.success(block()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { Result.failure(IllegalStateException(context.getString(R.string.git_review_unconfirmed))) }
        }
}
