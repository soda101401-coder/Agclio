package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentRunPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexCloudTurnOutcomeTest {
    @Test fun commandEventsPreserveNativeDisposition() {
        val expected = mapOf(
            "completed" to ai.antigem.domain.model.ExecutionState.SUCCESS,
            "failed" to ai.antigem.domain.model.ExecutionState.FAILED,
            "declined" to ai.antigem.domain.model.ExecutionState.REJECTED,
            null to ai.antigem.domain.model.ExecutionState.UNKNOWN,
            "other" to ai.antigem.domain.model.ExecutionState.UNKNOWN,
        )
        expected.forEach { (native, state) ->
            assertEquals(state, codexCloudCommandStatus(done = true, nativeStatus = native))
            assertEquals(ai.antigem.domain.model.ExecutionState.RUNNING, codexCloudCommandStatus(done = false, nativeStatus = native))
        }
    }

    @Test fun existingTextAndCleanExitDoNotOverrideNativeFailure() {
        val outcome = CodexCloudTurnOutcome()
        outcome.observe("turn.failed")
        outcome.observe("turn.completed")
        assertEquals(AgentRunPhase.FAILED, outcome.onExit(0))
        assertEquals(AgentRunPhase.FAILED, outcome.onExit(1))
    }

    @Test fun cleanProcessExitIsNotEvidenceOfNativeCompletion() {
        val outcome = CodexCloudTurnOutcome()
        assertEquals(AgentRunPhase.IDLE, outcome.onExit(0))
        assertEquals(AgentRunPhase.FAILED, outcome.onExit(1))
        assertNull(outcome.nativePhase)
        outcome.observe("turn.completed")
        assertEquals(AgentRunPhase.COMPLETED, outcome.onExit(0))
    }
}
