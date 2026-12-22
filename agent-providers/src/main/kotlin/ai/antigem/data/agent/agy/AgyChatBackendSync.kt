package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import android.util.Log
import java.util.UUID
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.domain.model.agyReasoningVariants
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.domain.model.PendingToolApproval
import kotlinx.coroutines.CoroutineScope

internal fun AgyChatBackend.hubRuntimeId(): String? = ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding()?.runtimeId

internal fun AgyChatBackend.rememberCascadeOwner(id: String, runtime: String?): Boolean =
    runtime != null && nativeRuntimeId(id) == runtime

internal fun AgyChatBackend.localCascadeMatches(id: String, cloud: Boolean = false): Boolean {
    if (cloud || !ai.antigem.data.local.LocalServerManager.ownsAgyHub()) return true
    val manager = ai.antigem.data.local.LocalServerManager
    val owner = nativeRuntimeId(id) ?: return false
    if (manager.currentAgyHubRpcBinding(owner) != null) return true
    val active = manager.currentAgyHubRpcBinding() ?: return false
    if (ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, active.runtimeId)) {
        return runCatching { manager.observeAgyHubCascade(active, id, cloud = false) }.getOrDefault(false)
    }
    return false
}

internal fun AgyChatBackend.targetRuntime(conv: Conversation): String? {
    if (conv.isCloud || !ai.antigem.data.local.LocalServerManager.ownsAgyHub()) return null
    val owner = nativeRuntimeId(conv.id)
    val currentId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
    if (owner == null) return currentId
    if (ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding(owner) != null) return owner
    return if (ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, currentId)) currentId else owner
}

internal fun AgyChatBackend.checkCascadeOwner(conv: Conversation, newAllowed: Boolean, runtimeId: String? = targetRuntime(conv)) {
    if (conv.isCloud || !ai.antigem.data.local.LocalServerManager.ownsAgyHub()) return
    val owner = nativeRuntimeId(conv.id)
    check(runtimeId != null &&
        ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding(runtimeId) != null &&
        (if (owner != null) ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, runtimeId) else newAllowed)) {
        "AGY 会话所属环境尚未连接或无法确认，请恢复原环境。"
    }
}

internal fun AgyChatBackend.clearHubRunningState() {
    val local = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
    val runtimeId = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value.runtimeId
    fun affected(chat: Conversation): Boolean =
        chat.agent == AgentKind.AGY && chat.acpProvider == null && !chat.paseo &&
            (!local || nativeRuntimeId(chat.id) == runtimeId)
    _conversations.update { chats ->
        chats.map { if (it.isRunning && affected(it)) it.copy(isRunning = false) else it }
    }
    _currentConversation.update { chat ->
        if (chat != null && chat.isRunning && affected(chat)) chat.copy(isRunning = false) else chat
    }
}

/** Starts hub monitoring, conversation sync and auth checks (formerly ChatViewModel.init). */
internal fun AgyChatBackend.startImpl() {
    backendScope.launch {
        ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collect {
            if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) projectAccount(queueOrigin())
        }
    }
    // 1. Hub status live monitoring via WebSocket
    backendScope.launch {
        while (currentCoroutineContext().isActive) {
            try {
                val wsUrl = AuthPreferences.currentBridgeWsUrl
                agyBridgeService.monitorHubStatus(wsUrl).collect { status ->
                    // the bridge answers: learn its version (the app warns when it differs from the app's)
                    val native = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
                    if (!native) {
                        ai.antigem.data.remote.BridgeInfo.refreshVersionIfUnknown()
                    } else {
                        _isBridgeOnline.value = systemConnectionState.value.isBridgeOnline
                    }
                    when (status.status) {
                        "online" -> {
                            _isServerOnline.value = true
                            if (!native) _isBridgeOnline.value = true
                            _conversationError.value = null
                            // Transport readiness alone is not an account confirmation.
                            // Let the native account event resume scoped history and streams.
                            if (native && LocalServerManager.currentAgyHubRpcBinding()?.loggedIn == null)
                                return@collect
                            syncAgyConversations(force = true)
                            val curConv = _currentConversation.value
                            val curId = curConv?.id
                            if (!curId.isNullOrBlank() && curId != "new" && curConv.agent == AgentKind.AGY &&
                                curConv.acpProvider == null && !curConv.paseo && curConv.title != "New Chat" &&
                                (!native || curConv.isCloud || nativeRuntimeId(curId) == hubRuntimeId())) {
                                _conversationError.value = null
                                _isLoadingConversation.value = true
                                startPersistentStream(curId)
                            }
                            checkAgyAuthStatus(userInitiated = false)
                            // Local auth completion refreshes models/quotas once;
                            // don't race it with another startup request.
                            if (!native) refreshQuotas()
                            onHubOnline()
                        }
                        "starting" -> {
                            _isServerOnline.value = false
                            if (!native) _isBridgeOnline.value = true
                            _conversationError.value = null
                            _isConversationsLoading.value = true
                        }
                        "error" -> {
                            _isServerOnline.value = false
                            _isConversationsLoading.value = false
                            val rawDetail = status.error?.trim()?.takeIf { it.isNotBlank() }
                            if (rawDetail != null) Log.w("ChatViewModel", "Antigravity Hub start error: $rawDetail")
                            _conversationError.value = buildString {
                                append(application.getString(R.string.onboarding_chat_agy_hub_start_failed))
                                if (rawDetail != null) append("\n$rawDetail")
                            }
                        }
                        "stopped" -> {
                            _isServerOnline.value = false
                            if (!native) _isBridgeOnline.value = true
                            clearHubRunningState()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _isServerOnline.value = false
                _isBridgeOnline.value = false
                agyBridgeService.resetState()
                ai.antigem.data.remote.BridgeInfo.reset()
                delay(1000)
            }
        }
    }

    backendScope.launch {
        agyBridgeService.loginUrlEvents.collect { url ->
            if (url.isNotBlank() && (!ai.antigem.data.local.LocalServerManager.ownsAgyHub() || _isAuthBusy.value)) {
                _pendingLoginUrl.value = url
                if (!_agyAuthInfo.value.isLoggedIn &&
                    !ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                    !ai.antigem.data.remote.RemoteServerManager.usesManagedRustAgy()) {
                    observeExternalLegacyLogin()
                }
            }
        }
    }

    // The agy account changed (switched in Settings, or a terminal): agy already uses the
    // new login, so ask it now instead of waiting for the next check. collectLatest: a burst becomes one check.
    backendScope.launch {
        agyBridgeService.agyAccountEvents.collectLatest {
            delay(300)
            checkAgyAuthStatus(userInitiated = false, accountChanged = true)
        }
    }
    ai.antigem.data.remote.AgyAccounts.replyRunning = replyRunning@{
        if (!AuthPreferences.currentRemoteMode && ai.antigem.data.agent.acp.AcpChatBackend.get(application).sessions.value.values.any {
            it.busy && it.transcript.provider.id == "agy"
        }) return@replyRunning true
        _activeInstances.value.isNotEmpty() || _conversations.value.any { it.isRunning || it.notFullyIdle || it.hasActivity } ||
            _streamRun.value?.let { it.loopRunning || !it.fullyIdle } == true
    }
    ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime = { runtimeId ->
        // Unknown owners are still treated conservatively; known work in
        // another environment must not block this environment.
        fun belongs(id: String): Boolean = nativeRuntimeId(id)?.let { it == runtimeId } ?: true
        ai.antigem.data.agent.acp.AcpChatBackend.get(application).sessions.value.values.any {
            it.transcript.provider.id == "agy" && it.transcript.runtimeId == runtimeId &&
                (it.busy || it.generating)
        } || _activeInstances.value.any { belongs(it.conversationId) } ||
            _conversations.value.any {
                (it.isRunning || it.notFullyIdle || it.hasActivity) && belongs(it.id)
            } || _streamRun.value?.let {
                belongs(it.conversationId) && (it.loopRunning || !it.fullyIdle)
            } == true
    }

    backendScope.launch {
        val savedId = authPrefs.preferredModelId.firstOrNull()
        val savedKey = authPrefs.preferredModelKey.firstOrNull()
        val initial = savedId ?: savedKey ?: ""
        if (initial.isNotBlank() && _selectedModelId.value.isBlank()) {
            _selectedModelId.value = initial
        }
        if (initial.isNotBlank() && pickedModelId.isBlank()) pickedModelId = initial

    }

    backendScope.launch {
        authPrefs.enabledModelIds.collect { ids ->
            _enabledModelIds.value = ids
            recomputeEnabledModels()
        }
    }

    // Keep active conversation title and summary live-synced when conversation list updates
    backendScope.launch {
        _conversations.collect { convList ->
            val activeId = _currentConversation.value?.id ?: return@collect
            val activeInList = convList.find { it.id == activeId } ?: return@collect
            val curr = _currentConversation.value ?: return@collect
            val newTitle = resolveSyncedDaemonTitle(curr, activeInList.title)
            if (newTitle != curr.title) {
                _currentConversation.value = curr.copy(
                    title = newTitle,
                    summary = activeInList.summary ?: curr.summary
                )
            }
        }
    }

    // Periodic auto-reconnect monitor for Hub RPC streams & Bridge (every 20 seconds)
    backendScope.launch {
        delay(20_000)
        while (currentCoroutineContext().isActive) {
            if (!ai.antigem.data.local.LocalServerManager.ownsAgyHub()) checkBridgeHealth()
            if (agyBridgeService.hubStatus.value.status != "starting") {
                if ((_isServerOnline.value == true || agyBridgeService.hubStatus.value.status == "online") && syncJob?.isActive != true) {
                    android.util.Log.d("ChatViewModel", "Periodic check: reconnecting hub streams...")
                    syncAgyConversations(force = false)
                }
            }
            delay(20_000)
        }
    }

    // Native Hub status emits the first auth refresh when ready.
    if (!ai.antigem.data.local.LocalServerManager.ownsAgyHub()) checkAgyAuthStatus(userInitiated = false)
}

internal fun AgyChatBackend.refreshActiveInstancesImpl() {
    backendScope.launch {
        try {
            val httpUrl = AuthPreferences.currentBridgeHttpUrl
            val res = agyBridgeService.fetchActiveInstances(httpUrl)
            if (res.isSuccess) {
                _activeInstances.value = res.getOrThrow()
            }
        } catch (e: Exception) {
            android.util.Log.w("GeminiApp", "refreshActiveInstances failed: ${e.message}")
        }
    }
}

internal fun AgyChatBackend.terminateInstanceImpl(conversationId: String) {
    backendScope.launch {
        val httpUrl = AuthPreferences.currentBridgeHttpUrl
        val ok = if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) {
            val result = agyHubClient.cancelCascadeInvocation(conversationId, AuthPreferences.currentHubUrl)
            result.onFailure { uiHooks.onErrorMessage(it.message ?: "AGY task cancellation failed") }.isSuccess
        } else agyBridgeService.terminateInstance(conversationId, httpUrl)
        if (ok) {
            _activeInstances.value = _activeInstances.value.filter { it.conversationId != conversationId }
        }
    }
}

internal fun AgyChatBackend.syncCloudConversations(force: Boolean) {
    // the cloud project list loaded (the hub is ready for cloud calls): restart a cloud list that never got going
    AgyCloud.onAvailable = { if (!cloudSyncHealthy) syncCloudConversations(force = true) }
    // Settings → Antigravity → Cloud agents switched on or off
    AgyCloud.onEnabledChanged = { syncCloudConversations(force = true) }
    if (!AgyCloud.enabled.value) {
        // off: no cloud calls to the hub, and no cloud chats in the list (the open one stays until left)
        cloudSyncJob?.cancel()
        cloudSyncJob = null
        cloudSyncHealthy = false
        val activeId = _currentConversation.value?.id
        synchronized(summariesLock) {
            val all = _conversations.value
            if (all.any { it.isCloud && it.id != activeId }) {
                _conversations.value = all.filter { !it.isCloud || it.id == activeId }
            }
        }
        return
    }
    if (!force && cloudSyncJob?.isActive == true) return
    cloudSyncJob?.cancel()
    cloudSyncHealthy = false
    cloudSyncJob = backendScope.launch {
        var backoff = 15_000L
        var warmups = 0
        while (currentCoroutineContext().isActive) {
            try {
                agyHubClient.subscribeToSummaries(AuthPreferences.currentHubUrl, cloud = true).collect { update ->
                    backoff = 15_000L
                    cloudSyncHealthy = true
                    val activeId = _currentConversation.value?.id
                    val byId = synchronized(summariesLock) {
                        val existing = _conversations.value
                        val map = existing.associateByTo(LinkedHashMap(existing.size)) { it.id }
                        for (id in update.removedIds) {
                            if (map[id]?.isCloud == true && (id != activeId || _messages.value.isEmpty())) {
                                map.remove(id)
                                knownDaemonCascadeIds.remove(id)
                            }
                        }
                        val dotRegistry = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)
                        for (c in update.updated) {
                            if (dotRegistry.isIsolated(c)) {
                                map.remove(c.id)
                                continue
                            }
                            val preservedModel = c.modelId.takeIf { it.isNotBlank() }
                                ?: chatModels[c.id]?.takeIf { it.isNotBlank() }
                                ?: map[c.id]?.modelId.orEmpty()
                            map[c.id] = if (preservedModel != c.modelId) c.copy(modelId = preservedModel) else c
                            knownDaemonCascadeIds.add(c.id)
                        }
                        _conversations.value = dotRegistry.filterMainBranch(map.values.sortedByDescending { it.updatedAt })
                        map
                    }
                    // the open cloud chat follows its title and running state
                    val curr = _currentConversation.value
                    val fresh = activeId?.let { byId[it] }
                    if (curr != null && fresh != null && fresh.isCloud && curr.id == fresh.id) {
                        val title = resolveSyncedDaemonTitle(curr, fresh.title)
                        if (title != curr.title || curr.isRunning != fresh.isRunning || curr.notFullyIdle != fresh.notFullyIdle) {
                            _currentConversation.value = curr.copy(
                                title = title, isRunning = fresh.isRunning, notFullyIdle = fresh.notFullyIdle,
                                hasActivity = fresh.hasActivity, cloudProjectId = curr.cloudProjectId ?: fresh.cloudProjectId
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) break
                val msg = e.message.orEmpty()
                android.util.Log.w("AgyCloud", "cloud chat list: $msg")
                cloudSyncHealthy = false
                // no cloud agents for this account / hub: stop asking
                if (msg.contains("PERMISSION_DENIED", true) || msg.contains("unimplemented", true)) break
                // the hub is still starting (account switches not loaded): ask again soon
                if (AgyCloud.isWarmingUp(msg) && warmups < 60) {
                    warmups++
                    delay(3_000L)
                    continue
                }
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
        }
    }
}

internal fun AgyChatBackend.syncAgyConversationsImpl(force: Boolean) {
    if (LocalServerManager.ownsAgyHub() &&
        LocalServerManager.currentAgyHubRpcBinding()?.let { it.loggedIn == null } == true) return
    syncCloudConversations(force)
    if (!force && syncJob?.isActive == true) return
    syncJob?.cancel()
    syncJob = backendScope.launch {
        _isConversationsLoading.value = true
        var eofBackoffMs = 1_000L
        var errorBackoffMs = 2_000L
        while (currentCoroutineContext().isActive) {
            try {
                val hubUrl = AuthPreferences.currentHubUrl
                val origin = queueOrigin()
                val runtime = hubRuntimeId()
                var lastProjectPaths: Set<String>? = null
                val streamStartedAt = android.os.SystemClock.elapsedRealtime()
                agyHubClient.subscribeToSummaries(hubUrl).collect { update ->
                    errorBackoffMs = 2_000L
                    if (queueOrigin() != origin) return@collect
                    val activeId = _currentConversation.value?.id
                    // the cloud chats' list (syncCloudConversations) writes the same list: one at a time
                    val (currentMap, sortedConvs) = synchronized(summariesLock) {
                        val existing = _conversations.value
                        val currentMap = existing.associateByTo(LinkedHashMap(existing.size)) { it.id }

                        // Remove empty, deleted, or abandoned sessions
                        for (delId in update.removedIds) {
                            val removed = currentMap[delId]
                            if (removed != null && !removed.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub() && nativeRuntimeId(delId) != runtime) continue
                            if (delId != activeId || _messages.value.isEmpty()) {
                                currentMap.remove(delId)
                                // the open chat stays known: one with only a voice call has no steps, so the hub lists
                                // it as empty, but it exists there and starting it again fails ("already exists")
                                if (delId != activeId) knownDaemonCascadeIds.remove(delId)
                            }
                        }

                        val dotRegistry = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)
                        // Add or update valid conversations
                        for (conv in update.updated) {
                            if (dotRegistry.isIsolated(conv)) {
                                currentMap.remove(conv.id)
                                continue
                            }
                            // a cloud chat the hub lists itself, while cloud agents are off in Settings
                            if (conv.isCloud && !AgyCloud.enabled.value && conv.id != activeId) continue
                            if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                                !rememberCascadeOwner(conv.id, runtime)) continue
                            val preservedModel = conv.modelId.takeIf { it.isNotBlank() }
                                ?: chatModels[conv.id]?.takeIf { it.isNotBlank() }
                                ?: currentMap[conv.id]?.modelId.orEmpty()
                            currentMap[conv.id] = if (preservedModel != conv.modelId) conv.copy(modelId = preservedModel) else conv
                            knownDaemonCascadeIds.add(conv.id)
                        }

                        val sortedConvs = dotRegistry.filterMainBranch(currentMap.values.sortedByDescending { it.updatedAt })
                        _conversations.value = sortedConvs
                        currentMap to sortedConvs
                    }
                    // cloud chats run in Google's VM: their folders are not projects on this machine
                    val projectConversations = sortedConvs.filterNot { it.isCloud }
                        .distinctBy { it.workspaceUri }.filter { it.workspaceUri.isNotBlank() }
                    val projectPaths = projectConversations.mapTo(HashSet()) { it.workspaceUri }
                    if (lastProjectPaths != projectPaths) {
                        ai.antigem.data.daemon.IdeDaemonManager.loadProjects(projectConversations)
                        lastProjectPaths = projectPaths
                    }

                    // Automatically synchronize active conversation title and metadata from daemon
                    if (activeId != null) {
                        val activeInMap = currentMap[activeId]
                        val curr = _currentConversation.value
                        if (activeInMap != null && curr != null && curr.id == activeId) {
                            val newTitle = resolveSyncedDaemonTitle(curr, activeInMap.title)
                            val newWorkspaceUri = curr.workspaceUri.ifBlank { activeInMap.workspaceUri }
                            if (newTitle != curr.title ||
                                newWorkspaceUri != curr.workspaceUri ||
                                curr.isRunning != activeInMap.isRunning ||
                                curr.notFullyIdle != activeInMap.notFullyIdle ||
                                curr.hasActivity != activeInMap.hasActivity ||
                                curr.pinned != activeInMap.pinned ||
                                curr.awaitingApproval != activeInMap.awaitingApproval ||
                                curr.waitingStepCount != activeInMap.waitingStepCount ||
                                curr.latestDigest != activeInMap.latestDigest ||
                                curr.backgroundTaskCount != activeInMap.backgroundTaskCount ||
                                (activeInMap.stepCount > curr.stepCount)) {
                                _currentConversation.value = curr.copy(
                                    title = newTitle,
                                    summary = activeInMap.summary ?: curr.summary,
                                    workspaceUri = newWorkspaceUri,
                                    stepCount = if (activeInMap.stepCount > 0) activeInMap.stepCount else curr.stepCount,
                                    isRunning = activeInMap.isRunning,
                                    notFullyIdle = activeInMap.notFullyIdle,
                                    hasActivity = activeInMap.hasActivity,
                                    pinned = activeInMap.pinned,
                                    lastUserViewTimeMs = activeInMap.lastUserViewTimeMs ?: curr.lastUserViewTimeMs,
                                    awaitingApproval = activeInMap.awaitingApproval,
                                    waitingStepCount = activeInMap.waitingStepCount,
                                    waitingStepIndex = activeInMap.waitingStepIndex,
                                    waitingTrajectoryId = activeInMap.waitingTrajectoryId,
                                    waitingInteractionType = activeInMap.waitingInteractionType,
                                    waitingSummary = activeInMap.waitingSummary,
                                    latestDigest = activeInMap.latestDigest,
                                    hasActiveChildren = activeInMap.hasActiveChildren,
                                    hasRunningSubagents = activeInMap.hasRunningSubagents,
                                    backgroundTaskCount = activeInMap.backgroundTaskCount,
                                    hideFromConversationList = activeInMap.hideFromConversationList,
                                    trajectoryType = activeInMap.trajectoryType ?: curr.trajectoryType,
                                    source = activeInMap.source ?: curr.source
                                )
                            }
                        }
                    }
                    _hasReceivedInitialSync.value = true
                    if (systemConnectionState.value.isBridgeOnline) {
                        _isServerOnline.value = true
                        _isBridgeOnline.value = true
                    }
                    _conversationError.value = null
                    _isConversationsLoading.value = false
                    if (!_agyAuthInfo.value.isLoggedIn || _agyAuthInfo.value.status == ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.OFFLINE || _agyAuthInfo.value.status == ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING) {
                        checkAgyAuthStatus(userInitiated = false)
                    }
                }
                // Clean stream EOF: back off before re-subscribing instead of tight-looping.
                if (android.os.SystemClock.elapsedRealtime() - streamStartedAt >= 5_000L) {
                    eofBackoffMs = 1_000L
                }
                delay(eofBackoffMs)
                eofBackoffMs = (eofBackoffMs * 2).coerceAtMost(15_000L)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    break
                }
                android.util.Log.e("ChatViewModel", "subscribeToSummaries failed: ${e.message}")
                _isServerOnline.value = false
                // Do not clobber active turn running state on transient sync errors.
                val rawErr = e.message?.trim().orEmpty()
                val helpfulMsg = buildString {
                    append(application.getString(R.string.onboarding_chat_agy_hub_unreachable))
                    if (rawErr.isNotBlank() && !rawErr.contains("Connect", ignoreCase = true)) {
                        append("\n$rawErr")
                    }
                }
                val isStarting = agyBridgeService.hubStatus.value.status == "starting"
                if (_conversations.value.isEmpty() && !isStarting) {
                    _conversationError.value = helpfulMsg
                    _isConversationsLoading.value = false
                } else if (isStarting || _conversations.value.isEmpty()) {
                    _isConversationsLoading.value = true
                } else {
                    _isConversationsLoading.value = false
                }
                delay(errorBackoffMs)
                errorBackoffMs = (errorBackoffMs * 2).coerceAtMost(20_000L)
            }
        }
    }
}

/**
 * Retries all connections: both sidebar conversation list and active chat stream
 */
internal fun AgyChatBackend.retryConnectionsImpl() {
    _conversationError.value = null
    val conv = _currentConversation.value
    val isExistingConv = conv != null && conv.title != "New Chat" && _conversations.value.any { it.id == conv.id }
    if (_messages.value.isEmpty() && isExistingConv) {
        _isLoadingConversation.value = true
    }
    _isReconnecting.value = true
    syncAgyConversations(force = true)
    val convId = conv?.id
    if (!convId.isNullOrBlank() && isExistingConv) {
        startPersistentStream(convId)
    }
    refreshQuotas()
    checkBridgeHealth()
    checkAgyAuthStatus()
    backendScope.launch {
        ai.antigem.data.daemon.IdeDaemonManager.checkHealthAndReconnect(isSilent = false)
    }
}

/**
 * Called when the app comes into focus / foreground.
 * Checks both RPC streams and reconnects if dropped.
 */
internal fun AgyChatBackend.onAppForegroundedImpl() {
    android.util.Log.d("ChatViewModel", "App foregrounded: inspecting RPC streams...")
    backendScope.launch {
        val conv = _currentConversation.value
        val isExistingConv = conv != null && conv.title != "New Chat" && _conversations.value.any { it.id == conv.id }
        val isSyncActive = syncJob?.isActive == true
        val isStreamActive = persistentStreamJob?.isActive == true

        if (!isSyncActive || _isServerOnline.value != true) {
            syncAgyConversations(force = true)
        }
        if (conv != null && isExistingConv && (!isStreamActive || _isServerOnline.value != true)) {
            startPersistentStream(conv.id)
        }
        refreshQuotas()
        if (!_agyAuthInfo.value.isLoggedIn || _agyAuthInfo.value.status == ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING) {
            checkAgyAuthStatus(userInitiated = false)
        }
        ai.antigem.data.daemon.IdeDaemonManager.checkHealthAndReconnect(isSilent = true)
    }
}

internal fun AgyChatBackend.onProjectChangedImpl(projectPath: String) {
    _bridgeStatusMessage.value = null
    val conv = _currentConversation.value
    if (conv != null && canChangeWorkspace(conv.id)) {
        val uri = ai.antigem.data.agent.appWorkspaceUri(application, projectPath)
        _currentConversation.value = conv.copy(workspaceUri = uri)
    }
    if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) return
    backendScope.launch {
        val httpUrl = AuthPreferences.currentBridgeHttpUrl
        val model = _selectedModelId.value.ifBlank { _availableModels.value.firstOrNull()?.id ?: "" }
        agyBridgeService.prewarm(
            conversationId = _currentConversation.value?.id,
            model = model,
            workspaceDir = projectPath,
            httpBaseUrl = httpUrl
        )
    }
}

/** Stops streaming the current AGY chat because another agent's chat is being opened. */
internal fun AgyChatBackend.detachImpl() {
    dismissSideQuestion()
    persistentStreamJob?.cancel()
    persistentStreamJob = null
    activeStreamConversationId = null
    currentAssistantMsgId = null
    isPromptInFlight = false
    hasStartedRunning = false
    hasSeenTurnActivity = false
    _isStreaming.value = false
    _isLoadingConversation.value = false
    _bridgeStatusMessage.value = null
    clearOptimisticSend()
    _streamRun.value = null
    _queuedMessages.value = emptyList()
}

internal fun AgyChatBackend.disposeImpl() {
    dismissSideQuestion()
    loginRevision.incrementAndGet()
    authReadRevision.incrementAndGet()
    quotaReadRevision.incrementAndGet()
    loginRpcJob?.cancel()
    quotaAfterRunJobs.values.forEach { it.cancel() }
    quotaAfterRunJobs.clear()
    agyBridgeService.clearNativeLoginFeedback()
    persistentStreamJob?.cancel()
    streamingJob?.cancel()
    // the singleton must not keep this backend (and its ViewModel) alive
    ai.antigem.data.remote.AgyAccounts.replyRunning = { false }
    ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime = { false }
}

/** Preserves a Chinese first-message title when App language is Chinese and the daemon pushes an English auto-title. */
internal fun AgyChatBackend.resolveSyncedDaemonTitle(
    curr: Conversation,
    incomingTitle: String,
): String {
    if (incomingTitle.isBlank() || incomingTitle == "Conversation" || incomingTitle == "New Chat") {
        return curr.title
    }
    val titleLanguage = ai.antigem.data.agent.resolveAppTitleLanguage(application)
    if (
        titleLanguage == ai.antigem.data.agent.AppTitleLanguage.ZH_HANS &&
        curr.id in protectedChineseAutoTitleIds &&
        ai.antigem.data.agent.containsCjk(curr.title) &&
        !ai.antigem.data.agent.titleMatchesAppLanguage(incomingTitle, titleLanguage)
    ) {
        if (protectedChineseAutoTitleIds.remove(curr.id)) {
            val preserved = ai.antigem.data.agent.fallbackFirstMessageTitle(curr.title) ?: curr.title
            _conversations.updateConversationRow(curr.id) { it.copy(title = preserved) }
            backendScope.launch {
                agyHubClient.updateConversationTitle(curr.id, preserved, AuthPreferences.currentHubUrl)
            }
            return preserved
        }
        return curr.title
    }
    return incomingTitle
}
