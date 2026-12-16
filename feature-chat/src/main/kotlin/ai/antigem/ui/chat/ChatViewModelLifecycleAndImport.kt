package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.local.RuntimeEnvironments
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.util.Log
import ai.antigem.ui.chat.ChatViewModel.*

internal fun ChatViewModel.initAcpAndControlObservers() {
    viewModelScope.launch {
        displayRoute.collect { (owner, _, id) ->
            val focused = store.currentConversation.value ?: return@collect
            if (focused.id != id || backendRegistry.ownerOf(focused) != owner) return@collect
            backendRegistry.controlBackend(focused)?.connect(focused.id)
        }
    }
    viewModelScope.launch {
        activeAcp.map { it?.transcript?.conversation }.distinctUntilChanged().collect { conversation ->
            if (conversation != null && store.currentConversation.value?.id == conversation.id) {
                store.currentConversation.value = conversation
            }
        }
    }
    viewModelScope.launch {
        combine(displayRoute, claudePrefs.newChatAgent) { (owner, _, _), draftAgent ->
            val acpDraft = store.currentConversation.value == null &&
                draftAgent == AgentKind.AGY &&
                ai.antigem.data.agent.acp.AcpPreferences.get(getApplication<Application>()).selection(AgentKind.AGY) == "acp"
            owner == AgentBackendRegistry.Owner.ACP || acpDraft
        }.distinctUntilChanged().collect { acpActive ->
            acpBackend.updateForegroundFocus(acpActive)
            if (acpActive) {
                store.currentConversation.value
                    ?.takeIf { backendRegistry.ownerOf(it) == AgentBackendRegistry.Owner.ACP }
                    ?.id?.let(acpBackend::ensureConnected)
            }
        }
    }
}

/**
 * Applies an agent selection: saves it, starts / stops Claude Code in the app, leaves a chat of a disabled
 * agent, and restarts the bridge when its flags change (a disabled agent never runs there).
 */
internal fun ChatViewModel.applyAgentsImpl(agents: Set<AgentKind>) {
    if (agents.isEmpty()) return
    val before = enabledAgents.value
    val firstChoice = !hasChosenAgents.value
    val app = getApplication<Application>()
    val independentAgents = buildSet {
        if (ai.antigem.data.local.RustCodexRuntime.managesLocal(app)) add(AgentKind.CODEX)
        if (ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(app)) add(AgentKind.OPENCODE)
    }
    val onlyIndependentAgentsChanged = !firstChoice &&
        (before - independentAgents) == (agents - independentAgents)
    agentPrefs.setEnabled(agents)
    if (newChatAgent.value !in agents) claudePrefs.setNewChatAgent(if (AgentKind.AGY in agents) AgentKind.AGY else agents.first())
    if (AgentKind.AGY in agents && AgentKind.AGY !in before) agyBackend.start()
    if (AgentKind.CLAUDE in agents) {
        claudeBackend.start()
        claudeAccount.refreshStatus()
    } else {
        claudeBackend.stop()
    }
    if (AgentKind.OPENCODE in agents) openCodeBackend.start() else openCodeBackend.stop()
    if (AgentKind.CODEX in agents) codexBackend.start() else codexBackend.stop()
    if (AgentKind.DSH in agents) {
        dshBackend.start(userInitiated = firstChoice || AgentKind.DSH !in before)
    } else dshBackend.stop(stopLocalEngine = true)
    val cur = store.currentConversation.value
    if (cur == null || (cur.acpProvider == null && cur.agent !in agents)) startNewChat()
    // Local Agent selection is applied to the individual native backends
    // above. Only the Hub needs the shared manager to reconcile its selection.
    // Never stop the Rust host or restart Android for a local Agent toggle.
    if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
        val server = ai.antigem.data.local.LocalServerManager
        if (firstChoice) {
            server.autoStartOnAppLaunch(app)
        } else if (before != agents && ai.antigem.data.local.RuntimeEnvironments.current(app).isInstalled) {
            server.startServer(app)
        }
        return
    }
    if (onlyIndependentAgentsChanged) return
    if (firstChoice) {
        // first launch: the server waited for this choice and now starts with it. If something started it already
        // (with the default agents, i.e. Antigravity only), restart it so the chosen agents run.
        val server = ai.antigem.data.local.LocalServerManager
        val alreadyUp = server.status.value.let {
            it is ai.antigem.data.local.LocalServerStatus.Running || it is ai.antigem.data.local.LocalServerStatus.Starting
        }
        if (alreadyUp && !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
            server.startServer(getApplication(), forceRestart = true)
        } else {
            server.autoStartOnAppLaunch(getApplication())
        }
    } else if (before != agents) {
        // stop the server completely, then restart the app: it starts the server again with the new agents
        viewModelScope.launch {
            _isApplyingAgents.value = true
            runCatching { ai.antigem.data.local.LocalServerManager.stopServerCompletely() }
            val app = getApplication<Application>()
            app.packageManager.getLaunchIntentForPackage(app.packageName)?.component?.let { component ->
                app.startActivity(android.content.Intent.makeRestartActivityTask(component))
            }
            Runtime.getRuntime().exit(0)
        }
    }
}


internal fun ChatViewModel.retryConnectionsImpl() {
    val conversation = store.currentConversation.value
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.PASEO -> paseoBackend.reconnect()
        AgentBackendRegistry.Owner.ACP -> conversation?.id?.let(acpBackend::open)
        AgentBackendRegistry.Owner.NATIVE -> {
            if (isAgyEnabled) agyBackend.retryConnections()
            val remote = AuthPreferences.isRemoteEndpoint()
            val agent = conversation?.agent
            if (isClaudeEnabled && agent == AgentKind.CLAUDE) claudeBackend.retryConnections()
            if (isOpenCodeEnabled && (remote || agent == AgentKind.OPENCODE)) openCodeBackend.retryConnections()
            if (isCodexEnabled && (remote || agent == AgentKind.CODEX)) codexBackend.retryConnections()
            if (isDshEnabled && agent == AgentKind.DSH) dshBackend.retryConnections()
        }
    }
}

private const val FOREGROUND_RECONCILE_MIN_AWAY_MS = 3_000L

internal fun ChatViewModel.onAppBackgroundedImpl() {
    isAppInBackground = true
    if (!isNetworkConnectedState.value) {
        networkInterruptedWhileBackgrounded = true
    }
}

internal fun ChatViewModel.onAppReturnedFromBackgroundImpl(awayMs: Long) {
    isAppInBackground = false
    val networkInterrupted = networkInterruptedWhileBackgrounded || !isNetworkConnectedState.value
    networkInterruptedWhileBackgrounded = false
    if (awayMs < FOREGROUND_RECONCILE_MIN_AWAY_MS && !networkInterrupted) return
    onAppForegroundedImpl(forceReconnect = networkInterrupted)
}

internal fun ChatViewModel.onAppForegroundedImpl(forceReconnect: Boolean = false) {
    if (isAgyEnabled) agyBackend.onAppForegrounded()
    paseoBackend.refreshIfInUse()
    if (isClaudeEnabled) {
        claudeBackend.onAppForegrounded()
        // the CLI may have been installed or signed in from a terminal meanwhile
        if (claudeAccount.state.value != ai.antigem.data.agent.claude.ClaudeStatus.READY) claudeAccount.refreshStatus()
        // back after a while: the login may have expired meanwhile, which `auth status` alone does not notice
        else if (System.currentTimeMillis() - claudeAccount.usageUpdatedAt.value > 30 * 60_000L)
            claudeAccount.refreshUsage(force = true, recheckSignIn = true)
    }
    if (isOpenCodeEnabled) {
        val openCodeHealthyLiveStream = !forceReconnect &&
            openCodeBackend.state.value == ai.antigem.data.agent.opencode.OpenCodeState.READY &&
            (openCodeBackend.isCurrentChatActivelyRunning.value || openCodeBackend.conversations.value.any { it.isRunning })
        if (!openCodeHealthyLiveStream) openCodeBackend.onAppForegrounded()
    }
    if (isCodexEnabled) {
        val codexHealthyLiveStream = !forceReconnect &&
            codexBackend.state.value == ai.antigem.data.agent.codex.CodexState.READY &&
            (codexBackend.isCurrentChatActivelyRunning.value || codexBackend.conversations.value.any { it.isRunning })
        if (!codexHealthyLiveStream) codexBackend.onAppForegrounded()
    }
    if (isDshEnabled) dshBackend.onAppForegrounded()
    store.currentConversation.value?.takeIf { backendRegistry.ownerOf(it) == AgentBackendRegistry.Owner.ACP }
        ?.id?.let(acpBackend::ensureConnected)
}

internal fun ChatViewModel.checkpointKey(conversation: Conversation, message: ChatMessage): String? =
    if (conversation.acpProvider != null) message.checkpointKey else backendRegistry.backendOf(conversation.agent).checkpointKey(message)


/** Existing local owner only: a missing binding must not be displayed as the default runtime. */
internal fun ChatViewModel.workspaceRuntimeIdImpl(conversation: Conversation): String? {
    if (conversation.isCloud || conversation.paseo ||
        AuthPreferences.isRemoteEndpoint()) return null
    val app = getApplication<Application>()
    return when {
        conversation.acpProvider != null -> acpBackend.sessions.value[conversation.id]?.let {
            it.transcript.runtimeId ?: RuntimeEnvironments.LEGACY_TERMUX_RUNTIME_ID
        }
        conversation.agent == AgentKind.CODEX -> codexBackend.nativeRuntimeId(conversation.id)
        conversation.agent == AgentKind.OPENCODE -> openCodeBackend.nativeRuntimeId(conversation.id)
        conversation.agent == AgentKind.CLAUDE -> claudeBackend.nativeRuntimeId(conversation.id)
        conversation.agent == AgentKind.DSH -> dshBackend.nativeRuntimeId(conversation.id)
        else -> agyBackend.nativeRuntimeId(conversation.id)
    }?.takeIf { it.isNotBlank() }
}


internal fun ChatViewModel.checkpointStorage(conversation: Conversation): String? {
    if (conversation.isCloud || conversation.paseo) return null
    val checkpoints = ai.antigem.data.checkpoint.ProjectCheckpoints
    if (AuthPreferences.isRemoteEndpoint()) return checkpoints.storageScope()
    val runtimeId = workspaceRuntimeId(conversation) ?: return null
    return checkpoints.storageScope(runtimeId).takeIf {
        ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(it)
    }
}


internal fun ChatViewModel.buildCheckpointTargetsFlow() = combine(
    store.currentConversation,
    messages.map { list -> list.filter { it.role == MessageRole.USER } }.distinctUntilChanged(),
    ai.antigem.data.checkpoint.ProjectCheckpoints.settings,
    ai.antigem.data.checkpoint.ProjectCheckpoints.changes
) { conv, msgs, _, changes ->
    val storage = conv?.let { checkpointStorage(it) }
    if (conv == null || storage == null) null
    else CheckpointTargets(conv.workspaceUri, buildMap {
        for (message in msgs) {
            if (message.conversationId != conv.id) continue
            checkpointKey(conv, message)?.let { put(message.id, it) }
        }
    }, changes, storage)
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.Eagerly, null)

/** Project checkpoints of the open chat's messages, by message id (empty while checkpoints are off). */

internal fun ChatViewModel.buildMessageCheckpointsFlow(): StateFlow<Map<String, ai.antigem.data.checkpoint.CheckpointSummary>> =
    combine(checkpointTargets, ai.antigem.data.checkpoint.ProjectCheckpoints.byKey) { targets, byKey ->
        if (targets == null || byKey.isEmpty()) emptyMap()
        else buildMap {
            for ((messageId, key) in targets.keysByMessageId) {
                val cp = byKey[ai.antigem.data.checkpoint.ProjectCheckpoints.cacheKey(targets.storage, key)]
                    ?.takeIf { it.storageScope == targets.storage } ?: continue
                put(messageId, cp)
            }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

internal fun ChatViewModel.initCheckpointObservers() {
    // Re-read settings on an actual storage selection change, including remote connections.
    viewModelScope.launch(Dispatchers.IO) {
        val server = ai.antigem.data.local.LocalServerManager
        val selection = runtimeSelection.map {
            ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope()
        }.distinctUntilChanged()
        combine(selection, server.status, server.rustHostStatus) { storage, legacy, rust ->
            Triple(
                storage,
                legacy is ai.antigem.data.local.LocalServerStatus.Running,
                rust is ai.antigem.data.local.LocalServerStatus.Running
            )
        }.distinctUntilChanged().collectLatest { (storage, legacyRunning, rustRunning) ->
            if (!legacyRunning && !rustRunning) return@collectLatest
            // Startup/retirement can finish without changing the HOME identity.
            // Re-read settings instead of leaving automatic snapshots disabled after an early failure.
            ai.antigem.data.checkpoint.ProjectCheckpoints.refreshSettings(storage)
        }
    }
    viewModelScope.launch {
        ai.antigem.data.checkpoint.ProjectCheckpoints.turnFailures.collect { failure ->
            if (failure.chatId == store.currentConversation.value?.id &&
                failure.storage == store.currentConversation.value?.let { checkpointStorage(it) } &&
                failure.message != "检查点 Git 环境不可用") {
                ai.antigem.ui.components.AppToastHelper.showToast("检查点未确认创建：${failure.message}", ai.antigem.ui.components.ChatToastType.ERROR)
            }
        }
    }
    // The open chat is looked up whenever its messages or snapshots change.
    viewModelScope.launch(Dispatchers.Default) {
        checkpointTargets.map { targets ->
            targets?.let {
                CheckpointLookup(it.workspaceUri, it.keysByMessageId.values.toSet(), it.changes, it.storage)
            }
        }.distinctUntilChanged().collectLatest { req ->
            if (req == null) return@collectLatest
            delay(300)
            ai.antigem.data.checkpoint.ProjectCheckpoints.warm(req.workspaceUri, req.storage)
            if (req.keys.isNotEmpty()) ai.antigem.data.checkpoint.ProjectCheckpoints.lookup(req.workspaceUri, req.keys, req.storage)
        }
    }
}

/** Remote hub sign-in: hands the pasted localhost redirect address to the server (see AgyBridgeService.forwardLoginCallback). */
internal fun ChatViewModel.forwardLoginCallbackImpl(url: String, onResult: (Result<String>) -> Unit) {
    viewModelScope.launch {
        val result = ai.antigem.data.remote.AgyBridgeService.instance.forwardLoginCallback(url)
        if (result.isSuccess) agyBackend.onLoginCallbackForwarded()
        onResult(result)
    }
}


internal fun ChatViewModel.isNetworkConnectedImpl(): Boolean {
    return try {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (e: Exception) {
        android.util.Log.e("ChatViewModel", "Error checking network connectivity: ${e.message}", e)
        false
    }
}


internal fun ChatViewModel.initRuntimeAndAgentLifecycle() {
    try {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.registerDefaultNetworkCallback(networkCallback)
    } catch (e: Exception) {
        android.util.Log.w("ChatViewModel", "Could not register network callback: ${e.message}")
    }

    if (isAgyEnabled) agyBackend.start()
    if (isClaudeEnabled) claudeBackend.start()
    if (isOpenCodeEnabled) openCodeBackend.start()
    if (isCodexEnabled) codexBackend.start()
    if (isDshEnabled) dshBackend.start(userInitiated = false)
    // Create the initial chat through the selected backend, not AGY's constructor.
    if (store.currentConversation.value == null) startNewChat()
    claudeAccount.onAccountChanged = {
        claudeBackend.refreshInfo(force = true)
        viewModelScope.launch { claudeBackend.refreshSessions() }
    }
    claudeBackend.onTurnFinished = { refreshClaudeChatAccount() }
    claudeAccount.onFreshUsage = {
        val id = focusedClaudeId(store.currentConversation.value)
        if (id != null && !claudeAccountTarget(id).second) claudeBackend.dropLiveRateLimits()
    }
    claudeConfig.onSettingsChanged = {
        claudeBackend.refreshInfo(force = true)
        claudeBackend.loadChatDefaults()
    }
    // the "/" menus follow skill and plugin changes (Settings → each agent's Skills and Plugins pages)
    claudeConfig.onPluginsChanged = { claudeBackend.refreshInfo(force = true) }
    viewModelScope.launch {
        ai.antigem.data.skills.AgentSkillsClient.changes.collect { agent ->
            when (agent) {
                AgentKind.CLAUDE -> if (isClaudeEnabled) claudeBackend.refreshInfo(force = true)
                AgentKind.CODEX -> if (isCodexEnabled) codexBackend.refreshSkills()
                AgentKind.AGY -> if (isAgyEnabled) ai.antigem.data.remote.SlashCommandsCache.refresh()
                AgentKind.OPENCODE -> if (isOpenCodeEnabled) openCodeBackend.refreshSlashCommands()
                AgentKind.DSH -> if (isDshEnabled) dshBackend.refreshSlashCommands()
            }
        }
    }
    claudeConfig.onCliChanged = {
        claudeAccount.refreshStatus()
        claudeBackend.refreshInfo(force = true)
    }
    if (isClaudeEnabled && focusedClaudeId(store.currentConversation.value) != null) claudeAccount.refreshStatus()
    // Remote Agents still share the legacy bridge. Local Agents recover from
    // the authenticated Rust host, independently of AGY Hub availability.
    val remoteConnection = endpointChanges.distinctUntilChanged()
    viewModelScope.launch {
        var wasOnline: Boolean? = null
        combine(remoteConnection, systemConnectionState) { remote, state ->
            state.isBridgeOnline.takeIf { remote }
        }.distinctUntilChanged().collect { online ->
            if (online == null || !AuthPreferences.isRemoteEndpoint()) {
                wasOnline = null
                return@collect
            }
            if (isOpenCodeEnabled && online && wasOnline == false) openCodeBackend.retryConnections()
            if (isCodexEnabled && online && wasOnline == false) codexBackend.retryConnections()
            if (isClaudeEnabled) {
                if (online && wasOnline == false) {
                    claudeAccount.refreshStatus()
                    claudeBackend.retryConnections()
                }
                if (!online && wasOnline == true) claudeAccount.onBridgeOffline()
            }
            wasOnline = online
        }
    }
    viewModelScope.launch {
        val server = ai.antigem.data.local.LocalServerManager
        var previousGeneration: String? = null
        combine(remoteConnection, server.rustHostStatus) { remote, status ->
            if (remote || status !is ai.antigem.data.local.LocalServerStatus.Running) null
            else server.rustHostConnection().generation
        }.distinctUntilChanged().collect { generation ->
            if (generation == null || AuthPreferences.isRemoteEndpoint()) return@collect
            val connection = server.rustHostConnection()
            if (connection.generation != generation ||
                connection.status !is ai.antigem.data.local.LocalServerStatus.Running) return@collect
            val recovering = previousGeneration != null && previousGeneration != generation
            previousGeneration = generation
            // The initial local Agent connection is requested by the focused
            // backend. A later host replacement only reconnects the open chat.
            val focused = store.currentConversation.value?.takeIf {
                backendRegistry.ownerOf(it) == AgentBackendRegistry.Owner.NATIVE && !it.isCloud
            }
            if (recovering && isOpenCodeEnabled && focused?.agent == AgentKind.OPENCODE &&
                (openCodeBackend.nativeRuntimeId(focused.id) != null || ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(getApplication())))
                openCodeBackend.retryConnections()
            if (recovering && isCodexEnabled && focused?.agent == AgentKind.CODEX &&
                (codexBackend.nativeRuntimeId(focused.id) != null || ai.antigem.data.local.RustCodexRuntime.canRun(getApplication())))
                codexBackend.retryConnections()
            if (isClaudeEnabled) {
                val defaultAvailable = ai.antigem.data.local.RustClaudeRuntime.managesLocal()
                if (defaultAvailable) claudeAccount.refreshStatus()
                // Keep cold startup lightweight: only connect Claude automatically when Claude is focused or recovering.
                if (focused?.agent == AgentKind.CLAUDE && (defaultAvailable || claudeBackend.nativeRuntimeId(focused.id) != null))
                    claudeBackend.retryConnections()
            }
        }
    }
    // Keep process-wide agent activity and pending-approval flags synchronized for AgclioService
    // wake locks and onTrimMemory eviction protection even while the chat UI is off-screen.
    viewModelScope.launch {
        isAnyGenerationOrTaskActive.collect { active ->
            ai.antigem.data.local.RuntimeBindingInventory.setActiveAgentWork(active)
        }
    }
    viewModelScope.launch {
        hasAnyPendingApproval.collect { pending ->
            ai.antigem.data.local.RuntimeBindingInventory.setPendingApprovalsActive(pending)
        }
    }
    // Lightweight single-active-window process pool: retire idle, non-focused local Agent daemons
    // after an idle grace window (3 min) or on severe Android memory-trim pressure when genuinely idle.
    viewModelScope.launch {
        fun canEvictOpenCode(): Boolean =
            backendRegistry.nativeAgentOf(store.currentConversation.value) != AgentKind.OPENCODE &&
                openCodeBackend.conversations.value.none { it.isRunning } &&
                !openCodeBackend.isCurrentChatActivelyRunning.value &&
                openCodeBackend.pendingPermissions.value.isEmpty() &&
                openCodeBackend.pendingForms.value.isEmpty() &&
                openCodeBackend.childInteractions.value.none { it.needsApproval || it.needsInput } &&
                !ai.antigem.data.local.RuntimeBindingInventory.hasActiveOpenCodePty() &&
                acpBackend.sessions.value.values.none { session ->
                    session.transcript.provider.id == "opencode" &&
                        (session.busy || session.generating || session.approvals.isNotEmpty() || session.elicitations.isNotEmpty())
                }

        fun canEvictCodex(): Boolean =
            backendRegistry.nativeAgentOf(store.currentConversation.value) != AgentKind.CODEX &&
                codexBackend.conversations.value.none { it.isRunning } &&
                !codexBackend.isCurrentChatActivelyRunning.value &&
                codexBackend.pendingApprovals.value.isEmpty() &&
                acpBackend.sessions.value.values.none { session ->
                    session.transcript.provider.id == "codex" &&
                        (session.busy || session.generating || session.approvals.isNotEmpty() || session.elicitations.isNotEmpty())
                }

        suspend fun evictIdleBackgroundDaemons() {
            if (AuthPreferences.isRemoteEndpoint()) return
            if (canEvictOpenCode()) {
                ai.antigem.data.local.RustOpenCodeRuntime.stopIdle { canEvictOpenCode() }
                openCodeBackend.markInactiveIfIdle()
            }
            if (canEvictCodex()) {
                ai.antigem.data.local.RustCodexRuntime.stopIdle { canEvictCodex() }
                codexBackend.markInactiveIfIdle()
            }
        }
        launch {
            store.currentConversation
                .map { backendRegistry.nativeAgentOf(it) }
                .distinctUntilChanged()
                .collectLatest { focusedAgent ->
                    if (focusedAgent != null) {
                        ai.antigem.data.agent.AgentPreferences.recordFocusedAgent(getApplication(), focusedAgent)
                    }
                    kotlinx.coroutines.delay(180_000L)
                    evictIdleBackgroundDaemons()
                }
        }
        launch {
            ai.antigem.data.local.LocalAgentLifecycleSignal.trimMemoryEvents.collect { level ->
                val isSevere = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                    level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                if (isSevere && !ai.antigem.data.local.RuntimeBindingInventory.isEvictionProtected()) {
                    evictIdleBackgroundDaemons()
                }
            }
        }
    }
    // A local default changes settings targets, not the ownership of existing sessions.
    viewModelScope.launch {
        runtimeSelection.map { runtime ->
            if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
            else runtime.id
        }.distinctUntilChanged().drop(1).collect {
            if (isCodexEnabled) codexBackend.onDefaultRuntimeChanged()
            if (isOpenCodeEnabled) openCodeBackend.onDefaultRuntimeChanged()
            if (isClaudeEnabled) {
                claudeAccount.refreshStatus()
                launch(Dispatchers.IO) { claudeBackend.refreshSessions() }
            }
        }
    }
    // a chat hit "not logged in": the cached status is stale
    viewModelScope.launch {
        claudeBackend.needsLogin.filter { it }.collect {
            if (isClaudeEnabled) refreshClaudeChatAccount()
        }
    }
    viewModelScope.launch {
        focusedClaudeAccount.collect { target ->
            if (target == null || !isClaudeEnabled) claudeAccount.clearSessionAccount()
            else refreshClaudeChatAccountForTarget(target)
        }
    }
    // models and slash commands could not load before Claude was reachable and signed in
    viewModelScope.launch {
        claudeAccount.state.map { it == ai.antigem.data.agent.claude.ClaudeStatus.READY }.distinctUntilChanged().filter { it }
            .collect { if (isClaudeEnabled) claudeBackend.refreshInfo(force = false) }
    }

    viewModelScope.launch {
        authPreferences.userEmail.collect { _userEmail.value = it }
    }

    paseoBackend.onDraftPromoted = { draftId, formalId ->
        draftStore.promote(draftId, formalId)
        _conversationAttachments.remove(draftId)?.let { _conversationAttachments[formalId] = it }
    }

}


internal fun ChatViewModel.loadSharedConversationFromUriImpl(context: Context, uri: Uri) {
    sharedConversationLoadJob?.cancel()
    _isSharedConversationLoading.value = true
    sharedConversationLoadJob = viewModelScope.launch(Dispatchers.IO) {
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes != null && bytes.isNotEmpty()) {
                // The restore is done by the local server (bridge) alone, but at app launch it may not be up yet:
                // retry while it is unreachable. An HTTP answer (e.g. not an archive) is final.
                var restoreRes = agyBridgeService.restoreConversationArchive(bytes)
                val giveUpAt = System.currentTimeMillis() + 60_000
                var told = false
                while (restoreRes.isFailure && restoreRes.exceptionOrNull()?.message?.startsWith("HTTP ") != true &&
                    System.currentTimeMillis() < giveUpAt && isActive
                ) {
                    if (!told) {
                        told = true
                        withContext(Dispatchers.Main) {
                            ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_waiting_for_the_local_server_to_restore), ai.antigem.ui.components.ChatToastType.INFO)
                        }
                    }
                    delay(1_500)
                    restoreRes = agyBridgeService.restoreConversationArchive(bytes)
                }
                if (restoreRes.isSuccess) {
                    val restored = restoreRes.getOrThrow()
                    if (!isActive) return@launch
                    val newConv = ai.antigem.domain.model.Conversation(
                        id = restored.id,
                        title = restored.title,
                        updatedAt = System.currentTimeMillis(),
                        createdAt = System.currentTimeMillis(),
                        stepCount = restored.stepsCount
                    )
                    _conversations.value = listOf(newConv) + _conversations.value.filter { it.id != restored.id }
                    val hubReady = systemConnectionState.value.isReady
                    withContext(Dispatchers.Main) {
                        ai.antigem.ui.components.AppToastHelper.showToast(
                            if (hubReady) getApplication<Application>().getString(R.string.main_ui_chat_restored, restored.title)
                            else getApplication<Application>().getString(R.string.main_ui_chat_restored_it_opens_once_antigravity_has, restored.title),
                            ai.antigem.ui.components.ChatToastType.SUCCESS
                        )
                    }
                    _isSharedConversationLoading.value = false
                    openRestoredWhenAgyReady(restored.id)
                    return@launch
                }

                if (ai.antigem.data.local.AgyNativeConversationArchive.isZip(bytes)) {
                    // A binary archive failure is not a JSONL preview.
                    throw restoreRes.exceptionOrNull() ?: IllegalStateException("Native archive restore failed")
                }
                val parsed = ai.antigem.ui.components.ConversationShareHelper.parseSharedConversation(bytes.inputStream())
                if (!isActive) return@launch
                _sharedConversationPreview.value = parsed
                withContext(Dispatchers.Main) {
                    ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_loaded_shared_chat, parsed.title), ai.antigem.ui.components.ChatToastType.SUCCESS)
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) return@launch
            Log.e("ChatViewModel", "Failed to load shared conversation from uri $uri: ${e.message}", e)
            withContext(Dispatchers.Main) {
                ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_failed_to_load_shared_chat_file), ai.antigem.ui.components.ChatToastType.ERROR)
            }
        } finally {
            _isSharedConversationLoading.value = false
        }
    }
}

/**
 * A restored Antigravity chat can only be shown once the hub is up (its steps come from the hub): open it then.
 * Not if the user opened another existing chat meanwhile (it stays in the list).
 */

internal suspend fun ChatViewModel.openRestoredWhenAgyReady(id: String) {
    val before = store.currentConversation.value?.id
    val ready = withTimeoutOrNull(180_000) { systemConnectionState.first { it.isReady } } != null
    if (!ready) {
        withContext(Dispatchers.Main) {
            ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_antigravity_has_not_started_yet_the_restored), ai.antigem.ui.components.ChatToastType.INFO)
        }
        return
    }
    val now = store.currentConversation.value
    val userMovedOn = now != null && now.id != before && now.title != "New Chat"
    if (userMovedOn) return
    withContext(Dispatchers.Main) { selectConversation(id) }
}


internal fun ChatViewModel.cancelSharedConversationLoadingImpl() {
    sharedConversationLoadJob?.cancel()
    sharedConversationLoadJob = null
    _isSharedConversationLoading.value = false
    _sharedConversationPreview.value = null
}


internal fun ChatViewModel.dismissSharedConversationImpl() {
    _sharedConversationPreview.value = null
}


internal fun ChatViewModel.dismissIncomingMarkdownPreviewImpl() {
    _incomingMarkdownPreview.value = null
}


internal fun ChatViewModel.loadMarkdownFromUriImpl(context: Context, uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
        try {
            var fileName: String? = null
            if (uri.scheme == "content") {
                try {
                    context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIdx != -1) {
                                fileName = cursor.getString(nameIdx)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            val resolvedName = fileName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "document.md"
            val content = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            _incomingMarkdownPreview.value = resolvedName to content
            withContext(Dispatchers.Main) {
                ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_opened, resolvedName), ai.antigem.ui.components.ChatToastType.SUCCESS)
            }
        } catch (e: Exception) {
            Log.e("ChatViewModel", "Failed to load markdown from URI $uri: ${e.message}", e)
            withContext(Dispatchers.Main) {
                ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_failed_to_load_markdown_file), ai.antigem.ui.components.ChatToastType.ERROR)
            }
        }
    }
}


internal fun ChatViewModel.openFileInIdeDirectlyImpl(context: Context, uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
        try {
            var fileName: String? = null
            if (uri.scheme == "content") {
                try {
                    context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIdx != -1) {
                                fileName = cursor.getString(nameIdx)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            val resolvedName = fileName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file.txt"
            val resolvedPath = if (uri.scheme == "file") uri.path ?: resolvedName else uri.toString()
            val content = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

            ai.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(
                path = resolvedPath,
                name = resolvedName,
                content = content,
                isExternal = true
            )
            requestViewMode("IDE")
            withContext(Dispatchers.Main) {
                ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_opened_in_ide, resolvedName), ai.antigem.ui.components.ChatToastType.SUCCESS)
            }
        } catch (e: Exception) {
            Log.e("ChatViewModel", "Failed to open file in IDE from URI $uri: ${e.message}", e)
            withContext(Dispatchers.Main) {
                ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.main_ui_failed_to_open_file_in_ide), ai.antigem.ui.components.ChatToastType.ERROR)
            }
        }
    }
}
