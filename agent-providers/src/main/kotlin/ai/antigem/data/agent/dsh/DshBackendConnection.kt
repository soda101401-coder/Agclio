package ai.antigem.data.agent.dsh

import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.remote.ProtocolAdapterBridgeClient
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshSessionReadFrame
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshHostEvent
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.data.agent.dsh.DshBackendService.Companion.AUTO_RESTART_WINDOW_MS
import ai.antigem.data.agent.dsh.DshBackendService.Companion.AUTO_RESTART_DELAYS_MS
import ai.antigem.data.agent.dsh.DshBackendService.Companion.REFRESH_TRIGGER_EVENTS
import ai.antigem.data.agent.dsh.DshBackendService.Companion.EXTENSION_REFRESH_EVENTS

// Connection lifecycle, local runtime auto-restart, boot cache, RPC transport, and host/session/MCP watchers.

internal fun DshBackendService.currentCacheOrigin(): String {
    val remote = preferences.remoteBaseUrl.value.trim()
    if (remote.isNotBlank()) return "remote:$remote"
    val runtimeId = runCatching {
        ai.antigem.data.local.RuntimeEnvironments.current(context).id
    }.getOrDefault("default")
    return "local:$runtimeId"
}

internal fun DshBackendService.restoreBootCache() {
    val origin = currentCacheOrigin()
    if (_modelCatalog.value.providers.isEmpty()) {
        bootCache.loadModelCatalog(origin)?.let { applyModelCatalog(it, persist = false) }
    }
    if (_permissionPresets.value.isEmpty()) {
        bootCache.loadPermissionPresets(origin)?.let { cached ->
            _permissionPresets.value = cached.presets
            if (!cached.defaultId.isNullOrBlank()) catalogDefaultPermissionPreset.value = cached.defaultId
            val current = _activePermissionPreset.value
            if (_currentConversation.value == null && stagedPermissionPreset == null && (current.isBlank() || cached.presets.none { it.id == current })) {
                val resolved = resolvePreferredPermissionPreset(cached.presets)
                if (resolved.isNotBlank()) _activePermissionPreset.value = resolved
            }
        }
    }
    if (_agentPresets.value.isEmpty()) {
        val cachedAgents = bootCache.loadAgentPresets(origin)
        if (cachedAgents.isNotEmpty()) {
            _agentPresets.value = cachedAgents
            if (_activeAgentPreset.value.isBlank()) {
                cachedAgents.firstOrNull { it.isDefault }?.let { _activeAgentPreset.value = it.id }
            }
        }
    }
    if (_conversations.value.isEmpty()) {
        val cachedSessions = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(context)
            .filterMainBranch(bootCache.loadConversations(origin))
        if (cachedSessions.isNotEmpty()) {
            _conversations.value = cachedSessions
        }
    }
}

internal fun DshBackendService.localSessionKey(session: DshLocalRuntime.RunningSession): String =
    "${session.runtimeId}:${session.port}:${session.launchToken}"

private class ReadyDshRpc(val client: DshRpcClient, val runtimeId: String?)

private fun DshBackendService.currentLocalRpc(): ReadyDshRpc? {
    val client = rpc ?: return null
    if (!_connected.value) return null
    val active = DshLocalRuntime.selectedSession(context) ?: return null
    if (localSessionKey(active) != connectedLocalSessionKey || rpc !== client) return null
    return ReadyDshRpc(client, active.runtimeId)
}

internal fun DshBackendService.fileLinkRuntimeId(client: DshRpcClient): String? =
    if (DshLocalRuntime.usesRemoteEndpoint(context)) null
    else currentLocalRpc()?.takeIf { it.client === client }?.runtimeId

internal fun DshBackendService.canAutoStartLocal(allowOnDemandWake: Boolean = false): Boolean =
    !userDisconnected.get() &&
        if (allowOnDemandWake) DshLocalRuntime.mayConnectOnDemand(context)
        else DshLocalRuntime.mayConnectPassively(context)

internal fun DshBackendService.cancelAutoRestart() {
    synchronized(autoRestartLock) {
        autoRestartJob?.cancel()
        autoRestartJob = null
    }
}

internal fun DshBackendService.nextAutoRestartDelayMs(): Long? = synchronized(autoRestartLock) {
    val now = SystemClock.elapsedRealtime()
    while (autoRestartTimestamps.isNotEmpty() && now - autoRestartTimestamps.first() >= AUTO_RESTART_WINDOW_MS) {
        autoRestartTimestamps.removeFirst()
    }
    val attempt = autoRestartTimestamps.size
    val delayMs = AUTO_RESTART_DELAYS_MS.getOrNull(attempt) ?: return@synchronized null
    autoRestartTimestamps.addLast(now)
    delayMs
}

internal fun DshBackendService.scheduleLocalAutoRestart() {
    val delayMs = synchronized(autoRestartLock) {
        if (autoRestartJob?.isActive == true) return
        nextAutoRestartDelayMs()
    } ?: run {
        Log.w(TAG, "DSH auto-restart budget exhausted within 10m window; waiting for manual or foreground recovery")
        return
    }
    Log.i(TAG, "Local DSH exited unexpectedly; scheduling auto-restart in ${delayMs / 1000}s")
    synchronized(autoRestartLock) {
        autoRestartJob = scope.launch {
            delay(delayMs)
            if (!canAutoStartLocal() || DshLocalRuntime.usesRemoteEndpoint(context)) return@launch
            if (currentLocalRpc() != null) return@launch
            connectLocal(userInitiated = false)
        }
    }
}

private suspend fun DshBackendService.connectionFailure(
    generation: DshConnectionTransitions.Generation,
    cause: Exception,
    message: String?,
): Result<Unit> = connectionTransitions.transition(generation) {
    _error.value = message
    Result.failure<Unit>(cause)
} ?: Result.failure(DshLocalRuntime.ExplicitlyStopped())

/**
 * Connects to the on-device `dsh web` engine (starting it if needed, and optionally
 * installing `@deepseek-ai/dsh` if missing), performs launch-token -> Cookie login,
 * establishes `/api/remote.mux`, attaches [accountManager], and loads sessions + models.
 */
internal suspend fun DshBackendService.connectLocalImpl(
    autoInstallIfMissing: Boolean,
    userInitiated: Boolean,
    generation: DshConnectionTransitions.Generation = connectionTransitions.generation,
): Result<Unit> = connectionTransitions.connect(generation) {
    // A failed remote connection (including OAuth) must never start a local engine.
    if (DshLocalRuntime.usesRemoteEndpoint(context)) {
        return@connect Result.failure(IOException("DSH is configured for a remote server"))
    }
    if (!userInitiated && !canAutoStartLocal()) return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
    if (userInitiated) {
        connectionTransitions.transition(generation) { userDisconnected.set(false) }
            ?: return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
    }
    if (currentLocalRpc() != null) {
        return@connect Result.success(Unit)
    }
    return@connect try {
        connectionTransitions.transition(generation) { _error.value = null }
            ?: return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
        val session = DshLocalRuntime.ensureStarted(
            context, autoInstallIfMissing = autoInstallIfMissing, userInitiated = userInitiated,
            stillRequested = { connectionTransitions.isCurrent(generation) },
        )
        establishConnection(
            baseUrl = session.baseUrl,
            hostHeader = session.authority,
            launchToken = session.launchToken,
            callbackOrigin = session.callbackOrigin,
            generation = generation,
            localKey = localSessionKey(session),
        )
        Result.success(Unit)
    } catch (stopped: DshLocalRuntime.ExplicitlyStopped) {
        Result.failure(stopped)
    } catch (timeout: TimeoutCancellationException) {
        val err = IOException("连接本地 DSH 引擎超时（等待服务就绪超时）", timeout)
        connectionFailure(generation, err, err.message)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        connectionFailure(generation, e, e.message ?: "连接本地 DSH 引擎失败")
    }
} ?: Result.failure(DshLocalRuntime.ExplicitlyStopped())

/**
 * Connects to a remote `dsh web` endpoint (e.g. via SSH port forwarding) using a
 * launch URL (`http://127.0.0.1:3080/?token=...`) or saved authority cookie.
 */
internal suspend fun DshBackendService.connectRemoteImpl(
    baseUrlOrLaunchUrl: String,
    hostHeader: String? = null,
    restoreSaved: Boolean = false,
    generation: DshConnectionTransitions.Generation = connectionTransitions.generation,
): Result<Unit> = connectionTransitions.connect(generation) {
    // A queued resume must not restore a server the user just replaced or cleared.
    if (restoreSaved && (baseUrlOrLaunchUrl.isBlank() ||
            baseUrlOrLaunchUrl != preferences.remoteBaseUrl.value ||
            hostHeader != preferences.remoteHostHeader.value ||
            mux != null || _connected.value)
    ) return@connect Result.success(Unit)
    return@connect try {
        connectionTransitions.transition(generation) { _error.value = null }
            ?: return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
        val parsedLaunch = DshProtocol.parseLaunchUrl(baseUrlOrLaunchUrl)
        val rustLaunch = if (parsedLaunch != null && ProtocolAdapterBridgeClient.isAvailable()) {
            // URL normalization can change the authority used for DSH's saved cookie.
            ProtocolAdapterBridgeClient.dshParseLaunchUrl(baseUrlOrLaunchUrl).getOrNull()?.takeIf {
                it.baseUrl == parsedLaunch.baseUrl && it.authority == parsedLaunch.authority &&
                    it.token == parsedLaunch.token
            }
        } else null
        val baseUrl = rustLaunch?.baseUrl ?: parsedLaunch?.baseUrl ?: baseUrlOrLaunchUrl.trim().trimEnd('/')
        val token = rustLaunch?.token ?: parsedLaunch?.token
        val effectiveHost = hostHeader?.takeIf { it.isNotBlank() }
            ?: rustLaunch?.authority
            ?: parsedLaunch?.authority
            ?: DshConnection.extractAuthority(baseUrl)
        if (!restoreSaved) {
            connectionTransitions.transition(generation) {
                userDisconnected.set(false)
                preferences.setRemoteEndpoint(baseUrl, effectiveHost)
            } ?: return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
        }
        val localCallback = DshProtocol.loopbackCallbackOrigin(baseUrl)
        val callbackOrigin = if (localCallback != null && ProtocolAdapterBridgeClient.isAvailable()) {
            ProtocolAdapterBridgeClient.dshLoopbackCallbackOrigin(baseUrl).getOrNull()
                ?.takeIf { it == localCallback } ?: localCallback
        } else localCallback
        establishConnection(
            baseUrl = baseUrl,
            hostHeader = effectiveHost,
            launchToken = token,
            callbackOrigin = callbackOrigin,
            generation = generation,
        )
        Result.success(Unit)
    } catch (timeout: TimeoutCancellationException) {
        val err = IOException("连接远程 DSH 引擎超时（等待服务就绪超时）", timeout)
        connectionFailure(generation, err, err.message)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        connectionFailure(generation, e, e.message ?: "连接远程 DSH 失败")
    }
} ?: Result.failure(DshLocalRuntime.ExplicitlyStopped())

/**
 * One-step entry point for official DeepSeek login (WeChat / Phone / Password):
 * ensures the local engine is running and connected, then starts PKCE OAuth sign-in
 * and opens the browser automatically.
 */
internal suspend fun DshBackendService.startOfficialSignInImpl(autoInstallIfMissing: Boolean = false): Result<Unit> {
    val conn = connectLocal(autoInstallIfMissing = autoInstallIfMissing, userInitiated = true)
    if (conn.isFailure) return Result.failure(conn.exceptionOrNull() ?: IOException("本地引擎启动失败"))
    return accountManager.startSignIn(autoOpenBrowser = false).map { Unit }
}

/**
 * Called when the app resumes from the browser or opens the DSH account page:
 * wakes up the mux WebSocket immediately, auto-connects if the local daemon is already
 * running, and pulls fresh `account/getState` + model catalog in parallel.
 */
internal suspend fun DshBackendService.onAppForegroundedImpl() {
    val remoteMode = DshLocalRuntime.usesRemoteEndpoint(context)
    if (remoteMode) {
        if (mux == null) {
            if (!userDisconnected.get() && _error.value == null && DshLocalRuntime.isAgentEnabled(context)) {
                connectRemoteImpl(preferences.remoteBaseUrl.value, preferences.remoteHostHeader.value, restoreSaved = true)
            }
            return
        }
        mux?.reconnectNow()
        if (_connected.value && rpc != null) {
            coroutineScope {
                launch { accountManager.refreshState(forceProfileRefresh = true) }
                launch { refreshCatalogAndSessions() }
                launch { refreshSchedules() }
                launch { refreshAccountNotifications() }
            }
        }
        return
    }
    if (!canAutoStartLocal()) return
    if (currentLocalRpc() != null) {
        mux?.reconnectNow()
        coroutineScope {
            launch { accountManager.refreshState(forceProfileRefresh = true) }
            launch { refreshCatalogAndSessions() }
            launch { refreshSchedules() }
            launch { refreshAccountNotifications() }
        }
        return
    }
    if (_connected.value || rpc != null || mux != null) {
        disconnect(stopLocalEngine = false)
    }
    val status = probeLocalEngine()
    if (status.isRunning || (status.installed && DshLocalRuntime.isAgentEnabled(context))) {
        connectLocal(userInitiated = false)
    }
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
    val liveRpc = rpc
    DshChatBackend.activeInstance?.takeIf { it.service === this }?.localTeam?.onDisconnect(liveRpc)
    if (stopLocalEngine) {
        userDisconnected.set(true)
        cancelAutoRestart()
    }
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
    mux?.close()
    mux = null
    runtimeFailures.clear()
    rpc = null
    activeTranscript = null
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

internal fun DshBackendService.startWatchingSessionStatus(rpcClient: DshRpcClient) {
    sessionStatusWatchJob?.cancel()
    sessionStatusWatchJob = scope.launch {
        runCatching {
            rpcClient.followSessionStatus().collect { frame ->
                when (frame) {
                    is DshSessionReadFrame.Baseline -> {
                        sessionReadStates.clear()
                        frame.items.forEach { sessionReadStates[it.sessionId] = it }
                        refreshConversationBadges()
                    }
                    is DshSessionReadFrame.Changed -> {
                        val st = frame.state
                        sessionReadStates[st.sessionId] = st
                        if (st.sessionId == _currentConversation.value?.id && st.isUnread && !st.manualUnread) {
                            sessionReadStates[st.sessionId] = st.copy(readTurn = st.completedTurn)
                            launch {
                                runCatching { rpcClient.markSessionRead(st.sessionId, st.completedTurn) }
                            }
                        }
                        refreshConversationBadges()
                    }
                }
            }
        }.onFailure { e ->
            if (e !is CancellationException) {
                Log.w(TAG, "sessionStatus/follow unavailable: ${e.message}")
            }
        }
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

internal fun DshBackendService.startWatchingMcpServers(rpcClient: DshRpcClient) {
    mcpWatchJob?.cancel()
    mcpWatchJob = scope.launch {
        runCatching {
            rpcClient.watchMcpServers().collect { servers ->
                _mcpServers.value = servers
            }
        }.onFailure { e ->
            if (e !is CancellationException) {
                Log.w(TAG, "mcpManager/watch unavailable: ${e.message}")
            }
        }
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

private suspend fun DshBackendService.ensureRpcBinding(allowOnDemandWake: Boolean = false): ReadyDshRpc? {
    if (DshLocalRuntime.usesRemoteEndpoint(context)) return rpc?.let { ReadyDshRpc(it, null) }
    if (!canAutoStartLocal(allowOnDemandWake = allowOnDemandWake)) return null
    currentLocalRpc()?.let { return it }
    if (!DshLocalRuntime.isAgentEnabled(context)) return null
    val installed = DshLocalRuntime.status.value.installed || probeLocalEngine().installed
    if (!installed || connectLocal(userInitiated = false).isFailure) return null
    return currentLocalRpc()
}

suspend fun DshBackendService.ensureLocalRpcReady(allowOnDemandWake: Boolean = false): DshRpcClient? =
    ensureRpcBinding(allowOnDemandWake = allowOnDemandWake)?.client

internal suspend fun <T> DshBackendService.withRpc(replaySafe: Boolean = true, block: suspend (DshRpcClient) -> T): Result<T> {
    val binding = ensureRpcBinding() ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    val client = binding.client
    val origin = binding.runtimeId
    return try {
        Result.success(block(client))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (replaySafe && origin != null && !DshLocalRuntime.usesRemoteEndpoint(context) &&
            canAutoStartLocal() && rpc === client &&
            isRecoverableLocalTransportFailure(e) &&
            ai.antigem.data.local.RuntimeEnvironments.current(context).id == origin
        ) {
            val alive = DshLocalRuntime.selectedSession(context) != null && DshLocalRuntime.probe(context).isRunning
            if (!alive && rpc === client) {
                Log.w(TAG, "Local DSH died during RPC (${e.message}); restarting and retrying once")
                disconnect(stopLocalEngine = false)
                val recovered = connectLocal(userInitiated = false)
                val retry = currentLocalRpc()
                if (recovered.isSuccess && retry != null && retry.runtimeId == origin) {
                    return try {
                        Result.success(block(retry.client))
                    } catch (retryCancelled: CancellationException) {
                        throw retryCancelled
                    } catch (retryErr: Exception) {
                        Result.failure(retryErr)
                    }
                }
            }
        }
        Result.failure(e)
    }
}

internal suspend fun DshBackendService.establishConnection(
    baseUrl: String,
    hostHeader: String,
    launchToken: String?,
    callbackOrigin: String?,
    generation: DshConnectionTransitions.Generation,
    localKey: String? = null,
) {
    connectionTransitions.transition(generation) { disconnect(stopLocalEngine = false) }
        ?: throw DshLocalRuntime.ExplicitlyStopped()

    val savedCookie = preferences.loadCookie(hostHeader)
    val conn = DshConnection(baseUrl = baseUrl, hostHeader = hostHeader, initialCookie = savedCookie)

    val needLogin = savedCookie == null || conn.checkHealth() != DshConnection.Health.OK
    if (needLogin) {
        if (launchToken.isNullOrBlank()) {
            throw IOException("缺少 DSH launch token 且本地无有效 Cookie，请重新启动或提供带 token 的地址")
        }
        val freshCookie = conn.loginWithLaunchToken(launchToken)
        connectionTransitions.transition(generation) { preferences.saveCookie(freshCookie) }
            ?: throw DshLocalRuntime.ExplicitlyStopped()
    }

    val muxClient = DshMuxClient(conn, scope)
    val cleanup = muxClient::abortInitialHandshake
    var published = false
    try {
        if (!connectionTransitions.track(generation, cleanup)) throw DshLocalRuntime.ExplicitlyStopped()
        muxClient.awaitInitialReady()
        connectionTransitions.transition(generation) {
            connectionTransitions.forget(cleanup)
            publishConnection(conn, muxClient, callbackOrigin, localKey)
            published = true
        } ?: throw DshLocalRuntime.ExplicitlyStopped()
    } finally {
        connectionTransitions.forget(cleanup)
        if (!published) cleanup()
    }
}

private fun DshBackendService.publishConnection(
    conn: DshConnection,
    muxClient: DshMuxClient,
    callbackOrigin: String?,
    localKey: String?,
) {
    val rpcClient = DshRpcClient(conn, muxClient)

    mux = muxClient
    rpc = rpcClient
    connectedLocalSessionKey = localKey
    _connected.value = true

    accountManager.attach(rpcClient, callbackOrigin)
    observeHostEvents(muxClient)
    _currentConversation.value?.id?.takeIf { it.isNotBlank() }?.let { activeSessionId ->
        startFollowingSession(activeSessionId)
    }
    // Stage hydration into critical chat state first (sessions, models, presets) and defer
    // secondary streams/metadata (MCP watch, session badges, slash commands, schedules,
    // notifications, memory MCP auto-attach) until after the critical path completes so the
    // single-threaded Node.js host is not saturated by 12+ concurrent startup requests.
    scope.launch {
        refreshCatalogAndSessions(coalesce = true)
        if (rpc !== rpcClient) return@launch
        startWatchingMcpServers(rpcClient)
        startWatchingSessionStatus(rpcClient)
        launch { refreshSlashCommandsAndSkills() }
        launch { refreshSchedules() }
        launch { refreshAccountNotifications() }
        if (localKey != null) {
            launch { runCatching { ensureMemoryMcpAttached(force = false) } }
            launch { runCatching { ensureWebPreviewMcpAttached() } }
        }
    }
}

internal fun DshBackendService.observeHostEvents(muxClient: DshMuxClient) {
    hostEventsJob?.cancel()
    hostEventsJob = scope.launch {
        launch {
            muxClient.pendingWaterfalls.collect { map ->
                val approvals = ArrayList<DshApprovalRequest>()
                val questions = ArrayList<DshUserQuestionRequest>()
                for ((eventId, wf) in map) {
                    val payload = wf.payload as? JsonObject ?: continue
                    when (wf.name) {
                        "approval/request" -> approvals += DshProtocol.decodeApprovalRequest(
                            eventId = eventId,
                            agentId = wf.agentId,
                            payload = payload
                        )
                        "user-questions/request" -> questions += DshProtocol.decodeUserQuestionRequest(
                            eventId = eventId,
                            agentId = wf.agentId,
                            payload = payload
                        )
                    }
                }
                if (mux !== muxClient) return@collect
                _pendingInteractions.value = DshPendingInteractions(approvals, questions)
                refreshConversationBadges()
            }
        }
        muxClient.hostEvents.collect { ev ->
            if (ev is DshHostEvent.Emit) {
                if (ev.name in REFRESH_TRIGGER_EVENTS) {
                    launch { refreshCatalogAndSessions(coalesce = true) }
                }
                if (ev.name in EXTENSION_REFRESH_EVENTS) {
                    launch {
                        refreshSlashCommandsAndSkills()
                        refreshPresets()
                    }
                }
                if (ev.name == "schedule/changed") {
                    launch { refreshSchedules() }
                }
                if (ev.name == "deepseek-account/session-expired") {
                    _accountAlert.value = DshAccountAlert(
                        kind = DshAccountAlert.Kind.SESSION_EXPIRED,
                        message = "DeepSeek 官方账号登录已过期，请重新登录后继续对话。"
                    )
                    launch { accountManager.refreshState(forceProfileRefresh = true) }
                }
                if (ev.name == "deepseek-account/model-sign-in-required") {
                    _accountAlert.value = DshAccountAlert(
                        kind = DshAccountAlert.Kind.SIGN_IN_REQUIRED,
                        message = "当前选择的官方模型需要先登录 DeepSeek 账号。"
                    )
                }
                if (ev.name == "api-session/error") {
                    val args = ev.payload as? JsonArray
                    val errSid = (args?.getOrNull(0) as? JsonPrimitive)?.contentOrNull
                    val errMsg = (args?.getOrNull(1) as? JsonPrimitive)?.contentOrNull
                    if (mux !== muxClient || errMsg.isNullOrBlank()) return@collect
                    // A host may also report a background session. Never attribute an
                    // unscoped event to whichever chat happened to open most recently.
                    if (!errSid.isNullOrBlank()) runtimeFailures.recordDshFailure(errSid, errMsg, "api-session/error")
                    if (errSid.isNullOrBlank() || errSid == _currentConversation.value?.id) {
                        reportError(errMsg)
                        if (
                            errMsg.contains("ACCOUNT_QUOTA", ignoreCase = true) ||
                            errMsg.contains("QUOTA", ignoreCase = true) ||
                            errMsg.contains("余额不足") ||
                            errMsg.contains("insufficient", ignoreCase = true)
                        ) {
                            _accountAlert.value = DshAccountAlert(
                                kind = DshAccountAlert.Kind.QUOTA_EXHAUSTED,
                                message = errMsg
                            )
                        }
                    }
                }
            }
        }
    }
}
