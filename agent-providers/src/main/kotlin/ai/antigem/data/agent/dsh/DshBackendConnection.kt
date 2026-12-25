package ai.antigem.data.agent.dsh

import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import java.io.IOException
import kotlinx.coroutines.CancellationException

// Connection lifecycle, boot cache, and local engine helpers.
// Legacy RPC/Mux transport has been retired; Rust DshNativeChat owns DSH connections.

internal fun DshBackendService.currentCacheOrigin(): String {
    val remote = preferences.remoteBaseUrl.value.trim()
    if (remote.isNotBlank()) return "remote:$remote"
    val runtimeId = runCatching {
        ai.antigem.data.local.RuntimeEnvironments.current(context).id
    }.getOrDefault("default")
    return "local:$runtimeId"
}

internal fun DshBackendService.localSessionKey(session: DshLocalRuntime.RunningSession): String =
    "${session.runtimeId}:${session.port}:${session.launchToken}"

internal fun DshBackendService.canAutoStartLocal(allowOnDemandWake: Boolean = false): Boolean =
    !userDisconnected.get() &&
        if (allowOnDemandWake) DshLocalRuntime.mayConnectOnDemand(context)
        else DshLocalRuntime.mayConnectPassively(context)

internal suspend fun DshBackendService.connectLocalImpl(
    autoInstallIfMissing: Boolean,
    userInitiated: Boolean,
    generation: DshConnectionTransitions.Generation = connectionTransitions.generation,
): Result<Unit> = Result.failure(IOException("Local DSH uses the Rust provider gateway"))

internal suspend fun DshBackendService.connectRemoteImpl(
    baseUrlOrLaunchUrl: String,
    hostHeader: String? = null,
    restoreSaved: Boolean = false,
    generation: DshConnectionTransitions.Generation = connectionTransitions.generation,
): Result<Unit> = connectionTransitions.connect(generation) {
    val native = nativeSettingsOwner
        ?: return@connect Result.failure(IOException("DSH Rust provider gateway unavailable"))
    val route = native.remoteRoute
        ?: return@connect Result.failure(IOException("DSH Rust provider gateway unavailable"))
    fun current() = connectionTransitions.isCurrent(generation)
    try {
        connectionTransitions.transition(generation) { _error.value = null }
            ?: return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
        route.connectExplicit(baseUrlOrLaunchUrl, hostHeader, ::current) { publish ->
            connectionTransitions.transition(generation) {
                publish()
                userDisconnected.set(false)
                true
            } == true
        }
        native.refresh(userInitiated = true, stillRequested = ::current, onFailure = { message ->
            if (current()) _error.value = message
        })
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Do not propagate a server error body or a user-supplied launch token to the UI/logs.
        val error = IOException("远程 DSH 连接失败，请检查地址和凭据")
        connectionTransitions.transition(generation) { _error.value = error.message }
        Result.failure(error)
    }
} ?: Result.failure(DshLocalRuntime.ExplicitlyStopped())

internal suspend fun DshBackendService.startOfficialSignInImpl(autoInstallIfMissing: Boolean = false): Result<Unit> =
    Result.failure(IOException("DSH sign-in uses the Rust provider gateway"))

internal suspend fun DshBackendService.onAppForegroundedImpl() {
    settingsOwner(false)?.refresh()
}

internal suspend fun DshBackendService.installLocalEngineImpl(): Result<String> {
    _error.value = null
    val forceUpdate = DshLocalRuntime.status.value.installed
    return DshLocalRuntime.install(context, forceUpdate = forceUpdate).onFailure { err ->
        _error.value = err.message ?: "安装 DSH 失败"
    }
}

internal suspend fun DshBackendService.restartLocalEngineImpl(): Result<Unit> {
    disconnect(stopLocalEngine = true)
    return connectLocal(userInitiated = true)
}

internal suspend fun DshBackendService.probeLocalEngineImpl(): DshLocalRuntime.Status = DshLocalRuntime.probe(context)

internal fun DshBackendService.clearRemoteEndpointImpl() {
    preferences.setRemoteEndpoint("", "")
}

internal suspend fun DshBackendService.disconnectImpl(stopLocalEngine: Boolean = false) {
    DshChatBackend.activeInstance?.takeIf { it.service === this }?.localTeam?.onDisconnect()
    if (stopLocalEngine) userDisconnected.set(true)
    followJob?.cancel()
    followJob = null
    hostEventsJob?.cancel()
    hostEventsJob = null
    mcpWatchJob?.cancel()
    mcpWatchJob = null
    sessionStatusWatchJob?.cancel()
    sessionStatusWatchJob = null
    sessionReadStates.clear()
    _schedules.value = emptyList()
    _accountAlert.value = null
    _accountNotifications.value = emptyList()
    _trajectory.value = DshTrajectorySnapshot()
    _mcpServers.value = emptyList()
    _runtimeSkills.value = emptyList()
    _pluginInstallRequestId.value = null
    _slashCommands.value = emptyList()
    accountManager.detach()
    connectedLocalSessionKey = null
    runtimeFailures.clear()
    localCompactingSessionId = null
    _connected.value = false
    _isStreaming.value = false
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    _trajectory.value = DshTrajectorySnapshot()
    _pendingInteractions.value = DshPendingInteractions()
    _queuedMessages.value = emptyList()
    _permissionPresets.value = emptyList()
    if (stopLocalEngine || stagedPermissionPreset?.origin != currentCacheOrigin()) stagedPermissionPreset = null
    _activePermissionPreset.value = if (_currentConversation.value == null)
        stagedPermissionPreset?.id ?: preferences.defaultPermissionPreset.value else ""
    _agentPresets.value = emptyList()
    if (stopLocalEngine || stagedAgentPreset?.origin != currentCacheOrigin()) stagedAgentPreset = null
    _activeAgentPreset.value = stagedAgentPreset?.id.orEmpty()
    _sessionControls.value = null
    _actionCards.value = emptyList()
    _goalState.value = null
    _agentTeamState.value = null
    _backgroundJobs.value = emptyList()
    jobsWatchJob?.cancel()
    jobsWatchJob = null
    if (stopLocalEngine) {
        DshLocalRuntime.stopExplicitly(context)
    }
}

internal fun DshBackendService.applySessionBadges(list: List<Conversation>): List<Conversation> {
    val pendingBySession = _pendingInteractions.value.sessions
    val currentId = _currentConversation.value?.id
    return list.map { conv ->
        val readState = sessionReadStates[conv.id]
        val unread = readState?.isUnread == true && conv.id != currentId
        val awaiting = pendingBySession[conv.id]?.approvals?.isNotEmpty() == true
        if (conv.hasUnread == unread && conv.awaitingApproval == awaiting) conv
        else conv.copy(hasUnread = unread, awaitingApproval = awaiting)
    }
}

internal fun DshBackendService.refreshConversationBadges() {
    val current = _conversations.value
    if (current.isEmpty()) return
    val updated = applySessionBadges(current)
    if (updated != current) {
        _conversations.value = updated
    }
}

internal fun DshBackendService.isRecoverableLocalTransportFailure(e: Exception): Boolean {
    val msg = e.message.orEmpty()
    if (dshSessionSaveFailed(msg)) return false
    if (e is IOException) return true
    return msg.contains("Failed to connect", ignoreCase = true) ||
        msg.contains("Connection refused", ignoreCase = true) ||
        msg.contains("connection reset", ignoreCase = true) ||
        msg.contains("Broken pipe", ignoreCase = true) ||
        msg.contains("closed", ignoreCase = true) ||
        msg.contains("not connected", ignoreCase = true)
}
