package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

private val agyForkStep = Regex("step-[0-9]{1,20}")
private fun isAgyForkStepId(value: String): Boolean = agyForkStep.matches(value)

@Composable
internal fun rememberAgyReplyFork(
    viewModel: ChatViewModel,
    conversationId: String?,
    messages: List<ChatMessage>,
): (String) -> (() -> Unit)? {
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val canForkAcp = remember(viewModel, conversationId) {
        if (conversationId == null) flowOf(false)
        else viewModel.acpBackend.sessions.map { viewModel.acpBackend.canForkFromAgyReply(conversationId) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false).value

    val hubConversationId = remember(conversationId, currentConv) {
        if (conversationId != null) null
        else currentConv?.takeIf {
            it.agent == AgentKind.AGY &&
                it.acpProvider == null &&
                !it.paseo &&
                !it.readOnly &&
                it.id.isNotBlank()
        }?.id
    }

    return remember<(String) -> (() -> Unit)?>(viewModel, conversationId, canForkAcp, hubConversationId, messages) {
        { replyId ->
            when {
                conversationId != null && canForkAcp && messages.any {
                    it.id == replyId && it.role == MessageRole.ASSISTANT && !it.isStreaming &&
                        it.content.isNotBlank() && it.nativeEventId?.let(::isAgyForkStepId) == true
                } -> {
                    { viewModel.acpBackend.forkFromAgyReply(conversationId, replyId) { viewModel.selectConversation(it) } }
                }
                hubConversationId != null -> resolveAgyHubReplyStepIndex(messages, replyId)?.let { targetStepIndex ->
                    { viewModel.agyBackend.forkConversation(hubConversationId, targetStepIndex) }
                }
                else -> null
            }
        }
    }
}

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
