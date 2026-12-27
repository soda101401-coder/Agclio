package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.core.voice.AgyVoiceClient
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoPermission
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.data.agent.opencode.OpenCodeTranscript
import ai.antigem.data.agent.paseo.PaseoConnectionConfig
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.data.agent.paseo.PaseoWorkspace
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.session.SessionSnapshot
import ai.antigem.data.session.paseoReportedModel
import ai.antigem.data.session.toProviderId
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.components.MessageSendActions
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.shareIn

/**
 * Unified UI-facing state projections owned by [ChatViewModel].
 * Keeps backend protocol subscriptions, message merging, quota refreshes, and slash-command
 * routing off Compose recomposition paths while preserving exact backend state parity.
 */

/** Subscribe only to the selected Rust provider/session, not to independent provider status caches. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.observeFocusedRustSnapshots(): SharedFlow<SessionSnapshot?> {
    val target = store.currentConversation.map { conversation ->
        conversation?.let { it.toProviderId() to it.id }
    }.distinctUntilChanged()
    val profiles = ai.antigem.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>())
    return combine(target, endpointChanges, profiles, authPreferences.observeRemoteRequestHeaders()) { selected, _, _, _ -> selected }
        .flatMapLatest { selected ->
            val backend = selected?.first?.let(backendRegistry::rustBackend)
            if (selected == null || backend == null) flowOf(null)
            else backend.observeFocusedSnapshot(selected.second).onStart { emit(null) }
        }.buffer(0).shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), replay = 1)
}

internal fun ChatViewModel.buildFocusedSelectedModelIdFlow(): StateFlow<String> = combine(
    store.currentConversation,
    selectedModelId,
    focusedRustSnapshots,
) { conv, providerSelectedModelId, snapshot ->
    if (conv?.paseo != true) providerSelectedModelId
    else if (isPaseoDraftId(conv.id)) conv.modelId.orEmpty()
    else snapshot?.takeIf { it.key == chatSessionKeyFor(conv) }?.paseoReportedModel().orEmpty()
}.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), "")

internal data class CanonicalChatProjection(
    val messages: List<ChatMessage> = emptyList(),
    val localAcpHistoryConversationId: String? = null,
)

internal fun ChatViewModel.buildCanonicalChatProjection(): StateFlow<CanonicalChatProjection> = combine(
    store.currentConversation,
    messages,
) { conv, routed ->
    val acpHistory = focusedAcpHistoryMessages(conv, routed)
    CanonicalChatProjection(
        messages = acpHistory ?: routed,
        localAcpHistoryConversationId = conv?.id?.takeIf { acpHistory?.isNotEmpty() == true },
    )
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CanonicalChatProjection())

internal fun ChatViewModel.buildCanonicalMessagesFlow(): StateFlow<List<ChatMessage>> =
    canonicalChatProjection.map { it.messages }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildDisplayMessagesFlow(): StateFlow<List<ChatMessage>> {
    val focus = store.currentConversation
        .map { conv -> conv?.takeUnless { it.readOnly } }
        .distinctUntilChanged { old, new -> old?.id == new?.id && old?.agent == new?.agent && old?.paseo == new?.paseo && old?.acpProvider == new?.acpProvider }
    val profiles = ai.antigem.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>())
    val scopedFocus = combine(focus, endpointChanges, profiles, authPreferences.observeRemoteRequestHeaders()) { conv, _, _, _ ->
        conv?.let { it to backendRegistry.rustBackendFor(it) }
    }.shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), replay = 1)
    val localDeliveryFlow = scopedFocus.flatMapLatest { selected ->
        val (conv, backend) = selected ?: return@flatMapLatest flowOf(null to emptyList<ChatMessage>())
        if (backend == null) flowOf(selected to emptyList())
        else backend.localDeliveryMessages(conv.id).map { selected to it }
    }

    return combine(scopedFocus, canonicalMessages, localDeliveryFlow) { selected, canonical, (owner, localDelivery) ->
        if (selected == null || selected !== owner) canonical
        else mergeLocalDeliveryMessages(canonical, localDelivery) {
            selected.second?.let { backend ->
                backend.observeLocalDeliveryEcho(it)
                settleEchoedComposerIntent(selected.first, backend, it)
            }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

internal fun ChatViewModel.buildFocusedPaseoPermissionFlow(): StateFlow<PaseoPermission?> = combine(
    store.currentConversation.map { conv ->
        if (AgentBackendRegistry.classifyOwner(conv) == AgentBackendRegistry.Owner.PASEO) conv?.id else null
    }.distinctUntilChanged(),
    paseoBackend.permissions,
) { convId, permissions ->
    if (convId == null) null
    else permissions.values.firstOrNull { it.agentId == convId }
}.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

internal fun ChatViewModel.buildFocusedModelNamesFlow(): StateFlow<Map<String, String>> = combine(
    store.currentConversation,
    newChatAgent,
    claudeBackend.modelInfos,
    availableModels,
) { conv, draftAgent, claudeInfos, models ->
    val isClaude = ChatAgentMode(conv, draftAgent).isClaude
    val names = HashMap<String, String>()
    if (isClaude) {
        claudeInfos.filter { it.value != "default" }.forEach { m ->
            m.resolvedModel?.let { names.putIfAbsent(it, m.displayName) }
        }
        claudeInfos.forEach { m -> names.putIfAbsent(m.value, m.displayName) }
    } else {
        models.forEach { m ->
            names.putIfAbsent(m.id, m.displayName)
            names.putIfAbsent(m.key, m.displayName)
        }
    }
    names
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

/** Use the same owner-checked catalog to render and to submit composer text. */
internal fun ChatViewModel.focusedSlashCommandsFor(conv: Conversation?, draftAgent: AgentKind): List<SlashCommandItem> {
    val mode = ChatAgentMode(conv, draftAgent)
    val key = chatSessionKeyFor(conv)
    val controls = key?.takeIf { focusedRustSnapshots.replayCache.lastOrNull()?.key == it }
        ?.let { backendRegistry.rustBackend(it.provider)?.controls(it.conversationId) }
    val rust = if (mode.isAcp) controls.liveAcpCommands(key?.conversationId)
        else key?.let { UnifiedSlashCommands.fromFocusedControls(it.conversationId, controls) }.orEmpty()
    if (mode.isAgy && !mode.isAcp && !mode.isPaseo) {
        val listed = conv?.id?.takeIf { id -> conversations.value.any { it.id == id } }
        val cached = ai.antigem.data.remote.SlashCommandsCache.getCachedSync(
            agyCommandScope(ai.antigem.data.preferences.AuthPreferences.currentHubUrl, conv, listed),
        )
        return UnifiedSlashCommands.mergeBackendCommands(rust, cached)
    }
    val transportCatalog = when (mode.nativeAgent) {
        AgentKind.CLAUDE -> claudeBackend.slashCommands.value
        AgentKind.CODEX -> codexBackend.slashCommands.value
        AgentKind.OPENCODE -> openCodeBackend.slashCommands.value
        AgentKind.DSH -> dshBackend.slashCommands.value
        AgentKind.AGY, null -> emptyList()
    }
    return UnifiedSlashCommands.mergeBackendCommands(rust, transportCatalog)
}

internal fun ChatViewModel.buildFocusedBackendSlashCommandsFlow(): StateFlow<List<SlashCommandItem>> {
    val catalogChanges = combine(claudeBackend.slashCommands, codexBackend.slashCommands,
        openCodeBackend.slashCommands, dshBackend.slashCommands,
        ai.antigem.data.remote.SlashCommandsCache.snapshot) { _, _, _, _, _ -> Unit }
    return combine(store.currentConversation, newChatAgent, focusedRustSnapshots, catalogChanges) { conv, draft, _, _ ->
        focusedSlashCommandsFor(conv, draft)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

internal suspend fun ChatViewModel.refreshFocusedSlashCommands(mode: ChatAgentMode) {
    when {
        mode.isPaseo -> rustPaseoBackend.refreshSessions()
        mode.isClaude -> claudeBackend.refreshInfoForChat()
        mode.isCodex -> codexBackend.refreshSkills(force = false)
        mode.isOpenCode -> openCodeBackend.refreshSlashCommands()
        mode.isDsh -> dshBackend.refreshSlashCommands()
    }
}

internal fun ChatViewModel.messageSendActionsFor(
    conversation: Conversation?,
    isReadOnly: Boolean,
): MessageSendActions? {
    val active = conversation?.takeUnless { isReadOnly } ?: return null
    val backend = backendRegistry.messageDeliveryBackend(active) ?: return null
    return MessageSendActions(active.id) { id ->
        backend.retryMessageDelivery(active.id, id)
    }
}

@androidx.compose.runtime.Immutable
internal data class ChatBackendConnectivityState(
    val connectedAcpIds: Set<String> = emptySet(),
    val unavailableNativeAgents: Set<AgentKind> = emptySet(),
    val paseoConnected: Boolean = false,
    val openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
)

internal fun ChatViewModel.buildBackendConnectivityStateFlow(): StateFlow<ChatBackendConnectivityState> {
    val acpIdsFlow = rustAcpBackend.conversations.map { rustConversations ->
        rustConversations.mapTo(HashSet()) { it.id }
    }.distinctUntilChanged()

    return combine(
        acpIdsFlow,
        openCodeBackend.childInteractions,
        dshBackend.connected,
        paseoBackend.connected,
    ) { connectedAcpIds, openCodeChildren, dshConnected, paseoConnected ->
        val unavailableNativeAgents = buildSet {
            if (!dshConnected) add(AgentKind.DSH)
        }
        // A focused WebSocket is not the connectivity state of every OpenCode session.
        // The scoped Rust directory itself supplies the child waiting rows.
        val openCodeChildWaits = buildMap {
            for (child in openCodeChildren) {
                if (child.needsApproval) put(child.sessionId, AgentRunPhase.WAITING_APPROVAL)
                else if (child.needsInput) put(child.sessionId, AgentRunPhase.WAITING_INPUT)
            }
        }
        ChatBackendConnectivityState(
            connectedAcpIds = connectedAcpIds,
            unavailableNativeAgents = unavailableNativeAgents,
            paseoConnected = paseoConnected,
            openCodeChildWaits = openCodeChildWaits,
        )
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatBackendConnectivityState())
}

private class PlanModeBinding(
    val active: Flow<Boolean>,
    val exit: (conversationId: String?) -> Unit,
)

private fun ChatViewModel.planModeBindingFor(kind: AgentKind?): PlanModeBinding? = when (kind) {
    AgentKind.DSH -> PlanModeBinding(
        active = dshBackend.planModeActive,
        exit = { dshBackend.exitPlanMode() },
    )
    AgentKind.CODEX -> PlanModeBinding(
        active = codexBackend.planMode.map { it == true },
        exit = { conversationId -> codexBackend.setPlanMode(false, conversationId) },
    )
    AgentKind.CLAUDE -> PlanModeBinding(
        active = claudeBackend.permissionMode.map { it.equals("plan", ignoreCase = true) },
        exit = { claudeBackend.setComposerPlanMode(false) },
    )
    AgentKind.AGY -> PlanModeBinding(
        active = securityManager.isPlanModeActive,
        exit = { securityManager.setPlanningMode(false) },
    )
    AgentKind.OPENCODE, null -> null
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedPlanModeActiveFlow(): StateFlow<Boolean> = combine(
    store.currentConversation,
    newChatAgent,
) { conv, draftAgent ->
    if (conv?.readOnly == true) null else ChatAgentMode(conv, draftAgent).nativeAgent
}.distinctUntilChanged().flatMapLatest { kind ->
    planModeBindingFor(kind)?.active ?: flowOf(false)
}.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

internal fun ChatViewModel.exitFocusedPlanModeImpl() {
    val conv = store.currentConversation.value
    if (conv?.readOnly == true) return
    val kind = ChatAgentMode(conv, newChatAgent.value).nativeAgent
    planModeBindingFor(kind)?.exit?.invoke(conv?.id)
}

@androidx.compose.runtime.Immutable
internal data class DshComposerBannerState(
    val accountAlert: DshAccountAlert? = null,
    val topUpUrl: String? = null,
    val actionCards: List<DshActionCard> = emptyList(),
    val teamState: DshAgentTeamState? = null,
    val backgroundJobs: List<DshBackgroundJob> = emptyList(),
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedDshBannerStateFlow(): StateFlow<DshComposerBannerState> = combine(
    store.currentConversation,
    newChatAgent,
) { conv, draftAgent ->
    conv?.readOnly != true && ChatAgentMode(conv, draftAgent).isDsh
}.distinctUntilChanged().flatMapLatest { active ->
    if (!active) flowOf(DshComposerBannerState())
    else combine(
        dshBackend.accountAlert,
        dshBackend.accountState.map { it.links?.topUpUrl }.distinctUntilChanged(),
        dshBackend.actionCards,
        dshBackend.agentTeamState,
        dshBackend.backgroundJobs,
    ) { alert, topUpUrl, cards, team, jobs ->
        DshComposerBannerState(
            accountAlert = alert,
            topUpUrl = topUpUrl,
            actionCards = cards,
            teamState = team,
            backgroundJobs = jobs,
        )
    }
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DshComposerBannerState())

@androidx.compose.runtime.Immutable
internal data class OpenCodeComposerFormsState(
    val activeForm: OpenCodeTranscript.Form? = null,
    val submittingForms: Set<Pair<String, String>> = emptySet(),
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedOpenCodeFormsStateFlow(): StateFlow<OpenCodeComposerFormsState> = combine(
    store.currentConversation,
    newChatAgent,
) { conv, draftAgent ->
    if (ChatAgentMode(conv, draftAgent).isOpenCode) conv?.id else null
}.distinctUntilChanged().flatMapLatest { convId ->
    if (convId == null) flowOf(OpenCodeComposerFormsState())
    else combine(
        openCodeBackend.pendingForms,
        openCodeBackend.submittingForms,
    ) { forms, submitting ->
        OpenCodeComposerFormsState(
            activeForm = forms.firstOrNull { it.sessionId == convId },
            submittingForms = submitting,
        )
    }
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OpenCodeComposerFormsState())

@androidx.compose.runtime.Immutable
internal data class ChatPaseoUiState(
    val config: PaseoConnectionConfig,
    val connected: Boolean = false,
    val startupPhase: PaseoStartupPhase = PaseoStartupPhase.IDLE,
    val workspaces: List<PaseoWorkspace> = emptyList(),
    val providers: List<PaseoProvider> = emptyList(),
    val profiles: List<PaseoAgentProfile> = emptyList(),
    val conversations: List<Conversation> = emptyList(),
    val teamDirectoryReady: Boolean = false,
    val error: String? = null,
)

internal fun ChatViewModel.buildPaseoUiStateFlow(): StateFlow<ChatPaseoUiState> {
    val core = combine(
        paseoBackend.connectionConfig,
        paseoBackend.connected,
        paseoBackend.startupPhase,
        paseoBackend.teamDirectoryReady,
        paseoBackend.error,
    ) { config, connected, startupPhase, directoryReady, error ->
        ChatPaseoUiState(
            config = config,
            connected = connected,
            startupPhase = startupPhase,
            teamDirectoryReady = directoryReady,
            error = error,
        )
    }
    val initial = ChatPaseoUiState(
        config = paseoBackend.connectionConfig.value,
        connected = paseoBackend.connected.value,
        startupPhase = paseoBackend.startupPhase.value,
        workspaces = paseoBackend.workspaces.value,
        providers = paseoBackend.providers.value,
        profiles = paseoBackend.profiles.value,
        conversations = rustPaseoBackend.conversations.value,
        teamDirectoryReady = paseoBackend.teamDirectoryReady.value,
        error = paseoBackend.error.value,
    )
    return combine(
        core,
        paseoBackend.workspaces,
        paseoBackend.providers,
        paseoBackend.profiles,
        rustPaseoBackend.conversations,
    ) { base, workspaces, providers, profiles, conversations ->
        base.copy(
            workspaces = workspaces,
            providers = providers,
            profiles = profiles,
            conversations = conversations,
        )
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initial)
}

@androidx.compose.runtime.Immutable
internal data class AgyLoginDialogState(
    val pendingLoginUrl: String? = null,
    val loginIssue: AgyLoginIssue? = null,
)

internal fun ChatViewModel.buildAgyLoginDialogStateFlow(): StateFlow<AgyLoginDialogState> = combine(
    agyBackend.pendingLoginUrl,
    agyBackend.agyLoginIssue,
) { pendingUrl, issue ->
    AgyLoginDialogState(pendingLoginUrl = pendingUrl, loginIssue = issue)
}.distinctUntilChanged().stateIn(
    viewModelScope,
    SharingStarted.WhileSubscribed(5_000),
    AgyLoginDialogState(
        pendingLoginUrl = agyBackend.pendingLoginUrl.value,
        loginIssue = agyBackend.agyLoginIssue.value,
    ),
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedDshTrajectoryFlow(): StateFlow<DshTrajectorySnapshot> = combine(
    store.currentConversation,
    newChatAgent,
) { conv, draftAgent ->
    ChatAgentMode(conv, draftAgent).isDsh
}.distinctUntilChanged().flatMapLatest { isDsh ->
    if (isDsh) dshBackend.trajectory else flowOf(DshTrajectorySnapshot())
}.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DshTrajectorySnapshot())

internal fun ChatViewModel.buildFocusedSideQuestionFlow(): StateFlow<SideQuestionState?> =
    agyBackend.activeSideQuestion

internal fun ChatViewModel.buildAgyDictationAvailableFlow(): StateFlow<Boolean> = combine(
    agyAuthInfo,
    agyBackend.enabledModels,
    agyBackend.availableModels,
) { authInfo, enabled, available ->
    val modelsLoaded = available.isNotEmpty() || enabled.isNotEmpty()
    val modelIds = (enabled.ifEmpty { available }).map { it.id }
    AgyVoiceClient.isAgyDictationAvailable(
        isLoggedIn = authInfo.isLoggedIn || authInfo.status == AgyHubClient.AgyAuthStatus.AUTHENTICATED,
        isOffline = authInfo.status == AgyHubClient.AgyAuthStatus.OFFLINE,
        teamsTier = authInfo.teamsTier,
        userTier = authInfo.userTier,
        planName = authInfo.planName,
        enabledModelIds = modelIds,
        modelsLoaded = modelsLoaded,
    )
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
