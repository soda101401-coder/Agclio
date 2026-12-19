package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.AgentRunPhase

/** Paseo transports questions and approval requests through the same native permission channel. */
internal fun paseoVisibleRunPhase(
    phase: AgentRunPhase,
    connected: Boolean,
    pendingIsQuestion: Boolean?,
): AgentRunPhase = when {
    phase.isTerminal -> phase
    !connected && phase.isActive -> AgentRunPhase.RECONNECTING
    pendingIsQuestion == true -> AgentRunPhase.WAITING_INPUT
    pendingIsQuestion == false -> AgentRunPhase.WAITING_APPROVAL
    else -> phase
}
