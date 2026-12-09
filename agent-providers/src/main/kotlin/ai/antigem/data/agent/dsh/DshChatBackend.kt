package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.protocol.dsh.DshPromptImage
import android.util.Base64
import java.io.File
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
    private val store: ChatSessionStore? = null,
    private val onCurrentConversationChanged: (Conversation?) -> Unit = {}
) : AgentChatBackend, AgentChatOptionsBackend {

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
    val modelCatalog: StateFlow<DshModelCatalog> get() = service.modelCatalog
    val reasoningEffort: StateFlow<String> get() = service.reasoningEffort
    val remoteBaseUrl: StateFlow<String> get() = service.preferences.remoteBaseUrl
    val remoteHostHeader: StateFlow<String> get() = service.preferences.remoteHostHeader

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

    fun refreshAccountInfo() {
        scope.launch {
            accountManager.refreshProfileAndBalance()
            service.refreshCatalogAndSessions()
        }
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

    fun probeLocalEngine() {
        scope.launch {
            service.probeLocalEngine()
        }
    }

    fun connectRemote(baseUrlOrLaunchUrl: String, hostHeader: String? = null) {
        scope.launch {
            service.connectRemote(baseUrlOrLaunchUrl, hostHeader)
        }
    }

    fun disconnectRemoteAndUseLocal() {
        scope.launch {
            service.clearRemoteEndpoint()
            service.disconnect(stopLocalEngine = false)
            service.connectLocal(autoInstallIfMissing = false)
        }
    }

    fun refreshModels() {
        scope.launch {
            _isRefreshingModels.value = true
            try {
                if (!service.connected.value) {
                    service.connectLocal(autoInstallIfMissing = false)
                }
                service.refreshCatalogAndSessions()
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        combine(modelCatalog, reasoningEffort) { catalog, selectedEffort ->
            val spec = catalog.providers
                .asSequence()
                .flatMap { it.models.asSequence() }
                .firstOrNull { it.compositeId == modelId }
            val efforts = spec?.reasoningEfforts.orEmpty()
            if (efforts.isEmpty()) {
                emptyList()
            } else {
                val active = selectedEffort.takeIf { it in efforts } ?: efforts.firstOrNull()
                listOf(
                    AgentControl(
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
                )
            }
        }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        if (optionId == "reasoning") {
            scope.launch {
                if (modelId.contains(':')) {
                    service.selectModel(modelId, reasoningEffort = choiceId)
                } else {
                    service.setReasoningEffort(choiceId)
                }
            }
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

    fun setWorkspaceOfNewChat(path: String) {
        val updated = service.setWorkspaceOfNewChat(path)
        if (attached && updated != null) {
            onCurrentConversationChanged(updated)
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
        val atts = store?.attachments?.value.orEmpty()
        if (text.isEmpty() && atts.none { it.isImage }) return false
        if (store != null && atts.isNotEmpty()) {
            store.attachments.value = emptyList()
        }
        scope.launch {
            val images = atts.mapNotNull { it.toDshPromptImage() }
            if (!service.connected.value) {
                val conn = service.connectLocal(autoInstallIfMissing = false)
                if (conn.isFailure) {
                    if (store != null && atts.isNotEmpty() && store.attachments.value.isEmpty()) {
                        store.attachments.value = atts
                    }
                    onNotSent(conn.exceptionOrNull()?.message ?: "DSH 本地引擎未连接")
                    return@launch
                }
            }
            val result = service.sendMessage(text, images = images)
            result.onSuccess { reqId -> onAccepted(reqId) }
                .onFailure { err ->
                    if (store != null && atts.isNotEmpty() && store.attachments.value.isEmpty()) {
                        store.attachments.value = atts
                    }
                    onNotSent(err.message ?: "发送给 DSH 失败")
                }
        }
        return true
    }

    private fun ChatAttachment.toDshPromptImage(): DshPromptImage? {
        if (!isImage) return null
        val encoded = base64?.takeIf { it.isNotBlank() } ?: runCatching {
            val file = File(path)
            if (file.isFile) Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else null
        }.getOrNull() ?: return null
        return DshPromptImage(
            mediaType = mimeType?.takeIf { it.isNotBlank() } ?: "image/png",
            base64Data = encoded,
            name = name.takeIf { it.isNotBlank() }
        )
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
