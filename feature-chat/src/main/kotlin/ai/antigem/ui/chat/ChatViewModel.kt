package ai.antigem.ui.chat
import ai.antigem.data.agent.codex.captureBackgroundTurn as captureCodexTurn
import ai.antigem.data.agent.codex.ensureThreadReadyForVoice
import ai.antigem.data.agent.codex.readBackgroundTurn
import ai.antigem.data.agent.codex.readSessionMcpStatus

import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.AiModel
import kotlinx.coroutines.flow.first
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.data.agent.AgentChatOptionsBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

typealias PendingToolApproval = ai.antigem.domain.model.PendingToolApproval

class ChatViewModel(application: Application) : AndroidViewModel(application), ai.antigem.data.agent.AgentRuntimeObservation {

    val authPreferences = AuthPreferences.getInstance(application)
    // Connection and runtime changes are shared by checkpoint and reconnect consumers.
    internal val endpointChanges = combine(
        authPreferences.observeRemoteMode(), authPreferences.agyBridgeHttpUrl, authPreferences.agyHubUrl
    ) { _, _, _ -> AuthPreferences.isRemoteEndpoint() }
        .shareIn(viewModelScope, SharingStarted.Lazily, replay = 1)

    internal val runtimeSelection = combine(RuntimeEnvironments.observeCurrent(application), endpointChanges) { runtime, _ ->
        runtime
    }.shareIn(viewModelScope, SharingStarted.Lazily, replay = 1)

    internal val store = ai.antigem.data.agent.ChatSessionStore()
    private fun chatStorageProfile(): String =
        if (AuthPreferences.isRemoteEndpoint()) "default" else AgentPersistentStorage.activeProfile(getApplication<Application>())

    private val dshRemoteRoute = ai.antigem.data.agent.dsh.DshRemoteChatRoute(
        ai.antigem.data.agent.dsh.DshPreferences(application), ::chatStorageProfile,
    )
    private fun selectedDshRuntimeId(): String? =
        if (dshRemoteRoute.configured()) dshRemoteRoute.instance()
        else if (AuthPreferences.isRemoteEndpoint()) null
        else RuntimeEnvironments.current(getApplication<Application>()).id

    private suspend fun prepareDshChat(runtimeId: String?, userInitiated: Boolean): String? {
        if (dshRemoteRoute.configured()) {
            return dshRemoteRoute.ensure()
        }
        val selected = selectedDshRuntimeId() ?: return null
        return ai.antigem.data.local.DshLocalRuntime.ensureStarted(
            getApplication<Application>(), autoInstallIfMissing = false, userInitiated = userInitiated,
            runtimeId = runtimeId ?: selected,
            stillRequested = { selected == selectedDshRuntimeId() },
        ).runtimeId
    }

    val rustSessionHub: ai.antigem.data.agent.RustSessionHub = ai.antigem.data.agent.RustSessionHub(
        store, viewModelScope, preparePaseoSession = { paseoBackend.prepareLocalSession() },
        prepareChatHost = { ai.antigem.data.local.LocalServerManager.prepareLocalChatHost(application) },
        prepareAgySession = { owner ->
            val runtimeId = owner ?: RuntimeEnvironments.current(application).id
            val ready = ai.antigem.data.local.LocalServerManager.prepareAgyChat(application, runtimeId)
            check(owner != null || ready == null || RuntimeEnvironments.current(application).id == runtimeId) {
                "AGY Hub 运行环境已切换。"
            }
            ready
        },
        prepareDshSession = { prepareDshChat(it, true) },
        dshRuntimeId = ::selectedDshRuntimeId,
        dshRemoteIdentity = dshRemoteRoute::identity,
        dshDraftOptions = { id -> dshNativeChat.draftParams(id) },
        prepareOpenCodeSession = { conversationId, runtimeId, start ->
            openCodeBackend.prepareNativeSessionHeaders(conversationId, runtimeId, start)
        },
        openCodeDraftOptions = { openCodeBackend.draftOptions() },
        acpLaunch = { profile, providerId, cwd, runtimeId ->
            ai.antigem.data.agent.acp.AcpSessionFacade.get(application).prepareNativeLaunch(profile, providerId, cwd, runtimeId)
        },
        profileProvider = ::chatStorageProfile,
        prepareCodexCommand = { profile, command, id, params ->
            codexBackend.prepareRustCommand(profile, command, id, params)
        },
    )
    internal val agentUiHooks = object : ai.antigem.data.agent.AgentUiHooks {
        override fun onChatFocusChanged(conversationId: String) {
            ai.antigem.ui.components.ToolCallExpansionCache.setChat(conversationId)
            ai.antigem.ui.components.CodeBlockExpansionCache.setChat(conversationId)
        }

        override fun onErrorMessage(message: String) {
            ai.antigem.ui.components.AppToastHelper.showToast(message, ai.antigem.ui.components.ChatToastType.ERROR)
        }
    }
    val paseoBackend = ai.antigem.data.agent.paseo.PaseoV2Controller(
        context = application,
        scope = viewModelScope,
        v2 = rustSessionHub.v2Services,
        rustBackendProvider = { backendRegistry.rustBackend(ai.antigem.data.session.ProviderId.PASEO) },
    )
    internal val agyHubClient = ai.antigem.data.remote.AgyHubClient()
    internal val agyBridgeService = ai.antigem.data.remote.AgyBridgeService.instance
    val agyBackend: AgySessionFacade = AgySessionFacade(
        application = application,
        scope = viewModelScope,
        authPrefs = authPreferences,
        rustBackend = rustSessionHub.backend(ai.antigem.data.session.ProviderId.AGY),
        v2Services = rustSessionHub.v2Services,
        agyHubClient = agyHubClient,
        agyBridgeService = agyBridgeService,
    )
    val mcpManager = ai.antigem.data.agent.agy.AgyMcpManager(application, viewModelScope, agyHubClient)
    val pluginsManager = ai.antigem.data.agent.agy.AgyPluginsManager(viewModelScope, agyHubClient, store, mcpManager)
    val securityManager = ai.antigem.data.agent.agy.AgySecuritySettingsManager(application, viewModelScope, agyHubClient, store)

    // ==================== AGENT ROUTING (Antigravity / Claude Code) ====================

    val claudePrefs = ai.antigem.data.agent.claude.ClaudePreferences(application)
    internal val claudeClient = ai.antigem.data.agent.claude.ClaudeBridgeClient(context = application)
    val claudeBackend = ai.antigem.data.agent.claude.ClaudeSessionFacade(application, viewModelScope, claudePrefs, rustSessionHub.backend(ai.antigem.data.session.ProviderId.CLAUDE), claudeClient)
    /** Claude account: sign-in state, plan usage, login / logout. */
    val claudeAccount = ai.antigem.data.agent.claude.ClaudeAccountManager(viewModelScope, claudeClient)
    /** Claude configuration: settings.json, permission rules, MCP, plugins, memory, CLI install. */
    val claudeConfig = ai.antigem.data.agent.claude.ClaudeConfigManager(viewModelScope, claudeClient)

    /** OpenCode: one `opencode serve` on the bridge for all its chats (any provider, OpenAI-compatible ones included). */
    internal val openCodePrefs = ai.antigem.data.agent.opencode.OpenCodePreferences(application)
    val openCodeBackend = ai.antigem.data.agent.opencode.OpenCodeSessionFacade(application, viewModelScope, openCodePrefs, rustSessionHub.backend(ai.antigem.data.session.ProviderId.OPENCODE))

    /** Codex: one `codex app-server` on the bridge for all its chats (OpenAI's Codex CLI, ChatGPT sign-in). */
    internal val codexPrefs = ai.antigem.data.agent.codex.CodexPreferences(application)
    val codexBackend = ai.antigem.data.agent.codex.CodexSessionFacade(application, viewModelScope, store, codexPrefs, rustSessionHub.backend(ai.antigem.data.session.ProviderId.CODEX))
    /** DeepSeek Harness (dsh web): on-device or remote DSH engine with official DeepSeek Account OAuth login. */
    private val dshNativeChat: ai.antigem.data.agent.dsh.DshNativeChat = ai.antigem.data.agent.dsh.DshNativeChat(
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.DSH), rustSessionHub.dshClient,
        ::chatStorageProfile, ::selectedDshRuntimeId, ::prepareDshChat, viewModelScope, dshRemoteRoute,
    )
    val dshBackend = ai.antigem.data.agent.dsh.DshChatBackend(application, viewModelScope, store, dshNativeChat) { conv ->
        if (conv != null) store.currentConversation.value = conv
    }
    internal val acpPrefs = ai.antigem.data.agent.acp.AcpPreferences.get(application)
    val acpProviders = combine(acpPrefs.providers, runtimeSelection) { providers, runtime ->
        providers.filter { it.detectedRuntimeId == null || it.detectedRuntimeId == runtime.id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000),
        acpPrefs.providers.value.filter { it.detectedRuntimeId == null })
    val acpBackend = ai.antigem.data.agent.acp.AcpSessionFacade.get(application).also { it.bindRustBackend { rustSessionHub.backend(ai.antigem.data.session.ProviderId.ACP) } }
    val teamRuntime: ai.antigem.data.agent.team.NativeTeamRuntime = ai.antigem.data.agent.team.NativeTeamRuntime.get(application)
    internal val backendRegistry = AgentBackendRegistry(
        agy = rustSessionHub.backend(ai.antigem.data.session.ProviderId.AGY),
        claude = rustSessionHub.backend(ai.antigem.data.session.ProviderId.CLAUDE),
        openCode = rustSessionHub.backend(ai.antigem.data.session.ProviderId.OPENCODE),
        codex = rustSessionHub.backend(ai.antigem.data.session.ProviderId.CODEX),
        acp = acpBackend,
        dsh = dshBackend,
        rustHub = rustSessionHub,
    )

    internal val rustAcpBackend get() = rustSessionHub.backend(ai.antigem.data.session.ProviderId.ACP)

    internal fun nativeChatOptionsBackend(conversation: Conversation?, draftAgent: AgentKind): ai.antigem.data.agent.AgentChatOptionsBackend? =
        when (backendRegistry.ownerOf(conversation)) {
            AgentBackendRegistry.Owner.NATIVE -> (conversation?.agent ?: draftAgent).let { agent ->
                when (agent) {
                    AgentKind.AGY -> agyBackend
                    AgentKind.DSH -> dshBackend
                    AgentKind.CODEX -> codexBackend
                    AgentKind.CLAUDE -> claudeBackend
                    AgentKind.OPENCODE -> openCodeBackend
                    else -> backendRegistry.backendOf(agent) as? ai.antigem.data.agent.AgentChatOptionsBackend
                }
            }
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

    internal val displayRoute = store.currentConversation.map(::routeForDisplay)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, routeForDisplay(store.currentConversation.value))

    internal val isAcpActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.ACP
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
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    // Subscribe when the ACP session actually exists, not just when its conversation id changes.
    val activeChatQuota = activeAcp.map { it?.transcript?.conversation?.id }.distinctUntilChanged().flatMapLatest { id ->
        if (id == null) flowOf(null) else acpBackend.quotas(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refreshChatControlQuota() {
        store.currentConversation.value?.let { backendRegistry.controlBackend(it)?.refreshQuotas(it.id) }
    }

    val activeControls: StateFlow<AgentChatControls?> = combine(
        displayRoute,
        backendRegistry.rustBackend(ai.antigem.data.session.ProviderId.ACP)?.acpControls ?: flowOf(null),
    ) { (owner, _, id), controls ->
        controls?.takeIf { owner == AgentBackendRegistry.Owner.ACP && it.conversationId == id }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init { initAcpAndControlObservers() }

    internal val isPaseoActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.PASEO

    /** Agent used for new chats, picked on the empty chat screen (remembered). */
    val newChatAgent: StateFlow<AgentKind> = claudePrefs.newChatAgent

    internal val agentPrefs = ai.antigem.data.agent.AgentPreferences(application)
    /** Agents the app runs (Antigravity only until the user chooses). */
    val enabledAgents: StateFlow<Set<AgentKind>> = agentPrefs.enabled
    /** The first-launch agent choice was made. */
    val hasChosenAgents: StateFlow<Boolean> = agentPrefs.hasChosen

    internal val _isApplyingAgents = MutableStateFlow(false)
    /** The bridge is restarting for a new agent selection. */
    val isApplyingAgents: StateFlow<Boolean> = _isApplyingAgents.asStateFlow()

    internal val isAgyEnabled get() = AgentKind.AGY in enabledAgents.value
    internal val isClaudeEnabled get() = AgentKind.CLAUDE in enabledAgents.value
    internal val isOpenCodeEnabled get() = AgentKind.OPENCODE in enabledAgents.value
    internal val isCodexEnabled get() = AgentKind.CODEX in enabledAgents.value
    internal val isDshEnabled get() = AgentKind.DSH in enabledAgents.value

    fun applyAgents(agents: Set<AgentKind>) = applyAgentsImpl(agents)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> routed(
        native: (AgentChatBackend) -> Flow<T>,
        paseo: Flow<T>? = null,
        acpFallback: T,
        paseoFallback: T = acpFallback,
        acpControls: ((AgentChatControls) -> T)? = null,
        acpRust: ((String?, ai.antigem.data.session.RustAgentChatBackend) -> Flow<T>)? = null,
        acp: ((ai.antigem.data.agent.acp.AcpSessionState) -> T)? = null,
        started: SharingStarted = SharingStarted.Eagerly,
    ): StateFlow<T> {
        return displayRoute.flatMapLatest { (owner, agent, id) ->
            when {
                owner == AgentBackendRegistry.Owner.ACP -> if (acpControls != null) {
                    activeControls.map { controls ->
                        if (controls != null && controls.conversationId == id) acpControls(controls) else acpFallback
                    }
                } else if (acpRust != null) {
                    acpRust(id, rustAcpBackend)
                } else if (acp != null) {
                    activeAcp.map { session ->
                        if (session != null && session.transcript.conversation.id == id) acp(session) else acpFallback
                    }
                } else flowOf(acpFallback)
                owner == AgentBackendRegistry.Owner.PASEO -> paseo ?: flowOf(paseoFallback)
                else -> native(backendRegistry.backendOf(agent))
            }
        }.distinctUntilChanged().stateIn(viewModelScope, started, (native(agyBackend.rustBackend) as? StateFlow<T>)?.value ?: acpFallback)
    }

    internal fun conversationFor(id: String): Conversation? =
        backendRegistry.findConversation(id, store.currentConversation.value)

    internal fun requireConversation(id: String): Conversation? =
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
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val isStreaming = routed(
        AgentChatBackend::isStreaming,
        combine(rustPaseoBackend.isStreaming, paseoBackend.isStreaming) { rust, legacy -> rust || legacy },
        acpFallback = false,
        acpRust = { id, rust ->
            combine(rust.isStreaming, activeAcp) { streaming, legacy ->
                streaming || (legacy != null && legacy.transcript.conversation.id == id && legacy.generating)
            }
        },
    )
    val focusedPaseoUsage = combine(
        store.currentConversation.map { it?.takeIf { conversation -> conversation.paseo }?.id }.distinctUntilChanged(),
        paseoBackend.usage
    ) { id, usage ->
        id?.let { it to usage[it] }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    internal val rustPaseoBackend get() = rustSessionHub.backend(ai.antigem.data.session.ProviderId.PASEO)
    private val paseoContextState = combine(
        rustPaseoBackend.contextState,
        focusedPaseoUsage,
    ) { rustCtx, focused ->
        if (rustCtx != ai.antigem.domain.model.ContextWindowState.EMPTY) return@combine rustCtx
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
    val activeReportedUsage = combine(
        rustPaseoBackend.sessionUsage,
        focusedPaseoUsage,
    ) { rustUsage, focused ->
        when {
            rustUsage.hasAnyData -> ai.antigem.domain.model.ReportedTokenUsage(
                rustUsage.totalInputTokens.takeIf { it > 0L },
                rustUsage.totalOutputTokens.takeIf { it > 0L },
                rustUsage.totalCacheReadTokens.takeIf { it > 0L },
            )
            focused != null -> {
                val (_, value) = focused
                ai.antigem.domain.model.ReportedTokenUsage(value?.input, value?.output, value?.cacheRead)
            }
            else -> null
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activeContextState = routed(
        AgentChatBackend::contextState,
        paseoContextState,
        acpFallback = ai.antigem.domain.model.ContextWindowState.EMPTY,
        acpRust = { id, rust ->
            combine(rust.contextState, activeAcp) { rustCtx, legacy ->
                if (rustCtx != ai.antigem.domain.model.ContextWindowState.EMPTY) rustCtx
                else legacy?.takeIf { it.transcript.conversation.id == id }?.contextSnapshot()
                    ?: ai.antigem.domain.model.ContextWindowState.EMPTY
            }
        },
        started = SharingStarted.WhileSubscribed(5_000),
    )
    internal val turnQuotaDeltas = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val sessionQuotaDeltas = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val sessionBaselineQuotas = java.util.concurrent.ConcurrentHashMap<String, List<QuotaWindowUi>>()

    private val rawActiveSessionUsage = routed(
        AgentChatBackend::sessionUsage,
        rustPaseoBackend.sessionUsage,
        acpFallback = ai.antigem.domain.model.SessionUsageSummary.EMPTY,
        acpRust = { id, rust ->
            combine(rust.sessionUsage, activeAcp) { rustUsage, legacy ->
                if (rustUsage.hasAnyData && (id == null || rustUsage.conversationId == id)) rustUsage
                else legacy?.takeIf { it.transcript.conversation.id == id }?.sessionUsageSnapshot()
                    ?: ai.antigem.domain.model.SessionUsageSummary.EMPTY
            }
        },
        started = SharingStarted.WhileSubscribed(5_000),
    )

    val activeSessionUsage: StateFlow<ai.antigem.domain.model.SessionUsageSummary> = combine(
        rawActiveSessionUsage,
        store.currentConversation.map { it?.id }.distinctUntilChanged(),
        sessionQuotaDeltas
    ) { summary, convId, deltas ->
        val delta = convId?.let(deltas::get)
        if (delta.isNullOrBlank() || summary.quotaDeltaLabel == delta) summary
        else summary.copy(quotaDeltaLabel = delta)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ai.antigem.domain.model.SessionUsageSummary.EMPTY)

    internal val acpRunSnapshots = acpBackend.sessions.map { sessions ->
        sessions.mapValues { (_, session) -> session.runSnapshot() }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override val activeRunStates: StateFlow<Map<String, ai.antigem.domain.model.AgentRunSnapshot>> = buildActiveRunStatesFlow()
    val activeRunState = combine(
        store.currentConversation.map { it?.id }.distinctUntilChanged(), activeRunStates
    ) { id, snapshots ->
        id?.let(snapshots::get) ?: ai.antigem.domain.model.AgentRunSnapshot.IDLE
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ai.antigem.domain.model.AgentRunSnapshot.IDLE)

    val activeMcpToolProgress: StateFlow<String?> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.CODEX).mcpToolProgress,
    ) { conv, progressMap ->
        if (conv == null || conv.agent != AgentKind.CODEX || conv.paseo || conv.acpProvider != null) {
            null
        } else {
            progressMap.values.lastOrNull()?.message?.trim()?.takeIf(String::isNotBlank)
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activePaseoWaitingOn: StateFlow<String?> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.PASEO).paseoWaitingOn,
    ) { conv, waiting ->
        if (conv?.paseo == true) waiting else null
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activePaseoBackgroundWorkCount: StateFlow<Int> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.PASEO).paseoBackgroundWorkCount,
    ) { conv, count ->
        if (conv?.paseo == true) count else 0
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val activePaseoSendDisposition: StateFlow<String?> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.PASEO).lastSendDisposition,
    ) { conv, disposition ->
        if (conv?.paseo == true) disposition else null
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activeQuotaExhausted: StateFlow<Boolean> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.OPENCODE).quotaExhausted,
    ) { conv, exhausted ->
        conv != null && conv.agent == AgentKind.OPENCODE && !conv.paseo && conv.acpProvider == null && exhausted
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val activeAcpNotice: StateFlow<String?> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.ACP).acpSessionNotice,
    ) { conv, notice ->
        if (conv?.acpProvider != null) notice else null
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activeOpenCodeShell: StateFlow<Boolean> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.OPENCODE).openCodeShellActive,
    ) { conv, active ->
        conv != null && conv.agent == AgentKind.OPENCODE && !conv.paseo && conv.acpProvider == null && active
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val activeOpenCodeRevertStaged: StateFlow<Boolean> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.OPENCODE).openCodeRevertStaged,
    ) { conv, staged ->
        conv != null && conv.agent == AgentKind.OPENCODE && !conv.paseo && conv.acpProvider == null && staged
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val activeClaudeHook: StateFlow<String?> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.CLAUDE).claudeActiveHookNotice,
    ) { conv, hook ->
        if (conv != null && conv.agent == AgentKind.CLAUDE && !conv.paseo && conv.acpProvider == null) hook else null
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activePromptSuggestions: StateFlow<List<String>> = combine(
        store.currentConversation,
        rustSessionHub.backend(ai.antigem.data.session.ProviderId.ACP).acpPromptSuggestions,
        isStreaming,
    ) { conv, suggestions, streaming ->
        if (conv?.acpProvider != null && !streaming) suggestions else emptyList()
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val busyDeliveryMode: StateFlow<String>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.busyDeliveryMode

    val paseoTurnBehavior: StateFlow<String>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.paseoTurnBehavior

    val chatDisplayPolicy: StateFlow<ai.antigem.domain.model.ChatDisplayPolicy>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.policy

    init {
        ai.antigem.data.preferences.ChatDisplayPrefs.init(application)
        observeLocalTokenUsage(application, viewModelScope, store.currentConversation, backendRegistry)
    }

    fun setBusyDeliveryMode(mode: String) {
        ai.antigem.data.preferences.ChatDisplayPrefs.setBusyDeliveryMode(mode)
    }

    fun setPaseoTurnBehavior(behavior: String) {
        ai.antigem.data.preferences.ChatDisplayPrefs.setPaseoTurnBehavior(behavior)
    }

    fun updateChatDisplayPolicy(policy: ai.antigem.domain.model.ChatDisplayPolicy) {
        ai.antigem.data.preferences.ChatDisplayPrefs.update(policy)
    }
    private fun chatModels(backend: AgentChatBackend) = when (backend.kind) {
        AgentKind.AGY -> combine(agyBackend.availableModels, backend.availableModels) { facade, rust ->
            facade.ifEmpty { rust }
        }
        AgentKind.CODEX -> combine(codexBackend.availableModels, backend.availableModels) { facade, rust ->
            facade.ifEmpty { rust }
        }
        AgentKind.CLAUDE -> combine(claudeBackend.availableModels, backend.availableModels) { facade, rust ->
            facade.ifEmpty { rust }
        }
        AgentKind.OPENCODE -> openCodeBackend.chatAvailableModels
        AgentKind.DSH -> dshBackend.availableModels
        else -> backend.availableModels
    }

    val availableModels = routed(::chatModels, acpFallback = emptyList(), acpControls = { it.models })
    val enabledModels = routed({ if (it.kind == AgentKind.AGY) agyBackend.enabledModels else chatModels(it) },
        acpFallback = emptyList(), acpControls = { it.models }, started = SharingStarted.WhileSubscribed(5_000))
    val isRefreshingModels = routed({ when (it.kind) {
        AgentKind.OPENCODE -> openCodeBackend.chatIsRefreshingModels
        AgentKind.DSH -> dshBackend.isRefreshingModels
        else -> it.isRefreshingModels
    } },
        acpFallback = true, paseoFallback = false, acp = { it.connecting }, started = SharingStarted.WhileSubscribed(5_000))
    val selectedModelId = routed(AgentChatBackend::selectedModelId, acpFallback = "", acpControls = { it.modelId })
    override val currentModelDisplayName: StateFlow<String> = buildCurrentModelDisplayNameFlow()
    val preferredModelName = agyBackend.preferredModelName
    internal val focusedClaudeAccount = combine(
        store.currentConversation.map { focusedClaudeId(it) }.distinctUntilChanged(),
        claudeBackend.conversations,
        endpointChanges
    ) { id, _, _ ->
        id?.let { claudeAccountTarget(it) }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val claudeChatUsage = combine(focusedClaudeAccount, claudeAccount.usage, claudeAccount.sessionAccount) { target, defaults, native ->
        if (target == null || !target.second) claudeAccount.observedDefaultUsage(defaults)
        else claudeAccount.observedSessionAccount(native, target.first, target.third)?.usage
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refreshClaudeChatAccount(force: Boolean = false) = refreshClaudeChatAccountImpl(force)
    internal val claudeQuotas: Flow<List<ModelQuota>> = buildClaudeQuotasFlow()
    internal val codexQuotas: Flow<List<ModelQuota>> = buildCodexQuotasFlow()
    val quotas = routed({ backend -> when (backend.kind) {
        AgentKind.AGY -> agyBackend.quotas
        AgentKind.CLAUDE -> claudeQuotas
        AgentKind.OPENCODE, AgentKind.DSH -> flowOf(emptyList<ModelQuota>())
        AgentKind.CODEX -> codexQuotas
    } }, acpFallback = emptyList(), started = SharingStarted.WhileSubscribed(5_000))
    val quotaSummary = agyBackend.quotaSummary

    internal fun observeNativeComposerQuota(backend: AgentChatOptionsBackend, model: AiModel): Flow<List<QuotaWindowUi>> =
        observeNativeComposerQuotaImpl(backend, model)
    internal fun observeNativeComposerBalance(backend: AgentChatOptionsBackend): Flow<ComposerBalanceUi?> =
        observeNativeComposerBalanceImpl(backend)
    internal fun isFocusedNativeOptionsBackend(backend: AgentChatOptionsBackend, conversationId: String?): Boolean =
        isFocusedNativeOptionsBackendImpl(backend, conversationId)
    internal val _composerControlMutations = MutableStateFlow<Map<ComposerControlKey, ai.antigem.data.agent.AgentControlMutation>>(emptyMap())
    internal val composerControlMutations = _composerControlMutations.asStateFlow()
    internal val visibleControlSurfaces = mutableMapOf<ComposerControlSurface, Int>()

    internal suspend fun refreshNativeComposerQuota(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String) =
        refreshNativeComposerQuotaImpl(backend, conversationId, modelId)
    val isLoadingConversation = routed(
        AgentChatBackend::isLoadingConversation,
        acpFallback = false,
        paseoFallback = false,
        acpRust = { id, rust ->
            combine(rust.isLoadingConversation, activeAcp) { loading, legacy ->
                loading || (legacy != null && legacy.transcript.conversation.id == id && legacy.busy && legacy.transcript.messages.isEmpty())
            }
        },
        started = SharingStarted.WhileSubscribed(5_000),
    )
    val bridgeStatusMessage = agyBackend.bridgeStatusMessage
    val isServerOnline = agyBackend.isServerOnline
    internal val _isForegroundReconnecting = MutableStateFlow(false)
    val isForegroundReconnecting: StateFlow<Boolean> = _isForegroundReconnecting.asStateFlow()
    internal var foregroundReconnectJob: Job? = null
    val isReconnecting = agyBackend.isReconnecting
    val agyAuthInfo = agyBackend.agyAuthInfo
    val isAuthBusy = agyBackend.isAuthBusy
    val authFeedbackMessage = agyBackend.authFeedbackMessage
    fun onDrawerOpened() = agyBackend.onDrawerOpened()
    fun checkAgyAuthStatus(userInitiated: Boolean = false) = agyBackend.checkAgyAuthStatus(userInitiated)
    fun loginToAgyHub() = agyBackend.loginToAgyHub()
    val activeInstances = agyBackend.activeInstances
    /**
     * Keeps the screen on while an agent is running.
     */
    // Sidebar and background-work indicators depend on conversation summaries,
    // not on the transcript deltas emitted by each ACP session.
    private val acpConversationSummaries = acpBackend.sessions.map { sessions ->
        sessions.values.mapNotNull { it.historyConversation }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun Flow<List<Conversation>>.hasRunningChat(): Flow<Boolean> =
        map { conversations -> conversations.any { it.isRunning } }.distinctUntilChanged()

    val hasAnyPendingApproval: StateFlow<Boolean> = combine(
        dshBackend.pendingInteractions.map { it.hasPending }.distinctUntilChanged(),
        agyBackend.pendingApprovals.map { it.isNotEmpty() }.distinctUntilChanged(),
        claudeBackend.pendingPermissions.map { it.isNotEmpty() }.distinctUntilChanged(),
        openCodeBackend.pendingPermissions.map { it.isNotEmpty() }.distinctUntilChanged(),
        openCodeBackend.pendingForms.map { it.isNotEmpty() }.distinctUntilChanged(),
        openCodeBackend.childInteractions.map { list -> list.any { it.needsApproval || it.needsInput } }.distinctUntilChanged(),
        codexBackend.pendingApprovals.map { it.isNotEmpty() }.distinctUntilChanged(),
        rustPaseoBackend.pendingApprovals.map { it.isNotEmpty() }.distinctUntilChanged(),
        paseoBackend.permissions.map { it.isNotEmpty() }.distinctUntilChanged(),
        rustAcpBackend.pendingApprovals.map { it.isNotEmpty() }.distinctUntilChanged(),
        acpBackend.sessions.map { sessions ->
            sessions.values.any { it.approvals.isNotEmpty() || it.elicitations.isNotEmpty() }
        }.distinctUntilChanged(),
    ) { pending ->
        pending.any { it }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        agyBackend.isAnyGenerationOrTaskActive,
        claudeBackend.isCurrentChatActivelyRunning,
        openCodeBackend.isCurrentChatActivelyRunning,
        codexBackend.isCurrentChatActivelyRunning,
        dshBackend.isStreaming,
        paseoBackend.isStreaming,
        dshBackend.conversations.hasRunningChat(),
        claudeBackend.conversations.hasRunningChat(),
        openCodeBackend.conversations.hasRunningChat(),
        codexBackend.conversations.hasRunningChat(),
        rustPaseoBackend.isStreaming,
        rustPaseoBackend.conversations.hasRunningChat(),
        paseoBackend.conversations.hasRunningChat(),
        rustAcpBackend.isStreaming,
        rustAcpBackend.conversations.hasRunningChat(),
        acpBackend.sessions.map { sessions -> sessions.values.any { it.busy || it.generating } }.distinctUntilChanged(),
    ) { active ->
        active.any { it }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isCurrentChatActivelyRunning = routed(
        { backend ->
            when (backend.kind) {
                AgentKind.AGY -> agyBackend.isCurrentChatActivelyRunning
                AgentKind.CLAUDE -> claudeBackend.isCurrentChatActivelyRunning
                AgentKind.OPENCODE, AgentKind.CODEX, AgentKind.DSH -> backend.isStreaming
            }
        },
        combine(rustPaseoBackend.isStreaming, paseoBackend.isStreaming) { rust, legacy -> rust || legacy },
        acpFallback = false,
        acpRust = { id, rust ->
            combine(rust.isStreaming, activeAcp) { streaming, legacy ->
                streaming || (legacy != null && legacy.transcript.conversation.id == id && legacy.busy && !legacy.connecting)
            }
        },
    )
    override val isCurrentChatStreaming: StateFlow<Boolean> get() = isCurrentChatActivelyRunning
    val isCurrentChatBackgroundActive = routed({ if (it.kind == AgentKind.AGY) agyBackend.isCurrentChatBackgroundActive else flowOf(false) }, acpFallback = false, started = SharingStarted.WhileSubscribed(5_000))
    fun terminateInstance(conversationId: String) = terminateInstanceImpl(conversationId)
    fun retryConnections() = retryConnectionsImpl()
    @Volatile internal var isAppInBackground: Boolean = false
    @Volatile internal var networkInterruptedWhileBackgrounded: Boolean = false
    fun onAppBackgrounded() = onAppBackgroundedImpl()
    fun onAppReturnedFromBackground(awayMs: Long) = onAppReturnedFromBackgroundImpl(awayMs)
    fun onAppForegrounded() = onAppForegroundedImpl()
    fun canChangeWorkingDirectory(conversation: Conversation?): Boolean = canChangeWorkingDirectoryImpl(conversation)
    fun changeWorkingDirectory(conversationId: String, path: String): String? = changeWorkingDirectoryImpl(conversationId, path)
    fun onProjectChanged(projectPath: String) = onProjectChangedImpl(projectPath)
    fun canChangeChatWorkspace(conversation: Conversation?): Boolean = canChangeChatWorkspaceImpl(conversation)
    fun selectChatWorkspace(project: ai.antigem.data.daemon.ProjectItem?): Boolean = selectChatWorkspaceImpl(project)
    fun startNewChat() = startNewChatDefaultImpl()
    /** New chat with [agent] (e.g. `/clear` in a Claude chat), without changing the new-chat default. */
    fun startNewChat(agent: AgentKind) = startNewChatInternal(agent, nativeOnly = false)
    fun startNewAcpChat(provider: ai.antigem.data.agent.acp.AcpProvider) = startNewAcpChatImpl(provider)
    fun startCloudChat(projectId: String) = startCloudChatImpl(projectId)
    fun switchAgyProtocol(expectedId: String?, useAcp: Boolean): Boolean = switchAgyProtocolImpl(expectedId, useAcp)
    suspend fun enterTeamMode(expectedId: String?, agent: AgentKind, modelId: String): Boolean = enterTeamModeImpl(expectedId, agent, modelId)
    suspend fun enterTeamModeForProvider(expectedId: String?, providerId: String, modelId: String): Boolean = enterTeamModeForProviderImpl(expectedId, providerId, modelId)
    fun leaveTeamMode(expectedId: String?, plan: Boolean? = null): Boolean = leaveTeamModeImpl(expectedId, plan)
    fun openOpenCodeChild(parentId: String, childId: String) = openOpenCodeChildImpl(parentId, childId)
    /** Staged cross-engine handoff (`mode = "continue"`) or `@thread` reference (`mode = "reference"`). */
    data class PendingThreadContext(
        val threadId: String,
        val title: String,
        val sourceAgent: String,
        val mode: String,
        val hiddenBlock: String,
    )

    internal val _pendingThreadContexts = MutableStateFlow<List<PendingThreadContext>>(emptyList())
    val pendingThreadContexts: StateFlow<List<PendingThreadContext>> = _pendingThreadContexts.asStateFlow()

    fun removePendingThreadContext(threadId: String) {
        _pendingThreadContexts.update { list -> list.filterNot { it.threadId == threadId } }
    }

    fun clearPendingThreadContexts() {
        _pendingThreadContexts.value = emptyList()
    }

    suspend fun attachThreadReference(
        threadId: String,
        title: String,
        sourceAgent: String,
    ): Result<Unit> = attachThreadReferenceImpl(threadId, title, sourceAgent)
    suspend fun handoffConversationToEngine(
        conversationId: String,
        title: String,
        sourceAgent: String,
        targetAgent: AgentKind,
        targetAcpProvider: ai.antigem.data.agent.acp.AcpProvider? = null,
    ): Result<Unit> = handoffConversationToEngineImpl(conversationId, title, sourceAgent, targetAgent, targetAcpProvider)
    fun selectConversation(id: String) = selectConversationImpl(id)
    fun startPersistentStream(conversationId: String) = startPersistentStreamImpl(conversationId)
    fun deleteConversation(id: String) = deleteConversationImpl(id)
    fun forkConversation(id: String) = forkConversationImpl(id)
    fun reconnectChatControls() = reconnectChatControlsImpl()
    fun selectChatOption(optionId: String, choiceId: String) = selectChatOption(optionId, choiceId, null)
    internal fun selectChatOption(optionId: String, choiceId: String, expectedConversationId: String?) = selectChatOptionImpl(optionId, choiceId, expectedConversationId)
    fun answerChatApproval(requestId: String, choiceId: String?) =
        answerChatApproval(store.currentConversation.value?.id, requestId, choiceId)
    internal fun answerChatApproval(conversationId: String?, requestId: String, choiceId: String?) = answerChatApprovalImpl(conversationId, requestId, choiceId)
    internal fun selectModelForConversation(conversationId: String?, modelId: String) = selectModelForConversationImpl(conversationId, modelId)
    internal var nativeTerminalOpen = false
    internal var terminalBoundary = 0L

    /** Invalidate deferred sends when the interactive terminal takes or releases the UI. */
    fun setNativeTerminalOpen(open: Boolean) {
        if (nativeTerminalOpen != open) {
            nativeTerminalOpen = open
            terminalBoundary++
            if (open) cancelPendingAcpFirstSend()
        }
    }

    internal data class SendOrigin(
        val conversationId: String?,
        val agent: AgentKind?,
        val acpProvider: String?,
        val paseo: Boolean,
        val hostKey: String,
        val localRuntimeId: String?,
        val workspaceUri: String?,
        val cloud: Boolean,
        val terminalBoundary: Long,
        val attachmentIds: Set<String>,
        val cloudProjectId: String? = null,
        val draftSessionId: String? = null,
    ) {
        fun snapshot() = SendOriginSnapshot(conversationId, agent?.name, paseo, hostKey,
            workspaceUri, acpProvider, cloud, terminalBoundary, attachmentIds, cloudProjectId, draftSessionId)
    }

    internal val recallSendGate = Mutex()
    internal val sendEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    internal val pendingAcpUploads = mutableSetOf<String>()
    internal val pendingAcpFirstSend = MutableStateFlow<PendingAcpFirstSend?>(null)
    enum class ChatContextMode { STANDARD, DOT_IM }

    fun sendMessage(
        content: String,
        paseoTurnBehavior: String? = null,
        deliveryMode: String? = null,
        onUndelivered: ((String, String) -> Unit)? = null,
        allowAcpConnectionWait: Boolean = false,
        onOutcome: ((SendMessageResult) -> Unit)? = null,
        contextMode: ChatContextMode = ChatContextMode.STANDARD,
        dotSystemContext: String? = null,
        dotDisableTools: Boolean = true,
    ): SendMessageResult {
        ai.antigem.data.local.LocalAgentLifecycleSignal.commitModelSelection()
        return sendMessageImpl(
        content = content,
        paseoTurnBehavior = paseoTurnBehavior,
        deliveryMode = deliveryMode,
        onUndelivered = onUndelivered,
        onOutcome = onOutcome,
        allowAcpConnectionWait = allowAcpConnectionWait,
        contextMode = contextMode,
        dotSystemContext = dotSystemContext,
        dotDisableTools = dotDisableTools,
        )
    }
    fun retryMessage(target: ChatMessage) = retryMessageImpl(target)
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) = revertAndEditLastUserMessageImpl(targetMsg, onRestored)
    /** Sidebar export / share of a Claude chat that is not open. */
    override suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage> = claudeBackend.loadMessages(conversationId)

    /** Sidebar export / share of an OpenCode chat that is not open. */
    override suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage> = openCodeBackend.loadMessages(conversationId)

    /** Sidebar export / share of a Codex chat that is not open. */
    override suspend fun loadCodexMessages(conversationId: String): List<ChatMessage> =
        codexBackend.loadMessages(conversationId)
    suspend fun loadPaseoMessages(conversationId: String): List<ChatMessage> =
        rustPaseoBackend.readSessionMessages(conversationId).ifEmpty { paseoBackend.loadMessages(conversationId) }
    suspend fun loadAcpMessages(conversationId: String): List<ChatMessage> =
        rustAcpBackend.readSessionMessages(conversationId).ifEmpty { acpBackend.sessions.value[conversationId]?.transcript?.messages.orEmpty() }
    override suspend fun loadMemoryMessages(conversation: Conversation): List<ChatMessage> =
        when {
            conversation.acpProvider != null -> loadAcpMessages(conversation.id)
            conversation.paseo -> loadPaseoMessages(conversation.id)
            conversation.agent == AgentKind.DSH -> loadDshMessages(conversation.id)
            else -> super.loadMemoryMessages(conversation)
        }

    /** Sidebar export / share of a DSH chat that is not open. */
    suspend fun loadDshMessages(conversationId: String): List<ChatMessage> = dshBackend.loadMessages(conversationId)

    fun renameConversation(id: String, title: String) = renameConversationImpl(id, title)
    fun setConversationArchived(id: String, archived: Boolean) = setConversationArchivedImpl(id, archived)
    private val _showArchivedChats = MutableStateFlow(false)
    val showArchivedChats: StateFlow<Boolean> = _showArchivedChats.asStateFlow()
    fun setShowArchivedChats(on: Boolean) { _showArchivedChats.value = on }
    fun stopStreaming() {
        store.currentConversation.value?.id?.let { cancelPendingAcpFirstSend(conversationId = it) }
        backendRegistry.stopStreaming(store.currentConversation.value)
    }
    override fun stopConversationFromNotification(conversationId: String) = stopConversationFromNotificationImpl(conversationId)
    override fun respondApprovalFromNotification(conversationId: String, approve: Boolean) = respondApprovalFromNotificationImpl(conversationId, approve)

    /** Messages sent while the agent was working, waiting to be delivered (queued-messages card). */
    val queuedMessages = routed({ backend -> when (backend.kind) {
        AgentKind.AGY -> agyBackend.queuedMessages
        AgentKind.CLAUDE -> claudeBackend.queuedMessages
        AgentKind.DSH -> dshBackend.queuedMessages
        AgentKind.OPENCODE -> openCodeBackend.queuedMessages
        AgentKind.CODEX -> codexBackend.queuedMessages
    } }, paseoBackend.queuedMessages, acpFallback = emptyList(), started = SharingStarted.WhileSubscribed(5_000))
    fun sendQueuedNow(conversationId: String?, id: String) = sendQueuedNowImpl(conversationId, id)
    fun deleteQueued(conversationId: String?, id: String) = deleteQueuedImpl(conversationId, id)
    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) = refreshQuotasImpl(force, showToastFeedback)
    fun approveAndExecuteTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, scope: String? = null) = approveAndExecuteTerminalToolImpl(toolCall, messageId, scope)
    fun rejectTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) = rejectTerminalToolImpl(toolCall, messageId, reason)
    fun approveAllPendingTools(list: List<PendingToolApproval>) = approveAllPendingToolsImpl(list)
    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) = rejectAllPendingToolsImpl(list, reason)
    fun terminateRunningTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) = terminateRunningTerminalToolImpl(toolCall, messageId)
    fun proceedAfterTermination(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) = proceedAfterTerminationImpl(toolCall, messageId, userInstructions)
    fun submitUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = submitUserChoicesImpl(toolCall, messageId, responses, summaryDisplay)
    fun skipUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto> = emptyList()) = skipUserChoicesImpl(toolCall, messageId, responses)
    fun cancelUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) = cancelUserChoicesImpl(toolCall, messageId)
    internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal val _conversations = store.conversations
    /** Every conversation of the enabled agents. */
    private val providerConversations = enabledAgents.flatMapLatest { enabled ->
        if (enabled.isEmpty()) flowOf(emptyList())
        else combine(enabled.map { backendRegistry.backendOf(it).conversations }) { catalogs ->
            catalogs.flatMap { it }
        }
    }.distinctUntilChanged()
    override val allConversations: StateFlow<List<Conversation>> = combine(
        providerConversations,
        rustPaseoBackend.conversations,
        rustAcpBackend.conversations,
        paseoBackend.conversations,
        acpConversationSummaries,
    ) { providers, rustPaseo, rustAcp, legacyPaseo, legacyAcp ->
        ArrayList<Conversation>(providers.size + rustPaseo.size + rustAcp.size + legacyPaseo.size + legacyAcp.size).apply {
            addAll(providers)
            addAll(rustPaseo)
            addAll(rustAcp)
            addAll(legacyPaseo)
            addAll(legacyAcp)
            sortByDescending { it.updatedAt }
            val seen = HashSet<String>()
            if (removeAll { !seen.add(it.id) }) trimToSize()
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val dotHiddenConversationIds = combine(
        ai.antigem.ui.team.TeamDotConversationStore.get(application).hiddenBackendConversationIds,
        ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application).ids,
    ) { storeHidden, runtimeHidden ->
        if (storeHidden.isEmpty()) runtimeHidden
        else if (runtimeHidden.isEmpty()) storeHidden
        else storeHidden + runtimeHidden
    }
    internal val dotIsolatedRegistry = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)
    val conversations: StateFlow<List<Conversation>> = combine(allConversations, dotHiddenConversationIds) { all, hidden ->
        all.filterNot {
            dotIsolatedRegistry.isIsolated(it) ||
                it.id in hidden ||
                (it.sessionId.isNotBlank() && it.sessionId in hidden)
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()

    internal val chatBoundActions = ChatBoundActionSlot()
    internal val sharedChatImports = SharedChatImportSlot<ai.antigem.ui.components.SharedConversationData>()

    internal val _incomingMarkdownPreview = MutableStateFlow<Pair<String, String>?>(null)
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
    internal val rawMessages: StateFlow<List<ChatMessage>> = routed(AgentChatBackend::messages, store.messages, acpFallback = emptyList(), acp = { it.transcript.messages })
    override val messages: StateFlow<List<ChatMessage>> = buildMessagesFlow()
    val focusedSelectedModelId: StateFlow<String> = buildFocusedSelectedModelIdFlow()
    val focusedPaseoSubmissions: StateFlow<Map<String, ai.antigem.data.agent.paseo.PaseoSubmission>> = buildFocusedPaseoSubmissionsFlow()
    internal val canonicalChatProjection = buildCanonicalChatProjection()
    val canonicalMessages: StateFlow<List<ChatMessage>> = buildCanonicalMessagesFlow()
    val displayMessages: StateFlow<List<ChatMessage>> = buildDisplayMessagesFlow()
    val focusedPaseoPermission: StateFlow<ai.antigem.data.agent.paseo.PaseoPermission?> = buildFocusedPaseoPermissionFlow()
    val focusedPaseoQuota: StateFlow<ModelQuota?> = buildFocusedPaseoQuotaFlow()
    val focusedModelNames: StateFlow<Map<String, String>> = buildFocusedModelNamesFlow()
    val focusedBackendSlashCommands: StateFlow<List<ai.antigem.data.remote.SlashCommandItem>> = buildFocusedBackendSlashCommandsFlow()
    internal val backendConnectivityState: StateFlow<ChatBackendConnectivityState> = buildBackendConnectivityStateFlow()
    val isFocusedPlanModeActive: StateFlow<Boolean> = buildFocusedPlanModeActiveFlow()
    fun exitFocusedPlanMode() = exitFocusedPlanModeImpl()
    internal val focusedDshBannerState: StateFlow<DshComposerBannerState> = buildFocusedDshBannerStateFlow()
    internal val focusedOpenCodeFormsState: StateFlow<OpenCodeComposerFormsState> = buildFocusedOpenCodeFormsStateFlow()
    internal val paseoUiState: StateFlow<ChatPaseoUiState> = buildPaseoUiStateFlow()
    internal val agyLoginDialogState: StateFlow<AgyLoginDialogState> = buildAgyLoginDialogStateFlow()
    internal val focusedDshTrajectory: StateFlow<ai.antigem.protocol.dsh.DshTrajectorySnapshot> = buildFocusedDshTrajectoryFlow()
    internal val focusedSideQuestion: StateFlow<SideQuestionState?> = buildFocusedSideQuestionFlow()
    internal val agyDictationAvailable: StateFlow<Boolean> = buildAgyDictationAvailableFlow()
    internal val focusedClaudeModelInfos: StateFlow<List<ai.antigem.data.agent.claude.ClaudeModelInfo>> = buildFocusedClaudeModelInfosFlow()
    internal val openCodeConnectedProviders: StateFlow<List<String>> get() = openCodeBackend.connectedProviders
    internal val acpBackgroundReadinessChanges: StateFlow<Long> get() = acpBackend.backgroundReadinessChanges
    internal val paseoSessionControls: StateFlow<Map<String, ai.antigem.data.agent.paseo.PaseoV2Controller.SessionControls>>
        get() = paseoBackend.sessionControls

    internal fun clearPendingAgyLoginUrl() = agyBackend.clearPendingLoginUrl()
    internal fun clearAgyLoginIssue() = agyBackend.clearAgyLoginIssue()
    internal fun dismissSideQuestion() = agyBackend.dismissSideQuestion()
    internal fun answerPaseoPermission(
        pending: ai.antigem.data.agent.paseo.PaseoPermission,
        action: ai.antigem.data.agent.paseo.PaseoPermissionAction,
    ) = paseoBackend.answerPermission(pending, action)
    internal fun answerPaseoQuestion(
        pending: ai.antigem.data.agent.paseo.PaseoPermission,
        answers: Map<String, List<String>>?,
    ) = paseoBackend.answerQuestion(pending, answers)
    internal fun answerAcpElicitation(
        conversationId: String,
        requestId: String,
        action: String,
        content: kotlinx.serialization.json.JsonObject?,
    ): Boolean = acpBackend.answerElicitation(conversationId, requestId, action, content)
    internal fun ensureAcpConnected(conversationId: String) = acpBackend.ensureConnected(conversationId)
    internal fun refreshPaseoTeams() = paseoBackend.refresh()
    internal suspend fun signInAgyAcp(conversationId: String?) {
        acpBackend.signInAgy()
        conversationId?.let(acpBackend::ensureConnected)
    }
    internal val observedAgyAcpAccount get() = acpBackend.agyAcpAccount
    internal val observedAgyAcpLoginUrl get() = acpBackend.agyLoginUrl
    internal val acpDraftModels get() = acpBackend.draftModels
    internal fun acpControls(conversationId: String) = acpBackend.controls(conversationId)
    internal fun acpQuotas(conversationId: String) = acpBackend.quotas(conversationId)
    internal fun refreshAcpQuotas(conversationId: String) = acpBackend.refreshQuotas(conversationId)
    internal val acpSessions get() = acpBackend.sessions
    internal suspend fun inspectAgyNativeTasks(conversationId: String) =
        acpBackend.inspectAgyNativeTasks(conversationId)
    internal suspend fun inspectAgyNativeChildren(conversationId: String, childSessionId: String? = null) =
        acpBackend.inspectAgyNativeChildren(conversationId, childSessionId)
    internal suspend fun cancelAcpNativeChild(conversationId: String, childSessionId: String) =
        acpBackend.cancelNativeChild(conversationId, childSessionId)
    internal fun acpSessionTranscript(conversationId: String) = acpBackend.sessions.value[conversationId]?.transcript
    internal fun acpModelsForProvider(providerId: String): List<AiModel> = acpBackend.sessions.value.values
        .filter { it.transcript.provider.id == providerId }
        .flatMap { state -> acpBackend.controls(state.transcript.conversation.id)?.models.orEmpty() }
        .distinctBy { it.id }
        .map { AiModel(id = it.id, displayName = it.displayName) }
    internal suspend fun loadConversationMessages(id: String) = when {
        rustAcpBackend.conversations.value.any { it.id == id } || acpBackend.sessions.value.containsKey(id) -> loadAcpMessages(id)
        rustPaseoBackend.conversations.value.any { it.id == id } || paseoBackend.conversations.value.any { it.id == id } -> loadPaseoMessages(id)
        openCodeBackend.conversations.value.any { it.id == id } -> loadOpenCodeMessages(id)
        codexBackend.conversations.value.any { it.id == id } -> loadCodexMessages(id)
        dshBackend.conversations.value.any { it.id == id } -> loadDshMessages(id)
        else -> loadClaudeMessages(id)
    }
    internal suspend fun createPaseoAgent(
        title: String,
        cwd: String,
        prompt: String,
        settings: ai.antigem.data.agent.paseo.PaseoAgentSettings,
        parentId: String,
        requestedWorkspaceId: String,
        idempotencyKey: String?,
        openConversation: Boolean,
    ) = paseoBackend.createAgent(
        title = title,
        cwd = cwd,
        prompt = prompt,
        settings = settings,
        parentId = parentId,
        requestedWorkspaceId = requestedWorkspaceId,
        idempotencyKey = idempotencyKey,
        openConversation = openConversation,
    )
    internal fun selectPaseoProvider(providerId: String, modelId: String?) =
        paseoBackend.selectPaseoProvider(providerId, modelId)
    internal fun setDefaultPaseoSelection(provider: String, model: String?, profileId: String?) =
        paseoBackend.setDefaultPaseoSelection(provider, model, profileId)
    internal fun refreshPaseoProviders() = paseoBackend.refreshProviders()
    internal val agyIsServerOnline get() = agyBackend.isServerOnline
    internal val agyIsBridgeOnline get() = agyBackend.isBridgeOnline
    internal val agyHubAuthInfo get() = agyBackend.agyAuthInfo
    internal val agyEnabledModels get() = agyBackend.enabledModels
    internal val agyAvailableModels get() = agyBackend.availableModels
    internal fun forkAgyConversation(hubConversationId: String, targetStepIndex: Int) =
        agyBackend.forkConversation(hubConversationId, targetStepIndex)
    internal fun setNewAgyChatCloudProject(projectId: String?) =
        ai.antigem.data.session.RustBridgeControlStore.selectAgyCloudProject(projectId)
    internal fun activeAgyHubUrl(conversationId: String) = agyBackend.activeHubUrl(conversationId)
    internal fun setAgyConversationPinned(id: String, pinned: Boolean) = agyBackend.setPinned(id, pinned)
    internal fun cancelAgyLogin() = agyBackend.cancelAgyLogin()
    internal fun logoutFromAgyHub() = agyBackend.logoutFromAgyHub()
    internal suspend fun ensureAgyHubReadyForDictation(conversationId: String) =
        agyBackend.ensureAgyHubReadyForDictation(conversationId)
    internal suspend fun ensureAgyCascadeStartedForVoice(conversationId: String) =
        agyBackend.ensureCascadeStartedForVoice(conversationId)
    internal fun agyModelOfChat(conversationId: String) = agyBackend.modelOfChat(conversationId)
    internal fun startAgyPersistentStream(cascadeId: String) = agyBackend.startPersistentStream(cascadeId)
    internal suspend fun resolveReadyAgyHubForPrewarm(conversationId: String) =
        agyBackend.resolveReadyAgyHubForPrewarm(conversationId)
    internal fun clearAgyCsrfToken() = agyHubClient.clearCsrfToken()
    internal fun availableModelsFor(kind: AgentKind): List<AiModel> = when (kind) {
        AgentKind.CODEX -> codexBackend.availableModels.value
        AgentKind.CLAUDE -> claudeBackend.availableModels.value
        AgentKind.OPENCODE -> openCodeBackend.availableModels.value
        AgentKind.AGY -> agyEnabledModels.value.ifEmpty { agyAvailableModels.value }.ifEmpty { acpModelsForProvider("agy") }
        AgentKind.DSH -> dshBackend.availableModels.value
    }
    internal suspend fun refreshAgentStatus(kind: AgentKind) = when (kind) {
        AgentKind.CODEX -> codexBackend.refreshStatus()
        AgentKind.OPENCODE -> openCodeBackend.refreshStatus()
        AgentKind.CLAUDE -> claudeAccount.refreshStatus()
        AgentKind.DSH -> dshBackend.refreshAccountInfo()
        AgentKind.AGY -> Unit
    }
    internal fun agentToastsFor(kind: AgentKind): kotlinx.coroutines.flow.Flow<String> = when (kind) {
        AgentKind.OPENCODE -> openCodeBackend.toasts
        AgentKind.CODEX -> codexBackend.toasts
        AgentKind.CLAUDE -> claudeAccount.messages
        AgentKind.DSH -> dshBackend.toasts
        AgentKind.AGY -> kotlinx.coroutines.flow.emptyFlow()
    }
    internal val openCodeChildInteractions get() = openCodeBackend.childInteractions
    internal val openCodeNativeRevert get() = openCodeBackend.nativeRevert
    internal val openCodeNativeCompactionRequest get() = openCodeBackend.nativeCompactionRequest
    internal val openCodeIsStreaming get() = openCodeBackend.isStreaming
    internal fun observeOpenCodeSpeedBaseIds() = openCodeBackend.observeSpeedBaseIds()
    internal fun replyOpenCodePermission(permissionId: String, reply: String) =
        openCodeBackend.replyPermission(permissionId, reply)
    internal fun replyOpenCodePermission(
        permission: ai.antigem.data.agent.opencode.OpenCodeTranscript.Permission,
        reply: String,
        message: String? = null,
    ) = openCodeBackend.replyPermission(permission, reply, message)
    internal fun settleOpenCodeNativeRevert(sessionId: String, messageId: String, reviewId: String, commit: Boolean) =
        openCodeBackend.settleNativeRevert(sessionId, messageId, reviewId, commit)
    internal suspend fun readOpenCodeNativeContext(sessionId: String) =
        openCodeBackend.readNativeContext(sessionId)
    internal fun requestOpenCodeNativeCompaction(
        snapshot: ai.antigem.data.agent.opencode.OpenCodeSessionFacade.NativeContextSnapshot,
    ) = openCodeBackend.requestNativeCompaction(snapshot)
    internal suspend fun prepareOpenCodeNativeMove(id: String) = openCodeBackend.prepareNativeMove(id)
    internal suspend fun confirmOpenCodeNativeMove(
        review: ai.antigem.data.agent.opencode.OpenCodeSessionFacade.NativeMoveReview,
    ) = openCodeBackend.confirmNativeMove(review)
    internal fun refreshOpenCodeSlashCommands() = openCodeBackend.refreshSlashCommands()
    internal fun replyOpenCodeNativeForm(
        request: ai.antigem.data.agent.opencode.OpenCodeTranscript.Form,
        content: kotlinx.serialization.json.JsonObject?,
    ) = openCodeBackend.replyNativeForm(request, content)
    internal fun refreshClaudeAccountStatus() = claudeAccount.refreshStatus()
    internal val claudeControlMessages get() = claudeBackend.controlMessages
    internal fun refreshClaudeInfoForChat() = claudeBackend.refreshInfoForChat()
    internal fun claudeAppCommand(text: String) = claudeBackend.appCommand(text)
    internal fun approveClaudePlan(
        pending: ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission,
        nextMode: String,
    ) = claudeBackend.approvePlan(pending, nextMode)
    internal fun keepClaudePlanning(
        pending: ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission,
        feedback: String,
    ) = claudeBackend.keepPlanning(pending, feedback)
    internal fun approveClaudeToolAlways(
        pending: ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission,
        optionIndex: Int,
    ) = claudeBackend.approveToolAlways(pending, optionIndex)
    internal fun rejectClaudeToolById(
        pending: ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission,
        reason: String?,
    ) = claudeBackend.rejectToolById(pending, reason)
    internal fun submitClaudeChoices(
        pending: ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission,
        responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>,
    ) = claudeBackend.submitChoices(pending, responses)
    internal fun skipClaudeChoices(
        pending: ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission,
    ) = claudeBackend.skipChoices(pending)
    internal fun refreshCodexSkills(includeExtensions: Boolean = true) =
        codexBackend.refreshSkills(includeExtensions = includeExtensions)
    internal fun codexAppCommand(text: String) = codexBackend.appCommand(text)
    internal fun dshActivePermissionPreset(): String = dshBackend.activePermissionPreset.value
    internal fun dshHasAutoPermissionPreset(): Boolean =
        dshBackend.permissionPresets.value.any { it.id.equals("auto", ignoreCase = true) }
    internal fun approveDshAndEnableAutoPreset(eventId: String, sessionId: String, preset: String) =
        dshBackend.approveAndEnableAutoPreset(eventId, sessionId, preset = preset)
    internal fun respondDshApproval(eventId: String, allow: Boolean, reason: String? = null) =
        dshBackend.respondApproval(eventId, allow = allow, reason = reason)
    internal fun followDshJobOutput(jobId: String) = dshBackend.followJobOutput(jobId)
    internal suspend fun killDshJob(jobId: String) = dshBackend.killJob(jobId)
    internal suspend fun setDshAgentTeamEnabled(enabled: Boolean) = dshBackend.setAgentTeamEnabled(enabled)
    internal fun answerDshQuestion(
        question: ai.antigem.protocol.dsh.DshUserQuestionRequest,
        answers: List<ai.antigem.protocol.dsh.DshQuestionAnswer>,
    ) = dshBackend.answerQuestion(question, answers)
    internal fun rejectDshQuestion(question: ai.antigem.protocol.dsh.DshUserQuestionRequest) =
        dshBackend.rejectQuestion(question)
    internal fun startDshOfficialSignIn(autoInstallIfMissing: Boolean = false) =
        dshBackend.startOfficialSignIn(autoInstallIfMissing = autoInstallIfMissing)
    internal fun dismissDshAccountAlert() = dshBackend.dismissAccountAlert()
    internal fun actOnDshActionCard(cardId: String, verb: String) = dshBackend.actOnActionCard(cardId, verb)
    internal val dshRemoteBaseUrl get() = dshBackend.remoteBaseUrl
    internal fun dshFileLinkOrigin(conversationId: String, messageId: String) =
        dshBackend.fileLinkOrigin(conversationId, messageId)
    internal fun refreshDshSlashCommands() = dshBackend.refreshSlashCommands()
    internal suspend fun dshSessionRefCandidates(query: String) = dshBackend.sessionRefCandidates(query)
    internal suspend fun markDshSessionUnread(sessionId: String) = dshBackend.markSessionUnread(sessionId)
    internal fun refreshClaudeContextUsage() = claudeBackend.refreshContextUsage()
    internal fun restartClaudeChat(id: String, onDone: (String) -> Unit) = claudeBackend.restartChat(id, onDone)
    internal suspend fun exportOpenCodeNativeSession(id: String, sanitize: Boolean) =
        openCodeBackend.exportNativeSession(id, sanitize)
    internal fun codexNativeRuntimeId(conversationId: String) = codexBackend.nativeRuntimeId(conversationId)
    internal suspend fun readCodexSessionMcpStatus(threadId: String) = codexBackend.readSessionMcpStatus(threadId)
    internal fun setNewCodexChatCloudEnv(envId: String) = codexBackend.setNewChatCloudEnv(envId)
    internal suspend fun captureCodexTurn(chat: Conversation, modelId: String) =
        codexBackend.captureCodexTurn(chat, modelId)
    internal suspend fun readCodexBackgroundTurn(
        chat: Conversation,
        anchor: ai.antigem.data.agent.BackgroundReadback,
    ) = codexBackend.readBackgroundTurn(chat, anchor)
    internal suspend fun ensureCodexThreadReadyForVoice(id: String, onThreadReady: (String) -> Unit) =
        codexBackend.ensureThreadReadyForVoice(id, onThreadReady)

    // Unified read-only agent status/goal/children flows & intents for chat UI
    internal val openCodePendingPermissions get() = openCodeBackend.pendingPermissions
    internal val openCodeState get() = openCodeBackend.state
    internal val openCodeStatus get() = openCodeBackend.status
    internal val openCodeChatModelsError get() = openCodeBackend.chatModelsError
    internal fun openCodeNativeRuntimeId(sessionId: String) = openCodeBackend.nativeRuntimeId(sessionId)
    internal suspend fun openCodeNativeSessionState(sessionId: String) = openCodeBackend.nativeSessionState(sessionId)

    internal val codexState get() = codexBackend.state
    internal val codexStatus get() = codexBackend.status
    internal val codexAccount get() = codexBackend.account
    internal val codexModelsError get() = codexBackend.modelsError
    internal val codexFocusedNativeAccount get() = codexBackend.focusedNativeAccount
    internal suspend fun refreshCodexFocusedNativeAccount(threadId: String) =
        codexBackend.refreshFocusedNativeAccount(threadId)
    internal val codexGoal get() = codexBackend.goal
    internal val codexGoalBusy get() = codexBackend.goalBusy
    internal val codexGoalLoaded get() = codexBackend.goalLoaded
    internal val codexGoalError get() = codexBackend.goalError
    internal fun codexGoalAction(argument: String, objective: Boolean = false, tokenBudget: Long? = null, quiet: Boolean = false) =
        codexBackend.goalAction(argument, objective, tokenBudget, quiet)
    internal suspend fun dispatchCodexGoal(id: String, argument: String, objective: Boolean, budget: Long?) =
        codexBackend.dispatchGoal(id, argument, objective, budget)
    internal suspend fun codexNativeBackgroundTerminals(threadId: String) =
        codexBackend.nativeBackgroundTerminals(threadId)
    internal suspend fun terminateCodexNativeBackgroundTerminal(
        threadId: String,
        terminal: ai.antigem.data.agent.codex.CodexSessionFacade.NativeBackgroundTerminal,
    ) = codexBackend.terminateNativeBackgroundTerminal(threadId, terminal)
    internal suspend fun cleanCodexNativeBackgroundTerminals(threadId: String) =
        codexBackend.cleanNativeBackgroundTerminals(threadId)
    internal val codexNativeChildrenRevision get() = codexBackend.nativeChildrenRevision
    internal suspend fun codexNativeChildren(parentId: String) = codexBackend.nativeChildren(parentId)
    internal suspend fun codexNativeChildHistory(parentId: String, childId: String) =
        codexBackend.nativeChildHistory(parentId, childId)

    internal val claudePendingPermissions get() = claudeBackend.pendingPermissions
    internal val claudeStartupStatus get() = claudeBackend.startupStatus
    internal val claudeModelsError get() = claudeBackend.modelsError
    internal val claudeAccountStatus get() = claudeAccount.status
    internal val claudeAccountState get() = claudeAccount.state
    internal val claudeSessionAccount get() = claudeAccount.sessionAccount
    internal val claudeStatusError get() = claudeAccount.statusError
    internal fun claudeNativeRuntimeId(id: String) = claudeBackend.nativeRuntimeId(id)
    internal fun claudeRequiresNativeAccount(id: String) = claudeBackend.requiresNativeAccount(id)

    internal val dshRuntimeStatus get() = dshBackend.runtimeStatus
    internal val dshChatAccountState get() = dshBackend.chatAccountState
    internal val dshChatConnected get() = dshBackend.chatConnected
    internal val dshConversationError get() = dshBackend.conversationError
    internal val dshPendingInteractions get() = dshBackend.pendingInteractions
    internal val dshGoalState get() = dshBackend.goalState
    internal suspend fun editDshGoal(objective: String) = dshBackend.editGoal(objective)
    internal suspend fun pauseDshGoal() = dshBackend.pauseGoal()
    internal suspend fun resumeDshGoal() = dshBackend.resumeGoal()
    internal suspend fun clearDshGoal() = dshBackend.clearGoal()

    internal fun retryAgentConnections(kind: AgentKind) = when (kind) {
        AgentKind.OPENCODE -> openCodeBackend.retryConnections()
        AgentKind.CODEX -> codexBackend.retryConnections()
        AgentKind.DSH -> dshBackend.retryConnections()
        AgentKind.CLAUDE -> claudeBackend.retryConnections()
        AgentKind.AGY -> Unit
    }
    internal fun refreshAgentModelsForChat(kind: AgentKind, dshRuntimeReady: Boolean = false) {
        when (kind) {
            AgentKind.CODEX -> codexBackend.refreshModels()
            AgentKind.OPENCODE -> openCodeBackend.refreshChatModels()
            AgentKind.DSH -> if (dshRuntimeReady && (!dshBackend.chatConnected.value || dshBackend.availableModels.value.isEmpty())) {
                dshBackend.refreshModels()
            }
            else -> Unit
        }
    }

    internal data class ExternalSheetDeps(
        val claudeBackend: ai.antigem.data.agent.claude.ClaudeSessionFacade,
        val claudeAccount: ai.antigem.data.agent.claude.ClaudeAccountManager,
        val codexBackend: ai.antigem.data.agent.codex.CodexSessionFacade,
        val openCodeBackend: ai.antigem.data.agent.opencode.OpenCodeSessionFacade,
        val dshBackend: ai.antigem.data.agent.dsh.DshChatBackend,
    )
    internal fun externalSheetDeps(): ExternalSheetDeps = ExternalSheetDeps(
        claudeBackend = claudeBackend,
        claudeAccount = claudeAccount,
        codexBackend = codexBackend,
        openCodeBackend = openCodeBackend,
        dshBackend = dshBackend,
    )

    internal data class SettingsOverlayDeps(
        val claude: ai.antigem.ui.claude.ClaudeSettingsDeps,
        val openCode: ai.antigem.data.agent.opencode.OpenCodeSessionFacade,
        val codex: ai.antigem.data.agent.codex.CodexSessionFacade,
        val dsh: ai.antigem.data.agent.dsh.DshChatBackend,
        val paseo: ai.antigem.data.agent.paseo.PaseoV2Controller,
        val mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    )
    internal fun settingsOverlayDeps(): SettingsOverlayDeps = SettingsOverlayDeps(
        claude = ai.antigem.ui.claude.ClaudeSettingsDeps(claudeAccount, claudeConfig, claudeBackend, claudePrefs),
        openCode = openCodeBackend,
        codex = codexBackend,
        dsh = dshBackend,
        paseo = paseoBackend,
        mcpManager = mcpManager,
    )
    init { observeQuotaTurnConsumption() }

    // ==================== PROJECT CHECKPOINTS ====================
    internal fun workspaceRuntimeId(conversation: Conversation): String? = workspaceRuntimeIdImpl(conversation)
    internal data class CheckpointLookup(val workspaceUri: String?, val keys: Set<String>, val changes: Int, val storage: String)

    internal data class CheckpointTargets(
        val workspaceUri: String?,
        val keysByMessageId: Map<String, String>,
        val changes: Int,
        val storage: String
    )

    // Both the visible checkpoint indicators and history lookup consume the same
    // conversation-scoped user-message keys and storage selection.
    internal val checkpointTargets = buildCheckpointTargetsFlow()
    val messageCheckpoints: StateFlow<Map<String, ai.antigem.data.checkpoint.CheckpointSummary>> = buildMessageCheckpointsFlow()
    /** Other chats (any agent) still running in the project at [path]. */
    fun runningChatsInProject(path: String): Int = runningChatsInProjectImpl(path)
    init { initCheckpointObservers() }
    internal val _userEmail = store.userEmail

    internal val _attachments = store.attachments
    val attachments: StateFlow<List<ai.antigem.domain.model.ChatAttachment>> = _attachments.asStateFlow()

    internal var attachmentFocusVersion = 0L
    internal var screenshotPickerRequest: ScreenshotPickerRequest? = null
    internal var attachmentPreparations = 0
    internal val _isUploadingAttachment = MutableStateFlow(false)
    /** True while picked images are being prepared (shrunk); sending waits for it. */
    val isUploadingAttachment: StateFlow<Boolean> = _isUploadingAttachment.asStateFlow()

    /** Files being copied to the bridge machine: attachment id → 0..1, shown on their chips. Sending waits for them. */
    internal val _attachmentProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val attachmentProgress: StateFlow<Map<String, Float>> = _attachmentProgress.asStateFlow()
    internal val uploadJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    /** The copy folder made for each attachment picked here (deleted if the chip is removed before sending). */
    internal val uploadFolders = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    fun addAttachmentsFromUris(uris: List<android.net.Uri>, context: android.content.Context) = addAttachmentsFromUrisImpl(uris, context)
    fun addExplorerFiles(entries: List<ai.antigem.data.files.ExplorerEntry>) = addExplorerFilesImpl(entries)
    fun removeAttachment(attachmentId: String) = removeAttachmentImpl(attachmentId)
    internal val _terminatedToolDialog = store.terminatedToolDialog
    val terminatedToolDialog: StateFlow<Pair<ai.antigem.domain.model.ToolCall, String>?> = _terminatedToolDialog.asStateFlow()

    fun dismissTerminatedToolDialog() {
        _terminatedToolDialog.value = null
    }

    val chatFontScale = authPreferences.chatFontScale
    val agyHubUrl = authPreferences.agyHubUrl

    // The Activity and chat both show the same runtime readiness; probe it once per update.
    val isLocalToolsInstalled = RuntimeEnvironments.observeInstalled(getApplication())
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    val groupChatsByWorkspace: StateFlow<Boolean> = authPreferences.groupChatsByWorkspace
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun forwardLoginCallback(url: String, onResult: (Result<String>) -> Unit) = forwardLoginCallbackImpl(url, onResult)
    internal val _isNetworkConnectedState = MutableStateFlow(isNetworkConnected())
    val isNetworkConnectedState: StateFlow<Boolean> = _isNetworkConnectedState.asStateFlow()

    internal val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isAppInBackground && !_isNetworkConnectedState.value) {
                networkInterruptedWhileBackgrounded = true
            }
            _isNetworkConnectedState.value = true
        }
        override fun onLost(network: Network) {
            if (isAppInBackground) {
                networkInterruptedWhileBackgrounded = true
            }
            _isNetworkConnectedState.value = isNetworkConnected()
        }
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (isAppInBackground && !hasInternet) {
                networkInterruptedWhileBackgrounded = true
            }
            _isNetworkConnectedState.value = hasInternet
        }
    }

    fun isNetworkConnected(): Boolean = isNetworkConnectedImpl()
    val conversationError: StateFlow<String?> = routed(
        AgentChatBackend::conversationError,
        combine(rustPaseoBackend.conversationError, paseoBackend.error) { rust, legacy -> rust ?: legacy },
        acpFallback = null,
        acpRust = { id, rust ->
            combine(rust.conversationError, activeAcp) { rustErr, legacy ->
                rustErr ?: legacy?.takeIf { it.transcript.conversation.id == id }?.error
            }
        },
        started = SharingStarted.WhileSubscribed(5_000),
    )

    // Lightweight in-memory per-conversation drafts (not persisted to disk).
    internal val draftStore = ChatDraftStore()
    internal val _conversationAttachments = java.util.concurrent.ConcurrentHashMap<String, List<ChatAttachment>>()

    init { initRuntimeAndAgentLifecycle() }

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

    fun addAttachment(attachment: ChatAttachment) {
        _attachments.value = _attachments.value + attachment
    }

    internal var sharedConversationLoadJob: Job? = null
    fun loadSharedConversationFromUri(context: Context, uri: Uri) = loadSharedConversationFromUriImpl(context, uri)
    internal fun cancelSharedConversationLoading(load: SharedChatImport.Loading) {
        if (sharedChatImports.clear(load)) sharedConversationLoadJob?.cancel()
    }
    fun dismissIncomingMarkdownPreview() = dismissIncomingMarkdownPreviewImpl()
    fun loadMarkdownFromUri(context: Context, uri: Uri) = loadMarkdownFromUriImpl(context, uri)
    fun openFileInIdeDirectly(context: Context, uri: Uri) = openFileInIdeDirectlyImpl(context, uri)
    override fun onCleared() {
        super.onCleared()
        ai.antigem.data.local.RuntimeBindingInventory.setActiveAgentWork("viewmodel", false)
        ai.antigem.data.local.RuntimeBindingInventory.setPendingApprovalsActive(false)
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        agyBackend.dispose()
        paseoBackend.close()
        dshBackend.close()
    }

    internal companion object {
        /** An image picked in Files on a remote bridge is downloaded to be shrunk only up to this size (else: path only). */
        const val MAX_IMAGE_DOWNLOAD_BYTES = 50L * 1024 * 1024
    }
}
