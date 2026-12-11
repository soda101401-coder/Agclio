package ai.antigem.data.agent.agy

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole

internal fun withPendingAgySupplements(messages: List<ChatMessage>, pending: List<ChatMessage>): List<ChatMessage> {
    if (pending.isEmpty()) return messages
    val receipts = messages.asSequence()
        .filter { it.role == MessageRole.USER && it.checkpointKey != null }
        .map { it.conversationId to it.checkpointKey }
        .toHashSet()
    return messages + pending.filterNot { (it.conversationId to it.checkpointKey) in receipts }
}
