package com.agclio.data.agent

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot

/** Per-owner observation, never infer a terminal result from idle/disconnect or replay. */
internal class ChatCompletionTurns {
    data class Turn(val agent: AgentKind, val id: String)

    private var activeTurn: Turn? = null
    private var observedActive = false
    private var wasActive = false
    private var announced = false
    private var baselineReceipt: String? = null
    private var terminalCatalogAtMs: Long? = null

    fun observe(snapshot: AgentRunSnapshot?) {
        if (snapshot?.phase == AgentRunPhase.RECONNECTING) return
        if (snapshot?.isActive != true) {
            wasActive = false
            return
        }
        val turn = snapshot.turn()
        if (!wasActive) {
            observedActive = true
            announced = false
            activeTurn = turn
            baselineReceipt = snapshot.nativeTerminalReceipt?.identity
            terminalCatalogAtMs = null
        } else if (turn != null && turn != activeTurn) {
            // Some native protocols expose a trajectory/execution identity while the
            // same turn is running; the baseline stays bound to this active interval.
            activeTurn = turn
        }
        wasActive = true
    }

    fun matches(snapshot: AgentRunSnapshot): Boolean = activeTurn == null || activeTurn == snapshot.turn()

    fun candidate(snapshot: AgentRunSnapshot?): Turn? {
        if (!observedActive || announced || snapshot == null || snapshot.isActive) return null
        val receipt = snapshot.nativeTerminalReceipt
        if (receipt != null && receipt.identity != baselineReceipt && receipt.phase.isTerminal) {
            return Turn(snapshot.agent, receipt.identity)
        }
        if (!snapshot.terminalConfirmed || !snapshot.phase.isTerminal) return null
        return activeTurn?.takeIf { it == snapshot.turn() }
    }

    fun finish(expected: Turn, latest: AgentRunSnapshot?, catalogUpdatedAt: Long? = null): AgentRunSnapshot? {
        if (candidate(latest) != expected || latest == null) return null
        announced = true
        terminalCatalogAtMs = catalogUpdatedAt ?: latest.updatedAtMs
        val receipt = latest.nativeTerminalReceipt
        return if (receipt != null && expected.id == receipt.identity)
            latest.copy(phase = receipt.phase, turnId = receipt.turnId, terminalConfirmed = true)
        else latest
    }

    /** A stale inventory row cannot resurrect an observed terminal after focus is lost. */
    fun catalogMayStillBeActive(updatedAt: Long): Boolean = terminalCatalogAtMs?.let { updatedAt > it } ?: true

    private fun AgentRunSnapshot.turn(): Turn? = turnId?.takeIf { it.isNotBlank() }?.let { Turn(agent, it) }
}
