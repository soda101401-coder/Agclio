package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.StructuredBlock
import com.agclio.ui.components.MarkdownBlock
import com.agclio.ui.components.toUiMarkdownBlock

/**
 * Read-only linked turns already carry Rust's ordered native block projection.
 * Return null only for a source without that receipt (or an explicit different
 * presentation text); the existing generic bubble remains usable for old history.
 */
internal fun linkedCanonicalMarkdownBlocks(message: ChatMessage): List<MarkdownBlock>? {
    if (message.role != MessageRole.ASSISTANT) return null
    if (message.sentContent != null && message.sentContent != message.content) return null
    val text = message.structuredBlocks.filterIsInstance<StructuredBlock.Text>()
    if (text.any { !it.canonicalMarkdownPresent && it.markdownBlocks.isEmpty() }) return null
    if (text.isEmpty() && (message.content.isNotBlank() || !message.nativeTurnFeedProjection)) return null

    return buildList {
        val includedTools = HashSet<String>()
        for (record in message.structuredBlocks) {
            when (record) {
                is StructuredBlock.Text -> record.markdownBlocks.forEach { add(it.toUiMarkdownBlock()) }
                is StructuredBlock.ToolExecution -> if (includedTools.add(record.toolCall.id)) {
                    add(MarkdownBlock.AgentTool(record.toolCall))
                }
                is StructuredBlock.ErrorDetail -> add(MarkdownBlock.AgentError(
                    title = record.title, userMessage = record.userMessage, shortError = record.shortError,
                    fullError = record.fullError, errorCode = record.errorCode, errorId = record.errorId,
                    rawJson = record.rawJson, action = record.actionHint,
                ))
                else -> Unit // Thinking/footer are already rendered by MessageBubble.
            }
        }
        for (tool in message.toolCalls) if (includedTools.add(tool.id)) add(MarkdownBlock.AgentTool(tool))
    }
}
