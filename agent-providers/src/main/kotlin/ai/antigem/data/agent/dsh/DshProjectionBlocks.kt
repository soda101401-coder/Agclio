package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall

internal fun buildToolExecutionBlock(
    tool: ToolCall,
    timestampMs: Long,
    sequence: Int = 0
): StructuredBlock.ToolExecution = StructuredBlock.ToolExecution(
    id = tool.id,
    sequence = sequence,
    timestampMs = timestampMs,
    status = ExecutionState.fromLegacyStatus(tool.status),
    nativeEventId = tool.id,
    toolCallId = tool.id,
    toolCall = tool,
    argumentsRaw = tool.inputRaw?.takeIf { it.isNotBlank() }
)

/**
 * Preserves exact chronological block order across an entire DSH assistant turn,
 * assigns monotonically increasing [StructuredBlock.sequence] numbers, and computes
 * [StructuredBlock.Text.isIntermediate] / [StructuredBlock.Text.isFinal] based on
 * whether any tool or subagent execution follows that text block in the turn.
 */
internal fun finalizeTurnStructuredBlocks(
    blocks: List<StructuredBlock>,
    isTurnStreaming: Boolean
): List<StructuredBlock> {
    if (blocks.isEmpty()) return emptyList()
    var lastToolIdx = -1
    var lastTextIdx = -1
    for (idx in blocks.indices) {
        when (blocks[idx]) {
            is StructuredBlock.ToolExecution, is StructuredBlock.SubagentActivity -> lastToolIdx = idx
            is StructuredBlock.Text -> lastTextIdx = idx
            else -> Unit
        }
    }
    return blocks.mapIndexed { idx, block ->
        when (block) {
            is StructuredBlock.Thinking -> block.copy(sequence = idx)
            is StructuredBlock.Text -> {
                val hasFollowingTool = lastToolIdx > idx
                block.copy(
                    sequence = idx,
                    isIntermediate = hasFollowingTool,
                    isFinal = !isTurnStreaming && !hasFollowingTool && idx == lastTextIdx
                )
            }
            is StructuredBlock.ToolExecution -> block.copy(
                sequence = idx,
                nativeEventId = block.nativeEventId ?: block.toolCallId
            )
            is StructuredBlock.SubagentActivity -> block.copy(sequence = idx)
            is StructuredBlock.PlanProgress -> block.copy(sequence = idx)
            is StructuredBlock.ArtifactDelivery -> block.copy(sequence = idx)
            is StructuredBlock.ErrorDetail -> block.copy(sequence = idx)
            is StructuredBlock.FileDiff -> block.copy(sequence = idx)
            is StructuredBlock.InteractionRequest -> block.copy(sequence = idx)
            is StructuredBlock.CompactionEvent -> block.copy(sequence = idx)
            is StructuredBlock.ModelSwitchEvent -> block.copy(sequence = idx)
            else -> block
        }
    }
}
