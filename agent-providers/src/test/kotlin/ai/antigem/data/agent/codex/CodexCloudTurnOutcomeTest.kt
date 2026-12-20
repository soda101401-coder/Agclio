package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
        val finished = requireNotNull(reply.withCloudFailure("reply", "stream closed"))
        assertEquals(reply.copy(isStreaming = false, structuredBlocks = finished.structuredBlocks), finished)
        assertEquals(listOf(0, 1, 2, 3, 4), finished.structuredBlocks.map { it.sequence })
        assertEquals("先检查", (finished.structuredBlocks[0] as StructuredBlock.Thinking).text)
        assertEquals(reply.toolCalls.single(), (finished.structuredBlocks[1] as StructuredBlock.ToolExecution).toolCall)
        assertEquals((reply.structuredBlocks.single() as StructuredBlock.FileDiff).copy(sequence = 2), finished.structuredBlocks[2])
        assertEquals("已读取文件", (finished.structuredBlocks[3] as StructuredBlock.Text).markdown)
        assertEquals("stream closed", (finished.structuredBlocks[4] as StructuredBlock.ErrorDetail).userMessage)
        val blockOnly = reply.copy(content = "", thoughtText = null, toolCalls = emptyList())
        assertEquals(listOf(0, 1), blockOnly.withCloudFailure("reply", "stream closed")!!.structuredBlocks.map { it.sequence })
        val empty = blockOnly.copy(structuredBlocks = emptyList())
        val failedBeforeOutput = empty.withCloudFailure("reply", "stream closed")!!
        assertEquals("", failedBeforeOutput.content)
        assertEquals("stream closed", (failedBeforeOutput.structuredBlocks.single() as StructuredBlock.ErrorDetail).userMessage)
        val fenced = empty.copy(content = "Partial\n\n```kotlin\nval x = 1")
        val fencedBlocks = fenced.withCloudFailure("reply", "stream closed")!!.structuredBlocks
        val text = fencedBlocks[0] as StructuredBlock.Text
        assertEquals(fenced.content, text.markdown)
        assertEquals(false, text.isIntermediate)
        assertEquals("stream closed", (fencedBlocks[1] as StructuredBlock.ErrorDetail).userMessage)
        assertNull(reply.withCloudFailure("older-reply", "stream closed"))
    }

    @Test fun completedFileDiffDoesNotHideReplyOrToolReceipt() {
        val tool = ToolCall(id = "command", command = "pwd", output = "/work", status = "SUCCESS")
        val diff = StructuredBlock.FileDiff(id = "diff", entries = listOf(FileDiffEntry(path = "a.kt")))
        val reply = ChatMessage(
            id = "reply", conversationId = "cloud", role = MessageRole.ASSISTANT,
            content = "Updated a.kt", toolCalls = listOf(tool), structuredBlocks = listOf(diff),
        )
        val completed = reply.withCloudReceipts(AgentRunPhase.COMPLETED)
        assertEquals(listOf(0, 1, 2), completed.structuredBlocks.map { it.sequence })
        assertEquals(tool, (completed.structuredBlocks[0] as StructuredBlock.ToolExecution).toolCall)
        assertEquals(diff.copy(sequence = 1), completed.structuredBlocks[1])
        assertEquals(StructuredBlock.Text("codex_cloud_text_reply", sequence = 2, markdown = reply.content), completed.structuredBlocks[2])
        assertSame(reply, reply.withCloudReceipts(AgentRunPhase.CANCELED))
        assertSame(reply, reply.withCloudReceipts(AgentRunPhase.IDLE))
        val noFiles = reply.copy(structuredBlocks = emptyList())
        assertSame(noFiles, noFiles.withCloudReceipts(AgentRunPhase.COMPLETED))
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
