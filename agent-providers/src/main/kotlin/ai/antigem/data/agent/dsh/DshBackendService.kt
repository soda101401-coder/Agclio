package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AppTitleLanguage
import ai.antigem.data.agent.resolveAppTitleLanguage
import ai.antigem.data.agent.workspaceUri
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshSessionReadState
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshActionCardResult
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshSessionSummary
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import kotlinx.serialization.json.JsonElement
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject

/** A verified origin only. Never export launch tokens, RPC cookies or saved credentials to WebView. */
class DshWebConsoleSession internal constructor(
    val baseUrl: String,
    val isRemote: Boolean,
    internal val runtimeId: String?,
    val isCurrent: () -> Boolean,
    val awaitReplacement: suspend () -> Unit,
)

/**
 * End-to-end backend orchestrator for DeepSeek Harness (DSH):
 * - Local engine install & lifecycle ([DshLocalRuntime])
 * - Launch-token -> Cookie auth & `/api/remote.mux` connection ([DshConnection], [DshMuxClient], [DshRpcClient])
 * - Official DeepSeek Account OAuth sign-in (WeChat / Phone / Password, zero external API key via [DshAccountManager])
 * - Sessions, model catalog/selection, streaming chat transcript, approvals & user questions.
 */
class DshBackendService(
    internal val context: Context,
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val autoConnectLocalChat: Boolean = true,
    val preferences: DshPreferences = DshPreferences(context),
    internal val nativeScheduleOwner: DshNativeChat? = null,
) {
    internal val bootCache = DshBootCache(context)
    val accountManager = DshAccountManager(
        context = context,
        scope = scope,
        onSignedIn = {
            _accountAlert.value = null
            scope.launch {
                refreshCatalogAndSessions()
                refreshSlashCommandsAndSkills()
                refreshSchedules()
                refreshAccountNotifications()
            }
        }
    )
    val runtimeStatus: StateFlow<DshLocalRuntime.Status> = DshLocalRuntime.status
    val accountState: StateFlow<DshAccountManager.State> = accountManager.state

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val transcriptWorker = Dispatchers.IO.limitedParallelism(1)
    internal val connectionTransitions = DshConnectionTransitions()
    internal val catalogRefreshMutex = Mutex()
    internal val sessionControlMutex = Mutex()
    internal val userDisconnected = AtomicBoolean(false)

    internal val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    internal val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    internal val _currentConversation = MutableStateFlow<Conversation?>(null)
    val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    internal val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    internal val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    internal val _modelCatalog = MutableStateFlow(DshModelCatalog())
    val modelCatalog: StateFlow<DshModelCatalog> = _modelCatalog.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    internal val _sessionControls = MutableStateFlow<DshSessionControlState?>(null)
    internal val draftModelId: String get() = modelCatalog.value.dshDraftModelId(preferences.selectedModel.value)
    val selectedModelId: StateFlow<String> = combine(preferences.selectedModel, _currentConversation, _sessionControls, modelCatalog) { preferred, chat, control, catalog ->
        if (chat == null) catalog.dshDraftModelId(preferred)
        else control?.displayedModel(chat.id, catalog.defaultSelection)?.compositeId.orEmpty()
    }.stateIn(scope, SharingStarted.Eagerly, draftModelId)

    val reasoningEffort: StateFlow<String> = combine(preferences.reasoningEffort, _currentConversation, _sessionControls, modelCatalog) { draft, chat, control, catalog ->
        if (chat == null) draft else control?.displayedModel(chat.id, catalog.defaultSelection)?.reasoningEffort.orEmpty()
    }.stateIn(scope, SharingStarted.Eagerly, preferences.reasoningEffort.value)

    internal val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    internal val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    internal val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()
    @Volatile internal var localCompactingSessionId: String? = null

    internal val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    internal val _pendingInteractions = MutableStateFlow(DshPendingInteractions())
    val pendingInteractions = _pendingInteractions.asStateFlow()

    internal val _mcpServers = MutableStateFlow<List<DshMcpServerView>>(emptyList())
    val mcpServers: StateFlow<List<DshMcpServerView>> = _mcpServers.asStateFlow()

    internal val _runtimeSkills = MutableStateFlow<List<DshSkillInfo>>(emptyList())
    val runtimeSkills: StateFlow<List<DshSkillInfo>> = _runtimeSkills.asStateFlow()

    internal val _pluginInstallRequestId = MutableStateFlow<String?>(null)
    /** In-flight native plugin installation for progress, independent of the settings screen. */
    val pluginInstallRequestId: StateFlow<String?> = _pluginInstallRequestId.asStateFlow()
    internal val _pluginDownloadActive = MutableStateFlow(false)
    val pluginDownloadActive: StateFlow<Boolean> = _pluginDownloadActive.asStateFlow()

    internal val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    internal val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    internal val _permissionPresets = MutableStateFlow<List<DshPermissionPreset>>(emptyList())
    val permissionPresets: StateFlow<List<DshPermissionPreset>> = _permissionPresets.asStateFlow()

    internal val _activePermissionPreset = MutableStateFlow(preferences.defaultPermissionPreset.value)
    val activePermissionPreset: StateFlow<String> = _activePermissionPreset.asStateFlow()
    internal val catalogDefaultPermissionPreset = MutableStateFlow("")

    internal val _agentPresets = MutableStateFlow<List<DshAgentPreset>>(emptyList())
    val agentPresets: StateFlow<List<DshAgentPreset>> = _agentPresets.asStateFlow()

    internal val _activeAgentPreset = MutableStateFlow("")
    val activeAgentPreset: StateFlow<String> = _activeAgentPreset.asStateFlow()

    val planModeActive: StateFlow<Boolean> = _sessionControls.map { it?.plan?.active == true }
        .stateIn(scope, SharingStarted.Eagerly, false)

    internal val _actionCards = MutableStateFlow<List<DshActionCard>>(emptyList())
    internal val _goalState = MutableStateFlow<DshGoalState?>(null)
    val goalState: StateFlow<DshGoalState?> = _goalState.asStateFlow()
    internal val _agentTeamState = MutableStateFlow<DshAgentTeamState?>(null)
    val agentTeamState: StateFlow<DshAgentTeamState?> = _agentTeamState.asStateFlow()
    internal val _backgroundJobs = MutableStateFlow<List<DshBackgroundJob>>(emptyList())
    val backgroundJobs: StateFlow<List<DshBackgroundJob>> = _backgroundJobs.asStateFlow()
    internal var jobsWatchJob: Job? = null
    val actionCards: StateFlow<List<DshActionCard>> = _actionCards.asStateFlow()

    internal val _schedules = MutableStateFlow<List<DshScheduleEntry>>(emptyList())
    val schedules: StateFlow<List<DshScheduleEntry>> = _schedules.asStateFlow()

    internal val _accountAlert = MutableStateFlow<DshAccountAlert?>(null)
    val accountAlert: StateFlow<DshAccountAlert?> = _accountAlert.asStateFlow()

    internal val _accountNotifications = MutableStateFlow<List<DshAccountNotification>>(emptyList())
    val accountNotifications: StateFlow<List<DshAccountNotification>> = _accountNotifications.asStateFlow()

    internal val _trajectory = MutableStateFlow(DshTrajectorySnapshot())
    val trajectory: StateFlow<DshTrajectorySnapshot> = _trajectory.asStateFlow()

    internal val dismissedNotificationIds = ConcurrentHashMap.newKeySet<String>()
    internal val sessionReadStates = ConcurrentHashMap<String, DshSessionReadState>()
    internal data class PendingCheckpoint(
        val workspaceUri: String?,
        val afterSeq: Int,
        val summary: ai.antigem.data.checkpoint.CheckpointSummary
    )
    internal val pendingCheckpoints = ConcurrentHashMap<String, ArrayDeque<PendingCheckpoint>>()

    @Volatile
    internal var sessionStatusWatchJob: Job? = null

    internal val runtimeFailures = ai.antigem.data.agent.RuntimeFailureJournal()
    internal val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Volatile
    internal var mux: DshMuxClient? = null

    // A reconnect to the same URL may coalesce false -> true on the connected flow.
    private val consoleGeneration = MutableStateFlow(0L)

    @Volatile
    internal var rpc: DshRpcClient? = null
        set(value) {
            if (field === value) return
            field = value
            consoleGeneration.update { it + 1 }
        }

    @Volatile
    internal var hostEventsJob: Job? = null

    @Volatile
    internal var followJob: Job? = null

    @Volatile
    internal var mcpWatchJob: Job? = null

    internal val agentPresetLock = MutableStateFlow<DshAgentPresetLock?>(null)

    @Volatile
    internal var activeTranscript: DshTranscript? = null
        set(value) {
            field = value
            agentPresetLock.value = value?.agentPresetLock
        }

    @Volatile internal var draftControlIdentity = Any()
    @Volatile internal var stagedPermissionPreset: DshDraftAgentPreset? = null
    @Volatile internal var stagedAgentPreset: DshDraftAgentPreset? = null
    @Volatile internal var pendingWorkspaceCwd: String? = null

    internal val hydratedImagePaths = ConcurrentHashMap<String, String>()
    internal val pendingLocalSentImages = ConcurrentHashMap<String, ArrayDeque<List<DshPromptImage>>>()
    internal val inFlightImageFetches = ConcurrentHashMap.newKeySet<Pair<DshTranscript, String>>()
    internal val preferredLocalizedTitles = ConcurrentHashMap<String, String>()
    internal val autoRenamedRemoteTitles = ConcurrentHashMap<String, String>()
    internal val manuallyRenamedSessions = ConcurrentHashMap.newKeySet<String>()

    internal val lastBalanceRefreshAtMs = AtomicLong(0L)

    @Volatile
    internal var lastFollowRunning: Boolean = false

    internal data class PendingOptimisticMessage(
        val id: String,
        val sessionId: String,
        val message: ChatMessage,
        val baseUserCount: Int
    )

    @Volatile
    internal var pendingOptimisticMessage: PendingOptimisticMessage? = null

    internal val autoRestartLock = Any()
    internal val autoRestartTimestamps = ArrayDeque<Long>()
    internal var autoRestartJob: Job? = null

    @Volatile
    internal var connectedLocalSessionKey: String? = null

    init {
        restoreBootCache()
        scope.launch {
            DshLocalRuntime.status.collect { status ->
                if (DshLocalRuntime.usesRemoteEndpoint(context)) return@collect
                when (status.phase) {
                    DshLocalRuntime.Phase.RUNNING -> {
                        cancelAutoRestart()
                        val currentKey = DshLocalRuntime.selectedSession(context)?.let { localSessionKey(it) } ?: return@collect
                        val sessionChanged = currentKey != connectedLocalSessionKey
                        if (autoConnectLocalChat && (!_connected.value || sessionChanged) && canAutoStartLocal()) {
                            connectLocal(userInitiated = false)
                        }
                    }
                    DshLocalRuntime.Phase.STOPPED, DshLocalRuntime.Phase.ERROR -> {
                        if (_connected.value || rpc != null || mux != null) {
                            disconnect(stopLocalEngine = false)
                        }
                        if (autoConnectLocalChat && status.phase == DshLocalRuntime.Phase.ERROR &&
                            canAutoStartLocal() &&
                            status.installed &&
                            DshLocalRuntime.isAgentEnabled(context)
                        ) {
                            scheduleLocalAutoRestart()
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    val defaultPermissionPreset: StateFlow<String> get() = preferences.defaultPermissionPreset

    internal fun mapSessionSummaries(sessions: List<DshSessionSummary>): List<Conversation> {
        if (sessions.isEmpty()) return emptyList()
        // One locale snapshot for a native list, not a LocaleManager RPC per row.
        val appLang = resolveAppTitleLanguage(context)
        return sessions.map { it.toConversation(appLang) }
    }

    private fun DshSessionSummary.toConversation(appLang: AppTitleLanguage): Conversation {
        val isSubagent = !parentSessionId.isNullOrBlank() || origin == "subagent"
        val resolvedTitle = run {
            val remoteTitle = title?.trim()?.takeIf { it.isNotBlank() }
            val cachedZh = if (!isSubagent && appLang == AppTitleLanguage.ZH_HANS) {
                preferredLocalizedTitles[sessionId]?.takeIf { ai.antigem.data.agent.containsCjk(it) }
            } else null
            when {
                remoteTitle != null && (cachedZh == null || ai.antigem.data.agent.titleMatchesAppLanguage(remoteTitle, appLang)) ->
                    remoteTitle
                cachedZh != null -> cachedZh
                remoteTitle != null -> remoteTitle
                isSubagent -> "DSH 子任务"
                else -> DEFAULT_SESSION_TITLE
            }
        }
        val directory = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, cwd)
        return Conversation(
            id = sessionId,
            title = resolvedTitle,
            sessionId = sessionId,
            createdAt = createdAtMs,
            updatedAt = updatedAtMs,
            isRunning = running,
            agent = AgentKind.DSH,
            archived = archived,
            parentConversationId = parentSessionId,
            subagentRole = if (isSubagent) (title ?: "子任务") else null,
            subagentTypeName = if (isSubagent) "DSH Subagent" else null,
            nestingDepth = if (isSubagent) 1 else 0,
            workspaceUri = workspaceUri(directory),
            workingDirectory = directory.takeIf { it.isNotBlank() }
        )
    }

    // Thin forwarding methods -> extracted same-package implementation files

    // DshBackendConnection.kt
    internal suspend fun connectLocal(autoInstallIfMissing: Boolean = false, userInitiated: Boolean): Result<Unit> =
        connectLocalImpl(autoInstallIfMissing, userInitiated)
    suspend fun connectRemote(
        baseUrlOrLaunchUrl: String,
        hostHeader: String? = null
    ): Result<Unit> =
        connectRemoteImpl(baseUrlOrLaunchUrl, hostHeader)
    suspend fun startOfficialSignIn(autoInstallIfMissing: Boolean = false): Result<Unit> = startOfficialSignInImpl(autoInstallIfMissing)
    suspend fun onAppForegrounded() = onAppForegroundedImpl()
    suspend fun installLocalEngine(): Result<String> = installLocalEngineImpl()
    suspend fun restartLocalEngine(): Result<Unit> = restartLocalEngineImpl()

    fun webConsoleSession(): DshWebConsoleSession? {
        val generation = consoleGeneration.value
        val live = rpc?.connection ?: return null
        val url = live.baseUrl.toHttpUrlOrNull() ?: return null
        val uri = runCatching { java.net.URI(live.baseUrl) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            !uri.rawPath.isNullOrEmpty() || uri.host == null || url.port == 0 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.encodedPath != "/" || url.query != null || url.fragment != null
        ) return null
        val origin = url.toString().removeSuffix("/")
        // A browser cannot reproduce a custom Host header, even on the correct transport.
        val authority = DshConnection.extractAuthority(origin)
        if (!live.authority.equals(authority, ignoreCase = true)) return null
        val remote = preferences.remoteBaseUrl.value.trim().trimEnd('/')
        val remoteHost = preferences.remoteHostHeader.value.trim()
        val isRemote = remote.isNotBlank()
        val local = if (isRemote) null else DshLocalRuntime.selectedSession(context)
        if (isRemote) {
            if (remote != live.baseUrl || (remoteHost.isNotBlank() && remoteHost != live.authority)) return null
            if (!url.isHttps && url.host !in setOf("127.0.0.1", "::1", "localhost")) return null
        } else if (local == null || url.host != "127.0.0.1" || local.port != url.port ||
            local.baseUrl.trimEnd('/') != live.baseUrl || local.authority != live.authority
        ) return null

        fun stillCurrent(): Boolean {
            if (!_connected.value || consoleGeneration.value != generation || rpc?.connection !== live ||
                preferences.remoteBaseUrl.value.trim().trimEnd('/') != remote ||
                preferences.remoteHostHeader.value.trim() != remoteHost
            ) return false
            if (isRemote) return connectedLocalSessionKey == null
            val selected = DshLocalRuntime.selectedSession(context) ?: return false
            return runtimeStatus.value.isRunning && selected == local &&
                localSessionKey(selected) == connectedLocalSessionKey
        }

        if (!stillCurrent()) return null
        return DshWebConsoleSession(origin, isRemote, local?.runtimeId, ::stillCurrent) {
            consoleGeneration.first { it != generation }
        }
    }

    suspend fun probeLocalEngine(): DshLocalRuntime.Status = probeLocalEngineImpl()
    fun clearRemoteEndpoint() = clearRemoteEndpointImpl()
    suspend fun disconnect(stopLocalEngine: Boolean = false) {
        if (!stopLocalEngine) return disconnectImpl(stopLocalEngine = false)
        connectionTransitions.stop { disconnectImpl(stopLocalEngine = true) }
    }

    // DshBackendSessionMessaging.kt
    fun registerPendingCheckpoint(
        sessionId: String,
        workspaceUri: String?,
        afterSeq: Int,
        summary: ai.antigem.data.checkpoint.CheckpointSummary
    ) =
        registerPendingCheckpointImpl(sessionId, workspaceUri, afterSeq, summary)
    fun stageOptimisticUserMessage(
        sessionId: String,
        text: String,
        attachments: List<ai.antigem.domain.model.ChatAttachment>
    ): String =
        stageOptimisticUserMessageImpl(sessionId, text, attachments)
    fun clearOptimisticUserMessage(requestId: String) = clearOptimisticUserMessageImpl(requestId)
    suspend fun refreshCatalogAndSessions(coalesce: Boolean = false) = refreshCatalogAndSessionsImpl(coalesce)
    suspend fun refreshPresets() = refreshPresetsImpl()
    internal suspend fun ensureActiveSessionId(dotProfile: ai.antigem.data.context.DotSessionProfile? = null): Result<String> =
        ensureActiveSessionIdImpl(dotProfile)
    fun setWorkspaceOfNewChat(path: String): Conversation? = setWorkspaceOfNewChatImpl(path)
    suspend fun createAndSelectSession(cwd: String? = null): Result<String> = createAndSelectSessionImpl(cwd)
    fun nativeRuntimeId(): String? = nativeRuntimeIdImpl()
    suspend fun loadSessionMessages(sessionId: String): List<ChatMessage> = loadSessionMessagesImpl(sessionId)
    fun resetForNewChat() = resetForNewChatImpl()
    fun reportError(message: String?) = reportErrorImpl(message)
    fun selectSession(sessionId: String, initialCwd: String? = null) = selectSessionImpl(sessionId, initialCwd)
    suspend fun uploadFile(sessionId: String, bytes: ByteArray, name: String? = null): Result<String> = uploadFileImpl(sessionId, bytes, name)
    suspend fun sendMessage(
        text: String,
        images: List<DshPromptImage> = emptyList(),
        fileReceiptIds: List<String> = emptyList(),
        mode: String = "queue"
    ): Result<String> =
        sendMessageImpl(text, images, fileReceiptIds, mode)
    suspend fun sendQueuedNow(itemId: String): Result<Unit> = sendQueuedNowImpl(itemId)
    suspend fun deleteQueued(itemId: String): Result<Unit> = deleteQueuedImpl(itemId)
    suspend fun setDefaultPermissionPreset(preset: String): Result<Unit> = setDefaultPermissionPresetImpl(preset)
    suspend fun setPermissionPreset(preset: String, conversationId: String?, binding: AgentControlBinding? = null): AgentControlWriteState =
        setPermissionPresetImpl(preset, conversationId, binding)
    internal fun canSelectAgentPreset(sessionId: String?): Boolean =
        sessionId.orEmpty() == _currentConversation.value?.id.orEmpty() && agentPresetLock.value?.forSession(sessionId) == null

    suspend fun selectAgentPreset(presetId: String, sessionId: String? = currentConversation.value?.id, binding: AgentControlBinding? = null): Result<Unit> =
        selectAgentPresetImpl(presetId, sessionId, binding)
    suspend fun actOnActionCard(
        cardId: String,
        verb: String,
        payload: JsonObject? = null
    ): Result<DshActionCardResult> =
        actOnActionCardImpl(cardId, verb, payload)
    suspend fun regenerateMessage(messageId: String): Result<Unit> = regenerateMessageImpl(messageId)
    suspend fun editMessage(sessionId: String, messageId: String): Result<DshMessageEditFork> = editMessageImpl(sessionId, messageId)
    fun stopStreaming(conversationId: String? = currentConversation.value?.id) = stopStreamingImpl(conversationId)
    suspend fun selectModel(
        compositeModelId: String, reasoningEffort: String? = null, conversationId: String? = currentConversation.value?.id,
        binding: AgentControlBinding? = null,
    ): Result<Unit> = selectModelImpl(compositeModelId, reasoningEffort, conversationId, binding)
    suspend fun setReasoningEffort(effort: String, conversationId: String?, expectedModel: String, binding: AgentControlBinding? = null): Result<Unit> =
        setReasoningEffortImpl(effort, conversationId, expectedModel, binding)
    suspend fun respondApproval(eventId: String, allow: Boolean, reason: String? = null): Result<Unit> = respondApprovalImpl(eventId, allow, reason)
    suspend fun approveAndSwitchPermissionPreset(
        eventId: String,
        sessionId: String,
        preset: String = "auto"
    ): Result<Unit> =
        approveAndSwitchPermissionPresetImpl(eventId, sessionId, preset)
    suspend fun answerQuestion(
        request: DshUserQuestionRequest,
        answers: List<DshQuestionAnswer>
    ): Result<Unit> =
        answerQuestionImpl(request, answers)
    suspend fun rejectQuestion(request: DshUserQuestionRequest): Result<Unit> = rejectQuestionImpl(request)
    suspend fun renameSession(sessionId: String, title: String): Result<String> = renameSessionImpl(sessionId, title)
    suspend fun setSessionArchived(sessionId: String, archived: Boolean): Result<Unit> = setSessionArchivedImpl(sessionId, archived)
    suspend fun forkSession(sessionId: String): Result<String> = forkSessionImpl(sessionId)
    suspend fun sessionRefCandidates(query: String): Result<List<DshSessionRefCandidate>> = sessionRefCandidatesImpl(query)
    suspend fun refreshModelCatalog(): Result<DshModelCatalog> = refreshModelCatalogImpl()
    suspend fun markSessionUnread(sessionId: String): Result<Unit> = markSessionUnreadImpl(sessionId)

    // DshBackendExtensions.kt
    suspend fun listPluginBundles(): Result<List<DshPluginBundle>> = listPluginBundlesImpl()
    suspend fun listPluginEntries(): Result<List<DshPluginEntry>> = listPluginEntriesImpl()
    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): Result<DshPluginOperationResult> = setPluginEntryEnabledImpl(entryId, enabled)
    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): Result<DshPluginOperationResult> = setPluginBundleEnabledImpl(name, enabled)
    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null
    ): Result<DshPluginOperationResult> =
        installPluginBundleImpl(spec, enabled, registry)
    suspend fun cancelPluginInstall(): Result<Unit> = cancelPluginInstallImpl()
    suspend fun removePluginBundle(name: String): Result<DshPluginOperationResult> = removePluginBundleImpl(name)
    suspend fun updatePluginBundle(name: String, version: String): Result<DshPluginOperationResult> = updatePluginBundleImpl(name, version)
    suspend fun pluginRegistries(): Result<DshPluginRegistries> = pluginRegistriesImpl()
    suspend fun listMarketIndexes(): Result<List<DshMarketIndexSummary>> = listMarketIndexesImpl()
    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): Result<List<DshMarketPlugin>> =
        searchMarketImpl(url, text, offset, limit)
    suspend fun describeSettings(): Result<List<DshSettingsNamespace>> = describeSettingsImpl()
    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): Result<DshSettingsNamespace> =
        mutateSettingsImpl(ns, ops, expectedRevision)
    suspend fun listProviders(): Result<List<DshProviderInfo>> = listProvidersImpl()
    suspend fun listConfigurableProviders(): Result<List<DshConfigurableProvider>> = listConfigurableProvidersImpl()
    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): Result<List<DshDiscoveredModel>> =
        discoverModelsImpl(settingsNs, provider, baseURL, api, apiKey)
    suspend fun describeCredentials(refs: List<String>): Result<Map<String, DshCredentialInfo>> = describeCredentialsImpl(refs)
    suspend fun setCredential(ref: String, value: String): Result<Unit> = setCredentialImpl(ref, value)
    suspend fun unsetCredential(ref: String): Result<Unit> = unsetCredentialImpl(ref)
    suspend fun editGoal(objective: String): Result<DshGoalState?> = editGoalImpl(objective)
    suspend fun pauseGoal(): Result<DshGoalState?> = pauseGoalImpl()
    suspend fun resumeGoal(): Result<DshGoalState?> = resumeGoalImpl()
    suspend fun clearGoal(): Result<Unit> = clearGoalImpl()
    suspend fun setAgentTeamEnabled(enabled: Boolean): Result<Unit> = setAgentTeamEnabledImpl(enabled)
    fun followJobOutput(jobId: String, from: Long? = null): Flow<DshJobOutputFrame>? = followJobOutputImpl(jobId, from)
    suspend fun killJob(jobId: String): Result<String> = killJobImpl(jobId)
    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>>? = watchConnectorAccountsImpl()
    suspend fun startConnectorOperation(key: String, operation: String): Result<String> = startConnectorOperationImpl(key, operation)
    suspend fun cancelConnectorOperation(key: String, id: String): Result<Unit> = cancelConnectorOperationImpl(key, id)
    suspend fun configuredMcpServers(): Result<Map<String, JsonObject>> = configuredMcpServersImpl()
    suspend fun upsertMcpServer(name: String, config: JsonObject, replaceExisting: Boolean): Result<Unit> =
        upsertMcpServerImpl(name, config, replaceExisting)
    suspend fun renameMcpServer(previousName: String, name: String, config: JsonObject): Result<Unit> =
        renameMcpServerImpl(previousName, name, config)
    suspend fun removeMcpServer(name: String): Result<Unit> = removeMcpServerImpl(name)
    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Result<Unit> = setMcpServerEnabledImpl(name, enabled)
    suspend fun ensureMemoryMcpAttached(force: Boolean = false): Result<Boolean> = ensureMemoryMcpAttachedImpl(force)
    suspend fun ensureWebPreviewMcpAttached(): Result<Boolean> = ensureWebPreviewMcpAttachedImpl()
    suspend fun probeMcpServer(name: String): Result<DshMcpProbeResult> = probeMcpServerImpl(name)
    suspend fun restartMcpServer(name: String): Result<Unit> = restartMcpServerImpl(name)
    suspend fun refreshSlashCommandsAndSkills(sessionId: String? = _currentConversation.value?.sessionId) = refreshSlashCommandsAndSkillsImpl(sessionId)
    internal fun slashCommandUnavailableReason(commandLine: String): String? = slashCommandUnavailableReasonImpl(commandLine)
    suspend fun executeSlashCommand(commandLine: String, expectedId: String? = null): Result<JsonElement> = executeSlashCommandImpl(commandLine, expectedId)
    fun dismissAccountAlert() = dismissAccountAlertImpl()
    fun dismissAccountNotification(id: String) = dismissAccountNotificationImpl(id)
    suspend fun refreshAccountNotifications(): Result<List<DshAccountNotification>> = refreshAccountNotificationsImpl()
    suspend fun refreshSchedules(): Result<List<DshScheduleEntry>> = refreshSchedulesImpl()
    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): Result<DshScheduleEntry?> =
        createScheduleImpl(title, prompt, timing, targetSessionId)
    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): Result<DshScheduleEntry?> =
        setScheduleActiveImpl(id, active, expectedUpdatedAt)
    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null): Result<Unit> = deleteScheduleImpl(id, expectedUpdatedAt)
    suspend fun runScheduleNow(id: String): Result<Unit> = runScheduleNowImpl(id)
    suspend fun deleteInactiveSchedules(): Result<Int> = deleteInactiveSchedulesImpl()
    suspend fun scheduleHistory(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> = scheduleHistoryImpl(id, limit)

    companion object {
        internal const val TAG = "DshBackendService"
        internal const val AUTO_RESTART_WINDOW_MS = 600_000L
        internal val AUTO_RESTART_DELAYS_MS = longArrayOf(5_000L, 15_000L, 45_000L)
        internal const val DEFAULT_SESSION_TITLE = "DeepSeek DSH"
        internal const val MCP_MANAGER_NAMESPACE = "mcp-manager"
        internal val REFRESH_TRIGGER_EVENTS = setOf(
            "api-session/added",
            "api-session/removed",
            "credentials/reference-updated"
        )
        internal val EXTENSION_REFRESH_EVENTS = setOf(
            "plugin-manager/changed",
            "commands/change",
            "agent-preset/selected"
        )
    }
}
