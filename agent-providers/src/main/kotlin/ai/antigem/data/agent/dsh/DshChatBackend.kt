package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * [AgentChatBackend] implementation for DeepSeek Harness (`@deepseek-ai/dsh`, `dsh web`),
 * delegating runtime lifecycle, official DeepSeek Account OAuth sign-in (WeChat / Phone /
 * Password without external API key), RPC/Mux streaming, and session management to
 * [DshBackendService].
 */
class DshChatBackend(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onCurrentConversationChanged: (Conversation?) -> Unit = {}
) : AgentChatBackend {

    @Volatile
    private var attached = false

    val service = DshBackendService(context.applicationContext, scope)

    init {
        scope.launch {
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

    fun start(autoInstallIfMissing: Boolean = false) {
        scope.launch {
            service.connectLocal(autoInstallIfMissing = autoInstallIfMissing)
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

    fun reopenSignInBrowser(): Boolean = accountManager.reopenAuthorizationBrowser()

    fun cancelOfficialSignIn() {
        scope.launch { accountManager.cancelSignIn() }
    }

    fun signOutOfficialAccount() {
        scope.launch { accountManager.signOut() }
    }

    fun setManualApiKey(apiKey: String) {
        scope.launch {
            accountManager.setApiKey(apiKey)
            service.refreshCatalogAndSessions()
        }
    }

    fun connectRemote(baseUrlOrLaunchUrl: String, hostHeader: String? = null) {
        scope.launch {
            service.connectRemote(baseUrlOrLaunchUrl, hostHeader)
        }
    }

    fun respondApproval(eventId: String, allow: Boolean, reason: String? = null) {
        scope.launch {
            service.respondApproval(eventId, allow, reason)
        }
    }

    fun answerQuestion(sessionId: String, callId: String, answers: List<String>) {
        scope.launch {
            service.answerQuestion(sessionId, callId, answers)
        }
    }

    override fun selectModel(modelId: String) {
        scope.launch {
            service.selectModel(modelId)
        }
    }

    override fun startNewChat() {
        attached = true
        scope.launch {
            _isLoadingConversation.value = true
            try {
                if (!service.connected.value) {
                    service.connectLocal(autoInstallIfMissing = false)
                }
                service.createAndSelectSession()
            } finally {
                _isLoadingConversation.value = false
            }
        }
    }

    override fun selectConversation(id: String) {
        attached = true
        service.selectSession(id)
        service.currentConversation.value?.let(onCurrentConversationChanged)
    }

    override fun sendMessageWithReceipt(
        content: String,
        onNotSent: (String) -> Unit,
        onAccepted: (String) -> Unit
    ): Boolean {
        val text = content.trim()
        if (text.isEmpty()) return false
        scope.launch {
            if (!service.connected.value) {
                val conn = service.connectLocal(autoInstallIfMissing = false)
                if (conn.isFailure) {
                    onNotSent(conn.exceptionOrNull()?.message ?: "DSH 本地引擎未连接")
                    return@launch
                }
            }
            val result = service.sendMessage(text)
            result.onSuccess { reqId -> onAccepted(reqId) }
                .onFailure { err -> onNotSent(err.message ?: "发送给 DSH 失败") }
        }
        return true
    }

    override fun stopStreaming() {
        scope.launch { service.stopStreaming() }
    }

    override fun detach() {
        attached = false
    }

    override fun deleteConversation(id: String) {
        setArchived(id, archived = true)
    }

    override fun forkConversation(id: String) {
        scope.launch {
            if (!service.connected.value && service.connectLocal(false).isFailure) return@launch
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
        scope.launch {
            _isRefreshingModels.value = true
            try {
                service.connectLocal(autoInstallIfMissing = false)
                service.refreshCatalogAndSessions()
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    override fun onAppForegrounded() {
        scope.launch {
            if (service.connected.value) {
                accountManager.refreshProfileAndBalance()
                service.refreshCatalogAndSessions()
            }
        }
    }
}
