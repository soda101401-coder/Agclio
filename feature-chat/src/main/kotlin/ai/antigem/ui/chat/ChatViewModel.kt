package ai.antigem.ui.chat
import ai.antigem.data.session.selectDraftAgyCloudProject
import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.captureBackgroundTurn as captureCodexTurn
import ai.antigem.data.agent.codex.ensureThreadReadyForVoice
import ai.antigem.data.agent.codex.readBackgroundTurn
import ai.antigem.data.agent.codex.readSessionMcpStatus

import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.agyHasBackgroundActivity
import ai.antigem.data.session.toContextWindowState
import ai.antigem.data.session.toProviderId
import ai.antigem.data.session.toAgentRunSnapshot
import ai.antigem.data.session.toSessionUsageSummary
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
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.ReportedTokenUsage
import ai.antigem.domain.model.SessionUsageSummary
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
    val rustSessionHub = ai.antigem.data.agent.RustSessionHub(application, store, viewModelScope)
    private fun chatStorageProfile(): String = rustSessionHub.chatStorageProfile()
    internal val agentUiHooks = object : ai.antigem.data.agent.AgentUiHooks {
        override fun onChatFocusChanged(conversationId: String) {
            ai.antigem.ui.components.ToolCallExpansionCache.setChat(conversationId)
            ai.antigem.ui.components.CodeBlockExpansionCache.setChat(conversationId)
        }

        override fun onErrorMessage(message: String) {
            ai.antigem.ui.components.AppToastHelper.showToast(message, ai.antigem.ui.components.ChatToastType.ERROR)
        }
    }
    val paseoBackend = rustSessionHub.paseoBackend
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
    val securityManager = ai.antigem.data.agent.agy.AgySecuritySettingsManager(application, viewModelScope, store)

    // ==================== AGENT ROUTING (Antigravity / Claude Code) ====================

    val claudePrefs = ai.antigem.data.agent.claude.ClaudePreferences(application)
    internal val claudeClient = ai.antigem.data.agent.claude.ClaudeBridgeClient(context = application)
    val claudeBackend = ai.antigem.data.agent.claude.ClaudeSessionFacade(application, viewModelScope, claudePrefs, rustSessionHub.backend(ai.antigem.data.session.ProviderId.CLAUDE), claudeClient)
    /** Claude account: sign-in state, plan usage, login / logout. */
    val claudeAccount = ai.antigem.data.agent.claude.ClaudeAccountManager(viewModelScope, claudeClient)
    /** Claude configuration: settings.json, permission rules, MCP, plugins, memory, CLI install. */
    val claudeConfig = ai.antigem.data.agent.claude.ClaudeConfigManager(viewModelScope, claudeClient)

    /** OpenCode: one `opencode serve` on the bridge for all its chats (any provider, OpenAI-compatible ones included). */
    internal val openCodePrefs = rustSessionHub.openCodePrefs
    val openCodeBackend = rustSessionHub.openCodeBackend
    internal val codexPrefs = rustSessionHub.codexPrefs
    val codexBackend = rustSessionHub.codexBackend
    val dshBackend = rustSessionHub.dshBackend
    internal val acpPrefs = ai.antigem.data.agent.acp.AcpPreferences.get(application)
    val acpProviders = combine(acpPrefs.providers, runtimeSelection) { providers, runtime ->
        providers.filter { it.detectedRuntimeId == null || it.detectedRuntimeId == runtime.id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000),
        acpPrefs.providers.value.filter { it.detectedRuntimeId == null })
    val acpBackend = ai.antigem.data.agent.acp.AcpSessionFacade.get(application).also { it.bindRustBackend { rustSessionHub.backend(ai.antigem.data.session.ProviderId.ACP) } }
    val teamRuntime: ai.antigem.data.agent.team.NativeTeamRuntime = ai.antigem.data.agent.team.NativeTeamRuntime.get(application)
    internal val backendRegistry = AgentBackendRegistry(rustSessionHub)

    internal val messageActionsRouter: ai.antigem.data.agent.AgentMessageActionsRouter by lazy {
        ai.antigem.data.agent.AgentMessageActionsRouter(
            nativeBackends = mapOf(
                AgentKind.AGY to agyBackend,
                AgentKind.DSH to dshBackend,
                AgentKind.CODEX to codexBackend,
                AgentKind.CLAUDE to claudeBackend,
                AgentKind.OPENCODE to openCodeBackend,
            ),
            paseoBackend = object : ai.antigem.data.agent.AgentMessageActionsBackend {
                override fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) {
                    if (rustPaseoBackend.queuedMessages.value.any { it.id == queuedMessageId && it.canSendNow }) {
                        rustPaseoBackend.dispatchNativeAction(
                            conversation.id,
                            "promoteQueueItem",
                            kotlinx.serialization.json.buildJsonObject {
                                put("messageId", kotlinx.serialization.json.JsonPrimitive(queuedMessageId))
                            },
                        )
                    }
                }

                override fun deleteQueued(conversation: Conversation, queuedMessageId: String) {
                    if (rustPaseoBackend.queuedMessages.value.any { it.id == queuedMessageId && it.canDelete }) {
                        rustPaseoBackend.dispatchNativeAction(
                            conversation.id,
                            "withdrawQueueItem",
                            kotlinx.serialization.json.buildJsonObject {
                                put("messageId", kotlinx.serialization.json.JsonPrimitive(queuedMessageId))
                            },
                        )
                    }
                }
            },
        )
    }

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
            conversation?.id?.takeIf { owner == AgentBackendRegistry.Owner.ACP || owner == AgentBackendRegistry.Owner.PASEO }
        )
    }

    internal val displayRoute = store.currentConversation.map(::routeForDisplay)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), routeForDisplay(store.currentConversation.value))

    internal val isAcpActive get() = backendRegistry.ownerOf(store.currentConversation.value) == AgentBackendRegistry.Owner.ACP

    fun refreshChatControlQuota() {
        store.currentConversation.value?.let { backendRegistry.controlBackend(it)?.refreshQuotas(it.id) }
    }

    val activeControls: StateFlow<AgentChatControls?> = combine(
        displayRoute,
        backendRegistry.rustBackend(ai.antigem.data.session.ProviderId.ACP)?.acpControls ?: flowOf(null),
        backendRegistry.rustBackend(ai.antigem.data.session.ProviderId.PASEO)?.acpControls ?: flowOf(null),
    ) { (owner, _, id), acp, paseo ->
        when (owner) {
            AgentBackendRegistry.Owner.ACP -> acp
            AgentBackendRegistry.Owner.PASEO -> paseo?.takeIf { controls ->
                controls.options.any { option -> option.choices.isNotEmpty() } ||
                    controls.commands.isNotEmpty() ||
                    controls.canSteer ||
                    controls.canQueue ||
                    controls.queuedCount > 0 ||
                    controls.approval != null
            }
            else -> null
        }?.takeIf { it.conversationId == id }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Unified composer controls across all 7 Rust providers (`ProviderControlCatalog` + live session snapshot).
     * Zero per-provider UI branches: emits whichever Rust backend owns the focused conversation.
     */
    private val composerRouteEvents = combine(
        store.currentConversation,
        ai.antigem.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
        endpointChanges,
        authPreferences.observeRemoteRequestHeaders(),
        combine(ai.antigem.data.local.LocalServerManager.rustHostStatus, dshBackend.remoteBaseUrl) { _, _ -> Unit },
    ) { conversation, _, _, _, _ -> conversation }
    private val composerControlRoute = composerRouteEvents.map { it?.let { conv ->
        ComposerControlRoute(conv.toProviderId(), conv.id)
    } }
    val unifiedComposerControls: StateFlow<AgentChatControls?> = combine(
        composerControlRoute,
        combine(ProviderId.entries.map { provider -> backendRegistry.rustBackend(provider)?.acpControls ?: flowOf(null) }) { values ->
            ProviderId.entries.zip(values.toList()).toMap()
        },
    ) { route, catalogs ->
        val selected = selectUnifiedComposerControls(route, catalogs)
        if (selected == null || route == null) null
        else backendRegistry.rustBackend(route.provider)?.controls(route.conversationId)
    }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)


    /** Scoped Rust requests only; native cards are formatters over these exact objects. */
    internal val unifiedPendingRequests: StateFlow<ComposerPendingRequests?> = combine(
        composerRouteEvents,
        combine(ProviderId.entries.map { provider -> backendRegistry.rustBackend(provider)?.pendingRequests ?: flowOf(emptyList()) }) { values ->
            ProviderId.entries.zip(values.toList()).toMap()
        },
    ) { conversation, pending ->
        val key = chatSessionKeyFor(conversation) ?: return@combine null
        val backend = backendRegistry.rustBackend(key.provider) ?: return@combine null
        val items = pending[key.provider].orEmpty().filter { backend.ownsPendingApproval(key.conversationId, it) }
        if (items.isEmpty()) null else ComposerPendingRequests(key, items)
    }.distinctUntilChanged { previous, next ->
        if (previous == null) next == null else previous.samePublication(next)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    internal fun ownsComposerRequest(conversationId: String?, approval: ai.antigem.data.session.ApprovalItem): Boolean {
        val current = store.currentConversation.value?.takeIf { it.id == conversationId && !it.readOnly } ?: return false
        return backendRegistry.rustBackend(current.toProviderId())?.ownsPendingApproval(current.id, approval) == true
    }

    internal fun answerAgyComposerApproval(
        conversationId: String,
        approval: ai.antigem.data.session.ApprovalItem,
        allow: Boolean,
        approvalScope: String? = null,
        reason: String? = null,
    ): Boolean {
        if (!ownsComposerRequest(conversationId, approval) ||
            store.currentConversation.value?.toProviderId() != ProviderId.AGY) return false
        return agyBackend.answerComposerApproval(conversationId, approval, allow, approvalScope, reason)
    }

    internal fun respondUnifiedChatRequest(
        conversationId: String,
        approval: ai.antigem.data.session.ApprovalItem,
        result: kotlinx.serialization.json.JsonElement? = null,
        error: kotlinx.serialization.json.JsonElement? = null,
        onAccepted: () -> Unit = {},
        onFailure: (String) -> Unit = { agentUiHooks.onErrorMessage(it) },
    ): Boolean {
        val current = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return false
        val backend = backendRegistry.rustBackendFor(current) ?: return false
        return backend.respondUnifiedRequest(
            conversationId = conversationId,
            approval = approval,
            result = result,
            error = error,
            onAccepted = onAccepted,
            onFailure = onFailure,
        )
    }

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
                } else flowOf(acpFallback)
                owner == AgentBackendRegistry.Owner.PASEO -> paseo ?: flowOf(paseoFallback)
                else -> native(backendRegistry.backendOf(agent))
            }
        }.distinctUntilChanged().stateIn(viewModelScope, started, (native(agyBackend.rustBackend) as? StateFlow<T>)?.value ?: acpFallback)
    }

    fun canOpenRunOwner(owner: ai.antigem.data.session.SessionRunOwner): Boolean {
        val directory = activeRunStates.value
        val backend = backendRegistry.rustBackend(owner.key.provider) ?: return false
        if (!directory.isCurrent(owner) || backend.currentRunHost() != owner.host ||
            rustSessionHub.chatStorageProfile() != owner.key.profile) return false
        val target = conversationFor(owner.key.conversationId) ?: return false
        return directory.owner(target) == owner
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
        rustPaseoBackend.isStreaming,
        acpFallback = false,
        acpRust = { _, rust -> rust.isStreaming },
    )
    internal fun chatSessionKeyFor(conversation: Conversation?): SessionKey? =
        conversation?.let { SessionKey(chatStorageProfile(), it.toProviderId(), it.id) }

    internal val focusedRustSnapshots = observeFocusedRustSnapshots()
    fun designTarget(): ai.antigem.data.webpreview.DesignTarget? {
        val key = chatSessionKeyFor(store.currentConversation.value) ?: return null
        val snapshot = focusedRustSnapshots.replayCache.lastOrNull()?.takeIf { it.key == key && !it.canonicalMeta.archived } ?: return null
        val runtime = snapshot.canonicalMeta.runtimeId?.takeIf { it.isNotBlank() } ?: return null
        val cwd = snapshot.canonicalMeta.cwd?.takeIf { it.isNotBlank() } ?: return null
        return ai.antigem.data.webpreview.DesignTarget(key,runtime,cwd,snapshot.bridgeEpoch)
    }
    fun designTargetStillSelected(target: ai.antigem.data.webpreview.DesignTarget): Boolean =
        chatSessionKeyFor(store.currentConversation.value)==target.key &&
            (focusedRustSnapshots.replayCache.lastOrNull()?.takeIf{it.key==target.key}?.let{designTarget()==target} ?: true)
    internal val focusedChatChrome = focusedRustSnapshots
        .scan(ChatSessionChrome()) { previous, snapshot -> previous.nextProjection(snapshot) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), ChatSessionChrome())

    internal val rustPaseoBackend get() = rustSessionHub.backend(ProviderId.PASEO)

    val activeReportedUsage = focusedRustSnapshots.map { snapshot ->
        snapshot?.usage?.let { usage ->
            val input = usage.inputTokens.takeIf { it > 0L }
            val output = usage.outputTokens.takeIf { it > 0L }
            val cached = usage.cachedInputTokens.takeIf { it > 0L }
            if (input == null && output == null && cached == null) null
            else ReportedTokenUsage(input, output, cached)
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), null)

    val activeContextState = combine(
        focusedRustSnapshots,
        store.currentConversation,
    ) { snapshot, conversation ->
        snapshot?.takeIf { it.key == chatSessionKeyFor(conversation) }?.toContextWindowState()
            ?: ContextWindowState.EMPTY
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), ContextWindowState.EMPTY)

    internal val turnQuotaDeltas = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val sessionQuotaDeltas = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val sessionBaselineQuotas = java.util.concurrent.ConcurrentHashMap<String, List<QuotaWindowUi>>()

    val activeSessionUsage: StateFlow<SessionUsageSummary> = combine(
        focusedRustSnapshots,
        store.currentConversation,
        sessionQuotaDeltas,
    ) { snapshot, conversation, deltas ->
        val summary = snapshot?.takeIf { it.key == chatSessionKeyFor(conversation) }?.let {
            val fallbackModel = backendRegistry.rustBackend(it.key.provider)?.selectedModelId?.value.orEmpty()
                .ifBlank { conversation?.modelId.orEmpty() }
            it.toSessionUsageSummary(fallbackModel)
        } ?: SessionUsageSummary.EMPTY
        val delta = conversation?.id?.let(deltas::get)
        if (delta.isNullOrBlank() || summary.quotaDeltaLabel == delta) summary
        else summary.copy(quotaDeltaLabel = delta)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), SessionUsageSummary.EMPTY)

    override val activeRunStates: StateFlow<ai.antigem.data.session.SessionRunDirectory> = buildActiveRunStatesFlow()
    val activeRunState = combine(
        store.currentConversation, activeRunStates
    ) { conversation, snapshots ->
        conversation?.let { snapshots[it] } ?: ai.antigem.domain.model.AgentRunSnapshot.IDLE
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ai.antigem.domain.model.AgentRunSnapshot.IDLE)

    val busyDeliveryMode: StateFlow<String>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.busyDeliveryMode

    val paseoTurnBehavior: StateFlow<String>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.paseoTurnBehavior

    val chatDisplayPolicy: StateFlow<ai.antigem.domain.model.ChatDisplayPolicy>
        get() = ai.antigem.data.preferences.ChatDisplayPrefs.policy

    init {
        ai.antigem.data.preferences.ChatDisplayPrefs.init(application)
        viewModelScope.launch {
            suspend fun refreshStartupMetadata() {
                val profile = rustSessionHub.chatStorageProfile()
                val enabled = enabledAgents.value
                ai.antigem.data.session.RustBridgeControlStore.warmControlSnapshots(
                    context = application,
                    profile = profile,
                    providers = enabled,
                )
            }
            if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                refreshStartupMetadata()
            }
            ai.antigem.data.local.LocalServerManager.rustHostStatus
                .filter { it is ai.antigem.data.local.LocalServerStatus.Running }
                .collect {
                    if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                        refreshStartupMetadata()
                    }
                }
        }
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
    private val facadeModelCatalogs: Map<AgentKind, StateFlow<List<AiModel>>> by lazy {
        mapOf(
            AgentKind.AGY to agyBackend.availableModels,
            AgentKind.CODEX to codexBackend.availableModels,
            AgentKind.CLAUDE to claudeBackend.availableModels,
            AgentKind.OPENCODE to openCodeBackend.chatAvailableModels,
            AgentKind.DSH to dshBackend.availableModels,
        )
    }

    private fun chatModels(backend: AgentChatBackend): Flow<List<AiModel>> {
        val facadeFlow = facadeModelCatalogs[backend.kind] ?: return backend.availableModels
        return combine(backend.availableModels, facadeFlow) { rust, facade ->
            rust.ifEmpty { facade }
        }
    }

    val availableModels = routed(::chatModels, acpFallback = emptyList(), acpControls = { it.models })
    val enabledModels = routed({ if (it.kind == AgentKind.AGY) agyBackend.enabledModels else chatModels(it) },
        acpFallback = emptyList(), acpControls = { it.models }, started = SharingStarted.WhileSubscribed(5_000))
    val isRefreshingModels = routed({ when (it.kind) {
        AgentKind.OPENCODE -> openCodeBackend.chatIsRefreshingModels
        AgentKind.DSH -> dshBackend.isRefreshingModels
        else -> it.isRefreshingModels
    } },
        acpFallback = false, paseoFallback = false, acpRust = { _, rust -> rust.isRefreshingModels }, started = SharingStarted.WhileSubscribed(5_000))
    val selectedModelId = routed(AgentChatBackend::selectedModelId, acpFallback = "", acpControls = { it.modelId })
    override val currentModelDisplayName: StateFlow<String> = buildCurrentModelDisplayNameFlow()
    val preferredModelName = agyBackend.preferredModelName
    internal val focusedClaudeAccount = combine(
        store.currentConversation.map { focusedClaudeId(it) }.distinctUntilChanged(),
        backendRegistry.rustBackend(ProviderId.CLAUDE)?.conversations ?: claudeBackend.conversations,
        endpointChanges,
        claudeBackend.rustBackend.nativeExt,
    ) { id, _, _, _ ->
        id?.let { claudeAccountTarget(it) }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    internal val claudeChatUsage = combine(
        focusedClaudeAccount, claudeAccount.usage, claudeAccount.sessionAccount, claudeAccount.quotaScope, claudeBackend.rustBackend.nativeExt,
    ) { target, defaults, native, _, _ ->
        val (id, scoped, runtime) = target ?: return@combine null
        if (!scoped) claudeAccount.observedDefaultUsage(defaults)
        else claudeAccount.observedSessionAccount(native, id, runtime, claudeBackend.quotaSessionOwner(id))?.usage
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refreshClaudeChatAccount(force: Boolean = false) = refreshClaudeChatAccountImpl(force)
    internal val claudeQuotas: Flow<List<ModelQuota>> = buildClaudeQuotasFlow()
    internal val codexQuotas: Flow<List<ModelQuota>> = buildCodexQuotasFlow()
    private val facadeQuotaFallbacks: Map<AgentKind, Flow<List<ModelQuota>>> by lazy {
        mapOf(
            AgentKind.AGY to agyBackend.quotas,
            AgentKind.CODEX to codexQuotas,
        )
    }

    val quotas = routed(
        native = { backend ->
            if (backend.kind == AgentKind.CLAUDE) return@routed claudeQuotas
            val v2 = buildUnifiedRustQuotasFlow(backend.kind.toProviderId(), backend.selectedModelId)
            val detailedFallback = facadeQuotaFallbacks[backend.kind] ?: return@routed v2
            combine(v2, detailedFallback) { rust, detailed -> rust.ifEmpty { detailed } }
        },
        paseo = buildUnifiedRustQuotasFlow(ProviderId.PASEO, rustPaseoBackend.selectedModelId),
        acpFallback = emptyList(),
        acpRust = { _, rust -> buildUnifiedRustQuotasFlow(ProviderId.ACP, rust.selectedModelId) },
        started = SharingStarted.WhileSubscribed(5_000),
    )
    val quotaSummary = agyBackend.quotaSummary

    internal fun observeChatControlQuota(conversationId: String?, primaryAgent: AgentKind?): Flow<ai.antigem.data.agent.AgentQuotaStatus?> =
        observeChatControlQuotaImpl(conversationId, primaryAgent)
    internal suspend fun prepareVisibleNativeAgent(
        agent: AgentKind,
        expectedSession: SessionKey?,
        expectedRuntimeId: String,
        checkOnly: Boolean = false,
    ): Boolean {
        val app = getApplication<Application>()
        val profile = rustSessionHub.chatStorageProfile()
        val bridgeScope = RustPublicServices.sharedBridgeScope()
        fun ownsSelectedRoute(): Boolean {
            if (AuthPreferences.isRemoteEndpoint() || !hasChosenAgents.value || agent !in enabledAgents.value ||
                bridgeScope != RustPublicServices.sharedBridgeScope() || profile != rustSessionHub.chatStorageProfile()) return false
            val chat = store.currentConversation.value
            if (chat == null && acpPrefs.provider(agent) != null) return false
            if (chatSessionKeyFor(chat) != expectedSession || chat?.readOnly == true || chat?.isCloud == true ||
                chat?.paseo == true || chat?.acpProvider != null || (chat?.agent ?: newChatAgent.value) != agent ||
                (agent == AgentKind.DSH && dshRemoteBaseUrl.value.isNotBlank())) return false
            val selected = RuntimeEnvironments.current(app)
            val owner = chat?.let(::workspaceRuntimeId) ?: selected.id.takeIf { chat == null }
            return selected.id == expectedRuntimeId &&
                owner == expectedRuntimeId && (expectedSession == null || expectedSession.profile == profile)
        }
        if (!ownsSelectedRoute()) return false
        if (checkOnly) return true
        // Only reconnectChatByUser reaches this branch. It already obtained
        // the actual host receipt; passive controls and chat visibility never
        // launch or restart a provider.
        if (ai.antigem.data.local.LocalServerManager.rustHostStatus.value !is ai.antigem.data.local.LocalServerStatus.Running) return false
        ai.antigem.data.local.LocalProviderWakeCoordinator.ensureReady(
            context = app,
            provider = ai.antigem.data.local.ProviderFocusLeaseStore.providerWireId(agent),
            profile = profile,
            runtimeId = expectedRuntimeId,
            cwd = store.currentConversation.value?.let {
                it.workingDirectory ?: it.workspaceUri?.removePrefix("file://")
            }?.takeIf(String::isNotBlank),
            allowBypassBreaker = true,
        )
        return ownsSelectedRoute()
    }

    internal suspend fun prepareVisibleAcpDraft(expectedId: String, expectedRuntimeId: String) {
        val app = getApplication<Application>()
        if (AuthPreferences.isRemoteEndpoint()) return
        val selection = RuntimeEnvironments.current(app)
        val chat = store.currentConversation.value ?: return
        if (chat.id != expectedId || chat.acpProvider == null || chat.readOnly || chat.isCloud ||
            selection.id != expectedRuntimeId) return
        val backend = backendRegistry.rustBackend(ProviderId.ACP) ?: return
        val owner = backend.draftControlOwner(expectedId) ?: return
        if (owner.runtimeId == expectedRuntimeId) backend.previewDraftControls(owner)
    }

    internal fun reconnectChatByUser() {
        val app = getApplication<Application>()
        val active = store.currentConversation.value
        val key = chatSessionKeyFor(active)
        val scope = RustPublicServices.sharedBridgeScope()
        val runtimeId = RuntimeEnvironments.current(app).id
        viewModelScope.launch {
            try {
                if (!AuthPreferences.isRemoteEndpoint() && active?.isCloud != true) {
                    ai.antigem.data.local.LocalServerManager.prepareLocalChatHost(app)
                }
                if (scope != RustPublicServices.sharedBridgeScope() || key != chatSessionKeyFor(store.currentConversation.value)) return@launch
                if (active?.paseo == true) {
                    paseoBackend.reconnect()
                    return@launch
                }
                prepareVisibleNativeAgent(active?.agent ?: newChatAgent.value, key, runtimeId)
                if (scope == RustPublicServices.sharedBridgeScope() && key == chatSessionKeyFor(store.currentConversation.value)) {
                    retryConnectionsImpl()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (scope == RustPublicServices.sharedBridgeScope() && key == chatSessionKeyFor(store.currentConversation.value)) {
                    agentUiHooks.onErrorMessage(failure.message ?: app.getString(R.string.main_ui_the_local_server_is_not_running))
                }
            }
        }
    }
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
        acpRust = { _, rust -> rust.isLoadingConversation },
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
    /**
     * Keeps the screen on while an agent is running.
     */
    private fun Flow<List<Conversation>>.hasRunningChat(): Flow<Boolean> =
        map { conversations -> conversations.any { it.isRunning } }.distinctUntilChanged()

    private val anyRustPendingApproval: Flow<Boolean> = combine(
        ProviderId.entries.map { provider ->
            backendRegistry.rustBackend(provider)?.pendingApprovals?.map { it.isNotEmpty() }?.distinctUntilChanged() ?: flowOf(false)
        }
    ) { values -> values.any { it } }.distinctUntilChanged()

    private val anyRustBackendActive: Flow<Boolean> = combine(
        ProviderId.entries.flatMap { provider ->
            val rust = backendRegistry.rustBackend(provider)
            if (rust == null) emptyList() else listOf(rust.isStreaming, rust.conversations.hasRunningChat())
        }
    ) { values -> values.any { it } }.distinctUntilChanged()

    val hasAnyPendingApproval: StateFlow<Boolean> = combine(
        anyRustPendingApproval,
        openCodeBackend.childInteractions.map { list -> list.any { it.needsApproval || it.needsInput } }.distinctUntilChanged(),
    ) { rustPending, openCodeChildPending ->
        rustPending || openCodeChildPending
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = anyRustBackendActive
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val isCurrentChatActivelyRunning = combine(focusedRustSnapshots, store.currentConversation) { snapshot, conversation ->
        snapshot?.takeIf { it.key == chatSessionKeyFor(conversation) }?.toAgentRunSnapshot()?.isActive == true
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, false)
    override val isCurrentChatStreaming: StateFlow<Boolean> get() = isCurrentChatActivelyRunning
    val isCurrentChatBackgroundActive = combine(focusedRustSnapshots, store.currentConversation) { snapshot, conversation ->
        snapshot?.takeIf { it.key == chatSessionKeyFor(conversation) }?.agyHasBackgroundActivity() == true
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, false)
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
        val pendingIsDraft: Boolean = false,
        val pendingDraftWorkspace: String = "",
        val pendingAuthFence: String = "",
        val workingDirectory: String? = null,
    ) {
        fun snapshot() = SendOriginSnapshot(conversationId, agent?.name, paseo, hostKey,
            workspaceUri, acpProvider, cloud, terminalBoundary, attachmentIds, cloudProjectId, draftSessionId)

        fun matchesSendOwner(other: SendOrigin) =
            snapshot().copy(attachmentIds = emptySet()).matchesDestination(other.snapshot().copy(attachmentIds = emptySet())) &&
                pendingAuthFence == other.pendingAuthFence && pendingDraftWorkspace == other.pendingDraftWorkspace &&
                workingDirectory == other.workingDirectory
    }

    internal val recallSendGate = Mutex()
    internal val pendingAcpUploads = mutableSetOf<String>()
    enum class ChatContextMode { STANDARD, DOT_IM }

    fun sendMessage(
        content: String,
        paseoTurnBehavior: String? = null,
        deliveryMode: String? = null,
        onUndelivered: ((String, String) -> Unit)? = null,
        onOutcome: ((SendMessageResult) -> Unit)? = null,
        contextMode: ChatContextMode = ChatContextMode.STANDARD,
        dotSystemContext: String? = null,
        dotDisableTools: Boolean = true,
        originalEditorText: String? = null,
        onSubmissionStored: (() -> Unit)? = null,
        requestOfflineQueue: Boolean = false,
    ): SendMessageResult {
        val origin = currentSendOrigin()
        if (!hasChosenAgents.value && !origin.paseo && origin.acpProvider == null) {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.agent_management_choose_first))
            return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
        }
        if (content.isBlank() && origin.attachmentIds.isEmpty()) {
            return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
        }
        if (!reserveAttachments(origin.attachmentIds)) {
            agentUiHooks.onErrorMessage("附件正在发送中，请稍候再试。")
            return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
        }
        ai.antigem.data.local.LocalAgentLifecycleSignal.commitModelSelection()
        val rawInput = originalEditorText ?: content.takeIf { origin.attachmentIds.isNotEmpty() }
        val pendingId = if (rawInput != null && (rawInput.isNotBlank() || origin.attachmentIds.isNotEmpty()) &&
            !(origin.attachmentIds.isEmpty() && origin.agent == AgentKind.CODEX && content.trim().equals("/compact", true)) &&
            !(origin.attachmentIds.isEmpty() && origin.agent == AgentKind.AGY && (content.trim().startsWith("/btw ", true) || content.trim().startsWith("/side ", true)))) {
            try { draftStore.stagePending(pendingInputScope(origin, origin.conversationId ?: "new", newChatAgent.value.name), rawInput, _attachments.value.filter { it.id in origin.attachmentIds }) }
            catch (_: Exception) {
                releaseAttachments(origin.attachmentIds)
                agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_pending_storage))
                return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
            }
        } else null
        val feedback = stageComposerSendFeedback(origin, pendingId, originalEditorText, content,
            requestOfflineQueue, contextMode)
        onSubmissionStored?.invoke()
        return sendMessageImpl(
        content = content,
        pendingSubmissionId = pendingId,
        origin = origin,
        requestOfflineQueue = requestOfflineQueue,
        paseoTurnBehavior = paseoTurnBehavior,
        deliveryMode = deliveryMode,
        onUndelivered = onUndelivered,
        onOutcome = if (pendingId == null && origin.attachmentIds.isEmpty() && onOutcome == null) null else { result ->
            if (result == SendMessageResult.REJECTED || result == SendMessageResult.CANCELLED_ORIGIN_CHANGED) {
                releaseAttachments(origin.attachmentIds)
                draftStore.releasePending(pendingId)
                pendingId?.let { feedback?.rejectLocalDelivery(it) }
            }
            onOutcome?.invoke(result)
            Unit
        },
        contextMode = contextMode,
        dotSystemContext = dotSystemContext,
        dotDisableTools = dotDisableTools,
        )
    }
    internal fun offlineQueueBackend(conversation: Conversation?): ai.antigem.data.session.RustAgentChatBackend? {
        if(conversation==null || conversation.id.isBlank() || conversation.isCloud || conversation.readOnly ||
            AuthPreferences.isRemoteEndpoint()) return null
        if(conversation.paseo && paseoBackend.connectionConfig.value.mode ==
            ai.antigem.data.agent.paseo.PaseoConnectionMode.MANUAL) return null
        return backendRegistry.rustBackendFor(conversation)?.takeIf{it.canQueueOffline(conversation.id)}
    }
    internal fun recoveredOfflineDraft(id:String,scope:String):String? = draftStore.restoredPendingText(id,scope)
    internal fun transferOfflineDraft(id:String,scope:String):Boolean = draftStore.transferPendingToOutbox(id,scope)
    fun retryMessage(target: ChatMessage) = retryMessageImpl(target)
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) = revertAndEditLastUserMessageImpl(targetMsg, onRestored)
    private suspend fun readHistoryForOwner(
        provider: ProviderId,
        conversationId: String,
        fallback: suspend () -> List<ChatMessage>,
    ): List<ChatMessage> {
        val scope = RustPublicServices.sharedBridgeScope()
        val profile = chatStorageProfile()
        fun sameOwner() = scope == RustPublicServices.sharedBridgeScope() && profile == chatStorageProfile()
        val messages = backendRegistry.rustBackend(provider)?.readSessionMessages(conversationId).orEmpty()
        if (!sameOwner()) return emptyList()
        if (messages.isNotEmpty()) return messages
        return fallback().takeIf { sameOwner() }.orEmpty()
    }

    /** Sidebar export / share of a Claude chat that is not open. */
    override suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage> =
        readHistoryForOwner(ProviderId.CLAUDE, conversationId) { claudeBackend.loadMessages(conversationId) }

    /** Sidebar export / share of an OpenCode chat that is not open. */
    override suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage> =
        readHistoryForOwner(ProviderId.OPENCODE, conversationId) { openCodeBackend.loadMessages(conversationId) }

    /** Sidebar export / share of a Codex chat that is not open. */
    override suspend fun loadCodexMessages(conversationId: String): List<ChatMessage> =
        readHistoryForOwner(ProviderId.CODEX, conversationId) { codexBackend.loadMessages(conversationId) }
    suspend fun loadPaseoMessages(conversationId: String): List<ChatMessage> =
        rustPaseoBackend.readSessionMessages(conversationId)
    suspend fun loadAcpMessages(conversationId: String): List<ChatMessage> =
        rustAcpBackend.readSessionMessages(conversationId)
    override fun ownsLegacyConversationHistory(conversation: Conversation): Boolean {
        val rustOwned = backendRegistry.rustBackendFor(conversation)?.ownsKnownSession(conversation.id) == true
        if (rustOwned) return false
        val legacy = when {
            conversation.paseo || conversation.acpProvider != null -> null
            conversation.isCloud -> (listOfNotNull(store.currentConversation.value) + allConversations.value)
                .firstOrNull { ai.antigem.data.agent.legacyHistorySourceMatches(conversation, it, false) }
            conversation.agent == AgentKind.DSH && !dshBackend.usesNativeChat() ->
                dshBackend.conversations.value.firstOrNull { it.id == conversation.id }
            else -> null
        }
        return ai.antigem.data.agent.legacyHistorySourceMatches(conversation, legacy, rustOwned)
    }

    override suspend fun loadMemoryMessages(conversation: Conversation): List<ChatMessage> =
        when {
            conversation.acpProvider != null -> loadAcpMessages(conversation.id)
            conversation.paseo -> loadPaseoMessages(conversation.id)
            conversation.agent == AgentKind.DSH -> loadDshMessages(conversation.id)
            else -> super.loadMemoryMessages(conversation)
        }

    /** Sidebar export / share of a DSH chat that is not open. */
    suspend fun loadDshMessages(conversationId: String): List<ChatMessage> =
        readHistoryForOwner(ProviderId.DSH, conversationId) { dshBackend.loadMessages(conversationId) }

    fun renameConversation(id: String, title: String) = renameConversationImpl(id, title)
    fun setConversationArchived(id: String, archived: Boolean) = setConversationArchivedImpl(id, archived)
    private val _showArchivedChats = MutableStateFlow(false)
    val showArchivedChats: StateFlow<Boolean> = _showArchivedChats.asStateFlow()
    fun setShowArchivedChats(on: Boolean) { _showArchivedChats.value = on }
    fun stopStreaming() {
        backendRegistry.stopStreaming(store.currentConversation.value)
    }
    override fun stopConversationFromNotification(conversationId: String) = stopConversationFromNotificationImpl(conversationId)

    fun sendQueuedNow(conversationId: String?, id: String) = sendQueuedNowImpl(conversationId, id)
    fun deleteQueued(conversationId: String?, id: String) = deleteQueuedImpl(conversationId, id)
    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) = refreshQuotasImpl(force, showToastFeedback)
    fun approveAndExecuteTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, scope: String? = null) = approveAndExecuteTerminalToolImpl(toolCall, messageId, scope)
    fun rejectTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) = rejectTerminalToolImpl(toolCall, messageId, reason)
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
    ) { providers, rustPaseo, rustAcp ->
        ArrayList<Conversation>(providers.size + rustPaseo.size + rustAcp.size).apply {
            addAll(providers)
            addAll(rustPaseo)
            addAll(rustAcp)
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
    internal val rawMessages: StateFlow<List<ChatMessage>> = routed(AgentChatBackend::messages, store.messages, acpFallback = emptyList(), acpRust = { _, rust -> rust.messages })
    override val messages: StateFlow<List<ChatMessage>> = buildMessagesFlow()
    val focusedSelectedModelId: StateFlow<String> = buildFocusedSelectedModelIdFlow()
    internal val canonicalChatProjection = buildCanonicalChatProjection()
    val canonicalMessages: StateFlow<List<ChatMessage>> = buildCanonicalMessagesFlow()
    val displayMessages: StateFlow<List<ChatMessage>> = buildDisplayMessagesFlow()
    val focusedPaseoPermission: StateFlow<ai.antigem.data.agent.paseo.PaseoPermission?> = buildFocusedPaseoPermissionFlow()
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
    internal val openCodeConnectedProviders: StateFlow<List<String>> get() = openCodeBackend.connectedProviders
    internal val acpBackgroundReadinessChanges: StateFlow<Long> get() = acpBackend.backgroundReadinessChanges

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
    internal fun ensureAcpConnected(conversationId: String) = acpBackend.ensureConnected(conversationId)
    internal fun refreshPaseoTeams() = paseoBackend.refresh()
    internal suspend fun signInAgyAcp(conversationId: String?): ai.antigem.data.agent.acp.AgyAcpAccount {
        val account = acpBackend.signInAgy()
        if (account.state == "authenticated") {
            conversationId?.let(acpBackend::ensureConnected)
        }
        return account
    }
    internal val observedAgyAcpAccount get() = acpBackend.agyAcpAccount
    internal val observedAgyAcpLoginUrl get() = acpBackend.agyLoginUrl
    internal fun acpControls(conversationId: String) = acpBackend.controls(conversationId)
    internal suspend fun loadConversationMessages(id: String): List<ChatMessage> {
        backendRegistry.findConversation(id, store.currentConversation.value)?.let { conversation ->
            val rustMessages = backendRegistry.rustBackendFor(conversation)?.readSessionMessages(id).orEmpty()
            if (rustMessages.isNotEmpty() || conversation.acpProvider != null || conversation.paseo) {
                return rustMessages
            }
        }
        return when {
            openCodeBackend.conversations.value.any { it.id == id } -> loadOpenCodeMessages(id)
            codexBackend.conversations.value.any { it.id == id } -> loadCodexMessages(id)
            dshBackend.conversations.value.any { it.id == id } -> loadDshMessages(id)
            else -> loadClaudeMessages(id)
        }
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
    internal fun setNewAgyChatCloudProject(
        projectId: String?,
        owner: ai.antigem.data.session.AgyCloudOwnerV2? = ai.antigem.data.session.RustBridgeControlStore.currentAgyCloudOwner(),
    ): Boolean {
        if (!agyBackend.rustBackend.selectDraftAgyCloudProject(projectId, owner)) return false
        ai.antigem.data.session.RustBridgeControlStore.selectAgyCloudProject(projectId)
        return true
    }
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
    internal fun availableModelsFor(kind: AgentKind): List<AiModel> {
        val rustModels = backendRegistry.rustBackend(kind.toProviderId())?.availableModels?.value.orEmpty()
        if (rustModels.isNotEmpty()) return rustModels
        if (kind == AgentKind.AGY) return agyEnabledModels.value.ifEmpty { agyAvailableModels.value }
        return if (kind == AgentKind.OPENCODE) openCodeBackend.availableModels.value
        else facadeModelCatalogs[kind]?.value.orEmpty()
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
    internal val openCodeIsStreaming get() = backendRegistry.rustBackend(ProviderId.OPENCODE)?.isStreaming ?: openCodeBackend.isStreaming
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
    internal suspend fun killDshJob(jobId: String) = dshBackend.killJob(jobId)
    internal suspend fun setDshAgentTeamEnabled(enabled: Boolean) = dshBackend.setAgentTeamEnabled(enabled)
    internal fun answerDshQuestion(
        question: ai.antigem.protocol.dsh.DshUserQuestionRequest,
        answers: List<ai.antigem.protocol.dsh.DshQuestionAnswer>,
    ) = dshBackend.answerQuestion(question, answers)
    internal fun rejectDshQuestion(question: ai.antigem.protocol.dsh.DshUserQuestionRequest) =
        dshBackend.rejectQuestion(question)
    internal val dshSignInAccountManager get() = dshBackend.accountManager

    internal fun startDshOfficialSignIn() = dshBackend.startOfficialSignIn()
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

    internal val codexState get() = codexBackend.state
    internal val codexStatus get() = codexBackend.status
    internal val codexAccount get() = codexBackend.account
    internal val codexModelsError get() = codexBackend.modelsError
    internal val codexFocusedNativeAccount get() = codexBackend.focusedNativeAccount
    internal val codexGoal get() = codexBackend.goal
    internal val codexGoalBusy get() = codexBackend.goalBusy
    internal val codexGoalLoaded get() = codexBackend.goalLoaded
    internal val codexGoalError get() = codexBackend.goalError
    internal fun codexGoalAction(argument: String, objective: Boolean = false, tokenBudget: Long? = null, quiet: Boolean = false) =
        codexBackend.goalAction(argument, objective, tokenBudget, quiet)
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
    internal suspend fun refreshDshGoal() = dshBackend.refreshGoal()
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
    internal val reservedAttachmentIds = MutableStateFlow<Set<String>>(emptySet())
    val attachments: StateFlow<List<ai.antigem.domain.model.ChatAttachment>> =
        combine(_attachments, reservedAttachmentIds) { files, reserved -> files.filterNot { it.id in reserved } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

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
        acpRust = { _, rust -> rust.conversationError },
        started = SharingStarted.WhileSubscribed(5_000),
    )

    // Lightweight in-memory per-conversation drafts (not persisted to disk).
    private val pendingInputPrefs = application.getSharedPreferences("agclio_pending_composer", android.content.Context.MODE_PRIVATE)
    internal val draftStore = ChatDraftStore(
        readPending = { pendingInputPrefs.all.mapNotNull { (id, raw) -> (raw as? String)?.let { id to it } }.toMap() },
        persistPending = { id, raw -> pendingInputPrefs.edit().apply { if (raw == null) remove(id) else putString(id, raw) }.commit() },
    )
    internal val _conversationAttachments = java.util.concurrent.ConcurrentHashMap<String, List<ChatAttachment>>()

    init { initRuntimeAndAgentLifecycle() }

    fun composerDraftScope(conversationId: String): String = pendingInputScope(currentSendOrigin(), conversationId, newChatAgent.value.name)

    fun hasUnconfirmedEditorInput(storageKey: String): Boolean = draftStore.hasRestorablePending(storageKey)

    fun draftVersion(conversationId: String, storageKey: String = composerDraftScope(conversationId)): Long = draftStore.versionOf(storageKey)

    fun getDraft(conversationId: String, storageKey: String = composerDraftScope(conversationId)): androidx.compose.ui.text.input.TextFieldValue {
        val conv = store.currentConversation.value
        if ((conv?.id?.ifBlank { "new" } ?: "new") == conversationId && storageKey == composerDraftScope(conversationId)) {
            if (conv != null) {
                val backend = backendRegistry.rustBackendFor(conv)
                draftStore.unconfirmedPending(storageKey).forEach { pending ->
                    backend?.restoreUnconfirmedLocalDelivery(conv, pending.id, pending.text, pending.attachments)
                }
            }
            restorePendingDraftAttachments(storageKey)
        }
        return draftStore.recoverPending(storageKey, draftStore.get(storageKey))
    }

    fun setDraft(conversationId: String, value: androidx.compose.ui.text.input.TextFieldValue, storageKey: String = composerDraftScope(conversationId)) {
        draftStore.save(storageKey, value)
    }

    fun setDraftIfVersionMatches(conversationId: String, value: androidx.compose.ui.text.input.TextFieldValue, expectedVersion: Long, storageKey: String = composerDraftScope(conversationId)) {
        draftStore.saveIfVersionMatches(storageKey, value, expectedVersion)
    }

    fun clearDraft(conversationId: String, storageKey: String = composerDraftScope(conversationId)) { draftStore.clear(storageKey) }

    fun settleOptimisticDraft(storageKey: String, liveDraft: androidx.compose.ui.text.input.TextFieldValue) =
        draftStore.settleOptimisticClear(storageKey, liveDraft)

    fun finishSubmittedDraft(conversationId: String, submittedText: String, liveDraft: androidx.compose.ui.text.input.TextFieldValue?, storageKey: String = composerDraftScope(conversationId)): Boolean =
        draftStore.finishSubmission(storageKey, submittedText, liveDraft)

    fun restoreFailedDraft(conversationId: String, text: String, liveDraft: androidx.compose.ui.text.input.TextFieldValue?, storageKey: String = composerDraftScope(conversationId)) =
        draftStore.restoreFailedSubmission(storageKey, text, liveDraft)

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
