package ai.antigem.data.agent.acp

import androidx.annotation.MainThread

/** Snapshot for the app's scheduler. It never starts a CLI or resolves credentials. */
class AcpRuntimeIdleCandidate internal constructor(
    val conversationId: String,
    val providerId: String,
    val runtimeId: String,
    val instance: Any,
    val connectionRevision: Long,
    val isIdle: Boolean,
    internal val owner: AcpRestorableSession,
)

internal data class AcpRestorableSession(
    val nativeId: String,
    val directory: String?,
    val workspace: String?,
    val account: String?,
)

/**
 * Only app-owned per-session stdio clients are eligible here. Shared AGY connections
 * are not a per-session process and are not stopped by this adapter.
 */
@MainThread
fun AcpChatBackend.runtimeIdleCandidates(): List<AcpRuntimeIdleCandidate> =
    executors.keys.mapNotNull { runtimeIdleCandidate(it) }

@MainThread
fun AcpChatBackend.reclaimRuntimeIdle(candidate: AcpRuntimeIdleCandidate): Boolean {
    val current = runtimeIdleCandidate(candidate.conversationId) ?: return false
    if (!candidate.canReclaim(current)) return false
    disconnect(current.conversationId)
    return true
}

internal fun AcpRuntimeIdleCandidate.canReclaim(current: AcpRuntimeIdleCandidate): Boolean =
    isIdle && current.isIdle && conversationId == current.conversationId &&
        instance === current.instance && connectionRevision == current.connectionRevision &&
        runtimeId == current.runtimeId && providerId == current.providerId && owner == current.owner

private fun AcpChatBackend.runtimeIdleCandidate(id: String): AcpRuntimeIdleCandidate? {
    val executor = executors[id] ?: return null
    val client = executor.client?.takeIf { it.isOpen } ?: return null
    val state = stateOrNull(id) ?: return null
    val runtimeId = executor.runtime?.id ?: return null
    if (state.transcript.runtimeId != runtimeId || runtimeForSession(id)?.id != runtimeId ||
        localTeamOwner(id) != null || executor.sharedAgy != null ||
        state.transcript.provider.usesManagedAgyAccount
    ) return null
    val record = state.transcript
    val nativeId = record.conversation.sessionId
    if (!client.canRestoreSession || nativeId.isBlank()) return null
    val owner = AcpRestorableSession(nativeId, record.nativeSessionDirectory,
        record.conversation.workspaceUri, record.accountIdentity)
    val idle = isSessionIdle(state) && state.connected && !executor.restoring &&
        executor.turn?.isActive != true && executor.cancel?.isActive != true &&
        executor.steering?.isActive != true && executor.backgroundPrompt == null &&
        executor.pendingSessionUpdates == null && executor.pendingLiveSessionUpdates == null &&
        !client.hasInFlightRequests
    return AcpRuntimeIdleCandidate(id, state.transcript.provider.id, runtimeId, client,
        executor.connectionRevision, idle, owner)
}


/** A missing ID is allowed only when the protocol response acknowledges the original restore target. */
internal fun resolveAcpSessionIdentity(returned: String?, restoring: String?): String {
    val id = returned ?: restoring
    require(!id.isNullOrBlank()) { "ACP Agent 未返回会话标识" }
    check(restoring == null || id == restoring) { "ACP 恢复返回了不同的原生会话标识，不会自动替换会话。" }
    return id
}


private fun AcpChatBackend.stopKey(providerId: String, runtimeId: String): String {
    val profile = ai.antigem.data.local.AgentPersistentStorage.activeProfile(app)
    val input = listOf("acp", profile, runtimeId, providerId).joinToString("\u0000")
    return java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }
}

internal fun AcpChatBackend.providerStopped(providerId: String, runtimeId: String): Boolean =
    stopKey(providerId, runtimeId) in ai.antigem.data.preferences.AppRuntimeStrategyPreferences.explicitlyStopped(app)

internal fun AcpChatBackend.setProviderStopped(providerId: String, runtimeId: String, stopped: Boolean) {
    ai.antigem.data.preferences.AppRuntimeStrategyPreferences.setStopped(app, stopKey(providerId, runtimeId), stopped)
}

internal fun AcpChatBackend.allowExplicitProviderUse(id: String) {
    val provider = stateOrNull(id)?.transcript?.provider ?: return
    val runtime = runtimeForSession(id) ?: return
    setProviderStopped(provider.id, runtime.id, false)
}
