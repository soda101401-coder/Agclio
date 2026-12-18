package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery

internal fun AcpChatBackend.Transcript.restoredMessages(): List<ChatMessage> =
    if (unconfirmedSupplementIds.isEmpty()) messages else messages.map {
        if (it.isSupplement && it.id in unconfirmedSupplementIds)
            it.copy(supplementDelivery = if (pendingTeamRows[it.id] == false) SupplementDelivery.NOT_SENT
                else SupplementDelivery.UNCONFIRMED) else it
    }

internal fun AcpChatBackend.Transcript.stageSupplement(user: ChatMessage): AcpChatBackend.Transcript {
    // Stream updates reduce into the last assistant; never make a pending user row the reducer's target.
    val rows = if (messages.lastOrNull()?.role == MessageRole.ASSISTANT)
        messages.dropLast(1) + user + messages.last() else messages + user
    return copy(messages = rows, unconfirmedSupplementIds = unconfirmedSupplementIds + user.id)
}

/** Reconcile only the original local id. Removed turns cannot be resurrected by a late reply. */
internal fun AcpChatBackend.Transcript.resolveSupplement(
    id: String, delivery: SupplementDelivery?, rollback: Boolean = false,
): AcpChatBackend.Transcript {
    if (id !in unconfirmedSupplementIds) return this
    val index = messages.indexOfLast { it.id == id && it.isSupplement }
    val rows = if (index < 0) messages else messages.toMutableList().apply {
        if (rollback) removeAt(index) else this[index] = this[index].copy(supplementDelivery = delivery)
    }
    return copy(
        messages = rows,
        unconfirmedSupplementIds = if (index < 0 || rollback || delivery == null)
            unconfirmedSupplementIds - id else unconfirmedSupplementIds,
    )
}

/** A stop/rewind cancels every local-only instruction that has not received a native receipt. */
internal fun AcpChatBackend.Transcript.dropPendingSupplements(): AcpChatBackend.Transcript {
    if (unconfirmedSupplementIds.isEmpty()) return this
    return copy(
        messages = messages.filterNot { it.isSupplement && it.id in unconfirmedSupplementIds && it.id !in pendingTeamRows },
        unconfirmedSupplementIds = unconfirmedSupplementIds.intersect(pendingTeamRows.keys),
    )
}
