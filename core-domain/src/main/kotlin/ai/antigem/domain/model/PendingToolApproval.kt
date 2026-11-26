package ai.antigem.domain.model

data class PendingToolApproval(
    val toolCall: ToolCall,
    val messageId: String
)
