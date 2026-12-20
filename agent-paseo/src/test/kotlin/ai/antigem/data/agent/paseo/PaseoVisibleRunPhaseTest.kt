package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun nativeDirectoryRecoversTurnWithoutConfirmingATerminalReceipt() {
        val disconnected = AgentRunSnapshot(
            phase = AgentRunPhase.RECONNECTING, turnId = "native:a", startedAtMs = 10L,
        )
        val running = paseoReportedRunPhase("running", true)
        val sameTurn = disconnected.afterPaseoReconnect(running, "a", null)
        assertEquals(AgentRunPhase.GENERATING, sameTurn.phase)
        assertEquals("native:a", sameTurn.turnId)
        assertEquals(10L, sameTurn.startedAtMs!!)
        assertFalse(sameTurn.terminalConfirmed)

        val nextTurn = disconnected.afterPaseoReconnect(running, "b", 20L)
        assertEquals("native:b", nextTurn.turnId)
        assertEquals(20L, nextTurn.startedAtMs!!)
        assertFalse(nextTurn.terminalConfirmed)

        val missingTurn = disconnected.afterPaseoReconnect(running, null, null)
        assertNull(missingTurn.turnId)
        assertNull(missingTurn.startedAtMs)

        val idle = disconnected.afterPaseoReconnect(paseoReportedRunPhase("idle", false), null, null)
        assertEquals(AgentRunPhase.IDLE, idle.phase)
        assertNull(idle.turnId)
        assertFalse(idle.terminalConfirmed)

        val failed = disconnected.afterPaseoReconnect(paseoReportedRunPhase("error", false), null, null)
        assertEquals(AgentRunPhase.FAILED, failed.phase)
        assertFalse(failed.terminalConfirmed)
    }

    @Test
    fun reconnectingAndTerminalReceiptsKeepTheirOriginalMeaning() {
        assertEquals(AgentRunPhase.RECONNECTING, paseoVisibleRunPhase(AgentRunPhase.GENERATING, false, true))
        assertEquals(AgentRunPhase.COMPLETED, paseoVisibleRunPhase(AgentRunPhase.COMPLETED, true, true))
    }
}
