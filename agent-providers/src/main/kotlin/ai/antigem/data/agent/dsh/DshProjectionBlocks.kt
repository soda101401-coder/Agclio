package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock

internal fun findLatestAssistantIndex(messages: List<ChatMessage>, turnStartIndex: Int?): Int {
    val start = turnStartIndex ?: 0
    for (index in messages.lastIndex downTo start) {
        val message = messages[index]
        if (message.role == MessageRole.ASSISTANT) return index
        if (message.role == MessageRole.USER && !message.isSupplement) break
    }
    return -1
}

internal fun wrapAssistantStructuredBlocks(message: ChatMessage): ChatMessage {
    if (message.role != MessageRole.ASSISTANT) return message
    val sequence = message.sequence ?: 0
    val time = message.createdAt
    val state = if (message.isStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS
    val blocks = buildList<StructuredBlock> {
        message.thoughtText?.takeIf { it.isNotBlank() }?.let {
            add(StructuredBlock.Thinking("${message.id}-thought", sequence, time, state,
                text = it, isStreaming = message.isStreaming))
        }
        if (message.content.isNotBlank()) {
            add(StructuredBlock.Text("${message.id}-text", sequence, time, state,
                markdown = message.content, isIntermediate = message.toolCalls.isNotEmpty(),
                isStreaming = message.isStreaming))
        }
        for (tool in message.toolCalls) {
            if (message.structuredBlocks.any { it is StructuredBlock.SubagentActivity && it.id == tool.id }) continue
            add(StructuredBlock.ToolExecution(tool.id, sequence, time,
                ExecutionState.fromLegacyStatus(tool.status), toolCallId = tool.id, toolCall = tool))
        }
        addAll(message.structuredBlocks)
    }
    return message.copy(structuredBlocks = blocks)
}
