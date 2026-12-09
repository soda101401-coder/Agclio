package ai.antigem.data.agent.dsh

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
import ai.antigem.domain.model.ModelFamily
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshHostEvent
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshSessionSummary
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    val accountManager = DshAccountManager(context, scope)
    val runtimeStatus: StateFlow<DshLocalRuntime.Status> = DshLocalRuntime.status
    val accountState: StateFlow<DshAccountManager.State> = accountManager.state

    private val connectMutex = Mutex()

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

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    private val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()

    private val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<DshApprovalRequest>>(emptyList())
    val pendingApprovals: StateFlow<List<DshApprovalRequest>> = _pendingApprovals.asStateFlow()

    private val _pendingQuestions = MutableStateFlow<List<DshUserQuestionRequest>>(emptyList())
    val pendingQuestions: StateFlow<List<DshUserQuestionRequest>> = _pendingQuestions.asStateFlow()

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
    private var pendingWorkspaceCwd: String? = null
    /**
     * Connects to the on-device `dsh web` engine (starting it if needed, and optionally
     * installing `@deepseek-ai/dsh` if missing), performs launch-token -> Cookie login,
     * establishes `/api/remote.mux`, attaches [accountManager], and loads sessions + models.
     */
    suspend fun connectLocal(autoInstallIfMissing: Boolean = false): Result<Unit> = connectMutex.withLock {
        if (_connected.value && rpc != null && DshLocalRuntime.currentSession() != null) {
            return@withLock Result.success(Unit)
        }
        return@withLock try {
            _error.value = null
            val session = DshLocalRuntime.ensureStarted(context, autoInstallIfMissing = autoInstallIfMissing)
            establishConnection(
                baseUrl = session.baseUrl,
                hostHeader = session.authority,
                launchToken = session.launchToken,
                callbackOrigin = session.callbackOrigin
            )
            Result.success(Unit)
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
        return accountManager.startSignIn(autoOpenBrowser = true).map { Unit }
    }

    suspend fun refreshCatalogAndSessions() {
        val client = rpc ?: return
        runCatching {
            val sessions = client.listSessions()
            _conversations.value = sessions.map { it.toConversation() }
        }.onFailure { Log.w(TAG, "listSessions failed: ${it.message}") }

        runCatching {
            val catalog = client.listModels()
            applyModelCatalog(catalog)
        }.onFailure { Log.w(TAG, "listModels failed: ${it.message}") }
    }

    fun setWorkspaceOfNewChat(path: String): Conversation? {
        val normalized = path.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() }
        pendingWorkspaceCwd = normalized
        val conv = _currentConversation.value ?: return null
        if (_messages.value.isNotEmpty()) return null
        val updated = conv.copy(
            workspaceUri = normalized?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
            workingDirectory = normalized
        )
        _currentConversation.value = updated
        return updated
    }

    suspend fun createAndSelectSession(cwd: String? = null): Result<String> = withRpc { client ->
        val effectiveCwd = cwd?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: pendingWorkspaceCwd
            ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
                ?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.startsWith("/") }
        val created = client.createSession(cwd = effectiveCwd)
        val desiredModel = _selectedModelId.value
        if (desiredModel.contains(':')) {
            val (provider, model) = desiredModel.split(':', limit = 2)
            val effort = preferences.reasoningEffort.value.takeIf { it.isNotBlank() }
            runCatching {
                client.selectModel(created.sessionId, provider = provider, model = model, reasoningEffort = effort)
            }.onFailure { Log.w(TAG, "apply initial model $desiredModel failed: ${it.message}") }
        }
        refreshCatalogAndSessions()
        selectSession(created.sessionId)
        created.sessionId
    }

    fun selectSession(sessionId: String) {
        val conv = _conversations.value.firstOrNull { it.id == sessionId }
            ?: Conversation(id = sessionId, title = DEFAULT_SESSION_TITLE, sessionId = sessionId, agent = AgentKind.DSH)
        _currentConversation.value = conv
        startFollowingSession(sessionId)
    }

    suspend fun sendMessage(
        text: String,
        images: List<DshPromptImage> = emptyList(),
        mode: String = "queue"
    ): Result<String> = withRpc { client ->
        val sessionId = _currentConversation.value?.id ?: createAndSelectSession().getOrThrow()
        val reqId = client.prompt(sessionId = sessionId, text = text, mode = mode, images = images)
        _isStreaming.value = true
        _runState.value = AgentRunSnapshot(phase = AgentRunPhase.WAITING_MODEL)
        reqId
    }.onFailure { e ->
        _error.value = e.message
    }

    suspend fun stopStreaming() {
        val client = rpc ?: return
        val sessionId = _currentConversation.value?.id ?: return
        runCatching { client.cancelSession(sessionId) }
    }

    suspend fun selectModel(compositeModelId: String, reasoningEffort: String? = null): Result<Unit> = withRpc { client ->
        val parts = compositeModelId.split(':', limit = 2)
        require(parts.size == 2) { "模型 ID 格式应为 provider:model" }
        val (provider, model) = parts
        preferences.setSelectedModel(compositeModelId)
        reasoningEffort?.let { preferences.setReasoningEffort(it) }
        _selectedModelId.value = compositeModelId

        val sessionId = _currentConversation.value?.id ?: return@withRpc
        val effectiveEffort = reasoningEffort ?: preferences.reasoningEffort.value.takeIf { it.isNotBlank() }
        client.selectModel(sessionId, provider = provider, model = model, reasoningEffort = effectiveEffort)
    }

    suspend fun setReasoningEffort(effort: String): Result<Unit> {
        preferences.setReasoningEffort(effort)
        val activeModel = _selectedModelId.value.takeIf { it.contains(':') } ?: return Result.success(Unit)
        return selectModel(activeModel, reasoningEffort = effort)
    }

    suspend fun installLocalEngine(): Result<String> {
        _error.value = null
        return DshLocalRuntime.install(context).onFailure { err ->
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
        client.respondApproval(eventId = eventId, decision = if (allow) "allow" else "deny", reason = reason)
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.eventId == eventId }
    }

    suspend fun answerQuestion(sessionId: String, callId: String, answers: List<String>): Result<Unit> = withRpc { client ->
        client.answerUserQuestion(sessionId = sessionId, callId = callId, answers = answers)
        _pendingQuestions.value = _pendingQuestions.value.filterNot {
            it.sessionId == sessionId && it.callId == callId
        }
    }

    suspend fun disconnect(stopLocalEngine: Boolean = false) {
        followJob?.cancel()
        followJob = null
        hostEventsJob?.cancel()
        hostEventsJob = null
        accountManager.detach()
        mux?.close()
        mux = null
        rpc = null
        _connected.value = false
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _pendingApprovals.value = emptyList()
        _pendingQuestions.value = emptyList()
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

    private suspend inline fun <T> withRpc(block: suspend (DshRpcClient) -> T): Result<T> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return try {
            Result.success(block(client))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun establishConnection(
        baseUrl: String,
        hostHeader: String,
        launchToken: String?,
        callbackOrigin: String?
    ) {
        disconnect(stopLocalEngine = false)

        val savedCookie = preferences.loadCookie(hostHeader)
        val conn = DshConnection(baseUrl = baseUrl, hostHeader = hostHeader, initialCookie = savedCookie)

        val needLogin = savedCookie == null || conn.checkHealth() == DshConnection.Health.UNAUTHORIZED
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
        refreshCatalogAndSessions()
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
                        val sid = payload.str("sessionId") ?: payload.str("agentId") ?: ""
                        val callId = payload.str("callId") ?: ""
                        when (wf.name) {
                            "approval/request" -> approvals += DshApprovalRequest(
                                eventId = eventId,
                                sessionId = sid,
                                callId = callId,
                                toolName = payload.str("toolName") ?: payload.str("name") ?: "tool",
                                description = payload.str("description") ?: payload.str("summary") ?: "",
                                rawPayload = payload
                            )
                            "user-questions/request" -> {
                                val opts = (payload["options"] as? JsonArray).orEmpty()
                                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                                questions += DshUserQuestionRequest(
                                    eventId = eventId,
                                    sessionId = sid,
                                    callId = callId,
                                    question = payload.str("question") ?: payload.str("message") ?: "",
                                    options = opts,
                                    rawPayload = payload
                                )
                            }
                        }
                    }
                    _pendingApprovals.value = approvals
                    _pendingQuestions.value = questions
                }
            }
            muxClient.hostEvents.collect { ev ->
                if (ev is DshHostEvent.Emit && ev.name in REFRESH_TRIGGER_EVENTS) {
                    refreshCatalogAndSessions()
                }
            }
        }
    }

    private fun startFollowingSession(sessionId: String) {
        followJob?.cancel()
        val transcript = DshTranscript(sessionId)
        _messages.value = emptyList()
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY

        followJob = scope.launch {
            while (true) {
                val client = rpc ?: break
                try {
                    val handle = client.openSessionFollow(sessionId)
                    handle.asFlow().collect { frame ->
                        transcript.applyFollowFrame(frame)
                        val msgs = transcript.toChatMessages()
                        _messages.value = msgs
                        _isStreaming.value = transcript.isRunning
                        _runState.value = AgentRunSnapshot(phase = transcript.currentPhase())
                        updateTelemetry(sessionId, msgs)
                        transcript.sessionTitle?.let { t ->
                            _currentConversation.value = _currentConversation.value?.copy(title = t)
                        }
                    }
                    delay(500L)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w(TAG, "session/follow interrupted for $sessionId: ${e.message}")
                    delay(1_000L)
                }
            }
        }
    }

    private fun updateTelemetry(sessionId: String, messages: List<ChatMessage>) {
        val usages = messages.mapNotNull { it.tokenUsage }
        if (usages.isEmpty()) return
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
        for (u in usages) {
            totalIn += u.promptTokens
            totalOut += u.outputTokens
            totalReason += u.reasoningTokens
            totalCacheRead += u.cachedTokens
            totalCacheWrite += u.cacheCreationTokens
            totalDur += u.durationMs
            totalReq += if (u.requestCount > 0) u.requestCount else 1
            if (u.costUsd != null) {
                costSum += u.costUsd
                hasCost = true
            }
        }
        _sessionUsage.value = SessionUsageSummary(
            conversationId = sessionId,
            totalInputTokens = totalIn,
            totalOutputTokens = totalOut,
            totalReasoningTokens = totalReason,
            totalCacheReadTokens = totalCacheRead,
            totalCacheWriteTokens = totalCacheWrite,
            totalRequests = totalReq,
            totalDurationMs = totalDur,
            totalCostUsd = if (hasCost) costSum else null,
            source = MetricSource.EXACT,
            updatedAtMs = now
        )
        val latest = usages.last()
        val currentUsed = (latest.promptTokens + latest.cachedTokens + latest.cacheCreationTokens)
            .takeIf { it > 0 } ?: latest.totalTokens
        val activeModelId = _selectedModelId.value.takeIf { it.isNotBlank() }
        val maxCtx = _availableModels.value.firstOrNull { it.id == activeModelId }?.nativeMaxTokens
            ?.takeIf { it > 0 }
        _contextState.value = ContextWindowState(
            currentTokens = if (currentUsed > 0) MetricValue.exact(currentUsed, now) else MetricValue.unknown(),
            maxContextTokens = if (maxCtx != null) MetricValue.exact(maxCtx, now) else MetricValue.unknown(),
            modelId = activeModelId,
            updatedAtMs = now
        )
    }

    private fun applyModelCatalog(catalog: DshModelCatalog) {
        _modelCatalog.value = catalog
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
        if (_selectedModelId.value.isBlank()) {
            val def = catalog.defaultSelection?.compositeId ?: models.firstOrNull()?.id.orEmpty()
            if (def.isNotBlank()) _selectedModelId.value = def
        }
        if (preferences.reasoningEffort.value.isBlank()) {
            catalog.defaultSelection?.reasoningEffort?.takeIf { it.isNotBlank() }?.let {
                preferences.setReasoningEffort(it)
            }
        }
    }

    private fun DshSessionSummary.toConversation(): Conversation = Conversation(
        id = sessionId,
        title = title ?: DEFAULT_SESSION_TITLE,
        sessionId = sessionId,
        createdAt = createdAtMs,
        updatedAt = updatedAtMs,
        isRunning = running,
        agent = AgentKind.DSH,
        archived = archived,
        workspaceUri = cwd?.takeIf { it.isNotBlank() }?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
        workingDirectory = cwd
    )

    private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val TAG = "DshBackendService"
        private const val DEFAULT_SESSION_TITLE = "DeepSeek DSH"
        private val REFRESH_TRIGGER_EVENTS = setOf(
            "api-session/added",
            "api-session/removed",
            "credentials/reference-updated"
        )
    }
}
