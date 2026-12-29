package com.agclio.data.agent.team

import android.content.Context
import com.agclio.data.session.WorkspaceWorktreesClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class TeamWorkspacePlacement(val binding: TeamRuntimeBinding, val path: String?)

/** Shared by default. Only an explicit Rust-approved new_worktree intent creates a checkout.
 * Existing Android Git transport and Rust manager perform the real work; no separate Git executor. */
internal suspend fun prepareTeamWorkspace(
    context: Context,
    parent: TeamRuntimeBinding,
    request: TeamChildSpawnRequest,
    createWorktree: (suspend (String, String) -> kotlinx.serialization.json.JsonObject)? = null,
    recordWorkspace: suspend (String) -> Boolean,
): TeamWorkspacePlacement {
    if (request.workspaceStrategy == "shared") {
        val cwd = resolveValidatedTeamCwd(parent, request.worktreePath)
        return TeamWorkspacePlacement(
            TeamRuntimeBinding(parent.runtime, if (request.worktreePath == null) parent.workspace else cwd, cwd, parent.profile, parent.isLive),
            request.worktreePath?.let { cwd },
        )
    }
    require(request.workspaceStrategy == "new_worktree")
    val attempt = requireNotNull(request.attemptId) { "Team worktree requires a reserved task" }
    // Stable per reservation; the existing Git manager supplies the actual branch/checkout receipt.
    val branch = "agclio-team/" + attempt.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64)
    check(parent.isLive()) { "Team workspace changed" }
    val reply = createWorktree?.invoke(parent.cwd, branch)
        ?: WorkspaceWorktreesClient.request(context, parent.runtime, "create", parent.cwd, branch = branch)
    val row = reply["worktree"]?.jsonObject ?: error("Worktree creation receipt unavailable")
    val path = row["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith('/') && it.isNotBlank() }
        ?: error("Worktree creation returned no native path")
    check(row["branch"]?.jsonPrimitive?.contentOrNull == branch) { "Worktree branch receipt changed" }
    // Persist the actual checkout identity before native preparation; ordinary shared sends incur none.
    check(recordWorkspace(path)) { "Worktree created at $path; Team reservation could not be confirmed" }
    check(parent.isLive()) { "Worktree created at $path; Team workspace changed" }
    return TeamWorkspacePlacement(
        TeamRuntimeBinding(parent.runtime, path, path, parent.profile, parent.isLive),
        path,
    )
}
