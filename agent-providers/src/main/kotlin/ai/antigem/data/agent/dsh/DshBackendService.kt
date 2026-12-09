package ai.antigem.data.agent.dsh

import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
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

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow(preferences.selectedModel.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<DshApprovalRequest>>(emptyList())
    val pendingApprovals: StateFlow<List<DshApprovalRequest>> = _pendingApprovals.asStateFlow()

    private val _pendingQuestions = MutableStateFlow<List<DshUserQuestionRequest>>(emptyList())
    val pendingQuestions: StateFlow<List<DshUserQuestionRequest>> = _pendingQuestions.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Volatile
    private var connection: DshConnection? = null

    @Volatile
    private var mux: DshMuxClient? = null

    @Volatile
    private var rpc: DshRpcClient? = null

    @Volatile
    private var hostEventsJob: Job? = null

    @Volatile
    private var followJob: Job? = null

    @Volatile
    private var activeTranscript: DshTranscript? = null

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

    suspend fun createAndSelectSession(cwd: String? = null): Result<String> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return runCatching {
            val created = client.createSession(cwd = cwd)
            refreshCatalogAndSessions()
            selectSession(created.sessionId)
            created.sessionId
        }
    }

    fun selectSession(sessionId: String) {
        val conv = _conversations.value.firstOrNull { it.id == sessionId }
            ?: Conversation(id = sessionId, title = "DeepSeek DSH", sessionId = sessionId, agent = AgentKind.DSH)
        _currentConversation.value = conv
        startFollowingSession(sessionId)
    }

    suspend fun sendMessage(
        text: String,
        images: List<DshPromptImage> = emptyList(),
        mode: String = "queue"
    ): Result<String> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        val sessionId = _currentConversation.value?.id ?: createAndSelectSession().getOrElse {
            return Result.failure(it)
        }
        return runCatching {
            val reqId = client.prompt(sessionId = sessionId, text = text, mode = mode, images = images)
            _isStreaming.value = true
            _runState.value = AgentRunSnapshot(phase = AgentRunPhase.WAITING_MODEL)
            reqId
        }.onFailure { e ->
            _error.value = e.message
        }
    }

    suspend fun stopStreaming() {
        val client = rpc ?: return
        val sessionId = _currentConversation.value?.id ?: return
        runCatching { client.cancelSession(sessionId) }
    }

    suspend fun selectModel(compositeModelId: String, reasoningEffort: String? = null): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        val parts = compositeModelId.split(':', limit = 2)
        if (parts.size != 2) return Result.failure(IllegalArgumentException("模型 ID 格式应为 provider:model"))
        val (provider, model) = parts
        preferences.setSelectedModel(compositeModelId)
        reasoningEffort?.let { preferences.setReasoningEffort(it) }
        _selectedModelId.value = compositeModelId

        val sessionId = _currentConversation.value?.id ?: return Result.success(Unit)
        return runCatching {
            client.selectModel(sessionId, provider = provider, model = model, reasoningEffort = reasoningEffort)
            Unit
        }
    }

    suspend fun respondApproval(eventId: String, allow: Boolean, reason: String? = null): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return runCatching {
            client.respondApproval(eventId = eventId, decision = if (allow) "allow" else "deny", reason = reason)
        }
    }

    suspend fun answerQuestion(sessionId: String, callId: String, answers: List<String>): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return runCatching {
            client.answerUserQuestion(sessionId = sessionId, callId = callId, answers = answers)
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
        connection = null
        _connected.value = false
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        if (stopLocalEngine) {
            DshLocalRuntime.stop()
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

        connection = conn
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
                        val sid = payload["sessionId"]?.jsonPrimitive?.contentOrNull
                            ?: payload["agentId"]?.jsonPrimitive?.contentOrNull
                            ?: ""
                        val callId = payload["callId"]?.jsonPrimitive?.contentOrNull ?: ""
                        when (wf.name) {
                            "approval/request" -> approvals += DshApprovalRequest(
                                eventId = eventId,
                                sessionId = sid,
                                callId = callId,
                                toolName = payload["toolName"]?.jsonPrimitive?.contentOrNull
                                    ?: payload["name"]?.jsonPrimitive?.contentOrNull ?: "tool",
                                description = payload["description"]?.jsonPrimitive?.contentOrNull
                                    ?: payload["summary"]?.jsonPrimitive?.contentOrNull ?: "",
                                rawPayload = payload
                            )
                            "user-questions/request" -> {
                                val opts = (payload["options"] as? JsonArray).orEmpty()
                                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                                questions += DshUserQuestionRequest(
                                    eventId = eventId,
                                    sessionId = sid,
                                    callId = callId,
                                    question = payload["question"]?.jsonPrimitive?.contentOrNull
                                        ?: payload["message"]?.jsonPrimitive?.contentOrNull ?: "",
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
                if (ev is DshHostEvent.Emit &&
                    (ev.name == "api-session/added" ||
                        ev.name == "api-session/removed" ||
                        ev.name == "credentials/reference-updated")
                ) {
                    refreshCatalogAndSessions()
                }
            }
        }
    }

    private fun startFollowingSession(sessionId: String) {
        followJob?.cancel()
        val transcript = DshTranscript(sessionId)
        activeTranscript = transcript
        _messages.value = emptyList()

        followJob = scope.launch {
            while (true) {
                val client = rpc ?: break
                try {
                    val handle = client.openSessionFollow(sessionId)
                    handle.asFlow().collect { frame ->
                        transcript.applyFollowFrame(frame)
                        _messages.value = transcript.toChatMessages()
                        _isStreaming.value = transcript.isRunning
                        _runState.value = AgentRunSnapshot(phase = transcript.currentPhase())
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

    private fun applyModelCatalog(catalog: DshModelCatalog) {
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
    }

    suspend fun renameSession(sessionId: String, title: String): Result<String> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return runCatching {
            val updated = client.renameSession(sessionId, title)
            refreshCatalogAndSessions()
            updated
        }
    }

    suspend fun setSessionArchived(sessionId: String, archived: Boolean): Result<Unit> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return runCatching {
            if (archived) client.archiveSession(sessionId, stopActivity = true)
            else client.unarchiveSession(sessionId)
            refreshCatalogAndSessions()
        }
    }

    suspend fun forkSession(sessionId: String): Result<String> {
        val client = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
        return runCatching {
            val forkedId = client.forkSession(sessionId)
            refreshCatalogAndSessions()
            if (forkedId.isNotBlank()) selectSession(forkedId)
            forkedId
        }
    }

    private fun DshSessionSummary.toConversation(): Conversation = Conversation(
        id = sessionId,
        title = title ?: "DeepSeek DSH",
        sessionId = sessionId,
        createdAt = createdAtMs,
        updatedAt = updatedAtMs,
        isRunning = running,
        agent = AgentKind.DSH,
        archived = archived,
        workingDirectory = cwd
    )

    companion object {
        private const val TAG = "DshBackendService"
    }
}
