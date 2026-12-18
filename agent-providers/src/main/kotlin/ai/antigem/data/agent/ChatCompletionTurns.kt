package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot

/** Per-conversation notification state. Unknown/idle observations carry no outcome. */
internal class ChatCompletionTurns {
    data class Turn(val agent: AgentKind, val id: String)

    private var activeTurn: Turn? = null
    private var announced = false

    fun observe(snapshot: AgentRunSnapshot?) {
        if (snapshot?.isActive != true || snapshot.phase == AgentRunPhase.RECONNECTING) return
        val turn = snapshot.turn()
        if (turn != null && turn != activeTurn) {
            activeTurn = turn
            announced = false
        }
    }

    fun matches(snapshot: AgentRunSnapshot): Boolean = activeTurn == null || activeTurn == snapshot.turn()

    fun candidate(snapshot: AgentRunSnapshot?): Turn? {
        if (announced || snapshot?.terminalConfirmed != true || !snapshot.phase.isTerminal) return null
        return activeTurn?.takeIf { it == snapshot.turn() }
    }

    fun finish(expected: Turn, latest: AgentRunSnapshot?): AgentRunSnapshot? {
        if (candidate(latest) != expected) return null
        announced = true
        return latest
    }

    private fun AgentRunSnapshot.turn(): Turn? = turnId?.takeIf { it.isNotBlank() }?.let { Turn(agent, it) }
}
