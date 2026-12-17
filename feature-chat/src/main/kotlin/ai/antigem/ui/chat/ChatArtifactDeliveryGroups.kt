package ai.antigem.ui.chat

import ai.antigem.domain.model.StructuredBlock
import ai.antigem.ui.components.isMediaArtifactPath

/** Group only contiguous non-media deliveries from the same message, leaving feed keys and owners intact. */
internal fun artifactDeliveryGroups(
    items: List<ChatFeedItem>,
): Pair<Map<String, List<ChatFeedItem.Structured>>, Set<String>> {
    val groups = mutableMapOf<String, List<ChatFeedItem.Structured>>()
    val hiddenRows = mutableSetOf<String>()
    val run = mutableListOf<ChatFeedItem.Structured>()

    fun finishRun() {
        if (run.size > 1) {
            groups[run.first().key] = run.toList()
            for (index in 1 until run.size) hiddenRows += run[index].key
        }
        run.clear()
    }

    for (item in items) {
        val structured = item as? ChatFeedItem.Structured
        val delivery = structured?.block as? StructuredBlock.ArtifactDelivery
        if (structured == null || delivery == null || isMediaArtifactPath(delivery.name, delivery.uri)) {
            finishRun()
        } else {
            if (run.isNotEmpty() && run.first().messageId != structured.messageId) finishRun()
            run += structured
        }
    }
    finishRun()
    return groups to hiddenRows
}
