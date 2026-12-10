package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.QueuedMessageDelivery

/** Preserve delivery and stale snapshot semantics without exposing transport labels to UI. */
internal fun openCodeInboxDelivery(
    isUserMessage: Boolean,
    delivery: String?,
    unavailable: Boolean
): QueuedMessageDelivery = when {
    unavailable -> QueuedMessageDelivery.SYNC_PENDING
    !isUserMessage -> QueuedMessageDelivery.WAITING
    delivery == "steer" -> QueuedMessageDelivery.NEXT_MODEL_CALL
    delivery == "queue" -> QueuedMessageDelivery.AFTER_TURN
    else -> QueuedMessageDelivery.WAITING
}
