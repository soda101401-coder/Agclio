package ai.antigem.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelTest {
    @Test
    fun queuedMessage_defaultsAndPaseoFlags() {
        val queued = QueuedMessage(
            id = "msg-1",
            text = "hello",
            attachmentCount = 2,
            canSendNow = false,
            canDelete = false,
            isPending = true
        )
        assertEquals("msg-1", queued.id)
        assertEquals(2, queued.attachmentCount)
        assertFalse(queued.canSendNow)
        assertFalse(queued.canDelete)
        assertTrue(queued.isPending)
    }

    @Test
    fun pendingToolApproval_preservesIdentity() {
        val tool = ToolCall(id = "tc-1", name = "run_cmd", command = "echo hi", status = "WAITING")
        val approval = PendingToolApproval(toolCall = tool, messageId = "m-42")
        assertEquals("tc-1", approval.toolCall.id)
        assertEquals("m-42", approval.messageId)
    }

    @Test
    fun agentKind_containsAllExpectedProviders() {
        val names = AgentKind.entries.map { it.name }.toSet()
        assertTrue(setOf("AGY", "CLAUDE", "CODEX", "OPENCODE").all { it in names })
    }
}
