package ai.antigem.ui.chat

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
    val canFork by remember(viewModel, conversationId) {
        if (conversationId == null) flowOf(false)
        else viewModel.acpBackend.sessions.map { viewModel.acpBackend.canForkFromAgyReply(conversationId) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val forkableReplyIds = remember(canFork, messages) {
        if (!canFork) emptySet() else messages.asSequence().filter {
            it.role == MessageRole.ASSISTANT && !it.isStreaming && it.content.isNotBlank() &&
                it.nativeEventId?.let(::isAgyForkStepId) == true
        }.map { it.id }.toSet()
    }
    return { replyId ->
        if (conversationId != null && replyId in forkableReplyIds) {
            { viewModel.acpBackend.forkFromAgyReply(conversationId, replyId) { viewModel.selectConversation(it) } }
        } else null
    }
}
