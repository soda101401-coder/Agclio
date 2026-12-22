package ai.antigem.data.agent.opencode

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.data.agent.claude.BridgeStartup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.*
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.Companion.STALL_NOTICE_MS

/** OpenCode is enabled: check the server, load models and chats, follow the event stream. */
internal fun OpenCodeChatBackend.isFocusedNativeChat(conversation: Conversation? = store.currentConversation.value): Boolean =
    conversation?.agent == AgentKind.OPENCODE && conversation.acpProvider == null &&
        !conversation.paseo && !conversation.isCloud

internal fun OpenCodeChatBackend.isFocusedDefaultChat(conversation: Conversation? = store.currentConversation.value): Boolean {
    if (conversation == null || !isFocusedNativeChat(conversation)) return false
    val owner = client.sessionRuntimeId(conversation.id)
    return owner == null || owner == ai.antigem.data.local.RuntimeEnvironments.current(application).id
}

internal fun OpenCodeChatBackend.startImpl() {
    if (loopJob?.isActive == true) return
    loopJob = backendScope.launch {
        // Observe runtime transitions independently of the event stream.
        launch {
            combine(ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision,
                ai.antigem.data.local.LocalServerManager.rustHostStatus,
                store.currentConversation.map { isFocusedNativeChat(it) }.distinctUntilChanged()
            ) { rev, hostStatus, focused -> Triple(rev, hostStatus is ai.antigem.data.local.LocalServerStatus.Running, focused) }
                .distinctUntilChanged()
                .collectLatest { (_, hostRunning, focused) ->
                    if (client.usesRustRuntime() && hostRunning && focused) refreshStatus()
                }
        }
        if (!client.usesRustRuntime()) {
            refreshStatus()
            refreshModels()
            refreshConfig()
            refreshSlashCommands()
        } else if (!isFocusedNativeChat() && ai.antigem.data.local.RustOpenCodeRuntime.activeConnections(application).isEmpty()) {
            _state.value = OpenCodeState.INACTIVE
        }
        while (isActive) {
            withContext(worker) {
                val id = attachedId
                val runtimeId = client.sessionRuntimeId(id)
                if (id != null && runtimeId != null && !connected) {
                    // Passive history recovery must not start a stopped CLI.
                    // Foreground/open/retry operations can still bind its owner.
                    client.activeLocations().firstOrNull { it.native && it.runtimeId == runtimeId }
                        ?.let { reload(id, it) }
                }
            }
            refreshSessionsPeriodically()
            delay(if (_state.value == OpenCodeState.READY) 60_000 else 15_000)
            if (_state.value != OpenCodeState.READY &&
                (!client.usesRustRuntime() || isFocusedNativeChat())) refreshStatus()
        }
    }
    eventsJob = backendScope.launch(worker) {
        kotlinx.coroutines.coroutineScope {
            val jobs = mutableMapOf<OpenCodeBridgeClient.McpLocation, Job>()
            val auth = AuthPreferences.getInstance(application)
            var handledReconnectRev = foregroundReconnectRevision.value
            combine(ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision,
                ai.antigem.data.local.LocalServerManager.rustHostStatus,
                auth.observeRemoteMode(), auth.agyBridgeHttpUrl,
                foregroundReconnectRevision) { _, _, _, _, reconnectRev -> reconnectRev }.collect { reconnectRev ->
                if (reconnectRev != handledReconnectRev) {
                    handledReconnectRev = reconnectRev
                    // Keep healthy live SSE streams intact on foreground resume; only reconnect if disconnected or probe fails.
                    for (scope in jobs.keys.toList()) {
                        val jobActive = jobs[scope]?.isActive == true
                        val focusedHealthy = !ownsFocusedSession(scope) || connected
                        val locationValid = try {
                            client.verifyLocation(scope)
                            true
                        } catch (_: Exception) {
                            false
                        }
                        val probeOk = jobActive && focusedHealthy && locationValid &&
                            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                client.get("/session/active", scope).isSuccess
                            } == true
                        if (!probeOk) {
                            jobs.remove(scope)?.cancel()
                        }
                    }
                }
                val desired = client.activeLocations()
                // Locations are freshly allocated on each inventory read. Retain
                // an event stream while its server generation is unchanged.
                for (scope in jobs.keys.toList()) {
                    if (desired.none { client.sameServer(scope, it) } || jobs[scope]?.isActive != true)
                        jobs.remove(scope)?.cancel()
                }
                for (scope in desired) {
                    if (jobs.keys.none { client.sameServer(it, scope) }) {
                        jobs[scope] = launch { followEvents(scope) }
                    }
                }
            }
        }
    }
}

internal fun OpenCodeChatBackend.ownsFocusedSession(scope: OpenCodeBridgeClient.McpLocation): Boolean {
    if (!scope.native) return true
    val id = attachedId
    val runtimeId = client.sessionRuntimeId(id)
        ?: if (id == null || id !in created) ai.antigem.data.local.RuntimeEnvironments.current(application).id else return false
    return runtimeId == scope.runtimeId
}

internal fun OpenCodeChatBackend.ownsSettingsOrFocusedSession(scope: OpenCodeBridgeClient.McpLocation): Boolean =
    ownsFocusedSession(scope) || (scope.native &&
        scope.runtimeId == ai.antigem.data.local.RuntimeEnvironments.current(application).id)

internal suspend fun OpenCodeChatBackend.followEvents(pinned: OpenCodeBridgeClient.McpLocation) {
    client.events(
            onConnected = { scope ->
                withContext(worker) {
                    scheduleHistoryRefresh(scope)
                    if (ownsSettingsOrFocusedSession(scope)) {
                        _mcpRevision.value += 1
                        _nativePluginRevision.value += 1
                    }
                    if (!ownsFocusedSession(scope)) return@withContext
                    if (_state.value != OpenCodeState.READY) refreshStatus()
                    if (isFocusedNativeChat()) {
                        backendScope.launch {
                            if (isFocusedDefaultChat()) refreshModels()
                            if (requiresFocusedCatalog(store.currentConversation.value)) refreshChatModels()
                            refreshConfig()
                            refreshSlashCommands()
                        }
                    }
                    val id = attachedId?.takeIf { it in created && isCurrentNativeSession(it) }
                    if (id != null && !reload(id, scope) && isCurrentNativeSession(id) && ownsFocusedSession(scope)) {
                        // A live SSE socket does not establish that the missed
                        // messages, execution and approval state were recovered.
                        // Retry through the existing stream backoff.
                        throw java.io.IOException("OpenCode 会话状态尚未同步")
                    }
                    if (ownsFocusedSession(scope)) connected = true
                }
            },
            onDisconnected = { e ->
                withContext(worker) {
                    if (ownsSettingsOrFocusedSession(pinned)) {
                        _mcpRevision.value += 1
                        _nativePluginRevision.value += 1
                    }
                    if (!ownsFocusedSession(pinned)) return@withContext
                    connected = false
                    effectivePermissionJob?.cancel(); effectivePermissionJob = null
                    permissionReadSequence++
                    focusedCatalog.value?.takeIf { client.sameServer(it.location, pinned) }?.let {
                        focusedCatalog.compareAndSet(it, null)
                    }
                    permissionScope = null
                    formScope = null
                    if (e is OpenCodeUnavailableException) {
                        _state.value = if (e.disabled) OpenCodeState.DISABLED else OpenCodeState.OUTDATED
                    } else if (pinned.native) {
                        // A disconnected event stream is not proof the service stopped.
                        backendScope.launch { refreshStatus() }
                    } else if (_state.value == OpenCodeState.READY) {
                        _state.value = OpenCodeState.OFFLINE
                    }
                    if (transcript.isTurnActive) {
                        _notice.value = "事件连接中断，正在重新同步 CLI 状态…"
                    }
                }
            },
            pinned = pinned,
        ).collect { handleEvent(it, pinned) }
}

/** OpenCode was turned off: stop everything and forget its chats. */
internal fun OpenCodeChatBackend.stopImpl() {
    localTeam.onStop()
    loopJob?.cancel(); loopJob = null
    eventsJob?.cancel(); eventsJob = null
    settingsCatalogRevision.incrementAndGet()
    focusedCatalogRevision.incrementAndGet()
    settingsCatalogJob?.cancel()
    focusedCatalogJob?.cancel()
    _isRefreshingModels.value = false
    focusedCatalogLoading.value = null
    historyPublisher.cancel()
    historyRefreshQueue.cancel()
    historyReads.clear()
    messagePublisher.cancel()
    slowTelemetryPublisher.cancel()
    watchdogJob?.cancel(); watchdogJob = null
    connected = false
    _state.value = OpenCodeState.DISABLED
    _status.value = null
    detach()
    _conversations.value = emptyList()
    backendScope.launch(worker) {
        if (ai.antigem.data.local.RustOpenCodeRuntime.isAgentEnabled(application)) return@launch
        val attempts = _providerSignIns.value
        _providerSignIns.value = emptyList()
        attempts.forEach { it.observation?.cancel() }
        conversationCatalog.localRows.clear()
        conversationCatalog.nativeRows = emptyList()
        running.clear()
        created.clear()
        runCatching { ai.antigem.data.local.RustOpenCodeRuntime.stopIfDisabled(application) }
    }
}

/** Leaves the chat on screen (another agent's chat opens). */
internal fun OpenCodeChatBackend.detachImpl() {
    conversationLoadJob?.cancel()
    conversationLoadJob = null
    childInteractionRefresh.cancel()
    clearNativeInbox()
    _nativeRevert.value = null
    _childInteractions.value = emptyList()
    _isStreaming.value = false
    _isLoadingConversation.value = false
    _pendingForms.value = emptyList()
    _pendingPermissions.value = emptyList()
    _notice.value = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    backendScope.launch(worker) {
        effectivePermissionJob?.cancel(); effectivePermissionJob = null
        permissionReadSequence++
        attachedId = null
        permissionScope = null
        formScope = null
        transcript.reset("")
        _messages.value = emptyList()
    }
}

/** Settings catalogue is invalidated independently of the live session catalogue. */
internal fun OpenCodeChatBackend.onDefaultRuntimeChangedImpl() {
    cliObserver.refresh()
    settingsCatalogRevision.incrementAndGet()
    settingsCatalogJob?.cancel()
    settingsCatalogLocation = null
    _isRefreshingModels.value = false
    _modelsError.value = null
    _status.value = null
    _state.value = OpenCodeState.CHECKING
    _providers.value = emptyList()
    _connectedProviders.value = emptyList()
    _allModels.value = emptyList()
    _availableModels.value = emptyList()
    _modelSpeeds.value = emptyMap()
    _modelVariants.value = emptyMap()
    modelLimits = emptyMap()
    defaultModelId = null
    _agents.value = emptyList()
    if (AuthPreferences.isRemoteEndpoint() || isFocusedDefaultChat()) retryConnections()
    else backendScope.launch {
        val selected = ai.antigem.data.local.RuntimeEnvironments.current(application).id
        client.activeLocations().firstOrNull { it.runtimeId == selected }?.let { scope ->
            refreshSessions(scope)
        }
    }
}

internal fun OpenCodeChatBackend.retryConnectionsImpl() {
    backendScope.launch {
        if (client.usesRustRuntime()) {
            try {
                val conv = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }
                val owner = conv?.let { client.sessionRuntimeId(it.id) }
                if (conv != null && conv.id in created) client.catalogLocation(sessionId = conv.id)
                else client.catalogLocation(expectedRuntimeId = owner)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _toasts.tryEmit(failure.message ?: "无法连接 OpenCode 服务")
            }
        }
        backendScope.launch { refreshStatus(showProgress = true) }
        if (!client.usesRustRuntime() || !isFocusedNativeChat() || isFocusedDefaultChat()) refreshModels()
        if (!client.usesRustRuntime() || (isFocusedNativeChat() && !isFocusedDefaultChat())) refreshChatModels()
        refreshSessions()
        backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
    }
}

internal fun OpenCodeChatBackend.onAppForegroundedImpl() {
    foregroundReconnectRevision.value += 1
    backendScope.launch {
        if ((!connected || _state.value != OpenCodeState.READY) &&
            (!client.usesRustRuntime() || isFocusedNativeChat())) refreshStatus()
        refreshSessions()
        backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
    }
}

/**
 * Asks the bridge whether OpenCode is there. Right after the app starts the local server is still coming up: an
 * unreachable bridge then keeps "Checking…" and is asked again every 2 s (like Claude Code and Antigravity's
 * start-up grace) instead of showing OpenCode as unavailable. [showProgress]: a re-check the user asked for shows
 * "Checking…" meanwhile (the periodic one does not, so the state does not flicker).
 */
internal fun OpenCodeChatBackend.settingsRuntimeScope(): String = if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
    else ai.antigem.data.local.RuntimeEnvironments.current(application).id

/** Marks an idle, retired local OpenCode daemon as not running instead of showing an error. */
internal suspend fun OpenCodeChatBackend.markInactiveIfIdleImpl() {
    if (!client.usesRustRuntime()) return
    if ((isFocusedNativeChat() && ai.antigem.data.local.LocalAgentLifecycleSignal.window.value.foreground) ||
        ai.antigem.data.local.RustOpenCodeRuntime.activeConnections(application).isNotEmpty()) return
    if (_state.value !in setOf(OpenCodeState.DISABLED, OpenCodeState.NOT_INSTALLED, OpenCodeState.OUTDATED)) {
        _state.value = OpenCodeState.INACTIVE
        _status.value = _status.value?.copy(running = false, error = null)
    }
}

internal suspend fun OpenCodeChatBackend.refreshStatusImpl(showProgress: Boolean = false) {
    val origin = settingsRuntimeScope()
    if (showProgress && _state.value != OpenCodeState.READY) _state.value = OpenCodeState.CHECKING
    val native = client.usesRustRuntime()
    val result = BridgeStartup.readStatus(retry = !native, onWaiting = {
        if (_state.value != OpenCodeState.READY) _state.value = OpenCodeState.CHECKING
    }, read = client::status)
    if (origin != settingsRuntimeScope()) return
    if (!native && result.isSuccess) BridgeStartup.markReached()
    result
        .onSuccess { st ->
            val inactiveIdle = native && !st.running && !st.starting && st.installed &&
                (!isFocusedNativeChat() || !ai.antigem.data.local.LocalAgentLifecycleSignal.window.value.foreground)
            _status.value = if (inactiveIdle) st.copy(error = null) else st
            _state.value = when {
                st.starting -> OpenCodeState.CHECKING
                !st.installed -> OpenCodeState.NOT_INSTALLED
                inactiveIdle -> OpenCodeState.INACTIVE
                native && !st.running && !st.error.isNullOrBlank() -> OpenCodeState.ERROR
                native && !st.running -> OpenCodeState.INACTIVE
                else -> OpenCodeState.READY
            }
        }
        .onFailure { e ->
            val inactiveIdle = native && !isFocusedNativeChat()
            _state.value = when {
                e is OpenCodeUnavailableException && e.disabled -> OpenCodeState.DISABLED
                e is OpenCodeUnavailableException && e.outdated -> OpenCodeState.OUTDATED
                inactiveIdle -> OpenCodeState.INACTIVE
                e is java.io.IOException -> OpenCodeState.OFFLINE
                else -> OpenCodeState.ERROR
            }
            _status.value = OpenCodeStatus(error = if (inactiveIdle) null else e.message)
        }
}

internal fun OpenCodeChatBackend.restartServerImpl(onDone: (String?) -> Unit = {}) {
    backendScope.launch {
        val r = client.restart()
        refreshStatus()
        refreshModels()
        onDone(r.exceptionOrNull()?.message)
    }
}

internal suspend fun OpenCodeChatBackend.refreshSessionsPeriodically() {
    if (!client.usesRustRuntime()) return refreshSessions()
    val selected = ai.antigem.data.local.RuntimeEnvironments.current(application).id
    val focused = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }?.id?.let(client::sessionRuntimeId)
    val active = setOf(selected, focused) + _conversations.value.filter { it.isRunning }.mapNotNull { client.sessionRuntimeId(it.id) }
    historyReads.refreshAll(client.activeLocations(), { refreshSessions(it) }) { it.runtimeId in active }
}

internal fun OpenCodeChatBackend.historyKey(scope: OpenCodeBridgeClient.McpLocation) =
    scope.runtimeId ?: "remote:" + scope.base

internal suspend fun OpenCodeChatBackend.refreshSessions(scope: OpenCodeBridgeClient.McpLocation) = historyReads.refresh(
    scope, { try { client.verifyLocation(scope); true } catch (_: OpenCodeLocationChangedException) { false } },
    { startedAt -> readSessions(scope, startedAt) },
)

internal suspend fun OpenCodeChatBackend.readSessions(scope: OpenCodeBridgeClient.McpLocation, startedAt: Long) {
    // One unfiltered cursor walk includes both root and child sessions.
    // Never infer children from titles or discard older ones on a partial page.
    val snapshot = client.readCursorPages("/session?limit=200&order=desc", scope, 20).getOrElse { return }
    val active = client.get("/session/active", scope).getOrNull().obj().o("data")
    val records = snapshot.items.associateBy { it.str("id").orEmpty() }.toMutableMap()
    // A long-running child may be older than the bounded list window.
    for (id in active?.keys.orEmpty().filterNot { it in records }.take(64)) {
        client.get("/session/$id", scope).getOrNull().obj().o("data")?.let { records[id] = it }
    }
    val list = records.values.mapNotNull { conversationOf(it, active) }
    withContext(worker) {
        currentCoroutineContext().ensureActive()
        try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return@withContext }
        list.forEach { client.rememberSessionRuntime(it.id, scope.runtimeId) }
        fun onScope(id: String) = !scope.native || client.sessionRuntimeId(id) == scope.runtimeId
        sessionListScopes[scope.runtimeId] = scope
        // A failed active-status request is not evidence that all turns stopped.
        if (active != null) {
            running.removeAll { onScope(it) }
            running.addAll(active.keys.filter { onScope(it) })
        }
        val current = list.filter { onScope(it.id) }
        val previous = if (!snapshot.complete) conversationCatalog.nativeRows else conversationCatalog.nativeRows.filterNot { onScope(it.id) }
        val merged = (current + previous).distinctBy { it.id }
        val listedIds = current.mapTo(HashSet()) { it.id }
        created.addAll(listedIds)
        conversationCatalog.localRows.keys.removeAll(listedIds)
        conversationCatalog.publish(merged)
        if (scope.native) historyReads.record(scope, startedAt)
    }
}

// Reuse the detail and active-status response already read by reload.
internal fun OpenCodeChatBackend.updateSessionSummary(id: String, session: JsonObject?, active: JsonObject,
    scope: OpenCodeBridgeClient.McpLocation): Boolean {
    if (session == null || session.str("id") != id ||
        (scope.native && client.sessionRuntimeId(id) != scope.runtimeId)) return false
    val summary = conversationOf(session, active) ?: return false
    created.add(id)
    conversationCatalog.acknowledge(summary)
    return true
}

internal fun OpenCodeChatBackend.conversationOf(s: JsonObject, active: JsonObject?): Conversation? {
    val id = s.str("id") ?: return null
    val dir = s.o("location").str("directory").orEmpty()
    return Conversation(
        id = id,
        title = s.str("title")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() } ?: "New Chat",
        modelId = OpenCodeTranscript.modelRef(s.o("model")).orEmpty(),
        sessionId = id,
        createdAt = s.o("time").long("created") ?: 0L,
        updatedAt = s.o("time").long("updated") ?: 0L,
        isRunning = active?.containsKey(id) == true,
        workspaceUri = if (dir.isBlank()) "" else "file://$dir",
        parentConversationId = s.str("parentID")?.takeIf { it.isNotBlank() },
        // a sub-agent session is named after its task; the agent that ran it (e.g. "explore") labels it
        subagentRole = s.str("parentID")?.takeIf { it.isNotBlank() }?.let { s.str("title")?.takeIf { t -> t.isNotBlank() } ?: s.str("agent") },
        subagentTypeName = s.str("parentID")?.takeIf { it.isNotBlank() }?.let { s.str("agent") },
        agent = AgentKind.OPENCODE,
        archived = s.o("time").long("archived") != null
    )
}

/** Resolve a native descendant even if its creation event preceded the session directory refresh. */
internal suspend fun OpenCodeChatBackend.findInteractionChild(root: String, childId: String,
    scope: OpenCodeBridgeClient.McpLocation): Conversation? {
    var id = childId
    var child: Conversation? = null
    val seen = mutableSetOf<String>()
    while (id != root && seen.add(id)) {
        val existing = conversationCatalog.nativeRows.firstOrNull {
            it.id == id && (!scope.native || client.sessionRuntimeId(id) == scope.runtimeId)
        }
        val session = existing ?: client.get("/session/$id", scope).getOrNull().obj().o("data")
            ?.let { native -> conversationOf(native, null) } ?: return null
        if (child == null) child = session
        id = session.parentConversationId ?: return null
    }
    return child?.takeIf { id == root }
}

internal suspend fun OpenCodeChatBackend.refreshChildInteraction(root: String, childId: String,
    scope: OpenCodeBridgeClient.McpLocation) {
    if (root == childId || !isCurrentNativeSession(root) || !ownsFocusedSession(scope)) return
    val child = findInteractionChild(root, childId, scope) ?: return
    val (permissions, forms) = coroutineScope {
        val permissionRead = async { client.get("/session/$childId/permission", scope).getOrNull().obj().a("data") }
        val formRead = async { client.get("/session/$childId/form", scope).getOrNull().obj().a("data") }
        permissionRead.await() to formRead.await()
    }
    if (!isCurrentNativeSession(root) || !ownsFocusedSession(scope)) return
    try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return }
    if (!isCurrentNativeSession(root)) return
    val old = _childInteractions.value.firstOrNull { it.parentId == root && it.sessionId == childId }
    val approval = permissions?.isNotEmpty() ?: old?.needsApproval ?: false
    val input = forms?.any { it.obj().o("state").str("status")?.let { status -> status == "pending" } ?: true }
        ?: old?.needsInput ?: false
    val others = _childInteractions.value.filter { it.parentId == root && it.sessionId != childId }
    _childInteractions.value = if (approval || input) others + ChildInteraction(root, childId, child.title, approval, input) else others
    if (conversationCatalog.nativeRows.none { it.id == childId }) conversationCatalog.publish(conversationCatalog.nativeRows + child)
}

/** A new child can be linked by its tool event before the next history inventory. */
internal suspend fun OpenCodeChatBackend.discoverNativeChildImpl(parentId: String, childId: String): Result<Unit> = withContext(worker) {
    runCatching {
        val scope = client.mcpLocation(null, parentId)
        val session = client.get("/session/$childId", scope).getOrThrow().obj().o("data")
        check(session?.str("parentID") == parentId && session.str("id") == childId) {
            "无法确认子 Agent 所属会话。"
        }
        val active = client.get("/session/active", scope).getOrNull().obj().o("data")
        client.verifyLocation(scope)
        if (active != null) {
            if (childId in active) running.add(childId) else running.remove(childId)
        }
        check(updateSessionSummary(childId, session, active ?: JsonObject(emptyMap()), scope))
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

/**
 * Watches the open chat's turn while it waits for the model: some providers (e.g. a busy NVIDIA NIM model) never
 * answer promptly. Silence is an observation, not proof of failure. The app
 * reports waiting but only the CLI or an explicit user stop ends execution.
 */
internal fun OpenCodeChatBackend.startWatchdog() {
    if (watchdogJob?.isActive == true) return
    watchdogJob = backendScope.launch(worker) {
        var noticeShown = false
        var lastReconcileAt = 0L
        while (isActive && transcript.isTurnActive) {
            delay(5_000)
            val id = attachedId ?: break
            if (!transcript.isTurnActive) break
            val now = System.currentTimeMillis()
            val quiet = now - lastActivityAt
            if (quiet >= STALL_NOTICE_MS && id in created && now - lastReconcileAt >= 15_000L) {
                lastReconcileAt = now
                val started = turnStartedAt
                val scope = client.activeLocations().firstOrNull { ownsFocusedSession(it) }
                if (scope != null) {
                    val active = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                        client.get("/session/active", scope).getOrNull().obj().o("data")
                    }
                    val locationValid = try {
                        client.verifyLocation(scope)
                        true
                    } catch (_: OpenCodeLocationChangedException) {
                        false
                    }
                    if (locationValid && active != null && !active.containsKey(id) &&
                        attachedId == id && transcript.isTurnActive && turnStartedAt == started
                    ) {
                        if (running.remove(id)) conversationCatalog.publish()
                        transcript.apply("session.idle", JsonObject(emptyMap()))
                        emitNow()
                        onTurnFinished()
                        if (!reload(id, scope, recentOnly = true)) {
                            reload(id, scope)
                        }
                        break
                    }
                }
            }
            if (attachedId != id || !transcript.isTurnActive) break
            if (!transcript.isWaitingOnModel) {
                if (noticeShown) {
                    if (transcript.retries == 0) transcript.setNotice(null)
                    noticeShown = false
                    emitNow()
                }
                continue
            }
            if (quiet >= STALL_NOTICE_MS) {
                // Preserve the CLI's explicit retry/rate-limit notice.
                if (transcript.retries == 0) {
                    transcript.setNotice("等待模型回答…… ${quiet / 1000} 秒")
                    noticeShown = true
                    emitNow()
                }
            } else if (noticeShown) {
                if (transcript.retries == 0) transcript.setNotice(null)
                noticeShown = false
                emitNow()
            }
        }
    }
}

internal suspend fun OpenCodeChatBackend.withContextMain(block: () -> Unit) = kotlinx.coroutines.withContext(Dispatchers.Main) { block() }

internal suspend fun OpenCodeChatBackend.handleEvent(e: JsonObject, scope: OpenCodeBridgeClient.McpLocation) {
    val type = e.str("type") ?: return
    val d = e.o("data") ?: JsonObject(emptyMap())
    when (type) {
        "mcp.status.changed", "mcp.tools.changed", "mcp.resources.changed" -> {
            if (ownsSettingsOrFocusedSession(scope)) _mcpRevision.value += 1
            return
        }
        "plugin.updated" -> {
            if (ownsSettingsOrFocusedSession(scope)) _nativePluginRevision.value += 1
            return
        }
        "agent.updated", "model.updated", "provider.updated", "integration.updated" -> {
            // These are location-wide inventory events, not session events.
            val settingsOwner = if (scope.native)
                scope.runtimeId == ai.antigem.data.local.RuntimeEnvironments.current(application).id
            else AuthPreferences.isRemoteEndpoint() &&
                scope.base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
            if (settingsOwner) refreshModelCatalog(null, nativeUpdate = true)
            val conversation = store.currentConversation.value
            if (requiresFocusedCatalog(conversation) && ownsFocusedSession(scope) &&
                client.sessionRuntimeId(conversation?.id) == scope.runtimeId) {
                conversation?.id?.let { refreshModelCatalog(it, nativeUpdate = true) }
            }
            return
        }
    }
    val sid = d.str("sessionID") ?: d.o("form").str("sessionID")
    if (sid != null && scope.native) {
        client.rememberSessionRuntime(sid, scope.runtimeId)
        if (client.sessionRuntimeId(sid) != scope.runtimeId) return
    } else if (!ownsFocusedSession(scope)) return
    if (sid != null && sid == attachedId && type.startsWith("session.execution.")) {
        val sequence = e.o("durable").long("seq")
        if (sequence != null && transcript.executionSeq?.let { sequence <= it } == true) return
        if (sequence != null) transcript.executionSeq = sequence
        if (type == "session.execution.started") {
            transcript.executionTurnId = e.str("id")?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString()
        }
    }
    when (type) {
        "server.connected" -> return
        "config.updated" -> { refreshConfig(); return }
        "skill.updated", "command.updated" -> refreshSlashCommands()
        "session.created", "session.deleted", "session.forked" -> scheduleHistoryRefresh(scope)
        "session.archived", "session.unarchived" -> {
            if (sid == null || !conversationCatalog.archive(sid, type == "session.archived")) scheduleHistoryRefresh(scope)
        }
        "session.moved" -> {
            scheduleHistoryRefresh(scope)
            if (sid != null && sid == attachedId) backendScope.launch(worker) { if (attachedId == sid) reload(sid) }
        }
        "session.execution.started", "session.retry.scheduled" -> sid?.let {
            if (running.add(it)) conversationCatalog.publish()
        }
        "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted", "session.idle" ->
            sid?.let { if (running.remove(it)) conversationCatalog.publish() }
        "session.status" -> sid?.let {
            when ((d.o("status") ?: d).str("type")) {
                "busy", "retry" -> if (running.add(it)) conversationCatalog.publish()
                "idle" -> if (running.remove(it)) conversationCatalog.publish()
            }
        }
        "session.renamed" -> {
            val title = d.str("title")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() }
            if (sid != null && title != null) conversationCatalog.rename(sid, title)
        }
        "session.model.selected" -> if (sid != null) {
            OpenCodeTranscript.modelRef(d.o("model"))?.let { model ->
                conversationCatalog.update(sid) { it.copy(modelId = model) }
            }
        }
    }
    if (sid != null && type in TEAM_SESSION_EVENT_TYPES) {
        teamSessionEvents.tryEmit(OpenCodeTeamEvent(sid, type, d))
    }
    if (sid == null || sid != attachedId) {
        val root = attachedId
        if (sid != null && root != null && ownsFocusedSession(scope) &&
            type in setOf("permission.asked", "permission.replied", "form.created", "form.replied", "form.cancelled",
                "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted", "session.idle")) {
            childInteractionRefresh.schedule(Triple(root, sid, scope))
        }
        return
    }
    if (type.startsWith("session.revert.")) {
        revertRefreshJob?.cancel()
        revertRefreshJob = backendScope.launch(worker) {
            delay(180)
            revertLock.withLock {
                if (attachedId == sid) reload(sid)
            }
        }
    }
    if (type.startsWith("session.inbox.") || type == "session.execution.started" ||
        type.startsWith("session.execution.") || type == "session.idle") scheduleInboxRefresh(sid, scope)
    lastActivityAt = System.currentTimeMillis()
    if (type == "session.execution.started") {
        turnStartedAt = System.nanoTime()
        startWatchdog()
    }
    val wasTurnActive = transcript.isTurnActive
    val changed = transcript.apply(type, d, e.long("created") ?: System.currentTimeMillis())
    if (changed && (type == "session.inbox.delivered" || type == "session.inbox.cancelled")) {
        val itemId = d.str("inboxID")
        if (itemId != null) {
            if (_nativeInbox.value.sessionId == sid) {
                _nativeInbox.value = _nativeInbox.value.copy(items = _nativeInbox.value.items.filterNot { it.id == itemId })
            }
            removePendingQueued(sid, itemId)
            publishQueuedMessages()
        }
    }
    // First-turn interactions may arrive before any history reload.
    // The event stream's actual binding, not the currently selected server, owns them.
    if (changed && type == "permission.asked") permissionScope = scope
    if (changed && type == "form.created") formScope = scope
    when (type) {
        "session.compaction.ended" -> if (changed) {
            emitNow()
            refreshPostCompactionContext(sid, scope)
            return
        }
        "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" -> {
            emitNow()
            if (type == "session.execution.succeeded") titleIfMissing(sid)
            onTurnFinished()
            // Only the newest stored page is needed for normal completion.
            val id = sid
            val started = turnStartedAt
            backendScope.launch(worker) {
                delay(400) // Let native storage settle; the live result is already visible.
                if (attachedId != id || transcript.isTurnActive || turnStartedAt != started || !reload(id, scope, recentOnly = true))
                    scheduleHistoryRefresh(scope)
            }
            return
        }
        "session.idle" -> if (changed) {
            emitNow()
            if (wasTurnActive && !transcript.isTurnActive) onTurnFinished()
            return
        }
        "session.status" -> if (changed && (d.o("status") ?: d).str("type") == "idle") {
            emitNow()
            if (wasTurnActive && !transcript.isTurnActive) onTurnFinished()
            return
        }
        "session.model.selected" -> {
            if (publishNativeModelControl(sid, scope, d.o("model"))) nativeControlLane.onNativeModelChange()
        }
        "session.agent.selected", "session.permissions" -> scheduleEffectivePermission(sid, scope)
    }
    if (changed) messagePublisher.schedule()
}

internal fun OpenCodeChatBackend.scheduleHistoryRefresh(scope: OpenCodeBridgeClient.McpLocation) {
    if (loopJob?.isActive == true) historyRefreshQueue.schedule(scope)
}

internal fun OpenCodeChatBackend.scheduleRefresh() = historyPublisher.schedule()

internal fun OpenCodeChatBackend.emitSlowTelemetryNow(id: String? = attachedId) {
    val resolvedId = id ?: return
    lastSlowTelemetryAtMs = System.currentTimeMillis()
    if (transcript.isEmpty) {
        _contextState.value = ai.antigem.domain.model.ContextWindowState.EMPTY
        _sessionUsage.value = ai.antigem.domain.model.SessionUsageSummary.EMPTY
    } else {
        val limits = if (requiresFocusedCatalog(store.currentConversation.value)) focusedCatalogFor(resolvedId)?.limits?.get(_selectedModelId.value)
            else modelLimits[_selectedModelId.value]
        val maxCtx = limits?.effectiveContextTokens
        val threshold = OpenCodeTranscript.computeAutoCompactionThreshold(limits, compactionConfig)
        _contextState.value = transcript.buildContextWindowState(
            maxContextTokens = maxCtx,
            autoCompactionThresholdTokens = threshold
        )
        _sessionUsage.value = transcript.buildSessionUsageSummary(resolvedId)
    }
}

// streaming deltas arrive many times a second: the UI active lane updates at most every 40 ms
internal fun OpenCodeChatBackend.emitNow(forceSlowTelemetry: Boolean = true) {
    val id = attachedId ?: return
    _messages.value = transcript.toChatMessages(id)
    clearPromptRejectionsWithNativeEcho(id)
    _pendingForms.value = transcript.pendingForms.values.filterNot { it.isQuestion }
    _pendingPermissions.value = transcript.pendingPermissions.values.toList()
    val turnActive = transcript.isTurnActive
    _isStreaming.value = turnActive
    _notice.value = when {
        transcript.compacting -> "正在压缩对话…"
        else -> transcript.retryNotice
    }
    _runState.value = transcript.buildRunSnapshot(id)
    val nowMs = System.currentTimeMillis()
    if (forceSlowTelemetry || !turnActive || transcript.isEmpty || nowMs - lastSlowTelemetryAtMs >= 200L) {
        slowTelemetryPublisher.cancel()
        emitSlowTelemetryNow(id)
    } else {
        slowTelemetryPublisher.schedule()
    }
}

private val TEAM_SESSION_EVENT_TYPES = setOf(
    "session.execution.started",
    "session.execution.succeeded",
    "session.execution.failed",
    "session.execution.interrupted",
    "session.idle",
    "permission.asked",
    "form.created",
)
