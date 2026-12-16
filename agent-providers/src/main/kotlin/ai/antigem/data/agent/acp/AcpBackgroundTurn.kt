package ai.antigem.data.agent.acp

import ai.antigem.data.agent.LiveBackgroundTurn
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.acp.AcpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** Only local delivery evidence. ACP v1 does not acknowledge prompt acceptance separately. */
internal class AcpBackgroundPrompt(
    val job: Job,
    val client: AcpClient,
    val revision: Long,
    val runtime: RuntimeEnvironment,
    val profile: String,
    val provider: AcpProvider,
    val accountIdentity: String,
    val sessionId: String,
    val workspace: String,
    val directory: String,
    val permissionMode: String?,
    val model: String,
    val message: String,
) {
    @Volatile var terminal: BackgroundTurnPhase? = null
}

internal fun acpBackgroundTerminal(stopReason: String?): BackgroundTurnPhase? = when (stopReason) {
    "end_turn" -> BackgroundTurnPhase.COMPLETED
    "cancelled", "max_tokens", "max_turn_requests", "refusal" -> BackgroundTurnPhase.INTERRUPTED
    else -> null
}

internal fun AcpChatBackend.prepareBackgroundPrompt(
    id: String, executor: AcpChatBackend.Executor, client: AcpClient, message: String,
): AcpBackgroundPrompt? {
    val record = stateOrNull(id)?.transcript ?: return null
    val account = record.accountIdentity?.takeIf { it.isNotBlank() } ?: return null
    val directory = record.nativeSessionDirectory?.takeIf { it.isNotBlank() } ?: return null
    val job = executor.turn?.takeIf { it.isActive } ?: return null
    val runtime = executor.runtime ?: return null
    val model = controls(id)?.modelId?.takeIf { it.isNotBlank() } ?: return null
    if (AuthPreferences.isRemoteEndpoint() || record.conversation.readOnly || record.conversation.isCloud ||
        runtime.identity.type != RuntimeEnvironmentType.INDEPENDENT_LINUX ||
        record.runtimeId != runtime.id || record.conversation.sessionId.isBlank()
    ) return null
    return AcpBackgroundPrompt(job, client, executor.connectionRevision, runtime,
        AgentPersistentStorage.activeProfile(app), record.provider, account,
        record.conversation.sessionId, record.conversation.workspaceUri, directory, record.selectedMode, model, message)
}

suspend fun AcpChatBackend.captureBackgroundTurn(conversation: Conversation, modelId: String): LiveBackgroundTurn? =
    withContext(Dispatchers.Main.immediate) {
        val id = conversation.id
        val executor = executors[id] ?: return@withContext null
        val receipt = executor.backgroundPrompt ?: return@withContext null
        val original = receipt
        fun matches(): Boolean {
            val state = stateOrNull(id) ?: return false
            val current = state.transcript
            return !AuthPreferences.isRemoteEndpoint() && !current.conversation.readOnly &&
                !current.conversation.isCloud && state.connected && state.generating &&
                executors[id] === executor && executor.backgroundPrompt === receipt &&
                executor.turn === receipt.job && receipt.job.isActive && executor.client === receipt.client &&
                receipt.client.isOpen && executor.connectionRevision == receipt.revision &&
                executor.runtime === receipt.runtime && RuntimeEnvironments.current(app).id == receipt.runtime.id &&
                AgentPersistentStorage.activeProfile(app) == receipt.profile &&
                current.provider == original.provider &&
                (AcpPreferences.get(app).registered(current.provider.id)?.let { it == current.provider }
                    ?: (!current.provider.id.startsWith("provider:") && current.provider.id != "custom")) &&
                current.accountIdentity == original.accountIdentity && current.selectedMode == original.permissionMode &&
                current.nativeSessionDirectory == original.directory &&
                current.conversation.workspaceUri == original.workspace &&
                current.conversation.sessionId == original.sessionId &&
                controls(id)?.modelId == receipt.model
        }
        if (conversation.sessionId != original.sessionId ||
            conversation.workspaceUri != original.workspace ||
            modelId != receipt.model || !matches()
        ) return@withContext null
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(listOf(
            id, original.sessionId, receipt.message, receipt.revision, receipt.runtime.id,
            receipt.profile, original.provider.id, original.provider.version, original.accountIdentity,
            original.directory, original.permissionMode, receipt.model,
        ).joinToString("\u0000").toByteArray()).joinToString("") { "%02x".format(it) }
        LiveBackgroundTurn(fingerprint,
            isActive = { withContext(Dispatchers.Main.immediate) { matches() } },
            requestStop = {
                withContext(Dispatchers.Main.immediate) {
                    if (!matches() || executor.cancel?.isActive == true) false
                    else {
                        cancelImpl(id, stillOwned = ::matches)
                        true
                    }
                }
            },
            changes = sessions,
            terminalEvidence = {
                withContext(Dispatchers.Main.immediate) {
                    val latest = stateOrNull(id)?.transcript
                    receipt.terminal?.takeIf {
                        executors[id] === executor && executor.client === receipt.client &&
                            executor.connectionRevision == receipt.revision &&
                            latest?.conversation?.sessionId == receipt.sessionId && latest.accountIdentity == receipt.accountIdentity &&
                            latest.provider == receipt.provider && latest.conversation.workspaceUri == receipt.workspace &&
                            AgentPersistentStorage.activeProfile(app) == receipt.profile &&
                            !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode
                    }
                }
            },
        )
    }
