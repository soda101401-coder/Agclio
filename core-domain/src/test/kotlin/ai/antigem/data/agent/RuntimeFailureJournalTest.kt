package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RuntimeFailureJournalTest {
    private val session = "CODEX:chat"

    private fun snapshot(
        phase: AgentRunPhase,
        turnId: String?,
        at: Long = 200L,
        start: Long? = 100L,
    ) = AgentRunSnapshot(
        conversationId = "chat", agent = AgentKind.CODEX, phase = phase,
        turnId = turnId, updatedAtMs = at, startedAtMs = start, notice = "ENOSPC",
    )

    private fun recorded(before: AgentRunSnapshot?, after: AgentRunSnapshot): RuntimeFailure? =
        RuntimeFailureJournal().run {
            observeTransition(session, before, after)
            entries.value[session]
        }

    @Test fun reconnectWithoutAConfirmedTurnDoesNotReportReplayedHistoryAsANewFailure() {
        assertNull(recorded(
            snapshot(AgentRunPhase.RECONNECTING, null),
            snapshot(AgentRunPhase.FAILED, "historical", at = 201),
        ))
    }

    @Test fun reconnectMustMatchTheFailingNativeTurn() {
        val reconnecting = snapshot(AgentRunPhase.RECONNECTING, "live")
        assertNull(recorded(reconnecting, snapshot(AgentRunPhase.FAILED, null, at = 201)))
        assertEquals(RuntimeFailureStage.RUN,
            recorded(reconnecting, snapshot(AgentRunPhase.FAILED, "live", at = 201))?.stage)
    }

    @Test fun knownDifferentTurnsCannotBeJoinedWithoutTimestamps() {
        assertNull(recorded(
            snapshot(AgentRunPhase.GENERATING, "first", start = null),
            snapshot(AgentRunPhase.FAILED, "another", at = 201, start = null),
        ))
    }

    @Test fun anActuallyObservedRunningTurnStillReportsTheFailure() {
        val live = snapshot(AgentRunPhase.GENERATING, "same")
        val failed = snapshot(AgentRunPhase.FAILED, "same", at = 201)
        assertEquals("ENOSPC", recorded(live, failed)?.code)
        // State-only engines still qualify on a real running observation.
        assertEquals(RuntimeFailureStage.RUN, recorded(live.copy(turnId = null), failed.copy(turnId = null))?.stage)
    }

    @Test fun initialIdleForeignAndOutOfOrderFailuresDoNotQualify() {
        val live = snapshot(AgentRunPhase.GENERATING, "same")
        val failed = snapshot(AgentRunPhase.FAILED, "same", at = 201)
        assertNull(recorded(null, failed))
        assertNull(recorded(live.copy(phase = AgentRunPhase.IDLE), failed))
        assertNull(recorded(live, failed.copy(conversationId = "unrelated")))
        assertNull(recorded(live, failed.copy(updatedAtMs = 199)))
    }
}
