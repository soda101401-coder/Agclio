package ai.antigem.data.agent.openai

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import org.junit.Assert.*
import org.junit.Test

class SiwcContinuationTest {
    @Test fun includesActualResultsAndUncertainOutcomesWithoutReplayingCalls() {
        val messages = listOf(
            ChatMessage(conversationId = "c", role = MessageRole.USER, content = "Prepare report"),
            ChatMessage(conversationId = "c", role = MessageRole.ASSISTANT, content = "Partial",
                toolCalls = listOf(
                    ToolCall(id = "old-call", name = "read", toolType = ToolType.MCP, command = "read",
                        status = "SUCCESS", output = "actual result"),
                    ToolCall(name = "write", toolType = ToolType.MCP, command = "write", status = "TERMINATED"))))
        val draft = requireNotNull(siwcContinuationDraft(messages, emptyList(), emptyList()))
        assertTrue(draft.contains("actual result"))
        assertTrue(draft.contains("TERMINATED"))
        assertTrue(draft.contains("verify its actual outcome"))
        assertFalse(draft.contains("old-call"))
    }
}
