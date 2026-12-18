package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.protocol.dsh.DshProtocol
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshPendingInteractionsTest {
    private val payload = JsonObject(emptyMap())

    @Test fun nativeQuestionsAndApprovalsKeepTheirOwnSessionAndStatus() {
        val waiting = DshPendingInteractions(
            approvals = listOf(DshProtocol.decodeApprovalRequest("approval", "one", payload)),
            questions = listOf(DshProtocol.decodeUserQuestionRequest("question", "two", payload))
        )
        assertTrue(waiting.hasPending)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, waiting.sessions.getValue("one").runSnapshot("one", null).phase)
        val question = waiting.sessions.getValue("two").runSnapshot("two", null)
        assertEquals(AgentRunPhase.WAITING_INPUT, question.phase)
        assertEquals(0, question.pendingApprovalCount)
        assertEquals(1, question.pendingInputCount)
        assertNull(waiting.sessions["unrelated"])
    }

    @Test fun attentionPreservesNativeTurnMetadataAndApprovalsHavePriority() {
        val waiting = DshPendingInteractions(
            approvals = listOf(DshProtocol.decodeApprovalRequest("approval", "same", payload)),
            questions = listOf(DshProtocol.decodeUserQuestionRequest("question", "same", payload))
        )
        val openTurn = AgentRunSnapshot(conversationId = "same", agent = AgentKind.DSH,
            phase = AgentRunPhase.RUNNING_COMMAND, turnId = "9", startedAtMs = 7L)
        val confirmation = waiting.sessions.getValue("same").runSnapshot("same", openTurn)
        assertEquals("9", confirmation.turnId)
        assertEquals(7L, confirmation.startedAtMs ?: -1L)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, confirmation.phase)
        val question = waiting.copy(approvals = emptyList()).sessions.getValue("same").runSnapshot("same", openTurn)
        assertEquals(AgentRunPhase.WAITING_INPUT, question.phase)
        assertFalse(DshPendingInteractions().hasPending)
    }

    @Test fun unboundNativeRequestProtectsRuntimeButNeverAppearsInAnArbitraryChat() {
        val waiting = DshPendingInteractions(questions = listOf(DshProtocol.decodeUserQuestionRequest("question", "", payload)))
        assertTrue(waiting.hasPending)
        assertTrue(waiting.sessions.isEmpty())
    }
}
