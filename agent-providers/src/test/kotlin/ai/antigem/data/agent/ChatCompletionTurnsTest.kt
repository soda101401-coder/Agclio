package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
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
}
