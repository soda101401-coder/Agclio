package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.AgentRunPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class PaseoVisibleRunPhaseTest {
    @Test
    fun pendingQuestionAndApprovalHaveDifferentStatuses() {
        val running = AgentRunPhase.GENERATING
        assertEquals(AgentRunPhase.WAITING_INPUT, paseoVisibleRunPhase(running, true, true))
        assertEquals(AgentRunPhase.WAITING_APPROVAL, paseoVisibleRunPhase(running, true, false))
        assertEquals(running, paseoVisibleRunPhase(running, true, null))
    }

    @Test
    fun reconnectingAndTerminalReceiptsKeepTheirOriginalMeaning() {
        assertEquals(AgentRunPhase.RECONNECTING, paseoVisibleRunPhase(AgentRunPhase.GENERATING, false, true))
        assertEquals(AgentRunPhase.COMPLETED, paseoVisibleRunPhase(AgentRunPhase.COMPLETED, true, true))
    }
}
