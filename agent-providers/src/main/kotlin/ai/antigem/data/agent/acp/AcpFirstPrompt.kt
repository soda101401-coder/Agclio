package ai.antigem.data.agent.acp

import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.protocol.acp.AcpClient

/**
 * A deferred, explicitly submitted first prompt must only use the transport established
 * by the opening operation it waited on. A reconnect is not a substitute.
 */
class AcpFirstPrompt internal constructor(
    internal val client: AcpClient,
    internal val ownsConnection: () -> Boolean,
    internal val beginWire: () -> Boolean,
)

class AcpOpeningSession internal constructor(
    private val awaitPrompt: suspend (() -> Boolean) -> AcpFirstPrompt?,
) {
    suspend fun awaitPrompt(beginWire: () -> Boolean): AcpFirstPrompt? = awaitPrompt.invoke(beginWire)
}

fun AcpChatBackend.openingSessionForFirstSend(id: String): AcpOpeningSession? {
    val opening = stateOrNull(id)?.takeIf { it.connecting && !it.generating } ?: return null
    val executor = executors[id] ?: return null
    val attempt = executor.turn?.takeIf { it.isActive } ?: return null
    if (executor.cancel?.isActive == true || hasLocalTeamOwner(id)) return null
    val original = opening.transcript
    fun runtimeKey() = runtimeForSession(id)?.let { environment ->
        environment.identity to RuntimeEnvironments.independentDistro(environment)?.let {
            LinuxEnvironmentManager.executorPreference(app, it)
        }
    }
    val runtime = runtimeKey() ?: return null
    val directory = selectedDirectory(original.conversation)
    val accountGeneration = AgyAccounts.executionGeneration.takeIf { original.provider.usesManagedAgyAccount }
    fun currentOwner() = stateOrNull(id)?.takeIf { state ->
        val current = state.transcript
        executors[id] === executor && !attempt.isCancelled && executor.cancel?.isActive != true &&
            !hasLocalTeamOwner(id) && current.provider == original.provider &&
            current.runtimeId == original.runtimeId && runtimeKey() == runtime &&
            current.conversation.workspaceUri == original.conversation.workspaceUri &&
            selectedDirectory(current.conversation) == directory &&
            (original.conversation.sessionId.isBlank() || current.conversation.sessionId == original.conversation.sessionId) &&
            (original.accountIdentity == null || current.accountIdentity == original.accountIdentity) &&
            (accountGeneration == null || accountGeneration == AgyAccounts.executionGeneration)
    }
    return AcpOpeningSession { beginWire ->
        attempt.join()
        val ready = currentOwner()?.takeIf { it.connected && !it.busy && !it.connecting && it.error == null }
            ?: return@AcpOpeningSession null
        val client = executor.client?.takeIf { it.isOpen && executor.turn === attempt } ?: return@AcpOpeningSession null
        val nativeId = ready.transcript.conversation.sessionId
        val revision = executor.connectionRevision
        val authRevision = executor.authRevision
        AcpFirstPrompt(
            client = client,
            ownsConnection = {
                currentOwner()?.let { state ->
                    (state.connected || (nativeId.isBlank() && state.generating)) && state.elicitations.isEmpty() &&
                        (state.transcript.provider.id != "agy" || state.approvals.isEmpty()) &&
                        (nativeId.isBlank() || state.transcript.conversation.sessionId == nativeId) &&
                        state.transcript.accountIdentity == ready.transcript.accountIdentity &&
                        executor.authRevision == authRevision && executor.connectionRevision == revision &&
                        executor.client === client && client.isOpen
                } == true
            },
            beginWire = beginWire,
        )
    }
}
