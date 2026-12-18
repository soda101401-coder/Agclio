package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.acp.isAgyForkStepId
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@Composable
internal fun rememberAgyReplyFork(
    viewModel: ChatViewModel,
    conversationId: String?,
    messages: List<ChatMessage>,
): (String) -> (() -> Unit)? {
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val canForkAcp by remember(viewModel, conversationId) {
        if (conversationId == null) flowOf(false)
        else viewModel.acpBackend.sessions.map { viewModel.acpBackend.canForkFromAgyReply(conversationId) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)

    val forkableAcpReplyIds = remember(canForkAcp, messages) {
        if (!canForkAcp) emptySet() else messages.asSequence().filter {
            it.role == MessageRole.ASSISTANT && !it.isStreaming && it.content.isNotBlank() &&
                it.nativeEventId?.let(::isAgyForkStepId) == true
        }.map { it.id }.toSet()
    }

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

    val forkableHubSteps = remember(hubConversationId, messages) {
        if (hubConversationId == null) emptyMap()
        else buildAgyHubForkStepMap(messages)
    }

    return { replyId ->
        when {
            conversationId != null && replyId in forkableAcpReplyIds -> {
                { viewModel.acpBackend.forkFromAgyReply(conversationId, replyId) { viewModel.selectConversation(it) } }
            }
            hubConversationId != null && replyId in forkableHubSteps -> {
                val targetStepIndex = forkableHubSteps[replyId]
                if (targetStepIndex != null) {
                    { viewModel.agyBackend.forkConversation(hubConversationId, targetStepIndex) }
                } else null
            }
            else -> null
        }
    }
}

internal fun buildAgyHubForkStepMap(messages: List<ChatMessage>): Map<String, Int> {
    if (messages.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, Int>()
    messages.forEachIndexed { index, msg ->
        if (msg.role != MessageRole.ASSISTANT || msg.isStreaming) return@forEachIndexed
        if (msg.content.isBlank() && msg.toolCalls.isEmpty()) return@forEachIndexed
        val targetStep = resolveAgyHubTurnStepIndex(messages, index) ?: return@forEachIndexed
        if (targetStep >= 0) {
            result[msg.id] = targetStep
        }
    }
    return result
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
