package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexSessionFacade.PermissionScope
import ai.antigem.data.agent.codex.CodexSessionFacade.ScopedNativePermission

/** A staged override is not portable between projects, even when the native profile has the same ID. */
internal fun CodexSessionFacade.permissionDispatchError(
    threadId: String, mode: String, approved: PermissionScope?, revision: Long,
): String? {
    if (mode == "inherit") return null
    val result = runCatching {
        val current = store.currentConversation.value?.takeIf { it.id == threadId }
            ?: conversationCatalog.localRows[threadId]
            ?: _conversations.value.firstOrNull { it.id == threadId }
            ?: return@runCatching false
        val expected = approved?.copy(conversationId = threadId) ?: return@runCatching false
        approvedCodexTurnPermission(expected, permissionScope(current),
            sessionPermissionChoices[threadId], mode, revision, permissionSelectionRevision.get())
    }
    return if (result.getOrDefault(false)) null else application.getString(R.string.composer_codex_scope)
}

internal fun approvedCodexTurnPermission(
    expected: PermissionScope, actual: PermissionScope, selection: ScopedNativePermission?,
    mode: String, revision: Long, actualRevision: Long,
): Boolean = actual == expected && selection == ScopedNativePermission(mode, expected) && revision == actualRevision
