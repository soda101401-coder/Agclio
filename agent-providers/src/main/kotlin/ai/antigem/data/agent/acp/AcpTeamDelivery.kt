package ai.antigem.data.agent.acp

import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery
import kotlinx.coroutines.launch

/** Only this live connection holds send authority. The transcript retains evidence, never replay authority. */
internal class AcpTeamDelivery(val row: ChatMessage, val ticket: AcpFirstPrompt)

internal fun AcpChatBackend.enqueueTeamDelivery(id: String, text: String): Boolean {
    val executor = executors[id] ?: return false
    val client = executor.client?.takeIf { it.isOpen } ?: return false
    val record = stateOrNull(id)?.transcript ?: return false
    val nativeId = record.conversation.sessionId
    if (text.isBlank() || nativeId.isBlank() || executionUnavailable(id) != null) return false
    val provider = record.provider
    val runtime = record.runtimeId
    val account = record.accountIdentity
    val workspace = record.conversation.workspaceUri
    val directory = record.conversation.workingDirectory
    val revision = executor.connectionRevision
    val auth = executor.authRevision
    val owner = localTeamOwner(id)
    val enrollment = executor.teamEnrollment
    if (owner == null && enrollment == null) return false
    val accountGeneration = AgyAccounts.executionGeneration.takeIf { record.provider.usesManagedAgyAccount }
    val row = ChatMessage(conversationId = id, role = MessageRole.USER, content = text,
        isSupplement = true, supplementDelivery = SupplementDelivery.QUEUED)
    val ticket = AcpFirstPrompt(client, ownsConnection = {
        val state = stateOrNull(id)
        val live = state?.transcript
        state != null && live != null && !live.conversation.readOnly && state.elicitations.isEmpty() &&
            (live.provider.id != "agy" || state.approvals.isEmpty()) &&
            live.pendingTeamRows[row.id] == false && executors[id] === executor &&
            executor.client === client && client.isOpen && executor.connectionRevision == revision &&
            executor.authRevision == auth && localTeamOwner(id) === owner && owner?.active?.invoke() != false &&
            executor.teamEnrollment === enrollment &&
            live.provider == provider && live.runtimeId == runtime &&
            live.accountIdentity == account && live.conversation.sessionId == nativeId &&
            live.conversation.workspaceUri == workspace && live.conversation.workingDirectory == directory &&
            (accountGeneration == null || accountGeneration == AgyAccounts.executionGeneration) &&
            executionUnavailable(id) == null
    }, beginWire = {
        // The next operation writes bytes. A disconnect from here on cannot prove non-delivery.
        change(id, persist = true) {
            it.copy(transcript = it.transcript.copy(pendingTeamRows = it.transcript.pendingTeamRows + (row.id to true)))
        }
        true
    })
    change(id, persist = true) { it.copy(transcript = it.transcript.stageTeamRow(row)) }
    executor.pendingTeamDeliveries.addLast(AcpTeamDelivery(row, ticket))
    if (stateOrNull(id)?.busy == false) drainTeamDeliveries(id, executor)
    return true
}

internal fun AcpChatBackend.retireTeamConnection(id: String, executor: AcpChatBackend.Executor) {
    executor.teamEnrollment?.let { enrollment ->
        if (ai.antigem.data.agent.team.NativeTeamRuntime.get(app).stopRoot(id, enrollment)) executor.teamEnrollment = null
    }
    // Pending setup enrollment is revoked by connectSession's finally when not registered.
    retireTeamDeliveries(id, executor)
}

internal fun AcpChatBackend.retireTeamDeliveries(id: String, executor: AcpChatBackend.Executor) {
    if (executor.pendingTeamDeliveries.isEmpty()) return
    val ids = executor.pendingTeamDeliveries.map { it.row.id }
    executor.pendingTeamDeliveries.clear()
    change(id, persist = true) { state ->
        state.copy(transcript = ids.fold(state.transcript) { record, key -> record.finishTeamRow(key, false) })
    }
}

internal fun AcpChatBackend.drainTeamDeliveries(id: String, executor: AcpChatBackend.Executor) {
    if (executor.pendingTeamDeliveries.isEmpty()) return
    val finishing = executor.turn
    scope.launch {
        finishing?.join()
        while (executor.pendingTeamDeliveries.isNotEmpty() && executors[id] === executor) {
            val state = stateOrNull(id) ?: return@launch
            if (!state.connected || state.busy || state.runSnapshot().phase.isActive ||
                executor.steering?.isActive == true || executor.cancel?.isActive == true) return@launch
            val next = executor.pendingTeamDeliveries.removeFirst()
            fun settle() = change(id, persist = true) {
                it.copy(transcript = it.transcript.finishTeamRow(next.row.id, accepted = false))
            }
            if (next.ticket.ownsConnection() && sendImpl(id, next.row.content, emptyList(), onNotSent = { scope.launch { settle() } },
                    firstPrompt = next.ticket, teamRow = next.row, onDispatched = {
                        change(id, persist = true) {
                            it.copy(transcript = it.transcript.resolveSupplement(next.row.id, SupplementDelivery.WAITING_FOR_AGENT))
                        }
                    })) {
                return@launch
            }
            settle()
        }
    }
}
