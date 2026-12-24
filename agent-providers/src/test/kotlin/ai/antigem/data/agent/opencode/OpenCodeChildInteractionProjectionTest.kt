package ai.antigem.data.agent.opencode

import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RunPhase
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSummary
import ai.antigem.data.session.toConversation
import ai.antigem.domain.model.AgentRunPhase
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeChildInteractionProjectionTest {
    private fun summary(id: String, parent: String, count: Int, provider: ProviderId = ProviderId.OPENCODE) =
        SessionSummary(
            key = SessionKey("my-profile", provider, id),
            title = id,
            phase = if (count > 0) RunPhase.WAITING_APPROVAL else RunPhase.IDLE,
            pendingApprovalCount = count,
            nativeExt = Json.parseToJsonElement("""{"parentID":"$parent"}"""),
        ).toConversation()

    @Test fun rustDirectoryParentAndPendingCountReachExistingChildHint() {
        val child = summary("child", "parent", 2)
        assertEquals("parent", child.parentConversationId)
        assertEquals(2, child.waitingStepCount)
        val interaction = listOf(child).openCodeChildInteractions().single()
        assertEquals("parent", interaction.parentId)
        assertEquals("child", interaction.sessionId)
        assertTrue(interaction.needsApproval)
    }

    @Test fun settledForeignAndSelfParentRowsNeverProduceChildHint() {
        val waiting = summary("waiting", "parent", 1)
        val foreign = summary("codex", "parent", 1, ProviderId.CODEX)
        val self = summary("self", "self", 1)
        val settled = summary("settled", "parent", 0)
        assertTrue(listOf(foreign, self, settled, waiting.copy(readOnly = true), waiting.copy(archived = true))
            .openCodeChildInteractions().isEmpty())
        val typedQuestion = waiting.copy(runPhase = AgentRunPhase.WAITING_INPUT)
        assertTrue(listOf(typedQuestion).openCodeChildInteractions().single().needsInput)
    }
}
