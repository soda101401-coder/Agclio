package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.StructuredBlock

/** Only verified native assistant resources are deliveries. This does not parse or replace Markdown. */
internal fun assistantResourceDeliveries(message: ChatMessage): List<StructuredBlock.ArtifactDelivery> {
    if (message.role != MessageRole.ASSISTANT || message.isStreaming) return emptyList()
    return message.attachments
        .filter { it.rustResourceId != null }
        .distinctBy { it.rustResourceId to it.name }
        .mapIndexed { index, file ->
            StructuredBlock.ArtifactDelivery(
                id = "${message.id}:native-file:$index", sequence = index, timestampMs = message.createdAt,
                name = file.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "attachment" },
                nativeAttachment = file,
            )
        }
}
