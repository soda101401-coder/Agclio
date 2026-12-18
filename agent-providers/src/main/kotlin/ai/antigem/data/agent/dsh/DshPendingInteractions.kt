package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshUserQuestionRequest

/** One atomic projection of the DSH host's native pending waterfalls. */
data class DshPendingInteractions(
    val approvals: List<DshApprovalRequest> = emptyList(),
    val questions: List<DshUserQuestionRequest> = emptyList(),
) {
    data class Session(
        val approvals: List<DshApprovalRequest>,
        val questions: List<DshUserQuestionRequest>,
    ) {
        fun runSnapshot(id: String, observed: AgentRunSnapshot?): AgentRunSnapshot {
            val base = observed?.takeIf { it.conversationId == id && it.agent == AgentKind.DSH }
                ?: AgentRunSnapshot(conversationId = id, agent = AgentKind.DSH)
            return base.copy(
                phase = if (approvals.isNotEmpty()) AgentRunPhase.WAITING_APPROVAL else AgentRunPhase.WAITING_INPUT,
                pendingApprovalCount = approvals.size,
                pendingInputCount = questions.size,
                terminalConfirmed = false,
            )
        }
    }

    val hasPending: Boolean get() = approvals.isNotEmpty() || questions.isNotEmpty()
    val sessions: Map<String, Session> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val groupedApprovals = approvals.groupBy { it.sessionId }
        val groupedQuestions = questions.groupBy { it.sessionId }
        (groupedApprovals.keys + groupedQuestions.keys)
            .filter { it.isNotBlank() }
            .associateWith { Session(groupedApprovals[it].orEmpty(), groupedQuestions[it].orEmpty()) }
    }
}
