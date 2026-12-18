package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock

internal fun hasChatAttachedStatus(
    topWorkspace: Boolean,
    plan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
): Boolean = topWorkspace && (plan != null || subagents.isNotEmpty())

internal fun chatChromeTaskMessages(
    conversationId: String?,
    messages: List<ChatMessage>,
): List<ChatMessage> {
    if (conversationId.isNullOrBlank()) return emptyList()
    // The stream usually publishes a snapshot owned by one chat. Reuse it without copying history.
    if (messages.all { it.conversationId == conversationId }) return messages
    return messages.filter { it.conversationId == conversationId }
}

private fun Conversation.toSubagentExecutionState(): ExecutionState {
    val raw = runStatus.orEmpty().uppercase()
    return when {
        raw.contains("WAITING") -> ExecutionState.WAITING_APPROVAL
        isRunning || notFullyIdle -> ExecutionState.RUNNING
        raw.contains("ERROR") || raw.contains("FAIL") -> ExecutionState.FAILED
        raw.contains("CANCEL") -> ExecutionState.CANCELED
        else -> ExecutionState.SUCCESS
    }
}

internal fun hubSubagentConversations(
    parentId: String?,
    conversations: List<Conversation>,
): List<Conversation> = if (parentId.isNullOrBlank()) emptyList()
    else conversations.filter { conv ->
        !conv.archived &&
            conv.parentConversationId == parentId &&
            (conv.subagentRole != null || conv.subagentTypeName != null)
    }

/**
 * Overlays live AGY Hub child-conversation states onto turn-projected subagent entries and keeps
 * still-running background child conversations visible across follow-up user turns.
 */
internal fun mergeHubSubagentConversations(
    projected: List<StructuredBlock.SubagentActivity>,
    children: List<Conversation>,
): List<StructuredBlock.SubagentActivity> {
    if (children.isEmpty()) return projected
    val childById = children.associateBy { it.id }
    val seenIds = HashSet<String>()
    val merged = projected.map { entry ->
        val childId = entry.childConversationId
        val child = childId?.let { childById[it] } ?: return@map entry
        seenIds += child.id
        entry.copy(
            status = child.toSubagentExecutionState(),
            timestampMs = if (entry.timestampMs > 0L) entry.timestampMs else child.createdAt,
            role = entry.role.ifBlank { child.subagentRole.orEmpty() },
            agentType = entry.agentType.ifBlank { child.subagentTypeName.orEmpty() },
        )
    }.toMutableList()

    children.forEach { child ->
        if (child.id in seenIds) return@forEach
        val state = child.toSubagentExecutionState()
        if (!state.isActive) return@forEach
        merged += StructuredBlock.SubagentActivity(
            id = "hub-child:${child.id}",
            sequence = merged.size,
            timestampMs = child.createdAt,
            status = state,
            nativeEventId = child.id,
            childConversationId = child.id,
            role = child.subagentRole.orEmpty().ifBlank { child.title },
            agentType = child.subagentTypeName.orEmpty(),
            taskPrompt = child.summary.orEmpty().ifBlank { child.title },
        )
    }
    return merged
}
