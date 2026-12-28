package com.agclio.data.agent

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentNativeTerminalReceipt
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ChatCompletionTurnsTest {
    private fun snapshot(id: String?, phase: AgentRunPhase, confirmed: Boolean = false) =
        AgentRunSnapshot(conversationId = "chat", agent = AgentKind.CODEX, phase = phase,
            turnId = id, terminalConfirmed = confirmed)

    @Test fun lostActivityAndDisconnectedStatesCannotCompleteOrVibrate() {
        val turns = ChatCompletionTurns()
        turns.observe(snapshot("first", AgentRunPhase.GENERATING))
        assertNull(turns.candidate(null))
        assertNull(turns.candidate(snapshot(null, AgentRunPhase.IDLE)))
        assertNull(turns.candidate(snapshot("first", AgentRunPhase.RECONNECTING)))
        assertNull(turns.candidate(snapshot("first", AgentRunPhase.COMPLETED)))
    }

    @Test fun lateNativeFailureReplacesPendingOutcomeAndFiresOnce() {
        val turns = ChatCompletionTurns()
        turns.observe(snapshot("first", AgentRunPhase.GENERATING))
        assertNull(turns.candidate(null))
        val completed = snapshot("first", AgentRunPhase.COMPLETED, confirmed = true)
        val id = checkNotNull(turns.candidate(completed))
        val failed = snapshot("first", AgentRunPhase.FAILED, confirmed = true)
        assertEquals(AgentRunPhase.FAILED, turns.finish(id, failed)?.phase)
        assertNull(turns.finish(id, failed))
        turns.observe(snapshot("first", AgentRunPhase.WAITING_INPUT))
        assertNull(turns.candidate(completed))
    }

    @Test fun newTurnAndDifferentOwnerInvalidateQueuedOldCompletion() {
        val turns = ChatCompletionTurns()
        turns.observe(snapshot("first", AgentRunPhase.GENERATING))
        val old = snapshot("first", AgentRunPhase.COMPLETED, confirmed = true)
        val queued = checkNotNull(turns.candidate(old))
        turns.observe(snapshot("second", AgentRunPhase.WAITING_MODEL))
        assertFalse(turns.matches(old))
        assertNull(turns.finish(queued, old))
        assertNull(turns.candidate(snapshot("second", AgentRunPhase.COMPLETED, true).copy(agent = AgentKind.DSH)))
        val current = snapshot("second", AgentRunPhase.COMPLETED, confirmed = true)
        assertEquals(current, turns.finish(checkNotNull(turns.candidate(current)), current))
    }

    @Test fun replayedHistoryNeverAnnouncesWithoutAnObservedLiveTurn() {
        val turns = ChatCompletionTurns()
        val completed = snapshot("historical", AgentRunPhase.COMPLETED, confirmed = true)
        turns.observe(completed)
        assertNull(turns.candidate(completed))
        turns.observe(snapshot("historical", AgentRunPhase.RECONNECTING))
        assertNull(turns.candidate(completed))
    }
    @Test fun idleAloneDoesNotCompleteButLaterNativeReceiptDoes() {
        val turns = ChatCompletionTurns()
        val old = AgentNativeTerminalReceipt("owner|old", "old", AgentRunPhase.COMPLETED)
        val active = snapshot("trajectory", AgentRunPhase.GENERATING).copy(nativeTerminalReceipt = old)
        turns.observe(active)
        val idle = snapshot(null, AgentRunPhase.IDLE).copy(nativeTerminalReceipt = old)
        turns.observe(idle)
        assertNull(turns.candidate(idle))
        val receipt = AgentNativeTerminalReceipt("owner|new", "client-message", AgentRunPhase.COMPLETED)
        val settled = idle.copy(nativeTerminalReceipt = receipt, updatedAtMs = 50)
        val candidate = checkNotNull(turns.candidate(settled))
        assertEquals(AgentRunPhase.COMPLETED, turns.finish(candidate, settled)?.phase)
        assertNull(turns.candidate(settled))
        assertFalse(turns.catalogMayStillBeActive(49))
    }

    @Test fun nativeReceiptBeforeIdleKeepsRealFailureAndNewRunCancelsPending() {
        val turns = ChatCompletionTurns()
        turns.observe(snapshot("a", AgentRunPhase.GENERATING))
        val receipt = AgentNativeTerminalReceipt("owner|a", "a", AgentRunPhase.FAILED)
        val stillActive = snapshot("a", AgentRunPhase.GENERATING).copy(nativeTerminalReceipt = receipt)
        turns.observe(stillActive)
        assertNull(turns.candidate(stillActive))
        val idle = snapshot(null, AgentRunPhase.IDLE).copy(nativeTerminalReceipt = receipt)
        turns.observe(idle)
        val first = checkNotNull(turns.candidate(idle))
        turns.observe(snapshot("b", AgentRunPhase.GENERATING).copy(nativeTerminalReceipt = receipt))
        assertNull(turns.finish(first, idle))
        val canceled = snapshot(null, AgentRunPhase.IDLE).copy(
            nativeTerminalReceipt = AgentNativeTerminalReceipt("owner|b", "b", AgentRunPhase.CANCELED))
        turns.observe(canceled)
        assertEquals(AgentRunPhase.CANCELED, turns.finish(checkNotNull(turns.candidate(canceled)), canceled)?.phase)
    }

}
