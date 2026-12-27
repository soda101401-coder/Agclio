package ai.antigem.ui.ide

import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.GitBranchInfo
import ai.antigem.data.daemon.GitCommitLog
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.data.git.GitProjectionOwner
import ai.antigem.data.git.GitReadProjection
import ai.antigem.data.git.WorkspaceGitRepository
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import android.content.Context
import kotlinx.coroutines.CancellationException

internal data class IdeGitSnapshot(
    val status: GitStatusResponse,
    val branches: List<GitBranchInfo>,
    val logs: List<GitCommitLog>,
)

/** One owner-scoped read projection; operations remain native Git receipts. */
internal object IdeGitProjection {
    private val reads = GitReadProjection<GitProjectionOwner, IdeGitSnapshot>()
    val states = reads.states

    suspend fun refresh(context: Context, path: String, owner: GitProjectionOwner, force: Boolean) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app)
        val connection = RustPublicServices.GitConnection(RustPublicServices.gitConnectionScope(runtime.id), runtime.id)
        reads.refresh(owner, force) {
            readIdeGitSnapshot(
                ownerCurrent = {
                    WorkspaceGitRepository.projectionOwner(app, path, RuntimeEnvironments.current(app)) == owner
                },
                status = { GitApiClient.getStatus(path, connection = connection) },
                branches = { GitApiClient.getBranchesResult(path, connection).getOrThrow() },
                logs = { GitApiClient.getLogResult(path, 20, connection = connection).getOrThrow() },
            )
        }
    }
}

internal suspend fun readIdeGitSnapshot(
    ownerCurrent: () -> Boolean,
    status: suspend () -> GitStatusResponse?,
    branches: suspend () -> List<GitBranchInfo>,
    logs: suspend () -> List<GitCommitLog>,
): Result<IdeGitSnapshot> = try {
    fun checkOwner() = check(ownerCurrent()) { "Git connection changed during read" }
    checkOwner()
    val result = checkNotNull(status()) { "Git status read failed" }
    checkOwner()
    check(result.error.isNullOrBlank()) { result.error.orEmpty() }
    val snapshot = if (!result.isGitRepo) {
        IdeGitSnapshot(result, emptyList(), emptyList())
    } else {
        val branchList = branches()
        checkOwner()
        val history = if (result.hasCommits == false) emptyList() else logs()
        checkOwner()
        IdeGitSnapshot(result, branchList, history)
    }
    Result.success(snapshot)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
