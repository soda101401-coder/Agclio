package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentRunPhase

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
