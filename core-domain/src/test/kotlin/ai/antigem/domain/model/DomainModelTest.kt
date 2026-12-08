package ai.antigem.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelTest {
    @Test
    fun replyDurationIsIndependentOfTokenAccounting() {
        val reply = ChatMessage(conversationId = "session", role = MessageRole.ASSISTANT, content = "Done")
        assertEquals(null, reply.replyDurationMs)
        assertEquals(4200L, reply.copy(responseDurationMs = 4200L).replyDurationMs)
        assertEquals(3100L, reply.copy(tokenUsage = TokenUsage(durationMs = 3100L)).replyDurationMs)
        assertEquals(4200L, reply.copy(responseDurationMs = 4200L,
            tokenUsage = TokenUsage(durationMs = 3100L)).replyDurationMs)
        assertEquals(null, reply.copy(responseDurationMs = 0L).replyDurationMs)
    }

    @Test
    fun composerKeepsHighFrequencyControlsAndRetainsNativeChoices() {
        val choices = listOf("inherit", "manual", "smart", "wide", "auto").map {
            ai.antigem.data.agent.AgentControlChoice(it, it)
        }
        val control = ai.antigem.data.agent.AgentControl("permission", "Permissions", "wide", choices,
            category = "permission", quickChoiceIds = setOf("manual", "smart", "auto"))
        assertEquals(ai.antigem.data.agent.AgentControlPlacement.QUICK, control.placement)
        assertEquals(listOf("manual", "smart", "wide", "auto"), control.composerChoices().map { it.id })
        assertEquals(listOf("inherit", "manual", "smart", "wide", "auto"),
            control.composerChoices("inherit").map { it.id })
        assertEquals(listOf("manual", "smart", "auto"), control.copy(selectedId = "smart").composerChoices().map { it.id })
        assertEquals(choices, control.choices)
        for (category in listOf("mode", "reasoning", "permission")) {
            assertEquals(ai.antigem.data.agent.AgentControlPlacement.QUICK,
                ai.antigem.data.agent.AgentControl("id", "Label", null, choices, category = category).placement)
        }
        for (category in listOf("review", "speed", "model_config", "unknown")) {
            val optional = ai.antigem.data.agent.AgentControl("id", "Label", null, choices, category = category)
            assertEquals(ai.antigem.data.agent.AgentControlPlacement.MORE, optional.placement)
            assertTrue(optional.isChatControl)
        }
        assertFalse(control.copy(placement = ai.antigem.data.agent.AgentControlPlacement.SETTINGS).isChatControl)
    }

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
    fun fromApiParsesXHighAndMaxTiers() {
        val xhigh = AiModel.fromApi("gemini-4-neon-xhigh", "Gemini 4 Neon (XHigh)")
        assertEquals("Gemini 4 Neon", xhigh.baseName)
        assertEquals("XHigh", xhigh.tier)
        assertTrue(xhigh.supportsThinking)
        assertEquals(ModelFamily.GEMINI, xhigh.family)

        val max = AiModel.fromApi("claude-opus-5-5-max", "Claude Opus 5.5 (Max)")
        assertEquals("Claude Opus 5.5", max.baseName)
        assertEquals("Max", max.tier)
        assertTrue(max.supportsThinking)
        assertEquals(ModelFamily.CLAUDE, max.family)
    }

    @Test
    fun agentKind_containsAllExpectedProviders() {
        val names = AgentKind.entries.map { it.name }.toSet()
        assertTrue(setOf("AGY", "CLAUDE", "CODEX", "OPENCODE").all { it in names })
    }
}
