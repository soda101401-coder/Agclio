package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentBackendRegistry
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
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import android.util.Log
import org.json.JSONObject
import java.util.UUID

typealias PendingToolApproval = ai.antigem.domain.model.PendingToolApproval

class ChatViewModel(application: Application) : AndroidViewModel(application), ai.antigem.data.agent.AgentRuntimeObservation {

    val authPreferences = AuthPreferences.getInstance(application)
    private val authPrefs get() = authPreferences
    private val store = ai.antigem.data.agent.ChatSessionStore()
    private val agentUiHooks = object : ai.antigem.data.agent.AgentUiHooks {
        override fun onChatFocusChanged(conversationId: String) {
            ai.antigem.ui.components.ToolCallExpansionCache.setChat(conversationId)
            ai.antigem.ui.components.CodeBlockExpansionCache.setChat(conversationId)
        }

        override fun onPrewarmMessages(messages: List<ChatMessage>) {
            ai.antigem.ui.chat.ChatFeedCache.prewarm(messages)
        }

        override fun onErrorMessage(message: String) {
            ai.antigem.ui.components.AppToastHelper.showToast(message, ai.antigem.ui.components.ChatToastType.ERROR)
        }
    }
    val paseoBackend = ai.antigem.data.agent.paseo.PaseoChatBackend(application, viewModelScope, store)
    val agyBackend: ai.antigem.data.agent.agy.AgyChatBackend = ai.antigem.data.agent.agy.AgyChatBackend(
        application = application,
        backendScope = viewModelScope,
        authPrefs = authPrefs,
        store = store,
        isNetworkConnectedProvider = { isNetworkConnected() },
        onHubOnline = { loadMcpServers() },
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
    private val acpPrefs = ai.antigem.data.agent.acp.AcpPreferences.get(application)
    val acpProviders = acpPrefs.providers
    val acpBackend = ai.antigem.data.agent.acp.AcpChatBackend.get(application)
    val siwcProvider = ai.antigem.data.agent.SiwcChatProvider(application, viewModelScope)
    private val backendRegistry = AgentBackendRegistry(
        agy = agyBackend,
        claude = claudeBackend,
        openCode = openCodeBackend,
        codex = codexBackend,
        paseo = paseoBackend,
        acp = acpBackend,
        siwc = siwcProvider
    )

    private val isAcpActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.ACP
    val activeAcp = combine(store.currentConversation, acpBackend.sessions) { conv, sessions ->
        conv?.takeIf { it.acpProvider != null && !it.paseo }?.id?.let(sessions::get)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    // Subscribe when the ACP session actually exists, not just when its conversation id changes.
    val activeChatQuota = activeAcp.map { it?.transcript?.conversation?.id }.distinctUntilChanged().flatMapLatest { id ->
        if (id == null) flowOf(null) else backendRegistry.controlBackend(id)?.quotas(id) ?: flowOf(null)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun refreshChatControlQuota() {
        store.currentConversation.value?.id?.let { backendRegistry.controlBackend(it)?.refreshQuotas(it) }
    }

    val activeControls: StateFlow<AgentChatControls?> = combine(store.currentConversation, activeAcp, siwcProvider.controls) { conversation, session, direct ->
        if (conversation?.siwcAccountId != null) direct?.takeIf { it.conversationId == conversation.id }
        else session?.transcript?.conversation?.id?.let { backendRegistry.controlBackend(it)?.controls(it) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        siwcProvider.refresh()
        viewModelScope.launch {
            siwcProvider.current.collect { conversation ->
                val visible = store.currentConversation.value
                if (conversation != null && visible != null && visible.siwcAccountId == conversation.siwcAccountId && visible.id == conversation.id) {
                    store.currentConversation.value = conversation
                }
            }
        }
        viewModelScope.launch {
            store.currentConversation.map { it?.id }.distinctUntilChanged().collect { id ->
                if (id != null) backendRegistry.controlBackend(id)?.connect(id)
            }
        }
        viewModelScope.launch {
            activeAcp.collect { session ->
                val conversation = session?.transcript?.conversation ?: return@collect
                if (store.currentConversation.value?.id == conversation.id) {
                    store.currentConversation.value = conversation
                }
            }
        }
    }

    private val isSiwcActive get() = store.currentConversation.value?.siwcAccountId != null
    private val isPaseoActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.PASEO
    private val isClaudeActive get() = !isSiwcActive && !isAcpActive && !isPaseoActive && store.currentConversation.value?.agent == AgentKind.CLAUDE
    private val isOpenCodeActive get() = !isSiwcActive && !isAcpActive && !isPaseoActive && store.currentConversation.value?.agent == AgentKind.OPENCODE
    private val isCodexActive get() = !isSiwcActive && !isAcpActive && !isPaseoActive && store.currentConversation.value?.agent == AgentKind.CODEX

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

    private val isClaudeEnabled get() = AgentKind.CLAUDE in enabledAgents.value
    private val isOpenCodeEnabled get() = AgentKind.OPENCODE in enabledAgents.value
    private val isCodexEnabled get() = AgentKind.CODEX in enabledAgents.value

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
        if (AgentKind.CLAUDE in agents) {
            claudeBackend.start()
            claudeAccount.refreshStatus()
        } else {
            claudeBackend.stop()
        }
        if (AgentKind.OPENCODE in agents) openCodeBackend.start() else openCodeBackend.stop()
        if (AgentKind.CODEX in agents) codexBackend.start() else codexBackend.stop()
        val cur = store.currentConversation.value
        if (cur == null || (cur.siwcAccountId == null && cur.acpProvider == null && cur.agent !in agents)) startNewChat()
        // Local Agent selection is applied to the individual native backends
        // above. Only the Hub needs the shared manager to reconcile its selection.
        // Never stop the Rust host or restart Android for a local Agent toggle.
        if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
            val server = ai.antigem.data.local.LocalServerManager
            if (firstChoice) {
                server.autoStartOnAppLaunch(app)
            } else if ((AgentKind.AGY in before) != (AgentKind.AGY in agents)) {
                if (AgentKind.AGY in agents) {
                    if (ai.antigem.data.local.RuntimeEnvironments.current(app).isInstalled) {
                        server.startServer(app)
                    }
                } else {
                    viewModelScope.launch {
                        try {
                            server.stopSelectedAgyHub()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            agentUiHooks.onErrorMessage(failure.message ?: "AGY Hub 停止未确认。")
                        }
                    }
                }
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

    private val noQuotas = MutableStateFlow<List<ModelQuota>>(emptyList())
    private val alwaysFalse = MutableStateFlow(false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> routed(
        agy: StateFlow<T>, claude: StateFlow<T>, openCode: StateFlow<T>, codex: StateFlow<T>,
        paseo: StateFlow<T>? = null,
        siwc: StateFlow<T>? = null,
        acpFallback: T,
        acp: (ai.antigem.data.agent.acp.AcpChatBackend.SessionState) -> T,
    ): StateFlow<T> {
        val nativeFlows = listOf(agy, claude, openCode, codex)
        return store.currentConversation.map { conversation ->
            // Native flows already follow their own focused chat. Only a change of
            // owner, native backend or ACP session requires a new subscription.
            val owner = backendRegistry.ownerOf(conversation)
            Triple(owner, backendRegistry.nativeIndex(conversation?.agent),
                conversation?.id?.takeIf { owner == AgentBackendRegistry.Owner.ACP || owner == AgentBackendRegistry.Owner.SIWC })
        }.distinctUntilChanged().flatMapLatest { (owner, index, id) ->
            when {
                owner == AgentBackendRegistry.Owner.SIWC -> if (siwc == null) flowOf(acpFallback) else
                    combine(siwc, siwcProvider.current) { value, focused -> if (focused?.id == id) value else acpFallback }
                owner == AgentBackendRegistry.Owner.ACP ->
                    acpBackend.sessions.map { sessions ->
                        val session = id?.let(sessions::get)
                        if (session != null) acp(session) else acpFallback
                    }
                owner == AgentBackendRegistry.Owner.PASEO && paseo != null -> paseo
                else -> nativeFlows[index]
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, agy.value)
    }

    private val noQueued = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())

    private fun agentOf(conversationId: String): AgentKind =
        allConversations.value.find { it.id == conversationId }?.agent
            ?: store.currentConversation.value?.takeIf { it.id == conversationId }?.agent
            ?: AgentKind.AGY

    fun setNewChatAgent(agent: AgentKind) {
        claudePrefs.setNewChatAgent(agent)
        val cur = store.currentConversation.value
        val isFreshChat = cur == null || (cur.title == "New Chat" && messages.value.isEmpty())
        if (cur?.siwcAccountId != null || cur?.paseo == true || (isFreshChat && cur?.agent != agent)) startNewChat(agent)
    }

    // ==================== ANTIGRAVITY (AGY) — delegated to data/agent/agy ====================

    override val systemConnectionState = agyBackend.systemConnectionState
    val hasReceivedInitialSync = agyBackend.hasReceivedInitialSync
    val isConversationsLoading = agyBackend.isConversationsLoading
    val artifacts = agyBackend.artifacts
    val pendingApprovals = combine(store.currentConversation, agyBackend.pendingApprovals) { conversation, pending ->
        if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.NATIVE &&
            conversation?.agent == AgentKind.AGY) pending else emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val isStreaming = routed(agyBackend.isStreaming, claudeBackend.isStreaming, openCodeBackend.isStreaming, codexBackend.isStreaming, paseoBackend.isStreaming, siwc = siwcProvider.streaming, acpFallback = false, acp = { it.generating })
    private val paseoContextState = combine(store.currentConversation, paseoBackend.usage) { conversation, usage ->
        val value = conversation?.takeIf { it.paseo }?.id?.let(usage::get)
        fun metric(tokens: Long?): ai.antigem.domain.model.MetricValue<Int> =
            tokens?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.let {
                ai.antigem.domain.model.MetricValue.exact(it.toInt())
            } ?: ai.antigem.domain.model.MetricValue.unknown()
        ai.antigem.domain.model.ContextWindowState(
            currentTokens = metric(value?.contextUsed),
            maxContextTokens = metric(value?.contextMax)
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ai.antigem.domain.model.ContextWindowState.EMPTY)
    val activeReportedUsage = combine(store.currentConversation, paseoBackend.usage) { conversation, usage ->
        conversation?.takeIf { it.paseo }?.let { current ->
            val value = usage[current.id]
            ai.antigem.domain.model.ReportedTokenUsage(value?.input, value?.output, value?.cacheRead)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeContextState = routed(
        agyBackend.contextState,
        claudeBackend.contextState,
        openCodeBackend.contextState,
        codexBackend.contextState,
        paseoContextState,
        acpFallback = ai.antigem.domain.model.ContextWindowState.EMPTY,
        acp = { session -> session.contextSnapshot() }
    )
    val activeSessionUsage = routed(agyBackend.sessionUsage, claudeBackend.sessionUsage,
        openCodeBackend.sessionUsage, codexBackend.sessionUsage, ai.antigem.data.agent.EmptyAgentTelemetry.sessionUsage,
        acpFallback = ai.antigem.domain.model.SessionUsageSummary.EMPTY,
        acp = { session -> session.sessionUsageSnapshot() })

    override val activeRunStates: StateFlow<Map<String, ai.antigem.domain.model.AgentRunSnapshot>> =
        combine(
            combine(agyBackend.runState, claudeBackend.runState, openCodeBackend.runState, codexBackend.runState) { agy, claude, openCode, codex ->
                listOf(agy, claude, openCode, codex)
            },
            acpBackend.sessions,
            paseoBackend.runStates, siwcProvider.runState,
        ) { native, acpSessions, paseo, siwc ->
            buildMap {
                native.forEach { snapshot ->
                    if (snapshot.conversationId.isNotBlank()) put(snapshot.conversationId, snapshot)
                }
                acpSessions.forEach { (id, session) -> put(id, session.runSnapshot()) }
                putAll(paseo)
                if (siwc.conversationId.isNotBlank()) put(siwc.conversationId, siwc)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val activeRunState = combine(store.currentConversation, activeRunStates) { conversation, snapshots ->
        conversation?.id?.let(snapshots::get) ?: ai.antigem.domain.model.AgentRunSnapshot.IDLE
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ai.antigem.domain.model.AgentRunSnapshot.IDLE)

    val chatDisplayPolicy: StateFlow<ai.antigem.domain.model.ChatDisplayPolicy>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.policy

    init {
        ai.antigem.data.preferences.ChatDisplayPrefs.init(application)
    }

    fun setChatDisplayMode(mode: ai.antigem.domain.model.ChatDisplayMode) {
        ai.antigem.data.preferences.ChatDisplayPrefs.setMode(mode)
    }

    fun updateChatDisplayPolicy(policy: ai.antigem.domain.model.ChatDisplayPolicy) {
        ai.antigem.data.preferences.ChatDisplayPrefs.update(policy)
    }

    fun refreshCurrentConversation() {
        val conv = store.currentConversation.value ?: return
        if (conv.id.isNotBlank()) {
            selectConversation(conv.id)
        }
    }
    val availableModels = routed(agyBackend.availableModels, claudeBackend.availableModels, openCodeBackend.chatAvailableModels, codexBackend.availableModels, siwc = siwcProvider.models, acpFallback = emptyList(), acp = { acpBackend.controls(it.transcript.conversation.id)?.models.orEmpty() })
    val enabledModels = routed(agyBackend.enabledModels, claudeBackend.availableModels, openCodeBackend.chatAvailableModels, codexBackend.availableModels, siwc = siwcProvider.models, acpFallback = emptyList(), acp = { acpBackend.controls(it.transcript.conversation.id)?.models.orEmpty() })
    val isRefreshingModels = routed(agyBackend.isRefreshingModels, claudeBackend.isRefreshingModels, openCodeBackend.chatIsRefreshingModels, codexBackend.isRefreshingModels, siwc = siwcProvider.loading, acpFallback = true, acp = { it.connecting })
    val selectedModelId = routed(agyBackend.selectedModelId, claudeBackend.selectedModelId, openCodeBackend.selectedModelId, codexBackend.selectedModelId, siwc = siwcProvider.modelId, acpFallback = "", acp = { acpBackend.controls(it.transcript.conversation.id)?.modelId.orEmpty() })
    val preferredModelName = agyBackend.preferredModelName
    /**
     * Claude's plan limits as the model pill's quota: the 5-hour limit, or the weekly one (the user's choice in the
     * model sheet). A model with its own weekly share (Fable) shows the tighter of its share and the all-models limit.
     */
    val claudeChatUsage = combine(store.currentConversation, claudeAccount.usage, claudeAccount.sessionAccount) { conv, defaults, native ->
        if (conv?.agent != AgentKind.CLAUDE || !claudeBackend.requiresNativeAccount(conv.id)) defaults
        else native?.takeIf { it.sessionId == conv.id && it.runtimeId == claudeBackend.nativeRuntimeId(conv.id) }?.usage
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun refreshClaudeChatAccount(force: Boolean = false) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE && it.acpProvider == null && !it.paseo } ?: return
        if (claudeBackend.requiresNativeAccount(conv.id)) {
            val runtimeId = claudeBackend.nativeRuntimeId(conv.id)
            if (runtimeId == null) claudeAccount.clearSessionAccount()
            else claudeAccount.refreshSessionAccount(conv.id, runtimeId, force)
        } else {
            claudeAccount.clearSessionAccount()
            if (force) claudeAccount.refreshUsage(force = true, recheckSignIn = true)
            else claudeAccount.refreshStatus()
        }
    }

    private val claudeQuotas: StateFlow<List<ModelQuota>> =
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
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** Codex's plan limits as the model pill's quota (the account's limits apply to every model). */
    private val codexQuotas: StateFlow<List<ModelQuota>> = combine(codexBackend.selectedModelId, codexBackend.chatRateLimits) { modelId, limits ->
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
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val quotas = routed(agyBackend.quotas, claudeQuotas, noQuotas, codexQuotas, acpFallback = emptyList(), acp = { emptyList() })
    val quotaSummary = agyBackend.quotaSummary
    val isLoadingConversation = routed(agyBackend.isLoadingConversation, claudeBackend.isLoadingConversation, openCodeBackend.isLoadingConversation, codexBackend.isLoadingConversation, siwc = siwcProvider.historyBusy, acpFallback = true, acp = { it.busy && it.transcript.messages.isEmpty() })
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
    fun loginToAgyHub(force: Boolean = false) = agyBackend.loginToAgyHub(force)
    fun logoutFromAgyHub() = agyBackend.logoutFromAgyHub()
    val activeInstances = agyBackend.activeInstances
    /**
     * Keeps the screen on while an agent is running.
     */
    private val nativeGenerationOrTaskActive = combine(
        agyBackend.isAnyGenerationOrTaskActive,
        claudeBackend.isCurrentChatActivelyRunning,
        claudeBackend.conversations,
        combine(
            openCodeBackend.isCurrentChatActivelyRunning, openCodeBackend.conversations,
            codexBackend.isCurrentChatActivelyRunning, codexBackend.conversations
        ) { ocTurn, ocChats, cxTurn, cxChats ->
            ocTurn || ocChats.any { it.isRunning } || cxTurn || cxChats.any { it.isRunning }
        }
    ) { agy, claudeTurn, claudeChats, openCodeOrCodex ->
        agy || claudeTurn || claudeChats.any { it.isRunning } || openCodeOrCodex
    }
    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        nativeGenerationOrTaskActive, paseoBackend.conversations, acpBackend.sessions, siwcProvider.conversations,
    ) { active, paseo, acp, siwc ->
        active || paseo.any { it.isRunning } || acp.values.any { it.busy } || siwc.any { it.isRunning }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Why the screen is kept on, one line per cause (same conditions as [isAnyGenerationOrTaskActive]); shown when
     * the screen-on icon in the chat bar is tapped.
     */
    val screenAwakeReasons: StateFlow<List<String>> = combine(
        combine(agyBackend.conversations, agyBackend.activeInstances, ::Pair),
        combine(claudeBackend.isCurrentChatActivelyRunning, claudeBackend.currentConversation, ::Pair),
        claudeBackend.conversations,
        combine(openCodeBackend.isCurrentChatActivelyRunning, openCodeBackend.conversations, ::Pair),
        combine(codexBackend.isCurrentChatActivelyRunning, codexBackend.conversations, ::Pair),
    ) { (agyChats, instances), (claudeTurn, current), claudeChats, (openCodeTurn, openCodeSessions), (codexTurn, codexSessions) ->
        fun names(titles: List<String>): String {
            val shown = titles.map { "“${it.ifBlank { getApplication<Application>().getString(R.string.main_ui_untitled_chat) }.take(40)}”" }.take(2).joinToString(", ")
            return if (titles.size > 2) getApplication<Application>().getString(R.string.main_ui_and_more, shown, titles.size - 2) else shown
        }
        buildList {
            val agyWorking = agyChats.filter { it.isRunning }
            val agyBackground = agyChats.filter { !it.isRunning && (it.notFullyIdle || it.hasActivity) }
            if (agyWorking.isNotEmpty()) add(getApplication<Application>().getString(R.string.main_ui_antigravity_is_working_in, names(agyWorking.map { it.title })))
            if (agyBackground.isNotEmpty()) add(getApplication<Application>().getString(R.string.main_ui_antigravity_has_background_work_in, names(agyBackground.map { it.title })))
            val listed = (agyWorking + agyBackground).map { it.id }.toSet()
            val otherInstances = instances.count { it.conversationId !in listed }
            if (otherInstances > 0) add(if (otherInstances == 1) getApplication<Application>().getString(R.string.main_ui_an_antigravity_instance_is_running) else getApplication<Application>().getString(R.string.main_ui_antigravity_instances_are_running, otherInstances))
            val claudeOpen = current?.takeIf { claudeTurn && it.agent == AgentKind.CLAUDE }
            if (claudeOpen != null) add(getApplication<Application>().getString(R.string.main_ui_claude_is_replying_in, names(listOf(claudeOpen.title))))
            val claudeOthers = claudeChats.filter { it.isRunning && it.id != claudeOpen?.id }
            if (claudeOthers.isNotEmpty()) add(getApplication<Application>().getString(R.string.main_ui_claude_is_working_in, names(claudeOthers.map { it.title })))
            if (claudeTurn && claudeOpen == null && claudeOthers.isEmpty()) add(getApplication<Application>().getString(R.string.main_ui_claude_is_replying))
            val openCodeChats = openCodeSessions.filter { it.isRunning }
            if (openCodeChats.isNotEmpty()) add(getApplication<Application>().getString(R.string.main_ui_opencode_is_working_in, names(openCodeChats.map { it.title })))
            else if (openCodeTurn) add(getApplication<Application>().getString(R.string.main_ui_opencode_is_replying))
            val codexChats = codexSessions.filter { it.isRunning }
            if (codexChats.isNotEmpty()) add(getApplication<Application>().getString(R.string.main_ui_codex_is_working_in, names(codexChats.map { it.title })))
            else if (codexTurn) add(getApplication<Application>().getString(R.string.main_ui_codex_is_replying))
        }
    }.combine(paseoBackend.conversations) { reasons, paseo ->
            val active = paseo.filter { it.isRunning }
            if (active.isEmpty()) reasons else reasons + "Paseo Agent 正在运行：${active.take(3).joinToString { it.title }}"
        }
        .combine(acpBackend.sessions) { reasons, sessions ->
            val active = sessions.values.filter { it.busy }
            if (active.isEmpty()) reasons else reasons + "ACP Agent 正在运行：${active.take(3).joinToString { it.transcript.conversation.title }}"
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val isCurrentChatActivelyRunning = routed(agyBackend.isCurrentChatActivelyRunning, claudeBackend.isCurrentChatActivelyRunning, openCodeBackend.isCurrentChatActivelyRunning, codexBackend.isCurrentChatActivelyRunning, paseoBackend.isStreaming, siwc = siwcProvider.streaming, acpFallback = false, acp = { it.busy && !it.connecting })
    val isCurrentChatBackgroundActive = routed(agyBackend.isCurrentChatBackgroundActive, alwaysFalse, alwaysFalse, alwaysFalse, acpFallback = false, acp = { false })
    fun terminateInstance(conversationId: String) {
        if (siwcProvider.owns(conversationId)) siwcProvider.stop(conversationId)
        else if (backendRegistry.ownsAcp(conversationId)) acpBackend.cancel(conversationId)
        else if (allConversations.value.any { it.id == conversationId && it.paseo }) paseoBackend.stopAgent(conversationId)
        else agyBackend.terminateInstance(conversationId)
    }
    fun retryConnections() {
        if (isSiwcActive) { reconnectChatControls(); return }
        if (isAcpActive) {
            store.currentConversation.value?.id?.let(acpBackend::open)
            return
        }
        agyBackend.retryConnections()
        if (isClaudeActive) claudeBackend.retryConnections()
        val remote = AuthPreferences.isRemoteEndpoint()
        if (isOpenCodeEnabled && (remote || isOpenCodeActive)) openCodeBackend.retryConnections()
        if (isCodexEnabled && (remote || isCodexActive)) codexBackend.retryConnections()
    }
    fun onAppForegrounded() {
        siwcProvider.refresh()
        agyBackend.onAppForegrounded()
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
        store.currentConversation.value?.id?.takeIf(backendRegistry::ownsAcp)?.let(acpBackend::ensureConnected)
    }
    fun canChangeWorkingDirectory(conversation: Conversation?): Boolean =
        conversation?.acpProvider != null ||
            (conversation?.agent == AgentKind.CODEX && conversation.siwcAccountId == null && !conversation.paseo && codexBackend.canChangeWorkingDirectory())

    fun changeWorkingDirectory(conversationId: String, path: String): String? =
        if (backendRegistry.ownsAcp(conversationId)) acpBackend.changeWorkingDirectory(conversationId, path)
        else codexBackend.changeWorkingDirectory(conversationId, path)

    fun onProjectChanged(projectPath: String) {
        if (isSiwcActive) return
        if (isAcpActive) {
            store.currentConversation.value?.id?.let { acpBackend.updateWorkspace(it, projectPath) }
            return
        }
        if (currentConversation.value?.paseo == true) paseoBackend.setDraftProject(projectPath)
        else if (isCodexActive && codexBackend.canChangeWorkingDirectory()) codexBackend.updateWorkspace(projectPath)
        else agyBackend.onProjectChanged(projectPath)
    }
    /** Shared selection path for chat workspace controls; publish global project only after ACP accepts. */
    fun selectChatWorkspace(project: ai.antigem.data.daemon.ProjectItem?): Boolean {
        val conversation = store.currentConversation.value
        if (conversation?.siwcAccountId != null) return false
        if (conversation?.acpProvider != null) {
            if (project == null || !acpBackend.updateWorkspace(conversation.id, project.path)) {
                agentUiHooks.onErrorMessage("当前 ACP 会话的工作区已绑定，无法切换。")
                return false
            }
        } else {
            if (conversation?.paseo != true && (conversation == null || conversation.agent == AgentKind.AGY)) {
                agyBackend.setNewChatCloudProject(null)
            }
            onProjectChanged(project?.path.orEmpty())
        }
        ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(project)
        return true
    }

    fun startNewChat() {
        val direct = store.currentConversation.value?.siwcAccountId
        if (direct != null) { openSiwcChat(direct, fresh = true); return }
        startNewChat(newChatAgent.value.takeIf { it in enabledAgents.value }
            ?: if (AgentKind.AGY in enabledAgents.value) AgentKind.AGY else enabledAgents.value.firstOrNull() ?: AgentKind.AGY)
    }

    private var siwcNavigation: Job? = null

    fun openSiwcChat(accountId: String, id: String? = null, fresh: Boolean = false) {
        siwcNavigation?.cancel()
        val origin = store.currentConversation.value?.id
        siwcNavigation = viewModelScope.launch {
            try {
                val conversation = siwcProvider.open(accountId, id, fresh)
                if (conversation == null) {
                    agentUiHooks.onErrorMessage("ChatGPT: unable to open this conversation. Check account authorization or wait for its current response.")
                    return@launch
                }
                if (store.currentConversation.value?.id != origin) return@launch
                saveCurrentAttachments()
                detachOtherBackends()
                store.currentConversation.value = conversation
                restoreAttachmentsFor(conversation.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { agentUiHooks.onErrorMessage(failure.message ?: "ChatGPT connection failed") }
        }
    }

    fun focusSiwcCurrent() {
        val conversation = siwcProvider.active.value?.currentConversation?.value ?: return
        if (store.currentConversation.value?.siwcAccountId != conversation.siwcAccountId) return
        saveCurrentAttachments()
        store.currentConversation.value = conversation
        restoreAttachmentsFor(conversation.id)
    }

    private fun detachOtherBackends(keep: AgentKind? = null) = backendRegistry.detachAllExcept(keep)

    private fun saveCurrentAttachments() {
        val id = store.currentConversation.value?.id?.takeIf { it.isNotBlank() } ?: return
        val current = _attachments.value
        if (current.isEmpty()) _conversationAttachments.remove(id)
        else _conversationAttachments[id] = current
    }

    private fun restoreAttachmentsFor(conversationId: String?) {
        val restored = conversationId?.takeIf { it.isNotBlank() }?.let { _conversationAttachments[it] }.orEmpty()
        _attachments.value = restored
    }

    /** New chat with [agent] (e.g. `/clear` in a Claude chat), without changing the new-chat default. */
    fun startNewChat(agent: AgentKind) = startNewChat(agent, nativeOnly = false)

    fun startCloudChat(projectId: String) {
        startNewChat(AgentKind.AGY, nativeOnly = true)
        agyBackend.setNewChatCloudProject(projectId)
    }

    private fun startNewChat(
        agent: AgentKind,
        nativeOnly: Boolean,
        provider: ai.antigem.data.agent.acp.AcpProvider? = if (nativeOnly) null else acpPrefs.provider(agent),
    ) {
        siwcNavigation?.cancel()
        saveCurrentAttachments()
        if (provider != null) {
            acpBackend.executionUnavailable()?.let { agentUiHooks.onErrorMessage(it); return }
            val workspace = store.currentConversation.value?.workspaceUri?.takeIf { it.isNotBlank() }
                ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path.orEmpty()
            detachOtherBackends()
            paseoBackend.detach()
            restoreAttachmentsFor(null)
            store.currentConversation.value = acpBackend.create(agent, provider, workspace)
            return
        }
        detachOtherBackends(keep = agent)
        restoreAttachmentsFor(null)
        backendOf(agent).startNewChat()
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
        detachOtherBackends(keep = null)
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
    fun selectConversation(id: String) {
        val direct = allConversations.value.firstOrNull { it.id == id }?.siwcAccountId
            ?: store.currentConversation.value?.takeIf { it.id == id }?.siwcAccountId
        if (direct != null) { openSiwcChat(direct, id); return }
        siwcNavigation?.cancel()
        val switching = store.currentConversation.value?.id != id
        if (switching) saveCurrentAttachments()
        if (backendRegistry.ownsAcp(id)) {
            detachOtherBackends()
            paseoBackend.detach()
            store.currentConversation.value = acpBackend.sessions.value.getValue(id).transcript.conversation
            acpBackend.ensureConnected(id)
            if (switching) restoreAttachmentsFor(id)
            return
        }
        if (allConversations.value.any { it.id == id && it.paseo }) {
            detachOtherBackends(keep = null)
            paseoBackend.selectConversation(id)
            if (switching) restoreAttachmentsFor(id)
            return
        }
        val agent = agentOf(id)
        detachOtherBackends(keep = agent)
        backendOf(agent).selectConversation(id)
        if (switching) restoreAttachmentsFor(id)
    }
    fun startPersistentStream(conversationId: String) {
        if (!backendRegistry.ownsAcp(conversationId) && agentOf(conversationId) == AgentKind.AGY &&
            store.currentConversation.value?.takeIf { it.id == conversationId }?.paseo != true) {
            agyBackend.startPersistentStream(conversationId)
        }
    }
    fun deleteConversation(id: String) {
        if (siwcProvider.owns(id) || store.currentConversation.value?.let { it.id == id && it.siwcAccountId != null } == true) {
            viewModelScope.launch {
                if (!siwcProvider.delete(id)) {
                    agentUiHooks.onErrorMessage("ChatGPT: unable to delete this conversation.")
                    return@launch
                }
                draftStore.clear(id)
                _conversationAttachments.remove(id)?.forEach { discardAttachment(it) }
                if (store.currentConversation.value?.id == id) {
                    _attachments.value.forEach { discardAttachment(it) }
                    _attachments.value = emptyList()
                    val next = siwcProvider.active.value?.currentConversation?.value
                    if (next != null && next.id != id) store.currentConversation.value = next
                    else startNewChat(newChatAgent.value)
                }
            }
            return
        }
        if (allConversations.value.any { it.id == id && it.paseo }) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo 会话由 Daemon 保管；这里不删除其历史记录。", ai.antigem.ui.components.ChatToastType.INFO)
            return
        }
        if (backendRegistry.ownsAcp(id)) {
            acpBackend.delete(id)
        } else backendOf(agentOf(id)).deleteConversation(id)
        draftStore.clear(id)
        _conversationAttachments.remove(id)?.forEach { discardAttachment(it) }
        if (store.currentConversation.value?.id == id) {
            val activeAtts = _attachments.value
            _attachments.value = emptyList()
            activeAtts.forEach { discardAttachment(it) }
            if (isAcpActive) startNewChat()
        }
        // files the app copied for this chat go with it (never the user's own files picked in Files)
        val copies = ai.antigem.data.files.AttachedFiles.takeCopiesOf(getApplication(), id)
        if (copies.isNotEmpty()) viewModelScope.launch(Dispatchers.IO) { ai.antigem.data.files.FileExplorerApi.delete(copies) }
        // Agent memory: its history file goes too (memories it saved stay)
        ai.antigem.data.memory.MemorySync.onChatDeleted(id)
    }
    fun forkConversation(id: String) {
        if (siwcProvider.owns(id)) { agentUiHooks.onErrorMessage("ChatGPT: conversation fork is not supported."); return }
        if (backendRegistry.ownsAcp(id)) {
            if (!acpBackend.canFork(id)) agentUiHooks.onErrorMessage("当前 ACP 尚未开放可安全使用的原生分叉。")
            else acpBackend.fork(id) { created -> selectConversation(created) }
            return
        }
        if (allConversations.value.any { it.id == id && it.paseo }) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo 会话暂不支持在本地分叉。", ai.antigem.ui.components.ChatToastType.INFO)
            return
        }
        saveCurrentAttachments()
        val agent = agentOf(id)
        detachOtherBackends(keep = agent)
        restoreAttachmentsFor(null)
        backendOf(agent).forkConversation(id)
    }
    fun draftProtocolChoices(agent: AgentKind) = buildList {
        add(ai.antigem.data.agent.AgentControlChoice("", "原生协议"))
        if (ai.antigem.data.agent.acp.AcpPreferences.builtIn(agent) != null) add(ai.antigem.data.agent.AgentControlChoice("acp", "ACP"))
        for (provider in acpProviders.value.filter { it.enabled }) {
            add(ai.antigem.data.agent.AgentControlChoice(provider.id, provider.name))
        }
    }

    fun draftProtocolSelection(conversation: Conversation?): String =
        conversation?.acpProvider?.let { id ->
            if (ai.antigem.data.agent.acp.AcpPreferences.builtIn(conversation.agent)?.id == id) "acp" else id
        }.orEmpty()

    fun changeDraftProtocol(agent: AgentKind, protocol: String) {
        val current = store.currentConversation.value
        if (current?.siwcAccountId != null || current?.paseo == true || current?.cloudProjectId != null || !messages.value.isEmpty()) return
        if (current != null && current.title != "New Chat") return
        val acpSession = current?.let { acpBackend.sessions.value[it.id] }
        if (acpSession?.transcript?.messages?.isNotEmpty() == true || (acpSession?.busy == true && !acpSession.connecting)) return
        if (protocol.isNotEmpty()) acpBackend.executionUnavailable()?.let { agentUiHooks.onErrorMessage(it); return }
        if (draftProtocolChoices(agent).none { it.id == protocol }) return
        val oldKey = current?.id ?: "new"
        val draft = getDraft(oldKey)
        val previousAttachments = _attachments.value
        val provider = when (protocol) {
            "" -> null
            "acp" -> ai.antigem.data.agent.acp.AcpPreferences.builtIn(agent) ?: return
            else -> acpPrefs.registered(protocol) ?: return
        }
        startNewChat(agent, nativeOnly = provider == null, provider = provider)
        if (current?.id != null && store.currentConversation.value?.id == current.id) return
        setDraft(store.currentConversation.value?.id ?: "new", draft)
        _attachments.value = previousAttachments
        if (current?.acpProvider != null) {
            clearDraft(current.id)
            _conversationAttachments.remove(current.id)
            acpBackend.delete(current.id)
        }
    }

    fun reconnectChatControls() {
        store.currentConversation.value?.id?.let { backendRegistry.controlBackend(it)?.connect(it) }
    }

    fun selectChatOption(optionId: String, choiceId: String) {
        store.currentConversation.value?.id?.let { backendRegistry.controlBackend(it)?.selectOption(it, optionId, choiceId) }
    }

    fun answerChatApproval(requestId: String, choiceId: String?) {
        store.currentConversation.value?.id?.let { backendRegistry.controlBackend(it)?.answerApproval(it, requestId, choiceId) }
    }

    fun selectModel(modelId: String) = backendRegistry.selectModel(store.currentConversation.value, modelId)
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
        val localRuntimeId = if (conv?.siwcAccountId == null && !paseo && !AuthPreferences.isRemoteEndpoint() && conv?.isCloud != true) {
            val bound = conv?.let {
                when {
                    it.acpProvider != null -> acpBackend.sessions.value[it.id]?.let { session ->
                        session.transcript.runtimeId ?: RuntimeEnvironments.appRuntime(app).id
                    }
                    it.agent == AgentKind.CODEX -> codexBackend.nativeRuntimeId(it.id)
                    it.agent == AgentKind.OPENCODE -> openCodeBackend.nativeRuntimeId(it.id)
                    it.agent == AgentKind.CLAUDE -> runCatching {
                        ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(app, it.id)
                    }.getOrElse { "" } // Ambiguous/unavailable ownership must not become the default.
                    it.agent == AgentKind.AGY -> agyBackend.nativeRuntimeId(it.id)
                    else -> null
                }
            }
            bound ?: RuntimeEnvironments.current(app).id
        } else null
        val hostKey = if (conv?.siwcAccountId != null) "siwc:${conv.siwcAccountId}" else if (paseo) {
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
        onOutcome: ((SendMessageResult) -> Unit)? = null
    ): SendMessageResult {
        if (nativeTerminalOpen) {
            agentUiHooks.onErrorMessage("请先结束原生终端交接，再发送消息。")
            return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
        }
        val origin = currentSendOrigin()
        val pending = uploadJobs.values.toList()
        if (pending.isEmpty() && !_isUploadingAttachment.value) {
            val result = sendNow(content, paseoTurnBehavior, origin)
            onOutcome?.invoke(result)
            return result
        }
        viewModelScope.launch {
            for (job in pending) job.join()
            _isUploadingAttachment.first { !it }
            val now = currentSendOrigin()
            if (nativeTerminalOpen || !origin.snapshot().matchesDestination(now.snapshot())) {
                ai.antigem.ui.components.AppToastHelper.showToast(
                    "会话、运行环境、附件或终端状态已变化，已取消自动发送，请确认后重新发送。",
                    ai.antigem.ui.components.ChatToastType.INFO
                )
                onOutcome?.invoke(SendMessageResult.CANCELLED_ORIGIN_CHANGED)
                return@launch
            }
            val result = sendNow(content, paseoTurnBehavior, origin)
            onOutcome?.invoke(result)
        }
        return SendMessageResult.QUEUED_FOR_UPLOAD
    }

    private fun sendNow(
        content: String,
        paseoTurnBehavior: String? = null,
        origin: SendOrigin = currentSendOrigin()
    ): SendMessageResult {
        if (nativeTerminalOpen || !origin.snapshot().matchesDestination(currentSendOrigin().snapshot())) {
            return SendMessageResult.CANCELLED_ORIGIN_CHANGED
        }
        val batchAttachments = _attachments.value.filter { it.id in origin.attachmentIds }
        if (content.isBlank() && batchAttachments.isEmpty()) {
            return SendMessageResult.REJECTED
        }
        if (store.currentConversation.value?.siwcAccountId != null) {
            val id = origin.conversationId ?: return SendMessageResult.REJECTED
            if (!siwcProvider.sendPrompt(id, content, batchAttachments)) return SendMessageResult.REJECTED
            val sentIds = batchAttachments.map { it.id }.toSet()
            _attachments.update { list -> list.filterNot { it.id in sentIds } }
            return SendMessageResult.SUBMITTED
        }
        if (origin.acpProvider != null) {
            val record = origin.conversationId?.let { acpBackend.sessions.value[it] }
            if (record?.transcript?.provider?.id != origin.acpProvider ||
                store.currentConversation.value?.acpProvider != origin.acpProvider) {
                agentUiHooks.onErrorMessage("ACP 会话归属已变化或记录不可用，请重新打开该会话。")
                return SendMessageResult.REJECTED
            }
        }
        origin.conversationId?.let { id ->
            backendRegistry.controlBackend(id)?.let { backend ->
                val nativeAgy = acpBackend.sessions.value[id]?.transcript?.provider?.id == "agy"
                // Native AGY owns slash commands and skills, including their arguments.
                val prompt = if (nativeAgy) content else PromptExpansion.expand(content)
                val ok = runCatching { backend.sendPrompt(id, prompt, batchAttachments) }.getOrDefault(false)
                if (!ok) return SendMessageResult.REJECTED
                val sentIds = batchAttachments.map { it.id }.toSet()
                _attachments.update { list -> list.filterNot { it.id in sentIds } }
                return SendMessageResult.SUBMITTED
            }
        }
        // A missing ACP binding must never turn an ACP prompt into a native request.
        if (origin.acpProvider != null) return SendMessageResult.REJECTED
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
                    val (prompt, fp) = gc.prepare("paseo:$server:$id", hasEarlier, content, includeBuiltIn = false)
                    prompt to { acceptedId: String ->
                        fp?.let { gc.markAccepted("paseo:$server:$acceptedId", it, includeBuiltIn = false) }
                    }
                }
            }.isSuccess
            if (!dispatched) return SendMessageResult.REJECTED
            val sentIds = batchAttachments.map { it.id }.toSet()
            _attachments.update { list -> list.filterNot { it.id in sentIds } }
            return SendMessageResult.SUBMITTED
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
        val typed = PromptExpansion.expand(content)
        val expanded = if (wireRefs.isEmpty()) typed
            else listOf(typed, ai.antigem.data.files.AttachedFiles.block(wireRefs)).filter { it.isNotBlank() }.joinToString("\n\n")
        if (expanded.isBlank()) return SendMessageResult.REJECTED
        rememberCopies(chatId, refs, origin)
        val gc = ai.antigem.data.context.GlobalContext
        val facts = targetRuntime?.promptFacts
        val localFacts = facts != null
        val nativeSlash = content.trimStart().startsWith("/")
        val (prompt, fp) = if (nativeSlash) expanded to null else
            gc.prepare(chatId, messages.value.any { it.role == MessageRole.USER }, expanded, includeBuiltIn = localFacts, facts = facts)
        return if (runCatching {
            backendRegistry.backendOf(origin.agent).sendMessageWithReceipt(prompt) { acceptedId ->
                if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                    gc.markAccepted(acceptedId, fp, includeBuiltIn = localFacts, facts = facts)
            }
        }.isSuccess) SendMessageResult.SUBMITTED else SendMessageResult.REJECTED
    }

    /** The copies a sent message uses are kept under its chat (a new chat once it has its id), so deleting the chat deletes them. */
    private fun rememberCopies(
        chatId: String?,
        refs: List<ai.antigem.data.files.AttachedFiles.Ref>,
        origin: SendOrigin = currentSendOrigin()
    ) {
        // sent: these copies now belong to the chat, not to chips that could still be removed
        uploadFolders.keys.removeAll(origin.attachmentIds)
        if (refs.none { ai.antigem.data.files.AttachedFiles.isUploadCopy(it.path) }) return
        val app = getApplication<Application>()
        if (!chatId.isNullOrBlank()) {
            ai.antigem.data.files.AttachedFiles.rememberCopies(app, chatId, refs)
            return
        }
        viewModelScope.launch {
            withTimeoutOrNull(120_000) {
                currentConversation.first {
                    it != null && it.id.isNotBlank() && it.agent == origin.agent && it.paseo == origin.paseo
                }
            }?.id?.let { ai.antigem.data.files.AttachedFiles.rememberCopies(app, it, refs) }
        }
    }
    /** Editing the first message drops the hidden context with it: send it again with the next message. */
    private fun forgetContextIfFirst(targetId: String) {
        val firstUser = messages.value.firstOrNull { it.role == MessageRole.USER } ?: return
        if (firstUser.id == targetId) ai.antigem.data.context.GlobalContext.forget(currentConversation.value?.id)
    }

    fun retryMessage(messageId: String) = when {
        isSiwcActive -> agentUiHooks.onErrorMessage("ChatGPT: retry is not supported; send a new message.")
        isAcpActive -> agentUiHooks.onErrorMessage("ACP 会话暂不支持重新生成。")
        isPaseoActive -> ai.antigem.ui.components.AppToastHelper.showToast("请在 Paseo Agent 会话中继续发送消息。", ai.antigem.ui.components.ChatToastType.INFO)
        isClaudeActive -> claudeBackend.regenerate(messageId)
        isOpenCodeActive -> openCodeBackend.regenerate(messageId)
        isCodexActive -> codexBackend.regenerate(messageId)
        else -> agyBackend.retryMessage(messageId)
    }
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
        if (isSiwcActive) return
        if (isAcpActive) {
            agentUiHooks.onErrorMessage("ACP 会话暂不支持回退已发送消息。")
            return
        }
        if (isPaseoActive) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo 时间线消息不能由 Agclio 本地回退。", ai.antigem.ui.components.ChatToastType.INFO)
            return
        }
        forgetContextIfFirst(targetMsg.id)
        val restored: (String) -> Unit = { restoreAttachedFiles(it); onRestored(editableText(it)) }
        if (isCodexActive) codexBackend.editMessage(targetMsg.id, restored)
        else if (isOpenCodeActive) openCodeBackend.editMessage(targetMsg.id, restoreFiles = false, restored)
        else if (isClaudeActive) claudeBackend.editMessage(targetMsg.id, restoreCode = false, restored)
        else agyBackend.revertAndEditLastUserMessage(targetMsg, restored)
    }

    /** Claude: edit a sent prompt in a copy of the chat that ends before it; optionally restore the files changed since. */
    fun editClaudeMessage(targetMsg: ChatMessage, restoreCode: Boolean, onRestored: (String) -> Unit) {
        val restored: (String) -> Unit = { restoreAttachedFiles(it); onRestored(editableText(it)) }
        if (isCodexActive) codexBackend.editMessage(targetMsg.id, restored)
        else if (isOpenCodeActive) openCodeBackend.editMessage(targetMsg.id, restoreCode, restored)
        else claudeBackend.editMessage(targetMsg.id, restoreCode, restored)
    }

    /** Sidebar export / share of a Claude chat that is not open. */
    override suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage> = claudeBackend.loadMessages(conversationId)

    /** Sidebar export / share of an OpenCode chat that is not open. */
    override suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage> = openCodeBackend.loadMessages(conversationId)

    /** Sidebar export / share of a Codex chat that is not open. */
    override suspend fun loadCodexMessages(conversationId: String): List<ChatMessage> =
        if (siwcProvider.owns(conversationId)) siwcProvider.loadMessages(conversationId) else codexBackend.loadMessages(conversationId)
    suspend fun loadPaseoMessages(conversationId: String): List<ChatMessage> = paseoBackend.loadMessages(conversationId)

    fun renameConversation(id: String, title: String) {
        val isPaseo = allConversations.value.any { it.id == id && it.paseo }
        backendRegistry.renameConversation(id, title, isPaseo, agentOf(id))
    }

    /** Archives / unarchives a chat, each agent the way it stores it (AGY annotations, OpenCode session, Claude bridge list). */
    fun setConversationArchived(id: String, archived: Boolean) {
        val isPaseo = allConversations.value.any { it.id == id && it.paseo }
        if (!backendRegistry.setArchived(id, archived, isPaseo, agentOf(id))) {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo Daemon 不支持取消归档。", ai.antigem.ui.components.ChatToastType.INFO)
        }
    }

    /** Sidebar archive view (archived chats only). Kept in memory only: the app always starts on the normal list. */
    private val _showArchivedChats = MutableStateFlow(false)
    val showArchivedChats: StateFlow<Boolean> = _showArchivedChats.asStateFlow()
    fun setShowArchivedChats(on: Boolean) { _showArchivedChats.value = on }
    fun stopStreaming() = backendRegistry.stopStreaming(store.currentConversation.value)

    /** Messages sent while the agent was working, waiting to be delivered (queued-messages card). */
    val queuedMessages = routed(agyBackend.queuedMessages, claudeBackend.queuedMessages, noQueued, codexBackend.queuedMessages, paseoBackend.queuedMessages, acpFallback = emptyList(), acp = { emptyList() })
    fun sendQueuedNow(id: String) { if (isSiwcActive || isAcpActive || isPaseoActive) return; if (isCodexActive) codexBackend.sendQueuedNow(id) else if (isClaudeActive) claudeBackend.sendQueuedNow(id) else if (!isOpenCodeActive) agyBackend.sendQueuedNow(id) }
    fun deleteQueued(id: String) { if (isSiwcActive || isAcpActive || isPaseoActive) return; if (isCodexActive) codexBackend.deleteQueued(id) else if (!isClaudeActive && !isOpenCodeActive) agyBackend.deleteQueued(id) }
    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) {
        if (isSiwcActive) { reconnectChatControls(); return }
        if (isAcpActive) { refreshChatControlQuota(); return }
        if (isCodexActive) {
            codexBackend.refreshModels()
            viewModelScope.launch {
                val id = store.currentConversation.value?.id
                if (id != null && codexBackend.nativeRuntimeId(id) != null) codexBackend.refreshFocusedNativeAccount(id)
                else codexBackend.refreshRateLimits()
            }
        } else if (isOpenCodeActive) {
            openCodeBackend.refreshChatModels()
        } else if (isClaudeActive) {
            claudeBackend.refreshInfo(force)
            refreshClaudeChatAccount(force)
        } else {
            agyBackend.refreshQuotas(force, showToastFeedback)
        }
    }
    fun approveAndExecuteTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, scope: String? = null) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) codexBackend.approveTool(toolCall) else if (isOpenCodeActive) openCodeBackend.approveTool(toolCall) else if (isClaudeActive) claudeBackend.approveTool(toolCall) else agyBackend.approveAndExecuteTerminalTool(toolCall, messageId, scope)
    fun rejectTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) codexBackend.rejectTool(toolCall, reason) else if (isOpenCodeActive) openCodeBackend.rejectTool(toolCall, reason) else if (isClaudeActive) claudeBackend.rejectTool(toolCall, reason) else agyBackend.rejectTerminalTool(toolCall, messageId, reason)
    fun approveAllPendingTools(list: List<PendingToolApproval>) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) list.forEach { codexBackend.approveTool(it.toolCall) } else if (isOpenCodeActive) list.forEach { openCodeBackend.approveTool(it.toolCall) } else if (isClaudeActive) list.forEach { claudeBackend.approveTool(it.toolCall) } else agyBackend.approveAllPendingTools(list)
    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) list.forEach { codexBackend.rejectTool(it.toolCall, reason) } else if (isOpenCodeActive) list.forEach { openCodeBackend.rejectTool(it.toolCall, reason) } else if (isClaudeActive) list.forEach { claudeBackend.rejectTool(it.toolCall, reason) } else agyBackend.rejectAllPendingTools(list, reason)
    fun terminateRunningTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) =
        if (isSiwcActive || isAcpActive || isPaseoActive || isCodexActive || isOpenCodeActive || isClaudeActive) stopStreaming()
        else agyBackend.terminateRunningTerminalTool(toolCall, messageId)
    fun proceedAfterTermination(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) {
        if (isSiwcActive || isAcpActive || isPaseoActive || isClaudeActive || isOpenCodeActive || isCodexActive) {
            store.terminatedToolDialog.value = null
            return
        }
        agyBackend.proceedAfterTermination(toolCall, messageId, userInstructions)
    }
    fun submitUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) codexBackend.submitChoices(toolCall, responses) else if (isOpenCodeActive) openCodeBackend.submitChoices(toolCall, responses) else if (isClaudeActive) claudeBackend.submitChoices(toolCall, responses, summaryDisplay) else agyBackend.submitUserChoices(toolCall, messageId, responses, summaryDisplay)
    fun skipUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto> = emptyList()) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) codexBackend.cancelChoices(toolCall) else if (isOpenCodeActive) openCodeBackend.cancelChoices(toolCall) else if (isClaudeActive) claudeBackend.skipChoices(toolCall) else agyBackend.skipUserChoices(toolCall, messageId, responses)
    fun cancelUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) = if (isSiwcActive || isAcpActive || isPaseoActive) Unit else if (isCodexActive) codexBackend.cancelChoices(toolCall) else if (isOpenCodeActive) openCodeBackend.cancelChoices(toolCall) else if (isClaudeActive) claudeBackend.cancelChoices(toolCall) else agyBackend.cancelUserChoices(toolCall, messageId)

    val mcpServers = mcpManager.mcpServers
    val isMcpLoading = mcpManager.isMcpLoading
    val isMcpRefreshing = mcpManager.isMcpRefreshing
    val refreshingMcpServer = mcpManager.refreshingMcpServer
    val mcpErrorMessage = mcpManager.mcpErrorMessage
    val mcpStatusMessage = mcpManager.mcpStatusMessage
    fun clearMcpStatus() = mcpManager.clearMcpStatus()
    val availableCascadePlugins = mcpManager.availableCascadePlugins
    val isCascadePluginsLoading = mcpManager.isCascadePluginsLoading
    val installingCascadePluginId = mcpManager.installingCascadePluginId
    fun loadMcpServers() = mcpManager.loadMcpServers()
    fun refreshMcpServers(targetServer: String? = null) = mcpManager.refreshMcpServers(targetServer)
    fun toggleMcpServer(serverName: String, enabled: Boolean) = mcpManager.toggleMcpServer(serverName, enabled)
    fun saveMcpServer(spec: ai.antigem.domain.model.McpServerSpec, rawJsonString: String? = null) = mcpManager.saveMcpServer(spec, rawJsonString)
    fun deleteMcpServer(serverName: String) = mcpManager.deleteMcpServer(serverName)
    fun loadAvailableCascadePlugins(query: String = "") = mcpManager.loadAvailableCascadePlugins(query)
    fun installCascadeMcpPlugin(plugin: ai.antigem.data.remote.dto.AvailableCascadePluginDto) = mcpManager.installCascadeMcpPlugin(plugin)

    val allSkills = pluginsManager.allSkills
    val isSkillsLoading = pluginsManager.isSkillsLoading
    val skillsFilterScope = pluginsManager.skillsFilterScope
    val installedPlugins = pluginsManager.installedPlugins
    val isInstalledPluginsLoading = pluginsManager.isInstalledPluginsLoading
    val googlePluginsCatalog = pluginsManager.googlePluginsCatalog
    val isGooglePluginsLoading = pluginsManager.isGooglePluginsLoading
    val installingGooglePluginId = pluginsManager.installingGooglePluginId
    val deletingPluginId = pluginsManager.deletingPluginId
    val pluginActionStatusMessage = pluginsManager.pluginActionStatusMessage
    val pluginActionErrorMessage = pluginsManager.pluginActionErrorMessage
    fun clearPluginActionStatus() = pluginsManager.clearPluginActionStatus()
    fun setSkillsFilterScope(scope: String) = pluginsManager.setSkillsFilterScope(scope)
    fun loadAllSkills(scope: String = skillsFilterScope.value) = pluginsManager.loadAllSkills(scope)
    fun loadAllInstalledPlugins() = pluginsManager.loadAllInstalledPlugins()
    fun loadGooglePluginsCatalog() = pluginsManager.loadGooglePluginsCatalog()
    fun installGooglePlugin(pluginId: String, pluginName: String = pluginId) = pluginsManager.installGooglePlugin(pluginId, pluginName)
    fun deleteInstalledPlugin(pluginId: String, pluginName: String = pluginId) = pluginsManager.deleteInstalledPlugin(pluginId, pluginName)

    val globalSecuritySettings = securityManager.globalSecuritySettings
    val globalSettingsError = securityManager.globalSettingsError
    val isGlobalSettingsLoading = securityManager.isGlobalSettingsLoading
    val projectsList = securityManager.projectsList
    val isProjectsLoading = securityManager.isProjectsLoading
    fun loadSecurityAndProjectSettings() = securityManager.loadSecurityAndProjectSettings()
    fun addGlobalPermissionGrant(action: String, pattern: String, decision: String) = securityManager.addGlobalPermissionGrant(action, pattern, decision)
    fun removeGlobalPermissionGrant(rawRule: String) = securityManager.removeGlobalPermissionGrant(rawRule)
    fun changeGlobalPermissionGrantDecision(rawRule: String, newDecision: String) = securityManager.changeGlobalPermissionGrantDecision(rawRule, newDecision)
    fun updateGlobalArtifactReviewMode(mode: String) = securityManager.updateGlobalArtifactReviewMode(mode)
    fun updateGlobalSecurityPreset(autoExec: String, fileAccess: String) = securityManager.updateGlobalSecurityPreset(autoExec, fileAccess)
    fun updateGlobalCustomTerminalPolicy(policy: String) = securityManager.updateGlobalCustomTerminalPolicy(policy)
    fun updateGlobalCustomFileAccessPolicy(policy: String) = securityManager.updateGlobalCustomFileAccessPolicy(policy)
    fun updateGlobalTerminalSandbox(enabled: Boolean) = securityManager.updateGlobalTerminalSandbox(enabled)
    fun setProjectInheritGlobal(project: ai.antigem.data.remote.AgyHubClient.ProjectItem) = securityManager.setProjectInheritGlobal(project)
    fun updateProjectPreset(project: ai.antigem.data.remote.AgyHubClient.ProjectItem, autoExec: String, fileAccess: String, artifactReview: String? = null) = securityManager.updateProjectPreset(project, autoExec, fileAccess, artifactReview)
    fun setCommandAutoExecutionPolicy(policy: String) = securityManager.setCommandAutoExecutionPolicy(policy)
    fun setCommandSandboxEnabled(enabled: Boolean) = securityManager.setCommandSandboxEnabled(enabled)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _conversations = store.conversations
    /** Every conversation of the enabled agents. */
    private val providerConversations = combine(_conversations, claudeBackend.conversations, openCodeBackend.conversations, codexBackend.conversations, enabledAgents) { agy, claude, openCode, codex, enabled ->
        // a disabled agent's chats stay on disk but are not listed
        ((if (AgentKind.AGY in enabled) agy else emptyList()) + (if (AgentKind.CLAUDE in enabled) claude else emptyList()) +
            (if (AgentKind.OPENCODE in enabled) openCode else emptyList()) + (if (AgentKind.CODEX in enabled) codex else emptyList()))
    }
    override val allConversations: StateFlow<List<Conversation>> = combine(providerConversations, paseoBackend.conversations, acpBackend.sessions, siwcProvider.conversations) { providers, paseo, acp, siwc ->
        val acpConversations = acp.values.map { session ->
            session.transcript.conversation.copy(isRunning = session.busy)
        }
        (providers + paseo + acpConversations + siwc).sortedByDescending { it.updatedAt }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val conversations: StateFlow<List<Conversation>> = allConversations

    private val _currentConversation = store.currentConversation
    override val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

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
    private val _messages = store.messages
    /** Messages of the chat on screen, from the agent that owns it. */
    override val messages: StateFlow<List<ChatMessage>> = routed(_messages, claudeBackend.messages, openCodeBackend.messages, codexBackend.messages, _messages, siwc = siwcProvider.messages, acpFallback = emptyList(), acp = { it.transcript.messages })

    // ==================== PROJECT CHECKPOINTS ====================

    private fun backendOf(agent: AgentKind?): ai.antigem.data.agent.AgentChatBackend = backendRegistry.backendOf(agent)

    private fun checkpointKey(conversation: Conversation, message: ChatMessage): String? =
        if (conversation.acpProvider != null) message.checkpointKey else backendOf(conversation.agent).checkpointKey(message)

    /** Existing local owner only: a missing binding must not be displayed as the default runtime. */
    internal fun workspaceRuntimeId(conversation: Conversation): String? {
        if (conversation.siwcAccountId != null || conversation.isCloud || conversation.paseo ||
            AuthPreferences.isRemoteEndpoint()) return null
        val app = getApplication<Application>()
        return when {
            conversation.acpProvider != null -> acpBackend.sessions.value[conversation.id]?.let {
                it.transcript.runtimeId ?: RuntimeEnvironments.appRuntime(app).id
            }
            conversation.agent == AgentKind.CODEX -> codexBackend.nativeRuntimeId(conversation.id)
            conversation.agent == AgentKind.OPENCODE -> openCodeBackend.nativeRuntimeId(conversation.id)
            conversation.agent == AgentKind.CLAUDE -> runCatching {
                ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(app, conversation.id)
            }.getOrNull()
            else -> agyBackend.nativeRuntimeId(conversation.id)
        }?.takeIf { it.isNotBlank() }
    }

    private fun checkpointStorage(conversation: Conversation): String? {
        if (conversation.siwcAccountId != null || conversation.isCloud || conversation.paseo) return null
        val checkpoints = ai.antigem.data.checkpoint.ProjectCheckpoints
        if (AuthPreferences.isRemoteEndpoint()) return checkpoints.storageScope()
        val runtimeId = workspaceRuntimeId(conversation) ?: return null
        return checkpoints.storageScope(runtimeId).takeIf {
            ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(it)
        }
    }

    private data class CheckpointLookup(val workspaceUri: String?, val keys: Set<String>, val changes: Int, val storage: String)

    /** Project checkpoints of the open chat's messages, by message id (empty while checkpoints are off). */
    val messageCheckpoints: StateFlow<Map<String, ai.antigem.data.checkpoint.CheckpointSummary>> =
        combine(store.currentConversation, messages, ai.antigem.data.checkpoint.ProjectCheckpoints.byKey, ai.antigem.data.checkpoint.ProjectCheckpoints.settings) { conv, msgs, byKey, _ ->
            val storage = conv?.let(::checkpointStorage)
            if (conv == null || storage == null || byKey.isEmpty()) emptyMap()
            else {
                buildMap {
                    for (m in msgs) {
                        if (m.role != MessageRole.USER) continue
                        val cp = checkpointKey(conv, m)?.let { byKey[ai.antigem.data.checkpoint.ProjectCheckpoints.cacheKey(storage, it)] }?.takeIf { it.storageScope == storage } ?: continue
                        put(m.id, cp)
                    }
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
            val selection = combine(RuntimeEnvironments.observeCurrent(getApplication<Application>()), authPreferences.observeRemoteMode(),
                authPreferences.agyBridgeHttpUrl, authPreferences.agyHubUrl) { _, _, _, _ ->
                ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope()
            }.distinctUntilChanged()
            combine(selection, server.status, server.rustHostStatus) { storage, legacy, rust ->
                Triple(storage, legacy, rust)
            }.distinctUntilChanged().collectLatest { (storage, _, _) ->
                // Startup/retirement can finish without changing the HOME identity.
                // Re-read settings instead of leaving automatic snapshots disabled after an early failure.
                ai.antigem.data.checkpoint.ProjectCheckpoints.refreshSettings(storage)
            }
        }
        viewModelScope.launch {
            ai.antigem.data.checkpoint.ProjectCheckpoints.turnFailures.collect { failure ->
                if (failure.chatId == store.currentConversation.value?.id &&
                    failure.storage == store.currentConversation.value?.let(::checkpointStorage)) {
                    ai.antigem.ui.components.AppToastHelper.showToast("检查点未确认创建：${failure.message}", ai.antigem.ui.components.ChatToastType.ERROR)
                }
            }
        }
        // The open chat is looked up whenever its messages or snapshots change.
        viewModelScope.launch(Dispatchers.Default) {
            combine(
                store.currentConversation, messages,
                ai.antigem.data.checkpoint.ProjectCheckpoints.settings,
                ai.antigem.data.checkpoint.ProjectCheckpoints.changes
            ) { conv, msgs, _, changes ->
                val storage = conv?.let(::checkpointStorage)
                if (conv == null || storage == null) null
                else {
                    CheckpointLookup(conv.workspaceUri, msgs.mapNotNullTo(LinkedHashSet()) { m -> m.takeIf { it.role == MessageRole.USER }?.let { checkpointKey(conv, it) } }, changes, storage)
                }
            }.distinctUntilChanged().collectLatest { req ->
                if (req == null) return@collectLatest
                delay(300)
                ai.antigem.data.checkpoint.ProjectCheckpoints.warm(req.workspaceUri, req.storage)
                if (req.keys.isNotEmpty()) ai.antigem.data.checkpoint.ProjectCheckpoints.lookup(req.workspaceUri, req.keys, req.storage)
            }
        }
    }

    private val _thinkingPreference = MutableStateFlow(ai.antigem.domain.model.ThinkingPreference())
    val thinkingPreference: StateFlow<ai.antigem.domain.model.ThinkingPreference> = _thinkingPreference.asStateFlow()

    private val _userEmail = store.userEmail

    private val _projectId = MutableStateFlow("rising-fact-p41fc")
    val projectId: StateFlow<String> = _projectId.asStateFlow()

    private val _summarizingModelName = MutableStateFlow("")
    val summarizingModelName: StateFlow<String> = _summarizingModelName.asStateFlow()

    private val _pendingQueuedUserMessage = MutableStateFlow<String?>(null)
    val pendingQueuedUserMessage: StateFlow<String?> = _pendingQueuedUserMessage.asStateFlow()

    private val _attachments = store.attachments
    val attachments: StateFlow<List<ai.antigem.domain.model.ChatAttachment>> = _attachments.asStateFlow()

    private val _isUploadingAttachment = MutableStateFlow(false)
    /** True while picked images are being prepared (shrunk); sending waits for it. */
    val isUploadingAttachment: StateFlow<Boolean> = _isUploadingAttachment.asStateFlow()

    /** Files being copied to the bridge machine: attachment id → 0..1, shown on their chips. Sending waits for them. */
    private val _attachmentProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val attachmentProgress: StateFlow<Map<String, Float>> = _attachmentProgress.asStateFlow()
    private val uploadJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    /** The copy folder made for each attachment picked here (deleted if the chip is removed before sending). */
    private val uploadFolders = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Android's picker. An image becomes a shrunk copy the model sees directly; any other file is streamed (never read
     * into memory) to the bridge machine and the agent gets its path there.
     */
    fun addAttachmentsFromUris(uris: List<android.net.Uri>, context: android.content.Context) {
        if (uris.isEmpty()) return
        val appContext = context.applicationContext
        viewModelScope.launch {
            _isUploadingAttachment.value = true
            try {
                for (uri in uris) {
                    addFromUri(uri, appContext)
                }
            } finally {
                _isUploadingAttachment.value = false
            }
        }
    }

    private fun newAttachmentId() = "att_${System.currentTimeMillis()}_${(0..999).random()}"

    private suspend fun addFromUri(uri: android.net.Uri, context: android.content.Context) {
        var fileName = "attachment_${System.currentTimeMillis()}"
        try {
            val owner = store.currentConversation.value?.takeIf { it.siwcAccountId != null }
            if (owner != null) {
                val attachment = withContext(Dispatchers.IO) { ai.antigem.data.agent.prepareSiwcAttachment(context, uri) }
                if (store.currentConversation.value?.id == owner.id) _attachments.update { it + attachment }
                return
            }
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

            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mimeType = contentResolver.getType(uri)
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"

            if (mimeType.startsWith("image/")) {
                val shrunk = withContext(Dispatchers.IO) { ai.antigem.data.files.ImageShrinker.fromUri(context, uri, mimeType, fileSize) }
                if (shrunk != null) {
                    _attachments.value = _attachments.value + ChatAttachment(
                        id = newAttachmentId(),
                        name = ai.antigem.data.files.ImageShrinker.nameFor(fileName, shrunk),
                        path = "",
                        isImage = true,
                        localUri = uri.toString(),
                        size = shrunk.bytes.size.toLong(),
                        mimeType = shrunk.mimeType,
                        base64 = android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP)
                    )
                    return
                }
                // an image Android cannot decode (e.g. TIFF) goes to the agent as a file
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
    private fun startCopy(uri: android.net.Uri, context: android.content.Context, fileName: String, fileSize: Long, mimeType: String) {
        if (isPaseoActive || isAcpActive) {
            _attachments.update { it + ChatAttachment(
                id = newAttachmentId(), name = fileName, path = "", localUri = uri.toString(),
                size = fileSize, mimeType = mimeType
            ) }
            return
        }
        val id = newAttachmentId()
        val folder = ai.antigem.data.files.AttachedFiles.newUploadFolder(UUID.randomUUID().toString().replace("-", "").take(16))
        val sharedUpload = !folder.startsWith(ai.antigem.data.files.AttachedFiles.UPLOADS_DIR + "/")
        val safeName = fileName.map { c -> if (c == '/' || c == '\\' || c == '\u0060' || c.isISOControl()) '_' else c }
            .joinToString("").trim().take(80).let { if (it.isBlank() || it == "." || it == "..") "attachment" else it }
        _attachments.value = _attachments.value + ChatAttachment(
            id = id,
            name = fileName,
            path = "",
            localUri = uri.toString(),
            size = fileSize,
            mimeType = mimeType,
            reference = true
        )
        uploadFolders[id] = folder
        _attachmentProgress.update { it + (id to 0f) }
        val job = viewModelScope.launch {
            var sentTotal = 0L
            var lastPercent = -1
            val result = ai.antigem.data.files.FileExplorerApi.upload(
                input = { context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法读取该文件") },
                length = -1,
                targetPath = "$folder/$safeName",
                conflict = if (sharedUpload) "fail" else "rename"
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
            if (result.ok && !path.isNullOrBlank()) {
                ai.antigem.data.files.AttachedFiles.uploadFolderOf(path)?.let { actual -> uploadFolders[id] = actual }
                val size = sentTotal
                _attachments.update { list -> list.map { if (it.id == id) it.copy(path = path, size = size) else it } }
            } else if (isActive) {
                _attachments.update { list -> list.filter { it.id != id } }
                uploadFolders.remove(id)?.let { ai.antigem.data.files.FileExplorerApi.delete(listOf(it)) }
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
        viewModelScope.launch {
            _isUploadingAttachment.value = true
            try {
                for (e in files) {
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
                    _attachments.value = _attachments.value + att
                }
            } finally {
                _isUploadingAttachment.value = false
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
        if (target.reference) {
            val folder = uploadFolders.remove(target.id) ?: return
            val delete: () -> Unit = { viewModelScope.launch(Dispatchers.IO) { ai.antigem.data.files.FileExplorerApi.delete(listOf(folder)) } }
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

    private val _isDevModeEnabled = MutableStateFlow(false)
    val isDevModeEnabled: StateFlow<Boolean> = _isDevModeEnabled.asStateFlow()

    private val _terminatedToolDialog = store.terminatedToolDialog
    val terminatedToolDialog: StateFlow<Pair<ai.antigem.domain.model.ToolCall, String>?> = _terminatedToolDialog.asStateFlow()

    fun dismissTerminatedToolDialog() {
        _terminatedToolDialog.value = null
    }

    val chatFontScale = authPrefs.chatFontScale
    val themeMode: StateFlow<String> = authPrefs.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, authPreferences.getThemeModeSync())
    val agyHubUrl = authPrefs.agyHubUrl

    val useSshTerminal = authPrefs.useSshTerminal
    val isLocalToolsEnabled = authPrefs.isLocalToolsEnabled
    val isLocalToolsInstalled = RuntimeEnvironments.observeInstalled(getApplication())

    val groupChatsByWorkspace: StateFlow<Boolean> = authPrefs.groupChatsByWorkspace
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)


    fun setGroupChatsByWorkspace(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveGroupChatsByWorkspace(enabled)
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            authPrefs.saveThemeMode(mode)
        }
    }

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
            authPrefs.setLocalToolsEnabled(enabled)
            if (enabled) {
                authPrefs.setTerminalToolEnabled(true)
            }
        }
    }

    fun updateSummaryMessage(messageId: String, newSummary: String) {
        val conv = _currentConversation.value ?: return
        val updated = _messages.value.map {
            if (it.id == messageId) it.copy(content = newSummary) else it
        }
        _messages.value = updated
        val lastSummary = updated.filter { it.role == MessageRole.SUMMARY }.lastOrNull()?.content
        val updatedConv = conv.copy(summary = lastSummary)
        _currentConversation.value = updatedConv
        _conversations.value = _conversations.value.map { if (it.id == updatedConv.id) updatedConv else it }
    }

    fun deleteSummaryMessage(messageId: String) {
        val conv = _currentConversation.value ?: return
        val updated = _messages.value.filterNot { it.id == messageId }
        _messages.value = updated
        val lastSummary = updated.filter { it.role == MessageRole.SUMMARY }.lastOrNull()?.content
        val updatedConv = conv.copy(summary = lastSummary)
        _currentConversation.value = updatedConv
        _conversations.value = _conversations.value.map { if (it.id == updatedConv.id) updatedConv else it }
    }

    fun setThinkingPreference(pref: ai.antigem.domain.model.ThinkingPreference) {
        _thinkingPreference.value = pref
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

    private val _conversationError = store.conversationError
    val conversationError: StateFlow<String?> = routed(_conversationError, claudeBackend.conversationError, openCodeBackend.conversationError, codexBackend.conversationError, paseoBackend.error, siwc = siwcProvider.error, acpFallback = null, acp = { it.error })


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

        agyBackend.start()
        if (isClaudeEnabled) claudeBackend.start()
        if (isOpenCodeEnabled) openCodeBackend.start()
        if (isCodexEnabled) codexBackend.start()
        // Create the initial chat through the selected backend, not AGY's constructor.
        if (store.currentConversation.value == null) startNewChat()
        claudeAccount.onAccountChanged = {
            claudeBackend.refreshInfo(force = true)
            viewModelScope.launch { claudeBackend.refreshSessions() }
        }
        claudeBackend.onTurnFinished = { refreshClaudeChatAccount() }
        claudeAccount.onFreshUsage = {
            val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id
            if (id != null && !claudeBackend.requiresNativeAccount(id)) claudeBackend.dropLiveRateLimits()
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
                    AgentKind.CLAUDE -> claudeBackend.refreshInfo(force = true)
                    AgentKind.CODEX -> codexBackend.refreshSkills()
                    AgentKind.AGY -> ai.antigem.data.remote.SlashCommandsCache.refresh()
                    AgentKind.OPENCODE -> openCodeBackend.refreshSlashCommands()
                }
            }
        }
        claudeConfig.onCliChanged = {
            claudeAccount.refreshStatus()
            claudeBackend.refreshInfo(force = true)
        }
        if (isClaudeEnabled) claudeAccount.refreshStatus()
        // Remote Agents still share the legacy bridge. Local Agents recover from
        // the authenticated Rust host, independently of AGY Hub availability.
        val remoteConnection = combine(authPreferences.observeRemoteMode(),
            authPreferences.agyBridgeHttpUrl, authPreferences.agyHubUrl) { _, _, _ ->
            AuthPreferences.isRemoteEndpoint()
        }.distinctUntilChanged()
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
                val focused = store.currentConversation.value?.takeIf { it.siwcAccountId == null && it.acpProvider == null && !it.paseo && !it.isCloud }
                val openCodeOwned = focused?.takeIf { it.agent == AgentKind.OPENCODE }
                    ?.let { openCodeBackend.nativeRuntimeId(it.id) } != null
                val codexOwned = focused?.takeIf { it.agent == AgentKind.CODEX }
                    ?.let { codexBackend.nativeRuntimeId(it.id) } != null
                val claudeOwned = focused?.takeIf { it.agent == AgentKind.CLAUDE }?.let {
                    runCatching { ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(application, it.id) }.getOrNull()
                } != null
                if (recovering && isOpenCodeEnabled && focused?.agent == AgentKind.OPENCODE &&
                    (openCodeOwned || ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(application)))
                    openCodeBackend.retryConnections()
                if (recovering && isCodexEnabled && focused?.agent == AgentKind.CODEX &&
                    (codexOwned || ai.antigem.data.local.RustCodexRuntime.canRun(application)))
                    codexBackend.retryConnections()
                if (isClaudeEnabled) {
                    val defaultAvailable = ai.antigem.data.local.RustClaudeRuntime.managesLocal()
                    if (defaultAvailable) claudeAccount.refreshStatus()
                    if (claudeOwned || defaultAvailable) claudeBackend.retryConnections()
                }
            }
        }
        // A local default changes settings targets, not the ownership of existing sessions.
        viewModelScope.launch {
            combine(RuntimeEnvironments.observeCurrent(application), authPreferences.observeRemoteMode(),
                authPreferences.agyBridgeHttpUrl, authPreferences.agyHubUrl) { runtime, _, _, _ ->
                if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
                else runtime.id
            }.distinctUntilChanged().drop(1).collect {
                if (isCodexEnabled) codexBackend.onDefaultRuntimeChanged()
                if (isOpenCodeEnabled) openCodeBackend.onDefaultRuntimeChanged()
                if (isClaudeEnabled) claudeAccount.refreshStatus()
            }
        }
        // a chat hit "not logged in": the cached status is stale
        viewModelScope.launch {
            claudeBackend.needsLogin.filter { it }.collect { refreshClaudeChatAccount() }
        }
        viewModelScope.launch {
            combine(store.currentConversation, claudeBackend.conversations) { conv, _ ->
                conv?.takeIf { it.agent == AgentKind.CLAUDE && it.acpProvider == null && !it.paseo }?.let {
                    Triple(it.id, claudeBackend.requiresNativeAccount(it.id), claudeBackend.nativeRuntimeId(it.id))
                }
            }.distinctUntilChanged().collect { target ->
                if (target == null) claudeAccount.clearSessionAccount() else refreshClaudeChatAccount()
            }
        }
        // models and slash commands could not load before Claude was reachable and signed in
        viewModelScope.launch {
            claudeAccount.state.map { it == ai.antigem.data.agent.claude.ClaudeStatus.READY }.distinctUntilChanged().filter { it }
                .collect { claudeBackend.refreshInfo(force = false) }
        }

        viewModelScope.launch {
            authPrefs.userEmail.collect { _userEmail.value = it }
        }

        viewModelScope.launch {
            authPrefs.projectId.collect { it?.let { p -> _projectId.value = p } }
        }

        viewModelScope.launch {
            authPrefs.isDevModeEnabled.collect { _isDevModeEnabled.value = it }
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

    fun searchConversations(query: String) {
        _searchQuery.value = query
    }

    fun addAttachment(attachment: ChatAttachment) {
        if (isSiwcActive && attachment.base64 == null) { agentUiHooks.onErrorMessage("ChatGPT: select a file from the Android picker."); return }
        _attachments.value = _attachments.value + attachment
    }


    fun login() {
        loginToAgyHub()
    }

    fun logout() {
        logoutFromAgyHub()
        viewModelScope.launch {
            authPrefs.clearAuth()
        }
        _userEmail.value = null
        _projectId.value = "rising-fact-p41fc"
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

private data class ExecutedToolResult(
    val output: String,
    val exitCode: Int,
    val durationMs: Long,
    val status: String
)
