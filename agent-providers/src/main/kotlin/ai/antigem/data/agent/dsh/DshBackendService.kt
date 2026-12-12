package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshSessionReadFrame
import ai.antigem.protocol.dsh.DshSessionReadState
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshActionCardResult
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshHostEvent
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshProtocol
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
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import kotlinx.serialization.json.JsonElement
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.io.IOException

/**
 * End-to-end backend orchestrator for DeepSeek Harness (DSH):
 * - Local engine install & lifecycle ([DshLocalRuntime])
 * - Launch-token -> Cookie auth & `/api/remote.mux` connection ([DshConnection], [DshMuxClient], [DshRpcClient])
 * - Official DeepSeek Account OAuth sign-in (WeChat / Phone / Password, zero external API key via [DshAccountManager])
 * - Sessions, model catalog/selection, streaming chat transcript, approvals & user questions.
 */
class DshBackendService(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    val preferences = DshPreferences(context)
    private val bootCache = DshBootCache(context)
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
    private val transcriptWorker = Dispatchers.IO.limitedParallelism(1)
    private val connectMutex = Mutex()
    private val catalogRefreshMutex = Mutex()
    private val userDisconnected = AtomicBoolean(false)

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _currentConversation = MutableStateFlow<Conversation?>(null)
    val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _modelCatalog = MutableStateFlow(DshModelCatalog())
    val modelCatalog: StateFlow<DshModelCatalog> = _modelCatalog.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow(preferences.selectedModel.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    val reasoningEffort: StateFlow<String> get() = preferences.reasoningEffort

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    private val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()
    @Volatile private var localCompactingSessionId: String? = null

    private val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<DshApprovalRequest>>(emptyList())
    val pendingApprovals: StateFlow<List<DshApprovalRequest>> = _pendingApprovals.asStateFlow()

    private val _pendingQuestions = MutableStateFlow<List<DshUserQuestionRequest>>(emptyList())
    val pendingQuestions: StateFlow<List<DshUserQuestionRequest>> = _pendingQuestions.asStateFlow()

    private val _mcpServers = MutableStateFlow<List<DshMcpServerView>>(emptyList())
    val mcpServers: StateFlow<List<DshMcpServerView>> = _mcpServers.asStateFlow()

    private val _runtimeSkills = MutableStateFlow<List<DshSkillInfo>>(emptyList())
    val runtimeSkills: StateFlow<List<DshSkillInfo>> = _runtimeSkills.asStateFlow()

    private val _pluginInstallRequestId = MutableStateFlow<String?>(null)
    /** In-flight plugin install request ID, used by the UI to offer cancellation. */
    val pluginInstallRequestId: StateFlow<String?> = _pluginInstallRequestId.asStateFlow()

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    private val _permissionPresets = MutableStateFlow<List<DshPermissionPreset>>(emptyList())
    val permissionPresets: StateFlow<List<DshPermissionPreset>> = _permissionPresets.asStateFlow()

    private val _activePermissionPreset = MutableStateFlow(preferences.defaultPermissionPreset.value)
    val activePermissionPreset: StateFlow<String> = _activePermissionPreset.asStateFlow()
    @Volatile private var catalogDefaultPermissionPreset: String = ""

    private fun reasoningEffortLabel(effort: String): String = when (effort.lowercase()) {
        "off" -> "关闭"
        "low" -> "低"
        "medium" -> "中"
        "high" -> "高"
        "xhigh", "max" -> "极高"
        else -> effort
    }

    private fun permissionPresetDisplayLabel(id: String): String = when (id.lowercase()) {
        "read-only" -> "只读"
        "workspace-write" -> "工作区可写"
        "auto" -> "自动允许"
        "danger-full-access" -> "完全访问"
        else -> _permissionPresets.value.firstOrNull { it.id == id }?.label?.takeIf { it.isNotBlank() } ?: id
    }

    private fun resolveValidatedReasoningEffort(
        compositeModelId: String,
        requestedEffort: String?,
        notifyOnAdjust: Boolean
    ): String? {
        val candidate = requestedEffort?.trim()?.takeIf { it.isNotEmpty() }
        val allModels = _modelCatalog.value.providers.asSequence().flatMap { it.models.asSequence() }
        val spec = allModels.firstOrNull { it.compositeId.equals(compositeModelId, ignoreCase = true) }
            ?: allModels.firstOrNull { it.modelId.equals(compositeModelId, ignoreCase = true) }
            ?: return candidate
        val supported = spec.reasoningEfforts
        if (supported.isEmpty()) {
            if (candidate != null) {
                preferences.setReasoningEffort("")
                if (notifyOnAdjust) {
                    _toasts.tryEmit("当前模型不支持推理档位调节，已按模型默认能力运行")
                }
            }
            return null
        }
        if (candidate != null && candidate in supported) return candidate
        val fallback = spec.defaultReasoningEffort?.takeIf { it in supported } ?: supported.first()
        preferences.setReasoningEffort(fallback)
        if (notifyOnAdjust && candidate != null && candidate != fallback) {
            _toasts.tryEmit(
                "当前模型不支持「${reasoningEffortLabel(candidate)}」推理档位，已切换为「${reasoningEffortLabel(fallback)}」"
            )
        }
        return fallback
    }

    private fun resolvePreferredPermissionPreset(
        presets: List<DshPermissionPreset> = _permissionPresets.value
    ): String {
        val saved = preferences.defaultPermissionPreset.value.trim()
        if (saved.isNotEmpty() && (presets.isEmpty() || presets.any { it.id == saved })) return saved
        val catalogDefault = catalogDefaultPermissionPreset.trim()
        if (catalogDefault.isNotEmpty() && (presets.isEmpty() || presets.any { it.id == catalogDefault })) return catalogDefault
        return presets.firstOrNull { it.id == "workspace-write" }?.id
            ?: presets.firstOrNull()?.id.orEmpty()
    }

    private val _agentPresets = MutableStateFlow<List<DshAgentPreset>>(emptyList())
    val agentPresets: StateFlow<List<DshAgentPreset>> = _agentPresets.asStateFlow()

    private val _activeAgentPreset = MutableStateFlow("")
    val activeAgentPreset: StateFlow<String> = _activeAgentPreset.asStateFlow()

    private val _planModeActive = MutableStateFlow(false)
    val planModeActive: StateFlow<Boolean> = _planModeActive.asStateFlow()

    private val _actionCards = MutableStateFlow<List<DshActionCard>>(emptyList())
    private val _goalState = MutableStateFlow<DshGoalState?>(null)
    val goalState: StateFlow<DshGoalState?> = _goalState.asStateFlow()
    private val _agentTeamState = MutableStateFlow<DshAgentTeamState?>(null)
    val agentTeamState: StateFlow<DshAgentTeamState?> = _agentTeamState.asStateFlow()
    private val _backgroundJobs = MutableStateFlow<List<DshBackgroundJob>>(emptyList())
    val backgroundJobs: StateFlow<List<DshBackgroundJob>> = _backgroundJobs.asStateFlow()
    private var jobsWatchJob: Job? = null
    val actionCards: StateFlow<List<DshActionCard>> = _actionCards.asStateFlow()

    private val _schedules = MutableStateFlow<List<DshScheduleEntry>>(emptyList())
    val schedules: StateFlow<List<DshScheduleEntry>> = _schedules.asStateFlow()

    private val _accountAlert = MutableStateFlow<DshAccountAlert?>(null)
    val accountAlert: StateFlow<DshAccountAlert?> = _accountAlert.asStateFlow()

    private val _accountNotifications = MutableStateFlow<List<DshAccountNotification>>(emptyList())
    val accountNotifications: StateFlow<List<DshAccountNotification>> = _accountNotifications.asStateFlow()

    private val _trajectory = MutableStateFlow(DshTrajectorySnapshot())
    val trajectory: StateFlow<DshTrajectorySnapshot> = _trajectory.asStateFlow()

    private val dismissedNotificationIds = ConcurrentHashMap.newKeySet<String>()
    private val sessionReadStates = ConcurrentHashMap<String, DshSessionReadState>()
    private data class PendingCheckpoint(
        val workspaceUri: String?,
        val afterSeq: Int,
        val summary: ai.antigem.data.checkpoint.CheckpointSummary
    )
    private val pendingCheckpoints = ConcurrentHashMap<String, ArrayDeque<PendingCheckpoint>>()

    fun registerPendingCheckpoint(
        sessionId: String,
        workspaceUri: String?,
        afterSeq: Int,
        summary: ai.antigem.data.checkpoint.CheckpointSummary
    ) {
        val queue = pendingCheckpoints.computeIfAbsent(sessionId) { ArrayDeque() }
        synchronized(queue) {
            queue.addLast(PendingCheckpoint(workspaceUri, afterSeq, summary))
            while (queue.size > 16) queue.removeFirst()
        }
    }

    private fun bindPendingCheckpoints(sessionId: String, msgs: List<ChatMessage>) {
        val queue = pendingCheckpoints[sessionId] ?: return
        val toBind = mutableListOf<Pair<PendingCheckpoint, String>>()
        synchronized(queue) {
            while (queue.isNotEmpty()) {
                val head = queue.first()
                val match = msgs.firstOrNull {
                    it.role == MessageRole.USER && (it.sequence ?: 0) > head.afterSeq
                } ?: break
                queue.removeFirst()
                toBind += head to match.id
            }
            if (queue.isEmpty()) pendingCheckpoints.remove(sessionId, queue)
        }
        for ((pending, messageId) in toBind) {
            scope.launch {
                ai.antigem.data.checkpoint.ProjectCheckpoints.bind(pending.workspaceUri, pending.summary, messageId)
            }
        }
    }

    @Volatile
    private var sessionStatusWatchJob: Job? = null

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Volatile
    private var mux: DshMuxClient? = null

    @Volatile
    private var rpc: DshRpcClient? = null

    @Volatile
    private var hostEventsJob: Job? = null

    @Volatile
    private var followJob: Job? = null

    @Volatile
    private var mcpWatchJob: Job? = null

    @Volatile
    private var activeTranscript: DshTranscript? = null

    @Volatile
    private var pendingWorkspaceCwd: String? = null

    private val hydratedImagePaths = ConcurrentHashMap<String, String>()
    private val pendingLocalSentImages = ConcurrentHashMap<String, ArrayDeque<List<DshPromptImage>>>()
    private val inFlightImageFetches = ConcurrentHashMap.newKeySet<String>()

    private data class DshBalanceSnapshot(
        val currency: String,
        val total: Double,
        val recharge: Double,
        val bonus: Double
    )

    private data class RecordedTurnCost(
        val cost: Double?,
        val currency: String,
        val detail: String
    )

    private val turnCostPrefs by lazy {
        context.getSharedPreferences("dsh_turn_costs_v1", Context.MODE_PRIVATE)
    }
    private val turnCostCache = ConcurrentHashMap<String, RecordedTurnCost>()

    private data class PendingTurnBalance(
        val sessionId: String,
        val before: DshBalanceSnapshot,
        val previousAssistantId: String?,
        val previousAssistantSeq: Int?,
        val accountId: String?
    )

    private val pendingTurnBalance = AtomicReference<PendingTurnBalance?>(null)
    private val balanceSettling = AtomicBoolean(false)
    private val balanceTurnEpoch = AtomicLong(0L)

    @Volatile
    private var lastFollowRunning: Boolean = false

    private data class PendingOptimisticMessage(
        val id: String,
        val sessionId: String,
        val message: ChatMessage,
        val baseUserCount: Int
    )

    @Volatile
    private var pendingOptimisticMessage: PendingOptimisticMessage? = null

    fun stageOptimisticUserMessage(
        sessionId: String,
        text: String,
        attachments: List<ai.antigem.domain.model.ChatAttachment>
    ): String {
        val id = "dsh-opt-${java.util.UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val effectiveSessionId = sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
        val currentMsgs = _messages.value
        val baseUserCount = currentMsgs.count { it.role == MessageRole.USER && !it.id.startsWith("dsh-opt-") }
        val msg = ChatMessage(
            id = id,
            conversationId = effectiveSessionId,
            role = MessageRole.USER,
            content = text,
            attachments = attachments,
            createdAt = now
        )
        pendingOptimisticMessage = PendingOptimisticMessage(
            id = id,
            sessionId = effectiveSessionId,
            message = msg,
            baseUserCount = baseUserCount
        )
        _messages.value = currentMsgs.filterNot { it.id.startsWith("dsh-opt-") } + msg
        _isStreaming.value = true
        _runState.value = AgentRunSnapshot(
            conversationId = effectiveSessionId,
            agent = AgentKind.DSH,
            phase = AgentRunPhase.WAITING_MODEL,
            startedAtMs = now,
            updatedAtMs = now
        )
        return id
    }

    fun clearOptimisticUserMessage(optimisticId: String) {
        val current = pendingOptimisticMessage
        if (current != null && current.id == optimisticId) {
            pendingOptimisticMessage = null
        }
        val filtered = _messages.value.filterNot { it.id == optimisticId }
        if (filtered.size != _messages.value.size) {
            _messages.value = filtered
        }
        if (activeTranscript?.isRunning != true) {
            _isStreaming.value = false
            refreshRunState(_currentConversation.value?.id)
        }
    }

    private val autoRestartLock = Any()
    private val autoRestartTimestamps = ArrayDeque<Long>()
    private var autoRestartJob: Job? = null

    private fun currentCacheOrigin(): String {
        val remote = preferences.remoteBaseUrl.value.trim()
        if (remote.isNotBlank()) return "remote:$remote"
        val runtimeId = runCatching {
            ai.antigem.data.local.RuntimeEnvironments.current(context).id
        }.getOrDefault("default")
        return "local:$runtimeId"
    }

    private fun restoreBootCache() {
        val origin = currentCacheOrigin()
        if (_modelCatalog.value.providers.isEmpty()) {
            bootCache.loadModelCatalog(origin)?.let { applyModelCatalog(it, persist = false) }
        }
        if (_permissionPresets.value.isEmpty()) {
            bootCache.loadPermissionPresets(origin)?.let { cached ->
                _permissionPresets.value = cached.presets
                if (!cached.defaultId.isNullOrBlank()) catalogDefaultPermissionPreset = cached.defaultId
                val current = _activePermissionPreset.value
                if (current.isBlank() || cached.presets.none { it.id == current }) {
                    val resolved = resolvePreferredPermissionPreset(cached.presets)
                    if (resolved.isNotBlank()) _activePermissionPreset.value = resolved
                }
            }
        }
        if (_agentPresets.value.isEmpty()) {
            val cachedAgents = bootCache.loadAgentPresets(origin)
            if (cachedAgents.isNotEmpty()) {
                _agentPresets.value = cachedAgents
                if (_activeAgentPreset.value.isBlank()) {
                    cachedAgents.firstOrNull { it.isDefault }?.let { _activeAgentPreset.value = it.id }
                }
            }
        }
        if (_conversations.value.isEmpty()) {
            val cachedSessions = bootCache.loadConversations(origin)
            if (cachedSessions.isNotEmpty()) {
                _conversations.value = cachedSessions
            }
        }
    }

    @Volatile
    private var connectedLocalSessionKey: String? = null

    private fun localSessionKey(session: DshLocalRuntime.RunningSession): String =
        "${session.runtimeId}:${session.port}:${session.launchToken}"

    init {
        restoreBootCache()
        scope.launch {
            DshLocalRuntime.status.collect { status ->
                if (DshLocalRuntime.usesRemoteEndpoint(context)) return@collect
                when (status.phase) {
                    DshLocalRuntime.Phase.RUNNING -> {
                        cancelAutoRestart()
                        val currentKey = DshLocalRuntime.currentSession()?.let(::localSessionKey)
                        val sessionChanged = currentKey != null && currentKey != connectedLocalSessionKey
                        if ((!_connected.value || sessionChanged) && !userDisconnected.get()) {
                            connectLocal(autoInstallIfMissing = false)
                        }
                    }
                    DshLocalRuntime.Phase.STOPPED, DshLocalRuntime.Phase.ERROR -> {
                        if (_connected.value || rpc != null || mux != null) {
                            disconnect(stopLocalEngine = false)
                        }
                        if (status.phase == DshLocalRuntime.Phase.ERROR &&
                            !userDisconnected.get() &&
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

    private fun cancelAutoRestart() {
        synchronized(autoRestartLock) {
            autoRestartJob?.cancel()
            autoRestartJob = null
        }
    }

    private fun nextAutoRestartDelayMs(): Long? = synchronized(autoRestartLock) {
        val now = SystemClock.elapsedRealtime()
        while (autoRestartTimestamps.isNotEmpty() && now - autoRestartTimestamps.first() >= AUTO_RESTART_WINDOW_MS) {
            autoRestartTimestamps.removeFirst()
        }
        val attempt = autoRestartTimestamps.size
        val delayMs = AUTO_RESTART_DELAYS_MS.getOrNull(attempt) ?: return@synchronized null
        autoRestartTimestamps.addLast(now)
        delayMs
    }

    private fun scheduleLocalAutoRestart() {
        val delayMs = synchronized(autoRestartLock) {
            if (autoRestartJob?.isActive == true) return
            nextAutoRestartDelayMs()
        } ?: run {
            Log.w(TAG, "DSH auto-restart budget exhausted within 10m window; waiting for manual or foreground recovery")
            return
        }
        Log.i(TAG, "Local DSH exited unexpectedly; scheduling auto-restart in ${delayMs / 1000}s")
        synchronized(autoRestartLock) {
            autoRestartJob = scope.launch {
                delay(delayMs)
                if (userDisconnected.get() || DshLocalRuntime.usesRemoteEndpoint(context)) return@launch
                if (_connected.value && rpc != null && DshLocalRuntime.currentSession() != null) return@launch
                connectLocal(autoInstallIfMissing = false)
            }
        }
    }

    /**
     * Connects to the on-device `dsh web` engine (starting it if needed, and optionally
     * installing `@deepseek-ai/dsh` if missing), performs launch-token -> Cookie login,
     * establishes `/api/remote.mux`, attaches [accountManager], and loads sessions + models.
     */
    suspend fun connectLocal(autoInstallIfMissing: Boolean = false): Result<Unit> = connectMutex.withLock {
        userDisconnected.set(false)
        val activeSession = DshLocalRuntime.currentSession()
        val activeKey = activeSession?.let(::localSessionKey)
        if (_connected.value && rpc != null && activeKey != null && activeKey == connectedLocalSessionKey) {
            return@withLock Result.success(Unit)
        }
        return@withLock try {
            _error.value = null
            val session = DshLocalRuntime.ensureStarted(context, autoInstallIfMissing = autoInstallIfMissing)
            establishConnection(
                baseUrl = session.baseUrl,
                hostHeader = session.authority,
                launchToken = session.launchToken,
                callbackOrigin = session.callbackOrigin,
                attachLocalMemoryMcp = true
            )
            connectedLocalSessionKey = localSessionKey(session)
            Result.success(Unit)
        } catch (timeout: TimeoutCancellationException) {
            val err = IOException("连接本地 DSH 引擎超时（等待服务就绪超时）", timeout)
            _error.value = err.message
            Result.failure(err)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            _error.value = e.message ?: "连接本地 DSH 引擎失败"
            Result.failure(e)
        }
    }

    /**
     * Connects to a remote `dsh web` endpoint (e.g. via SSH port forwarding) using a
     * launch URL (`http://127.0.0.1:3080/?token=...`) or saved authority cookie.
     */
    suspend fun connectRemote(
        baseUrlOrLaunchUrl: String,
        hostHeader: String? = null
    ): Result<Unit> = connectMutex.withLock {
        return@withLock try {
            _error.value = null
            val parsedLaunch = DshProtocol.parseLaunchUrl(baseUrlOrLaunchUrl)
            val baseUrl = parsedLaunch?.baseUrl ?: baseUrlOrLaunchUrl.trim().trimEnd('/')
            val token = parsedLaunch?.token
            val effectiveHost = hostHeader?.takeIf { it.isNotBlank() }
                ?: parsedLaunch?.authority
                ?: DshConnection.extractAuthority(baseUrl)
            preferences.setRemoteEndpoint(baseUrl, effectiveHost)
            establishConnection(
                baseUrl = baseUrl,
                hostHeader = effectiveHost,
                launchToken = token,
                callbackOrigin = DshProtocol.loopbackCallbackOrigin(baseUrl)
            )
            Result.success(Unit)
        } catch (timeout: TimeoutCancellationException) {
            val err = IOException("连接远程 DSH 引擎超时（等待服务就绪超时）", timeout)
            _error.value = err.message
            Result.failure(err)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            _error.value = e.message ?: "连接远程 DSH 失败"
            Result.failure(e)
        }
    }

    /**
     * One-step entry point for official DeepSeek login (WeChat / Phone / Password):
     * ensures the local engine is running and connected, then starts PKCE OAuth sign-in
     * and opens the browser automatically.
     */
    suspend fun startOfficialSignIn(autoInstallIfMissing: Boolean = false): Result<Unit> {
        val conn = connectLocal(autoInstallIfMissing = autoInstallIfMissing)
        if (conn.isFailure) return Result.failure(conn.exceptionOrNull() ?: IOException("本地引擎启动失败"))
        return accountManager.startSignIn(autoOpenBrowser = false).map { Unit }
    }

    suspend fun refreshCatalogAndSessions(coalesce: Boolean = false) {
        val client = rpc ?: return
        if (coalesce) {
            if (!catalogRefreshMutex.tryLock()) return
        } else {
            catalogRefreshMutex.lock()
        }
        try {
            coroutineScope {
                launch {
                    runCatching {
                        val sessions = client.listSessions()
                        val mapped = applySessionBadges(sessions.map { it.toConversation() })
                        _conversations.value = mapped
                        bootCache.saveConversations(currentCacheOrigin(), mapped)
                    }.onFailure { Log.w(TAG, "listSessions failed: ${it.message}") }
                }
                launch {
                    runCatching {
                        val catalog = client.listModels()
                        applyModelCatalog(catalog)
                    }.onFailure { Log.w(TAG, "listModels failed: ${it.message}") }
                }
                launch {
                    refreshPresets()
                }
            }
        } finally {
            catalogRefreshMutex.unlock()
        }
    }

    suspend fun refreshPresets() {
        val client = rpc ?: return
        coroutineScope {
            launch {
                runCatching {
                    val (presets, catalogDefault) = client.listPermissionPresetsWithDefault()
                    _permissionPresets.value = presets
                    bootCache.savePermissionPresets(currentCacheOrigin(), presets, catalogDefault)
                    if (!catalogDefault.isNullOrBlank()) catalogDefaultPermissionPreset = catalogDefault
                    val current = _activePermissionPreset.value
                    if (current.isBlank() || presets.none { it.id == current }) {
                        val resolved = resolvePreferredPermissionPreset(presets)
                        if (resolved.isNotBlank()) _activePermissionPreset.value = resolved
                    }
                }.onFailure { Log.w(TAG, "permissionPresets/catalog failed: ${it.message}") }
            }
            launch {
                runCatching {
                    val presets = client.listAgentPresets()
                    _agentPresets.value = presets
                    bootCache.saveAgentPresets(currentCacheOrigin(), presets)
                    if (_activeAgentPreset.value.isBlank()) {
                        presets.firstOrNull { it.isDefault }?.let { _activeAgentPreset.value = it.id }
                    }
                }.onFailure { Log.w(TAG, "agentPresets/list failed: ${it.message}") }
            }
        }
    }

    /**
     * Called when the app resumes from the browser or opens the DSH account page:
     * wakes up the mux WebSocket immediately, auto-connects if the local daemon is already
     * running, and pulls fresh `account/getState` + model catalog in parallel.
     */
    suspend fun onAppForegrounded() {
        val remoteMode = DshLocalRuntime.usesRemoteEndpoint(context)
        if (remoteMode) {
            mux?.reconnectNow()
            if (_connected.value && rpc != null) {
                coroutineScope {
                    launch { accountManager.refreshState(forceProfileRefresh = true) }
                    launch { refreshCatalogAndSessions() }
                    launch { refreshSchedules() }
                    launch { refreshAccountNotifications() }
                }
            }
            return
        }
        if (_connected.value && rpc != null && DshLocalRuntime.currentSession() != null) {
            mux?.reconnectNow()
            coroutineScope {
                launch { accountManager.refreshState(forceProfileRefresh = true) }
                launch { refreshCatalogAndSessions() }
                launch { refreshSchedules() }
                launch { refreshAccountNotifications() }
            }
            return
        }
        if (_connected.value || rpc != null || mux != null) {
            disconnect(stopLocalEngine = false)
        }
        val status = probeLocalEngine()
        if (status.isRunning ||
            (status.installed && !userDisconnected.get() && DshLocalRuntime.isAgentEnabled(context))
        ) {
            connectLocal(autoInstallIfMissing = false)
        }
    }

    suspend fun ensureActiveSessionId(): Result<String> = withRpc {
        _currentConversation.value?.id?.takeIf { it.isNotBlank() }
            ?: createAndSelectSession().getOrThrow()
    }

    fun setWorkspaceOfNewChat(path: String): Conversation? {
        val normalized = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, path).takeIf { it.isNotBlank() }
        val conv = _currentConversation.value
        if (conv != null && (_messages.value.isNotEmpty() || conv.id.isNotBlank())) return null
        pendingWorkspaceCwd = normalized
        if (conv == null) return null
        val updated = conv.copy(
            workspaceUri = normalized?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
            workingDirectory = normalized
        )
        _currentConversation.value = updated
        return updated
    }

    private fun resolveRuntimeCwd(rawPath: String?): String? {
        val cleaned = rawPath?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        if (DshLocalRuntime.usesRemoteEndpoint(context)) return cleaned
        val runtime = nativeRuntimeId()?.let { ai.antigem.data.local.RuntimeEnvironments.byId(context, it) }
            ?: ai.antigem.data.local.RuntimeEnvironments.current(context)
        return ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(context, runtime, cleaned)
    }

    suspend fun createAndSelectSession(cwd: String? = null): Result<String> = withRpc { client ->
        val effectiveCwd = resolveRuntimeCwd(
            cwd?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
                ?: pendingWorkspaceCwd
                ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
                    ?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.startsWith("/") }
        )
        val created = client.createSession(cwd = effectiveCwd)
        val desiredModel = _selectedModelId.value
        if (desiredModel.contains(':')) {
            val (provider, model) = desiredModel.split(':', limit = 2)
            val effort = resolveValidatedReasoningEffort(
                compositeModelId = desiredModel,
                requestedEffort = preferences.reasoningEffort.value.takeIf { it.isNotBlank() },
                notifyOnAdjust = true
            )
            runCatching {
                client.selectModel(created.sessionId, provider = provider, model = model, reasoningEffort = effort)
            }.onFailure { Log.w(TAG, "apply initial model $desiredModel failed: ${it.message}") }
        }
        val desiredPerm = _activePermissionPreset.value.trim()
            .ifEmpty { preferences.defaultPermissionPreset.value.trim() }
        if (desiredPerm.isNotEmpty()) {
            runCatching {
                val effective = client.setPermissionPreset(created.sessionId, desiredPerm)
                _activePermissionPreset.value = effective
                if (effective != desiredPerm) {
                    _toasts.tryEmit("受当前项目或宿主策略限制，当前会话权限已调整为「${permissionPresetDisplayLabel(effective)}」")
                }
            }.onFailure { Log.w(TAG, "apply default permission preset $desiredPerm failed: ${it.message}") }
        }
        selectSession(created.sessionId, initialCwd = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, effectiveCwd).takeIf { it.isNotBlank() })
        scope.launch { refreshCatalogAndSessions() }
        created.sessionId
    }

    fun nativeRuntimeId(): String? {
        if (preferences.remoteBaseUrl.value.isNotBlank()) return null
        return DshLocalRuntime.currentSession()?.runtimeId ?: DshLocalRuntime.status.value.runtimeId
    }

    suspend fun loadSessionMessages(sessionId: String): List<ChatMessage> {
        if (_currentConversation.value?.id == sessionId && _messages.value.isNotEmpty()) {
            return _messages.value
        }
        val client = rpc ?: return emptyList()
        val sessionCwd = _conversations.value.firstOrNull { it.id == sessionId }?.workingDirectory
        val transcript = DshTranscript(
            conversationId = sessionId,
            sessionCwd = sessionCwd,
            resolveCachedImagePath = { attId -> resolveHydratedImagePath(sessionId, attId) }
        )
        val handle = runCatching { client.openSessionFollow(sessionId, assistantStream = false, activate = false) }.getOrNull()
            ?: return emptyList()
        try {
            kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                handle.asFlow().collect { frame ->
                    transcript.applyFollowFrame(frame)
                    val frameType = (frame as? kotlinx.serialization.json.JsonObject)?.get("type") as? kotlinx.serialization.json.JsonPrimitive
                    if (frameType?.isString == true && frameType.content == "snapshot") {
                        throw kotlinx.coroutines.CancellationException("snapshot_loaded")
                    }
                }
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            // Expected once initial snapshot frame is applied
        } catch (e: Exception) {
            Log.w(TAG, "loadSessionMessages($sessionId) failed: ${e.message}")
        } finally {
            handle.cancel()
        }
        return enrichMessagesWithTurnCosts(sessionId, transcript.toChatMessages())
    }

    fun resetForNewChat() {
        followJob?.cancel()
        followJob = null
        activeTranscript = null
        pendingWorkspaceCwd = null
        pendingTurnBalance.set(null)
        pendingOptimisticMessage = null
        _currentConversation.value = null
        _error.value = null
        _messages.value = emptyList()
        _queuedMessages.value = emptyList()
        _isStreaming.value = false
        _planModeActive.value = false
        _actionCards.value = emptyList()
        _goalState.value = null
        _agentTeamState.value = null
        localCompactingSessionId = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _trajectory.value = DshTrajectorySnapshot()
        _activePermissionPreset.value = resolvePreferredPermissionPreset()
    }

    fun reportError(message: String?) {
        _error.value = message
    }

    fun selectSession(sessionId: String, initialCwd: String? = null) {
        val conv = _conversations.value.firstOrNull { it.id == sessionId }
            ?: Conversation(
                id = sessionId, title = DEFAULT_SESSION_TITLE, sessionId = sessionId, agent = AgentKind.DSH,
                workspaceUri = initialCwd?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
                workingDirectory = initialCwd
            )
        _currentConversation.value = conv.copy(hasUnread = false)
        _error.value = null
        _runState.value = AgentRunSnapshot.IDLE
        val readState = sessionReadStates[sessionId]
        if (readState != null && readState.isUnread) {
            sessionReadStates[sessionId] = readState.copy(readTurn = readState.completedTurn, manualUnread = false)
            refreshConversationBadges()
            scope.launch {
                runCatching { rpc?.markSessionRead(sessionId, readState.completedTurn) }
            }
        }
        startFollowingSession(sessionId)
    }

    suspend fun uploadFile(sessionId: String, bytes: ByteArray, name: String? = null): Result<String> = withRpc { client ->
        client.uploadFile(sessionId = sessionId, bytes = bytes, name = name)
    }

    suspend fun sendMessage(
        text: String,
        images: List<DshPromptImage> = emptyList(),
        fileReceiptIds: List<String> = emptyList(),
        mode: String = "queue"
    ): Result<String> = withRpc { client ->
        _error.value = null
        val sessionId = _currentConversation.value?.id ?: createAndSelectSession().getOrThrow()
        val balanceCapture = captureBeforeTurnBalance(sessionId)
        if (images.isNotEmpty()) {
            val queue = pendingLocalSentImages.getOrPut(sessionId) { ArrayDeque() }
            synchronized(queue) { queue.addLast(images) }
        }
        val reqId = try {
            client.prompt(
                sessionId = sessionId,
                text = text,
                mode = mode,
                images = images,
                fileReceiptIds = fileReceiptIds
            )
        } catch (e: Exception) {
            if (images.isNotEmpty()) {
                pendingLocalSentImages[sessionId]?.let { q -> synchronized(q) { if (q.isNotEmpty()) q.removeLast() } }
            }
            if (balanceCapture != null) pendingTurnBalance.compareAndSet(balanceCapture, null)
            throw e
        }
        val now = System.currentTimeMillis()
        _isStreaming.value = true
        _runState.value = AgentRunSnapshot(
            conversationId = sessionId,
            agent = AgentKind.DSH,
            phase = AgentRunPhase.WAITING_MODEL,
            startedAtMs = now,
            updatedAtMs = now
        )
        reqId
    }.onFailure { e ->
        _error.value = e.message
    }

    suspend fun sendQueuedNow(itemId: String): Result<Unit> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
        client.updateQueue(sessionId = sessionId, itemId = itemId, steer = true)
    }

    suspend fun deleteQueued(itemId: String): Result<Unit> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
        client.updateQueue(sessionId = sessionId, itemId = itemId, remove = true)
    }

    val defaultPermissionPreset: StateFlow<String> get() = preferences.defaultPermissionPreset

    /**
     * Permanently saves the default DSH permission preset in local preferences, syncs it to
     * DSH's official `permission.defaultPreset` host setting when connected, and immediately
     * switches the currently open live session (if any) so the change takes effect right away.
     */
    private suspend fun syncHostDefaultPermissionPreset(client: DshRpcClient, preset: String) {
        if (preset.isBlank()) return
        runCatching {
            val permNs = client.describeSettings().firstOrNull { it.ns == "permission" }
            if (permNs != null) {
                client.mutateSettings(
                    ns = "permission",
                    ops = listOf(DshSettingsOp.Set(listOf("defaultPreset"), JsonPrimitive(preset))),
                    expectedRevision = permNs.revision
                )
            }
        }.onFailure { Log.w(TAG, "sync permission.defaultPreset=$preset failed: ${it.message}") }
    }

    suspend fun setDefaultPermissionPreset(preset: String): Result<Unit> {
        val trimmed = preset.trim()
        preferences.setDefaultPermissionPreset(trimmed)
        val activeSid = _currentConversation.value?.id?.takeIf { it.isNotBlank() }
        if (trimmed.isNotEmpty()) {
            _activePermissionPreset.value = trimmed
        } else if (activeSid == null) {
            _activePermissionPreset.value = resolvePreferredPermissionPreset()
        }
        val client = rpc ?: return Result.success(Unit)
        return runCatching {
            if (trimmed.isNotEmpty()) {
                syncHostDefaultPermissionPreset(client, trimmed)
                if (activeSid != null) {
                    val effective = client.setPermissionPreset(activeSid, trimmed)
                    _activePermissionPreset.value = effective
                    activeTranscript?.setLocalPermissionPreset(effective)
                    if (effective != trimmed) {
                        preferences.setDefaultPermissionPreset(effective)
                        _toasts.tryEmit("受当前项目或宿主策略限制，权限已调整为「${permissionPresetDisplayLabel(effective)}」")
                    }
                }
            }
            Unit
        }.onFailure { err ->
            _toasts.tryEmit("更新默认权限失败：${err.message ?: "未知错误"}")
        }
    }

    suspend fun setPermissionPreset(preset: String): Result<Unit> {
        val trimmed = preset.trim()
        if (trimmed.isEmpty()) return Result.success(Unit)
        preferences.setDefaultPermissionPreset(trimmed)
        _activePermissionPreset.value = trimmed
        val client = rpc ?: return Result.success(Unit)
        val sessionId = _currentConversation.value?.id?.takeIf { it.isNotBlank() }
        if (sessionId == null) {
            // Draft chat: keep local selection without spawning an empty ghost session.
            syncHostDefaultPermissionPreset(client, trimmed)
            return Result.success(Unit)
        }
        return runCatching {
            val effective = client.setPermissionPreset(sessionId = sessionId, preset = trimmed)
            _activePermissionPreset.value = effective
            if (effective != trimmed) {
                preferences.setDefaultPermissionPreset(effective)
                _toasts.tryEmit("受当前项目或宿主策略限制，权限已调整为「${permissionPresetDisplayLabel(effective)}」")
            }
            if (_currentConversation.value?.id == sessionId) {
                activeTranscript?.setLocalPermissionPreset(effective)
            }
            syncHostDefaultPermissionPreset(client, effective)
            Unit
        }.onFailure { err ->
            _toasts.tryEmit("切换权限失败：${err.message ?: "未知错误"}")
        }
    }

    suspend fun selectAgentPreset(presetId: String): Result<Unit> = withRpc { client ->
        val trimmed = presetId.trim()
        if (trimmed.isEmpty()) return@withRpc
        client.selectAgentPreset(trimmed)
        _activeAgentPreset.value = trimmed
        refreshPresets()
    }.onFailure { err ->
        _toasts.tryEmit("切换预设失败：${err.message ?: "未知错误"}")
    }

    /** Leaves DSH plan mode via the official `/plan off` host command. */
    suspend fun exitPlanMode(): Result<Unit> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: return@withRpc
        client.executeCommand(sessionId, "/plan off")
        _planModeActive.value = false
    }

    /** Executes an action card verb (`enable`, `approve`, `dismiss`) and updates local state. */
    suspend fun actOnActionCard(
        cardId: String,
        verb: String,
        payload: JsonObject? = null
    ): Result<DshActionCardResult> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
        val res = client.actOnActionCard(sessionId, cardId, verb, payload)
        if (verb == "dismiss" || res.status == "settled") {
            _actionCards.value = _actionCards.value.filterNot { it.cardId == cardId }
        }
        if (verb == "enable" || verb == "approve") {
            refreshSlashCommandsAndSkills(sessionId)
        }
        res
    }.onFailure { err ->
        _error.value = err.message
    }

    /**
     * Regenerates from [messageId] by forking the session right before the corresponding
     * user turn (`session/fork(sessionId, atSeq)`) and re-sending that prompt.
     */
    suspend fun regenerateMessage(messageId: String): Result<Unit> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
        val msgs = _messages.value
        val targetIdx = msgs.indexOfFirst { it.id == messageId }
        if (targetIdx < 0) throw IllegalStateException("未找到目标消息")
        val userMsg = if (msgs[targetIdx].role == MessageRole.USER) {
            msgs[targetIdx]
        } else {
            msgs.subList(0, targetIdx).lastOrNull { it.role == MessageRole.USER }
                ?: throw IllegalStateException("未找到对应的用户消息")
        }
        val atSeq = ((userMsg.sequence ?: 1) - 1).coerceAtLeast(0)
        val forkedId = client.forkSession(sessionId = sessionId, atSeq = atSeq)
        if (forkedId.isBlank()) throw IllegalStateException("DSH 分叉会话失败")
        refreshCatalogAndSessions()
        selectSession(forkedId)
        val balanceCapture = captureBeforeTurnBalance(forkedId)
        try {
            client.prompt(sessionId = forkedId, text = userMsg.content)
        } catch (e: Exception) {
            if (balanceCapture != null) pendingTurnBalance.compareAndSet(balanceCapture, null)
            throw e
        }
        _isStreaming.value = true
        _runState.value = AgentRunSnapshot(phase = AgentRunPhase.WAITING_MODEL)
    }.onFailure { e ->
        _error.value = e.message
    }

    /**
     * Rewinds to right before [messageId] by forking the session at `seq - 1` and returns
     * the original user text for restoration into the composer.
     */
    suspend fun editMessage(messageId: String): Result<String> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
        val userMsg = _messages.value.firstOrNull { it.id == messageId && it.role == MessageRole.USER }
            ?: throw IllegalStateException("未找到可编辑的用户消息")
        val atSeq = ((userMsg.sequence ?: 1) - 1).coerceAtLeast(0)
        val forkedId = client.forkSession(sessionId = sessionId, atSeq = atSeq)
        if (forkedId.isBlank()) throw IllegalStateException("DSH 回退分叉失败")
        refreshCatalogAndSessions()
        selectSession(forkedId)
        userMsg.content
    }.onFailure { e ->
        _error.value = e.message
    }

    suspend fun stopStreaming() {
        val client = rpc ?: return
        val sessionId = _currentConversation.value?.id ?: return
        runCatching { client.cancelSession(sessionId) }
        activeTranscript?.markInterrupted()
        _isStreaming.value = false
        refreshRunState(sessionId)
    }

    suspend fun selectModel(compositeModelId: String, reasoningEffort: String? = null): Result<Unit> = withRpc { client ->
        val parts = compositeModelId.split(':', limit = 2)
        require(parts.size == 2) { "模型 ID 格式应为 provider:model" }
        val (provider, model) = parts
        val requestedEffort = reasoningEffort ?: preferences.reasoningEffort.value.takeIf { it.isNotBlank() }
        val effectiveEffort = resolveValidatedReasoningEffort(
            compositeModelId = compositeModelId,
            requestedEffort = requestedEffort,
            notifyOnAdjust = true
        )
        preferences.setSelectedModel(compositeModelId)
        if (effectiveEffort != null) {
            preferences.setReasoningEffort(effectiveEffort)
        }
        _selectedModelId.value = compositeModelId

        val sessionId = _currentConversation.value?.id ?: return@withRpc
        client.selectModel(sessionId, provider = provider, model = model, reasoningEffort = effectiveEffort)
    }.onFailure { err ->
        _toasts.tryEmit("切换模型或推理档位失败：${err.message ?: "未知错误"}")
    }

    suspend fun setReasoningEffort(effort: String): Result<Unit> {
        val activeModel = _selectedModelId.value.takeIf { it.contains(':') }
        if (activeModel == null) {
            preferences.setReasoningEffort(effort)
            return Result.success(Unit)
        }
        return selectModel(activeModel, reasoningEffort = effort)
    }

    suspend fun installLocalEngine(): Result<String> {
        _error.value = null
        val forceUpdate = DshLocalRuntime.status.value.installed
        return DshLocalRuntime.install(context, forceUpdate = forceUpdate).onFailure { err ->
            _error.value = err.message ?: "安装 DSH 失败"
        }
    }

    suspend fun restartLocalEngine(): Result<Unit> {
        disconnect(stopLocalEngine = true)
        return connectLocal(autoInstallIfMissing = false)
    }

    suspend fun probeLocalEngine(): DshLocalRuntime.Status = DshLocalRuntime.probe(context)

    fun clearRemoteEndpoint() {
        preferences.setRemoteEndpoint("", "")
    }

    suspend fun respondApproval(eventId: String, allow: Boolean, reason: String? = null): Result<Unit> = withRpc { client ->
        client.respondApproval(
            eventId = eventId,
            decision = if (allow) "allowed-once" else "rejected"
        )
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.eventId == eventId }
        refreshConversationBadges()
    }

    /** Approves the current call once and switches the session permission preset (e.g. `auto`). */
    suspend fun approveAndSwitchPermissionPreset(
        eventId: String,
        sessionId: String,
        preset: String = "auto"
    ): Result<Unit> = withRpc { client ->
        client.respondApproval(eventId = eventId, decision = "allowed-once")
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.eventId == eventId }
        refreshConversationBadges()
        val sid = sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
        if (sid.isNotBlank()) {
            runCatching {
                val effective = client.setPermissionPreset(sid, preset)
                _activePermissionPreset.value = effective
                if (_currentConversation.value?.id == sid) {
                    activeTranscript?.setLocalPermissionPreset(effective)
                }
            }.onFailure { Log.w(TAG, "setPermissionPreset($preset) failed: ${it.message}") }
        }
    }

    suspend fun answerQuestion(
        request: DshUserQuestionRequest,
        answers: List<DshQuestionAnswer>
    ): Result<Unit> = withRpc { client ->
        try {
            client.answerUserQuestionWaterfall(eventId = request.eventId, answers = answers)
        } catch (e: Exception) {
            val sid = request.sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
            val callId = request.waitCallId?.takeIf { it.isNotBlank() } ?: request.callId
            if (sid.isNotBlank() && callId.isNotBlank()) {
                client.answerContinuedUserQuestion(sessionId = sid, callId = callId, answers = answers)
            } else {
                throw e
            }
        }
        _pendingQuestions.value = _pendingQuestions.value.filterNot { it.eventId == request.eventId }
        refreshConversationBadges()
    }

    suspend fun rejectQuestion(request: DshUserQuestionRequest): Result<Unit> = withRpc { client ->
        runCatching { client.rejectUserQuestionWaterfall(eventId = request.eventId) }
        _pendingQuestions.value = _pendingQuestions.value.filterNot { it.eventId == request.eventId }
        refreshConversationBadges()
    }

    suspend fun disconnect(stopLocalEngine: Boolean = false) {
        if (stopLocalEngine) {
            userDisconnected.set(true)
            cancelAutoRestart()
        }
        followJob?.cancel()
        followJob = null
        hostEventsJob?.cancel()
        hostEventsJob = null
        mcpWatchJob?.cancel()
        mcpWatchJob = null
        sessionStatusWatchJob?.cancel()
        sessionStatusWatchJob = null
        sessionReadStates.clear()
        _schedules.value = emptyList()
        _accountAlert.value = null
        _accountNotifications.value = emptyList()
        _trajectory.value = DshTrajectorySnapshot()
        _mcpServers.value = emptyList()
        _runtimeSkills.value = emptyList()
        _pluginInstallRequestId.value = null
        _slashCommands.value = emptyList()
        accountManager.detach()
        connectedLocalSessionKey = null
        mux?.close()
        mux = null
        rpc = null
        activeTranscript = null
        pendingTurnBalance.set(null)
        localCompactingSessionId = null
        _connected.value = false
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _trajectory.value = DshTrajectorySnapshot()
        _pendingApprovals.value = emptyList()
        _pendingQuestions.value = emptyList()
        _queuedMessages.value = emptyList()
        _planModeActive.value = false
        _permissionPresets.value = emptyList()
        _activePermissionPreset.value = preferences.defaultPermissionPreset.value
        _agentPresets.value = emptyList()
        _activeAgentPreset.value = ""
        _planModeActive.value = false
        _actionCards.value = emptyList()
        _goalState.value = null
        _agentTeamState.value = null
        _backgroundJobs.value = emptyList()
        jobsWatchJob?.cancel()
        jobsWatchJob = null
        if (stopLocalEngine) {
            DshLocalRuntime.stop()
        }
    }

    suspend fun renameSession(sessionId: String, title: String): Result<String> = withRpc { client ->
        val updated = client.renameSession(sessionId, title)
        refreshCatalogAndSessions()
        updated
    }

    suspend fun setSessionArchived(sessionId: String, archived: Boolean): Result<Unit> = withRpc { client ->
        if (archived) client.archiveSession(sessionId, stopActivity = true)
        else client.unarchiveSession(sessionId)
        refreshCatalogAndSessions()
    }

    suspend fun forkSession(sessionId: String): Result<String> = withRpc { client ->
        val forkedId = client.forkSession(sessionId)
        refreshCatalogAndSessions()
        if (forkedId.isNotBlank()) selectSession(forkedId)
        forkedId
    }

    // ── Plugins, Market, MCP & Skills (Official DSH RPCs) ───────────────────

    suspend fun listPluginBundles(): Result<List<DshPluginBundle>> = withRpc { it.listPluginBundles() }

    suspend fun listPluginEntries(): Result<List<DshPluginEntry>> = withRpc { it.listPluginEntries() }

    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): Result<DshPluginOperationResult> = withRpc { client ->
        val res = client.setPluginEntryEnabled(entryId, enabled)
        refreshSlashCommandsAndSkills()
        res
    }

    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): Result<DshPluginOperationResult> = withRpc { client ->
        val res = client.setPluginBundleEnabled(name, enabled)
        refreshSlashCommandsAndSkills()
        res
    }

    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null
    ): Result<DshPluginOperationResult> {
        val requestId = java.util.UUID.randomUUID().toString()
        _pluginInstallRequestId.value = requestId
        return withRpc { client ->
            val result = client.installPluginBundle(spec = spec, enabled = enabled, registry = registry, requestId = requestId)
            refreshSlashCommandsAndSkills()
            result
        }.also {
            if (_pluginInstallRequestId.value == requestId) _pluginInstallRequestId.value = null
        }
    }

    suspend fun cancelPluginInstall(): Result<Unit> = withRpc { client ->
        val requestId = _pluginInstallRequestId.value
            ?: throw IllegalStateException("当前没有正在进行的插件安装")
        client.cancelPluginInstall(requestId)
    }

    suspend fun removePluginBundle(name: String): Result<DshPluginOperationResult> = withRpc { client ->
        val res = client.removePluginBundle(name)
        refreshSlashCommandsAndSkills()
        res
    }

    suspend fun updatePluginBundle(name: String, version: String): Result<DshPluginOperationResult> = withRpc { client ->
        val res = client.updatePluginBundle(name, version)
        refreshSlashCommandsAndSkills()
        res
    }

    suspend fun pluginRegistries(): Result<DshPluginRegistries> = withRpc { it.pluginRegistries() }

    suspend fun listMarketIndexes(): Result<List<DshMarketIndexSummary>> = withRpc { it.listMarketIndexes() }

    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): Result<List<DshMarketPlugin>> = withRpc { it.searchMarket(url, text, offset, limit) }

    suspend fun describeSettings(): Result<List<DshSettingsNamespace>> = withRpc { it.describeSettings() }

    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): Result<DshSettingsNamespace> = withRpc { client ->
        client.mutateSettings(ns = ns, ops = ops, expectedRevision = expectedRevision)
        client.describeSettings().firstOrNull { it.ns == ns }
            ?: error("DSH 未返回已更新的设置命名空间。")
    }

    suspend fun listProviders(): Result<List<DshProviderInfo>> = withRpc { it.listProviders() }

    suspend fun listConfigurableProviders(): Result<List<DshConfigurableProvider>> =
        withRpc { it.listConfigurableProviders() }

    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): Result<List<DshDiscoveredModel>> = withRpc { client ->
        client.discoverModels(
            settingsNs = settingsNs,
            provider = provider,
            baseURL = baseURL,
            api = api,
            apiKey = apiKey
        )
    }

    suspend fun describeCredentials(refs: List<String>): Result<Map<String, DshCredentialInfo>> =
        withRpc { it.describeCredentials(refs) }

    suspend fun setCredential(ref: String, value: String): Result<Unit> =
        withRpc { it.setProviderKey(apiKey = value, ref = ref) }

    suspend fun unsetCredential(ref: String): Result<Unit> =
        withRpc { it.clearProviderKey(ref = ref) }

    suspend fun editGoal(objective: String): Result<DshGoalState?> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: error("没有活跃会话")
        val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
        val next = client.goalEdit(sid, cur.id, cur.revision, objective)
        if (next != null) _goalState.value = next
        next
    }

    suspend fun pauseGoal(): Result<DshGoalState?> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: error("没有活跃会话")
        val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
        val next = client.goalPause(sid, cur.id, cur.revision)
        if (next != null) _goalState.value = next
        next
    }

    suspend fun resumeGoal(): Result<DshGoalState?> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: error("没有活跃会话")
        val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
        val next = client.goalResume(sid, cur.id, cur.revision)
        if (next != null) _goalState.value = next
        next
    }

    suspend fun clearGoal(): Result<Unit> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: error("没有活跃会话")
        val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
        client.goalClear(sid, cur.id, cur.revision)
        _goalState.value = null
    }

    suspend fun setAgentTeamEnabled(enabled: Boolean): Result<Unit> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: error("没有活跃会话")
        client.setAgentTeamEnabled(sid, enabled)
        _agentTeamState.value = (_agentTeamState.value ?: DshAgentTeamState()).copy(enabled = enabled)
    }

    fun followJobOutput(jobId: String, from: Long? = null): Flow<DshJobOutputFrame>? {
        val c = rpc ?: return null
        return c.followJobOutput(_currentConversation.value?.id, jobId, from)
    }

    suspend fun killJob(jobId: String): Result<String> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: error("没有活跃会话")
        client.killJob(sid, jobId)
    }

    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>>? = rpc?.watchConnectorAccounts()

    suspend fun startConnectorOperation(key: String, operation: String): Result<String> =
        withRpc { it.startConnectorOperation(key, operation) }

    suspend fun cancelConnectorOperation(key: String, id: String): Result<Unit> =
        withRpc { it.cancelConnectorOperation(key, id) }

    suspend fun sessionRefCandidates(query: String): Result<List<DshSessionRefCandidate>> = withRpc { client ->
        val sid = _currentConversation.value?.id ?: return@withRpc emptyList()
        client.sessionRefCandidates(sid, query)
    }

    suspend fun refreshModelCatalog(): Result<DshModelCatalog> = withRpc { client ->
        val catalog = client.listModels()
        applyModelCatalog(catalog)
        catalog
    }

    suspend fun configuredMcpServers(): Result<Map<String, JsonObject>> = withRpc { client ->
        val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
        val serversObj = ns?.value?.get("servers") as? JsonObject ?: return@withRpc emptyMap()
        serversObj.entries.mapNotNull { (k, v) ->
            (v as? JsonObject)?.let { k to it }
        }.toMap()
    }

    suspend fun upsertMcpServer(name: String, config: JsonObject): Result<Unit> = withRpc { client ->
        val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
            ?: throw IllegalStateException("当前 DSH 引擎未启用 mcp-manager 设置命名空间")
        client.mutateSettings(
            ns = MCP_MANAGER_NAMESPACE,
            ops = listOf(DshSettingsOp.Set(listOf("servers", name), config)),
            expectedRevision = ns.revision
        )
    }

    suspend fun removeMcpServer(name: String): Result<Unit> = withRpc { client ->
        val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
            ?: throw IllegalStateException("当前 DSH 引擎未启用 mcp-manager 设置命名空间")
        client.mutateSettings(
            ns = MCP_MANAGER_NAMESPACE,
            ops = listOf(DshSettingsOp.Unset(listOf("servers", name))),
            expectedRevision = ns.revision
        )
    }

    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Result<Unit> = withRpc { client ->
        val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
            ?: throw IllegalStateException("当前 DSH 引擎未启用 mcp-manager 设置命名空间")
        client.mutateSettings(
            ns = MCP_MANAGER_NAMESPACE,
            ops = listOf(DshSettingsOp.Set(listOf("servers", name, "enabled"), JsonPrimitive(enabled))),
            expectedRevision = ns.revision
        )
    }

    /**
     * Ensures the built-in local Agclio shared memory MCP (`agclio-memory`) is registered in DSH's
     * `mcp-manager` settings. When [force] is false, only attaches if the global auto-attach toggle
     * is enabled and the server is not already configured.
     */
    suspend fun ensureMemoryMcpAttached(force: Boolean = false): Result<Boolean> {
        if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
            return if (force) Result.failure(IllegalStateException("远程模式下不可挂载本机共享记忆 MCP"))
            else Result.success(false)
        }
        return withRpc { client ->
            val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
                ?: throw IllegalStateException("当前 DSH 引擎未启用 mcp-manager 设置命名空间")
            val existingServers = ns.value["servers"] as? JsonObject
            val existing = existingServers?.get(ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME) as? JsonObject
            val existingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
            ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
                context = context,
                agent = AgentKind.DSH,
                runtimeId = DshLocalRuntime.currentSession()?.runtimeId,
                force = force,
                existingPresent = existing != null,
                existingConfig = existing,
                isExistingEnabled = existingEnabled,
                onMissingEndpoint = if (force) ({ throw IllegalStateException("本地共享记忆 MCP 服务当前不可用") }) else null,
                onRemove = { current ->
                    val disabledCfg = JsonObject(current + ("enabled" to JsonPrimitive(false)))
                    client.mutateSettings(
                        ns = MCP_MANAGER_NAMESPACE,
                        ops = listOf(
                            DshSettingsOp.Set(
                                listOf("servers", ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME),
                                disabledCfg,
                            )
                        ),
                        expectedRevision = ns.revision,
                    )
                },
                onUpsert = { endpoint, _ ->
                    val cfg = JsonObject(
                        ai.antigem.data.agent.extensions.memoryMcpConfig(endpoint, AgentKind.DSH) +
                            ("enabled" to JsonPrimitive(true))
                    )
                    client.mutateSettings(
                        ns = MCP_MANAGER_NAMESPACE,
                        ops = listOf(
                            DshSettingsOp.Set(
                                listOf("servers", ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME),
                                cfg,
                            )
                        ),
                        expectedRevision = ns.revision,
                    )
                },
            )
        }
    }

    suspend fun probeMcpServer(name: String): Result<DshMcpProbeResult> = withRpc { client ->
        if (name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
            !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !DshLocalRuntime.usesRemoteEndpoint(context)
        ) {
            runCatching { ensureMemoryMcpAttached(force = false) }
        }
        client.probeMcpServer(name)
    }

    suspend fun restartMcpServer(name: String): Result<Unit> = withRpc { client ->
        if (name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
            !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !DshLocalRuntime.usesRemoteEndpoint(context)
        ) {
            runCatching { ensureMemoryMcpAttached(force = false) }
        }
        client.restartMcpServer(name)
    }

    suspend fun refreshSlashCommandsAndSkills(sessionId: String? = _currentConversation.value?.sessionId) {
        val client = rpc ?: return
        val effectiveSessionId = sessionId?.takeIf { it.isNotBlank() }
            ?: _conversations.value.firstOrNull()?.sessionId
        val hostCommands = runCatching { client.listCommands(effectiveSessionId) }
            .onFailure { Log.w(TAG, "commands/list failed: ${it.message}") }
            .getOrDefault(emptyList())
        val skills = if (!effectiveSessionId.isNullOrBlank()) {
            runCatching { client.listSkills(effectiveSessionId) }
                .onFailure { Log.w(TAG, "skills/list failed: ${it.message}") }
                .getOrDefault(emptyList())
        } else emptyList()
        _runtimeSkills.value = skills

        val items = ArrayList<SlashCommandItem>(hostCommands.size + skills.size)
        val seen = HashSet<String>()
        for (cmd in hostCommands) {
            if (cmd.name.equals("export", ignoreCase = true)) continue
            val key = cmd.name.lowercase()
            if (!seen.add(key)) continue
            items += SlashCommandItem(
                name = cmd.name,
                command = "/${cmd.name}",
                description = cmd.description,
                type = "command",
                argumentHint = cmd.inputHint.orEmpty()
            )
        }
        if (seen.add("compact")) {
            items += SlashCommandItem(
                name = "compact",
                command = "/compact",
                description = context.getString(ai.antigem.core.resources.R.string.slash_compact_description),
                type = "command"
            )
        }
        for (skill in skills) {
            val key = skill.name.lowercase()
            if (!seen.add(key)) continue
            items += SlashCommandItem(
                name = skill.name,
                command = "/${skill.name}",
                description = skill.description.ifBlank { skill.whenToUse.orEmpty() },
                type = "skill",
                path = skill.path.orEmpty()
            )
        }
        _slashCommands.value = items
    }

    internal fun slashCommandUnavailableReason(commandLine: String): String? {
        val command = commandLine.trim().substringBefore(' ').substringBefore('\n')
        if (!command.equals("/compact", ignoreCase = true)) return null
        if (!_currentConversation.value?.sessionId.isNullOrBlank() && _messages.value.isNotEmpty()) return null
        return context.getString(ai.antigem.core.resources.R.string.slash_compact_empty_history)
    }

    suspend fun executeSlashCommand(commandLine: String): Result<JsonElement> = withRpc { client ->
        _error.value = null
        slashCommandUnavailableReason(commandLine)?.let { throw IllegalStateException(it) }
        val sid = _currentConversation.value?.sessionId?.takeIf { it.isNotBlank() }
            ?: createAndSelectSession().getOrThrow()
        val isCompact = commandLine.trim().substringBefore(' ').substringBefore('\n')
            .equals("/compact", ignoreCase = true)
        if (!isCompact) {
            return@withRpc client.executeCommand(sid, commandLine)
        }
        localCompactingSessionId = sid
        refreshRunState(sid)
        updateTelemetry(sid, _messages.value)
        try {
            client.executeCommand(sid, commandLine)
        } finally {
            if (localCompactingSessionId == sid) {
                localCompactingSessionId = null
                refreshRunState(sid)
                updateTelemetry(sid, _messages.value)
            }
        }
    }

    // ── Schedules, Account Alerts/Notifications & Session Read Status ───────

    fun dismissAccountAlert() {
        _accountAlert.value = null
    }

    fun dismissAccountNotification(id: String) {
        dismissedNotificationIds.add(id)
        _accountNotifications.value = _accountNotifications.value.filterNot { it.id == id }
    }

    suspend fun refreshAccountNotifications(): Result<List<DshAccountNotification>> = withRpc { client ->
        val list = client.getAccountNotifications().filterNot { it.id in dismissedNotificationIds }
        _accountNotifications.value = list
        list
    }.onFailure { Log.w(TAG, "account/getNotifications failed: ${it.message}") }

    suspend fun refreshSchedules(): Result<List<DshScheduleEntry>> = withRpc { client ->
        val list = client.listSchedules()
        _schedules.value = list
        list
    }.onFailure { Log.w(TAG, "schedule/catalog failed: ${it.message}") }

    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): Result<DshScheduleEntry?> = withRpc { client ->
        val entry = client.createSchedule(title = title, prompt = prompt, timing = timing, targetSessionId = targetSessionId)
        refreshSchedules()
        entry
    }

    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): Result<DshScheduleEntry?> = withRpc { client ->
        val entry = client.setScheduleActive(id = id, active = active, expectedUpdatedAt = expectedUpdatedAt)
        refreshSchedules()
        entry
    }

    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null): Result<Unit> = withRpc { client ->
        client.deleteSchedule(id = id, expectedUpdatedAt = expectedUpdatedAt)
        refreshSchedules()
    }

    suspend fun runScheduleNow(id: String): Result<Unit> = withRpc { client ->
        client.runScheduleNow(id)
        refreshSchedules()
    }

    suspend fun deleteInactiveSchedules(): Result<Int> = withRpc { client ->
        val count = client.deleteInactiveSchedules()
        refreshSchedules()
        count
    }

    suspend fun scheduleHistory(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> =
        withRpc { it.scheduleHistory(id = id, limit = limit) }

    suspend fun markSessionUnread(sessionId: String): Result<Unit> = withRpc { client ->
        client.markSessionUnread(sessionId)
        val existing = sessionReadStates[sessionId]
        sessionReadStates[sessionId] = (existing ?: DshSessionReadState(sessionId = sessionId)).copy(manualUnread = true)
        refreshConversationBadges()
    }

    private fun startWatchingSessionStatus(rpcClient: DshRpcClient) {
        sessionStatusWatchJob?.cancel()
        sessionStatusWatchJob = scope.launch {
            runCatching {
                rpcClient.followSessionStatus().collect { frame ->
                    when (frame) {
                        is DshSessionReadFrame.Baseline -> {
                            sessionReadStates.clear()
                            frame.items.forEach { sessionReadStates[it.sessionId] = it }
                            refreshConversationBadges()
                        }
                        is DshSessionReadFrame.Changed -> {
                            val st = frame.state
                            sessionReadStates[st.sessionId] = st
                            if (st.sessionId == _currentConversation.value?.id && st.isUnread && !st.manualUnread) {
                                sessionReadStates[st.sessionId] = st.copy(readTurn = st.completedTurn)
                                launch {
                                    runCatching { rpcClient.markSessionRead(st.sessionId, st.completedTurn) }
                                }
                            }
                            refreshConversationBadges()
                        }
                    }
                }
            }.onFailure { e ->
                if (e !is CancellationException) {
                    Log.w(TAG, "sessionStatus/follow unavailable: ${e.message}")
                }
            }
        }
    }

    private fun applySessionBadges(list: List<Conversation>): List<Conversation> {
        val approvalSids = (_pendingApprovals.value.map { it.sessionId } + _pendingQuestions.value.map { it.sessionId })
            .filter { it.isNotBlank() }
            .toSet()
        val currentId = _currentConversation.value?.id
        return list.map { conv ->
            val readState = sessionReadStates[conv.id]
            val unread = readState?.isUnread == true && conv.id != currentId
            val awaiting = conv.id in approvalSids
            if (conv.hasUnread == unread && conv.awaitingApproval == awaiting) conv
            else conv.copy(hasUnread = unread, awaitingApproval = awaiting)
        }
    }

    private fun refreshConversationBadges() {
        val current = _conversations.value
        if (current.isEmpty()) return
        val updated = applySessionBadges(current)
        if (updated != current) {
            _conversations.value = updated
        }
    }

    private fun startWatchingMcpServers(rpcClient: DshRpcClient) {
        mcpWatchJob?.cancel()
        mcpWatchJob = scope.launch {
            runCatching {
                rpcClient.watchMcpServers().collect { servers ->
                    _mcpServers.value = servers
                }
            }.onFailure { e ->
                if (e !is CancellationException) {
                    Log.w(TAG, "mcpManager/watch unavailable: ${e.message}")
                }
            }
        }
    }

    private fun isRecoverableLocalTransportFailure(e: Exception): Boolean {
        if (e is IOException) return true
        val msg = e.message.orEmpty()
        return msg.contains("Failed to connect", ignoreCase = true) ||
            msg.contains("Connection refused", ignoreCase = true) ||
            msg.contains("connection reset", ignoreCase = true) ||
            msg.contains("Broken pipe", ignoreCase = true) ||
            msg.contains("closed", ignoreCase = true) ||
            msg.contains("not connected", ignoreCase = true)
    }

    private suspend fun ensureLocalRpcReady(): DshRpcClient? {
        rpc?.let { existing ->
            if (DshLocalRuntime.usesRemoteEndpoint(context) || DshLocalRuntime.currentSession() != null) {
                return existing
            }
        }
        if (DshLocalRuntime.usesRemoteEndpoint(context) || userDisconnected.get()) return rpc
        if (!DshLocalRuntime.isAgentEnabled(context)) return rpc
        val installed = DshLocalRuntime.status.value.installed || probeLocalEngine().installed
        if (!installed) return null
        connectLocal(autoInstallIfMissing = false)
        return rpc
    }

    private suspend fun <T> withRpc(block: suspend (DshRpcClient) -> T): Result<T> {
        val client = ensureLocalRpcReady() ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return try {
            Result.success(block(client))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (!DshLocalRuntime.usesRemoteEndpoint(context) &&
                !userDisconnected.get() &&
                isRecoverableLocalTransportFailure(e)
            ) {
                val alive = DshLocalRuntime.currentSession() != null && DshLocalRuntime.probe(context).isRunning
                if (!alive) {
                    Log.w(TAG, "Local DSH died during RPC (${e.message}); restarting and retrying once")
                    disconnect(stopLocalEngine = false)
                    val recovered = connectLocal(autoInstallIfMissing = false)
                    val retryClient = rpc
                    if (recovered.isSuccess && retryClient != null) {
                        return try {
                            Result.success(block(retryClient))
                        } catch (retryCancelled: CancellationException) {
                            throw retryCancelled
                        } catch (retryErr: Exception) {
                            Result.failure(retryErr)
                        }
                    }
                }
            }
            Result.failure(e)
        }
    }

    private suspend fun establishConnection(
        baseUrl: String,
        hostHeader: String,
        launchToken: String?,
        callbackOrigin: String?,
        attachLocalMemoryMcp: Boolean = false
    ) {
        disconnect(stopLocalEngine = false)

        val savedCookie = preferences.loadCookie(hostHeader)
        val conn = DshConnection(baseUrl = baseUrl, hostHeader = hostHeader, initialCookie = savedCookie)

        val needLogin = savedCookie == null || conn.checkHealth() != DshConnection.Health.OK
        if (needLogin) {
            if (launchToken.isNullOrBlank()) {
                throw IOException("缺少 DSH launch token 且本地无有效 Cookie，请重新启动或提供带 token 的地址")
            }
            val freshCookie = conn.loginWithLaunchToken(launchToken)
            preferences.saveCookie(freshCookie)
        }

        val muxClient = DshMuxClient(conn, scope)
        muxClient.awaitReady()
        val rpcClient = DshRpcClient(conn, muxClient)

        mux = muxClient
        rpc = rpcClient
        _connected.value = true

        accountManager.attach(rpcClient, callbackOrigin)
        observeHostEvents(muxClient)
        _currentConversation.value?.id?.takeIf { it.isNotBlank() }?.let { activeSessionId ->
            startFollowingSession(activeSessionId)
        }
        // Stage hydration into critical chat state first (sessions, models, presets) and defer
        // secondary streams/metadata (MCP watch, session badges, slash commands, schedules,
        // notifications, memory MCP auto-attach) until after the critical path completes so the
        // single-threaded Node.js host is not saturated by 12+ concurrent startup requests.
        scope.launch {
            refreshCatalogAndSessions(coalesce = true)
            if (rpc !== rpcClient) return@launch
            startWatchingMcpServers(rpcClient)
            startWatchingSessionStatus(rpcClient)
            launch { refreshSlashCommandsAndSkills() }
            launch { refreshSchedules() }
            launch { refreshAccountNotifications() }
            if (attachLocalMemoryMcp) {
                launch { runCatching { ensureMemoryMcpAttached(force = false) } }
            }
        }
    }

    private fun observeHostEvents(muxClient: DshMuxClient) {
        hostEventsJob?.cancel()
        hostEventsJob = scope.launch {
            launch {
                muxClient.pendingWaterfalls.collect { map ->
                    val approvals = ArrayList<DshApprovalRequest>()
                    val questions = ArrayList<DshUserQuestionRequest>()
                    for ((eventId, wf) in map) {
                        val payload = wf.payload as? JsonObject ?: continue
                        when (wf.name) {
                            "approval/request" -> approvals += DshProtocol.decodeApprovalRequest(
                                eventId = eventId,
                                agentId = wf.agentId,
                                payload = payload
                            )
                            "user-questions/request" -> questions += DshProtocol.decodeUserQuestionRequest(
                                eventId = eventId,
                                agentId = wf.agentId,
                                payload = payload
                            )
                        }
                    }
                    _pendingApprovals.value = approvals
                    _pendingQuestions.value = questions
                    refreshConversationBadges()
                    refreshRunState(_currentConversation.value?.id)
                }
            }
            muxClient.hostEvents.collect { ev ->
                if (ev is DshHostEvent.Emit) {
                    if (ev.name in REFRESH_TRIGGER_EVENTS) {
                        launch { refreshCatalogAndSessions(coalesce = true) }
                    }
                    if (ev.name in EXTENSION_REFRESH_EVENTS) {
                        launch {
                            refreshSlashCommandsAndSkills()
                            refreshPresets()
                        }
                    }
                    if (ev.name == "schedule/changed") {
                        launch { refreshSchedules() }
                    }
                    if (ev.name == "deepseek-account/session-expired") {
                        _accountAlert.value = DshAccountAlert(
                            kind = DshAccountAlert.Kind.SESSION_EXPIRED,
                            message = "DeepSeek 官方账号登录已过期，请重新登录后继续对话。"
                        )
                        launch { accountManager.refreshState(forceProfileRefresh = true) }
                    }
                    if (ev.name == "deepseek-account/model-sign-in-required") {
                        _accountAlert.value = DshAccountAlert(
                            kind = DshAccountAlert.Kind.SIGN_IN_REQUIRED,
                            message = "当前选择的官方模型需要先登录 DeepSeek 账号。"
                        )
                    }
                    if (ev.name == "api-session/error") {
                        val args = ev.payload as? JsonArray
                        val errSid = (args?.getOrNull(0) as? JsonPrimitive)?.contentOrNull
                        val errMsg = (args?.getOrNull(1) as? JsonPrimitive)?.contentOrNull
                        if (!errMsg.isNullOrBlank() && (errSid.isNullOrBlank() || errSid == _currentConversation.value?.id)) {
                            _error.value = errMsg
                            if (
                                errMsg.contains("ACCOUNT_QUOTA", ignoreCase = true) ||
                                errMsg.contains("QUOTA", ignoreCase = true) ||
                                errMsg.contains("余额不足") ||
                                errMsg.contains("insufficient", ignoreCase = true)
                            ) {
                                _accountAlert.value = DshAccountAlert(
                                    kind = DshAccountAlert.Kind.QUOTA_EXHAUSTED,
                                    message = errMsg
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshRunState(sessionId: String?) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        val approvalsForSession = _pendingApprovals.value.count { it.sessionId.isBlank() || it.sessionId == sid }
        val questionsForSession = _pendingQuestions.value.count { it.sessionId.isBlank() || it.sessionId == sid }
        val transcript = activeTranscript
        val compactingCommand = localCompactingSessionId == sid
        _runState.value = if (transcript != null) {
            transcript.runSnapshot(
                hasPendingApproval = approvalsForSession > 0,
                hasPendingQuestion = questionsForSession > 0,
                pendingApprovalCount = approvalsForSession,
                pendingInputCount = questionsForSession,
                isCompactingOverride = compactingCommand
            )
        } else {
            val phase = when {
                approvalsForSession > 0 -> AgentRunPhase.WAITING_APPROVAL
                questionsForSession > 0 -> AgentRunPhase.WAITING_INPUT
                compactingCommand -> AgentRunPhase.COMPACTING
                _isStreaming.value -> AgentRunPhase.WAITING_MODEL
                else -> AgentRunPhase.IDLE
            }
            AgentRunSnapshot(
                conversationId = sid,
                agent = AgentKind.DSH,
                phase = phase,
                updatedAtMs = System.currentTimeMillis(),
                pendingApprovalCount = approvalsForSession,
                pendingInputCount = questionsForSession
            )
        }
    }

    private fun startFollowingSession(sessionId: String) {
        pendingTurnBalance.get()?.takeIf { it.sessionId != sessionId }?.let {
            pendingTurnBalance.compareAndSet(it, null)
        }
        followJob?.cancel()
        val sessionCwd = _currentConversation.value?.workingDirectory
            ?: _conversations.value.firstOrNull { it.id == sessionId }?.workingDirectory
        val transcript = DshTranscript(
            conversationId = sessionId,
            sessionCwd = sessionCwd,
            resolveCachedImagePath = { attId -> resolveHydratedImagePath(sessionId, attId) }
        )
        activeTranscript = transcript
        val opt = pendingOptimisticMessage
        if (opt != null && (opt.sessionId.isBlank() || opt.sessionId == sessionId)) {
            val rebound = opt.copy(
                sessionId = sessionId,
                message = opt.message.copy(conversationId = sessionId)
            )
            pendingOptimisticMessage = rebound
            _messages.value = listOf(rebound.message)
        } else {
            pendingOptimisticMessage = null
            _messages.value = emptyList()
        }
        _queuedMessages.value = emptyList()
        _planModeActive.value = false
        localCompactingSessionId = null
        _actionCards.value = emptyList()
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY

        lastFollowRunning = false
        followJob = scope.launch(transcriptWorker) {
            val streamPublisher = AgentCoalescingTask(
                scope = this,
                context = transcriptWorker,
                intervalMs = 50L
            ) {
                publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = false)
            }
            var reconnectBackoffMs = 500L
            try {
                while (true) {
                    val client = rpc ?: break
                    var receivedFrame = false
                    try {
                        val handle = client.openSessionFollow(sessionId)
                        handle.asFlow().collect { frame ->
                            receivedFrame = true
                            reconnectBackoffMs = 500L
                            val frameType = (frame as? JsonObject)
                                ?.get("type")
                                ?.let { (it as? JsonPrimitive)?.contentOrNull }
                            transcript.applyFollowFrame(frame)
                            if (frameType == "assistant-stream") {
                                streamPublisher.schedule()
                            } else {
                                streamPublisher.cancel()
                                publishFollowTranscript(sessionId, transcript, includeHeavyMetadata = true)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w(TAG, "session/follow interrupted for $sessionId: ${e.message}")
                    }
                    streamPublisher.cancel()
                    delay(reconnectBackoffMs)
                    reconnectBackoffMs = if (receivedFrame) 500L else (reconnectBackoffMs * 2).coerceAtMost(8_000L)
                }
            } finally {
                streamPublisher.cancel()
            }
        }
    }

    private fun bindPendingLocalSentImages(sessionId: String, transcript: DshTranscript): Boolean {
        val queue = pendingLocalSentImages[sessionId] ?: return false
        val missing = transcript.missingImageRefs()
        if (missing.isEmpty()) return false
        val batch = synchronized(queue) {
            if (queue.isEmpty()) null else queue.removeFirst()
        } ?: return false
        val targetRefs = missing.takeLast(batch.size)
        val count = minOf(targetRefs.size, batch.size)
        if (count == 0) return false
        val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
        dir.mkdirs()
        var boundAny = false
        for (i in 0 until count) {
            val ref = targetRefs[i]
            val sent = batch[i]
            val bytes = runCatching {
                android.util.Base64.decode(sent.base64Data, android.util.Base64.DEFAULT)
            }.getOrNull() ?: continue
            val ext = when ((ref.mediaType ?: sent.mediaType).lowercase()) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "png"
            }
            val safeId = ref.attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val outFile = File(dir, "$safeId.$ext")
            runCatching {
                outFile.writeBytes(bytes)
                hydratedImagePaths["$sessionId:${ref.attachmentId}"] = outFile.absolutePath
                boundAny = true
            }
        }
        return boundAny
    }

    private fun publishFollowTranscript(
        sessionId: String,
        transcript: DshTranscript,
        includeHeavyMetadata: Boolean
    ) {
        bindPendingLocalSentImages(sessionId, transcript)
        val rawMsgs = transcript.toChatMessages()
        val enrichedMsgs = enrichMessagesWithTurnCosts(sessionId, rawMsgs)
        val pendingOpt = pendingOptimisticMessage
        val msgs = if (pendingOpt != null && (pendingOpt.sessionId.isBlank() || pendingOpt.sessionId == sessionId)) {
            val durableUserCount = enrichedMsgs.count { it.role == MessageRole.USER }
            val echoed = durableUserCount > pendingOpt.baseUserCount
            if (echoed) {
                pendingOptimisticMessage = null
                enrichedMsgs
            } else {
                enrichedMsgs + pendingOpt.message.copy(conversationId = sessionId)
            }
        } else {
            enrichedMsgs
        }
        _messages.value = msgs
        bindPendingCheckpoints(sessionId, enrichedMsgs)
        val nowRunning = transcript.isRunning
        val justFinished = lastFollowRunning && !nowRunning
        if (nowRunning && !lastFollowRunning) balanceTurnEpoch.incrementAndGet()
        lastFollowRunning = nowRunning
        _isStreaming.value = nowRunning || (pendingOptimisticMessage != null)
        if (justFinished) {
            val pending = pendingTurnBalance.get()?.takeIf { it.sessionId == sessionId }
                ?.takeIf { pendingTurnBalance.compareAndSet(it, null) }
            val lastAssistant = rawMsgs.lastOrNull {
                it.id == transcript.lastCompletedTurnAssistantId && !it.isStreaming
            }?.takeIf {
                pending != null && it.id != pending.previousAssistantId &&
                    (pending.previousAssistantSeq == null || (it.sequence ?: -1) > pending.previousAssistantSeq)
            }
            if (balanceSettling.compareAndSet(false, true)) {
                val settlementEpoch = balanceTurnEpoch.get()
                scope.launch {
                    try {
                        settleTurnBalanceCost(sessionId, lastAssistant, pending, settlementEpoch)
                    } finally {
                        balanceSettling.set(false)
                    }
                }
            }
        }
        refreshRunState(sessionId)
        if (!includeHeavyMetadata) return

        _queuedMessages.value = transcript.queuedMessages()
        _planModeActive.value = transcript.isPlanModeActive
        _actionCards.value = transcript.activeActionCards()
        _goalState.value = transcript.currentGoal
        _agentTeamState.value = transcript.currentAgentTeam
        val missingImages = transcript.missingImageRefs()
        if (missingImages.isNotEmpty()) {
            hydrateHistoricalImages(sessionId, missingImages, transcript)
        }
        transcript.currentPermissionPreset?.takeIf { it.isNotBlank() }?.let {
            _activePermissionPreset.value = it
        }
        transcript.currentAgentPreset?.takeIf { it.isNotBlank() }?.let {
            _activeAgentPreset.value = it
        }
        updateTelemetry(sessionId, msgs)
        _trajectory.value = transcript.buildTrajectorySnapshot()
        val updatedTitle = transcript.sessionTitle
        if (updatedTitle != null) {
            _currentConversation.value = _currentConversation.value?.copy(
                title = updatedTitle,
                isRunning = transcript.isRunning
            )
        } else {
            val cur = _currentConversation.value
            if (cur != null && cur.id == sessionId && cur.isRunning != transcript.isRunning) {
                _currentConversation.value = cur.copy(isRunning = transcript.isRunning)
            }
        }
        val list = _conversations.value
        val idx = list.indexOfFirst { it.id == sessionId }
        if (idx >= 0) {
            val existing = list[idx]
            val nextTitle = updatedTitle ?: existing.title
            if (existing.isRunning != transcript.isRunning || existing.title != nextTitle) {
                _conversations.value = list.toMutableList().also {
                    it[idx] = existing.copy(isRunning = transcript.isRunning, title = nextTitle)
                }
            }
        }
    }

    private fun updateTelemetry(sessionId: String, messages: List<ChatMessage>) {
        val usages = messages.mapNotNull { it.tokenUsage }
        val transcript = activeTranscript
        val hostWindow = transcript?.contextWindow
        val hostOccupancy = transcript?.contextOccupancyTokens
        val hostThreshold = transcript?.autoCompactionThresholdTokens
        val isCompacting = (transcript?.isCompacting == true) || (localCompactingSessionId == sessionId)
        val compactionCount = transcript?.contextCompactionCount ?: 0
        val lastCompaction = transcript?.lastContextCompaction
        if (usages.isEmpty() && hostWindow == null && hostOccupancy == null && !isCompacting && compactionCount == 0) return
        val now = System.currentTimeMillis()
        var totalIn = 0L
        var totalOut = 0L
        var totalReason = 0L
        var totalCacheRead = 0L
        var totalCacheWrite = 0L
        var totalDur = 0L
        var totalReq = 0
        var costSum = 0.0
        var hasCost = false
        var costCurrency: String? = null
        for (u in usages) {
            totalIn += u.promptTokens
            totalOut += u.outputTokens
            totalReason += u.reasoningTokens
            totalCacheRead += u.cachedTokens
            totalCacheWrite += u.cacheCreationTokens
            totalDur += u.durationMs
            totalReq += if (u.requestCount > 0) u.requestCount else 1
            u.costUsd?.let { cost ->
                costSum += cost
                hasCost = true
                if (costCurrency == null && !u.costCurrency.isNullOrBlank()) {
                    costCurrency = u.costCurrency
                }
            }
        }
        if (usages.isNotEmpty()) _sessionUsage.value = SessionUsageSummary(
            conversationId = sessionId,
            totalInputTokens = totalIn,
            totalOutputTokens = totalOut,
            totalReasoningTokens = totalReason,
            totalCacheReadTokens = totalCacheRead,
            totalCacheWriteTokens = totalCacheWrite,
            totalRequests = totalReq,
            totalDurationMs = totalDur,
            totalCostUsd = if (hasCost) costSum else null,
            costCurrency = costCurrency,
            source = MetricSource.EXACT,
            updatedAtMs = now
        )
        val latest = usages.lastOrNull()
        val usageUsed = latest?.let {
            (it.promptTokens + it.cachedTokens + it.cacheCreationTokens).takeIf { v -> v > 0 } ?: it.totalTokens
        } ?: 0
        // contextPressure 投影 = 上次采样 + 之后的上下文增减，代表「下一次请求」的占用；
        // 按消息 usage 拼出来的值在压缩或剪枝之后会停在旧数字上，看起来就不准。
        val currentUsed = hostOccupancy ?: usageUsed
        val activeModelId = _selectedModelId.value.takeIf { it.isNotBlank() }
        val catalogMax = _availableModels.value.firstOrNull { it.id == activeModelId }?.nativeMaxTokens
            ?.takeIf { it > 0 }
        val maxCtx = hostWindow ?: catalogMax
        _contextState.value = ContextWindowState(
            currentTokens = if (currentUsed > 0) MetricValue.exact(currentUsed, now) else MetricValue.unknown(),
            maxContextTokens = if (maxCtx != null) MetricValue.exact(maxCtx, now) else MetricValue.unknown(),
            autoCompactionThresholdTokens = if (hostThreshold != null) MetricValue.exact(hostThreshold, now) else MetricValue.unknown(),
            isCompacting = isCompacting,
            compactionCount = compactionCount,
            lastCompaction = lastCompaction,
            modelId = activeModelId,
            updatedAtMs = now
        )
    }

    private fun extractBalanceSnapshot(balance: ai.antigem.protocol.dsh.DshAccountBalance?): DshBalanceSnapshot? {
        if (balance == null) return null
        val all = balance.recharge + balance.bonus
        if (all.isEmpty()) return null
        val primaryCurrency = all.firstOrNull {
            it.currency.equals("CNY", ignoreCase = true) || it.currency.equals("RMB", ignoreCase = true)
        }?.currency?.uppercase(java.util.Locale.US) ?: all.first().currency.uppercase(java.util.Locale.US)
        val recharge = balance.recharge
            .filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
            .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
        val bonus = balance.bonus
            .filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
            .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
        return DshBalanceSnapshot(
            currency = primaryCurrency,
            total = recharge + bonus,
            recharge = recharge,
            bonus = bonus
        )
    }

    private suspend fun captureBeforeTurnBalance(sessionId: String): PendingTurnBalance? {
        balanceTurnEpoch.incrementAndGet()
        val account = accountManager.state.value
        val model = _selectedModelId.value
        // Account wallets do not price external API-key providers or overlapping account turns.
        if (!account.signedIn || (':' in model && model.substringBefore(':') != "deepseek-account") ||
            lastFollowRunning || balanceSettling.get() || pendingTurnBalance.get() != null ||
            _conversations.value.any { it.id != sessionId && it.isRunning }) return null
        // Use the existing snapshot without delaying normal sends. A missing snapshot must be
        // obtained before prompting, never asynchronously after the turn has started.
        val before = extractBalanceSnapshot(account.balance) ?: kotlinx.coroutines.withTimeoutOrNull(1_800L) {
            extractBalanceSnapshot(accountManager.refreshBalanceOnly())
        } ?: return null
        if (_currentConversation.value?.id != sessionId || lastFollowRunning || balanceSettling.get()) return null
        val previous = _messages.value.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming }
        val pending = PendingTurnBalance(sessionId, before, previous?.id, previous?.sequence, account.profile?.id)
        return pending.takeIf { pendingTurnBalance.compareAndSet(null, it) }
    }

    private fun turnCostStorageKey(sessionId: String, msg: ChatMessage): String {
        val turnKey = msg.nativeTurnId?.takeIf { it.isNotBlank() } ?: msg.id
        return "$sessionId::$turnKey"
    }

    private fun loadTurnCost(storageKey: String): RecordedTurnCost? {
        turnCostCache[storageKey]?.let { return it }
        val raw = turnCostPrefs.getString(storageKey, null) ?: return null
        val parts = raw.split('|', limit = 3)
        if (parts.size < 3) return null
        val parsed = RecordedTurnCost(
            cost = parts[0].toDoubleOrNull(),
            currency = parts[1].ifBlank { "CNY" },
            detail = parts[2]
        )
        turnCostCache[storageKey] = parsed
        return parsed
    }

    private fun saveTurnCost(storageKey: String, record: RecordedTurnCost) {
        turnCostCache[storageKey] = record
        val serialized = "${record.cost?.toString().orEmpty()}|${record.currency}|${record.detail}"
        turnCostPrefs.edit().putString(storageKey, serialized).apply()
    }

    private fun formatBalanceValue(amount: Double, currency: String): String = when (currency.uppercase(java.util.Locale.US)) {
        "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.4f", amount)
        "USD" -> String.format(java.util.Locale.US, "$%.4f", amount)
        else -> String.format(java.util.Locale.US, "%.4f %s", amount, currency.uppercase(java.util.Locale.US))
    }

    private fun enrichMessagesWithTurnCosts(sessionId: String, messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.isEmpty()) return messages
        var changed = false
        val enriched = messages.map { msg ->
            if (msg.role != MessageRole.ASSISTANT) return@map msg
            val record = loadTurnCost(turnCostStorageKey(sessionId, msg)) ?: return@map msg
            val baseUsage = msg.tokenUsage ?: ai.antigem.domain.model.TokenUsage()
            if (baseUsage.costUsd == record.cost && baseUsage.costCurrency == record.currency && baseUsage.costDetail == record.detail) {
                return@map msg
            }
            changed = true
            msg.copy(
                tokenUsage = baseUsage.copy(
                    costUsd = record.cost,
                    costCurrency = record.currency,
                    costDetail = record.detail
                )
            )
        }
        return if (changed) enriched else messages
    }

    private suspend fun settleTurnBalanceCost(
        sessionId: String,
        lastAssistant: ChatMessage?,
        pending: PendingTurnBalance?,
        settlementEpoch: Long
    ) {
        var after = extractBalanceSnapshot(accountManager.refreshBalanceOnly())
        val before = pending?.before ?: return
        if (after == null || lastAssistant == null) return
        if (pending.accountId != null && pending.accountId != accountManager.state.value.profile?.id) return
        if (lastAssistant.modelId?.let { ':' in it && it.substringBefore(':') != "deepseek-account" } == true) return
        if (!after.currency.equals(before.currency, ignoreCase = true)) return

        var delta = before.total - after.total
        val hasTokens = (lastAssistant.tokenUsage?.totalTokens ?: 0) > 0
        if (delta <= 0.000001 && hasTokens) {
            delay(1_200L)
            extractBalanceSnapshot(accountManager.refreshBalanceOnly())?.let { refreshed ->
                if (refreshed.currency.equals(before.currency, ignoreCase = true)) {
                    after = refreshed
                    delta = before.total - refreshed.total
                }
            }
        }
        val finalAfter = after ?: return
        // A second turn or another active DSH session makes the wallet delta ambiguous.
        if (balanceTurnEpoch.get() != settlementEpoch || lastFollowRunning || _conversations.value.any { it.id != sessionId && it.isRunning }) return
        if (pending.accountId != null && pending.accountId != accountManager.state.value.profile?.id) return
        val beforeText = formatBalanceValue(before.total, before.currency)
        val afterText = formatBalanceValue(finalAfter.total, finalAfter.currency)
        val record = when {
            finalAfter.total > before.total + 0.00005 -> RecordedTurnCost(
                cost = null,
                currency = finalAfter.currency,
                detail = "余额已变动 ($beforeText → $afterText)"
            )
            delta > 0.00001 -> RecordedTurnCost(
                cost = delta,
                currency = finalAfter.currency,
                detail = "$beforeText → $afterText"
            )
            else -> return
        }
        saveTurnCost(turnCostStorageKey(sessionId, lastAssistant), record)
        if (_currentConversation.value?.id == sessionId) {
            val updated = enrichMessagesWithTurnCosts(sessionId, _messages.value)
            _messages.value = updated
            updateTelemetry(sessionId, updated)
        }
    }

    private fun applyModelCatalog(catalog: DshModelCatalog, persist: Boolean = true) {
        _modelCatalog.value = catalog
        if (persist && catalog.providers.isNotEmpty()) {
            bootCache.saveModelCatalog(currentCacheOrigin(), catalog)
        }
        val models = catalog.providers
            .filter { it.available }
            .flatMap { p ->
                p.models.map { m ->
                    AiModel(
                        id = m.compositeId,
                        displayName = m.displayName,
                        family = ModelFamily.OTHER,
                        supportsThinking = m.reasoningEfforts.any { it != "off" },
                        description = p.name,
                        isDefault = catalog.defaultSelection?.compositeId == m.compositeId,
                        supportsImages = m.supportsImages,
                        nativeMaxTokens = m.contextWindow,
                        nativeMaxOutputTokens = m.maxOutputTokens
                    )
                }
            }
        _availableModels.value = models
        val currentSelected = _selectedModelId.value
        if (currentSelected.isBlank()) {
            val def = catalog.defaultSelection?.compositeId ?: models.firstOrNull()?.id.orEmpty()
            if (def.isNotBlank()) _selectedModelId.value = def
        } else if (!currentSelected.contains(':')) {
            models.firstOrNull {
                it.id.substringAfter(':', it.id).equals(currentSelected, ignoreCase = true)
            }?.let { matched ->
                _selectedModelId.value = matched.id
            }
        }
        if (preferences.reasoningEffort.value.isBlank()) {
            catalog.defaultSelection?.reasoningEffort?.takeIf { it.isNotBlank() }?.let {
                preferences.setReasoningEffort(it)
            }
        }
        if (_selectedModelId.value.isNotBlank()) {
            resolveValidatedReasoningEffort(
                compositeModelId = _selectedModelId.value,
                requestedEffort = preferences.reasoningEffort.value.takeIf { it.isNotBlank() },
                notifyOnAdjust = false
            )
        }
    }

    private fun resolveHydratedImagePath(sessionId: String, attachmentId: String): String? {
        val key = "$sessionId:$attachmentId"
        hydratedImagePaths[key]?.let { path ->
            if (File(path).isFile) return path
        }
        val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
        val safeId = attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val existing = dir.listFiles()?.firstOrNull { it.nameWithoutExtension == safeId && it.isFile }
        if (existing != null) {
            hydratedImagePaths[key] = existing.absolutePath
            return existing.absolutePath
        }
        return null
    }

    private fun hydrateHistoricalImages(
        sessionId: String,
        refs: List<DshTranscript.RemoteImageRef>,
        transcript: DshTranscript
    ) {
        val client = rpc ?: return
        for (ref in refs) {
            val key = "$sessionId:${ref.attachmentId}"
            if (!inFlightImageFetches.add(key)) continue
            scope.launch {
                try {
                    val bytes = client.readAttachment(
                        sessionId = sessionId,
                        attachmentId = ref.attachmentId,
                        mediaType = ref.mediaType,
                        name = ref.name
                    ) ?: return@launch
                    val dir = File(context.cacheDir, "dsh-attachments/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
                    dir.mkdirs()
                    val ext = when (ref.mediaType?.lowercase()) {
                        "image/jpeg", "image/jpg" -> "jpg"
                        "image/webp" -> "webp"
                        "image/gif" -> "gif"
                        else -> "png"
                    }
                    val safeId = ref.attachmentId.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val outFile = File(dir, "$safeId.$ext")
                    outFile.writeBytes(bytes)
                    hydratedImagePaths[key] = outFile.absolutePath
                    if (_currentConversation.value?.id == sessionId) {
                        _messages.value = enrichMessagesWithTurnCosts(sessionId, transcript.toChatMessages())
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "hydrate image ${ref.attachmentId} failed: ${e.message}")
                } finally {
                    inFlightImageFetches.remove(key)
                }
            }
        }
    }

    private fun DshSessionSummary.toConversation(): Conversation {
        val isSubagent = !parentSessionId.isNullOrBlank() || origin == "subagent"
        return Conversation(
            id = sessionId,
            title = title ?: if (isSubagent) "DSH 子任务" else DEFAULT_SESSION_TITLE,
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
            workspaceUri = ai.antigem.data.agent.appWorkspaceUri(context, cwd),
            workingDirectory = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, cwd).takeIf { it.isNotBlank() }
        )
    }


    companion object {
        private const val TAG = "DshBackendService"
        private const val AUTO_RESTART_WINDOW_MS = 600_000L
        private val AUTO_RESTART_DELAYS_MS = longArrayOf(5_000L, 15_000L, 45_000L)
        private const val DEFAULT_SESSION_TITLE = "DeepSeek DSH"
private const val MCP_MANAGER_NAMESPACE = "mcp-manager"
        private val REFRESH_TRIGGER_EVENTS = setOf(
            "api-session/added",
            "api-session/removed",
            "credentials/reference-updated"
        )
        private val EXTENSION_REFRESH_EVENTS = setOf(
            "plugin-manager/changed",
            "commands/change",
            "agent-preset/selected"
        )
    }
}
