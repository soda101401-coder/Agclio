package ai.antigem.ui.drawer

import ai.antigem.domain.model.Conversation

/** Group key of the pinned chats when grouping by workspace (can't clash with a folder name). */
internal const val PINNED_GROUP = "\u0000pinned"
internal const val NO_WORKSPACE_GROUP = "\u0000no_workspace"
private const val HISTORY_PREVIEW_LIMIT = 3

internal fun historyWorkspaceKey(conv: Conversation, pinnedIds: Set<String>): String = when {
    conv.id in pinnedIds -> PINNED_GROUP
    conv.cloudProjectId != null -> "cloud:${conv.cloudProjectId}"
    conv.paseoWorkspaceId != null -> "paseo:${conv.paseoWorkspaceId}"
    conv.workspaceUri.isNotBlank() -> "path:" + conv.workspaceUri.removePrefix("file://")
        .trimEnd('/').ifBlank { "/" }
    else -> NO_WORKSPACE_GROUP
}

internal fun historyWorkspaceLabel(key: String, conv: Conversation): String {
    val path = conv.workspaceUri.removePrefix("file://").trimEnd('/')
    return when (key) {
        PINNED_GROUP, NO_WORKSPACE_GROUP -> key
        "path:/" -> "/"
        else -> path.substringAfterLast('/').ifBlank { key.substringAfter(':') }
    }
}

internal fun historyWorkspaceDescription(key: String, conv: Conversation): String {
    val path = conv.workspaceUri.removePrefix("file://").trimEnd('/')
    return if (key.startsWith("path:")) key.removePrefix("path:")
        else listOf(path.takeIf { it.isNotBlank() }, key).filterNotNull().joinToString(" · ")
}

/** Secondary system/scratch directories (e.g. `/root`, `/tmp`) collapse into a muted bottom section. */
internal fun isSystemOrTempWorkspaceKey(key: String): Boolean {
    if (!key.startsWith("path:")) return false
    val p = key.removePrefix("path:").trimEnd('/')
    return p.isEmpty() ||
        p == "/" ||
        p == "/root" || p.startsWith("/root/") ||
        p == "/tmp" || p.startsWith("/tmp/") ||
        p == "/var/tmp" || p.startsWith("/var/tmp/") ||
        p == "/proc" || p.startsWith("/proc/") ||
        p == "/sys" || p.startsWith("/sys/")
}

/** Pinned chats remain a separate section; workspaces and their root chats are newest first. */
internal fun historyOrderedGroups(
    chats: List<Conversation>, pinnedIds: Set<String>
): Map<String, List<Conversation>> = chats
    .sortedWith(compareByDescending<Conversation> { it.updatedAt }.thenBy { it.id })
    .groupBy { historyWorkspaceKey(it, pinnedIds) }
    .entries.sortedWith(compareByDescending<Map.Entry<String, List<Conversation>>> { it.key == PINNED_GROUP }
        .thenByDescending { it.value.first().updatedAt }.thenBy { it.key })
    .associate { it.key to it.value }

internal fun historyDefaultGroup(keys: Collection<String>): String? =
    keys.firstOrNull { it != PINNED_GROUP } ?: keys.firstOrNull()

internal fun <T> historyStableOrder(previous: List<T>, current: List<T>): List<T> {
    if (previous.isEmpty() || current.isEmpty()) return current
    val available = current.toSet()
    val existing = previous.filter { it in available }
    val seen = existing.toSet()
    return existing + current.filterNot { it in seen }
}

internal fun historyAncestorIds(conversations: List<Conversation>, selectedId: String?): List<String> {
    val byId = conversations.associateBy { it.id }
    val ancestors = mutableListOf<String>()
    val visited = mutableSetOf<String>()
    if (selectedId != null) visited.add(selectedId)
    var parent = selectedId?.let { byId[it]?.parentConversationId }
    while (parent != null && visited.add(parent)) {
        val conversation = byId[parent] ?: break
        ancestors.add(parent)
        parent = conversation.parentConversationId
    }
    return ancestors
}

internal fun historyPreviewChats(chats: List<Conversation>, selectedRootId: String?, showAll: Boolean): List<Conversation> {
    if (showAll) return chats
    if (chats.size <= HISTORY_PREVIEW_LIMIT) return chats
    val recent = chats.take(HISTORY_PREVIEW_LIMIT)
    return recent + listOfNotNull(chats.drop(HISTORY_PREVIEW_LIMIT).firstOrNull { it.id == selectedRootId })
}

internal data class VisibleChatTreeItem(
    val conv: Conversation,
    val depth: Int,
    val subagents: List<Conversation>,
    val isExpanded: Boolean
)

internal fun buildVisibleChatTree(
    rootChats: List<Conversation>,
    subagentsByParent: Map<String, List<Conversation>>,
    expandedParentIds: Set<String>,
    depth: Int = 0
): List<VisibleChatTreeItem> {
    val result = mutableListOf<VisibleChatTreeItem>()
    val visited = HashSet<String>()
    fun append(chats: List<Conversation>, level: Int) {
        if (level > 32) return
        for (conv in chats) {
            if (!visited.add(conv.id)) continue
            val children = subagentsByParent[conv.id].orEmpty()
            val isExpanded = conv.id in expandedParentIds
            result.add(VisibleChatTreeItem(conv, level, children, isExpanded))
            if (isExpanded && children.isNotEmpty()) append(children, level + 1)
        }
    }
    append(rootChats, depth)
    return result
}
