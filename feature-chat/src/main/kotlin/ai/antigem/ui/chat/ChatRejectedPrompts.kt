package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.ui.components.MessageSendRetry
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun rememberRejectedOpenCodePrompts(viewModel: ChatViewModel, conversationId: String?): List<ChatMessage> =
    if (conversationId == null) emptyList() else key(conversationId) {
        val scoped = remember(viewModel, conversationId) {
            viewModel.openCodeBackend.rejectedPromptMessages
                .map { list -> list.filter { it.conversationId == conversationId } }
                .distinctUntilChanged()
        }
        scoped.collectAsStateWithLifecycle(initialValue = emptyList()).value
    }

@Composable
internal fun rememberOpenCodePromptRetry(
    viewModel: ChatViewModel, conversationId: String?, rejected: List<ChatMessage>,
): MessageSendRetry? = remember(viewModel, conversationId, rejected) {
    if (conversationId == null || rejected.isEmpty()) null else {
        val ids = rejected.mapTo(hashSetOf()) { it.id }
        MessageSendRetry(conversationId, ids) { id ->
            viewModel.openCodeBackend.retryRejectedPrompt(conversationId, id)
        }
    }
}

internal fun mergeRejectedPrompts(canonical: List<ChatMessage>, rejected: List<ChatMessage>): List<ChatMessage> {
    if (rejected.isEmpty()) return canonical
    val ids = canonical.mapTo(hashSetOf()) { it.id }
    return canonical.toMutableList().apply {
        for (message in rejected.sortedBy { it.createdAt }) {
            if (!ids.add(message.id)) continue
            add(indexOfLast { it.createdAt <= message.createdAt } + 1, message)
        }
    }
}
