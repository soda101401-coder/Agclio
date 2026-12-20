package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot

internal fun paseoReportedRunPhase(status: String, running: Boolean): AgentRunPhase = when (status) {
    "initializing" -> AgentRunPhase.WAITING_MODEL
    "error" -> AgentRunPhase.FAILED
    "closed" -> AgentRunPhase.INTERRUPTED
    else -> if (running) AgentRunPhase.GENERATING else AgentRunPhase.IDLE
}

internal fun AgentRunSnapshot.afterPaseoReconnect(
    phase: AgentRunPhase,
    nativeTurnId: String?,
    nativeStartedAtMs: Long?,
): AgentRunSnapshot {
    val observedTurn = nativeTurnId?.takeIf { phase.isActive && it.isNotBlank() }?.let { "native:$it" }
    return copy(
        phase = phase,
        turnId = observedTurn,
        startedAtMs = observedTurn?.let { id -> nativeStartedAtMs ?: startedAtMs.takeIf { turnId == id } },
        terminalConfirmed = false,
    )
}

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
