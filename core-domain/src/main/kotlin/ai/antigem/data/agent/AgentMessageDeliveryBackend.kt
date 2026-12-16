package ai.antigem.data.agent

import ai.antigem.domain.model.ChatMessage
import kotlinx.coroutines.flow.Flow

/** An optional adapter for local-only delivery bubbles and an explicitly supported retry. */
interface AgentMessageDeliveryBackend {
    fun localDeliveryMessages(conversationId: String): Flow<List<ChatMessage>>
    fun retryMessageDelivery(conversationId: String, messageId: String)
}
