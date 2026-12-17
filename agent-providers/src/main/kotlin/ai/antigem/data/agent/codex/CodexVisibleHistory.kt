package ai.antigem.data.agent.codex

import ai.antigem.domain.model.ChatMessage

internal fun canKeepCodexVisibleHistory(
    focusedConversationId: String?,
    threadId: String,
    published: List<ChatMessage>,
): Boolean = focusedConversationId == threadId && published.isNotEmpty() &&
    published.all { it.conversationId == threadId }
