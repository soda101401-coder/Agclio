package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery

internal fun AcpChatBackend.Transcript.stageTeamRow(row: ChatMessage) =
    stageSupplement(row).copy(pendingTeamRows = pendingTeamRows + (row.id to false))

internal fun AcpChatBackend.Transcript.finishTeamRow(id: String, accepted: Boolean): AcpChatBackend.Transcript {
    val attempted = pendingTeamRows[id] ?: return this
    if (accepted && !attempted) return this
    val status = if (accepted) null else if (attempted) SupplementDelivery.UNCONFIRMED else SupplementDelivery.NOT_SENT
    return resolveSupplement(id, status).let { if (accepted) it.copy(pendingTeamRows = it.pendingTeamRows - id) else it }
}

// A native replay need not contain App-local results. Never adopt another row by text alone.
internal fun AcpChatBackend.Transcript.retainTeamRows(replayed: List<ChatMessage>): List<ChatMessage> {
    if (pendingTeamRows.isEmpty()) return replayed
    val local = messages.filter { it.id in pendingTeamRows }.associateBy { it.id }
    val existing = replayed.mapTo(mutableSetOf()) { it.id }
    val rows = replayed.map { local[it.id] ?: it }
    val missing = local.values.filterNot { it.id in existing }
    return if (rows.lastOrNull()?.let { it.role == MessageRole.ASSISTANT && it.isStreaming } == true)
        rows.dropLast(1) + missing + rows.last() else rows + missing
}
