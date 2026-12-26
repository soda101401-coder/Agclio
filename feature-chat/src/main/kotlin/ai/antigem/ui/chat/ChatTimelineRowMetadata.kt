package ai.antigem.ui.chat

import ai.antigem.domain.model.StructuredBlock
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.isMediaArtifactPath

internal data class ChatTimelineRowMetadata(
    val artifactGroups: Map<String, List<ChatFeedItem.Structured>>,
    val hiddenArtifactRows: Set<String>,
    val diagnosticFooterIds: Set<String>,
)

/** Prepare delivery groups and diagnostic actions in one pass through the visible feed. */
internal fun chatTimelineRowMetadata(items: List<ChatFeedItem>): ChatTimelineRowMetadata {
    val groups = mutableMapOf<String, List<ChatFeedItem.Structured>>()
    val hiddenRows = mutableSetOf<String>()
    val run = mutableListOf<ChatFeedItem.Structured>()
    val visibleDiagnostics = hashSetOf<String>()
    val diagnosticFooterIds = hashSetOf<String>()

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
        when (item) {
            is ChatFeedItem.AssistantBlock -> if (item.block is MarkdownBlock.AgentError) {
                visibleDiagnostics += item.messageId
            }
            is ChatFeedItem.Structured -> if (item.block is StructuredBlock.RawEventFallback) {
                visibleDiagnostics += item.messageId
            }
            is ChatFeedItem.AssistantFooter -> if (item.diagnosticText != null) {
                diagnosticFooterIds += item.message.id
            }
            else -> Unit
        }

        // Keep only contiguous non-media deliveries from the same message grouped.
        if (structured == null || delivery == null || !delivery.userFacing ||
            delivery.status != ai.antigem.domain.model.ExecutionState.SUCCESS ||
            delivery.requiresWorkspaceVerification || isMediaArtifactPath(delivery.name, delivery.uri)) {
            finishRun()
        } else {
            if (run.isNotEmpty() && run.first().messageId != structured.messageId) finishRun()
            run += structured
        }
    }
    finishRun()
    diagnosticFooterIds.retainAll(visibleDiagnostics)
    return ChatTimelineRowMetadata(groups, hiddenRows, diagnosticFooterIds)
}
