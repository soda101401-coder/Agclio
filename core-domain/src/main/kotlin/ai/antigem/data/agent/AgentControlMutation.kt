package ai.antigem.data.agent

import java.util.UUID

/**
 * The App-side control target, not a common wire schema. [owner] is the native adapter's
 * stable binding token and includes any account/connection generation it uses to own writes.
 */
data class AgentControlBinding(
    val owner: Any,
    val scope: AgentControlScope,
    val conversationId: String?,
    val sessionId: String?,
    val workspaceId: String?,
    val modelId: String,
)

data class AgentControlRequest(
    val binding: AgentControlBinding,
    val optionId: String,
    val choiceId: String,
    val category: AgentControlCategory = AgentControlCategory.OTHER,
    val operationId: UUID = UUID.randomUUID(),
) {
    internal fun sameControl(other: AgentControlRequest): Boolean =
        binding == other.binding && optionId == other.optionId && category == other.category
}

sealed interface AgentControlWriteState {
    /** Submitted (or accepted for processing), but do not replace the observed selection. */
    data object AwaitingNative : AgentControlWriteState

    /** The request returned without a native selection. Keep the last observation and allow an explicit retry. */
    data object Unconfirmed : AgentControlWriteState

    /** The adapter accepted the write. A canonical observation may still report another value. */
    data object Accepted : AgentControlWriteState

    /** The owning adapter explicitly committed this choice for the next native turn/boundary. */
    data object PreparedForNextTurn : AgentControlWriteState

    data class Rejected(val reason: String? = null) : AgentControlWriteState
}

/** A target separate from [AgentControl.selectedId], which always represents the observed value. */
data class AgentControlTransition(val targetId: String, val state: AgentControlWriteState)

/** At most one dispatched write plus the latest requested intent for the same bound control. */
@ConsistentCopyVisibility
data class AgentControlMutation private constructor(
    val request: AgentControlRequest,
    val inFlight: AgentControlRequest?,
    private val state: AgentControlWriteState,
) {
    val target: String get() = request.choiceId
    val transition: AgentControlTransition get() = AgentControlTransition(target, state)
    val securityScope: AgentControlScope? get() = when (request.category) {
        AgentControlCategory.PERMISSION, AgentControlCategory.REVIEW -> request.binding.scope
        else -> null
    }

    fun select(next: AgentControlRequest): AgentControlMutation {
        if (!request.sameControl(next) || next.operationId == request.operationId) return this
        if (inFlight != null && target == next.choiceId) return this
        return if (inFlight == null) begin(next) else copy(request = next, state = AgentControlWriteState.AwaitingNative)
    }

    fun complete(completed: AgentControlRequest, result: AgentControlWriteState): AgentControlMutation {
        if (inFlight != completed) return this
        val latestAlreadySatisfied = completed.choiceId == request.choiceId &&
            (result == AgentControlWriteState.Accepted || result == AgentControlWriteState.PreparedForNextTurn)
        if (completed.operationId != request.operationId && !latestAlreadySatisfied) return begin(request)
        val outcome = if (result == AgentControlWriteState.AwaitingNative) AgentControlWriteState.Unconfirmed else result
        return copy(inFlight = null, state = outcome)
    }

    /** [authoritativeAfterAcceptance] is for a known post-write read, not an arbitrary replayed frame. */
    fun observe(
        selectedId: String?,
        stillOffered: Boolean = true,
        binding: AgentControlBinding = request.binding,
        authoritativeAfterAcceptance: Boolean = false,
    ): AgentControlMutation? = when {
        binding != request.binding -> null
        inFlight != null -> this
        !stillOffered -> null
        state !is AgentControlWriteState.Rejected && selectedId == target -> null
        state == AgentControlWriteState.Accepted && authoritativeAfterAcceptance -> null
        else -> this
    }

    companion object {
        fun begin(request: AgentControlRequest): AgentControlMutation =
            AgentControlMutation(request, request, AgentControlWriteState.AwaitingNative)
    }
}
