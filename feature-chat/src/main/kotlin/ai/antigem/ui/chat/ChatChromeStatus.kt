package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.StructuredBlock

internal fun currentChatCapsuleRunPhase(
    conversation: Conversation?,
    snapshot: AgentRunSnapshot,
    readOnly: Boolean,
): AgentRunPhase? = snapshot.phase.takeIf {
    !readOnly && conversation != null && conversation.id.isNotBlank() &&
        snapshot.conversationId == conversation.id && snapshot.agent == conversation.agent && it.isActive
}

internal fun hasChatAttachedStatus(
    topWorkspace: Boolean,
    plan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
): Boolean = topWorkspace && (plan != null || subagents.isNotEmpty())

internal fun chatChromeTaskMessages(
    conversationId: String?,
    messages: List<ChatMessage>,
): List<ChatMessage> = if (conversationId.isNullOrBlank()) emptyList()
    else messages.filter { it.conversationId == conversationId }
