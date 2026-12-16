package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.withDraftWorkspace
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshPromptImage
import android.util.Base64
import java.io.File
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshMcpServerView
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshJobOutputFrame
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * [AgentChatBackend] implementation for DeepSeek Harness (`@deepseek-ai/dsh`, `dsh web`),
 * delegating runtime lifecycle, official DeepSeek Account OAuth sign-in (WeChat / Phone /
 * Password without external API key), RPC/Mux streaming, and session management to
 * [DshBackendService].
 */
class DshChatBackend(
    context: Context,
    parentScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val store: ChatSessionStore? = null,
    private val onCurrentConversationChanged: (Conversation?) -> Unit = {}
) : AgentChatBackend, AgentChatOptionsBackend {

    private val scope: CoroutineScope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[kotlinx.coroutines.Job]) + Dispatchers.IO
    )

    @Volatile
    private var attached = false

    private val app = context.applicationContext
    val service = DshBackendService(app, scope)

    init {
        // Serialize the display publication with UI attach/detach. An IO
        // callback must not restore DSH after the user selects another Agent.
        scope.launch(Dispatchers.Main.immediate) {
            service.currentConversation.collect { conv ->
                if (attached && conv != null) {
                    onCurrentConversationChanged(conv)
                }
            }
        }
    }
    val accountManager: DshAccountManager get() = service.accountManager
    val runtimeStatus: StateFlow<DshLocalRuntime.Status> get() = service.runtimeStatus
    val accountState: StateFlow<DshAccountManager.State> get() = service.accountState
    val pendingApprovals: StateFlow<List<DshApprovalRequest>> get() = service.pendingApprovals
    val pendingQuestions: StateFlow<List<DshUserQuestionRequest>> get() = service.pendingQuestions
    val connected: StateFlow<Boolean> get() = service.connected
    val modelCatalog: StateFlow<DshModelCatalog> get() = service.modelCatalog
    val reasoningEffort: StateFlow<String> get() = service.reasoningEffort
    val remoteBaseUrl: StateFlow<String> get() = service.preferences.remoteBaseUrl
    val remoteHostHeader: StateFlow<String> get() = service.preferences.remoteHostHeader
    val mcpServers: StateFlow<List<DshMcpServerView>> get() = service.mcpServers
    val runtimeSkills: StateFlow<List<DshSkillInfo>> get() = service.runtimeSkills
    val pluginInstallRequestId: StateFlow<String?> get() = service.pluginInstallRequestId
    val slashCommands: StateFlow<List<SlashCommandItem>> get() = service.slashCommands
    val queuedMessages: StateFlow<List<QueuedMessage>> get() = service.queuedMessages
    val permissionPresets: StateFlow<List<DshPermissionPreset>> get() = service.permissionPresets
    val activePermissionPreset: StateFlow<String> get() = service.activePermissionPreset
    val defaultPermissionPreset: StateFlow<String> get() = service.defaultPermissionPreset

    suspend fun setDefaultPermissionPreset(preset: String): Result<Unit> =
        service.setDefaultPermissionPreset(preset)
    val agentPresets: StateFlow<List<DshAgentPreset>> get() = service.agentPresets
    val activeAgentPreset: StateFlow<String> get() = service.activeAgentPreset
    val planModeActive: StateFlow<Boolean> get() = service.planModeActive
    val actionCards: StateFlow<List<DshActionCard>> get() = service.actionCards
    val goalState: StateFlow<DshGoalState?> get() = service.goalState
    val agentTeamState: StateFlow<DshAgentTeamState?> get() = service.agentTeamState
    val backgroundJobs: StateFlow<List<DshBackgroundJob>> get() = service.backgroundJobs
    val schedules: StateFlow<List<DshScheduleEntry>> get() = service.schedules
    val accountAlert: StateFlow<DshAccountAlert?> get() = service.accountAlert
    val accountNotifications: StateFlow<List<DshAccountNotification>> get() = service.accountNotifications
    val trajectory: StateFlow<DshTrajectorySnapshot> get() = service.trajectory

    fun close() {
        runCatching { service.mux?.close() }
        service.mux = null
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    override val kind: AgentKind = AgentKind.DSH
    override val conversations: StateFlow<List<Conversation>> get() = service.conversations
    override val currentConversation: StateFlow<Conversation?> get() = service.currentConversation
    override val messages: StateFlow<List<ChatMessage>> get() = service.messages
    override val isStreaming: StateFlow<Boolean> get() = service.isStreaming

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    override val conversationError: StateFlow<String?> get() = service.error
    override val availableModels: StateFlow<List<AiModel>> get() = service.availableModels
    override val selectedModelId: StateFlow<String> get() = service.selectedModelId

    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    override val runState: StateFlow<AgentRunSnapshot> get() = service.runState
    override val contextState: StateFlow<ContextWindowState> get() = service.contextState
    override val sessionUsage: StateFlow<SessionUsageSummary> get() = service.sessionUsage
    val toasts: SharedFlow<String> get() = service.toasts

    fun start(autoInstallIfMissing: Boolean = false, userInitiated: Boolean = true) {
        scope.launch {
            service.connectLocal(autoInstallIfMissing = autoInstallIfMissing, userInitiated = userInitiated)
        }
    }

    fun stop(stopLocalEngine: Boolean = false) {
        scope.launch {
            service.disconnect(stopLocalEngine = stopLocalEngine)
        }
    }

    /** Starts official DeepSeek OAuth login (WeChat / Phone / Password, no external API key). */
    fun startOfficialSignIn(autoInstallIfMissing: Boolean = true) {
        scope.launch {
            service.startOfficialSignIn(autoInstallIfMissing = autoInstallIfMissing)
        }
    }

    fun cancelOfficialSignIn() {
        scope.launch { accountManager.cancelSignIn() }
    }

    fun signOutOfficialAccount() {
        scope.launch { accountManager.signOut() }
    }

    fun refreshAccountInfo() {
        scope.launch {
            service.onAppForegrounded()
        }
    }

    suspend fun refreshBalance() {
        service.accountManager.refreshBalanceOnly()
    }

    fun setManualApiKey(apiKey: String, onDone: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = accountManager.setApiKey(apiKey)
            if (result.isSuccess) service.refreshCatalogAndSessions()
            onDone(result)
        }
    }

    fun clearManualApiKey(onDone: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = accountManager.clearApiKey()
            if (result.isSuccess) service.refreshCatalogAndSessions()
            onDone(result)
        }
    }

    fun installLocalEngine() {
        scope.launch {
            service.installLocalEngine()
        }
    }

    fun restartLocalEngine() {
        scope.launch {
            service.restartLocalEngine()
        }
    }

    fun webConsoleSession(): DshWebConsoleSession? = service.webConsoleSession()

    suspend fun restartForConsole(previous: DshWebConsoleSession): DshWebConsoleSession? =
        scope.async {
            if (previous.isRemote || !previous.isCurrent()) return@async null
            if (service.restartLocalEngine().isFailure || previous.isCurrent()) return@async null
            webConsoleSession()?.takeIf { !it.isRemote && it.runtimeId == previous.runtimeId }
        }.await()

    fun probeLocalEngine() {
        scope.launch {
            service.probeLocalEngine()
        }
    }

    fun refreshSlashCommands() {
        scope.launch {
            service.refreshSlashCommandsAndSkills()
        }
    }

    suspend fun listPluginBundles(): Result<List<DshPluginBundle>> = service.listPluginBundles()

    suspend fun listPluginEntries(): Result<List<DshPluginEntry>> = service.listPluginEntries()

    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): Result<DshPluginOperationResult> =
        service.setPluginEntryEnabled(entryId, enabled)

    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): Result<DshPluginOperationResult> =
        service.setPluginBundleEnabled(name, enabled)

    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null
    ): Result<DshPluginOperationResult> = service.installPluginBundle(spec, enabled, registry)

    suspend fun cancelPluginInstall(): Result<Unit> = service.cancelPluginInstall()

    suspend fun removePluginBundle(name: String): Result<DshPluginOperationResult> =
        service.removePluginBundle(name)

    suspend fun updatePluginBundle(name: String, version: String): Result<DshPluginOperationResult> =
        service.updatePluginBundle(name, version)

    suspend fun pluginRegistries(): Result<DshPluginRegistries> = service.pluginRegistries()

    suspend fun listMarketIndexes(): Result<List<DshMarketIndexSummary>> = service.listMarketIndexes()

    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): Result<List<DshMarketPlugin>> = service.searchMarket(url, text, offset, limit)

    suspend fun describeSettings(): Result<List<DshSettingsNamespace>> = service.describeSettings()

    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): Result<DshSettingsNamespace> = service.mutateSettings(ns, ops, expectedRevision)

    suspend fun listProviders(): Result<List<DshProviderInfo>> = service.listProviders()

    suspend fun listConfigurableProviders(): Result<List<DshConfigurableProvider>> =
        service.listConfigurableProviders()

    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): Result<List<DshDiscoveredModel>> = service.discoverModels(
        settingsNs = settingsNs,
        provider = provider,
        baseURL = baseURL,
        api = api,
        apiKey = apiKey
    )

    suspend fun describeCredentials(refs: List<String>): Result<Map<String, DshCredentialInfo>> =
        service.describeCredentials(refs)

    suspend fun setCredential(ref: String, value: String): Result<Unit> =
        service.setCredential(ref, value)

    suspend fun unsetCredential(ref: String): Result<Unit> =
        service.unsetCredential(ref)

    suspend fun editGoal(objective: String): Result<DshGoalState?> = service.editGoal(objective)
    suspend fun pauseGoal(): Result<DshGoalState?> = service.pauseGoal()
    suspend fun resumeGoal(): Result<DshGoalState?> = service.resumeGoal()
    suspend fun clearGoal(): Result<Unit> = service.clearGoal()
    suspend fun setAgentTeamEnabled(enabled: Boolean): Result<Unit> = service.setAgentTeamEnabled(enabled)
    fun followJobOutput(jobId: String, from: Long? = null): Flow<DshJobOutputFrame>? = service.followJobOutput(jobId, from)
    suspend fun killJob(jobId: String): Result<String> = service.killJob(jobId)
    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>>? = service.watchConnectorAccounts()
    suspend fun startConnectorOperation(key: String, operation: String): Result<String> =
        service.startConnectorOperation(key, operation)
    suspend fun cancelConnectorOperation(key: String, id: String): Result<Unit> =
        service.cancelConnectorOperation(key, id)
    suspend fun sessionRefCandidates(query: String): Result<List<DshSessionRefCandidate>> =
        service.sessionRefCandidates(query)

    fun dismissAccountAlert() = service.dismissAccountAlert()

    fun dismissAccountNotification(id: String) = service.dismissAccountNotification(id)

    suspend fun refreshAccountNotifications(): Result<List<DshAccountNotification>> =
        service.refreshAccountNotifications()

    suspend fun refreshSchedules(): Result<List<DshScheduleEntry>> = service.refreshSchedules()

    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): Result<DshScheduleEntry?> = service.createSchedule(title, prompt, timing, targetSessionId)

    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): Result<DshScheduleEntry?> = service.setScheduleActive(id, active, expectedUpdatedAt)

    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null): Result<Unit> =
        service.deleteSchedule(id, expectedUpdatedAt)

    suspend fun runScheduleNow(id: String): Result<Unit> = service.runScheduleNow(id)

    suspend fun deleteInactiveSchedules(): Result<Int> = service.deleteInactiveSchedules()

    suspend fun scheduleHistory(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> =
        service.scheduleHistory(id, limit)

    suspend fun markSessionUnread(sessionId: String): Result<Unit> = service.markSessionUnread(sessionId)

    suspend fun refreshModelCatalog(): Result<DshModelCatalog> = service.refreshModelCatalog()

    suspend fun configuredMcpServers(): Result<Map<String, JsonObject>> = service.configuredMcpServers()

    suspend fun upsertMcpServer(name: String, config: JsonObject): Result<Unit> =
        service.upsertMcpServer(name, config)

    suspend fun removeMcpServer(name: String): Result<Unit> = service.removeMcpServer(name)

    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Result<Unit> =
        service.setMcpServerEnabled(name, enabled)

    suspend fun ensureMemoryMcpAttached(force: Boolean = true): Result<Boolean> =
        service.ensureMemoryMcpAttached(force)

    suspend fun probeMcpServer(name: String): Result<DshMcpProbeResult> = service.probeMcpServer(name)

    suspend fun restartMcpServer(name: String): Result<Unit> = service.restartMcpServer(name)

    suspend fun executeSlashCommand(commandLine: String): Result<JsonElement> =
        service.executeSlashCommand(commandLine)

    fun connectRemote(baseUrlOrLaunchUrl: String, hostHeader: String? = null) {
        scope.launch {
            service.connectRemote(baseUrlOrLaunchUrl, hostHeader)
        }
    }

    fun disconnectRemoteAndUseLocal() {
        scope.launch {
            service.clearRemoteEndpoint()
            service.disconnect(stopLocalEngine = false)
            service.connectLocal(userInitiated = true)
        }
    }

    fun refreshModels() {
        if (remoteBaseUrl.value.isNotBlank()) return onAppForegrounded()
        scope.launch {
            _isRefreshingModels.value = true
            try {
                val wasConnected = service.connected.value
                if (!wasConnected && service.connectLocal(userInitiated = false).isFailure) return@launch
                if (wasConnected || service.availableModels.value.isEmpty()) {
                    service.refreshCatalogAndSessions(coalesce = !wasConnected)
                }
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        combine(
            combine(modelCatalog, reasoningEffort) { a, b -> a to b },
            combine(permissionPresets, activePermissionPreset) { a, b -> a to b },
            combine(agentPresets, activeAgentPreset, service.agentPresetLock, currentConversation) { presets, active, lock, chat ->
                dshAgentPresetControl(presets, active, lock?.forSession(chat?.id))
            }
        ) { (catalog, selectedEffort), (permPresets, activePerm), presetControl ->
            val controls = ArrayList<AgentControl>(3)
            val allModels = catalog.providers.asSequence().flatMap { it.models.asSequence() }
            val spec = allModels.firstOrNull { it.compositeId.equals(modelId, ignoreCase = true) }
                ?: allModels.firstOrNull { it.modelId.equals(modelId, ignoreCase = true) }
                ?: catalog.defaultSelection?.compositeId?.let { defId ->
                    allModels.firstOrNull { it.compositeId.equals(defId, ignoreCase = true) }
                }
            val efforts = spec?.reasoningEfforts.orEmpty()
            if (efforts.size > 1) {
                val active = selectedEffort.takeIf { it in efforts }
                    ?: spec?.defaultReasoningEffort?.takeIf { it in efforts }
                    ?: efforts.firstOrNull()
                controls += AgentControl(
                    id = "reasoning",
                    label = "推理",
                    selectedId = active,
                    choices = efforts.map { effort ->
                        AgentControlChoice(
                            id = effort,
                            label = when (effort.lowercase()) {
                                "off" -> "关闭"
                                "low" -> "低"
                                "medium" -> "中"
                                "high" -> "高"
                                "xhigh", "max" -> "极高"
                                else -> effort.replaceFirstChar { it.uppercase() }
                            }
                        )
                    },
                    category = "thought_level"
                )
            }
            if (permPresets.isNotEmpty()) {
                val active = activePerm.takeIf { id -> permPresets.any { it.id == id } }
                    ?: defaultPermissionPreset.value.takeIf { id -> permPresets.any { it.id == id } }
                    ?: permPresets.firstOrNull { it.id == "workspace-write" }?.id
                    ?: permPresets.firstOrNull()?.id
                controls += AgentControl(
                    id = "permission_preset",
                    label = "权限",
                    selectedId = active,
                    choices = permPresets.map { preset ->
                        AgentControlChoice(
                            id = preset.id,
                            label = permissionPresetLabel(preset),
                            description = preset.description.orEmpty()
                        )
                    },
                    category = "permission"
                )
            }
            presetControl?.let { controls += it }
            controls
        }

    private fun permissionPresetLabel(preset: DshPermissionPreset): String = when (preset.id.lowercase()) {
        "read-only" -> "只读"
        "workspace-write" -> "工作区可写"
        "auto" -> "自动审查（实验）"
        "danger-full-access" -> "完全访问"
        else -> preset.label.ifBlank { preset.id }
    }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        when (optionId) {
            "reasoning" -> scope.launch {
                if (modelId.contains(':')) {
                    service.selectModel(modelId, reasoningEffort = choiceId)
                } else {
                    service.setReasoningEffort(choiceId)
                }
            }
            "permission_preset" -> scope.launch {
                service.setPermissionPreset(choiceId).onFailure { err ->
                    android.util.Log.w("DshChatBackend", "setPermissionPreset($choiceId) failed: ${err.message}")
                }
            }
            "agent_preset" -> scope.launch {
                service.selectAgentPreset(choiceId, conversationId)
            }
        }
    }

    fun respondApproval(eventId: String, allow: Boolean, reason: String? = null) {
        scope.launch {
            service.respondApproval(eventId, allow, reason)
        }
    }

    fun approveAndEnableAutoPreset(eventId: String, sessionId: String, preset: String = "auto") {
        scope.launch {
            service.approveAndSwitchPermissionPreset(eventId, sessionId, preset)
        }
    }

    fun answerQuestion(request: DshUserQuestionRequest, answers: List<DshQuestionAnswer>) {
        scope.launch {
            service.answerQuestion(request, answers)
        }
    }

    fun rejectQuestion(request: DshUserQuestionRequest) {
        scope.launch {
            service.rejectQuestion(request)
        }
    }

    fun sendQueuedNow(id: String) {
        scope.launch {
            service.sendQueuedNow(id)
        }
    }

    fun deleteQueued(id: String) {
        scope.launch {
            service.deleteQueued(id)
        }
    }

    fun exitPlanMode() {
        scope.launch {
            service.exitPlanMode()
        }
    }

    fun actOnActionCard(cardId: String, verb: String, payload: JsonObject? = null) {
        scope.launch {
            service.actOnActionCard(cardId, verb, payload)
        }
    }

    fun regenerate(messageId: String) {
        scope.launch {
            service.regenerateMessage(messageId)
        }
    }

    fun editMessage(messageId: String, onRestored: (String) -> Unit) {
        scope.launch {
            service.editMessage(messageId).onSuccess { restoredText ->
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onRestored(restoredText)
                }
            }
        }
    }

    fun nativeRuntimeId(conversationId: String): String? = service.nativeRuntimeId()

    fun canChangeWorkspace(conversationId: String): Boolean = conversationId.isBlank()

    fun setWorkspaceOfNewChat(path: String) {
        val updated = service.setWorkspaceOfNewChat(path)
        val draft = store?.currentConversation?.value?.takeIf { it.agent == AgentKind.DSH && it.id.isBlank() }
        val normalized = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(app, path).takeIf { it.isNotBlank() }
        if (attached) {
            (updated ?: draft?.copy(
                workspaceUri = normalized?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
                workingDirectory = normalized
            ))?.let(onCurrentConversationChanged)
        }
    }

    override fun selectModel(modelId: String) {
        scope.launch {
            service.selectModel(modelId)
        }
    }

    override fun startNewChat() {
        attached = true
        service.resetForNewChat()
        // A blank chat is a local draft. Create a native session only for an
        // operation that needs it (send/command/upload), not for Agent selection.
        onCurrentConversationChanged(
            Conversation(
                id = "",
                title = "New Chat",
                agent = AgentKind.DSH
            ).withDraftWorkspace(ai.antigem.data.agent.nativeDraftWorkspace(app))
        )
    }

    override fun selectConversation(id: String) {
        attached = true
        service.selectSession(id)
        service.currentConversation.value?.let(onCurrentConversationChanged)
        refreshSlashCommands()
    }

    override fun sendMessageWithReceipt(
        content: String,
        onNotSent: (String) -> Unit,
        onAccepted: (String) -> Unit
    ): Boolean {
        val text = content.trim()
        val atts = store?.attachments?.value.orEmpty()
        if (text.isEmpty() && atts.isEmpty()) return false
        val targetConversationId = store?.currentConversation?.value?.id
            ?: service.currentConversation.value?.id.orEmpty()
        if (store != null && atts.isNotEmpty()) {
            store.attachments.value = emptyList()
        }
        val firstToken = text.substringBefore(' ').substringBefore('\n')
        fun isKnownHostSlash() = firstToken.startsWith("/") && (
            firstToken.equals("/compact", ignoreCase = true) ||
                service.slashCommands.value.any { it.type == "command" && it.command.equals(firstToken, ignoreCase = true) }
            )
        val isLikelyHostSlash = atts.isEmpty() && isKnownHostSlash()
        val optimisticId = if (!isLikelyHostSlash && !service.isStreaming.value) {
            service.stageOptimisticUserMessage(
                sessionId = targetConversationId,
                text = text,
                attachments = atts
            )
        } else null
        scope.launch {
            fun failSend(message: String) {
                optimisticId?.let { service.clearOptimisticUserMessage(it) }
                if (store != null && atts.isNotEmpty() && store.attachments.value.isEmpty()) {
                    store.attachments.value = atts
                }
                service.reportError(message)
                onNotSent(service.currentConversation.value?.id ?: targetConversationId)
            }
            if (!service.connected.value) {
                val conn = service.connectLocal(userInitiated = true)
                if (conn.isFailure) {
                    failSend(conn.exceptionOrNull()?.message ?: "DSH 本地引擎未连接")
                    return@launch
                }
            }
            if (atts.isEmpty() && isKnownHostSlash()) {
                if (text == "/compact" && targetConversationId != service.currentConversation.value?.id) {
                    onNotSent(targetConversationId)
                    return@launch
                }
                service.slashCommandUnavailableReason(text)?.let { reason ->
                    failSend(reason)
                    return@launch
                }
            }
            val sessionId = service.ensureActiveSessionId().getOrElse { err ->
                failSend(err.message ?: "创建 DSH 会话失败")
                return@launch
            }
            val images = atts.filter { it.isImage && !it.reference }.mapNotNull { it.toDshPromptImage() }
            val nonImageFiles = atts.filter { !it.isImage && !it.reference }
            val fileReceiptIds = ArrayList<String>(nonImageFiles.size)
            if (nonImageFiles.isNotEmpty()) {
                for (att in nonImageFiles) {
                    val file = File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(app, att.path))
                    if (!file.isFile) {
                        failSend("无法读取附件：${att.name}")
                        return@launch
                    }
                    val bytes = runCatching { file.readBytes() }.getOrElse { err ->
                        failSend("读取附件失败（${att.name}）：${err.message}")
                        return@launch
                    }
                    val receiptId = service.uploadFile(sessionId, bytes, att.name).getOrElse { err ->
                        failSend("上传附件失败（${att.name}）：${err.message}")
                        return@launch
                    }
                    fileReceiptIds += receiptId
                }
            }
            val refs = ai.antigem.data.files.AttachedFiles.refsOf(atts)
            val wireText = if (refs.isEmpty()) text else listOf(text, ai.antigem.data.files.AttachedFiles.block(refs))
                .filter { it.isNotBlank() }.joinToString("\n\n")
            val isHostSlashCommand = images.isEmpty() && fileReceiptIds.isEmpty() && refs.isEmpty() &&
                isKnownHostSlash()
            if (!isHostSlashCommand) {
                val conv = service.currentConversation.value
                val workspaceUri = conv?.workspaceUri
                val checkpointRuntime = if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) null else service.nativeRuntimeId()
                val checkpointStorage = if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
                    ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
                } else null
                if (checkpointStorage != null && ai.antigem.data.checkpoint.ProjectCheckpoints.mayCheckpoint(workspaceUri, checkpointStorage)) {
                    val afterSeq = service.messages.value.lastOrNull { it.role == ai.antigem.domain.model.MessageRole.USER }?.sequence ?: 0
                    val tempKey = "dsh-pending-${java.util.UUID.randomUUID()}"
                    val checkpoint = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(
                            AgentKind.DSH, sessionId, workspaceUri, tempKey, text, storage = checkpointStorage
                        )
                    }
                    if (checkpoint != null) {
                        service.registerPendingCheckpoint(sessionId, workspaceUri, afterSeq, checkpoint)
                    }
                }
            }
            val result = if (isHostSlashCommand) {
                service.executeSlashCommand(text).map { "cmd-${System.currentTimeMillis()}" }
            } else {
                service.sendMessage(wireText, images = images, fileReceiptIds = fileReceiptIds)
            }
            result.onSuccess { onAccepted(sessionId) }
                .onFailure { err ->
                    failSend(err.message ?: "发送给 DSH 失败")
                }
        }
        return true
    }

    private fun ChatAttachment.toDshPromptImage(): DshPromptImage? {
        if (!isImage) return null
        val encoded = base64?.takeIf { it.isNotBlank() } ?: runCatching {
            val file = File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(app, path))
            if (file.isFile) Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else null
        }.getOrNull() ?: return null
        return DshPromptImage(
            mediaType = mimeType?.takeIf { it.isNotBlank() } ?: "image/png",
            base64Data = encoded,
            name = name.takeIf { it.isNotBlank() }
        )
    }

    override fun checkpointKey(message: ChatMessage): String? =
        message.id.takeIf { it.startsWith("dsh-u-") }

    override fun stopStreaming() {
        scope.launch { service.stopStreaming() }
    }

    override fun detach() {
        attached = false
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> =
        service.loadSessionMessages(conversationId)

    override fun deleteConversation(id: String) {
        setArchived(id, archived = true)
    }

    override fun forkConversation(id: String) {
        scope.launch {
            if (!service.connected.value && service.connectLocal(userInitiated = true).isFailure) return@launch
            service.forkSession(id)
        }
    }

    override fun renameConversation(id: String, title: String) {
        scope.launch {
            service.renameSession(id, title)
        }
    }

    override fun setArchived(id: String, archived: Boolean) {
        scope.launch {
            service.setSessionArchived(id, archived)
        }
    }

    override fun retryConnections() {
        val remote = remoteBaseUrl.value
        if (remote.isNotBlank()) {
            val host = remoteHostHeader.value
            scope.launch {
                if (service.connected.value) service.onAppForegrounded()
                else service.connectRemoteImpl(remote, host, restoreSaved = true)
            }
            return
        }
        scope.launch {
            _isRefreshingModels.value = true
            try {
                service.connectLocal(userInitiated = true)
                service.refreshCatalogAndSessions()
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    override fun onAppForegrounded() {
        scope.launch {
            service.onAppForegrounded()
        }
    }
}
