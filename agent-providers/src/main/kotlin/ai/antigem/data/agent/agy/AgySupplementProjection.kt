package ai.antigem.data.agent.agy

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun withPendingAgySupplements(messages: List<ChatMessage>, pending: List<ChatMessage>): List<ChatMessage> {
    if (pending.isEmpty()) return messages
    val receipts = messages.asSequence()
        .filter { it.role == MessageRole.USER && it.checkpointKey != null }
        .map { it.conversationId to it.checkpointKey }
        .toHashSet()
    return messages + pending.filterNot { (it.conversationId to it.checkpointKey) in receipts }
}

/** Drop local-only supplement projections that can no longer be confirmed by the native timeline. */
internal fun AgyChatBackend.dropPendingSupplements(conversationId: String) {
    pendingSupplements.update { drafts -> drafts.filterKeys { it.conversation != conversationId } }
    supplementSettleJob?.cancel()
    supplementSettleJob = null
}

/**
 * A supplement accepted by the hub but never echoed into the idle timeline cannot be waiting
 * for the agent forever. Keep a short grace period for the native step to arrive, then retire it.
 */
internal fun AgyChatBackend.settleSupplementAfterIdle(
    conversationId: String,
    fullyIdle: Boolean,
) {
    if (!fullyIdle) {
        supplementSettleJob?.cancel()
        supplementSettleJob = null
        return
    }
    if (pendingSupplements.value.none { it.key.conversation == conversationId }) return
    if (supplementSettleJob?.isActive == true) return
    supplementSettleJob = backendScope.launch {
        delay(2_000L)
        if (trajectoryEngine.conversationId != conversationId || trajectoryEngine.isRunning) return@launch
        val receipts = _messages.value.asSequence()
            .filter { it.role == MessageRole.USER }
            .mapNotNull { it.checkpointKey }
            .toHashSet()
        pendingSupplements.update { drafts ->
            drafts.filterNot { (key, draft) ->
                key.conversation == conversationId &&
                    draft.supplementDelivery == SupplementDelivery.WAITING_FOR_AGENT &&
                    draft.checkpointKey?.let { it !in receipts } == true
            }
        }
    }
}
