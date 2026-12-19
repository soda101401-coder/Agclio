package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState

internal class CodexCloudTurnOutcome {
    private var reportedFailure = false

    var nativePhase: AgentRunPhase? = null
        private set

    fun observe(event: String) {
        when (event) {
            "turn.completed" -> if (nativePhase == null) nativePhase = AgentRunPhase.COMPLETED
            "turn.failed" -> nativePhase = AgentRunPhase.FAILED
            "error" -> reportedFailure = true
        }
    }

    fun onExit(exitCode: Int): AgentRunPhase =
        nativePhase ?: if (reportedFailure || exitCode != 0) AgentRunPhase.FAILED else AgentRunPhase.IDLE
}

/** Completing a command item does not imply the command was allowed to run. */
internal fun codexCloudCommandStatus(done: Boolean, nativeStatus: String?): ExecutionState = when {
    !done -> ExecutionState.RUNNING
    nativeStatus == "completed" -> ExecutionState.SUCCESS
    nativeStatus == "failed" -> ExecutionState.FAILED
    nativeStatus == "declined" -> ExecutionState.REJECTED
    else -> ExecutionState.UNKNOWN
}
