package com.agclio.data.git

import com.agclio.core.resources.R

import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.daemon.GitApiClient
import com.agclio.data.daemon.GitFileStatus
import android.content.Context
import kotlinx.coroutines.CancellationException
import com.agclio.data.session.WorkspaceWorktreesClient
import com.agclio.data.preferences.AuthPreferences
import kotlinx.serialization.json.*

data class GitFileChange(
    val path: String,
    val status: String,
    val staged: Boolean,
    val untracked: Boolean,
    val additions: Int = 0,
    val deletions: Int = 0,
    val oldPath: String? = null,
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
    val detached:Boolean=false,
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
    val ownerBinding: String?=null,
    val nativeHead: String?=null,
    val tracking: String?=null,
    val unpushedCount: Int=0,
    val hasStash: Boolean=false,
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
    val projection = GitReadProjection<GitProjectionOwner, GitRepoSnapshot>()

    fun projectionOwner(context: Context, workspacePath: String, runtime: RuntimeEnvironment): GitProjectionOwner =
        GitProjectionOwner(
            RustPublicServices.gitConnectionScope(runtime.id) + "\\u0000" + RustPublicServices.sharedBridgeScope(),
            runtime.id,
            RuntimeEnvironments.appWorkspacePath(context, workspacePath).ifBlank { workspacePath.removePrefix("file://") },
        )

    suspend fun refreshProjection(context: Context, workspacePath: String, runtime: RuntimeEnvironment, force: Boolean = false,
        owner: GitProjectionOwner = projectionOwner(context, workspacePath, runtime),
    ): Result<GitRepoSnapshot> {
        if (projectionOwner(context, workspacePath, runtime) != owner) return Result.failure(IllegalStateException("Git 所属连接或工作区已切换"))
        return projection.refresh(owner, force) {
            inspect(context.applicationContext, workspacePath, runtime).mapCatching { snapshot ->
                check(projectionOwner(context, workspacePath, runtime) == owner) { "Git 所属连接或工作区已切换" }
                snapshot
            }
        }
    }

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
        locked=raw.getValue("locked").jsonPrimitive.boolean,prunable=raw.getValue("prunable").jsonPrimitive.boolean,leases=raw.getValue("leases").jsonPrimitive.int,
        detached=raw["detached"]?.jsonPrimitive?.booleanOrNull==true)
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
            val code = listOf("U", "A", "D", "R", "C", "T").firstOrNull { candidate -> rows.any { it.status == candidate } } ?: "M"
            val oldPath = rows.firstNotNullOfOrNull { it.oldPath?.takeIf(String::isNotBlank) }
            GitFileChange(path, code, rows.any { it.staged }, false, rows.sumOf { it.additions }, rows.sumOf { it.deletions }, oldPath)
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
                ownerScope = scope.scope,
                nativeHead = if (status.hasCommits == false) "0".repeat(40)
                    else worktrees.firstOrNull { it.isCurrent }?.head?.takeIf(String::isNotBlank),
                tracking = status.tracking,
                unpushedCount = status.unpushedCount,
                hasStash = status.hasStash,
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
            ownerBinding = reply.getValue("ownerBinding").jsonPrimitive.content,
            nativeHead = reply.getValue("head").jsonPrimitive.content,
            tracking = status["tracking"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            unpushedCount = status["unpushedCount"]?.jsonPrimitive?.intOrNull ?: 0,
            hasStash = status["hasStash"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun fileDiff(
        context: Context, repoRoot: String, change: GitFileChange,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context), repositoryId: String? = null, ownerScope: String? = null, ownerBinding: String? = null,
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
        val reply = WorkspaceWorktreesClient.request(context,runtime,"diff",repoRoot,path=change.path,repositoryId=selected,expectedBinding=checkNotNull(ownerBinding))
        checkConnection(owner)
        check(reply.getValue("repositoryId").jsonPrimitive.content==selected &&
            reply.getValue("repoRoot").jsonPrimitive.content==repoRoot && reply.getValue("path").jsonPrimitive.content==change.path) {
            "Repository preview selection changed"
        }
        reply.getValue("diff").jsonPrimitive.content.ifBlank { context.getString(R.string.agclio_git_workbench_no_text_diff) }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun discardFile(
        context: Context, repoRoot: String, change: GitFileChange,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context), selectedSnapshot: GitRepoSnapshot? = null,
    ): Result<Unit> = runCatching {
        if (shared(context, repoRoot)) {
            val selected = checkNotNull(selectedSnapshot) { "Repository selection unavailable; refresh before discarding" }
            val scope = connection(runtime)
            checkConnection(scope)
            check(selected.repoRoot == repoRoot && selected.ownerScope == scope.scope) { "Repository selection changed; refresh before discarding" }
            val result = GitApiClient.discardDetailed(repoRoot, listOf(change.path), resetIndex = change.staged,
                connection = scope, expectedUntracked = change.untracked, expectedHead = selected.nativeHead, expectedStatus = change.status)
            check(result.success) { result.error.ifBlank {
                context.getString(if (change.untracked) R.string.agclio_git_workbench_delete_untracked_failed
                    else R.string.agclio_git_workbench_restore_failed)
            } }
            checkConnection(scope)
            return@runCatching
        }
        check(!AuthPreferences.isRemoteEndpoint()) { "Guest-private discard requires the local platform owner" }
        val selected = checkNotNull(selectedSnapshot) { "Repository selection unavailable; refresh before discarding" }
        val owner = RustPublicServices.GitConnection(checkNotNull(selected.ownerScope),runtime.id)
        checkConnection(owner)
        check(selected.repoRoot==repoRoot && selected.repositoryId.isNotBlank()) { "Repository selection changed" }
        val reply = WorkspaceWorktreesClient.request(context,runtime,"discard",repoRoot,path=change.path,
            repositoryId=selected.repositoryId,expectedHead=checkNotNull(selected.nativeHead),
            expectedBinding=checkNotNull(selected.ownerBinding),expectedStaged=change.staged,expectedUntracked=change.untracked)
        checkConnection(owner)
        check(reply.getValue("repositoryId").jsonPrimitive.content==selected.repositoryId &&
            reply.getValue("repoRoot").jsonPrimitive.content==repoRoot &&
            reply.getValue("discardedPath").jsonPrimitive.content==change.path) { "Discard receipt unconfirmed" }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun commit(
        context: Context, repoRoot: String, message: String, push: Boolean,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context), selectedSnapshot: GitRepoSnapshot? = null,
        stagedOnly: Boolean = false,
    ): Result<String> = runCatching {
        val cleanMsg = message.trim()
        require(cleanMsg.isNotEmpty()) { context.getString(R.string.agclio_git_workbench_commit_message_required) }
        if (stagedOnly) {
            val snapshot = checkNotNull(selectedSnapshot) { "Repository selection unavailable" }
            check(snapshot.repoRoot == repoRoot)
            val file = checkNotNull(snapshot.changes.firstOrNull { it.staged }) { "No staged changes" }
            val owner = bindEditOwner(context, runtime, snapshot, file.path).getOrThrow()
            val reply = WorkspaceWorktreesClient.request(context,runtime,"commit",owner.root,
                repositoryId=owner.repositoryId,expectedHead=owner.head,expectedBinding=owner.binding,
                message=cleanMsg,push=push,stagedOnly=true)
            checkConnection(RustPublicServices.GitConnection(owner.scope, runtime.id))
            check(reply.getValue("repositoryId").jsonPrimitive.content==owner.repositoryId &&
                reply.getValue("repoRoot").jsonPrimitive.content==owner.root &&
                reply.getValue("commit").jsonPrimitive.content.isNotBlank() &&
                reply.getValue("pushed").jsonPrimitive.boolean==push) { "Commit receipt unconfirmed; refresh before retry" }
            return@runCatching context.getString(if(push) R.string.agclio_git_workbench_pushed else R.string.agclio_git_workbench_committed,cleanMsg)
        }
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
        check(!AuthPreferences.isRemoteEndpoint()) { "Guest-private commit requires the local platform owner" }
        val selected = checkNotNull(selectedSnapshot) { "Repository selection unavailable; refresh before committing" }
        val owner = RustPublicServices.GitConnection(checkNotNull(selected.ownerScope),runtime.id)
        checkConnection(owner)
        check(selected.repoRoot==repoRoot && selected.repositoryId.isNotBlank()) { "Repository selection changed" }
        val reply = WorkspaceWorktreesClient.request(context,runtime,"commit",repoRoot,repositoryId=selected.repositoryId,
            expectedHead=checkNotNull(selected.nativeHead),expectedBinding=checkNotNull(selected.ownerBinding),
            message=cleanMsg,push=push)
        checkConnection(owner)
        check(reply.getValue("repositoryId").jsonPrimitive.content==selected.repositoryId &&
            reply.getValue("repoRoot").jsonPrimitive.content==repoRoot &&
            reply.getValue("commit").jsonPrimitive.content.isNotBlank() &&
            reply.getValue("pushed").jsonPrimitive.boolean==push) { "Commit receipt unconfirmed; refresh before retry" }
        context.getString(if(push) R.string.agclio_git_workbench_pushed else R.string.agclio_git_workbench_committed,cleanMsg)
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun createWorktree(context:Context,repoRoot:String,branchName:String,runtime:RuntimeEnvironment=RuntimeEnvironments.current(context),repositoryId:String?=null):Result<GitWorktreeEntry> = runCatching {
        require(isValidBranchName(branchName));row(WorkspaceWorktreesClient.request(context,runtime,"create",repoRoot,branch=branchName.trim(),repositoryId=repositoryId).getValue("worktree").jsonObject)
    }.onFailure{if(it is CancellationException)throw it}

    suspend fun removeWorktree(context:Context,repoRoot:String,worktreePath:String,runtime:RuntimeEnvironment=RuntimeEnvironments.current(context),repositoryId:String,expectedHead:String):Result<Unit> = runCatching {
        val reply=WorkspaceWorktreesClient.request(context,runtime,"remove",repoRoot,path=worktreePath,repositoryId=repositoryId,expectedHead=expectedHead)
        check(reply.getValue("removedPath").jsonPrimitive.content==worktreePath){"Native worktree removal unconfirmed"};Unit
    }.onFailure{if(it is CancellationException)throw it}
}
