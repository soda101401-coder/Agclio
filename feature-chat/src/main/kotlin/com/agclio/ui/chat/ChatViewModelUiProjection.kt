package com.agclio.ui.chat


import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SlashCommand
import com.agclio.protocol.dsh.DshAccountAlert
import com.agclio.protocol.dsh.DshActionCard
import com.agclio.protocol.dsh.DshAgentTeamState
import com.agclio.protocol.dsh.DshBackgroundJob
import com.agclio.data.agent.opencode.OpenCodeTranscript
import com.agclio.data.remote.SlashCommandItem
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.toProviderId
import com.agclio.protocol.dsh.DshTrajectorySnapshot
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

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
    val profiles = com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>())
    return combine(target, endpointChanges, profiles, authPreferences.observeRemoteRequestHeaders()) { selected, _, _, _ -> selected }
        .flatMapLatest { selected ->
            val backend = selected?.first?.let(backendRegistry::rustBackend)
            if (selected == null || backend == null) flowOf(null)
            else backend.observeFocusedSnapshot(selected.second).onStart { emit(null) }
        }.buffer(0).shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), replay = 1)
}

internal fun ChatViewModel.buildFocusedSelectedModelIdFlow(): StateFlow<String> = selectedModelId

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
        .distinctUntilChanged { old, new -> old?.id == new?.id && old?.agent == new?.agent && old?.acpProvider == new?.acpProvider }
    val profiles = com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>())
    val scopedFocus = combine(focus, endpointChanges, profiles, authPreferences.observeRemoteRequestHeaders()) { conv, _, _, _ ->
        conv?.let { it to backendRegistry.rustBackendFor(it) }
    }.shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), replay = 1)
    val localDeliveryFlow = scopedFocus.flatMapLatest { selected ->
        val (conv, backend) = selected ?: return@flatMapLatest flowOf(null to (emptyList<ChatMessage>() to null))
        if (backend == null) flowOf(selected to (emptyList<ChatMessage>() to null))
        else combine(
            backend.localDeliveryMessages(conv.id),
            backend.observeFocusedSnapshot(conv.id).map { it.nativeQueuePresentation() }.distinctUntilChanged(),
        ) { local, queue -> selected to (local to queue) }
    }

    return combine(scopedFocus, canonicalMessages, localDeliveryFlow) { selected, canonical, (owner, localProjection) ->
        if (selected == null || selected !== owner) canonical
        else mergeLocalDeliveryMessages(canonical, localProjection.first, localProjection.second) {
            selected.second?.let { backend ->
                backend.observeLocalDeliveryEcho(it)
                settleEchoedComposerIntent(selected.first, backend, it)
            }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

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
    if (mode.isAgy && !mode.isAcp) {
        val cached = com.agclio.data.remote.SlashCommandsCache.getCachedSync(
            agyBackend.commandScope(com.agclio.data.preferences.AuthPreferences.currentHubUrl, conv),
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

/** Only these native fields can affect the slash choices in projectChatControls. */
internal data class FocusedSlashCatalogSignal(
    val key: SessionKey,
    val bridgeEpoch: Long,
    val runtimeId: String?,
    val commands: List<SlashCommand>,
    val nativeFallback: JsonArray?,
)

internal fun observeSlashMenuChanges(
    snapshots: Flow<SessionSnapshot?>,
    acpControls: Flow<AgentChatControls?>,
): Flow<Pair<FocusedSlashCatalogSignal?, Pair<String, AgentConnection>?>> {
    val catalog = snapshots.map { snapshot -> snapshot?.let {
        val ext = it.nativeExt as? JsonObject
        FocusedSlashCatalogSignal(
            it.key, it.bridgeEpoch, it.canonicalMeta.runtimeId, it.slashCommands,
            if (it.slashCommands.isEmpty()) (ext?.get("slashCommands") as? JsonArray)
                ?: (ext?.get("availableCommands") as? JsonArray) else null,
        )
    } }.distinctUntilChanged()
    // ACP live commands require READY. A connection-only transition need not emit a
    // new message snapshot, and the existing scoped controls already observe that state.
    val connection = acpControls.map { it?.let { controls -> controls.conversationId to controls.connection } }
        .distinctUntilChanged()
    return combine(catalog, connection) { commands, owner -> commands to owner }.distinctUntilChanged()
}

internal fun ChatViewModel.buildFocusedBackendSlashCommandsFlow(): StateFlow<List<SlashCommandItem>> {
    val catalogChanges = combine(claudeBackend.slashCommands, codexBackend.slashCommands,
        openCodeBackend.slashCommands, dshBackend.slashCommands,
        com.agclio.data.remote.SlashCommandsCache.snapshot) { _, _, _, _, _ -> Unit }
    val menuChanges = observeSlashMenuChanges(focusedRustSnapshots, activeControls)
    return combine(store.currentConversation, newChatAgent, menuChanges, catalogChanges) { conv, draft, _, _ ->
        focusedSlashCommandsFor(conv, draft)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

internal suspend fun ChatViewModel.refreshFocusedSlashCommands(mode: ChatAgentMode) {
    when {
        mode.isClaude -> claudeBackend.refreshInfoForChat()
        mode.isCodex -> codexBackend.refreshSkills(force = false)
        mode.isOpenCode -> openCodeBackend.refreshSlashCommands()
        mode.isDsh -> dshBackend.refreshSlashCommands()
    }
}

@androidx.compose.runtime.Immutable
internal data class ChatBackendConnectivityState(
    val connectedAcpIds: Set<String> = emptySet(),
    val unavailableNativeAgents: Set<AgentKind> = emptySet(),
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
    ) { connectedAcpIds, openCodeChildren, dshConnected ->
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
