package ai.antigem.data.remote

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.FirstPromptHandoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalMcpTurnObservationTest {
    private fun row(
        phase: AgentRunPhase,
        turn: String = "new",
        conversation: String = "bound",
        confirmed: Boolean = false,
    ) = AgentRunSnapshot(conversation, AgentKind.DSH, phase = phase, turnId = turn, terminalConfirmed = confirmed)

    @Test fun onlyActualOutcomeForObservedTurnIsReturned() {
        val observation = ExternalMcpTurnObservation("bound", AgentKind.DSH, "old")
        assertNull(observation.phase(row(AgentRunPhase.COMPLETED, "old", confirmed = true)))
        assertEquals(AgentRunPhase.GENERATING, observation.phase(row(AgentRunPhase.GENERATING)))
        assertNull(observation.phase(row(AgentRunPhase.COMPLETED)))
        assertNull(observation.phase(row(AgentRunPhase.IDLE)))
        assertEquals(AgentRunPhase.RECONNECTING, observation.phase(row(AgentRunPhase.RECONNECTING)))
        assertEquals(AgentRunPhase.FAILED, observation.phase(row(AgentRunPhase.FAILED, confirmed = true)))
    }

    @Test fun focusAndAnotherTurnCannotSupplyTheReply() {
        val observation = ExternalMcpTurnObservation("bound", AgentKind.DSH, "old")
        assertNull(observation.phase(row(AgentRunPhase.GENERATING, conversation = "other")))
        assertNull(observation.phase(row(AgentRunPhase.COMPLETED, confirmed = true)))
        assertEquals(AgentRunPhase.WAITING_INPUT, observation.phase(row(AgentRunPhase.WAITING_INPUT)))
        assertNull(observation.phase(row(AgentRunPhase.COMPLETED, "later", confirmed = true)))
        assertEquals(AgentRunPhase.COMPLETED, observation.phase(row(AgentRunPhase.COMPLETED, confirmed = true)))
    }

    @Test fun onlyAnExactNativeDraftHandoffCanChangeTheTarget() {
        val observation = ExternalMcpTurnObservation("bound", AgentKind.DSH, null)
        val incoming = Conversation(id = "native", agent = AgentKind.DSH)
        observation.followFirstPromptHandoff(incoming)
        assertEquals("bound", observation.conversationId)
        observation.followFirstPromptHandoff(incoming.copy(firstPromptHandoff = FirstPromptHandoff("other", "native", "prompt")))
        assertEquals("bound", observation.conversationId)
        observation.followFirstPromptHandoff(incoming.copy(firstPromptHandoff = FirstPromptHandoff("bound", "native", "prompt")))
        assertEquals("native", observation.conversationId)
        assertEquals(AgentRunPhase.GENERATING, observation.phase(row(AgentRunPhase.GENERATING, conversation = "native")))
        assertEquals(AgentRunPhase.COMPLETED, observation.phase(row(AgentRunPhase.COMPLETED, conversation = "native", confirmed = true)))
    }

}
