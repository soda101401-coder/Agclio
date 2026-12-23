package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyActiveInstance
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.AgyHubStatus
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.PendingToolApproval
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.domain.model.ToolCall
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Thin UI/lifecycle facade replacing the deleted legacy `AgyChatBackend` after cutover to
 * Rust `session-runtime-v2` ([RustAgentChatBackend] + [AgclioV2ServicesClient]).
 */
class AgySessionFacade(
    private val application: Application,
    private val scope: CoroutineScope,
    private val authPrefs: AuthPreferences,
    val rustBackend: RustAgentChatBackend,
    private val v2Services: AgclioV2ServicesClient,
    val agyHubClient: AgyHubClient = AgyHubClient(),
    val agyBridgeService: AgyBridgeService = AgyBridgeService.instance,
) {
    data class NativeVoiceStart(
        val conversationId: String,
        val localBinding: LocalServerManager.AgyHubRpcBinding?,
        val hubUrl: String,
        val isCurrent: () -> Boolean,
    )

    data class AgyDictationTarget(
        val hubUrl: String,
        val pinned: AgyHubPinnedOperation,
    )

    val systemConnectionState: StateFlow<SystemConnectionState> = agyBridgeService.systemConnectionState
    val hubStatus: StateFlow<AgyHubStatus> = agyBridgeService.hubStatus

    val availableModels: StateFlow<List<AiModel>> = rustBackend.availableModels
    val enabledModels: StateFlow<List<AiModel>> = rustBackend.availableModels
    val messages: StateFlow<List<ChatMessage>> = rustBackend.messages
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = rustBackend.isStreaming
    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = rustBackend.isStreaming

    val isServerOnline: StateFlow<Boolean?> = hubStatus
        .map { when (it.status) { "online" -> true; "stopped", "error" -> false; else -> null } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val isBridgeOnline: StateFlow<Boolean?> = systemConnectionState
        .map { it.isBridgeOnline }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val isReconnecting: StateFlow<Boolean> = systemConnectionState
        .map { !it.isBridgeOnline }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val preferredModelName: StateFlow<String> = authPrefs.preferredModelName
        .map { it.orEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, "")

    private val _hasReceivedInitialSync = MutableStateFlow(true)
    val hasReceivedInitialSync: StateFlow<Boolean> = _hasReceivedInitialSync.asStateFlow()

    private val _isConversationsLoading = MutableStateFlow(false)
    val isConversationsLoading: StateFlow<Boolean> = _isConversationsLoading.asStateFlow()

    private val _artifacts = MutableStateFlow<List<ArtifactSnapshot>>(emptyList())
    val artifacts: StateFlow<List<ArtifactSnapshot>> = _artifacts.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<PendingToolApproval>>(emptyList())
    val pendingApprovals: StateFlow<List<PendingToolApproval>> = _pendingApprovals.asStateFlow()

    private val _quotas = MutableStateFlow<List<ModelQuota>>(emptyList())
    val quotas: StateFlow<List<ModelQuota>> = _quotas.asStateFlow()

    private val _quotaSummary = MutableStateFlow<QuotaSummaryResponse?>(null)
    val quotaSummary: StateFlow<QuotaSummaryResponse?> = _quotaSummary.asStateFlow()

    private val _bridgeStatusMessage = MutableStateFlow<String?>(null)
    val bridgeStatusMessage: StateFlow<String?> = _bridgeStatusMessage.asStateFlow()

    private val _agyAuthInfo = MutableStateFlow(AgyHubClient.AgyAuthInfo())
    val agyAuthInfo: StateFlow<AgyHubClient.AgyAuthInfo> = _agyAuthInfo.asStateFlow()

    private val _isAuthBusy = MutableStateFlow(false)
    val isAuthBusy: StateFlow<Boolean> = _isAuthBusy.asStateFlow()

    private val _authFeedbackMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val authFeedbackMessage: SharedFlow<String> = _authFeedbackMessage.asSharedFlow()

    private val _pendingLoginUrl = MutableStateFlow<String?>(null)
    val pendingLoginUrl: StateFlow<String?> = _pendingLoginUrl.asStateFlow()

    private val _agyLoginIssue = MutableStateFlow<AgyLoginIssue?>(null)
    val agyLoginIssue: StateFlow<AgyLoginIssue?> = _agyLoginIssue.asStateFlow()

    private val _activeInstances = MutableStateFlow<List<AgyActiveInstance>>(emptyList())
    val activeInstances: StateFlow<List<AgyActiveInstance>> = _activeInstances.asStateFlow()

    private val _isCurrentChatBackgroundActive = MutableStateFlow(false)
    val isCurrentChatBackgroundActive: StateFlow<Boolean> = _isCurrentChatBackgroundActive.asStateFlow()

    private val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    private val _activeSideQuestion = MutableStateFlow<SideQuestionState?>(null)
    val activeSideQuestion: StateFlow<SideQuestionState?> = _activeSideQuestion.asStateFlow()

    fun dismissSideQuestion() { _activeSideQuestion.value = null }
    fun clearPendingLoginUrl() { _pendingLoginUrl.value = null }
    fun clearAgyLoginIssue() { _agyLoginIssue.value = null }

    fun nativeRuntimeId(id: String): String? =
        LocalServerManager.agyHubCascadeRuntimeId(application, id)

    fun activeHubUrl(@Suppress("UNUSED_PARAMETER") conversationId: String? = null): String =
        AuthPreferences.currentHubUrl

    fun modelOfChat(@Suppress("UNUSED_PARAMETER") conversationId: String): String =
        rustBackend.selectedModelId.value

    fun start() = rustBackend.refreshSessions()
    fun onDrawerOpened() = rustBackend.refreshSessions()
    fun onAppForegrounded() = rustBackend.onAppForegrounded()
    fun retryConnections() = rustBackend.retryConnections()
    fun dispose() = rustBackend.detach()

    fun checkAgyAuthStatus(userInitiated: Boolean = false) {
        scope.launch {
            _isAuthBusy.value = userInitiated
            try {
                v2Services.getAuthStatus(ProviderId.AGY)
                    .onSuccess { status ->
                        val mappedStatus = when (status.phase) {
                            AuthPhase.SIGNED_IN -> AgyHubClient.AgyAuthStatus.AUTHENTICATED
                            AuthPhase.SIGNING_IN -> AgyHubClient.AgyAuthStatus.CHECKING
                            AuthPhase.ERROR -> AgyHubClient.AgyAuthStatus.OFFLINE
                            AuthPhase.SIGNED_OUT, AuthPhase.EXPIRED, AuthPhase.UNKNOWN ->
                                AgyHubClient.AgyAuthStatus.UNAUTHENTICATED
                        }
                        _agyAuthInfo.value = AgyHubClient.AgyAuthInfo(
                            status = mappedStatus,
                            isLoggedIn = status.phase == AuthPhase.SIGNED_IN,
                            fullName = status.accountLabel.orEmpty(),
                            email = status.email.orEmpty(),
                            planName = status.plan.orEmpty(),
                            isOffline = status.phase == AuthPhase.ERROR,
                        )
                        if (!status.loginUrl.isNullOrBlank() && status.phase == AuthPhase.SIGNING_IN) {
                            _pendingLoginUrl.value = status.loginUrl
                        }
                    }
                    .onFailure { err ->
                        _agyAuthInfo.value = AgyHubClient.AgyAuthInfo(
                            status = AgyHubClient.AgyAuthStatus.OFFLINE,
                            isLoggedIn = false,
                            isOffline = true,
                        )
                        err.message?.let { _authFeedbackMessage.tryEmit(it) }
                    }
            } finally {
                _isAuthBusy.value = false
            }
        }
    }

    fun loginToAgyHub() {
        scope.launch {
            _isAuthBusy.value = true
            try {
                agyHubClient.login()
                    .onSuccess { result ->
                        if (result == null) return@onSuccess
                        if (result.signedIn) {
                            checkAgyAuthStatus(userInitiated = false)
                        } else if (!result.message.isNullOrBlank()) {
                            _agyLoginIssue.value = AgyLoginIssue(
                                message = result.message.orEmpty(),
                                verificationUrl = result.verificationUrl,
                            )
                        }
                    }
                    .onFailure { err ->
                        _agyLoginIssue.value = AgyLoginIssue(message = err.message ?: "Sign-in failed")
                    }
            } finally {
                _isAuthBusy.value = false
            }
        }
    }

    fun cancelAgyLogin() {
        _pendingLoginUrl.value = null
        _isAuthBusy.value = false
    }

    fun onLoginCallbackForwarded() = checkAgyAuthStatus(userInitiated = false)

    fun logoutFromAgyHub() {
        scope.launch {
            _isAuthBusy.value = true
            try {
                agyHubClient.authLogout()
                    .onSuccess {
                        _agyAuthInfo.value = AgyHubClient.AgyAuthInfo(
                            status = AgyHubClient.AgyAuthStatus.UNAUTHENTICATED,
                            isLoggedIn = false,
                        )
                    }
                    .onFailure { err ->
                        err.message?.let { _authFeedbackMessage.tryEmit(it) }
                    }
            } finally {
                _isAuthBusy.value = false
            }
        }
    }

    suspend fun ensureCascadeStartedForVoice(conversationId: String): Result<NativeVoiceStart> = runCatching {
        val cid = conversationId.trim()
        val conv = (rustBackend.currentConversation.value?.takeIf { it.id == cid }
            ?: rustBackend.conversations.value.firstOrNull { it.id == cid })
            ?.takeIf { cid.isNotBlank() && it.agent == AgentKind.AGY && it.acpProvider == null && !it.paseo }
            ?: throw IllegalStateException("Open an AGY Hub chat before starting native voice.")
        if (conv.isCloud || !conv.cloudProjectId.isNullOrBlank()) {
            throw IllegalStateException("cloud_chat_no_voice")
        }
        val manager = LocalServerManager
        val local = manager.ownsAgyHub()
        val target = if (local) nativeRuntimeId(cid) ?: RuntimeEnvironments.current(application).id else null
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            withTimeoutOrNull(45_000L) {
                manager.ensureAgyHubStarted(application, target)?.join()
                manager.agyHubStatuses.first { statuses ->
                    statuses[target]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                }
            }
        }
        val pinned = AgyHubPinnedOperation.capture(target)
        val localBinding = if (local) {
            target?.let { manager.currentAgyHubRpcBinding(it) }
                ?.takeIf { it.loggedIn != false && it.port > 0 && it.csrf.isNotBlank() }
        } else null
        val hubUrl = localBinding?.let { "http://127.0.0.1:${it.port}" } ?: activeHubUrl(cid)
        NativeVoiceStart(
            conversationId = cid,
            localBinding = localBinding,
            hubUrl = hubUrl,
            isCurrent = { runCatching { pinned.verify() }.isSuccess },
        )
    }

    suspend fun ensureAgyHubReadyForDictation(conversationId: String): Result<AgyDictationTarget> = runCatching {
        val cid = conversationId.trim()
        val manager = LocalServerManager
        val local = manager.ownsAgyHub()
        val target = if (local) {
            (if (cid.isNotBlank()) nativeRuntimeId(cid) else null)
                ?: RuntimeEnvironments.current(application).id
        } else null
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            withTimeoutOrNull(15_000L) {
                manager.ensureAgyHubStarted(application, target)?.join()
                manager.agyHubStatuses.first { statuses ->
                    statuses[target]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                }
            }
        }
        val pinned = AgyHubPinnedOperation.capture(target)
        val localBinding = if (local) {
            target?.let { manager.currentAgyHubRpcBinding(it) }
                ?.takeIf { it.loggedIn != false && it.port > 0 && it.csrf.isNotBlank() }
        } else null
        val hubUrl = localBinding?.let { "http://127.0.0.1:${it.port}" } ?: activeHubUrl(cid)
        AgyDictationTarget(hubUrl = hubUrl, pinned = pinned)
    }

    fun resolveReadyAgyHubForPrewarm(conversationId: String): Pair<String, LocalServerManager.AgyHubRpcBinding?>? {
        val cid = conversationId.trim()
        val manager = LocalServerManager
        if (manager.ownsAgyHub()) {
            val target = (if (cid.isNotBlank()) nativeRuntimeId(cid) else null)
                ?: RuntimeEnvironments.current(application).id
            val localBinding = manager.currentAgyHubRpcBinding(target)
                ?.takeIf { it.loggedIn != false && it.port > 0 && it.csrf.isNotBlank() }
                ?: return null
            return "http://127.0.0.1:${localBinding.port}" to localBinding
        }
        return activeHubUrl(cid).takeIf { it.isNotBlank() }?.let { it to null }
    }

    fun setPinned(id: String, pinned: Boolean) {
        rustBackend.dispatchNativeAction(
            id = id,
            action = "pin",
            params = buildJsonObject { put("pinned", pinned) },
        )
    }

    fun forkConversation(id: String, @Suppress("UNUSED_PARAMETER") targetStepIndex: Int) {
        rustBackend.forkConversation(id)
    }

    fun terminateInstance(@Suppress("UNUSED_PARAMETER") conversationId: String) =
        rustBackend.stopStreaming()

    fun onProjectChanged(projectPath: String) {
        val currentId = rustBackend.currentConversation.value?.id ?: return
        rustBackend.selectDraftWorkspace(currentId, projectPath)
    }

    fun canChangeWorkspace(conversationId: String): Boolean = rustBackend.isDraft(conversationId)

    fun approveAndExecuteTerminalTool(toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") messageId: String, scope: String? = null) {
        val convId = rustBackend.currentConversation.value?.id ?: return
        rustBackend.answerApproval(convId, toolCall.id, choiceId = scope ?: "allow")
    }

    fun rejectTerminalTool(toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") messageId: String, @Suppress("UNUSED_PARAMETER") reason: String? = null) {
        val convId = rustBackend.currentConversation.value?.id ?: return
        rustBackend.answerApproval(convId, toolCall.id, choiceId = null)
    }

    fun terminateRunningTerminalTool(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") messageId: String) =
        rustBackend.stopStreaming()

    fun proceedAfterTermination(
        @Suppress("UNUSED_PARAMETER") toolCall: ToolCall,
        @Suppress("UNUSED_PARAMETER") messageId: String,
        @Suppress("UNUSED_PARAMETER") userInstructions: String?,
    ) = Unit

    fun submitUserChoices(
        toolCall: ToolCall,
        @Suppress("UNUSED_PARAMETER") messageId: String,
        @Suppress("UNUSED_PARAMETER") responses: List<AskQuestionResponseItemDto>,
        summaryDisplay: String,
    ) {
        val convId = rustBackend.currentConversation.value?.id ?: return
        rustBackend.answerApproval(convId, toolCall.id, choiceId = summaryDisplay.ifBlank { "submit" })
    }

    fun skipUserChoices(
        toolCall: ToolCall,
        @Suppress("UNUSED_PARAMETER") messageId: String,
        @Suppress("UNUSED_PARAMETER") responses: List<AskQuestionResponseItemDto> = emptyList(),
    ) {
        val convId = rustBackend.currentConversation.value?.id ?: return
        rustBackend.answerApproval(convId, toolCall.id, choiceId = null)
    }

    fun cancelUserChoices(toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") messageId: String) {
        val convId = rustBackend.currentConversation.value?.id ?: return
        rustBackend.answerApproval(convId, toolCall.id, choiceId = null)
    }

    fun retryMessage(@Suppress("UNUSED_PARAMETER") messageId: String) = Unit
    fun revertAndEditLastUserMessage(@Suppress("UNUSED_PARAMETER") targetMsg: ChatMessage, @Suppress("UNUSED_PARAMETER") onRestored: (String) -> Unit) = Unit
    fun sendQueuedNow(@Suppress("UNUSED_PARAMETER") id: String) = Unit
    fun deleteQueued(@Suppress("UNUSED_PARAMETER") id: String) = Unit
    fun refreshQuotas(@Suppress("UNUSED_PARAMETER") force: Boolean = true, @Suppress("UNUSED_PARAMETER") showToastFeedback: Boolean = false) = Unit
    fun setNewChatCloudProject(@Suppress("UNUSED_PARAMETER") projectId: String?) = Unit
    fun startPersistentStream(@Suppress("UNUSED_PARAMETER") conversationId: String) = Unit

    fun requestContextCompaction(
        @Suppress("UNUSED_PARAMETER") hubScope: Any?,
        @Suppress("UNUSED_PARAMETER") onDeclined: () -> Unit,
    ): Boolean {
        val currentId = rustBackend.currentConversation.value?.id ?: return false
        rustBackend.compactConversation(currentId)
        return true
    }
}
