package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentMessageDeliveryBackend
import ai.antigem.domain.model.ChatMessage
import ai.antigem.ui.components.MessageSendActions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun rememberLocalDeliveryMessages(
    backend: AgentMessageDeliveryBackend?, conversationId: String?,
): List<ChatMessage> {
    if (backend == null || conversationId == null) return emptyList()
    return key(backend, conversationId) {
        val messages = remember { backend.localDeliveryMessages(conversationId).distinctUntilChanged() }
        messages.collectAsStateWithLifecycle(initialValue = emptyList()).value
    }
}

@Composable
internal fun rememberMessageSendActions(
    backend: AgentMessageDeliveryBackend?, conversationId: String?,
): MessageSendActions? = remember(backend, conversationId) {
    if (backend == null || conversationId == null) null else MessageSendActions(conversationId) { id ->
        backend.retryMessageDelivery(conversationId, id)
    }
}

internal fun mergeLocalDeliveryMessages(canonical: List<ChatMessage>, localMessages: List<ChatMessage>): List<ChatMessage> {
    if (localMessages.isEmpty()) return canonical
    val ids = canonical.mapTo(hashSetOf()) { it.id }
    return canonical.toMutableList().apply {
        for (message in localMessages.sortedBy { it.createdAt }) {
            if (!ids.add(message.id)) continue
            add(indexOfLast { it.createdAt <= message.createdAt } + 1, message)
        }
    }
}

internal suspend fun mergeLocalDeliveryMessagesOffMain(
    canonical: List<ChatMessage>,
    localMessages: List<ChatMessage>,
): List<ChatMessage> {
    if (localMessages.isEmpty()) return canonical
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        mergeLocalDeliveryMessages(canonical, localMessages)
    }
}
