package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun rememberNativeReplyFork(
    viewModel: ChatViewModel,
    conversationId: String?,
    messages: List<ChatMessage>,
    isReadOnlyChat: Boolean,
): (String) -> (() -> Unit)? {
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val hubConversationId = remember(conversationId, currentConv, isReadOnlyChat) {
        if (conversationId != null || isReadOnlyChat) null
        else currentConv?.takeIf {
            it.agent == AgentKind.AGY &&
                it.acpProvider == null &&
                !it.readOnly &&
                it.id.isNotBlank()
        }?.id
    }

    val codexConversationId = currentConv?.takeIf {
        !isReadOnlyChat && !it.readOnly && it.agent == AgentKind.CODEX && it.acpProvider == null
    }?.id

    return remember<(String) -> (() -> Unit)?>(viewModel, hubConversationId, codexConversationId, messages) {
        { replyId ->
            if (hubConversationId != null) {
                resolveAgyHubReplyStepIndex(messages, replyId)?.let { targetStepIndex ->
                    { viewModel.forkAgyConversation(hubConversationId, targetStepIndex) }
                }
            } else if (codexConversationId != null) {
                resolveCodexReplyForkTurnId(messages, replyId)?.let { lastTurnId ->
                    { viewModel.forkCodexReplyThroughTurn(codexConversationId, lastTurnId) }
                }
            } else null
        }
    }
}

internal fun resolveCodexReplyForkTurnId(messages: List<ChatMessage>, replyId: String): String? =
    messages.lastOrNull { it.id == replyId && it.role == MessageRole.ASSISTANT && !it.isStreaming }
        ?.nativeTurnId?.takeIf(String::isNotBlank)

private fun resolveAgyHubReplyStepIndex(messages: List<ChatMessage>, replyId: String): Int? {
    for (index in messages.lastIndex downTo 0) {
        val msg = messages[index]
        if (msg.id != replyId || msg.role != MessageRole.ASSISTANT || msg.isStreaming) continue
        if (msg.content.isBlank() && msg.toolCalls.isEmpty()) continue
        val step = resolveAgyHubTurnStepIndex(messages, index)
        if (step != null && step >= 0) return step
    }
    return null
}

internal fun resolveAgyHubTurnStepIndex(messages: List<ChatMessage>, messageIndex: Int): Int? {
    val msg = messages.getOrNull(messageIndex) ?: return null
    val directStep = listOfNotNull(
        msg.stepIndex,
        msg.toolCalls.mapNotNull { it.endStepIndex ?: it.stepIndex }.maxOrNull(),
        msg.structuredBlocks.mapNotNull { it.nativeEventId?.toIntOrNull() }.maxOrNull(),
        msg.nativeEventId?.toIntOrNull(),
    ).maxOrNull()
    if (directStep != null && directStep >= 0) return directStep

    val prevUserStep = (messageIndex - 1 downTo 0)
        .asSequence()
        .map { messages[it] }
        .firstOrNull { it.role == MessageRole.USER && !it.isSupplement }
        ?.stepIndex
    val nextUserStep = (messageIndex + 1 until messages.size)
        .asSequence()
        .map { messages[it] }
        .firstOrNull { it.role == MessageRole.USER && !it.isSupplement }
        ?.stepIndex
    if (nextUserStep != null && nextUserStep > 0 && (prevUserStep == null || nextUserStep > prevUserStep)) {
        return nextUserStep - 1
    }
    return null
}
