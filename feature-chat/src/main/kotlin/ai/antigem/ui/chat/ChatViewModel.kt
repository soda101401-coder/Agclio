package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.AiModel
import kotlinx.coroutines.flow.first
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.AgyQuotaGroups
import ai.antigem.domain.model.groupModelsByBaseName
import ai.antigem.data.agent.AgentChatOptionsBackend
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import android.util.Log
import java.util.UUID

typealias PendingToolApproval = ai.antigem.domain.model.PendingToolApproval

class ChatViewModel(application: Application) : AndroidViewModel(application), ai.antigem.data.agent.AgentRuntimeObservation {

    val authPreferences = AuthPreferences.getInstance(application)
    // Connection and runtime changes are shared by checkpoint and reconnect consumers.
    private val endpointChanges = combine(
        authPreferences.observeRemoteMode(), authPreferences.agyBridgeHttpUrl, authPreferences.agyHubUrl
    ) { _, _, _ -> AuthPreferences.isRemoteEndpoint() }
        .shareIn(viewModelScope, SharingStarted.Lazily, replay = 1)

    private val runtimeSelection = combine(RuntimeEnvironments.observeCurrent(application), endpointChanges) { runtime, _ ->
        runtime
    }.shareIn(viewModelScope, SharingStarted.Lazily, replay = 1)

    private val store = ai.antigem.data.agent.ChatSessionStore()
    private val agentUiHooks = object : ai.antigem.data.agent.AgentUiHooks {
        override fun onChatFocusChanged(conversationId: String) {
            ai.antigem.ui.components.ToolCallExpansionCache.setChat(conversationId)
            ai.antigem.ui.components.CodeBlockExpansionCache.setChat(conversationId)
        }

        override fun onErrorMessage(message: String) {
            ai.antigem.ui.components.AppToastHelper.showToast(message, ai.antigem.ui.components.ChatToastType.ERROR)
        }
    }
    val paseoBackend = ai.antigem.data.agent.paseo.PaseoChatBackend(application, viewModelScope, store,
        retainAttachments = { server, agent, message, attachments ->
            val owner = "paseo:$server:$agent"
            ai.antigem.data.files.AttachedFiles.rememberMessage(application, owner, owner, message, attachments)
        },
        restoreAttachments = { server, agent, message ->
            val owner = "paseo:$server:$agent"
            ai.antigem.data.files.AttachedFiles.restoreMessage(application, owner, owner,
                message, "", emptyList()).second.ifEmpty {
                // Read attachment records written before native message IDs were scoped to the agent.
                ai.antigem.data.files.AttachedFiles.restoreMessage(application, owner, "paseo:$server",
                    message, "", emptyList()).second
            }
        },
        discardAttachments = { attachments ->
            attachments.forEach { ai.antigem.data.files.AttachedFiles.discardLocal(application, it) }
        },
        releaseAttachments = { server, agent, message ->
            val owner = "paseo:$server:$agent"
            ai.antigem.data.files.AttachedFiles.releaseMessageCopies(application, owner, owner, message)
            ai.antigem.data.files.AttachedFiles.releaseMessageCopies(application, owner, "paseo:$server", message)
        })
    val agyBackend: ai.antigem.data.agent.agy.AgyChatBackend = ai.antigem.data.agent.agy.AgyChatBackend(
        application = application,
        backendScope = viewModelScope,
        authPrefs = authPreferences,
        store = store,
        isNetworkConnectedProvider = { isNetworkConnected() },
        onHubOnline = { if (isAgyEnabled) mcpManager.loadMcpServers() },
        uiHooks = agentUiHooks
    )
    val mcpManager = ai.antigem.data.agent.agy.AgyMcpManager(application, viewModelScope, agyBackend.agyHubClient)
    val pluginsManager = ai.antigem.data.agent.agy.AgyPluginsManager(viewModelScope, agyBackend.agyHubClient, store, mcpManager)
    val securityManager = agyBackend.securityManager
    private val agyHubClient get() = agyBackend.agyHubClient
    private val agyBridgeService get() = agyBackend.agyBridgeService

    // ==================== AGENT ROUTING (Antigravity / Claude Code) ====================

    val claudePrefs = ai.antigem.data.agent.claude.ClaudePreferences(application)
    private val claudeClient = ai.antigem.data.agent.claude.ClaudeBridgeClient(context = application)
    val claudeBackend = ai.antigem.data.agent.claude.ClaudeChatBackend(application, viewModelScope, store, claudePrefs, claudeClient, agentUiHooks)
    /** Claude account: sign-in state, plan usage, login / logout. */
    val claudeAccount = ai.antigem.data.agent.claude.ClaudeAccountManager(viewModelScope, claudeClient)
    /** Claude configuration: settings.json, permission rules, MCP, plugins, memory, CLI install. */
    val claudeConfig = ai.antigem.data.agent.claude.ClaudeConfigManager(viewModelScope, claudeClient)

    /** OpenCode: one `opencode serve` on the bridge for all its chats (any provider, OpenAI-compatible ones included). */
    private val openCodePrefs = ai.antigem.data.agent.opencode.OpenCodePreferences(application)
    val openCodeBackend = ai.antigem.data.agent.opencode.OpenCodeChatBackend(application, viewModelScope, store, openCodePrefs)

    /** Codex: one `codex app-server` on the bridge for all its chats (OpenAI's Codex CLI, ChatGPT sign-in). */
    private val codexPrefs = ai.antigem.data.agent.codex.CodexPreferences(application)
    val codexBackend = ai.antigem.data.agent.codex.CodexChatBackend(application, viewModelScope, store, codexPrefs)
    /** DeepSeek Harness (dsh web): on-device or remote DSH engine with official DeepSeek Account OAuth login. */
    val dshBackend = ai.antigem.data.agent.dsh.DshChatBackend(application, viewModelScope, store) { conv ->
        if (conv != null) store.currentConversation.value = conv
    }
    private val acpPrefs = ai.antigem.data.agent.acp.AcpPreferences.get(application)
    val acpProviders = acpPrefs.providers
    val acpBackend = ai.antigem.data.agent.acp.AcpChatBackend.get(application)
    private val backendRegistry = AgentBackendRegistry(
        agy = agyBackend,
        claude = claudeBackend,
        openCode = openCodeBackend,
        codex = codexBackend,
        paseo = paseoBackend,
        acp = acpBackend,
        dsh = dshBackend
    )

    internal fun nativeChatOptionsBackend(conversation: Conversation?, draftAgent: AgentKind): ai.antigem.data.agent.AgentChatOptionsBackend? =
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.PASEO -> paseoBackend
            AgentBackendRegistry.Owner.NATIVE -> backendRegistry.backendOf(conversation?.agent ?: draftAgent)
                as? ai.antigem.data.agent.AgentChatOptionsBackend
            else -> null
        }

    // Only the actual display owner and, for negotiated controls, its session ID
    // determine subscriptions. Conversation metadata updates do not change this route.
    private fun routeForDisplay(conversation: Conversation?): Triple<AgentBackendRegistry.Owner, AgentKind?, String?> {
        val owner = backendRegistry.ownerOf(conversation)
        return Triple(
            owner,
            if (owner == AgentBackendRegistry.Owner.NATIVE) backendRegistry.backendOf(conversation?.agent).kind else null,
            conversation?.id?.takeIf { owner == AgentBackendRegistry.Owner.ACP }
        )
    }

    private val displayRoute = store.currentConversation.map(::routeForDisplay)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, routeForDisplay(store.currentConversation.value))

    private val isAcpActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.ACP
    val activeAcp = combine(
        displayRoute.map { (owner, _, id) -> id.takeIf { owner == AgentBackendRegistry.Owner.ACP } }.distinctUntilChanged(),
        acpBackend.sessions,
    ) { id, sessions ->
        id?.let(sessions::get)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Account display follows the selected session rather than the entire ACP catalog.
    val focusedAgyAcpAccount = activeAcp.map { session ->
        session?.takeIf { it.transcript.provider.id == "agy" }?.let {
            Triple(
                it.transcript.conversation.id,
                it.transcript.runtimeId ?: RuntimeEnvironments.LEGACY_TERMUX_RUNTIME_ID,
                acpBackend.sessionAgyAccount(it)
            )
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    // Subscribe when the ACP session actually exists, not just when its conversation id changes.
    val activeChatQuota = activeAcp.map { it?.transcript?.conversation?.id }.distinctUntilChanged().flatMapLatest { id ->
        if (id == null) flowOf(null) else acpBackend.quotas(id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun refreshChatControlQuota() {
        store.currentConversation.value?.let { backendRegistry.controlBackend(it)?.refreshQuotas(it.id) }
    }

    val activeControls: StateFlow<AgentChatControls?> = combine(displayRoute, activeAcp) { route, session ->
        val (owner, _, id) = route
        when (owner) {
            AgentBackendRegistry.Owner.ACP -> id?.takeIf { it == session?.transcript?.conversation?.id }?.let(acpBackend::controls)
            else -> null
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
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
                    ai.antigem.data.agent.acp.AcpPreferences.get(application).selection(AgentKind.AGY) == "acp"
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

    private val isPaseoActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.PASEO

    /** Agent used for new chats, picked on the empty chat screen (remembered). */
    val newChatAgent: StateFlow<AgentKind> = claudePrefs.newChatAgent

    private val agentPrefs = ai.antigem.data.agent.AgentPreferences(application)
    /** Agents the app runs (Antigravity only until the user chooses). */
    val enabledAgents: StateFlow<Set<AgentKind>> = agentPrefs.enabled
    /** The first-launch agent choice was made. */
    val hasChosenAgents: StateFlow<Boolean> = agentPrefs.hasChosen

    private val _isApplyingAgents = MutableStateFlow(false)
    /** The bridge is restarting for a new agent selection. */
    val isApplyingAgents: StateFlow<Boolean> = _isApplyingAgents.asStateFlow()

    private val isAgyEnabled get() = AgentKind.AGY in enabledAgents.value
    private val isClaudeEnabled get() = AgentKind.CLAUDE in enabledAgents.value
    private val isOpenCodeEnabled get() = AgentKind.OPENCODE in enabledAgents.value
    private val isCodexEnabled get() = AgentKind.CODEX in enabledAgents.value
    private val isDshEnabled get() = AgentKind.DSH in enabledAgents.value

    /**
     * Applies an agent selection: saves it, starts / stops Claude Code in the app, leaves a chat of a disabled
     * agent, and restarts the bridge when its flags change (a disabled agent never runs there).
     */
    fun applyAgents(agents: Set<AgentKind>) {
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
        if (AgentKind.DSH in agents) dshBackend.start() else dshBackend.stop(stopLocalEngine = true)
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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> routed(
        native: (AgentChatBackend) -> Flow<T>,
        paseo: Flow<T>? = null,
        acpFallback: T,
        paseoFallback: T = acpFallback,
        acpControls: ((AgentChatControls) -> T)? = null,
        acp: ((ai.antigem.data.agent.acp.AcpChatBackend.SessionState) -> T)? = null,
    ): StateFlow<T> {
        return displayRoute.flatMapLatest { (owner, agent, id) ->
            when {
                owner == AgentBackendRegistry.Owner.ACP -> if (acpControls != null) {
                    activeControls.map { controls ->
                        if (controls != null && controls.conversationId == id) acpControls(controls) else acpFallback
                    }
                } else if (acp != null) {
                    activeAcp.map { session ->
                        if (session != null && session.transcript.conversation.id == id) acp(session) else acpFallback
                    }
                } else flowOf(acpFallback)
                owner == AgentBackendRegistry.Owner.PASEO -> paseo ?: flowOf(paseoFallback)
                else -> native(backendRegistry.backendOf(agent))
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, (native(agyBackend) as? StateFlow<T>)?.value ?: acpFallback)
    }

    private fun conversationFor(id: String): Conversation? =
        backendRegistry.findConversation(id, store.currentConversation.value)

    private fun requireConversation(id: String): Conversation? =
        conversationFor(id) ?: run {
            agentUiHooks.onErrorMessage("会话已不可用，请刷新会话列表。")
            null
        }

    fun setNewChatAgent(agent: AgentKind) {
        claudePrefs.setNewChatAgent(agent)
        if (AgentBackendRegistry.requiresNewChatForAgent(store.currentConversation.value, agent)) {
            startNewChat(agent)
        }
    }

    // ==================== ANTIGRAVITY (AGY) — delegated to data/agent/agy ====================

    override val systemConnectionState = agyBackend.systemConnectionState
    val hasReceivedInitialSync = agyBackend.hasReceivedInitialSync
    val isConversationsLoading = agyBackend.isConversationsLoading
    val artifacts = agyBackend.artifacts
    val pendingApprovals = combine(
        store.currentConversation.map { backendRegistry.nativeAgentOf(it) == AgentKind.AGY }.distinctUntilChanged(),
        agyBackend.pendingApprovals
    ) { focused, pending ->
        if (focused) pending else emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val isStreaming = routed(AgentChatBackend::isStreaming, paseoBackend.isStreaming, acpFallback = false, acp = { it.generating })
    val focusedPaseoUsage = combine(
        store.currentConversation.map { it?.takeIf { conversation -> conversation.paseo }?.id }.distinctUntilChanged(),
        paseoBackend.usage
    ) { id, usage ->
        id?.let { it to usage[it] }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val paseoContextState = focusedPaseoUsage.map { focused ->
        val value = focused?.second
        fun metric(tokens: Long?): ai.antigem.domain.model.MetricValue<Int> =
            tokens?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.let {
                ai.antigem.domain.model.MetricValue.exact(it.toInt())
            } ?: ai.antigem.domain.model.MetricValue.unknown()
        ai.antigem.domain.model.ContextWindowState(
            currentTokens = metric(value?.contextUsed),
            maxContextTokens = metric(value?.contextMax)
        )
    }
    val activeReportedUsage = focusedPaseoUsage.map { focused ->
        focused?.let { (_, value) ->
            ai.antigem.domain.model.ReportedTokenUsage(value?.input, value?.output, value?.cacheRead)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeContextState = routed(
        AgentChatBackend::contextState,
        paseoContextState,
        acpFallback = ai.antigem.domain.model.ContextWindowState.EMPTY,
        acp = { session -> session.contextSnapshot() }
    )
    private val turnQuotaDeltas = MutableStateFlow<Map<String, String>>(emptyMap())
    private val sessionQuotaDeltas = MutableStateFlow<Map<String, String>>(emptyMap())
    private val sessionBaselineQuotas = java.util.concurrent.ConcurrentHashMap<String, List<QuotaWindowUi>>()

    private val rawActiveSessionUsage = routed(AgentChatBackend::sessionUsage, ai.antigem.data.agent.EmptyAgentTelemetry.sessionUsage,
        acpFallback = ai.antigem.domain.model.SessionUsageSummary.EMPTY,
        acp = { session -> session.sessionUsageSnapshot() })

    val activeSessionUsage: StateFlow<ai.antigem.domain.model.SessionUsageSummary> = combine(
        rawActiveSessionUsage,
        store.currentConversation.map { it?.id }.distinctUntilChanged(),
        sessionQuotaDeltas
    ) { summary, convId, deltas ->
        val delta = convId?.let(deltas::get)
        if (delta.isNullOrBlank() || summary.quotaDeltaLabel == delta) summary
        else summary.copy(quotaDeltaLabel = delta)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ai.antigem.domain.model.SessionUsageSummary.EMPTY)

    private val acpRunSnapshots = acpBackend.sessions.map { sessions ->
        sessions.mapValues { (_, session) -> session.runSnapshot() }
    }.distinctUntilChanged()

    override val activeRunStates: StateFlow<Map<String, ai.antigem.domain.model.AgentRunSnapshot>> =
        combine(
            backendRegistry.nativeRunStates(),
            acpRunSnapshots,
            paseoBackend.runStates,
        ) { native, acp, paseo ->
            buildMap {
                native.forEach { snapshot ->
                    if (snapshot.conversationId.isNotBlank()) put(snapshot.conversationId, snapshot)
                }
                putAll(acp)
                putAll(paseo)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val activeRunState = combine(
        store.currentConversation.map { it?.id }.distinctUntilChanged(), activeRunStates
    ) { id, snapshots ->
        id?.let(snapshots::get) ?: ai.antigem.domain.model.AgentRunSnapshot.IDLE
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ai.antigem.domain.model.AgentRunSnapshot.IDLE)

    val chatDisplayPolicy: StateFlow<ai.antigem.domain.model.ChatDisplayPolicy>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.policy

    init {
        ai.antigem.data.preferences.ChatDisplayPrefs.init(application)
    }

    fun updateChatDisplayPolicy(policy: ai.antigem.domain.model.ChatDisplayPolicy) {
        ai.antigem.data.preferences.ChatDisplayPrefs.update(policy)
    }
    private fun chatModels(backend: AgentChatBackend) =
        if (backend.kind == AgentKind.OPENCODE) openCodeBackend.chatAvailableModels else backend.availableModels

    val availableModels = routed(::chatModels, acpFallback = emptyList(), acpControls = { it.models })
    val enabledModels = routed({ if (it.kind == AgentKind.AGY) agyBackend.enabledModels else chatModels(it) },
        acpFallback = emptyList(), acpControls = { it.models })
    val isRefreshingModels = routed({ if (it.kind == AgentKind.OPENCODE) openCodeBackend.chatIsRefreshingModels else it.isRefreshingModels },
        acpFallback = true, paseoFallback = false, acp = { it.connecting })
    val selectedModelId = routed(AgentChatBackend::selectedModelId, acpFallback = "", acpControls = { it.modelId })
    override val currentModelDisplayName: StateFlow<String> = combine(
        availableModels,
        selectedModelId,
        store.currentConversation
    ) { models, selectedId, conv ->
        val matched = models.firstOrNull { it.id == selectedId }
            ?: conv?.modelId?.takeIf { it.isNotBlank() }?.let { mid -> models.firstOrNull { it.id == mid } }
        val modelLabel = matched?.displayName?.takeIf { it.isNotBlank() }
            ?: selectedId.takeIf { it.isNotBlank() }?.substringAfterLast(':')
            ?: conv?.modelId?.takeIf { it.isNotBlank() }?.substringAfterLast(':')
            ?: ""
        val providerLabel = conv?.acpProviderName?.takeIf { it.isNotBlank() }
            ?: conv?.paseoProvider?.takeIf { it.isNotBlank() }
        when {
            modelLabel.isNotBlank() && providerLabel != null && !modelLabel.contains(providerLabel, ignoreCase = true) ->
                "$providerLabel · $modelLabel"
            modelLabel.isNotBlank() -> modelLabel
            providerLabel != null -> providerLabel
            else -> ""
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val preferredModelName = agyBackend.preferredModelName
    /**
     * Claude's plan limits as the model pill's quota: the 5-hour limit, or the weekly one (the user's choice in the
     * model sheet). A model with its own weekly share (Fable) shows the tighter of its share and the all-models limit.
     */
    private fun focusedClaudeId(conversation: Conversation?): String? =
        conversation?.takeIf { backendRegistry.nativeAgentOf(it) == AgentKind.CLAUDE }?.id

    private fun claudeAccountTarget(id: String): Triple<String, Boolean, String?> {
        val runtimeId = claudeBackend.nativeRuntimeId(id)
        return Triple(id, runtimeId != null || claudeBackend.requiresNativeAccount(id), runtimeId)
    }

    private val focusedClaudeAccount = combine(
        store.currentConversation.map(::focusedClaudeId).distinctUntilChanged(),
        claudeBackend.conversations,
        endpointChanges
    ) { id, _, _ ->
        id?.let(::claudeAccountTarget)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val claudeChatUsage = combine(focusedClaudeAccount, claudeAccount.usage, claudeAccount.sessionAccount) { target, defaults, native ->
        if (target == null || !target.second) defaults
        else native?.takeIf { it.sessionId == target.first && it.runtimeId == target.third }?.usage
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun refreshClaudeChatAccount(force: Boolean = false) {
        val id = focusedClaudeId(store.currentConversation.value) ?: return
        refreshClaudeChatAccount(claudeAccountTarget(id), force)
    }

    private fun refreshClaudeChatAccount(target: Triple<String, Boolean, String?>, force: Boolean = false) {
        val (id, requiresNative, runtimeId) = target
        if (focusedClaudeId(store.currentConversation.value) != id) return
        if (requiresNative) {
            if (runtimeId == null) claudeAccount.clearSessionAccount()
            else claudeAccount.refreshSessionAccount(id, runtimeId, force)
        } else {
            claudeAccount.clearSessionAccount()
            if (force) claudeAccount.refreshUsage(force = true, recheckSignIn = true)
            else claudeAccount.refreshStatus()
        }
    }

    private val claudeQuotas: Flow<List<ModelQuota>> =
        combine(
            claudeBackend.selectedModelId,
            claudeBackend.rateLimits,
            claudeChatUsage,
            ai.antigem.domain.model.ModelGroupPrefs.overrides(ai.antigem.domain.model.QuotaAgent.CLAUDE),
            ai.antigem.domain.model.ModelGroupPrefs.pillWindow(ai.antigem.domain.model.QuotaAgent.CLAUDE)
        ) { modelId, live, usage, overrides, pill ->
            // plan limits belong to Claude's own models; a custom provider's model has none
            if (ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(modelId).isNotEmpty()) return@combine emptyList()
            val groups = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groups(usage, live)
            val group = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groupOf(modelId, claudeBackend.modelLabel(modelId), groups, overrides)
            listOfNotNull(group?.toModelQuota(modelId, pill))
        }
    /** Codex's plan limits as the model pill's quota (the account's limits apply to every model). */
    private val codexQuotas: Flow<List<ModelQuota>> = combine(codexBackend.selectedModelId, codexBackend.chatRateLimits) { modelId, limits ->
        val primary = limits?.primary ?: return@combine emptyList()
        fun countdown(resetsAt: Long?): String? = resetsAt?.let { s ->
            val left = s * 1000 - System.currentTimeMillis()
            when {
                left <= 0 -> "now"
                left >= 48 * 3_600_000L -> "${left / 86_400_000L}d"
                left >= 3_600_000L -> "${left / 3_600_000L}h ${(left % 3_600_000L) / 60_000L}m"
                else -> "${left / 60_000L}m"
            }
        }
        val secondary = limits.secondary
        listOf(
            ModelQuota(
                modelId = modelId,
                remainingFraction = (1f - (primary.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f),
                usedPercentage = "${primary.usedPercent.toInt()}%",
                resetCountdown = countdown(primary.resetsAt),
                weeklyRemainingFraction = secondary?.let { (1f - (it.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f) },
                weeklyUsedPercentage = secondary?.let { "${it.usedPercent.toInt()}%" },
                weeklyResetCountdown = secondary?.let { countdown(it.resetsAt) }
            )
        )
    }
    val quotas = routed({ backend -> when (backend.kind) {
        AgentKind.AGY -> agyBackend.quotas
        AgentKind.CLAUDE -> claudeQuotas
        AgentKind.OPENCODE, AgentKind.DSH -> flowOf(emptyList<ModelQuota>())
        AgentKind.CODEX -> codexQuotas
    } }, acpFallback = emptyList())
    val quotaSummary = agyBackend.quotaSummary

    /** On-demand presentation of existing quota state; opening a panel does not create a persistent subscription. */
    internal fun observeNativeComposerQuota(backend: AgentChatOptionsBackend, model: AiModel): Flow<List<QuotaWindowUi>> {
        ModelGroupPrefs.init(getApplication<Application>())
        return when (backend) {
            claudeBackend -> if (ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(model.id).isNotEmpty()) {
                flowOf(emptyList())
            } else combine(claudeBackend.rateLimits, claudeChatUsage, ModelGroupPrefs.overrides(QuotaAgent.CLAUDE)) { limits, usage, overrides ->
                val groups = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groups(usage, limits)
                ai.antigem.data.agent.claude.ClaudeQuotaGroups.groupOf(model.id, model.displayName, groups, overrides)
                    ?.headerWindows.orEmpty()
            }
            codexBackend -> codexBackend.chatRateLimits.map { ai.antigem.ui.codex.codexQuotaWindows(it) }
            agyBackend -> combine(agyBackend.enabledModels, agyBackend.quotaSummary, agyBackend.quotas,
                ModelGroupPrefs.overrides(QuotaAgent.AGY)) { models, summary, quotas, overrides ->
                val quotaModel = groupModelsByBaseName(models).firstOrNull { family ->
                    family.variants.any { it.model.id == model.id }
                }?.variants?.firstOrNull()?.model ?: models.firstOrNull { it.id == model.id } ?: model
                val windows = AgyQuotaGroups.groupOf(quotaModel, AgyQuotaGroups.groups(summary), overrides)
                    ?.headerWindows.orEmpty()
                windows.ifEmpty {
                    val quota = quotas.firstOrNull { it.modelId == model.id }
                    buildList {
                        quota?.remainingFraction?.let { fraction ->
                            add(QuotaWindowUi("5 小时", fraction, resetIso = quota.resetTime, countdown = quota.resetCountdown))
                        }
                        quota?.weeklyRemainingFraction?.let { fraction ->
                            add(QuotaWindowUi("7 天", fraction, countdown = quota.weeklyResetCountdown))
                        }
                    }
                }
            }
            else -> flowOf(emptyList())
        }
    }

    internal fun observeNativeComposerBalance(backend: AgentChatOptionsBackend): Flow<ComposerBalanceUi?> {
        if (backend !== dshBackend) return flowOf(null)
        return dshBackend.accountState.map { state ->
            if (!state.signedIn) return@map null
            // The account page and composer use the same engine-provided links.
            val actions = ComposerBalanceUi(
                totalText = null,
                topUpUrl = state.links?.topUpUrl?.takeIf { it.isNotBlank() },
                usageUrl = state.links?.usageUrl?.takeIf { it.isNotBlank() }
            )
            val balance = state.balance ?: return@map actions
            val all = balance.recharge + balance.bonus
            if (all.isEmpty()) return@map actions
            val primaryCurrency = all.firstOrNull {
                it.currency.equals("CNY", ignoreCase = true) || it.currency.equals("RMB", ignoreCase = true)
            }?.currency?.uppercase(java.util.Locale.US) ?: all.first().currency.uppercase(java.util.Locale.US)
            val total = all.filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
                .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return@map actions }
            val formatted = when (primaryCurrency) {
                "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.2f", total)
                "USD" -> String.format(java.util.Locale.US, "$%.2f", total)
                else -> String.format(java.util.Locale.US, "%.2f %s", total, primaryCurrency)
            }
            actions.copy(totalText = formatted, isLow = total < 5.0)
        }
    }

    private fun observeQuotaTurnConsumption() {
        viewModelScope.launch {
            var wasStreaming = false
            var pendingBefore: List<QuotaWindowUi>? = null
            var pendingBackend: AgentChatOptionsBackend? = null
            var pendingConvId: String? = null
            var pendingModel: AiModel? = null

            isStreaming.collect { streaming ->
                val conv = store.currentConversation.value
                val backend = nativeChatOptionsBackend(conv, newChatAgent.value)
                val isQuotaBackend = backend === codexBackend || backend === claudeBackend || backend === agyBackend
                val currentModelId = selectedModelId.value.ifBlank { conv?.modelId.orEmpty() }
                val currentModel = availableModels.value.firstOrNull { it.id == currentModelId }
                    ?: AiModel(id = currentModelId, displayName = currentModelId, family = ModelFamily.OTHER)

                if (!wasStreaming && streaming && isQuotaBackend && backend != null && conv != null && conv.id.isNotBlank()) {
                    val before = runCatching { observeNativeComposerQuota(backend, currentModel).first() }.getOrNull().orEmpty()
                    if (before.isNotEmpty()) {
                        pendingBefore = before
                        pendingBackend = backend
                        pendingConvId = conv.id
                        pendingModel = currentModel
                        sessionBaselineQuotas.putIfAbsent(conv.id, before)
                    }
                } else if (wasStreaming && !streaming && pendingBackend != null && pendingConvId != null && pendingModel != null) {
                    val b = pendingBackend!!
                    val cid = pendingConvId!!
                    val m = pendingModel!!
                    val before = pendingBefore.orEmpty()
                    pendingBefore = null
                    pendingBackend = null
                    pendingConvId = null
                    pendingModel = null
                    val lastAssistantId = rawMessages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
                    viewModelScope.launch {
                        runCatching { refreshNativeComposerQuota(b, cid, m.id) }
                        delay(700L)
                        val after = runCatching { observeNativeComposerQuota(b, m).first() }.getOrNull().orEmpty()
                        if (after.isEmpty()) return@launch
                        formatQuotaDelta(before, after)?.let { turnDelta ->
                            val targetId = lastAssistantId ?: rawMessages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
                            if (!targetId.isNullOrBlank()) {
                                turnQuotaDeltas.update { it + (targetId to turnDelta) }
                            }
                        }
                        sessionBaselineQuotas[cid]?.let { baseline ->
                            formatQuotaDelta(baseline, after)?.let { sessionDelta ->
                                sessionQuotaDeltas.update { it + (cid to sessionDelta) }
                            }
                        }
                    }
                }
                wasStreaming = streaming
            }
        }
    }

    private fun formatQuotaDelta(before: List<QuotaWindowUi>, after: List<QuotaWindowUi>): String? {
        if (before.isEmpty() || after.isEmpty()) return null
        val beforeByLabel = before.associateBy { it.label }
        val drops = after.mapNotNull { afterWin ->
            val prev = beforeByLabel[afterWin.label] ?: return@mapNotNull null
            val dropPct = (prev.remaining - afterWin.remaining) * 100f
            if (dropPct < 0.05f) return@mapNotNull null
            val formatted = if (dropPct >= 1f && kotlin.math.abs(dropPct - kotlin.math.round(dropPct)) < 0.05f) {
                "-${kotlin.math.round(dropPct).toInt()}%"
            } else {
                String.format(java.util.Locale.US, "-%.1f%%", dropPct)
            }
            "${afterWin.label} $formatted"
        }
        return drops.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    internal fun isFocusedNativeOptionsBackend(backend: AgentChatOptionsBackend, conversationId: String?): Boolean {
        val conversation = store.currentConversation.value
        return conversation?.id == conversationId &&
            nativeChatOptionsBackend(conversation, newChatAgent.value) === backend
    }

    internal data class NativeComposerBinding(
        val backend: AgentChatOptionsBackend,
        val conversationId: String?,
        val modelId: String,
        val scope: Any,
    )
    internal data class NativeComposerKey(val binding: NativeComposerBinding, val optionId: String)

    private val _confirmedComposerChoices = MutableStateFlow<Map<NativeComposerKey, ConfirmedComposerChoice>>(emptyMap())
    internal val confirmedComposerChoices = _confirmedComposerChoices.asStateFlow()
    private val visibleComposerBindings = mutableSetOf<NativeComposerBinding>()

    internal fun attachConfirmedComposer(binding: NativeComposerBinding) {
        visibleComposerBindings.add(binding)
    }

    internal fun detachConfirmedComposer(binding: NativeComposerBinding) {
        visibleComposerBindings.remove(binding)
        _confirmedComposerChoices.update { all ->
            all.filterNot { (key, pending) -> key.binding == binding && pending.inFlight == null }
        }
    }

    internal fun nativeComposerBinding(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String): NativeComposerBinding? {
        if (!isFocusedNativeOptionsBackend(backend, conversationId)) return null
        if ((backend as? AgentChatBackend)?.selectedModelId?.value != modelId) return null
        val scope = backend.confirmedChatOptionsScope() ?: return null
        return NativeComposerBinding(backend, conversationId, modelId, scope)
    }

    // Owned by the chat, not a popover. All releases and completion callbacks are reduced on Main.
    internal fun selectConfirmedComposerChoice(binding: NativeComposerBinding, option: ai.antigem.data.agent.AgentControl, choice: String) {
        if (nativeComposerBinding(binding.backend, binding.conversationId, binding.modelId) != binding) return
        val key = NativeComposerKey(binding, option.id)
        val previous = _confirmedComposerChoices.value[key]
        if (previous?.target == choice) return
        val securityScope = when (option.semantic) {
            ai.antigem.data.agent.AgentControlCategory.PERMISSION,
            ai.antigem.data.agent.AgentControlCategory.REVIEW -> option.scope
            else -> null
        }
        val next = previous?.select(choice) ?: ConfirmedComposerChoice(choice, choice, securityScope)
        _confirmedComposerChoices.update { it + (key to next) }
        if (previous?.inFlight == null) submitConfirmedComposerChoice(key, choice)
    }

    private fun submitConfirmedComposerChoice(key: NativeComposerKey, choice: String) {
        val binding = key.binding
        if (nativeComposerBinding(binding.backend, binding.conversationId, binding.modelId) != binding) {
            _confirmedComposerChoices.update { it - key }
            return
        }
        binding.backend.selectConfirmedChatOption(binding.conversationId, binding.modelId, key.optionId, choice) { accepted ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                val current = _confirmedComposerChoices.value[key] ?: return@launch
                if (current.inFlight != choice) return@launch
                val next = current.complete(choice, accepted)
                if (nativeComposerBinding(binding.backend, binding.conversationId, binding.modelId) != binding) {
                    _confirmedComposerChoices.update { it - key }
                    return@launch
                }
                _confirmedComposerChoices.update {
                    if (next == null || (next.inFlight == null && binding !in visibleComposerBindings)) it - key
                    else it + (key to next)
                }
                if (next?.inFlight != null) submitConfirmedComposerChoice(key, next.inFlight)
            }
        }
    }

    internal fun observeConfirmedComposerChoices(binding: NativeComposerBinding, options: List<ai.antigem.data.agent.AgentControl>) {
        _confirmedComposerChoices.update { all ->
            all.filterNot { (key, pending) ->
                (key.binding.backend === binding.backend && key.binding != binding && pending.inFlight == null) ||
                    (key.binding == binding && options.any { option ->
                        option.id == key.optionId && pending.observe(option.selectedId) == null
                    })
            }
        }
    }

    internal suspend fun refreshNativeComposerQuota(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String) {
        if (!isFocusedNativeOptionsBackend(backend, conversationId)) return
        when (backend) {
            claudeBackend -> if (ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(modelId).isEmpty()) refreshClaudeChatAccount()
            codexBackend -> {
                if (codexBackend.availableModels.value.isEmpty()) codexBackend.refreshModels()
                if (conversationId != null && codexBackend.nativeRuntimeId(conversationId) != null)
                    codexBackend.refreshFocusedNativeAccount(conversationId)
                else codexBackend.refreshRateLimits()
            }
            agyBackend -> agyBackend.refreshQuotas(force = true, showToastFeedback = false)
            dshBackend -> dshBackend.refreshBalance()
        }
    }
    val isLoadingConversation = routed(AgentChatBackend::isLoadingConversation, acpFallback = true, paseoFallback = false, acp = { it.busy && it.transcript.messages.isEmpty() })
    val bridgeStatusMessage = agyBackend.bridgeStatusMessage
    val isServerOnline = agyBackend.isServerOnline
    val isReconnecting = agyBackend.isReconnecting
    val agyAuthInfo = agyBackend.agyAuthInfo
    val isAuthBusy = agyBackend.isAuthBusy
    val authFeedbackMessage = agyBackend.authFeedbackMessage
    val pendingLoginUrl = agyBackend.pendingLoginUrl
    val agyLoginIssue = agyBackend.agyLoginIssue
    fun onDrawerOpened() = agyBackend.onDrawerOpened()
    fun cancelAgyLogin() = agyBackend.cancelAgyLogin()
    fun checkAgyAuthStatus(userInitiated: Boolean = false) = agyBackend.checkAgyAuthStatus(userInitiated)
    fun loginToAgyHub() = agyBackend.loginToAgyHub()
    fun logoutFromAgyHub() = agyBackend.logoutFromAgyHub()
    val activeInstances = agyBackend.activeInstances
    /**
     * Keeps the screen on while an agent is running.
     */
    // Sidebar and background-work indicators depend on conversation summaries,
    // not on the transcript deltas emitted by each ACP session.
    private val acpConversationSummaries = acpBackend.sessions.map { sessions ->
        sessions.values.map { session ->
            val conversation = session.transcript.conversation
            if (conversation.isRunning == session.busy) conversation else conversation.copy(isRunning = session.busy)
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private fun Flow<List<Conversation>>.hasRunningChat(): Flow<Boolean> =
        map { conversations -> conversations.any { it.isRunning } }.distinctUntilChanged()

    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        agyBackend.isAnyGenerationOrTaskActive,
        claudeBackend.isCurrentChatActivelyRunning,
        openCodeBackend.isCurrentChatActivelyRunning,
        codexBackend.isCurrentChatActivelyRunning,
        claudeBackend.conversations.hasRunningChat(),
        openCodeBackend.conversations.hasRunningChat(),
        codexBackend.conversations.hasRunningChat(),
        paseoBackend.conversations.hasRunningChat(),
        acpConversationSummaries.hasRunningChat(),
    ) { active ->
        active.any { it }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isCurrentChatActivelyRunning = routed({ backend -> when (backend.kind) {
        AgentKind.AGY -> agyBackend.isCurrentChatActivelyRunning
        AgentKind.CLAUDE -> claudeBackend.isCurrentChatActivelyRunning
        AgentKind.OPENCODE, AgentKind.CODEX, AgentKind.DSH -> backend.isStreaming
    } }, paseoBackend.isStreaming, acpFallback = false, acp = { it.busy && !it.connecting })
    override val isCurrentChatStreaming: StateFlow<Boolean> get() = isCurrentChatActivelyRunning
    val isCurrentChatBackgroundActive = routed({ if (it.kind == AgentKind.AGY) agyBackend.isCurrentChatBackgroundActive else flowOf(false) }, acpFallback = false)
    fun terminateInstance(conversationId: String) {
        val conversation = conversationFor(conversationId)
        if (conversation == null) {
            // The AGY instance list also includes native work without a history row.
            if (agyBackend.activeInstances.value.any { it.conversationId == conversationId })
                agyBackend.terminateInstance(conversationId)
            return
        }
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.ACP -> acpBackend.cancel(conversationId)
            AgentBackendRegistry.Owner.PASEO -> paseoBackend.stopAgent(conversationId)
            AgentBackendRegistry.Owner.NATIVE -> if (conversation.agent == AgentKind.AGY)
                agyBackend.terminateInstance(conversationId)
        }
    }
    fun retryConnections() {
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
    fun onAppForegrounded() {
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
        if (isOpenCodeEnabled) openCodeBackend.onAppForegrounded()
        if (isCodexEnabled) codexBackend.onAppForegrounded()
        if (isDshEnabled) dshBackend.onAppForegrounded()
        store.currentConversation.value?.takeIf { backendRegistry.ownerOf(it) == AgentBackendRegistry.Owner.ACP }
            ?.id?.let(acpBackend::ensureConnected)
    }
    fun canChangeWorkingDirectory(conversation: Conversation?): Boolean =
        conversation?.acpProvider != null ||
            (conversation?.agent == AgentKind.CODEX && !conversation.paseo && codexBackend.canChangeWorkingDirectory())

    fun changeWorkingDirectory(conversationId: String, path: String): String? {
        val target = store.currentConversation.value?.takeIf { it.id == conversationId }
            ?: return getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
        return when (backendRegistry.ownerOf(target)) {
            AgentBackendRegistry.Owner.ACP -> acpBackend.changeWorkingDirectory(conversationId, path)
            AgentBackendRegistry.Owner.NATIVE -> if (target.agent == AgentKind.CODEX)
                codexBackend.changeWorkingDirectory(conversationId, path).also { error ->
                    if (error == null && target.id.startsWith("codex-new-")) {
                        val app = getApplication<Application>()
                        val host = RuntimeEnvironments.hostProjectPath(app, path)
                        val root = ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(app)
                        val project = if (host.startsWith(root.absolutePath + "/"))
                            ai.antigem.data.daemon.ProjectItem(java.io.File(host).name, host) else null
                        ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(project)
                    }
                }
            else getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
            else -> getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
        }
    }

    fun onProjectChanged(projectPath: String) {
        applyChatWorkspace(projectPath)
    }

    /** Change only the selected chat, using its owner's existing workspace semantics. */
    private fun applyChatWorkspace(projectPath: String, onError: (String) -> Unit = {}): Boolean {
        val conversation = store.currentConversation.value ?: return false
        val app = getApplication<Application>()
        val desired = RuntimeEnvironments.appWorkspacePath(app, projectPath)
        val owner = backendRegistry.ownerOf(conversation)
        val checkDirectory = owner == AgentBackendRegistry.Owner.NATIVE &&
            (conversation.agent == AgentKind.OPENCODE || conversation.agent == AgentKind.CODEX)
        fun matches(): Boolean = store.currentConversation.value?.let {
            val cwd = it.workingDirectory?.let { raw -> RuntimeEnvironments.appWorkspacePath(app, raw).takeIf { p -> p.isNotEmpty() } }
            val ws = RuntimeEnvironments.appWorkspacePath(app, it.workspaceUri)
            it.id == conversation.id && ws == desired &&
                (!checkDirectory || cwd == null || cwd == desired)
        } == true
        if (matches()) return true
        when (owner) {
            AgentBackendRegistry.Owner.ACP -> return acpBackend.updateWorkspace(conversation.id, projectPath)
            AgentBackendRegistry.Owner.PASEO -> paseoBackend.setDraftProject(projectPath)
            AgentBackendRegistry.Owner.NATIVE -> when (conversation.agent) {
                AgentKind.AGY -> agyBackend.onProjectChanged(projectPath)
                AgentKind.CODEX -> if (codexBackend.canChangeWorkingDirectory()) {
                    codexBackend.updateWorkspace(projectPath)?.let {
                        onError(it)
                        return false
                    }
                } else codexBackend.setWorkspaceOfNewChat(projectPath)
                AgentKind.CLAUDE -> claudeBackend.setWorkspaceOfNewChat(projectPath)
                AgentKind.OPENCODE -> openCodeBackend.setWorkspaceOfNewChat(projectPath)
                AgentKind.DSH -> dshBackend.setWorkspaceOfNewChat(projectPath)
            }
        }
        return matches()
    }

    fun canChangeChatWorkspace(conversation: Conversation?): Boolean {
        if (conversation == null) return true
        return when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.ACP -> acpBackend.canUpdateWorkspace(conversation.id)
            AgentBackendRegistry.Owner.PASEO -> conversation.id.startsWith("paseo-draft:")
            AgentBackendRegistry.Owner.NATIVE -> when (conversation.agent) {
                AgentKind.AGY -> agyBackend.canChangeWorkspace(conversation.id)
                AgentKind.CODEX -> codexBackend.canChangeWorkspace(conversation.id)
                AgentKind.CLAUDE -> claudeBackend.canChangeWorkspace()
                AgentKind.OPENCODE -> openCodeBackend.canChangeWorkspace(conversation.id)
                AgentKind.DSH -> dshBackend.canChangeWorkspace(conversation.id)
            }
        }
    }

    private fun startNewChatInWorkspace(conversation: Conversation, project: ai.antigem.data.daemon.ProjectItem?): Boolean {
        val targetPath = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(
            getApplication(),
            project?.path.orEmpty(),
        )
        val normalizedProject = project?.takeIf { targetPath.isNotBlank() }?.copy(path = targetPath)
        ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(normalizedProject)
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.ACP -> {
                val provider = acpBackend.sessions.value[conversation.id]?.transcript?.provider
                    ?: acpPrefs.provider(conversation.agent)
                startNewChat(conversation.agent, nativeOnly = provider == null, provider = provider)
            }
            AgentBackendRegistry.Owner.PASEO -> startNewChat(conversation.agent, nativeOnly = false)
            AgentBackendRegistry.Owner.NATIVE -> startNewChat(conversation.agent, nativeOnly = true)
        }
        if (store.currentConversation.value?.let { it.paseo != true && it.acpProvider == null && it.agent == AgentKind.AGY } == true) {
            agyBackend.setNewChatCloudProject(null)
        }
        applyChatWorkspace(targetPath) {}
        return true
    }

    /** Publish the active project; bound chats smoothly start a new chat in the chosen workspace instead of blocking. */
    fun selectChatWorkspace(project: ai.antigem.data.daemon.ProjectItem?): Boolean {
        if (store.currentConversation.value == null) startNewChat()
        val conversation = store.currentConversation.value
        val targetPath = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(
            getApplication(),
            project?.path.orEmpty(),
        )
        val normalizedProject = project?.takeIf { targetPath.isNotBlank() }?.copy(path = targetPath)
        if (conversation != null) {
            val currentPath = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(
                getApplication(),
                conversation.workspaceUri,
            )
            if (currentPath == targetPath && !conversation.isCloud) {
                ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(normalizedProject)
                return true
            }
            if (!canChangeChatWorkspace(conversation)) {
                return startNewChatInWorkspace(conversation, normalizedProject)
            }
        }
        if (conversation?.paseo != true && conversation?.acpProvider == null && conversation?.agent == AgentKind.AGY) {
            agyBackend.setNewChatCloudProject(null)
        }
        var failure: String? = null
        if (!applyChatWorkspace(targetPath) { failure = it }) {
            agentUiHooks.onErrorMessage(failure ?: "当前会话的工作区无法切换，请新建会话或使用原生工作目录设置。")
            return false
        }
        ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(normalizedProject)
        return true
    }

    fun startNewChat() {
        startNewChat(newChatAgent.value.takeIf { it in enabledAgents.value }
            ?: if (AgentKind.AGY in enabledAgents.value) AgentKind.AGY else enabledAgents.value.firstOrNull() ?: AgentKind.AGY)
    }

    private fun saveCurrentAttachments() {
        val id = store.currentConversation.value?.id?.takeIf { it.isNotBlank() } ?: return
        val current = _attachments.value
        if (current.isEmpty()) _conversationAttachments.remove(id)
        else _conversationAttachments[id] = current
    }

    private fun restoreAttachmentsFor(conversationId: String?) {
        attachmentFocusVersion++
        attachmentPreparations = 0
        _isUploadingAttachment.value = false
        val restored = conversationId?.takeIf { it.isNotBlank() }?.let { _conversationAttachments.remove(it) }.orEmpty()
        _attachments.value = restored
    }

    /** New chat with [agent] (e.g. `/clear` in a Claude chat), without changing the new-chat default. */
    fun startNewChat(agent: AgentKind) = startNewChat(agent, nativeOnly = false)

    fun startNewAcpChat(provider: ai.antigem.data.agent.acp.AcpProvider) {
        val hostAgent = enabledAgents.value.firstOrNull { it != AgentKind.AGY }
            ?: newChatAgent.value.takeIf { it in enabledAgents.value }
            ?: enabledAgents.value.firstOrNull()
            ?: AgentKind.OPENCODE
        startNewChat(hostAgent, nativeOnly = false, provider = provider)
    }

    fun startCloudChat(projectId: String) {
        startNewChat(AgentKind.AGY, nativeOnly = true)
        agyBackend.setNewChatCloudProject(projectId)
    }

    private fun startNewChat(
        agent: AgentKind,
        nativeOnly: Boolean,
        provider: ai.antigem.data.agent.acp.AcpProvider? = if (nativeOnly) null else acpPrefs.provider(agent),
    ) {
        if (provider != null) acpBackend.executionUnavailable()?.let { agentUiHooks.onErrorMessage(it); return }
        saveCurrentAttachments()
        if (provider != null) {
            val workspace = store.currentConversation.value?.workspaceUri?.takeIf { it.isNotBlank() }
                ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path.orEmpty()
            backendRegistry.detachAllExcept()
            paseoBackend.detach()
            restoreAttachmentsFor(null)
            store.currentConversation.value = acpBackend.create(agent, provider, workspace)
            return
        }
        backendRegistry.detachAllExcept(keep = agent)
        restoreAttachmentsFor(null)
        backendRegistry.backendOf(agent).startNewChat()
    }
    /** Switch an unsent AGY session between native Hub and official ACP (`agy acp`). */
    fun switchAgyProtocol(expectedId: String?, useAcp: Boolean): Boolean {
        val current = store.currentConversation.value
        val isFresh = current?.id == expectedId && current?.paseo != true && current?.isCloud != true &&
            messages.value.isEmpty() && !isCurrentChatActivelyRunning.value &&
            !isLoadingConversation.value && _attachments.value.isEmpty() && !_isUploadingAttachment.value
        if (!isFresh) {
            agentUiHooks.onErrorMessage("请新建会话后切换运行方式。")
            return false
        }
        if (useAcp && ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
            agentUiHooks.onErrorMessage("远程模式下暂不支持切换本机 AGY ACP。")
            return false
        }
        val workspace = current?.workspaceUri?.removePrefix("file://").orEmpty()
        acpPrefs.select(AgentKind.AGY, if (useAcp) "acp" else "")
        claudePrefs.setNewChatAgent(AgentKind.AGY)
        startNewChat(AgentKind.AGY, nativeOnly = !useAcp)
        if (workspace.isNotBlank() && store.currentConversation.value?.paseo != true) {
            onProjectChanged(workspace)
        }
        return true
    }

    /** Select Team before the first send. The configured Paseo daemon owns the actual Agent. */
    suspend fun enterTeamMode(expectedId: String?, agent: AgentKind, modelId: String): Boolean {
        val origin = store.currentConversation.value
        fun reject(message: String): Boolean {
            agentUiHooks.onErrorMessage(message)
            return false
        }
        fun fresh(): Boolean {
            val current = store.currentConversation.value
            return current?.id == expectedId && current?.paseo != true &&
                (current == null || current.title == "New Chat") && current?.isCloud != true &&
                messages.value.isEmpty() && !isCurrentChatActivelyRunning.value &&
                !isLoadingConversation.value && _attachments.value.isEmpty() && !_isUploadingAttachment.value
        }
        if (!fresh()) return reject("请在未发送消息的新会话中选择 Team。")
        if (agent !in enabledAgents.value) return reject("主智能体尚未启用。")
        val providerId = ai.antigem.data.agent.paseo.teamProviderId(agent)
            ?: return reject("当前智能体不支持 Paseo 协作工具。")
        val config = paseoBackend.connectionConfig.value
        val injected = try {
            paseoBackend.prepareTeam(providerId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return reject(error.message ?: "无法验证 Paseo 协作工具。")
        }
        if (!injected) return reject("请在 Paseo 设置中开启「注入 Paseo 工具」。")
        if (!fresh() || !paseoBackend.connected.value || paseoBackend.connectionConfig.value != config)
            return reject("会话或 Paseo 服务已切换，请重试。")
        val liveProvider = paseoBackend.providers.value.firstOrNull { it.id == providerId && it.available }
            ?: return reject("Paseo Provider 已不可用。")
        // Exact IDs only. If the host has a different model catalogue, require explicit selection.
        val matchingModel = liveProvider.models.firstOrNull { it.id == modelId }?.id
        val workspace = if (config.mode == ai.antigem.data.agent.paseo.PaseoConnectionMode.AUTO)
            origin?.workspaceUri?.removePrefix("file://").orEmpty() else ""
        saveCurrentAttachments()
        backendRegistry.detachAllExcept(keep = null)
        restoreAttachmentsFor(null)
        paseoBackend.startNewChat(workspace, providerId, matchingModel)
        claudePrefs.setNewChatAgent(agent)
        return true
    }

    /** Leave an unsent Team draft; an existing daemon session is never migrated or stopped here. */
    fun leaveTeamMode(expectedId: String?, plan: Boolean? = null): Boolean {
        val current = store.currentConversation.value
        if (current == null || current.id != expectedId || !current.paseo ||
            !current.id.startsWith("paseo-draft:") || messages.value.isNotEmpty() ||
            isCurrentChatActivelyRunning.value || _attachments.value.isNotEmpty() || _isUploadingAttachment.value) {
            agentUiHooks.onErrorMessage("请新建会话后切换运行方式。")
            return false
        }
        val agent = ai.antigem.data.agent.paseo.paseoAgentKind(current.paseoProvider)
            ?: return false
        if (agent !in enabledAgents.value) {
            agentUiHooks.onErrorMessage("主智能体尚未启用。")
            return false
        }
        val workspace = current.workspaceUri.takeIf {
            paseoBackend.connectionConfig.value.mode == ai.antigem.data.agent.paseo.PaseoConnectionMode.AUTO
        }.orEmpty().removePrefix("file://")
        claudePrefs.setNewChatAgent(agent)
        startNewChat(agent, nativeOnly = plan != null)
        if (plan != null && agent == AgentKind.CODEX) codexBackend.setPlanMode(plan)
        if (workspace.isNotBlank() && store.currentConversation.value?.paseo != true) onProjectChanged(workspace)
        return store.currentConversation.value?.paseo != true
    }
    fun openOpenCodeChild(parentId: String, childId: String) {
        if (store.currentConversation.value?.id != parentId) return
        val child = openCodeBackend.conversations.value.firstOrNull {
            it.id == childId && it.parentConversationId == parentId
        }
        if (child != null) {
            selectConversation(childId)
            return
        }
        viewModelScope.launch {
            openCodeBackend.discoverNativeChild(parentId, childId)
                .onSuccess {
                    if (store.currentConversation.value?.id == parentId) selectConversation(childId)
                }
                .onFailure {
                    if (store.currentConversation.value?.id == parentId)
                        agentUiHooks.onErrorMessage(it.message ?: "无法打开子 Agent。")
                }
        }
    }

    /** Staged cross-engine handoff (`mode = "continue"`) or `@thread` reference (`mode = "reference"`). */
    data class PendingThreadContext(
        val threadId: String,
        val title: String,
        val sourceAgent: String,
        val mode: String,
        val hiddenBlock: String,
    )

    private val _pendingThreadContexts = MutableStateFlow<List<PendingThreadContext>>(emptyList())
    val pendingThreadContexts: StateFlow<List<PendingThreadContext>> = _pendingThreadContexts.asStateFlow()

    fun removePendingThreadContext(threadId: String) {
        _pendingThreadContexts.update { list -> list.filterNot { it.threadId == threadId } }
    }

    fun clearPendingThreadContexts() {
        _pendingThreadContexts.value = emptyList()
    }

    private fun activeTargetEngineKey(): String {
        val conv = store.currentConversation.value
        val acp = conv?.acpProvider?.takeIf { it.isNotBlank() }
        if (acp != null) return "acp:$acp"
        return (conv?.agent ?: newChatAgent.value).name.lowercase()
    }

    suspend fun attachThreadReference(
        threadId: String,
        title: String,
        sourceAgent: String,
    ): Result<Unit> {
        val target = activeTargetEngineKey()
        val handoff = ai.antigem.data.history.UnifiedConversationStore.handoff(
            id = threadId,
            targetAgent = target,
            mode = "reference",
        ).getOrElse { return Result.failure(it) }
        val hidden = ai.antigem.data.history.UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
            ?: return Result.failure(IllegalStateException("该对话暂无可引用的有效内容。"))
        val item = PendingThreadContext(
            threadId = threadId,
            title = handoff.title.ifBlank { title.ifBlank { "历史对话" } },
            sourceAgent = handoff.sourceAgent.ifBlank { sourceAgent },
            mode = "reference",
            hiddenBlock = hidden,
        )
        _pendingThreadContexts.update { current ->
            current.filterNot { it.threadId == threadId } + item
        }
        return Result.success(Unit)
    }

    suspend fun handoffConversationToEngine(
        conversationId: String,
        title: String,
        sourceAgent: String,
        targetAgent: AgentKind,
        targetAcpProvider: ai.antigem.data.agent.acp.AcpProvider? = null,
    ): Result<Unit> {
        val targetKey = targetAcpProvider?.let { "acp:${it.id}" } ?: targetAgent.name.lowercase()
        var handoffResult = ai.antigem.data.history.UnifiedConversationStore.handoff(
            id = conversationId,
            targetAgent = targetKey,
            mode = "continue",
        )
        if (handoffResult.isFailure) {
            val liveConv = conversations.value.firstOrNull { it.id == conversationId }
                ?: store.currentConversation.value?.takeIf { it.id == conversationId }
            if (liveConv != null && ai.antigem.data.agent.UnifiedHistorySync.mirrorNow(this, liveConv)) {
                handoffResult = ai.antigem.data.history.UnifiedConversationStore.handoff(
                    id = conversationId,
                    targetAgent = targetKey,
                    mode = "continue",
                )
            }
        }
        val handoff = handoffResult.getOrElse { return Result.failure(it) }
        val hidden = ai.antigem.data.history.UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
            ?: return Result.failure(IllegalStateException("该对话暂无可接力的有效内容。"))
        if (targetAcpProvider != null) {
            startNewAcpChat(targetAcpProvider)
        } else {
            startNewChat(targetAgent)
        }
        _pendingThreadContexts.value = listOf(
            PendingThreadContext(
                threadId = conversationId,
                title = handoff.title.ifBlank { title.ifBlank { "历史对话" } },
                sourceAgent = handoff.sourceAgent.ifBlank { sourceAgent },
                mode = "continue",
                hiddenBlock = hidden,
            )
        )
        return Result.success(Unit)
    }

    fun selectConversation(id: String) {
        val target = requireConversation(id) ?: return
        val owner = backendRegistry.ownerOf(target)
        val acpConversation = if (owner == AgentBackendRegistry.Owner.ACP) {
            acpBackend.sessions.value[id]?.transcript?.conversation ?: return
        } else null
        val switching = store.currentConversation.value?.id != id
        if (switching) saveCurrentAttachments()
        when (owner) {
            AgentBackendRegistry.Owner.ACP -> {
                backendRegistry.detachAllExcept()
                paseoBackend.detach()
                store.currentConversation.value = acpConversation
                if (!switching) acpBackend.ensureConnected(id)
            }
            AgentBackendRegistry.Owner.PASEO -> {
                backendRegistry.detachAllExcept(keep = null)
                paseoBackend.selectConversation(id)
            }
            AgentBackendRegistry.Owner.NATIVE -> {
                backendRegistry.detachAllExcept(keep = target.agent)
                backendRegistry.backendOf(target.agent).selectConversation(id)
            }
        }
        if (switching) {
            restoreAttachmentsFor(id)
            clearPendingThreadContexts()
        }
    }
    fun startPersistentStream(conversationId: String) {
        val target = conversationFor(conversationId) ?: return
        if (backendRegistry.ownerOf(target) == AgentBackendRegistry.Owner.NATIVE && target.agent == AgentKind.AGY) {
            agyBackend.startPersistentStream(conversationId)
        }
    }
    fun deleteConversation(id: String) {
        val target = requireConversation(id) ?: return
        val owner = backendRegistry.ownerOf(target)
        if (owner == AgentBackendRegistry.Owner.PASEO) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo 会话由 Daemon 保管；这里不删除其历史记录。", ai.antigem.ui.components.ChatToastType.INFO)
            return
        }
        if (owner == AgentBackendRegistry.Owner.ACP) {
            acpBackend.delete(id) {
                if (discardConversationDraft(id) && isAcpActive) startNewChat()
            }
            return
        }
        backendRegistry.backendOf(target.agent).deleteConversation(id)
        if (discardConversationDraft(id) && isAcpActive) startNewChat()
        // The owning backend releases saved copies after confirming native deletion.
    }
    /** Clear local draft resources after the owning backend accepts deletion. */
    private fun discardConversationDraft(id: String): Boolean {
        draftStore.clear(id)
        _conversationAttachments.remove(id)?.forEach(::discardAttachment)
        if (store.currentConversation.value?.id != id) return false
        val activeAttachments = _attachments.value
        _attachments.value = emptyList()
        activeAttachments.forEach(::discardAttachment)
        return true
    }

    fun forkConversation(id: String) {
        val target = requireConversation(id) ?: return
        val owner = backendRegistry.ownerOf(target)
        if (owner == AgentBackendRegistry.Owner.ACP) {
            if (!acpBackend.canFork(id)) agentUiHooks.onErrorMessage("当前 ACP 尚未开放可安全使用的原生分叉。")
            else acpBackend.fork(id) { created -> selectConversation(created) }
            return
        }
        if (owner == AgentBackendRegistry.Owner.PASEO) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo 会话暂不支持在本地分叉。", ai.antigem.ui.components.ChatToastType.INFO)
            return
        }
        saveCurrentAttachments()
        backendRegistry.detachAllExcept(keep = target.agent)
        restoreAttachmentsFor(null)
        backendRegistry.backendOf(target.agent).forkConversation(id)
    }
    fun draftProtocolChoices(agent: AgentKind) = buildList {
        add(ai.antigem.data.agent.AgentControlChoice("", "原生协议"))
        if (ai.antigem.data.agent.acp.AcpPreferences.builtIn(agent) != null) add(ai.antigem.data.agent.AgentControlChoice("acp", "ACP"))
        for (provider in acpProviders.value.filter { it.enabled }) {
            add(ai.antigem.data.agent.AgentControlChoice(provider.id, provider.name))
        }
    }

    fun reconnectChatControls() {
        store.currentConversation.value?.let { backendRegistry.controlBackend(it)?.connect(it.id) }
    }

    fun selectChatOption(optionId: String, choiceId: String) = selectChatOption(optionId, choiceId, null)

    internal fun selectChatOption(optionId: String, choiceId: String, expectedConversationId: String?) {
        val current = store.currentConversation.value
            ?.takeIf { expectedConversationId == null || it.id == expectedConversationId } ?: return
        val backend = backendRegistry.controlBackend(current) ?: return
        val controls = backend.controls(current.id) ?: return
        if (controls.connection != ai.antigem.data.agent.AgentConnection.READY ||
            controls.options.none { it.id == optionId && it.choices.any { choice -> choice.id == choiceId } }) return
        backend.selectOption(current.id, optionId, choiceId)
    }

    fun answerChatApproval(requestId: String, choiceId: String?) =
        answerChatApproval(store.currentConversation.value?.id, requestId, choiceId)

    internal fun answerChatApproval(conversationId: String?, requestId: String, choiceId: String?) {
        val current = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
        val backend = backendRegistry.controlBackend(current) ?: return
        val request = backend.controls(current.id)?.approval?.takeIf { it.id == requestId } ?: return
        if (choiceId != null && request.choices.none { it.id == choiceId }) return
        backend.answerApproval(current.id, requestId, choiceId)
    }

    fun selectModel(modelId: String) = backendRegistry.selectModel(store.currentConversation.value, modelId)

    internal fun selectModelForConversation(conversationId: String?, modelId: String) {
        val current = store.currentConversation.value
        if (current?.id != conversationId) return
        if (current != null && backendRegistry.ownerOf(current) == AgentBackendRegistry.Owner.ACP) {
            val controls = backendRegistry.controlBackend(current)?.controls(current.id)
                ?.takeIf { it.conversationId == current.id && it.connection == ai.antigem.data.agent.AgentConnection.READY }
                ?: return
            if (controls.models.none { it.id == modelId }) return
        }
        backendRegistry.selectModel(current, modelId)
    }
    private var nativeTerminalOpen = false
    private var terminalBoundary = 0L

    /** Invalidate deferred sends when the interactive terminal takes or releases the UI. */
    fun setNativeTerminalOpen(open: Boolean) {
        if (nativeTerminalOpen != open) {
            nativeTerminalOpen = open
            terminalBoundary++
        }
    }

    private data class SendOrigin(
        val conversationId: String?,
        val agent: AgentKind?,
        val acpProvider: String?,
        val paseo: Boolean,
        val hostKey: String,
        val localRuntimeId: String?,
        val workspaceUri: String?,
        val cloud: Boolean,
        val terminalBoundary: Long,
        val attachmentIds: Set<String>
    ) {
        fun snapshot() = SendOriginSnapshot(conversationId, agent?.name, paseo, hostKey,
            workspaceUri, acpProvider, cloud, terminalBoundary, attachmentIds)
    }

    private fun currentSendOrigin(): SendOrigin {
        val conv = store.currentConversation.value
        val paseo = conv?.paseo == true
        val app = getApplication<Application>()
        val localRuntimeId = if (!paseo && !AuthPreferences.isRemoteEndpoint() && conv?.isCloud != true) {
            val bound = conv?.let {
                when {
                    it.acpProvider != null -> acpBackend.sessions.value[it.id]?.let { session ->
                        session.transcript.runtimeId ?: RuntimeEnvironments.LEGACY_TERMUX_RUNTIME_ID
                    }
                    it.agent == AgentKind.CODEX -> codexBackend.nativeRuntimeId(it.id)
                    it.agent == AgentKind.OPENCODE -> openCodeBackend.nativeRuntimeId(it.id)
                    it.agent == AgentKind.CLAUDE -> runCatching {
                        ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(app, it.id)
                    }.getOrElse { "" } // Ambiguous/unavailable ownership must not become the default.
                    it.agent == AgentKind.DSH -> dshBackend.nativeRuntimeId(it.id)
                    it.agent == AgentKind.AGY -> agyBackend.nativeRuntimeId(it.id)
                    else -> null
                }
            }
            bound ?: RuntimeEnvironments.current(app).id
        } else null
        val hostKey = if (paseo) {
            val cfg = paseoBackend.connectionConfig.value
            "${cfg.mode}:${cfg.endpoint}:${cfg.selection.hostId.orEmpty()}"
        } else {
            val runtimeKey = localRuntimeId ?: "external"
            "${AuthPreferences.currentRemoteMode}:${AuthPreferences.currentHubUrl}:${AuthPreferences.currentBridgeHttpUrl}:$runtimeKey"
        }
        return SendOrigin(
            conversationId = conv?.id,
            agent = conv?.agent,
            acpProvider = conv?.acpProvider,
            paseo = paseo,
            hostKey = hostKey,
            localRuntimeId = localRuntimeId,
            workspaceUri = conv?.workspaceUri,
            cloud = conv?.isCloud == true,
            terminalBoundary = terminalBoundary,
            attachmentIds = _attachments.value.map { it.id }.toSet()
        )
    }

    /**
     * `/plu:` plugin skills and custom slash commands are expanded here, for every agent. Attached files go along as a
     * hidden list of their paths at the end (the agent opens them in place). Sends once copies still running are done.
     *
     * Returns an explicit [SendMessageResult] and invokes [onOutcome] with the terminal result (synchronously when no
     * attachment uploads are pending, or asynchronously once uploads finish).
     */
    fun sendMessage(
        content: String,
        paseoTurnBehavior: String? = null,
        onUndelivered: ((String, String) -> Unit)? = null,
        onOutcome: ((SendMessageResult) -> Unit)? = null
    ): SendMessageResult {
        if (nativeTerminalOpen) {
            agentUiHooks.onErrorMessage("请先结束原生终端交接，再发送消息。")
            return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
        }
        val origin = currentSendOrigin()
        val focus = attachmentFocus()
        val pending = origin.attachmentIds.mapNotNull(uploadJobs::get)
        if (pending.isEmpty() && !_isUploadingAttachment.value) {
            val result = sendNow(content, paseoTurnBehavior, origin, onUndelivered)
            onOutcome?.invoke(result)
            return result
        }
        viewModelScope.launch {
            _isUploadingAttachment.first { !it }
            if (attachmentFocus() == focus) {
                for (job in (pending + origin.attachmentIds.mapNotNull(uploadJobs::get)).distinct()) job.join()
            }
            val now = currentSendOrigin()
            if (attachmentFocus() != focus || nativeTerminalOpen || !origin.snapshot().matchesDestination(now.snapshot())) {
                ai.antigem.ui.components.AppToastHelper.showToast(
                    "会话、运行环境、附件或终端状态已变化，已取消自动发送，请确认后重新发送。",
                    ai.antigem.ui.components.ChatToastType.INFO
                )
                onOutcome?.invoke(SendMessageResult.CANCELLED_ORIGIN_CHANGED)
                return@launch
            }
            val result = sendNow(content, paseoTurnBehavior, origin, onUndelivered)
            onOutcome?.invoke(result)
        }
        return SendMessageResult.QUEUED_FOR_UPLOAD
    }

    private val recallSendGate = Mutex()

    private fun sendNow(
        content: String,
        paseoTurnBehavior: String? = null,
        origin: SendOrigin = currentSendOrigin(),
        onUndelivered: ((String, String) -> Unit)? = null
    ): SendMessageResult {
        if (nativeTerminalOpen || !origin.snapshot().matchesDestination(currentSendOrigin().snapshot())) {
            return SendMessageResult.CANCELLED_ORIGIN_CHANGED
        }
        // A pending native security change must never send with the previous permission.
        val sendBackend = nativeChatOptionsBackend(store.currentConversation.value, newChatAgent.value)
        val pendingSecurity = _confirmedComposerChoices.value.filter { (key, value) ->
            key.binding.backend === sendBackend && value.inFlight != null && value.securityScope != null
        }
        if (pendingSecurity.isNotEmpty() && pendingSecurity.any { (key, value) ->
                key.binding.conversationId == origin.conversationId ||
                    (value.securityScope != ai.antigem.data.agent.AgentControlScope.SESSION &&
                        key.binding.scope == sendBackend?.confirmedChatOptionsScope())
            }) {
            agentUiHooks.onErrorMessage("权限正在确认，请确认完成后重新发送。")
            return SendMessageResult.REJECTED
        }
        val batchAttachments = _attachments.value.filter { it.id in origin.attachmentIds }
        val stagedThreadContexts = _pendingThreadContexts.value
        val stagedThreadBlock = stagedThreadContexts
            .map { it.hiddenBlock.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
            .takeIf { it.isNotEmpty() }
        fun consumeStagedThreadContexts() {
            if (stagedThreadContexts.isNotEmpty()) {
                val ids = stagedThreadContexts.mapTo(hashSetOf()) { it.threadId }
                _pendingThreadContexts.update { current -> current.filterNot { it.threadId in ids } }
            }
        }
        if (content.isBlank() && batchAttachments.isEmpty()) {
            return SendMessageResult.REJECTED
        }
        val memoryAgent = origin.agent ?: newChatAgent.value
        val memoryStartedAt = System.currentTimeMillis()
        val memoryScope = if (!ai.antigem.data.memory.AgentMemory.enabled.value ||
            !ai.antigem.data.memory.AgentMemory.canRecall(memoryAgent)) null
        else ai.antigem.data.memory.MemoryBridgeClient.storageScope()
        val memoryPreviousIds = if (memoryScope == null) emptySet() else messages.value
            .filter { it.role == MessageRole.ASSISTANT && it.conversationId == origin.conversationId }
            .map { it.id }.toSet()
        fun armMemory(id: String) {
            if (memoryScope != null && !content.trimStart().startsWith("/")) {
                ai.antigem.data.agent.MemorySync.arm(id, memoryAgent, memoryScope, memoryStartedAt, memoryPreviousIds)
            }
        }
        val recovered = java.util.concurrent.atomic.AtomicBoolean(false)
        val recoverUnsent: (String) -> Unit = { failedId ->
            if (recovered.compareAndSet(false, true)) viewModelScope.launch(Dispatchers.Main) {
                ai.antigem.data.agent.MemorySync.disarm(failedId, memoryStartedAt)
                val focused = store.currentConversation.value?.id == failedId
                if (focused) {
                    _attachments.update { current -> (batchAttachments + current).distinctBy { it.id } }
                } else if (batchAttachments.isNotEmpty()) {
                    _conversationAttachments.compute(failedId) { _, current ->
                        (batchAttachments + current.orEmpty()).distinctBy { it.id }
                    }
                }
                if (stagedThreadContexts.isNotEmpty()) {
                    _pendingThreadContexts.update { current -> (stagedThreadContexts + current).distinctBy { it.threadId } }
                }
                if (onUndelivered != null) onUndelivered(failedId, content)
                else restoreFailedDraft(failedId, content, null)
                agentUiHooks.onErrorMessage("消息未发送，原内容已恢复到草稿。")
            }
        }
        if (origin.acpProvider != null) {
            val id = origin.conversationId ?: return SendMessageResult.REJECTED
            val record = acpBackend.sessions.value[id]
            if (record?.transcript?.provider?.id != origin.acpProvider ||
                store.currentConversation.value?.acpProvider != origin.acpProvider) {
                agentUiHooks.onErrorMessage("ACP 会话归属已变化或记录不可用，请重新打开该会话。")
                return SendMessageResult.REJECTED
            }
            // The advertised native command owns its arguments; only APP
            // custom commands outside that namespace may be expanded.
            val basePrompt = if (origin.acpProvider == "agy") content else PromptExpansion.expand(content,
                acpBackend.controls(id)?.commands.orEmpty().map { it.id })
            val prompt = if (stagedThreadBlock != null && !basePrompt.trimStart().startsWith("/")) {
                "$stagedThreadBlock\n\n$basePrompt"
            } else basePrompt
            consumeStagedThreadContexts()
            val ok = runCatching {
                acpBackend.sendPromptWithReceipt(id, prompt, batchAttachments, recoverUnsent)
            }.getOrDefault(false)
            if (!ok) return SendMessageResult.REJECTED
            armMemory(id)
            rememberCopies(id, ai.antigem.data.files.AttachedFiles.refsOf(batchAttachments), origin, batchAttachments)
            return finishDirectSubmission(origin.attachmentIds)
        }
        if (origin.paseo) {
            val conv = store.currentConversation.value
            if (conv?.id?.startsWith("paseo-draft:") == true && conv.modelId.isBlank()) {
                agentUiHooks.onErrorMessage("请先选择当前 Paseo 服务支持的模型。")
                return SendMessageResult.REJECTED
            }
            val hasEarlier = messages.value.any { it.role == MessageRole.USER }
            val dispatched = runCatching {
                paseoBackend.sendMessage(content, paseoTurnBehavior, batchAttachments) { server, id ->
                    val gc = ai.antigem.data.context.GlobalContext
                    val ctxAgent = origin.agent?.name
                    val ctxModel = selectedModelId.value.takeIf { it.isNotBlank() }
                    val ctxWorkspace = currentConversation.value?.workspaceUri
                    val paseoMemoryWrite = memoryScope != null && ai.antigem.data.memory.AgentMemory.canWrite(memoryAgent)
                    val (basePrompt, fp) = gc.prepare(
                        "paseo:$server:$id", hasEarlier, content, includeBuiltIn = false,
                        agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                        includeMemoryWrite = paseoMemoryWrite,
                    )
                    val prompt = if (stagedThreadBlock != null && !content.trimStart().startsWith("/")) {
                        "$stagedThreadBlock\n\n$basePrompt"
                    } else basePrompt
                    consumeStagedThreadContexts()
                    prompt to { acceptedId: String ->
                        armMemory(acceptedId)
                        fp?.let {
                            gc.markAccepted(
                                "paseo:$server:$acceptedId", it, includeBuiltIn = false,
                                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                                includeMemoryWrite = paseoMemoryWrite,
                            )
                        }
                    }
                }
            }.getOrDefault(false)
            if (!dispatched) return SendMessageResult.REJECTED
            return finishDirectSubmission(origin.attachmentIds)
        }
        val refs = ai.antigem.data.files.AttachedFiles.refsOf(batchAttachments)
        val targetRuntime = origin.localRuntimeId?.let { RuntimeEnvironments.byId(getApplication<Application>(), it) }
        if (origin.localRuntimeId != null && targetRuntime == null) {
            agentUiHooks.onErrorMessage("无法确认会话所属运行环境，请重新打开会话。")
            return SendMessageResult.REJECTED
        }
        // The shared project tree is mounted in both Termux and independent Linux.
        // Use the receiving Agent's path in the prompt, not the upload-time default.
        val wireRefs = if (targetRuntime == null) refs else refs.map { ref ->
            ai.antigem.data.files.AttachedFiles.Ref(
                RuntimeEnvironments.projectPathForRuntime(getApplication<Application>(), targetRuntime, ref.path),
                ref.mimeType, ref.size, ref.originalOfImage
            )
        }
        val chatId = origin.conversationId ?: currentConversation.value?.id
        // The native command catalog owns its argument text. App-defined
        // prompt shortcuts are expanded only outside this native namespace.
        val nativeCommands = when (origin.agent) {
            AgentKind.CODEX -> codexBackend.slashCommands.value.map { it.command }
            AgentKind.DSH -> dshBackend.slashCommands.value.map { it.command }
            else -> emptyList()
        }
        val agyCommands = if (origin.agent == AgentKind.AGY) {
            val conv = store.currentConversation.value
            ai.antigem.data.remote.SlashCommandsCache.getCachedSync(
                ai.antigem.data.remote.SlashCommandsCache.Scope(
                    AuthPreferences.currentHubUrl,
                    cascadeId = conv?.id?.takeIf { id -> conv.title != "New Chat" && conversations.value.any { it.id == id } }.orEmpty(),
                    workspaceUri = conv?.workspaceUri.orEmpty().let {
                        if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
                    },
                    projectId = conv?.cloudProjectId.orEmpty()
                ))
        } else emptyList()
        val typed = runCatching {
            if (origin.agent == AgentKind.CODEX)
                PromptExpansion.expand(content, nativeCommands) { command ->
                    ai.antigem.data.agent.codex.CodexExtensionSelection.promptBinding(command, codexBackend.slashCommands.value)
                }
            else if (origin.agent == AgentKind.AGY)
                ai.antigem.data.agent.agy.AgyPromptExpansion.expand(content, agyCommands)
            else PromptExpansion.expand(content, nativeCommands)
        }.getOrElse {
            agentUiHooks.onErrorMessage(it.message ?: "无法展开提示词。")
            return SendMessageResult.REJECTED
        }
        val expanded = if (wireRefs.isEmpty()) typed
            else listOf(typed, ai.antigem.data.files.AttachedFiles.block(wireRefs)).filter { it.isNotBlank() }.joinToString("\n\n")
        if (expanded.isBlank() && batchAttachments.isEmpty()) return SendMessageResult.REJECTED
        val gc = ai.antigem.data.context.GlobalContext
        val facts = targetRuntime?.promptFacts
        val localFacts = facts != null
        // Expanded custom prompts are model input, not a CLI slash operation.
        val nativeSlash = typed.trimStart().startsWith("/") && (typed == content || origin.agent == AgentKind.AGY)
        val ctxAgent = (origin.agent ?: newChatAgent.value).name
        val ctxModel = backendRegistry.backendOf(origin.agent).selectedModelId.value.takeIf { it.isNotBlank() }
        val ctxWorkspace = currentConversation.value?.workspaceUri
        val allowMemoryWrite = memoryScope != null && ai.antigem.data.memory.AgentMemory.canWrite(memoryAgent)
        val (basePrompt, fp) = if (nativeSlash) expanded to null else
            gc.prepare(
                chatId, messages.value.any { it.role == MessageRole.USER }, expanded,
                includeBuiltIn = localFacts, facts = facts,
                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                includeMemoryWrite = allowMemoryWrite,
            )
        val prompt = if (stagedThreadBlock != null && !nativeSlash) {
            if (origin.agent == AgentKind.DSH) "$basePrompt\n\n$stagedThreadBlock"
            else "$stagedThreadBlock\n\n$basePrompt"
        } else basePrompt
        consumeStagedThreadContexts()
        val localRecall = !nativeSlash && !AuthPreferences.isRemoteEndpoint() && !isCurrentChatActivelyRunning.value &&
            content.isNotBlank() && memoryScope != null &&
            (memoryScope.startsWith("shared-local:") || memoryScope.startsWith("session:local:"))
        if (localRecall && memoryScope != null) {
            val backend = backendRegistry.backendOf(origin.agent)
            viewModelScope.launch(Dispatchers.Main) {
                recallSendGate.withLock {
                    // Recall must never retarget an already composed message or delay native steering.
                    fun sameDestination() = !nativeTerminalOpen && origin.snapshot().matchesDestination(currentSendOrigin().snapshot())
                    if (!sameDestination()) {
                        recoverUnsent(chatId.orEmpty())
                        return@withLock
                    }
                    val recall = if (!isCurrentChatActivelyRunning.value &&
                        ai.antigem.data.memory.AgentMemory.canRecall(memoryAgent)) {
                        ai.antigem.data.memory.MemoryBridgeClient.recall(
                            ctxWorkspace, content, memoryScope, ai.antigem.data.memory.AgentMemory.listLimit.value
                        )
                    } else null
                    if (!sameDestination()) {
                        recoverUnsent(chatId.orEmpty())
                        return@withLock
                    }
                    val securityPending = _confirmedComposerChoices.value.any { (key, value) ->
                        key.binding.backend === sendBackend && value.inFlight != null && value.securityScope != null &&
                            (key.binding.conversationId == origin.conversationId ||
                                (value.securityScope != ai.antigem.data.agent.AgentControlScope.SESSION &&
                                    key.binding.scope == sendBackend?.confirmedChatOptionsScope()))
                    }
                    if (securityPending) {
                        recoverUnsent(chatId.orEmpty())
                        return@withLock
                    }
                    val memText = ai.antigem.data.memory.AgentMemory.recallText(chatId, memoryScope, recall)
                        .takeIf { !isCurrentChatActivelyRunning.value && ai.antigem.data.memory.AgentMemory.canRecall(memoryAgent) }
                    val finalPrompt = if (memText != null) {
                        val hidden = PromptExpansion.hidden(memText)
                        if (memoryAgent == AgentKind.DSH) "$prompt\n\n$hidden" else "$hidden\n\n$prompt"
                    } else prompt
                    val ok = runCatching {
                        backend.sendMessageWithReceipt(finalPrompt, onNotSent = recoverUnsent) { acceptedId ->
                            armMemory(acceptedId)
                            if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                                gc.markAccepted(acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                                    agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                                    includeMemoryWrite = allowMemoryWrite)
                            ai.antigem.data.memory.AgentMemory.markRecall(acceptedId, memoryScope, memText)
                        }
                    }.getOrDefault(false)
                    if (ok) rememberCopies(chatId, refs, origin, batchAttachments)
                    else recoverUnsent(chatId.orEmpty())
                }
            }
            return SendMessageResult.SUBMITTED
        }
        val wantsMemory = AuthPreferences.isRemoteEndpoint() && !nativeSlash && origin.agent != null &&
            ai.antigem.data.memory.AgentMemory.wants(chatId, origin.agent)
        if (wantsMemory) {
            val agent = origin.agent!!
            viewModelScope.launch(Dispatchers.Main) {
                val memText = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                        ai.antigem.data.memory.MemoryBridgeClient.context(
                            project = ctxWorkspace,
                            agent = agent.name.lowercase(),
                            message = content,
                            limit = ai.antigem.data.memory.AgentMemory.listLimit.value
                        ).getOrNull()?.text?.takeIf { it.isNotBlank() }
                    }
                }
                val finalPrompt = if (memText != null) {
                    val hiddenMem = PromptExpansion.hidden(memText)
                    if (agent == AgentKind.DSH) "$prompt\n\n$hiddenMem" else "$hiddenMem\n\n$prompt"
                } else prompt
                val ok = runCatching {
                    backendRegistry.backendOf(agent).sendMessageWithReceipt(finalPrompt, onNotSent = recoverUnsent) { acceptedId ->
                        armMemory(acceptedId)
                        if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                            gc.markAccepted(
                                acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                                includeMemoryWrite = allowMemoryWrite,
                            )
                        if (memText != null) ai.antigem.data.memory.AgentMemory.markSent(acceptedId)
                    }
                }.getOrDefault(false)
                if (ok) rememberCopies(chatId, refs, origin, batchAttachments)
                else recoverUnsent(chatId.orEmpty())
            }
            return SendMessageResult.SUBMITTED
        }
        val dispatched = runCatching {
            backendRegistry.backendOf(origin.agent).sendMessageWithReceipt(prompt, onNotSent = recoverUnsent) { acceptedId ->
                armMemory(acceptedId)
                if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                    gc.markAccepted(
                        acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                        agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                        includeMemoryWrite = allowMemoryWrite,
                    )
            }
        }.getOrDefault(false)
        if (!dispatched) return SendMessageResult.REJECTED
        rememberCopies(chatId, refs, origin, batchAttachments)
        return SendMessageResult.SUBMITTED
    }

    /** Negotiated backends accept explicit attachments; native backends consume the shared store. */
    private fun finishDirectSubmission(sentIds: Set<String>): SendMessageResult {
        _attachments.update { list -> list.filterNot { it.id in sentIds } }
        return SendMessageResult.SUBMITTED
    }

    /** The copies a sent message uses are kept under its chat (a new chat once it has its id), so deleting the chat deletes them. */
    private fun rememberCopies(
        chatId: String?,
        refs: List<ai.antigem.data.files.AttachedFiles.Ref>,
        origin: SendOrigin,
        attachments: List<ChatAttachment>
    ) {
        // sent: these copies now belong to the chat, not to chips that could still be removed
        uploadFolders.keys.removeAll(origin.attachmentIds)
        if (refs.none { ai.antigem.data.files.AttachedFiles.isUploadCopy(it.path) } &&
            attachments.none { !it.localUri.isNullOrBlank() }) return
        val app = getApplication<Application>()
        if (!chatId.isNullOrBlank()) {
            ai.antigem.data.files.AttachedFiles.rememberCopies(app, chatId, refs, attachments)
            return
        }
        viewModelScope.launch {
            withTimeoutOrNull(120_000) {
                currentConversation.first {
                    it != null && it.id.isNotBlank() && it.agent == origin.agent && it.paseo == origin.paseo
                }
            }?.id?.let { ai.antigem.data.files.AttachedFiles.rememberCopies(app, it, refs, attachments) }
        }
    }
    fun retryMessage(target: ChatMessage) {
        val conversation = store.currentConversation.value?.takeIf { it.id == target.conversationId } ?: return
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.ACP -> agentUiHooks.onErrorMessage("ACP 会话暂不支持重新生成。")
            AgentBackendRegistry.Owner.PASEO -> ai.antigem.ui.components.AppToastHelper.showToast("请在 Paseo Agent 会话中继续发送消息。", ai.antigem.ui.components.ChatToastType.INFO)
            AgentBackendRegistry.Owner.NATIVE -> when (nativeAgentForMessage(target.id)) {
                AgentKind.CLAUDE -> claudeBackend.regenerate(target.id)
                AgentKind.OPENCODE -> openCodeBackend.regenerate(target.id)
                AgentKind.CODEX -> codexBackend.regenerate(target.id)
                AgentKind.AGY -> agyBackend.retryMessage(target.id)
                AgentKind.DSH -> dshBackend.regenerate(target.id)
                null -> Unit
            }
        }
    }

    /** Rewind through the owning agent and restore the original prompt in the same chat. */
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
        val conversation = store.currentConversation.value?.takeIf { it.id == targetMsg.conversationId } ?: return
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.ACP -> {
                agentUiHooks.onErrorMessage("ACP 会话暂不支持回退已发送消息。")
                return
            }
            AgentBackendRegistry.Owner.PASEO -> {
                ai.antigem.ui.components.AppToastHelper.showToast("Paseo 时间线消息不能由 Agclio 本地回退。", ai.antigem.ui.components.ChatToastType.INFO)
                return
            }
            AgentBackendRegistry.Owner.NATIVE -> Unit
        }
        val agent = nativeAgentForMessage(targetMsg.id) ?: return
        val firstUser = backendRegistry.backendOf(agent).messages.value.firstOrNull { it.role == MessageRole.USER }?.id == targetMsg.id
        val restored: (String) -> Unit = { text ->
            if (firstUser) ai.antigem.data.context.GlobalContext.forget(conversation.id)
            if (firstUser) ai.antigem.data.memory.AgentMemory.resendAfterCompaction(conversation.id)
            if (store.currentConversation.value?.id == conversation.id) {
                // Keep every direct attachment in the recovery accounting, even when its
                // payload or local original was lost. Missing files must not disappear silently.
                val direct = targetMsg.attachments.filter { !it.reference }
                val cleaned = ai.antigem.data.files.AttachedFiles.stripInlineText(text, direct, first = agent == AgentKind.CLAUDE)
                restoreAttachedFiles(cleaned)
                onRestored(editableText(cleaned))
                if (direct.isNotEmpty()) {
                    val focus = attachmentFocus()
                    viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        prepareAttachments(focus) {
                            val ready = withContext(Dispatchers.IO) {
                                direct.mapNotNull { ai.antigem.data.files.AttachedFiles.prepareForSend(getApplication(), it) }
                            }
                            if (attachmentFocus() == focus) {
                                val ids = direct.map { it.id }.toSet()
                                _attachments.update { current -> current.filterNot { it.id in ids } + ready }
                                if (ready.size != direct.size)
                                    agentUiHooks.onErrorMessage("部分历史附件已不可读取，请重新选择。")
                            }
                        }
                    }
                }
            }
        }
        when (agent) {
            AgentKind.CODEX -> codexBackend.editMessage(targetMsg.id, restored)
            AgentKind.OPENCODE -> openCodeBackend.editMessage(targetMsg.id, restoreFiles = false, restored)
            AgentKind.CLAUDE -> claudeBackend.editMessage(targetMsg.id, restoreCode = false, restored)
            AgentKind.AGY -> agyBackend.revertAndEditLastUserMessage(targetMsg, restored)
            AgentKind.DSH -> dshBackend.editMessage(targetMsg.id, restored)
        }
    }

    /** Sidebar export / share of a Claude chat that is not open. */
    override suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage> = claudeBackend.loadMessages(conversationId)

    /** Sidebar export / share of an OpenCode chat that is not open. */
    override suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage> = openCodeBackend.loadMessages(conversationId)

    /** Sidebar export / share of a Codex chat that is not open. */
    override suspend fun loadCodexMessages(conversationId: String): List<ChatMessage> =
        codexBackend.loadMessages(conversationId)
    suspend fun loadPaseoMessages(conversationId: String): List<ChatMessage> = paseoBackend.loadMessages(conversationId)
    override suspend fun loadMemoryMessages(conversation: Conversation): List<ChatMessage> =
        when {
            conversation.acpProvider != null -> acpBackend.sessions.value[conversation.id]?.transcript?.messages.orEmpty()
            conversation.paseo -> loadPaseoMessages(conversation.id)
            conversation.agent == AgentKind.DSH -> loadDshMessages(conversation.id)
            else -> super.loadMemoryMessages(conversation)
        }

    /** Sidebar export / share of a DSH chat that is not open. */
    suspend fun loadDshMessages(conversationId: String): List<ChatMessage> = dshBackend.loadMessages(conversationId)

    fun renameConversation(id: String, title: String) {
        val target = requireConversation(id) ?: return
        backendRegistry.renameConversation(target, title)
    }

    /** Archives / unarchives a chat, each agent the way it stores it (AGY annotations, OpenCode session, Claude bridge list). */
    fun setConversationArchived(id: String, archived: Boolean) {
        val target = requireConversation(id) ?: return
        if (!backendRegistry.setArchived(target, archived)) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo Daemon 不支持取消归档。", ai.antigem.ui.components.ChatToastType.INFO)
        }
    }

    /** Sidebar archive view (archived chats only). Kept in memory only: the app always starts on the normal list. */
    private val _showArchivedChats = MutableStateFlow(false)
    val showArchivedChats: StateFlow<Boolean> = _showArchivedChats.asStateFlow()
    fun setShowArchivedChats(on: Boolean) { _showArchivedChats.value = on }
    fun stopStreaming() = backendRegistry.stopStreaming(store.currentConversation.value)

    /** Messages sent while the agent was working, waiting to be delivered (queued-messages card). */
    val queuedMessages = routed({ backend -> when (backend.kind) {
        AgentKind.AGY -> agyBackend.queuedMessages
        AgentKind.CLAUDE -> claudeBackend.queuedMessages
        AgentKind.DSH -> dshBackend.queuedMessages
        AgentKind.OPENCODE -> openCodeBackend.queuedMessages
        AgentKind.CODEX -> codexBackend.queuedMessages
    } }, paseoBackend.queuedMessages, acpFallback = emptyList())
    fun sendQueuedNow(conversationId: String?, id: String) {
        val conversation = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
        if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.PASEO) {
            paseoBackend.sendQueuedNow(id)
            return
        }
        if (backendRegistry.ownerOf(conversation) != AgentBackendRegistry.Owner.NATIVE) return
        when (conversation.agent) {
            AgentKind.CODEX -> codexBackend.sendQueuedNow(id)
            AgentKind.CLAUDE -> claudeBackend.sendQueuedNow(id)
            AgentKind.AGY -> agyBackend.sendQueuedNow(id)
            AgentKind.DSH -> dshBackend.sendQueuedNow(id)
            AgentKind.OPENCODE -> openCodeBackend.sendQueuedNow(id)
        }
    }

    fun deleteQueued(conversationId: String?, id: String) {
        val conversation = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
        if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.PASEO) {
            paseoBackend.deleteQueued(id)
            return
        }
        if (backendRegistry.ownerOf(conversation) != AgentBackendRegistry.Owner.NATIVE) return
        when (conversation.agent) {
            AgentKind.CODEX -> codexBackend.deleteQueued(id)
            AgentKind.AGY -> agyBackend.deleteQueued(id)
            AgentKind.DSH -> dshBackend.deleteQueued(id)
            AgentKind.CLAUDE -> claudeBackend.deleteQueued(id)
            AgentKind.OPENCODE -> openCodeBackend.deleteQueued(id)
        }
    }
    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) {
        val conversation = store.currentConversation.value
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.PASEO -> paseoBackend.refreshProviders()
            AgentBackendRegistry.Owner.ACP -> refreshChatControlQuota()
            AgentBackendRegistry.Owner.NATIVE -> when (conversation?.agent) {
                AgentKind.CODEX -> {
                    val id = conversation.id
                    codexBackend.refreshModels()
                    viewModelScope.launch {
                        val focused = store.currentConversation.value
                        if (focused?.id != id || backendRegistry.nativeAgentOf(focused) != AgentKind.CODEX) return@launch
                        if (codexBackend.nativeRuntimeId(id) != null) codexBackend.refreshFocusedNativeAccount(id)
                        else codexBackend.refreshRateLimits()
                    }
                }
                AgentKind.OPENCODE -> openCodeBackend.refreshChatModels()
                AgentKind.CLAUDE -> {
                    claudeBackend.refreshInfo(force)
                    refreshClaudeChatAccount(force)
                }
                AgentKind.DSH -> dshBackend.onAppForegrounded()
                else -> agyBackend.refreshQuotas(force, showToastFeedback)
            }
        }
    }
    private fun nativeAgentForMessage(messageId: String): AgentKind? =
        backendRegistry.nativeAgentForMessage(store.currentConversation.value, messageId)

    fun approveAndExecuteTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, scope: String? = null) {
        when (nativeAgentForMessage(messageId)) {
            AgentKind.CODEX -> codexBackend.approveTool(toolCall)
            AgentKind.OPENCODE -> openCodeBackend.approveTool(toolCall)
            AgentKind.CLAUDE -> claudeBackend.approveTool(toolCall)
            AgentKind.AGY -> agyBackend.approveAndExecuteTerminalTool(toolCall, messageId, scope)
            AgentKind.DSH -> dshBackend.respondApproval(toolCall.id, allow = true)
            null -> Unit
        }
    }

    fun rejectTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) {
        when (nativeAgentForMessage(messageId)) {
            AgentKind.CODEX -> codexBackend.rejectTool(toolCall, reason)
            AgentKind.OPENCODE -> openCodeBackend.rejectTool(toolCall, reason)
            AgentKind.CLAUDE -> claudeBackend.rejectTool(toolCall, reason)
            AgentKind.AGY -> agyBackend.rejectTerminalTool(toolCall, messageId, reason)
            AgentKind.DSH -> dshBackend.respondApproval(toolCall.id, allow = false, reason = reason)
            null -> Unit
        }
    }

    fun approveAllPendingTools(list: List<PendingToolApproval>) {
        list.forEach { approveAndExecuteTerminalTool(it.toolCall, it.messageId) }
    }

    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) {
        list.forEach { rejectTerminalTool(it.toolCall, it.messageId, reason) }
    }

    fun terminateRunningTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
        val conversation = store.currentConversation.value ?: return
        if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.NATIVE) {
            when (nativeAgentForMessage(messageId)) {
                AgentKind.AGY -> agyBackend.terminateRunningTerminalTool(toolCall, messageId)
                AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.CLAUDE, AgentKind.DSH -> backendRegistry.stopStreaming(conversation)
                null -> Unit
            }
        } else if (messages.value.any { it.id == messageId && it.conversationId == conversation.id }) {
            backendRegistry.stopStreaming(conversation)
        }
    }

    fun proceedAfterTermination(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) {
        if (nativeAgentForMessage(messageId) == AgentKind.AGY) {
            agyBackend.proceedAfterTermination(toolCall, messageId, userInstructions)
        } else store.terminatedToolDialog.value = null
    }

    fun submitUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) {
        when (nativeAgentForMessage(messageId)) {
            AgentKind.CODEX -> codexBackend.submitChoices(toolCall, responses)
            AgentKind.OPENCODE -> openCodeBackend.submitChoices(toolCall, responses)
            AgentKind.CLAUDE -> claudeBackend.submitChoices(toolCall, responses, summaryDisplay)
            AgentKind.AGY -> agyBackend.submitUserChoices(toolCall, messageId, responses, summaryDisplay)
            AgentKind.DSH, null -> Unit
        }
    }

    fun skipUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto> = emptyList()) {
        when (nativeAgentForMessage(messageId)) {
            AgentKind.CODEX -> codexBackend.cancelChoices(toolCall)
            AgentKind.OPENCODE -> openCodeBackend.cancelChoices(toolCall)
            AgentKind.CLAUDE -> claudeBackend.skipChoices(toolCall)
            AgentKind.AGY -> agyBackend.skipUserChoices(toolCall, messageId, responses)
            AgentKind.DSH, null -> Unit
        }
    }

    fun cancelUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
        when (nativeAgentForMessage(messageId)) {
            AgentKind.CODEX -> codexBackend.cancelChoices(toolCall)
            AgentKind.OPENCODE -> openCodeBackend.cancelChoices(toolCall)
            AgentKind.CLAUDE -> claudeBackend.cancelChoices(toolCall)
            AgentKind.AGY -> agyBackend.cancelUserChoices(toolCall, messageId)
            AgentKind.DSH, null -> Unit
        }
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _conversations = store.conversations
    /** Every conversation of the enabled agents. */
    private val baseProviderConversations = combine(_conversations, claudeBackend.conversations, openCodeBackend.conversations, codexBackend.conversations, enabledAgents) { agy, claude, openCode, codex, enabled ->
        // a disabled agent's chats stay on disk but are not listed
        buildList {
            if (AgentKind.AGY in enabled) addAll(agy)
            if (AgentKind.CLAUDE in enabled) addAll(claude)
            if (AgentKind.OPENCODE in enabled) addAll(openCode)
            if (AgentKind.CODEX in enabled) addAll(codex)
        }
    }
    private val providerConversations = combine(baseProviderConversations, dshBackend.conversations, enabledAgents) { base, dsh, enabled ->
        if (AgentKind.DSH in enabled) base + dsh else base
    }.distinctUntilChanged()
    override val allConversations: StateFlow<List<Conversation>> = combine(providerConversations, paseoBackend.conversations, acpConversationSummaries) { providers, paseo, acp ->
        ArrayList<Conversation>(providers.size + paseo.size + acp.size).apply {
            addAll(providers)
            addAll(paseo)
            addAll(acp)
            sortByDescending { it.updatedAt }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val conversations: StateFlow<List<Conversation>> = allConversations

    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()

    private val _sharedConversationPreview = MutableStateFlow<ai.antigem.ui.components.SharedConversationData?>(null)
    val sharedConversationPreview: StateFlow<ai.antigem.ui.components.SharedConversationData?> = _sharedConversationPreview.asStateFlow()

    private val _isSharedConversationLoading = MutableStateFlow(false)
    val isSharedConversationLoading: StateFlow<Boolean> = _isSharedConversationLoading.asStateFlow()

    private val _incomingMarkdownPreview = MutableStateFlow<Pair<String, String>?>(null)
    val incomingMarkdownPreview: StateFlow<Pair<String, String>?> = _incomingMarkdownPreview.asStateFlow()

    val requestedViewMode = MutableStateFlow<String?>(null)

    fun requestViewMode(mode: String) {
        requestedViewMode.value = mode
    }

    fun consumeRequestedViewMode() {
        requestedViewMode.value = null
    }

    /** Antigravity's chat state (shared store); Claude Code keeps its own, see [messages]. */
    /** Messages of the chat on screen, from the agent that owns it. */
    private val rawMessages: StateFlow<List<ChatMessage>> = routed(AgentChatBackend::messages, store.messages, acpFallback = emptyList(), acp = { it.transcript.messages })
    override val messages: StateFlow<List<ChatMessage>> = combine(
        rawMessages,
        turnQuotaDeltas
    ) { list, deltas ->
        if (deltas.isEmpty()) return@combine list
        var changed = false
        val updated = list.map { msg ->
            val delta = deltas[msg.id] ?: return@map msg
            val baseUsage = msg.tokenUsage ?: TokenUsage()
            if (baseUsage.quotaDeltaLabel == delta) return@map msg
            changed = true
            msg.copy(tokenUsage = baseUsage.copy(quotaDeltaLabel = delta))
        }
        if (changed) updated else list
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        observeQuotaTurnConsumption()
    }

    // ==================== PROJECT CHECKPOINTS ====================

    private fun checkpointKey(conversation: Conversation, message: ChatMessage): String? =
        if (conversation.acpProvider != null) message.checkpointKey else backendRegistry.backendOf(conversation.agent).checkpointKey(message)

    /** Existing local owner only: a missing binding must not be displayed as the default runtime. */
    internal fun workspaceRuntimeId(conversation: Conversation): String? {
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

    private fun checkpointStorage(conversation: Conversation): String? {
        if (conversation.isCloud || conversation.paseo) return null
        val checkpoints = ai.antigem.data.checkpoint.ProjectCheckpoints
        if (AuthPreferences.isRemoteEndpoint()) return checkpoints.storageScope()
        val runtimeId = workspaceRuntimeId(conversation) ?: return null
        return checkpoints.storageScope(runtimeId).takeIf {
            ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(it)
        }
    }

    private data class CheckpointLookup(val workspaceUri: String?, val keys: Set<String>, val changes: Int, val storage: String)

    private data class CheckpointTargets(
        val workspaceUri: String?,
        val keysByMessageId: Map<String, String>,
        val changes: Int,
        val storage: String
    )

    // Both the visible checkpoint indicators and history lookup consume the same
    // conversation-scoped user-message keys and storage selection.
    private val checkpointTargets = combine(
        store.currentConversation,
        messages.map { list -> list.filter { it.role == MessageRole.USER } }.distinctUntilChanged(),
        ai.antigem.data.checkpoint.ProjectCheckpoints.settings,
        ai.antigem.data.checkpoint.ProjectCheckpoints.changes
    ) { conv, msgs, _, changes ->
        val storage = conv?.let(::checkpointStorage)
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
    val messageCheckpoints: StateFlow<Map<String, ai.antigem.data.checkpoint.CheckpointSummary>> =
        combine(checkpointTargets, ai.antigem.data.checkpoint.ProjectCheckpoints.byKey) { targets, byKey ->
            if (targets == null || byKey.isEmpty()) emptyMap()
            else buildMap {
                for ((messageId, key) in targets.keysByMessageId) {
                    val cp = byKey[ai.antigem.data.checkpoint.ProjectCheckpoints.cacheKey(targets.storage, key)]
                        ?.takeIf { it.storageScope == targets.storage } ?: continue
                    put(messageId, cp)
                }
            }
        }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Other chats (any agent) still running in the project at [path]. */
    fun runningChatsInProject(path: String): Int {
        val open = store.currentConversation.value?.id
        return allConversations.value.count {
            it.id != open && (it.isRunning || it.notFullyIdle) && ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(it.workspaceUri) == path
        }
    }

    init {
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
                    failure.storage == store.currentConversation.value?.let(::checkpointStorage) &&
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

    private val _userEmail = store.userEmail

    private val _attachments = store.attachments
    val attachments: StateFlow<List<ai.antigem.domain.model.ChatAttachment>> = _attachments.asStateFlow()

    private var attachmentFocusVersion = 0L
    private var attachmentPreparations = 0
    private val _isUploadingAttachment = MutableStateFlow(false)
    /** True while picked images are being prepared (shrunk); sending waits for it. */
    val isUploadingAttachment: StateFlow<Boolean> = _isUploadingAttachment.asStateFlow()

    /** Files being copied to the bridge machine: attachment id → 0..1, shown on their chips. Sending waits for them. */
    private val _attachmentProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val attachmentProgress: StateFlow<Map<String, Float>> = _attachmentProgress.asStateFlow()
    private val uploadJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    /** The copy folder made for each attachment picked here (deleted if the chip is removed before sending). */
    private val uploadFolders = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    private fun attachmentFocus(): Pair<String?, Long> = store.currentConversation.value?.id to attachmentFocusVersion

    private fun notifyAttachmentFocusChanged() {
        ai.antigem.ui.components.AppToastHelper.showToast(
            "会话已切换，未完成的附件准备已取消，请在目标会话中重新选择。",
            ai.antigem.ui.components.ChatToastType.INFO
        )
    }

    private suspend fun prepareAttachments(focus: Pair<String?, Long>, block: suspend () -> Unit) {
        if (attachmentFocus() != focus) return
        attachmentPreparations++
        _isUploadingAttachment.value = true
        try {
            block()
        } finally {
            if (attachmentFocusVersion == focus.second) {
                attachmentPreparations--
                _isUploadingAttachment.value = attachmentPreparations > 0
            }
        }
    }

    // Uploads may finish after the user has switched away from the owning conversation.
    private fun updatePreparedAttachment(id: String, transform: (ChatAttachment) -> ChatAttachment?) {
        fun update(list: List<ChatAttachment>): List<ChatAttachment> =
            if (list.any { it.id == id }) list.mapNotNull { if (it.id == id) transform(it) else it } else list
        _attachments.update(::update)
        for ((conversationId, list) in _conversationAttachments) {
            val updated = update(list)
            if (updated !== list) {
                if (updated.isEmpty()) _conversationAttachments.remove(conversationId)
                else _conversationAttachments[conversationId] = updated
            }
        }
    }

    /**
     * Android's picker. An image becomes a shrunk copy the model sees directly; any other file is streamed (never read
     * into memory) to the bridge machine and the agent gets its path there.
     */
    fun addAttachmentsFromUris(uris: List<android.net.Uri>, context: android.content.Context) {
        if (uris.isEmpty()) return
        val appContext = context.applicationContext
        val focus = attachmentFocus()
        viewModelScope.launch {
            prepareAttachments(focus) {
                for (uri in uris) {
                    if (attachmentFocus() != focus) break
                    addFromUri(uri, appContext, focus)
                }
                if (attachmentFocus() != focus) notifyAttachmentFocusChanged()
            }
        }
    }

    private fun newAttachmentId() = "att_${UUID.randomUUID()}"

    private suspend fun addFromUri(uri: android.net.Uri, context: android.content.Context, focus: Pair<String?, Long>) {
        var fileName = "attachment_${System.currentTimeMillis()}"
        try {
            val contentResolver = context.contentResolver
            var fileSize = 0L
            withContext(Dispatchers.IO) {
                contentResolver.query(uri, null, null, null, null)?.use {
                    if (it.moveToFirst()) {
                        val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = it.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (nameIndex >= 0) fileName = it.getString(nameIndex) ?: fileName
                        if (sizeIndex >= 0 && !it.isNull(sizeIndex)) fileSize = it.getLong(sizeIndex)
                    }
                }
            }

            if (attachmentFocus() != focus) return
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mimeType = contentResolver.getType(uri)
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"

            if (mimeType.startsWith("image/")) {
                val shrunk = withContext(Dispatchers.IO) { ai.antigem.data.files.ImageShrinker.fromUri(context, uri, mimeType, fileSize) }
                if (attachmentFocus() != focus) return
                if (shrunk != null) {
                    // Use negotiated native image input; stage only when capability is unavailable.
                    if (isAcpActive && !acpBackend.supportsDirectAttachment(
                            store.currentConversation.value?.id, shrunk.mimeType)) {
                        startCopy(uri, context, fileName, fileSize, mimeType, shrunk)
                        return
                    }
                    val attachment = ChatAttachment(
                        id = newAttachmentId(),
                        name = ai.antigem.data.files.ImageShrinker.nameFor(fileName, shrunk),
                        path = "",
                        isImage = true,
                        localUri = uri.toString(),
                        size = shrunk.bytes.size.toLong(),
                        mimeType = shrunk.mimeType,
                        base64 = android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP)
                    )
                    val saved = withContext(Dispatchers.IO) {
                        ai.antigem.data.files.AttachedFiles.saveLocal(context, attachment,
                            contentResolver.openInputStream(uri) ?: error("无法读取原始图片。"), fileName)
                    }
                    if (attachmentFocus() == focus) _attachments.update { it + saved }
                    else withContext(Dispatchers.IO) { ai.antigem.data.files.AttachedFiles.discardLocal(context, saved) }
                    return
                }
                // an image Android cannot decode (e.g. TIFF) goes to the agent as a file
            }
            val isDshActive = !isPaseoActive && !isAcpActive &&
                (store.currentConversation.value?.agent ?: newChatAgent.value) == AgentKind.DSH
            if (isPaseoActive || isDshActive) {
                val limit = 50L * 1024 * 1024
                val agentLabel = if (isDshActive) ai.antigem.domain.model.AgentNames.chat(ai.antigem.domain.model.AgentKind.DSH) else "Paseo"
                require(fileSize <= limit) { "$agentLabel 文件不能超过 50 MB：$fileName" }
                val attachment = ChatAttachment(id = newAttachmentId(), name = fileName, path = "",
                    size = fileSize, mimeType = mimeType)
                val saved = withContext(Dispatchers.IO) {
                    ai.antigem.data.files.AttachedFiles.saveLocal(context, attachment,
                        contentResolver.openInputStream(uri) ?: error("无法读取附件。"), maxBytes = limit)
                }
                if (attachmentFocus() == focus) _attachments.update { it + saved }
                else withContext(Dispatchers.IO) { ai.antigem.data.files.AttachedFiles.discardLocal(context, saved) }
                return
            }
            val origin = currentSendOrigin()
            val directText = !origin.cloud &&
                ai.antigem.data.files.AttachedFiles.isInlineTextMime(mimeType) &&
                if (isAcpActive) acpBackend.supportsDirectAttachment(origin.conversationId, mimeType)
                else origin.agent in setOf(AgentKind.AGY, AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.CLAUDE)
            if (directText && fileSize <= ai.antigem.data.files.AttachedFiles.INLINE_TEXT_BYTES) {
                val bytes = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { ai.antigem.data.files.AttachedFiles.readInlineText(it) }
                }
                if (attachmentFocus() != focus) return
                if (bytes != null && origin.snapshot().matchesDestination(currentSendOrigin().snapshot()) &&
                    _attachments.value.filter { !it.reference && ai.antigem.data.files.AttachedFiles.isInlineTextMime(it.mimeType.orEmpty()) }
                        .sumOf { it.size } + bytes.size <= 1024 * 1024) {
                    val attachment = ChatAttachment(
                        id = newAttachmentId(), name = fileName, path = "",
                        size = bytes.size.toLong(), mimeType = mimeType,
                        base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    )
                    val saved = withContext(Dispatchers.IO) {
                        ai.antigem.data.files.AttachedFiles.saveLocal(context, attachment, bytes.inputStream())
                    }
                    if (attachmentFocus() == focus) _attachments.update { it + saved }
                    else withContext(Dispatchers.IO) { ai.antigem.data.files.AttachedFiles.discardLocal(context, saved) }
                    return
                }
                if (!origin.snapshot().matchesDestination(currentSendOrigin().snapshot())) return
            }
            startCopy(uri, context, fileName, fileSize, mimeType)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.e("ChatViewModel", "Failed to add attachment from uri $uri: ${t.message}")
            ai.antigem.ui.components.AppToastHelper.showToast(
                getApplication<Application>().getString(R.string.main_ui_could_not_attach, fileName, t.message ?: t.javaClass.simpleName),
                ai.antigem.ui.components.ChatToastType.ERROR
            )
        }
    }

    /** Streams a picked file to [AttachedFiles.UPLOADS_DIR] on the bridge machine; its chip shows the progress. */
    private fun startCopy(uri: android.net.Uri, context: android.content.Context, fileName: String, fileSize: Long, mimeType: String,
        image: ai.antigem.data.files.ImageShrinker.Shrunk? = null) {
        val id = newAttachmentId()
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        val folder = ai.antigem.data.files.AttachedFiles.newUploadFolder(
            UUID.randomUUID().toString().replace("-", "").take(16), currentSendOrigin().localRuntimeId)
        if (connection != ai.antigem.data.local.RustPublicServices.editorConnectionScope())
            throw java.io.IOException("附件所属连接已切换，请重新选择。")
        val sharedUpload = !folder.startsWith(ai.antigem.data.files.AttachedFiles.UPLOADS_DIR + "/")
        val safeName = fileName.map { c -> if (c == '/' || c == '\\' || c == '\u0060' || c.isISOControl()) '_' else c }
            .joinToString("").trim().take(80).let { if (it.isBlank() || it == "." || it == "..") "attachment" else it }
        _attachments.value = _attachments.value + ChatAttachment(
            id = id,
            name = fileName,
            path = "",
            localUri = uri.toString(),
            size = fileSize,
            mimeType = image?.mimeType ?: mimeType,
            isImage = image != null,
            base64 = image?.let { android.util.Base64.encodeToString(it.bytes, android.util.Base64.NO_WRAP) },
            reference = true
        )
        uploadFolders[id] = folder to connection
        _attachmentProgress.update { it + (id to 0f) }
        val job = viewModelScope.launch {
            var sentTotal = 0L
            var lastPercent = -1
            val result = ai.antigem.data.files.FileExplorerApi.uploadScoped(
                input = { context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法读取该文件") },
                length = -1,
                targetPath = "$folder/$safeName",
                conflict = if (sharedUpload) "fail" else "rename",
                scope = connection,
                marker = null
            ) { sent ->
                sentTotal = sent
                if (fileSize > 0) {
                    val percent = (sent * 100 / fileSize).toInt().coerceIn(0, 100)
                    if (percent != lastPercent) {
                        lastPercent = percent
                        _attachmentProgress.update { m -> if (id in m) m + (id to percent / 100f) else m }
                    }
                }
            }
            // Rust returns its host path; the prompt must contain the
            // selected runtime's path. Reserved uploads use conflict=fail.
            val path = result.path?.let { if (sharedUpload) "$folder/$safeName" else it }
            if (result.ok && !path.isNullOrBlank() &&
                connection == ai.antigem.data.local.RustPublicServices.editorConnectionScope()) {
                ai.antigem.data.files.AttachedFiles.uploadFolderOf(path)?.let { actual ->
                    uploadFolders.computeIfPresent(id) { _, _ -> actual to connection }
                }
                val size = sentTotal
                updatePreparedAttachment(id) { it.copy(path = path, size = size) }
            } else if (isActive) {
                updatePreparedAttachment(id) { null }
                uploadFolders.remove(id)?.let { (dir, scope) ->
                    ai.antigem.data.files.FileExplorerApi.deleteScoped(listOf(dir), scope)
                }
                ai.antigem.ui.components.AppToastHelper.showToast(
                    context.getString(
                        R.string.main_ui_could_not_copy_to_the_agent_s,
                        fileName,
                        result.error ?: context.getString(R.string.main_ui_unknown_error)
                    ),
                    ai.antigem.ui.components.ChatToastType.ERROR
                )
            }
        }
        uploadJobs[id] = job
        job.invokeOnCompletion {
            uploadJobs.remove(id)
            _attachmentProgress.update { it - id }
        }
    }

    /**
     * Files picked in the app's Files screen: they are already on the agent's machine, so nothing is copied and the
     * agent opens the originals. An image also goes to the model as a shrunk copy, so the model sees it right away.
     */
    fun addExplorerFiles(entries: List<ai.antigem.data.files.ExplorerEntry>) {
        val files = entries.filter { !it.isDir }
        if (files.isEmpty()) return
        val focus = attachmentFocus()
        viewModelScope.launch {
            prepareAttachments(focus) {
                for (e in files) {
                    if (attachmentFocus() != focus) break
                    if (_attachments.value.any { it.reference && it.path == e.path }) continue
                    val mime = ai.antigem.data.files.AttachedFiles.mimeOf(e.name)
                    var att = ChatAttachment(
                        id = newAttachmentId(),
                        name = e.name,
                        path = e.path,
                        size = e.size,
                        mimeType = mime,
                        url = ai.antigem.data.files.FileExplorerApi.rawUrl(e.path),
                        reference = true
                    )
                    if (mime.startsWith("image/")) {
                        val shrunk = try {
                            shrinkBridgeImage(e, mime)
                        } catch (t: Throwable) {
                            if (t is kotlinx.coroutines.CancellationException) throw t
                            Log.w("ChatViewModel", "Could not prepare ${e.path} as an image: ${t.message}")
                            null
                        }
                        if (shrunk != null) {
                            att = att.copy(isImage = true, mimeType = shrunk.mimeType, base64 = android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP))
                        }
                    }
                    if (attachmentFocus() != focus) break
                    _attachments.value = _attachments.value + att
                }
                if (attachmentFocus() != focus) notifyAttachmentFocusChanged()
            }
        }
    }

    /** The shrunk copy of an image on the bridge machine: read in place when this phone can, else downloaded (streamed) first. */
    private suspend fun shrinkBridgeImage(e: ai.antigem.data.files.ExplorerEntry, mime: String): ai.antigem.data.files.ImageShrinker.Shrunk? =
        withContext(Dispatchers.IO) {
            val api = ai.antigem.data.files.FileExplorerApi
            if (api.isLocallyReadable(e.path)) return@withContext ai.antigem.data.files.ImageShrinker.fromFile(java.io.File(e.path), mime)
            if (e.size > MAX_IMAGE_DOWNLOAD_BYTES) return@withContext null
            val dir = java.io.File(getApplication<Application>().cacheDir, "attach-images").apply { mkdirs() }
            val tmp = java.io.File(dir, UUID.randomUUID().toString())
            try {
                if (!api.download(e.path, tmp).ok) null else ai.antigem.data.files.ImageShrinker.fromFile(tmp, mime)
            } finally {
                tmp.delete()
            }
        }

    /** Editing a sent message puts its files back as chips. */
    private fun restoreAttachedFiles(raw: String) {
        val refs = ai.antigem.data.files.AttachedFiles.parse(raw)
        if (refs.isEmpty()) return
        addExplorerFiles(refs.map { ai.antigem.data.files.ExplorerEntry(name = it.path.trimEnd('/').substringAfterLast('/'), path = it.path, isDir = false, size = it.size) })
    }

    /** The text of a sent message as the user typed it (no hidden instructions, no file list). */
    private fun editableText(raw: String): String =
        PromptExpansion.collapse(ai.antigem.data.files.AttachedFiles.extract(raw, "edit").first)

    fun removeAttachment(attachmentId: String) {
        val target = _attachments.value.find { it.id == attachmentId }
        _attachments.value = _attachments.value.filter { it.id != attachmentId }
        if (target != null) discardAttachment(target)
    }

    /**
     * An attachment removed before it was sent: its copy stops and what the app made for it is deleted. A file the user
     * picked in Files is their own and is never touched.
     */
    private fun discardAttachment(target: ChatAttachment) {
        val job = uploadJobs.remove(target.id)
        job?.cancel()
        if (!target.localUri.isNullOrBlank()) viewModelScope.launch(Dispatchers.IO) {
            ai.antigem.data.files.AttachedFiles.discardLocal(getApplication(), target)
        }
        if (target.reference) {
            val (folder, connection) = uploadFolders.remove(target.id) ?: return
            val delete: () -> Unit = { viewModelScope.launch(Dispatchers.IO) {
                ai.antigem.data.files.FileExplorerApi.deleteScoped(listOf(folder), connection)
            } }
            // a running copy is removed once it has stopped (the bridge drops the partial file itself)
            if (job != null) job.invokeOnCompletion { delete() } else delete()
            return
        }
        if (target.path.isNotBlank() && !target.path.startsWith("content://") && !target.path.startsWith("/data/")) {
            viewModelScope.launch(Dispatchers.IO) {
                agyHubClient.deleteMediaArtifact(target.path)
            }
        }
    }

    val isDevModeEnabled: StateFlow<Boolean> = run {
        ai.antigem.data.preferences.DeveloperDebugPrefs.ensureInit(getApplication())
        ai.antigem.data.preferences.DeveloperDebugPrefs.enabled
    }

    private val _terminatedToolDialog = store.terminatedToolDialog
    val terminatedToolDialog: StateFlow<Pair<ai.antigem.domain.model.ToolCall, String>?> = _terminatedToolDialog.asStateFlow()

    fun dismissTerminatedToolDialog() {
        _terminatedToolDialog.value = null
    }

    val chatFontScale = authPreferences.chatFontScale
    val themeMode: StateFlow<String> = authPreferences.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, authPreferences.getThemeModeSync())
    val agyHubUrl = authPreferences.agyHubUrl

    val useSshTerminal = authPreferences.useSshTerminal
    val isLocalToolsEnabled = authPreferences.isLocalToolsEnabled
    val isLocalToolsInstalled = RuntimeEnvironments.observeInstalled(getApplication())

    val groupChatsByWorkspace: StateFlow<Boolean> = authPreferences.groupChatsByWorkspace
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)


    /** Remote hub sign-in: hands the pasted localhost redirect address to the server (see AgyBridgeService.forwardLoginCallback). */
    fun forwardLoginCallback(url: String, onResult: (Result<String>) -> Unit) {
        viewModelScope.launch {
            val result = ai.antigem.data.remote.AgyBridgeService.instance.forwardLoginCallback(url)
            if (result.isSuccess) agyBackend.onLoginCallbackForwarded()
            onResult(result)
        }
    }

    fun setLocalToolsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPreferences.setLocalToolsEnabled(enabled)
            if (enabled) {
                authPreferences.setTerminalToolEnabled(true)
            }
        }
    }

    private val _isNetworkConnectedState = MutableStateFlow(isNetworkConnected())
    val isNetworkConnectedState: StateFlow<Boolean> = _isNetworkConnectedState.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            _isNetworkConnectedState.value = true
        }
        override fun onLost(network: Network) {
            _isNetworkConnectedState.value = isNetworkConnected()
        }
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            _isNetworkConnectedState.value = hasInternet
        }
    }

    fun isNetworkConnected(): Boolean {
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

    val conversationError: StateFlow<String?> = routed(AgentChatBackend::conversationError, paseoBackend.error, acpFallback = null, acp = { it.error })


    // Lightweight in-memory per-conversation drafts (not persisted to disk).
    private val draftStore = ChatDraftStore()
    private val _conversationAttachments = java.util.concurrent.ConcurrentHashMap<String, List<ChatAttachment>>()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    init {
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
        if (isDshEnabled) dshBackend.start()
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
                    (openCodeBackend.nativeRuntimeId(focused.id) != null || ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(application)))
                    openCodeBackend.retryConnections()
                if (recovering && isCodexEnabled && focused?.agent == AgentKind.CODEX &&
                    (codexBackend.nativeRuntimeId(focused.id) != null || ai.antigem.data.local.RustCodexRuntime.canRun(application)))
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
        // Lightweight single-active-window process pool: retire idle, non-focused local Agent daemons
        // after an idle grace window (3 min) or immediately on Android memory-trim pressure.
        viewModelScope.launch {
            suspend fun evictIdleBackgroundDaemons() {
                if (AuthPreferences.isRemoteEndpoint()) return
                val activeAgent = backendRegistry.nativeAgentOf(store.currentConversation.value)
                if (activeAgent != AgentKind.OPENCODE &&
                    openCodeBackend.conversations.value.none { it.isRunning } &&
                    !openCodeBackend.isCurrentChatActivelyRunning.value
                ) {
                    ai.antigem.data.local.RustOpenCodeRuntime.stopIdle {
                        backendRegistry.nativeAgentOf(store.currentConversation.value) != AgentKind.OPENCODE &&
                            openCodeBackend.conversations.value.none { it.isRunning } &&
                            !openCodeBackend.isCurrentChatActivelyRunning.value
                    }
                }
                if (activeAgent != AgentKind.CODEX &&
                    codexBackend.conversations.value.none { it.isRunning } &&
                    !codexBackend.isCurrentChatActivelyRunning.value
                ) {
                    ai.antigem.data.local.RustCodexRuntime.stopIdle {
                        backendRegistry.nativeAgentOf(store.currentConversation.value) != AgentKind.CODEX &&
                            codexBackend.conversations.value.none { it.isRunning } &&
                            !codexBackend.isCurrentChatActivelyRunning.value
                    }
                }
            }
            launch {
                store.currentConversation
                    .map { backendRegistry.nativeAgentOf(it) }
                    .distinctUntilChanged()
                    .collectLatest { focusedAgent ->
                        if (focusedAgent != null) {
                            ai.antigem.data.agent.AgentPreferences.recordFocusedAgent(application, focusedAgent)
                        }
                        kotlinx.coroutines.delay(180_000L)
                        evictIdleBackgroundDaemons()
                    }
            }
            launch {
                ai.antigem.data.local.LocalAgentLifecycleSignal.trimMemoryEvents.collect {
                    evictIdleBackgroundDaemons()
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
                else refreshClaudeChatAccount(target)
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

    fun draftVersion(conversationId: String): Long = draftStore.versionOf(conversationId)

    fun getDraft(conversationId: String): androidx.compose.ui.text.input.TextFieldValue =
        draftStore.get(conversationId)

    fun setDraft(conversationId: String, value: androidx.compose.ui.text.input.TextFieldValue) {
        draftStore.save(conversationId, value)
    }

    fun setDraftIfVersionMatches(
        conversationId: String,
        value: androidx.compose.ui.text.input.TextFieldValue,
        expectedVersion: Long
    ) {
        draftStore.saveIfVersionMatches(conversationId, value, expectedVersion)
    }

    fun clearDraft(conversationId: String) {
        draftStore.clear(conversationId)
    }

    fun finishSubmittedDraft(conversationId: String, submittedText: String, liveDraft: androidx.compose.ui.text.input.TextFieldValue?): Boolean =
        draftStore.finishSubmission(conversationId, submittedText, liveDraft)

    fun restoreFailedDraft(conversationId: String, text: String, liveDraft: androidx.compose.ui.text.input.TextFieldValue?) =
        draftStore.restoreFailedSubmission(conversationId, text, liveDraft)

    fun searchConversations(query: String) {
        _searchQuery.value = query
    }

    fun addAttachment(attachment: ChatAttachment) {
        _attachments.value = _attachments.value + attachment
    }


    fun login() {
        loginToAgyHub()
    }

    fun logout() {
        logoutFromAgyHub()
        viewModelScope.launch {
            authPreferences.clearAuth()
        }
        _userEmail.value = null
        agyBackend.resetQuotaState()
    }


    private var sharedConversationLoadJob: Job? = null

    fun loadSharedConversationFromUri(context: Context, uri: Uri) {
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
    private suspend fun openRestoredWhenAgyReady(id: String) {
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

    fun cancelSharedConversationLoading() {
        sharedConversationLoadJob?.cancel()
        sharedConversationLoadJob = null
        _isSharedConversationLoading.value = false
        _sharedConversationPreview.value = null
    }

    fun dismissSharedConversation() {
        _sharedConversationPreview.value = null
    }

    fun dismissIncomingMarkdownPreview() {
        _incomingMarkdownPreview.value = null
    }

    fun loadMarkdownFromUri(context: Context, uri: Uri) {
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

    fun openFileInIdeDirectly(context: Context, uri: Uri) {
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

    override fun onCleared() {
        super.onCleared()
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        agyBackend.dispose()
        paseoBackend.close()
    }

    private companion object {
        /** An image picked in Files on a remote bridge is downloaded to be shrunk only up to this size (else: path only). */
        const val MAX_IMAGE_DOWNLOAD_BYTES = 50L * 1024 * 1024
    }
}
