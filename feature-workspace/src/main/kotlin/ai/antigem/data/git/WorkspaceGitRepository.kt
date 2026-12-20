package ai.antigem.data.git

import ai.antigem.core.resources.R

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import android.content.Context
import kotlinx.coroutines.CancellationException
import java.io.File

data class GitFileChange(
    val path: String,
    val status: String,
    val staged: Boolean,
    val untracked: Boolean,
    val additions: Int = 0,
    val deletions: Int = 0,
)

data class GitWorktreeEntry(
    val path: String,
    val branch: String,
    val head: String,
    val isMain: Boolean,
    val isCurrent: Boolean,
)

data class GitRepoSnapshot(
    val repoRoot: String,
    val branch: String,
    val ahead: Int,
    val behind: Int,
    val changes: List<GitFileChange>,
    val worktrees: List<GitWorktreeEntry>,
)

/** Typed failure for [WorkspaceGitRepository.inspect] so UI can present targeted guidance. */
sealed class GitInspectException(message: String, val rawDetail: String? = null) : IllegalStateException(message) {
    class RuntimeMissing(message: String, rawDetail: String? = null) : GitInspectException(message, rawDetail)
    class GitCliMissing(message: String, rawDetail: String? = null) : GitInspectException(message, rawDetail)
    class NotRepository(message: String, rawDetail: String? = null) : GitInspectException(message, rawDetail)
}

/**
 * Pure-Kotlin Git workbench repository backed by the active runtime's `git` CLI (`executeArgv`, no shell interpolation).
 */
object WorkspaceGitRepository {
    private val BRANCH_VALID = Regex("^[a-zA-Z0-9._/-]{1,80}$")

    private fun isMissingRuntime(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("not installed") ||
            lower.contains("linux environment is missing") ||
            lower.contains("unavailable")
    }

    private fun isMissingGitCli(exitCode: Int?, text: String): Boolean {
        if (exitCode == 127) return true
        val lower = text.lowercase()
        return lower.contains("executable not found") ||
            lower.contains("git: not found") ||
            lower.contains("not found") ||
            lower.contains("no such file")
    }

    fun siblingWorktreePath(repoRoot: String, branchName: String): String {
        val cleanRoot = repoRoot.trimEnd('/')
        val parent = cleanRoot.substringBeforeLast('/', "")
        val repoName = cleanRoot.substringAfterLast('/').ifBlank { "repo" }
        val slug = branchName.trim()
            .replace(Regex("[^a-zA-Z0-9._-]+"), "-")
            .trim('-')
            .ifBlank { "branch" }
        return if (parent.isBlank()) "/$repoName-wt-$slug" else "$parent/$repoName-wt-$slug"
    }

    fun isValidBranchName(branch: String): Boolean {
        val trimmed = branch.trim()
        return trimmed.isNotEmpty() &&
            BRANCH_VALID.matches(trimmed) &&
            !trimmed.startsWith("-") &&
            !trimmed.startsWith("/") &&
            !trimmed.endsWith("/") &&
            !trimmed.contains("..") &&
            !trimmed.endsWith(".lock")
    }

    suspend fun inspect(context: Context, workspacePath: String): Result<GitRepoSnapshot> =
        inspect(context, workspacePath, RuntimeEnvironments.current(context))

    /** Keep every read in the same runtime; Git previews can run before the tab is selected. */
    suspend fun inspect(context: Context, workspacePath: String, runtime: RuntimeEnvironment): Result<GitRepoSnapshot> = runCatching {
        suspend fun read(subcommand: List<String>, workingDir: String) =
            runtime.executeArgv(
                listOf("git", "--no-optional-locks", "-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null") + subcommand,
                timeoutSeconds = 15,
                workingDir = workingDir,
            )
        val dir = RuntimeEnvironments.projectPathForRuntime(context, runtime, workspacePath)
            .takeIf { it.isNotBlank() } ?: error(context.getString(R.string.agclio_git_workbench_path_missing))
        val topRes = try {
            read(listOf("rev-parse", "--show-toplevel"), dir)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val detail = t.message.orEmpty()
            when {
                isMissingRuntime(detail) -> throw GitInspectException.RuntimeMissing(
                    context.getString(R.string.workspace_guidance_git_runtime_missing_title),
                    detail,
                )
                isMissingGitCli(null, detail) -> throw GitInspectException.GitCliMissing(
                    context.getString(R.string.workspace_guidance_git_cli_missing_title),
                    detail,
                )
                else -> throw t
            }
        }
        if (topRes.exitCode != 0 || topRes.output.isBlank()) {
            val rawOut = topRes.output.trim()
            when {
                isMissingRuntime(rawOut) -> throw GitInspectException.RuntimeMissing(
                    context.getString(R.string.workspace_guidance_git_runtime_missing_title),
                    rawOut.ifBlank { null },
                )
                isMissingGitCli(topRes.exitCode, rawOut) -> throw GitInspectException.GitCliMissing(
                    context.getString(R.string.workspace_guidance_git_cli_missing_title),
                    rawOut.ifBlank { null },
                )
                else -> throw GitInspectException.NotRepository(
                    context.getString(R.string.agclio_git_workbench_not_repo),
                    rawOut.ifBlank { null },
                )
            }
        }
        val repoRoot = topRes.output.lineSequence().firstOrNull()?.trim().orEmpty()
        val statusRes = read(listOf("status", "--porcelain=v1", "-b"), repoRoot)
        if (statusRes.exitCode != 0) error(statusRes.output.ifBlank { context.getString(R.string.agclio_git_workbench_status_failed) })

        val numstat = mutableMapOf<String, Pair<Int, Int>>()
        fun mergeNumstat(raw: String) {
            for (line in raw.lineSequence()) {
                val parts = line.split('\t')
                if (parts.size < 3) continue
                val add = parts[0].toIntOrNull() ?: 0
                val del = parts[1].toIntOrNull() ?: 0
                val p = parts[2].trim()
                val prev = numstat[p]
                numstat[p] = if (prev == null) add to del else (prev.first + add) to (prev.second + del)
            }
        }
        // A branch header without file rows cannot use either numstat result.
        if (statusRes.output.lineSequence().any { it.isNotBlank() && !it.startsWith("## ") }) {
            read(listOf("diff", "--no-ext-diff", "--no-textconv", "--numstat"), repoRoot)
                .takeIf { it.exitCode == 0 }?.let { mergeNumstat(it.output) }
            read(listOf("diff", "--cached", "--no-ext-diff", "--no-textconv", "--numstat"), repoRoot)
                .takeIf { it.exitCode == 0 }?.let { mergeNumstat(it.output) }
        }

        var branch = "HEAD"
        var ahead = 0
        var behind = 0
        val changes = mutableListOf<GitFileChange>()
        for (line in statusRes.output.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("## ")) {
                val header = line.removePrefix("## ").trim()
                branch = header.substringBefore("...").substringBefore(" [").removePrefix("No commits yet on ").trim().ifBlank { "HEAD" }
                Regex("ahead (\\d+)").find(header)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { ahead = it }
                Regex("behind (\\d+)").find(header)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { behind = it }
                continue
            }
            if (line.length < 4) continue
            val x = line[0]
            val y = line[1]
            val rawPath = line.substring(3).trim()
            val path = rawPath.substringAfter(" -> ").trim('"')
            val untracked = x == '?' && y == '?'
            val staged = !untracked && x != ' '
            val statusCode = when {
                untracked -> "?"
                x == 'A' || y == 'A' -> "A"
                x == 'D' || y == 'D' -> "D"
                x == 'R' || y == 'R' -> "R"
                else -> "M"
            }
            val stats = numstat[path] ?: (0 to 0)
            changes += GitFileChange(
                path = path,
                status = statusCode,
                staged = staged,
                untracked = untracked,
                additions = stats.first,
                deletions = stats.second,
            )
        }

        val wtRes = read(listOf("worktree", "list", "--porcelain", "-z"), repoRoot)
        val worktrees = if (wtRes.exitCode == 0) parseWorktrees(wtRes.output, repoRoot) else emptyList()

        GitRepoSnapshot(
            repoRoot = repoRoot,
            branch = branch,
            ahead = ahead,
            behind = behind,
            changes = changes,
            worktrees = worktrees,
        )
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun fileDiff(
        context: Context, repoRoot: String, change: GitFileChange,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context),
    ): Result<String> = runCatching {
        if (change.untracked) {
            val res = runtime.executeArgv(listOf("head", "-c", "32768", "--", change.path), timeoutSeconds = 10, workingDir = repoRoot)
            var lineCount = 0
            val body = buildString {
                for (line in res.output.lineSequence()) {
                    if (lineCount > 0) append('\n')
                    append('+').append(line)
                    lineCount++
                }
            }
            "@@ -0,0 +1,$lineCount @@ (${context.getString(R.string.agclio_git_workbench_untracked_file)})\n$body"
        } else {
            val headDiff = runtime.executeArgv(listOf("git", "diff", "HEAD", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            val text = when {
                headDiff.exitCode == 0 && headDiff.output.isNotBlank() -> headDiff.output
                headDiff.exitCode != 0 && change.staged && runtime.executeArgv(
                    listOf("git", "rev-parse", "--verify", "--quiet", "HEAD"),
                    timeoutSeconds = 15, workingDir = repoRoot,
                ).exitCode == 1 -> {
                    val emptyTree = runtime.executeArgv(
                        listOf("git", "hash-object", "-t", "tree", "--no-filters", "/dev/null"),
                        timeoutSeconds = 15, workingDir = repoRoot,
                    )
                    check(emptyTree.exitCode == 0 && emptyTree.output.isNotBlank()) {
                        context.getString(R.string.agclio_git_workbench_diff_failed)
                    }
                    val diff = runtime.executeArgv(
                        listOf("git", "diff", "--no-ext-diff", "--no-textconv", emptyTree.output.trim(), "--", change.path),
                        timeoutSeconds = 15, workingDir = repoRoot,
                    )
                    check(diff.exitCode == 0) { context.getString(R.string.agclio_git_workbench_diff_failed) }
                    diff.output
                }
                else -> runtime.executeArgv(
                    listOf("git", "diff", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot,
                ).output
            }
            text.ifBlank { context.getString(R.string.agclio_git_workbench_no_text_diff) }
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun discardFile(
        context: Context, repoRoot: String, change: GitFileChange,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context),
    ): Result<Unit> = runCatching {
        if (change.untracked) {
            val res = runtime.executeArgv(listOf("git", "clean", "-f", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            if (res.exitCode != 0) error(res.output.ifBlank { context.getString(R.string.agclio_git_workbench_delete_untracked_failed) })
        } else {
            if (change.staged) {
                runtime.executeArgv(listOf("git", "reset", "HEAD", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            }
            val res = runtime.executeArgv(listOf("git", "checkout", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            if (res.exitCode != 0) error(res.output.ifBlank { context.getString(R.string.agclio_git_workbench_restore_failed) })
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun commit(
        context: Context, repoRoot: String, message: String, push: Boolean,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context),
    ): Result<String> = runCatching {
        val cleanMsg = message.trim()
        require(cleanMsg.isNotEmpty()) { context.getString(R.string.agclio_git_workbench_commit_message_required) }
        val addRes = runtime.executeArgv(listOf("git", "add", "-A"), timeoutSeconds = 20, workingDir = repoRoot)
        if (addRes.exitCode != 0) error(addRes.output.ifBlank { context.getString(R.string.agclio_git_workbench_git_add_failed) })
        val commitRes = runtime.executeArgv(listOf("git", "commit", "-m", cleanMsg), timeoutSeconds = 30, workingDir = repoRoot)
        if (commitRes.exitCode != 0) error(commitRes.output.ifBlank { context.getString(R.string.agclio_git_workbench_git_commit_failed) })
        if (!push) return@runCatching context.getString(R.string.agclio_git_workbench_committed, cleanMsg)
        val pushRes = runtime.executeArgv(listOf("git", "push"), timeoutSeconds = 60, workingDir = repoRoot)
        if (pushRes.exitCode != 0) {
            val branchRes = runtime.executeArgv(listOf("git", "rev-parse", "--abbrev-ref", "HEAD"), timeoutSeconds = 10, workingDir = repoRoot)
            val branch = branchRes.output.trim()
            if (branch.isNotBlank() && branch != "HEAD" && pushRes.output.contains("no upstream", ignoreCase = true)) {
                val upRes = runtime.executeArgv(listOf("git", "push", "-u", "origin", branch), timeoutSeconds = 60, workingDir = repoRoot)
                if (upRes.exitCode != 0) error(upRes.output.ifBlank { context.getString(R.string.agclio_git_workbench_git_push_failed) })
            } else {
                error(pushRes.output.ifBlank { context.getString(R.string.agclio_git_workbench_git_push_failed) })
            }
        }
        context.getString(R.string.agclio_git_workbench_pushed, cleanMsg)
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun createWorktree(
        context: Context, repoRoot: String, branchName: String,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context),
    ): Result<GitWorktreeEntry> = runCatching {
        val branch = branchName.trim()
        require(isValidBranchName(branch)) { context.getString(R.string.agclio_git_workbench_invalid_branch) }
        val targetPath = siblingWorktreePath(repoRoot, branch)
        require(!File(targetPath).exists()) { context.getString(R.string.agclio_git_workbench_target_exists, targetPath) }
        val existsRes = runtime.executeArgv(listOf("git", "show-ref", "--verify", "--quiet", "refs/heads/$branch"), timeoutSeconds = 10, workingDir = repoRoot)
        val argv = if (existsRes.exitCode == 0) {
            listOf("git", "worktree", "add", targetPath, branch)
        } else {
            listOf("git", "worktree", "add", "-b", branch, targetPath)
        }
        val addRes = runtime.executeArgv(argv, timeoutSeconds = 30, workingDir = repoRoot)
        if (addRes.exitCode != 0) error(addRes.output.ifBlank { context.getString(R.string.agclio_git_workbench_create_failed) })
        GitWorktreeEntry(
            path = targetPath,
            branch = branch,
            head = "",
            isMain = false,
            isCurrent = false,
        )
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun removeWorktree(
        context: Context, repoRoot: String, worktreePath: String,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context),
    ): Result<Unit> = runCatching {
        val res = runtime.executeArgv(listOf("git", "worktree", "remove", worktreePath), timeoutSeconds = 30, workingDir = repoRoot)
        if (res.exitCode != 0) error(res.output.ifBlank { context.getString(R.string.agclio_git_workbench_worktree_remove_failed) })
    }.onFailure { if (it is CancellationException) throw it }

    private fun parseWorktrees(porcelain: String, currentRoot: String): List<GitWorktreeEntry> {
        val blocks = porcelain.split("\u0000\u0000").filter { it.isNotBlank() }
        val normalizedCurrent = currentRoot.trimEnd('/')
        return blocks.mapIndexedNotNull { idx, block ->
            var path = ""
            var head = ""
            var branch = ""
            var bare = false
            for (line in block.split('\u0000')) {
                when {
                    line.startsWith("worktree ") -> path = line.removePrefix("worktree ")
                    line.startsWith("HEAD ") -> head = line.removePrefix("HEAD ").trim()
                    line.startsWith("branch ") -> branch = line.removePrefix("branch ").trim().removePrefix("refs/heads/")
                    line == "bare" -> bare = true
                    line == "detached" && branch.isBlank() -> branch = "detached@${head.take(7).ifBlank { "HEAD" }}"
                }
            }
            if (path.isBlank() || bare) return@mapIndexedNotNull null
            GitWorktreeEntry(
                path = path,
                branch = branch.ifBlank { head.ifBlank { "HEAD" } },
                head = head,
                isMain = idx == 0,
                isCurrent = path.trimEnd('/') == normalizedCurrent,
            )
        }
    }
}
