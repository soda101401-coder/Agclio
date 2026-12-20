package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexCloudTurnOutcomeTest {
    @Test fun streamFailureKeepsPublishedReplyAndReceipts() {
        val reply = ChatMessage(
            id = "reply", conversationId = "cloud", role = MessageRole.ASSISTANT,
            content = "已读取文件", thoughtText = "先检查", modelId = "m", isStreaming = true,
            toolCalls = listOf(ToolCall(id = "cmd", command = "pwd", output = "/home", status = "SUCCESS")),
            structuredBlocks = listOf(StructuredBlock.FileDiff(id = "patch", entries = listOf(FileDiffEntry(path = "a.kt")))),
            createdAt = 100, sequence = 3,
        )
        val notice = "Codex 云端执行失败：stream closed"
        assertEquals(reply.copy(content = "已读取文件\n\n$notice", isStreaming = false), reply.withCloudFailure("reply", "stream closed"))
        val blockOnly = reply.copy(content = "", thoughtText = null, toolCalls = emptyList())
        assertEquals(blockOnly.copy(content = notice, isStreaming = false), blockOnly.withCloudFailure("reply", "stream closed"))
        val empty = reply.copy(content = "", thoughtText = null, toolCalls = emptyList(), structuredBlocks = emptyList())
        assertEquals(empty.copy(content = notice, isStreaming = false), empty.withCloudFailure("reply", "stream closed"))
        assertNull(reply.withCloudFailure("older-reply", "stream closed"))
    }

    @Test fun commandEventsPreserveNativeDisposition() {
        val expected = mapOf(
            "completed" to ai.antigem.domain.model.ExecutionState.SUCCESS,
            "failed" to ai.antigem.domain.model.ExecutionState.FAILED,
            "declined" to ai.antigem.domain.model.ExecutionState.REJECTED,
            null to ai.antigem.domain.model.ExecutionState.UNKNOWN,
            "other" to ai.antigem.domain.model.ExecutionState.UNKNOWN,
        )
        expected.forEach { (native, state) ->
            assertEquals(state, codexCloudCommandStatus(done = true, nativeStatus = native))
            assertEquals(ai.antigem.domain.model.ExecutionState.RUNNING, codexCloudCommandStatus(done = false, nativeStatus = native))
        }
    }

    @Test fun existingTextAndCleanExitDoNotOverrideNativeFailure() {
        val outcome = CodexCloudTurnOutcome()
        outcome.observe("turn.failed")
        outcome.observe("turn.completed")
        assertEquals(AgentRunPhase.FAILED, outcome.onExit(0))
        assertEquals(AgentRunPhase.FAILED, outcome.onExit(1))
    }

    @Test fun cleanProcessExitIsNotEvidenceOfNativeCompletion() {
        val outcome = CodexCloudTurnOutcome()
        assertEquals(AgentRunPhase.IDLE, outcome.onExit(0))
        assertEquals(AgentRunPhase.FAILED, outcome.onExit(1))
        assertNull(outcome.nativePhase)
        outcome.observe("turn.completed")
        assertEquals(AgentRunPhase.COMPLETED, outcome.onExit(0))
    }
}
