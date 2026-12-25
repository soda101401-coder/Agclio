package ai.antigem.data.git

import ai.antigem.core.resources.R

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.GitFileStatus
import android.content.Context
import kotlinx.coroutines.CancellationException
import ai.antigem.data.session.WorkspaceWorktreesClient
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.serialization.json.*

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
    val worktreeId:String="",
    val repositoryId:String="",
    val locked:Boolean=false,
    val prunable:Boolean=false,
    val leases:Int=0,
)

data class GitRepoSnapshot(
    val repoRoot: String,
    val branch: String,
    val ahead: Int,
    val behind: Int,
    val changes: List<GitFileChange>,
    val worktrees: List<GitWorktreeEntry>,
    val repositoryId:String="",
    val statusKnown:Boolean=true,
    val ownerScope: String?=null,
)

/** Typed failure for [WorkspaceGitRepository.inspect] so UI can present targeted guidance. */
sealed class GitInspectException(message: String, val rawDetail: String? = null) : IllegalStateException(message) {
    class RuntimeMissing(message: String, rawDetail: String? = null) : GitInspectException(message, rawDetail)
    class GitCliMissing(message: String, rawDetail: String? = null) : GitInspectException(message, rawDetail)
    class NotRepository(message: String, rawDetail: String? = null) : GitInspectException(message, rawDetail)
}

/**
 * Workbench projection; shared projects always run through scoped Rust Git.
 * Guest-private reads use the native worktree owner; legacy write paths remain explicit.
 */
object WorkspaceGitRepository {
    private fun connection(runtime: RuntimeEnvironment) =
        RustPublicServices.GitConnection(RustPublicServices.gitConnectionScope(runtime.id), runtime.id)

    private fun checkConnection(connection: RustPublicServices.GitConnection) {
        check(!AuthPreferences.isRemoteEndpoint() &&
            connection.scope == RustPublicServices.gitConnectionScope(connection.runtimeId)) {
            "Git 所属连接或运行环境已切换，请刷新仓库。"
        }
    }

    private fun shared(context: Context, path: String) = !AuthPreferences.isRemoteEndpoint() &&
        RustPublicServices.gitOwnsSharedProject(context, path)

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

    fun isValidBranchName(branch:String):Boolean=branch.isNotBlank()&&!branch.startsWith('-')&&branch.none(Char::isISOControl)

    private fun row(raw:JsonObject)=GitWorktreeEntry(
        path=raw.getValue("path").jsonPrimitive.content,branch=raw.getValue("branch").jsonPrimitive.content,head=raw.getValue("head").jsonPrimitive.content,
        isMain=raw.getValue("isMain").jsonPrimitive.boolean,isCurrent=raw.getValue("isCurrent").jsonPrimitive.boolean,
        worktreeId=raw.getValue("worktreeId").jsonPrimitive.content,repositoryId=raw.getValue("repositoryId").jsonPrimitive.content,
        locked=raw.getValue("locked").jsonPrimitive.boolean,prunable=raw.getValue("prunable").jsonPrimitive.boolean,leases=raw.getValue("leases").jsonPrimitive.int)
    private suspend fun worktreeList(context:Context,path:String,runtime:RuntimeEnvironment):Pair<JsonObject,List<GitWorktreeEntry>> {
        val reply=WorkspaceWorktreesClient.request(context,runtime,"list",path)
        return reply to reply.getValue("worktrees").jsonArray.map{row(it.jsonObject)}
    }
    suspend fun selectWorktree(context:Context,repoRoot:String,target:String,runtime:RuntimeEnvironment,repositoryId:String?=null):Result<GitWorktreeEntry> = runCatching{
        val path=if(AuthPreferences.isRemoteEndpoint())repoRoot.removePrefix("file://") else RuntimeEnvironments.projectPathForRuntime(context,runtime,repoRoot)
        row(WorkspaceWorktreesClient.request(context,runtime,"select",path,path=target,repositoryId=repositoryId).getValue("worktree").jsonObject)
    }.onFailure { if(it is CancellationException)throw it }

    private fun projectChanges(staged: List<GitFileStatus>, unstaged: List<GitFileStatus>, untracked: List<GitFileStatus>): List<GitFileChange> {
        val tracked = (staged + unstaged).groupBy { it.path }.map { (path, rows) ->
            val code = listOf("A", "D", "R").firstOrNull { candidate -> rows.any { it.status == candidate } } ?: "M"
            GitFileChange(path, code, rows.any { it.staged }, false, rows.sumOf { it.additions }, rows.sumOf { it.deletions })
        }
        return tracked + untracked.map { GitFileChange(it.path, "?", false, true) }
    }

    private fun nativeFiles(status: JsonObject, key: String): List<GitFileStatus> =
        status.getValue(key).jsonArray.map { element ->
            val file = element.jsonObject
            GitFileStatus(file.getValue("path").jsonPrimitive.content,
                file["oldPath"]?.jsonPrimitive?.contentOrNull, file.getValue("status").jsonPrimitive.content,
                file.getValue("staged").jsonPrimitive.boolean, file.getValue("additions").jsonPrimitive.int,
                file.getValue("deletions").jsonPrimitive.int)
        }

    suspend fun inspect(context: Context, workspacePath: String): Result<GitRepoSnapshot> =
        inspect(context, workspacePath, RuntimeEnvironments.current(context))

    /** Keep every read in the same runtime; Git previews can run before the tab is selected. */
    suspend fun inspect(context: Context, workspacePath: String, runtime: RuntimeEnvironment): Result<GitRepoSnapshot> = runCatching {
        if(AuthPreferences.isRemoteEndpoint()){
            val (reply,worktrees)=worktreeList(context,workspacePath.removePrefix("file://"),runtime)
            return@runCatching GitRepoSnapshot(reply.getValue("repoRoot").jsonPrimitive.content,worktrees.firstOrNull{it.isCurrent}?.branch.orEmpty(),0,0,emptyList(),worktrees,reply.getValue("repositoryId").jsonPrimitive.content,statusKnown=false)
        }
        if (shared(context, workspacePath)) {
            val scope = connection(runtime)
            checkConnection(scope)
            val status = GitApiClient.getStatus(workspacePath, stats = true, connection = scope)
                ?: error(context.getString(R.string.agclio_git_workbench_status_failed))
            checkConnection(scope)
            status.error?.let { detail ->
                when {
                    isMissingRuntime(detail) -> throw GitInspectException.RuntimeMissing(
                        context.getString(R.string.workspace_guidance_git_runtime_missing_title), detail,
                    )
                    isMissingGitCli(null, detail) -> throw GitInspectException.GitCliMissing(
                        context.getString(R.string.workspace_guidance_git_cli_missing_title), detail,
                    )
                    else -> error(detail)
                }
            }
            if (!status.isGitRepo) throw GitInspectException.NotRepository(
                context.getString(R.string.agclio_git_workbench_not_repo),
            )
            val dir = RuntimeEnvironments.projectPathForRuntime(context, runtime, workspacePath.removePrefix("file://"))
            val (reply, worktrees) = worktreeList(context, dir, runtime)
            checkConnection(scope)
            return@runCatching GitRepoSnapshot(
                repoRoot = reply.getValue("repoRoot").jsonPrimitive.content,
                branch = status.branch.ifBlank { "HEAD" },
                ahead = status.ahead,
                behind = status.behind,
                changes = projectChanges(status.stagedFiles, status.unstagedFiles, status.untrackedFiles),
                worktrees = worktrees,
                repositoryId = reply.getValue("repositoryId").jsonPrimitive.content,
            )
        }
        val dir = RuntimeEnvironments.projectPathForRuntime(context, runtime, workspacePath.removePrefix("file://"))
            .takeIf { it.isNotBlank() } ?: error(context.getString(R.string.agclio_git_workbench_path_missing))
        val owner = connection(runtime)
        checkConnection(owner)
        val reply = try {
            WorkspaceWorktreesClient.request(context, runtime, "inspect", dir)
        } catch (ce: CancellationException) {
            throw ce
        } catch (failure: Throwable) {
            val detail = failure.message.orEmpty()
            when {
                isMissingRuntime(detail) -> throw GitInspectException.RuntimeMissing(context.getString(R.string.workspace_guidance_git_runtime_missing_title), detail)
                isMissingGitCli(null, detail) -> throw GitInspectException.GitCliMissing(context.getString(R.string.workspace_guidance_git_cli_missing_title), detail)
                detail.contains("not a git repository", ignoreCase=true) -> throw GitInspectException.NotRepository(context.getString(R.string.agclio_git_workbench_not_repo), detail)
                else -> throw failure
            }
        }
        checkConnection(owner)
        val status = reply.getValue("status").jsonObject
        GitRepoSnapshot(
            repoRoot = reply.getValue("repoRoot").jsonPrimitive.content,
            branch = status.getValue("branch").jsonPrimitive.content.ifBlank { "HEAD" },
            ahead = status.getValue("ahead").jsonPrimitive.int,
            behind = status.getValue("behind").jsonPrimitive.int,
            changes = projectChanges(nativeFiles(status,"stagedFiles"),nativeFiles(status,"unstagedFiles"),nativeFiles(status,"untrackedFiles")),
            worktrees = reply.getValue("worktrees").jsonArray.map{row(it.jsonObject)},
            repositoryId = reply.getValue("repositoryId").jsonPrimitive.content,
            ownerScope = owner.scope,
        )
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun fileDiff(
        context: Context, repoRoot: String, change: GitFileChange,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context), repositoryId: String? = null, ownerScope: String? = null,
    ): Result<String> = runCatching {
        if (shared(context, repoRoot)) {
            val scope = connection(runtime)
            val diff = GitApiClient.getDiff(repoRoot, change.path, head = !change.untracked, connection = scope)
                ?: error(context.getString(R.string.agclio_git_workbench_diff_failed))
            checkConnection(scope)
            return@runCatching diff.diff.ifBlank { context.getString(R.string.agclio_git_workbench_no_text_diff) }
        }
        check(!AuthPreferences.isRemoteEndpoint()) { "Guest-private preview requires the local platform owner" }
        val owner = RustPublicServices.GitConnection(checkNotNull(ownerScope) { "Repository owner unavailable; refresh before preview" }, runtime.id)
        checkConnection(owner)
        val selected = checkNotNull(repositoryId?.takeIf(String::isNotBlank)) { "Repository identity unavailable; refresh before preview" }
        val reply = WorkspaceWorktreesClient.request(context,runtime,"diff",repoRoot,path=change.path,repositoryId=selected)
        checkConnection(owner)
        check(reply.getValue("repositoryId").jsonPrimitive.content==selected &&
            reply.getValue("repoRoot").jsonPrimitive.content==repoRoot && reply.getValue("path").jsonPrimitive.content==change.path) {
            "Repository preview selection changed"
        }
        reply.getValue("diff").jsonPrimitive.content.ifBlank { context.getString(R.string.agclio_git_workbench_no_text_diff) }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun discardFile(
        context: Context, repoRoot: String, change: GitFileChange,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context),
    ): Result<Unit> = runCatching {
        if (shared(context, repoRoot)) {
            val scope = connection(runtime)
            check(GitApiClient.discard(repoRoot, listOf(change.path), resetIndex = change.staged, connection = scope)) {
                context.getString(if (change.untracked) R.string.agclio_git_workbench_delete_untracked_failed
                    else R.string.agclio_git_workbench_restore_failed)
            }
            checkConnection(scope)
            return@runCatching
        }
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
        if (shared(context, repoRoot)) {
            val scope = connection(runtime)
            check(GitApiClient.stage(repoRoot, connection = scope)) {
                context.getString(R.string.agclio_git_workbench_git_add_failed)
            }
            checkConnection(scope)
            val committed = GitApiClient.commitDetailed(repoRoot, cleanMsg, scope)
            check(committed.success) { committed.error.ifBlank { context.getString(R.string.agclio_git_workbench_git_commit_failed) } }
            checkConnection(scope)
            if (!push) return@runCatching context.getString(R.string.agclio_git_workbench_committed, cleanMsg)
            val pushed = GitApiClient.pushBound(repoRoot, scope)
            check(pushed.success) { pushed.error.ifBlank { context.getString(R.string.agclio_git_workbench_git_push_failed) } }
            checkConnection(scope)
            return@runCatching context.getString(R.string.agclio_git_workbench_pushed, cleanMsg)
        }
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

    suspend fun createWorktree(context:Context,repoRoot:String,branchName:String,runtime:RuntimeEnvironment=RuntimeEnvironments.current(context),repositoryId:String?=null):Result<GitWorktreeEntry> = runCatching {
        require(isValidBranchName(branchName));row(WorkspaceWorktreesClient.request(context,runtime,"create",repoRoot,branch=branchName.trim(),repositoryId=repositoryId).getValue("worktree").jsonObject)
    }.onFailure{if(it is CancellationException)throw it}

    suspend fun removeWorktree(context:Context,repoRoot:String,worktreePath:String,runtime:RuntimeEnvironment=RuntimeEnvironments.current(context),repositoryId:String,expectedHead:String):Result<Unit> = runCatching {
        val reply=WorkspaceWorktreesClient.request(context,runtime,"remove",repoRoot,path=worktreePath,repositoryId=repositoryId,expectedHead=expectedHead)
        check(reply.getValue("removedPath").jsonPrimitive.content==worktreePath){"Native worktree removal unconfirmed"};Unit
    }.onFailure{if(it is CancellationException)throw it}
}
