package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentMessageActionsBackend
import ai.antigem.data.agent.claude.ClaudeQuotaGroups
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.SlashCommandsCache
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.domain.model.ToolCall
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val EmptyModelsStateFlow: StateFlow<List<AiModel>> = MutableStateFlow(emptyList())

internal data class NativePlanModeBinding(
    val active: Flow<Boolean>,
    val exit: (conversationId: String?) -> Unit,
)

/** Single native message-card interaction boundary replacing repeated `when (agent)` switches. */
internal interface NativeMessageInteractionAdapter {
    fun approveTool(toolCall: ToolCall, messageId: String, scope: String?)
    fun rejectTool(toolCall: ToolCall, messageId: String, reason: String?)
    fun submitChoices(
        toolCall: ToolCall,
        messageId: String,
        responses: List<AskQuestionResponseItemDto>,
        summaryDisplay: String,
    ) = Unit

    fun skipChoices(
        toolCall: ToolCall,
        messageId: String,
        responses: List<AskQuestionResponseItemDto>,
    ) = cancelChoices(toolCall, messageId)

    fun cancelChoices(toolCall: ToolCall, messageId: String) = Unit
}

/**
 * Declarative adapter unifying a native provider's UI/lifecycle hooks inside `feature-chat`.
 * Keeps `ChatViewModel` and its sibling files free of duplicated 5-way `when (agent)` switchboards.
 */
internal data class ChatNativeProviderAdapter(
    val kind: AgentKind,
    val optionsBackend: AgentChatOptionsBackend? = null,
    val actionsBackend: AgentMessageActionsBackend? = null,
    val chatModels: StateFlow<List<AiModel>> = EmptyModelsStateFlow,
    val enabledModels: Flow<List<AiModel>>? = null,
    val fallbackAvailableModels: () -> List<AiModel> = { chatModels.value },
    val isRefreshingModels: StateFlow<Boolean>? = null,
    val overrideQuotas: (() -> Flow<List<ModelQuota>>)? = null,
    val quotaFallback: (() -> Flow<List<ModelQuota>>)? = null,
    val slashCommands: StateFlow<List<SlashCommandItem>>? = null,
    val planMode: NativePlanModeBinding? = null,
    val extraPendingApproval: Flow<Boolean>? = null,
    val toasts: Flow<String> = emptyFlow(),
    val hasLegacyConversation: ((String) -> Boolean)? = null,
    val loadLegacyMessages: (suspend (String) -> List<ChatMessage>)? = null,
    val findLegacyHistoryConversation: ((String) -> Conversation?)? = null,
    val retryAlwaysWhenEnabled: Boolean = false,
    val retryWhenRemoteEvenIfUnfocused: Boolean = false,
    val tracksTurnQuotaDelta: Boolean = false,
    val startInitial: () -> Unit = {},
    val onSelectionChanged: (enabled: Boolean, wasEnabled: Boolean) -> Unit = { _, _ -> },
    val onForegroundRestore: () -> Unit = {},
    val onReturnedFromBackground: () -> Unit = {},
    val onSkillsChanged: () -> Unit = {},
    val onRemoteBridgeStateChanged: (online: Boolean, wasOnline: Boolean?) -> Unit = { _, _ -> },
    val onDefaultRuntimeChanged: () -> Unit = {},
    val refreshStatus: suspend () -> Unit = {},
    val retryConnections: () -> Unit = {},
    val refreshModelsForChat: (dshRuntimeReady: Boolean) -> Unit = {},
    val refreshSlashCommands: suspend () -> Unit = {},
    val observeComposerQuota: (AiModel) -> Flow<List<QuotaWindowUi>> = { flowOf(emptyList()) },
    val refreshComposerQuota: suspend (conversationId: String?, modelId: String) -> Unit = { _, _ -> },
    val refreshQuotas: (conversationId: String?, force: Boolean, showToastFeedback: Boolean) -> Unit = { _, _, _ -> },
    val messageInteraction: NativeMessageInteractionAdapter? = null,
    val onDispose: () -> Unit = {},
)

/**
 * Single registry owning native provider dispatch for [ChatViewModel] and its extensions.
 */
internal class ChatNativeProviderRegistry(
    entries: List<ChatNativeProviderAdapter>,
) {
    private val orderedEntries: List<ChatNativeProviderAdapter> = entries.toList()
    private val byKind: Map<AgentKind, ChatNativeProviderAdapter> = entries.associateBy { it.kind }

    operator fun get(kind: AgentKind?): ChatNativeProviderAdapter? = kind?.let(byKind::get)

    fun byOptionsBackend(backend: AgentChatOptionsBackend?): ChatNativeProviderAdapter? =
        backend?.let { target -> orderedEntries.firstOrNull { it.optionsBackend === target } }

    fun actionsBackends(): Map<AgentKind, AgentMessageActionsBackend> = buildMap {
        orderedEntries.forEach { entry ->
            entry.actionsBackend?.let { put(entry.kind, it) }
        }
    }

    fun slashCommandFlows(): List<Flow<List<SlashCommandItem>>> =
        orderedEntries.mapNotNull { it.slashCommands }

    fun extraPendingApprovalFlows(): List<Flow<Boolean>> =
        orderedEntries.mapNotNull { it.extraPendingApproval }

    fun legacyMessageOwner(conversationId: String): AgentKind? =
        orderedEntries.firstOrNull { it.hasLegacyConversation?.invoke(conversationId) == true }?.kind

    fun startEnabled(enabled: Set<AgentKind>) {
        orderedEntries.forEach { entry ->
            if (entry.kind in enabled) entry.startInitial()
        }
    }

    fun applySelection(enabled: Set<AgentKind>, previous: Set<AgentKind>) {
        orderedEntries.forEach { entry ->
            entry.onSelectionChanged(entry.kind in enabled, entry.kind in previous)
        }
    }

    fun retryConnections(
        enabled: Set<AgentKind>,
        isRemote: Boolean,
        focusedAgent: AgentKind?,
    ) {
        orderedEntries.forEach { entry ->
            if (entry.kind !in enabled) return@forEach
            val shouldRetry = entry.retryAlwaysWhenEnabled ||
                focusedAgent == entry.kind ||
                (isRemote && entry.retryWhenRemoteEvenIfUnfocused)
            if (shouldRetry) entry.retryConnections()
        }
    }

    fun restoreForeground(
        enabled: Set<AgentKind>,
        shouldRestore: (AgentKind) -> Boolean,
    ) {
        orderedEntries.forEach { entry ->
            if (entry.kind in enabled && shouldRestore(entry.kind)) {
                entry.onForegroundRestore()
            }
        }
    }

    fun onReturnedFromBackground(enabled: Set<AgentKind>) {
        orderedEntries.forEach { entry ->
            if (entry.kind in enabled) entry.onReturnedFromBackground()
        }
    }

    fun onSkillsChanged(agent: AgentKind, enabled: Set<AgentKind>) {
        if (agent in enabled) byKind[agent]?.onSkillsChanged?.invoke()
    }

    fun onRemoteBridgeStateChanged(
        enabled: Set<AgentKind>,
        online: Boolean,
        wasOnline: Boolean?,
    ) {
        orderedEntries.forEach { entry ->
            if (entry.kind in enabled) entry.onRemoteBridgeStateChanged(online, wasOnline)
        }
    }

    fun onDefaultRuntimeChanged(enabled: Set<AgentKind>) {
        orderedEntries.forEach { entry ->
            if (entry.kind in enabled) entry.onDefaultRuntimeChanged()
        }
    }

    fun disposeAll() {
        orderedEntries.forEach { it.onDispose() }
    }
}

internal fun ChatViewModel.buildNativeProviderRegistry(): ChatNativeProviderRegistry {
    val app = getApplication<Application>()
    fun scopedRustAuth(catalog: ai.antigem.data.session.ScopedRustAuthCatalog, provider: ProviderId) =
        RustBridgeControlStore.currentAuthRows(catalog)[provider]?.takeIf {
            it.profile == rustSessionHub.chatStorageProfile() && it.runtimeId == null
        }

    fun scopedRustAuthQuotaFlow(provider: ProviderId): Flow<List<QuotaWindowUi>> =
        RustBridgeControlStore.scopedAuthCatalog.map { catalog ->
            quotaWindowsFromRustAuth(scopedRustAuth(catalog, provider))
        }.distinctUntilChanged()

    return ChatNativeProviderRegistry(
        listOf(
            ChatNativeProviderAdapter(
                kind = AgentKind.AGY,
                optionsBackend = agyBackend,
                actionsBackend = agyBackend,
                chatModels = agyBackend.availableModels,
                enabledModels = agyBackend.enabledModels,
                fallbackAvailableModels = { agyBackend.enabledModels.value.ifEmpty { agyBackend.availableModels.value } },
                quotaFallback = { agyBackend.quotas },
                planMode = NativePlanModeBinding(
                    active = securityManager.isPlanModeActive,
                    exit = { securityManager.setPlanningMode(false) },
                ),
                retryAlwaysWhenEnabled = true,
                startInitial = { agyBackend.start() },
                onSelectionChanged = { enabled, wasEnabled ->
                    if (enabled && !wasEnabled) agyBackend.start()
                },
                onForegroundRestore = { agyBackend.onAppForegrounded() },
                onSkillsChanged = { SlashCommandsCache.refresh() },
                retryConnections = { agyBackend.retryConnections() },
                observeComposerQuota = { scopedRustAuthQuotaFlow(ProviderId.AGY) },
                refreshQuotas = { _, force, showToastFeedback ->
                    agyBackend.refreshQuotas(force, showToastFeedback)
                },
                messageInteraction = object : NativeMessageInteractionAdapter {
                    override fun approveTool(toolCall: ToolCall, messageId: String, scope: String?) =
                        agyBackend.approveAndExecuteTerminalTool(toolCall, messageId, scope)

                    override fun rejectTool(toolCall: ToolCall, messageId: String, reason: String?) =
                        agyBackend.rejectTerminalTool(toolCall, messageId, reason)

                    override fun submitChoices(
                        toolCall: ToolCall,
                        messageId: String,
                        responses: List<AskQuestionResponseItemDto>,
                        summaryDisplay: String,
                    ) = agyBackend.submitUserChoices(toolCall, messageId, responses, summaryDisplay)

                    override fun skipChoices(
                        toolCall: ToolCall,
                        messageId: String,
                        responses: List<AskQuestionResponseItemDto>,
                    ) = agyBackend.skipUserChoices(toolCall, messageId, responses)

                    override fun cancelChoices(toolCall: ToolCall, messageId: String) =
                        agyBackend.cancelUserChoices(toolCall, messageId)
                },
                onDispose = { agyBackend.dispose() },
            ),
            ChatNativeProviderAdapter(
                kind = AgentKind.CLAUDE,
                optionsBackend = claudeBackend,
                actionsBackend = claudeBackend,
                chatModels = claudeBackend.availableModels,
                overrideQuotas = { claudeQuotas },
                slashCommands = claudeBackend.slashCommands,
                planMode = NativePlanModeBinding(
                    active = claudeBackend.permissionMode.map { it.equals("plan", ignoreCase = true) },
                    exit = { claudeBackend.setComposerPlanMode(false) },
                ),
                toasts = claudeAccount.messages,
                loadLegacyMessages = { id -> claudeBackend.loadMessages(id) },
                tracksTurnQuotaDelta = true,
                startInitial = { claudeBackend.start() },
                onSelectionChanged = { enabled, _ ->
                    if (enabled) {
                        claudeBackend.start()
                        claudeAccount.refreshStatus()
                    }
                },
                onForegroundRestore = {
                    claudeBackend.onAppForegrounded()
                    if (claudeAccount.state.value != ClaudeStatus.READY) {
                        claudeAccount.refreshStatus()
                    } else if (System.currentTimeMillis() - claudeAccount.usageUpdatedAt.value > 30 * 60_000L) {
                        claudeAccount.refreshUsage(force = true, recheckSignIn = true)
                    }
                },
                onSkillsChanged = { claudeBackend.refreshInfo(force = true) },
                onRemoteBridgeStateChanged = { online, wasOnline ->
                    if (online && wasOnline == false) {
                        claudeAccount.refreshStatus()
                        claudeBackend.retryConnections()
                    }
                    if (!online && wasOnline == true) claudeAccount.onBridgeOffline()
                },
                onDefaultRuntimeChanged = {
                    claudeAccount.refreshStatus()
                    viewModelScope.launch(Dispatchers.IO) { claudeBackend.refreshSessions() }
                },
                refreshStatus = { claudeAccount.refreshStatus() },
                retryConnections = { claudeBackend.retryConnections() },
                refreshSlashCommands = { claudeBackend.refreshInfoForChat() },
                observeComposerQuota = { model ->
                    if (ClaudeSessionFacade.providerOf(model.id).isNotEmpty()) {
                        flowOf(emptyList())
                    } else {
                        combine(
                            claudeChatUsage,
                            ModelGroupPrefs.overrides(QuotaAgent.CLAUDE),
                        ) { usage, overrides ->
                            val groups = ClaudeQuotaGroups.groupsForUsage(usage)
                            ClaudeQuotaGroups.groupOf(model.id, model.displayName, groups, overrides)
                                ?.headerWindows.orEmpty()
                        }
                    }
                },
                refreshComposerQuota = { _, modelId ->
                    if (ClaudeSessionFacade.providerOf(modelId).isEmpty()) refreshClaudeChatAccount()
                },
                refreshQuotas = { _, force, _ ->
                    claudeBackend.refreshInfo(force)
                    refreshClaudeChatAccount(force)
                },
                messageInteraction = object : NativeMessageInteractionAdapter {
                    override fun approveTool(toolCall: ToolCall, messageId: String, scope: String?) =
                        claudeBackend.approveTool(toolCall)

                    override fun rejectTool(toolCall: ToolCall, messageId: String, reason: String?) =
                        claudeBackend.rejectTool(toolCall, reason)

                    override fun submitChoices(
                        toolCall: ToolCall,
                        messageId: String,
                        responses: List<AskQuestionResponseItemDto>,
                        summaryDisplay: String,
                    ) = claudeBackend.submitChoices(toolCall, responses, summaryDisplay)

                    override fun skipChoices(
                        toolCall: ToolCall,
                        messageId: String,
                        responses: List<AskQuestionResponseItemDto>,
                    ) = claudeBackend.skipChoices(toolCall)

                    override fun cancelChoices(toolCall: ToolCall, messageId: String) =
                        claudeBackend.cancelChoices(toolCall)
                },
            ),
            ChatNativeProviderAdapter(
                kind = AgentKind.OPENCODE,
                optionsBackend = openCodeBackend,
                actionsBackend = openCodeBackend,
                chatModels = openCodeBackend.chatAvailableModels,
                fallbackAvailableModels = { openCodeBackend.availableModels.value },
                isRefreshingModels = openCodeBackend.chatIsRefreshingModels,
                slashCommands = openCodeBackend.slashCommands,
                extraPendingApproval = openCodeBackend.childInteractions
                    .map { list -> list.any { it.needsApproval || it.needsInput } }
                    .distinctUntilChanged(),
                toasts = openCodeBackend.toasts,
                hasLegacyConversation = { id -> openCodeBackend.conversations.value.any { it.id == id } },
                loadLegacyMessages = { id -> openCodeBackend.loadMessages(id) },
                retryWhenRemoteEvenIfUnfocused = true,
                startInitial = { openCodeBackend.start() },
                onSelectionChanged = { enabled, _ ->
                    if (enabled) openCodeBackend.start() else openCodeBackend.stop()
                },
                onForegroundRestore = { openCodeBackend.onAppForegrounded() },
                onSkillsChanged = { openCodeBackend.refreshSlashCommands() },
                onRemoteBridgeStateChanged = { online, wasOnline ->
                    if (online && wasOnline == false) openCodeBackend.retryConnections()
                },
                onDefaultRuntimeChanged = { openCodeBackend.onDefaultRuntimeChanged() },
                refreshStatus = { openCodeBackend.refreshStatus() },
                retryConnections = { openCodeBackend.retryConnections() },
                refreshModelsForChat = { openCodeBackend.refreshChatModels() },
                refreshSlashCommands = { openCodeBackend.refreshSlashCommands() },
                observeComposerQuota = { scopedRustAuthQuotaFlow(ProviderId.OPENCODE) },
                refreshQuotas = { _, _, _ -> openCodeBackend.refreshChatModels() },
                messageInteraction = object : NativeMessageInteractionAdapter {
                    override fun approveTool(toolCall: ToolCall, messageId: String, scope: String?) =
                        openCodeBackend.approveTool(toolCall)

                    override fun rejectTool(toolCall: ToolCall, messageId: String, reason: String?) =
                        openCodeBackend.rejectTool(toolCall, reason)

                    override fun submitChoices(
                        toolCall: ToolCall,
                        messageId: String,
                        responses: List<AskQuestionResponseItemDto>,
                        summaryDisplay: String,
                    ) = openCodeBackend.submitChoices(toolCall, responses)

                    override fun cancelChoices(toolCall: ToolCall, messageId: String) =
                        openCodeBackend.cancelChoices(toolCall)
                },
            ),
            ChatNativeProviderAdapter(
                kind = AgentKind.CODEX,
                optionsBackend = codexBackend,
                actionsBackend = codexBackend,
                chatModels = codexBackend.availableModels,
                quotaFallback = { codexQuotas },
                slashCommands = codexBackend.slashCommands,
                planMode = NativePlanModeBinding(
                    active = codexBackend.planMode.map { it == true },
                    exit = { conversationId -> codexBackend.setPlanMode(false, conversationId) },
                ),
                toasts = codexBackend.toasts,
                hasLegacyConversation = { id -> codexBackend.conversations.value.any { it.id == id } },
                loadLegacyMessages = { id -> codexBackend.loadMessages(id) },
                retryWhenRemoteEvenIfUnfocused = true,
                tracksTurnQuotaDelta = true,
                startInitial = { codexBackend.start() },
                onSelectionChanged = { enabled, _ ->
                    if (enabled) codexBackend.start() else codexBackend.stop()
                },
                onForegroundRestore = { codexBackend.onAppForegrounded() },
                onReturnedFromBackground = { codexBackend.resumeEventFeedAfterBackground() },
                onSkillsChanged = { codexBackend.refreshSkills() },
                onRemoteBridgeStateChanged = { online, wasOnline ->
                    if (online && wasOnline == false) codexBackend.retryConnections()
                },
                onDefaultRuntimeChanged = { codexBackend.onDefaultRuntimeChanged() },
                refreshStatus = { codexBackend.refreshStatus() },
                retryConnections = { codexBackend.retryConnections() },
                refreshModelsForChat = { codexBackend.refreshModels() },
                refreshSlashCommands = { codexBackend.refreshSkills(force = false) },
                observeComposerQuota = {
                    combine(codexBackend.chatRateLimits, RustBridgeControlStore.scopedAuthCatalog) { limits, rustCatalog ->
                        ai.antigem.ui.codex.codexQuotaWindows(limits, app.resources)
                            .ifEmpty { quotaWindowsFromRustAuth(scopedRustAuth(rustCatalog, ProviderId.CODEX)) }
                    }
                },
                refreshComposerQuota = { conversationId, _ ->
                    if (codexBackend.availableModels.value.isEmpty()) codexBackend.refreshModels()
                    if (conversationId != null && codexBackend.nativeRuntimeId(conversationId) != null) {
                        codexBackend.refreshFocusedNativeAccount(conversationId)
                    } else {
                        codexBackend.refreshRateLimits()
                    }
                },
                refreshQuotas = { conversationId, _, _ ->
                    if (conversationId != null) {
                        codexBackend.refreshModels()
                        viewModelScope.launch {
                            val focused = store.currentConversation.value
                            if (focused?.id != conversationId ||
                                backendRegistry.nativeAgentOf(focused) != AgentKind.CODEX
                            ) return@launch
                            if (codexBackend.nativeRuntimeId(conversationId) != null) {
                                codexBackend.refreshFocusedNativeAccount(conversationId)
                            } else {
                                codexBackend.refreshRateLimits()
                            }
                        }
                    }
                },
                messageInteraction = object : NativeMessageInteractionAdapter {
                    override fun approveTool(toolCall: ToolCall, messageId: String, scope: String?) =
                        codexBackend.approveTool(toolCall)

                    override fun rejectTool(toolCall: ToolCall, messageId: String, reason: String?) =
                        codexBackend.rejectTool(toolCall, reason)

                    override fun submitChoices(
                        toolCall: ToolCall,
                        messageId: String,
                        responses: List<AskQuestionResponseItemDto>,
                        summaryDisplay: String,
                    ) = codexBackend.submitChoices(toolCall, responses)

                    override fun cancelChoices(toolCall: ToolCall, messageId: String) =
                        codexBackend.cancelChoices(toolCall)
                },
            ),
            ChatNativeProviderAdapter(
                kind = AgentKind.DSH,
                optionsBackend = dshBackend,
                actionsBackend = dshBackend,
                chatModels = dshBackend.availableModels,
                isRefreshingModels = dshBackend.isRefreshingModels,
                slashCommands = dshBackend.slashCommands,
                planMode = NativePlanModeBinding(
                    active = dshBackend.planModeActive,
                    exit = { dshBackend.exitPlanMode() },
                ),
                toasts = dshBackend.toasts,
                hasLegacyConversation = { id -> dshBackend.conversations.value.any { it.id == id } },
                loadLegacyMessages = { id -> dshBackend.loadMessages(id) },
                findLegacyHistoryConversation = { id ->
                    if (!dshBackend.usesNativeChat()) {
                        dshBackend.conversations.value.firstOrNull { it.id == id }
                    } else {
                        null
                    }
                },
                startInitial = {
                    if (DshLocalRuntime.usesRemoteEndpoint(app)) {
                        dshBackend.start(userInitiated = false)
                    }
                },
                onSelectionChanged = { enabled, _ ->
                    if (enabled) {
                        if (DshLocalRuntime.usesRemoteEndpoint(app)) {
                            dshBackend.start(userInitiated = false)
                        }
                    } else {
                        dshBackend.detachDisabledProvider()
                    }
                },
                onForegroundRestore = { dshBackend.onAppForegrounded() },
                onSkillsChanged = { dshBackend.refreshSlashCommands() },
                refreshStatus = { dshBackend.refreshAccountInfo() },
                retryConnections = { dshBackend.retryConnections() },
                refreshModelsForChat = { dshRuntimeReady ->
                    if (dshRuntimeReady && (!dshBackend.chatConnected.value || dshBackend.availableModels.value.isEmpty())) {
                        dshBackend.refreshModels()
                    }
                },
                refreshSlashCommands = { dshBackend.refreshSlashCommands() },
                refreshComposerQuota = { _, _ -> dshBackend.refreshBalance() },
                refreshQuotas = { _, _, _ -> dshBackend.onAppForegrounded() },
                messageInteraction = object : NativeMessageInteractionAdapter {
                    override fun approveTool(toolCall: ToolCall, messageId: String, scope: String?) =
                        dshBackend.respondApproval(toolCall.id, allow = true)

                    override fun rejectTool(toolCall: ToolCall, messageId: String, reason: String?) =
                        dshBackend.respondApproval(toolCall.id, allow = false, reason = reason)
                },
                onDispose = { dshBackend.close() },
            ),
        ),
    )
}
