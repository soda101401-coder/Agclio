package ai.antigem.data.git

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

/**
 * Pure-Kotlin Git workbench repository backed by the active runtime's `git` CLI (`executeArgv`, no shell interpolation).
 */
object WorkspaceGitRepository {
    private val BRANCH_VALID = Regex("^[a-zA-Z0-9._/-]{1,80}$")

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

    suspend fun inspect(context: Context, workspacePath: String): Result<GitRepoSnapshot> = runCatching {
        val runtime = RuntimeEnvironments.current(context)
        val dir = RuntimeEnvironments.projectPathForRuntime(context, runtime, workspacePath)
            .takeIf { it.isNotBlank() } ?: error("工作区路径为空")
        val topRes = runtime.executeArgv(listOf("git", "rev-parse", "--show-toplevel"), timeoutSeconds = 15, workingDir = dir)
        if (topRes.exitCode != 0 || topRes.output.isBlank()) {
            error("当前目录不是 Git 仓库")
        }
        val repoRoot = topRes.output.lineSequence().firstOrNull()?.trim().orEmpty()
        val statusRes = runtime.executeArgv(listOf("git", "status", "--porcelain=v1", "-b"), timeoutSeconds = 15, workingDir = repoRoot)
        if (statusRes.exitCode != 0) error(statusRes.output.ifBlank { "读取 git status 失败" })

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
        runtime.executeArgv(listOf("git", "diff", "--numstat"), timeoutSeconds = 15, workingDir = repoRoot)
            .takeIf { it.exitCode == 0 }?.let { mergeNumstat(it.output) }
        runtime.executeArgv(listOf("git", "diff", "--cached", "--numstat"), timeoutSeconds = 15, workingDir = repoRoot)
            .takeIf { it.exitCode == 0 }?.let { mergeNumstat(it.output) }

        val lines = statusRes.output.lines().filter { it.isNotBlank() }
        var branch = "HEAD"
        var ahead = 0
        var behind = 0
        val changes = mutableListOf<GitFileChange>()
        for (line in lines) {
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

        val wtRes = runtime.executeArgv(listOf("git", "worktree", "list", "--porcelain"), timeoutSeconds = 15, workingDir = repoRoot)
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

    suspend fun fileDiff(context: Context, repoRoot: String, change: GitFileChange): Result<String> = runCatching {
        val runtime = RuntimeEnvironments.current(context)
        if (change.untracked) {
            val res = runtime.executeArgv(listOf("head", "-c", "32768", "--", change.path), timeoutSeconds = 10, workingDir = repoRoot)
            val body = res.output.lines().joinToString("\n") { "+$it" }
            "@@ -0,0 +1,${res.output.lines().size} @@ (未追踪新文件)\n$body"
        } else {
            val headDiff = runtime.executeArgv(listOf("git", "diff", "HEAD", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            val text = if (headDiff.exitCode == 0 && headDiff.output.isNotBlank()) headDiff.output
            else runtime.executeArgv(listOf("git", "diff", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot).output
            text.ifBlank { "（该文件为二进制或无文本差异）" }
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun discardFile(context: Context, repoRoot: String, change: GitFileChange): Result<Unit> = runCatching {
        val runtime = RuntimeEnvironments.current(context)
        if (change.untracked) {
            val res = runtime.executeArgv(listOf("git", "clean", "-f", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            if (res.exitCode != 0) error(res.output.ifBlank { "删除未追踪文件失败" })
        } else {
            if (change.staged) {
                runtime.executeArgv(listOf("git", "reset", "HEAD", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            }
            val res = runtime.executeArgv(listOf("git", "checkout", "--", change.path), timeoutSeconds = 15, workingDir = repoRoot)
            if (res.exitCode != 0) error(res.output.ifBlank { "还原文件改动失败" })
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun commit(context: Context, repoRoot: String, message: String, push: Boolean): Result<String> = runCatching {
        val cleanMsg = message.trim()
        require(cleanMsg.isNotEmpty()) { "请输入提交说明" }
        val runtime = RuntimeEnvironments.current(context)
        val addRes = runtime.executeArgv(listOf("git", "add", "-A"), timeoutSeconds = 20, workingDir = repoRoot)
        if (addRes.exitCode != 0) error(addRes.output.ifBlank { "git add 失败" })
        val commitRes = runtime.executeArgv(listOf("git", "commit", "-m", cleanMsg), timeoutSeconds = 30, workingDir = repoRoot)
        if (commitRes.exitCode != 0) error(commitRes.output.ifBlank { "git commit 失败" })
        if (!push) return@runCatching "已本地提交：$cleanMsg"
        val pushRes = runtime.executeArgv(listOf("git", "push"), timeoutSeconds = 60, workingDir = repoRoot)
        if (pushRes.exitCode != 0) {
            val branchRes = runtime.executeArgv(listOf("git", "rev-parse", "--abbrev-ref", "HEAD"), timeoutSeconds = 10, workingDir = repoRoot)
            val branch = branchRes.output.trim()
            if (branch.isNotBlank() && branch != "HEAD" && pushRes.output.contains("no upstream", ignoreCase = true)) {
                val upRes = runtime.executeArgv(listOf("git", "push", "-u", "origin", branch), timeoutSeconds = 60, workingDir = repoRoot)
                if (upRes.exitCode != 0) error(upRes.output.ifBlank { "git push 失败" })
            } else {
                error(pushRes.output.ifBlank { "git push 失败" })
            }
        }
        "已提交并推送：$cleanMsg"
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun createWorktree(context: Context, repoRoot: String, branchName: String): Result<GitWorktreeEntry> = runCatching {
        val branch = branchName.trim()
        require(isValidBranchName(branch)) { "分支名不合法（仅支持字母、数字、. _ / -，不能以 - 或 / 开头）" }
        val targetPath = siblingWorktreePath(repoRoot, branch)
        require(!File(targetPath).exists()) { "目标目录已存在：$targetPath" }
        val runtime = RuntimeEnvironments.current(context)
        val existsRes = runtime.executeArgv(listOf("git", "show-ref", "--verify", "--quiet", "refs/heads/$branch"), timeoutSeconds = 10, workingDir = repoRoot)
        val argv = if (existsRes.exitCode == 0) {
            listOf("git", "worktree", "add", targetPath, branch)
        } else {
            listOf("git", "worktree", "add", "-b", branch, targetPath)
        }
        val addRes = runtime.executeArgv(argv, timeoutSeconds = 30, workingDir = repoRoot)
        if (addRes.exitCode != 0) error(addRes.output.ifBlank { "创建 Worktree 失败" })
        GitWorktreeEntry(
            path = targetPath,
            branch = branch,
            head = "",
            isMain = false,
            isCurrent = false,
        )
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun removeWorktree(context: Context, repoRoot: String, worktreePath: String): Result<Unit> = runCatching {
        val runtime = RuntimeEnvironments.current(context)
        val res = runtime.executeArgv(listOf("git", "worktree", "remove", worktreePath), timeoutSeconds = 30, workingDir = repoRoot)
        if (res.exitCode != 0) error(res.output.ifBlank { "移除 Worktree 失败（如有未提交改动请先清理）" })
    }.onFailure { if (it is CancellationException) throw it }

    private fun parseWorktrees(porcelain: String, currentRoot: String): List<GitWorktreeEntry> {
        val blocks = porcelain.trim().split(Regex("\\r?\\n\\r?\\n")).filter { it.isNotBlank() }
        val normalizedCurrent = currentRoot.trimEnd('/')
        return blocks.mapIndexedNotNull { idx, block ->
            var path = ""
            var head = ""
            var branch = ""
            var bare = false
            for (line in block.lines()) {
                when {
                    line.startsWith("worktree ") -> path = line.removePrefix("worktree ").trim()
                    line.startsWith("HEAD ") -> head = line.removePrefix("HEAD ").trim().take(7)
                    line.startsWith("branch ") -> branch = line.removePrefix("branch ").trim().removePrefix("refs/heads/")
                    line == "bare" -> bare = true
                    line == "detached" && branch.isBlank() -> branch = "detached@${head.ifBlank { "HEAD" }}"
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
