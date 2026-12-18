package ai.antigem.data.remote

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation

/** Wire status may report an outcome only for the new native turn observed in the dispatched chat. */
internal class ExternalMcpTurnObservation(
    conversationId: String,
    private val agent: AgentKind,
    private val previousTurnId: String?,
) {
    var conversationId: String = conversationId
        private set
    private var observedTurnId: String? = null

    fun followFirstPromptHandoff(conversation: Conversation?) {
        val handoff = conversation?.firstPromptHandoff ?: return
        if (conversation.agent == agent && handoff.draftId == conversationId &&
            handoff.conversationId == conversation.id && observedTurnId == null
        ) conversationId = handoff.conversationId
    }

    fun phase(snapshot: AgentRunSnapshot?): AgentRunPhase? {
        if (snapshot == null || snapshot.conversationId != conversationId || snapshot.agent != agent) return null
        val turnId = snapshot.turnId?.takeIf { it.isNotBlank() && it != previousTurnId } ?: return null
        if (observedTurnId == null && snapshot.isActive && snapshot.phase != AgentRunPhase.RECONNECTING) {
            observedTurnId = turnId
        }
        if (turnId != observedTurnId || snapshot.phase == AgentRunPhase.IDLE) return null
        return snapshot.phase.takeUnless { it.isTerminal && !snapshot.terminalConfirmed }
    }
}
