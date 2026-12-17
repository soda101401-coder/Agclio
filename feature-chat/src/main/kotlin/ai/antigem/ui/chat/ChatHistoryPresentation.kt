package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation

internal enum class ChatHistoryPlaceholder { DEFAULT, QUIET, SKELETON }

internal fun chatHistoryPlaceholder(
    conversation: Conversation?,
    isExisting: Boolean,
    isLoading: Boolean,
    hasUserMessages: Boolean,
    hasBlockingFeedback: Boolean,
    hasLocalAcpHistoryMessages: Boolean = false,
): ChatHistoryPlaceholder {
    if (hasBlockingFeedback) return ChatHistoryPlaceholder.DEFAULT
    if (hasLocalAcpHistoryMessages) return ChatHistoryPlaceholder.QUIET
    val pendingHistory = isExisting && (isLoading || hasUserMessages)
    if (conversation?.agent == AgentKind.CODEX && conversation.acpProvider == null && !conversation.paseo) {
        // Only a genuinely new draft gets the new-chat welcome. A native thread waits for its
        // real transcript without switching to a loading or greeting surface.
        return if (pendingHistory || !conversation.id.startsWith("codex-new-")) ChatHistoryPlaceholder.QUIET
        else ChatHistoryPlaceholder.DEFAULT
    }
    return if (pendingHistory) ChatHistoryPlaceholder.SKELETON else ChatHistoryPlaceholder.DEFAULT
}
