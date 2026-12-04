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
    fun agyReasoningUsesOnlyAdvertisedModelVariants() {
        val variants = listOf(
            AiModel("n-medium", "Example (Medium)", key = "example-medium", baseName = "Example"),
            AiModel("n-extra", "Example (Extra)", key = "example-xhigh", baseName = "Example (Extra)"),
            AiModel("n-max", "Example (Max)", key = "example-max", baseName = "Example (Max)")
        )
        assertEquals(listOf("Medium", "XHigh", "Max"), agyReasoningVariants(variants, "n-medium").map { it.tierLabel })
        assertEquals(listOf("n-medium", "n-extra", "n-max"), agyReasoningVariants(variants, "n-extra").map { it.model.id })
        assertTrue(agyReasoningVariants(variants.take(1), "n-medium").isEmpty())
        val fixed = listOf(
            AiModel("o1", "Orchestrator (Neon)", baseName = "Orchestrator"),
            AiModel("o2", "Orchestrator (Carbon)", baseName = "Orchestrator"),
            AiModel("unrelated", "High performance model", baseName = "High performance model")
        )
        assertTrue(agyReasoningVariants(fixed, "o1").isEmpty())
        assertEquals(fixed.map { it.id }, groupModelsByBaseName(fixed).map { it.variants.single().model.id })
        assertEquals(fixed.map { it.displayName }, groupModelsByBaseName(fixed).map { it.baseName })
        assertEquals("", groupModelsByBaseName(fixed).last().variants.single().tierLabel)
        val duplicate = variants + variants.first().copy(id = "alias-medium")
        assertTrue(agyReasoningVariants(duplicate, "n-medium").isEmpty())
        assertEquals(duplicate.map { it.id }, groupModelsByBaseName(duplicate).map { it.variants.single().model.id })
    }

    @Test
    fun agentKind_containsAllExpectedProviders() {
        val names = AgentKind.entries.map { it.name }.toSet()
        assertTrue(setOf("AGY", "CLAUDE", "CODEX", "OPENCODE").all { it in names })
    }
}
