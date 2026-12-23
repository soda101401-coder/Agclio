package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage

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
