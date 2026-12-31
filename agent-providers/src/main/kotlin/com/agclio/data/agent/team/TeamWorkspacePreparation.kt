package com.agclio.data.agent.team

import android.content.Context
import com.agclio.data.session.WorkspaceWorktreesClient
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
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
    // Resolve the operation against its already-pinned execution environment.
    // Only placement translates spelling; providers consume the native cwd.
    fun runtimePath(path: String): String = if (AuthPreferences.isRemoteEndpoint()) path
        else RuntimeEnvironments.projectPathForRuntime(context, parent.runtime, path)
    if (request.workspaceStrategy == "shared") {
        val cwd = resolveValidatedTeamCwd(parent.cwd, parent.workspace, request.worktreePath, ::runtimePath)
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
    val cwd = resolveValidatedTeamCwd(parent.cwd, parent.workspace, null, ::runtimePath)
    val reply = createWorktree?.invoke(cwd, branch)
        ?: WorkspaceWorktreesClient.request(context, parent.runtime, "create", cwd, branch = branch)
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


/** Providers consume a path already resolved by common Team placement (or the
 * native cwd directly for independent Dot sessions). No filesystem lookup. */
internal fun resolveValidatedTeamCwd(binding: TeamRuntimeBinding, requestedPath: String?): String =
    resolveValidatedTeamCwd(binding.cwd, binding.workspace, requestedPath) { it }

/** Compare the parent workspace, native cwd and explicit child path using
 * the same runtime's path spelling. Preserve the existing lexical containment
 * contract; no additional filesystem probe or provider-specific restriction. */
internal fun resolveValidatedTeamCwd(
    cwd: String,
    workspace: String,
    requestedPath: String?,
    runtimePath: (String) -> String,
): String {
    val raw = requestedPath?.trim()?.takeIf { it.isNotBlank() } ?: return runtimePath(cwd)
    if (!raw.startsWith('/') || raw.any { it == '\u0000' || it == '\n' || it == '\r' }) {
        throw TeamDispatchRefused("Invalid worktree_path: must be an absolute path inside the parent workspace.")
    }
    val normalized = runtimePath(normalizeUnixPath(raw))
    val allowedRoots = listOf(cwd, workspace)
        .map { it.trim().removePrefix("file://") }
        .filter { it.startsWith('/') }
        .map { runtimePath(normalizeUnixPath(it)) }
        .filter { it != "/" }
        .distinct()
    val withinWorkspace = allowedRoots.any { root ->
        normalized == root || normalized.startsWith("$root/")
    }
    if (!withinWorkspace) {
        throw TeamDispatchRefused("worktree_path must stay inside the parent workspace: $normalized")
    }
    return normalized
}

internal fun normalizeUnixPath(path: String): String {
    val stack = ArrayDeque<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> continue
            ".." -> if (stack.isNotEmpty()) stack.removeLast()
            else -> stack.addLast(segment)
        }
    }
    return "/" + stack.joinToString("/")
}
