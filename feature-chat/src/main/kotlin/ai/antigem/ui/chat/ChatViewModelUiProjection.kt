package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.paseo.PaseoPermission
import ai.antigem.data.agent.paseo.PaseoSubmission
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import ai.antigem.ui.components.MessageSendActions
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Unified UI-facing state projections owned by [ChatViewModel].
 * Keeps backend protocol subscriptions, message merging, quota refreshes, and slash-command
 * routing off Compose recomposition paths while preserving exact backend state parity.
 */

internal fun ChatViewModel.buildFocusedSelectedModelIdFlow(): StateFlow<String> = combine(
    store.currentConversation,
    selectedModelId,
    paseoBackend.sessionControls,
) { conv, providerSelectedModelId, paseoControls ->
    if (AgentBackendRegistry.classifyOwner(conv) == AgentBackendRegistry.Owner.PASEO) {
        if (isPaseoDraftId(conv?.id)) conv?.modelId.orEmpty()
        else paseoControls[conv?.id]?.model.orEmpty()
    } else {
        providerSelectedModelId
    }
}.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

internal fun ChatViewModel.buildFocusedPaseoSubmissionsFlow(): StateFlow<Map<String, PaseoSubmission>> = combine(
    store.currentConversation.map { conv ->
        if (AgentBackendRegistry.classifyOwner(conv) == AgentBackendRegistry.Owner.PASEO) conv?.id else null
    }.distinctUntilChanged(),
    paseoBackend.submissions,
) { convId, submissions ->
    if (convId == null || submissions.isEmpty()) emptyMap()
    else submissions.filterValues { it.conversationId == convId || it.draftId == convId }
}.distinctUntilChanged().flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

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
    val localDeliveryFlow: Flow<List<ChatMessage>> = store.currentConversation
        .map { conv -> conv?.takeUnless { it.readOnly } }
        .distinctUntilChanged { old, new -> old?.id == new?.id && old?.agent == new?.agent && old?.paseo == new?.paseo && old?.acpProvider == new?.acpProvider }
        .flatMapLatest { conv ->
            val id = conv?.id
            val backend = conv?.let(backendRegistry::messageDeliveryBackend)
            if (backend == null || id == null) flowOf(emptyList())
            else backend.localDeliveryMessages(id).distinctUntilChanged()
        }

    return combine(
        store.currentConversation.map { it?.id }.distinctUntilChanged(),
        canonicalMessages,
        focusedPaseoSubmissions,
        localDeliveryFlow,
    ) { convId, canonical, submissions, localDelivery ->
        if (submissions.isEmpty()) {
            mergeLocalDeliveryMessages(canonical, localDelivery)
        } else {
            val nativeIds = canonical.mapTo(HashSet(canonical.size)) { it.id }
            val echoedIds = canonical.mapNotNullTo(HashSet()) { it.renderClientId }
            val userTexts = if (submissions.values.any { it.initial }) {
                canonical.filter { it.role == MessageRole.USER }.mapTo(HashSet()) { it.content }
            } else {
                emptySet()
            }
            canonical + submissions.values
                .filter { it.id !in nativeIds && it.id !in echoedIds && (!it.initial || it.text !in userTexts) }
                .map { pending ->
                    ChatMessage(
                        id = pending.id,
                        conversationId = convId ?: pending.conversationId,
                        role = MessageRole.USER,
                        content = pending.text,
                        createdAt = pending.createdAt,
                        attachments = pending.attachments,
                        renderClientId = pending.id,
                    )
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

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedPaseoQuotaFlow(): StateFlow<ModelQuota?> {
    val targetFlow = combine(
        store.currentConversation.map { conv ->
            conv?.id?.takeIf {
                AgentBackendRegistry.classifyOwner(conv) == AgentBackendRegistry.Owner.PASEO &&
                    !isPaseoDraftId(it)
            }
        }.distinctUntilChanged(),
        paseoBackend.connected,
        focusedSelectedModelId,
    ) { agentId, connected, modelId ->
        Triple(agentId, connected, modelId)
    }.distinctUntilChanged()

    return targetFlow.flatMapLatest { (agentId, connected, modelId) ->
        if (agentId == null || !connected) {
            flowOf<ModelQuota?>(null)
        } else {
            flow<ModelQuota?> {
                emit(null)
                isCurrentChatActivelyRunning.collect { running ->
                    if (!running) {
                        val loaded = try {
                            paseoBackend.loadChatQuota(agentId, modelId)
                        } catch (cancelled: CancellationException) {
                            if (cancelled is TimeoutCancellationException) null else throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        emit(loaded)
                    }
                }
            }
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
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

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedBackendSlashCommandsFlow(): StateFlow<List<SlashCommandItem>> = combine(
    store.currentConversation,
    newChatAgent,
) { conv, draftAgent ->
    val mode = ChatAgentMode(conv, draftAgent)
    when {
        mode.isPaseo -> "paseo"
        mode.isClaude -> "claude"
        mode.isCodex -> "codex"
        mode.isOpenCode -> "opencode"
        mode.isDsh -> "dsh"
        else -> ""
    }
}.distinctUntilChanged().flatMapLatest { kind ->
    when (kind) {
        "paseo" -> paseoBackend.slashCommands
        "claude" -> claudeBackend.slashCommands
        "codex" -> codexBackend.slashCommands
        "opencode" -> openCodeBackend.slashCommands
        "dsh" -> dshBackend.slashCommands
        else -> flowOf(emptyList())
    }
}.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

internal suspend fun ChatViewModel.refreshFocusedSlashCommands(mode: ChatAgentMode) {
    when {
        mode.isPaseo -> paseoBackend.refreshSlashCommands()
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
    val acpSessionIds: Set<String> = emptySet(),
    val unavailableNativeAgents: Set<AgentKind> = emptySet(),
    val paseoConnected: Boolean = false,
    val openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
)

internal fun ChatViewModel.buildBackendConnectivityStateFlow(): StateFlow<ChatBackendConnectivityState> {
    val acpIdsFlow = acpBackend.sessions
        .map { sessions ->
            val connected = HashSet<String>()
            for ((id, session) in sessions) {
                if (session.connected && !session.connecting) connected.add(id)
            }
            connected to sessions.keys.toSet()
        }
        .distinctUntilChanged()

    return combine(
        acpIdsFlow,
        openCodeBackend.focusedEventStreamConnected,
        openCodeBackend.childInteractions,
        dshBackend.connected,
        paseoBackend.connected,
    ) { (connectedAcpIds, acpSessionIds), openCodeConnected, openCodeChildren, dshConnected, paseoConnected ->
        val unavailableNativeAgents = buildSet {
            if (!openCodeConnected) add(AgentKind.OPENCODE)
            if (!dshConnected) add(AgentKind.DSH)
        }
        val openCodeChildWaits = if (!openCodeConnected) emptyMap() else buildMap {
            for (child in openCodeChildren) {
                if (child.needsApproval) put(child.sessionId, AgentRunPhase.WAITING_APPROVAL)
                else if (child.needsInput) put(child.sessionId, AgentRunPhase.WAITING_INPUT)
            }
        }
        ChatBackendConnectivityState(
            connectedAcpIds = connectedAcpIds,
            acpSessionIds = acpSessionIds,
            unavailableNativeAgents = unavailableNativeAgents,
            paseoConnected = paseoConnected,
            openCodeChildWaits = openCodeChildWaits,
        )
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatBackendConnectivityState())
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildFocusedPlanModeActiveFlow(): StateFlow<Boolean> = combine(
    store.currentConversation,
    newChatAgent,
) { conv, draftAgent ->
    if (conv?.readOnly == true) null
    else {
        val mode = ChatAgentMode(conv, draftAgent)
        when {
            mode.isDsh -> AgentKind.DSH
            mode.isCodex -> AgentKind.CODEX
            mode.isClaude -> AgentKind.CLAUDE
            mode.isAgy -> AgentKind.AGY
            else -> null
        }
    }
}.distinctUntilChanged().flatMapLatest { kind ->
    when (kind) {
        AgentKind.DSH -> dshBackend.planModeActive
        AgentKind.CODEX -> codexBackend.planMode.map { it == true }
        AgentKind.CLAUDE -> claudeBackend.permissionMode.map { it.equals("plan", ignoreCase = true) }
        AgentKind.AGY -> securityManager.isPlanModeActive
        else -> flowOf(false)
    }
}.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

internal fun ChatViewModel.exitFocusedPlanModeImpl() {
    val conv = store.currentConversation.value
    if (conv?.readOnly == true) return
    val mode = ChatAgentMode(conv, newChatAgent.value)
    when {
        mode.isDsh -> dshBackend.exitPlanMode()
        mode.isCodex -> codexBackend.setPlanMode(false, conv?.id)
        mode.isClaude -> claudeBackend.setComposerPlanMode(false)
        mode.isAgy -> securityManager.setPlanningMode(false)
    }
}
