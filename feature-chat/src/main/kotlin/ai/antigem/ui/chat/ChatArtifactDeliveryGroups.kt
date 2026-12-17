package ai.antigem.ui.chat

import ai.antigem.domain.model.StructuredBlock

/** Group only contiguous deliveries from the same message, leaving feed keys and owners intact. */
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
        if (item !is ChatFeedItem.Structured || item.block !is StructuredBlock.ArtifactDelivery) {
            finishRun()
        } else {
            if (run.isNotEmpty() && run.first().messageId != item.messageId) finishRun()
            run += item
        }
    }
    finishRun()
    return groups to hiddenRows
}
