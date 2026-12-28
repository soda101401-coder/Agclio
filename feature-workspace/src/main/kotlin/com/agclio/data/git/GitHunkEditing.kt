package com.agclio.data.git

import android.content.Context
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RustPublicServices
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.WorkspaceWorktreesClient
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** A real native selection, independent of mutable editor/active connection globals. */
internal data class GitEditOwner(
    val root: String,
    val repositoryId: String,
    val head: String,
    val binding: String,
    val scope: String,
    val runtimeId: String,
    val path: String,
)

internal enum class GitEditMode(val wire: String) { WORKING("working"), STAGED("staged"), CONFLICT("conflict") }
internal enum class GitEditAction(val wire: String) { STAGE("stage"), UNSTAGE("unstage"), DISCARD("discard"), OURS("ours"), THEIRS("theirs"), BOTH("both") }

internal data class GitEditPreview(
    val owner: GitEditOwner,
    val mode: GitEditMode,
    val diff: String,
    val fingerprint: String,
) {
    // Header order matches the native hunk selection. No client-supplied patch.
    val hunks: List<String> get() {
        val result = mutableListOf<StringBuilder>()
        diff.lineSequence().forEach { line ->
            if (line.startsWith("@@ ")) result += StringBuilder()
            result.lastOrNull()?.append(line)?.append('\n')
        }
        return result.map { it.toString().trimEnd('\n') }
    }
}

private fun GitEditOwner.checkCurrent(runtime: RuntimeEnvironment) {
    check(!AuthPreferences.isRemoteEndpoint() && runtime.id == runtimeId &&
        RustPublicServices.gitConnectionScope(runtimeId) == scope) { "Git execution owner changed; reopen the selected file." }
}

private fun JsonObject.requiredText(key: String) = getValue(key).jsonPrimitive.content.also { check(it.isNotBlank()) }

internal suspend fun WorkspaceGitRepository.bindEditOwner(
    context: Context, runtime: RuntimeEnvironment, snapshot: GitRepoSnapshot, path: String,
): Result<GitEditOwner> = runCatching {
    check(!AuthPreferences.isRemoteEndpoint() && snapshot.repositoryId.isNotBlank()) { "Native workbench owner unavailable" }
    val scope = RustPublicServices.gitConnectionScope(runtime.id)
    // Explicit selection, never pre-scan repositories. Shared projects have the
    // same real worktree registry and obtain their binding before preview as well.
    val target = snapshot.repoRoot // Exact native root from worktree registry.
    val selected = WorkspaceWorktreesClient.request(context, runtime, "inspect", target, repositoryId = snapshot.repositoryId)
    check(selected.requiredText("repositoryId") == snapshot.repositoryId &&
        selected.requiredText("repoRoot") == snapshot.repoRoot) { "Git repository selection changed." }
    val head = selected.requiredText("head")
    val binding = selected.requiredText("ownerBinding")
    check(snapshot.nativeHead == null || snapshot.nativeHead == head)
    check(snapshot.ownerBinding == null || snapshot.ownerBinding == binding)
    check(snapshot.ownerScope == null || snapshot.ownerScope == scope)
    GitEditOwner(snapshot.repoRoot, snapshot.repositoryId, head, binding, scope, runtime.id, path).also { it.checkCurrent(runtime) }
}.onFailure { if (it is CancellationException) throw it }

internal suspend fun WorkspaceGitRepository.editPreview(
    context: Context, runtime: RuntimeEnvironment, owner: GitEditOwner, mode: GitEditMode,
): Result<GitEditPreview> = runCatching {
    owner.checkCurrent(runtime)
    val reply = WorkspaceWorktreesClient.request(context, runtime, "edit_preview", owner.root,
        path = owner.path, repositoryId = owner.repositoryId, expectedHead = owner.head,
        expectedBinding = owner.binding, editMode = mode.wire)
    owner.checkCurrent(runtime)
    val actualMode = GitEditMode.entries.single { it.wire == reply.requiredText("mode") }
    check(reply.requiredText("repositoryId") == owner.repositoryId && reply.requiredText("repoRoot") == owner.root &&
        reply.requiredText("head") == owner.head && reply.requiredText("path") == owner.path &&
        (actualMode == mode || actualMode == GitEditMode.CONFLICT))
    GitEditPreview(owner, actualMode, reply.getValue("diff").jsonPrimitive.content, reply.requiredText("fingerprint"))
}.onFailure { if (it is CancellationException) throw it }

internal suspend fun WorkspaceGitRepository.applyEdit(
    context: Context, runtime: RuntimeEnvironment, preview: GitEditPreview, action: GitEditAction, hunk: Int?,
): Result<Unit> = runCatching {
    val owner = preview.owner
    owner.checkCurrent(runtime)
    val reply = WorkspaceWorktreesClient.request(context, runtime, "edit_apply", owner.root, path = owner.path,
        repositoryId = owner.repositoryId, expectedHead = owner.head, expectedBinding = owner.binding,
        editMode = preview.mode.wire, editAction = action.wire, hunkIndex = hunk, expectedDiff = preview.fingerprint)
    owner.checkCurrent(runtime)
    check(reply.requiredText("repositoryId") == owner.repositoryId && reply.requiredText("repoRoot") == owner.root &&
        reply.requiredText("head") == owner.head && reply.requiredText("path") == owner.path &&
        reply.requiredText("action") == action.wire) { "Git mutation receipt unconfirmed; refresh before retry." }
}.onFailure { if (it is CancellationException) throw it }
