package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyActiveInstance
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.AgyHubStatus
import ai.antigem.data.remote.SlashCommandsCache
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.toAgentControl
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.SessionRuntimeJson
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgyQuotaGroups
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.PendingToolApproval
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QueuedMessageDelivery
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.domain.model.ToolCall
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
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
) : AgentChatOptionsBackend {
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

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    val enabledModels: StateFlow<List<AiModel>> = combine(availableModels, authPrefs.enabledModelIds) { models, enabled ->
        if (enabled.isNullOrEmpty()) models
        else models.filter { it.id in enabled || it.key in enabled }.ifEmpty { models }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val messages: StateFlow<List<ChatMessage>> = rustBackend.messages
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = rustBackend.isStreaming

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        rustBackend.configOptions.map { options ->
            options
                .filterNot { it.category.equals("model", ignoreCase = true) || it.id.equals("model", ignoreCase = true) }
                .map { it.toAgentControl() }
        }.distinctUntilChanged()

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val current = rustBackend.currentConversation.value
        if (current?.id != conversationId || (current == null && conversationId != null)) return
        val option = rustBackend.configOptions.value.firstOrNull { it.id == optionId } ?: return
        val value: JsonElement = if (option.controlType.equals("boolean", ignoreCase = true)) {
            JsonPrimitive(choiceId.equals("true", ignoreCase = true))
        } else {
            JsonPrimitive(choiceId)
        }
        rustBackend.updateConfig(buildJsonObject { put(optionId, value) })
    }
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

    val isConversationsLoading: StateFlow<Boolean> = rustBackend.isLoadingConversation

    private val _artifacts = MutableStateFlow<List<ArtifactSnapshot>>(emptyList())
    val artifacts: StateFlow<List<ArtifactSnapshot>> = _artifacts.asStateFlow()

    val pendingApprovals: StateFlow<List<PendingToolApproval>> = combine(
        rustBackend.pendingApprovals, messages, rustBackend.currentConversation,
    ) { approvals, rows, conversation ->
        val id = conversation?.id ?: return@combine emptyList()
        val active = approvals.mapTo(HashSet()) { it.requestId }
        val matched = rows.asSequence().filter { it.conversationId == id }.flatMap { message ->
            message.toolCalls.asSequence().filter { it.id in active }.map { PendingToolApproval(it, message.id) }
        }.distinctBy { it.toolCall.id }.toMutableList()
        val matchedIds = matched.mapTo(HashSet()) { it.toolCall.id }
        val fallbackMsgId = rows.lastOrNull { it.conversationId == id }?.id ?: id
        approvals.filter { it.requestId !in matchedIds }.forEach { item ->
            matched.add(
                PendingToolApproval(
                    toolCall = ai.antigem.domain.model.ToolCall(
                        id = item.requestId,
                        name = item.kind.ifBlank { "tool" },
                        command = item.preview?.takeIf { it.isNotBlank() } ?: item.title,
                        status = "PENDING_APPROVAL",
                        interactionType = item.kind.takeIf { it.isNotBlank() },
                        actionTitle = item.title.takeIf { it.isNotBlank() },
                    ),
                    messageId = fallbackMsgId,
                )
            )
        }
        matched
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _quotaSummary = MutableStateFlow<QuotaSummaryResponse?>(null)
    val quotaSummary: StateFlow<QuotaSummaryResponse?> = _quotaSummary.asStateFlow()
    val quotas: StateFlow<List<ModelQuota>> = combine(
        availableModels, quotaSummary, ModelGroupPrefs.overrides(QuotaAgent.AGY),
        ModelGroupPrefs.pillWindow(QuotaAgent.AGY),
    ) { models, summary, overrides, window ->
        val groups = AgyQuotaGroups.groups(summary)
        models.mapNotNull { AgyQuotaGroups.groupOf(it, groups, overrides)?.toModelQuota(it.id, window) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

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

    val queuedMessages: StateFlow<List<QueuedMessage>> = rustBackend.nativeExt.map { ext ->
        val native = ext as? JsonObject ?: return@map emptyList()
        val attempts = native["agyQueueAttempts"] as? JsonObject
        (native["agyQueuedSlots"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val row = entry as? JsonObject ?: return@mapNotNull null
            fun value(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
            val id = value("id") ?: return@mapNotNull null
            val attempted = attempts?.containsKey(id) == true
            QueuedMessage(
                id = id, text = value("text").orEmpty(),
                attachmentCount = value("attachmentCount")?.toIntOrNull() ?: 0,
                canSendNow = value("canSendNow") == "true" && !attempted,
                canDelete = value("canDelete") == "true",
                delivery = if (attempted) QueuedMessageDelivery.SYNC_PENDING else
                    if (value("delivery") == "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION")
                        QueuedMessageDelivery.NEXT_MODEL_CALL else QueuedMessageDelivery.AFTER_TURN,
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _activeSideQuestion = MutableStateFlow<SideQuestionState?>(null)
    val activeSideQuestion: StateFlow<SideQuestionState?> = _activeSideQuestion.asStateFlow()

    fun dismissSideQuestion() { _activeSideQuestion.value = null }

    fun askSideQuestion(
        parentConversationId: String,
        question: String,
        workspaceUri: String? = null,
        cloudProjectId: String? = null,
    ) {
        val cleanQuestion = question.trim()
        if (parentConversationId.isBlank() || cleanQuestion.isBlank()) return
        _activeSideQuestion.value = SideQuestionState(
            parentConversationId = parentConversationId,
            question = cleanQuestion,
            isRunning = true,
        )
        scope.launch {
            val runtimeId = nativeRuntimeId(parentConversationId) ?: accountRuntimeId()
            val generation = runtimeId?.let(LocalServerManager::currentAgyHubRpcBinding)?.generation
            v2Services.agyBtw(
                ai.antigem.data.session.AgyBtwV2Request(
                    parentConversationId = parentConversationId,
                    question = cleanQuestion,
                    modelEnum = rustBackend.selectedModelId.value.takeIf { it.isNotBlank() },
                    workspaceUri = workspaceUri,
                    cloudProjectId = cloudProjectId,
                    runtimeId = runtimeId,
                    generation = generation,
                )
            ).onSuccess { resp ->
                _activeSideQuestion.value = _activeSideQuestion.value?.copy(
                    sideCascadeId = resp.sideCascadeId.takeIf { it.isNotBlank() },
                    isRunning = false,
                    error = if (resp.success && resp.accepted) null else "Side question was not accepted.",
                )
            }.onFailure { err ->
                _activeSideQuestion.value = _activeSideQuestion.value?.copy(
                    isRunning = false,
                    error = err.message ?: "Side question request failed.",
                )
            }
        }
    }
    fun clearPendingLoginUrl() { _pendingLoginUrl.value = null }
    fun clearAgyLoginIssue() { _agyLoginIssue.value = null }

    fun nativeRuntimeId(id: String): String? = rustBackend.agyHubRuntimeId(id)

    fun activeHubUrl(@Suppress("UNUSED_PARAMETER") conversationId: String? = null): String =
        AuthPreferences.currentHubUrl

    fun modelOfChat(@Suppress("UNUSED_PARAMETER") conversationId: String): String =
        rustBackend.selectedModelId.value

    fun start() {
        rustBackend.refreshSessions()
        checkAgyAuthStatus()
    }
    fun onDrawerOpened() = rustBackend.refreshSessions()
    fun onAppForegrounded() {
        rustBackend.onAppForegrounded()
        checkAgyAuthStatus()
    }
    fun retryConnections() = rustBackend.retryConnections()
    fun dispose() = rustBackend.detach()

    // Native account/catalog reads also work before a chat exists. A displayed
    // native chat owns its runtime; a draft or account page uses the selected Hub.
    private fun accountRuntimeId(): String? = if (LocalServerManager.ownsAgyHub()) {
        val active = rustBackend.currentConversation.value?.takeIf {
            it.agent == AgentKind.AGY && it.acpProvider == null && !it.paseo && !it.isCloud && !rustBackend.isDraft(it.id)
        }
        if (active == null) RuntimeEnvironments.current(application).id else nativeRuntimeId(active.id) ?: RuntimeEnvironments.current(application).id
    } else null

    private fun captureAccountTarget(runtimeId: String?, strictAccount: Boolean = true): AgyHubPinnedOperation {
        check(!LocalServerManager.ownsAgyHub() || runtimeId != null) { "AGY Hub 实例尚未确认。" }
        return AgyHubPinnedOperation.capture(runtimeId, strictAccount)
    }

    private fun AgyHubPinnedOperation.isCurrentAccount(runtimeId: String?): Boolean =
        this.runtimeId == runtimeId && accountRuntimeId() == runtimeId && runCatching { verify() }.isSuccess

    private val defaultApprovalScope = authPrefs.defaultApprovalScope.stateIn(scope, SharingStarted.Eagerly, null)
    private var presentedAccount: AgyHubPinnedOperation? = null
    private var presentedAccountScope: String? = null
    private var accountRead: Job? = null
    private var loginJob: Job? = null

    init {
        scope.launch {
            rustBackend.nativeExt.map {
                rustBackend.currentConversation.value?.id?.let(::nativeRuntimeId)
            }.distinctUntilChanged().collect { if (it != null) checkAgyAuthStatus() }
        }
        scope.launch {
            agyBridgeService.loginUrlEvents.collect { url ->
                if (url.isNotBlank()) {
                    _pendingLoginUrl.value = url
                }
            }
        }
        scope.launch {
            agyBridgeService.agyAccountEvents.collect {
                checkAgyAuthStatus(userInitiated = false)
            }
        }
    }

    private fun pinAccountRead(runtimeId: String?, routeScope: String): Result<AgyHubPinnedOperation> {
        if (presentedAccountScope != routeScope || presentedAccount?.isCurrentAccount(runtimeId) != true) {
            _agyAuthInfo.value = AgyHubClient.AgyAuthInfo()
            _availableModels.value = emptyList()
            _quotaSummary.value = null
        }
        return runCatching { captureAccountTarget(runtimeId) }
            .also {
                presentedAccount = it.getOrNull()
                presentedAccountScope = routeScope
            }
    }


    fun checkAgyAuthStatus(userInitiated: Boolean = false) =
        readNativeAccount(force = userInitiated, reportFailure = userInitiated, showAuthBusy = userInitiated)

    private fun readNativeAccount(force: Boolean, reportFailure: Boolean, showAuthBusy: Boolean = false) {
        val runtimeId = accountRuntimeId()
        val routeScope = RustPublicServices.sharedBridgeScope()
        val profile = if (AuthPreferences.isRemoteEndpoint()) AgentPersistentStorage.DEFAULT_PROFILE
            else AgentPersistentStorage.activeProfile(application)
        accountRead?.cancel()
        val pinned = pinAccountRead(runtimeId, routeScope).getOrElse {
            _isAuthBusy.value = false
            if (reportFailure) it.message?.let(_authFeedbackMessage::tryEmit)
            return
        }
        val binding = runtimeId?.let(LocalServerManager::currentAgyHubRpcBinding)
        if (runtimeId != null && binding == null) return
        accountRead = scope.launch(pinned) {
            _isAuthBusy.value = showAuthBusy
            try {
                if (!pinned.isCurrentAccount(runtimeId)) return@launch
                v2Services.agyAccount(routeScope, profile, runtimeId, binding?.generation, force)
                    .onSuccess { response ->
                        if (!isActive || routeScope != RustPublicServices.sharedBridgeScope() || !pinned.isCurrentAccount(runtimeId)) return@onSuccess
                        val account = response.account
                        _agyAuthInfo.value = AgyHubClient.AgyAuthInfo(
                            status = if (account.isLoggedIn) AgyHubClient.AgyAuthStatus.AUTHENTICATED
                                else AgyHubClient.AgyAuthStatus.UNAUTHENTICATED,
                            isLoggedIn = account.isLoggedIn,
                            fullName = account.fullName, email = account.email,
                            username = account.username, homeDir = account.homeDir,
                            userTier = account.userTier, userTierId = account.userTierId,
                            userTierDescription = account.userTierDescription,
                            planName = account.planName, teamsTier = account.teamsTier,
                            availablePromptCredits = account.availablePromptCredits,
                            availableFlowCredits = account.availableFlowCredits,
                            upgradeSubscriptionUri = account.upgradeSubscriptionUri,
                            upgradeSubscriptionText = account.upgradeSubscriptionText,
                            profilePictureUrl = account.profilePictureUrl,
                            grantedScopes = account.grantedScopes,
                        )
                        if (account.isLoggedIn) {
                            response.models?.let {
                                _availableModels.value = it
                                AgyHubClient.updateModelRegistry(it)
                            }
                            response.quotaSummary?.let { _quotaSummary.value = it }
                        } else {
                            _availableModels.value = emptyList()
                            _quotaSummary.value = null
                        }
                    }
                    .onFailure { error ->
                        if (!isActive || routeScope != RustPublicServices.sharedBridgeScope() || !pinned.isCurrentAccount(runtimeId)) return@onFailure
                        if (!_agyAuthInfo.value.isLoggedIn) {
                            _agyAuthInfo.value = AgyHubClient.AgyAuthInfo(
                                status = AgyHubClient.AgyAuthStatus.OFFLINE, isOffline = true,
                            )
                        }
                        if (reportFailure) error.message?.let(_authFeedbackMessage::tryEmit)
                    }
            } finally {
                if (isActive) _isAuthBusy.value = false
            }
        }
    }

    fun loginToAgyHub() {
        loginJob?.cancel()
        agyBridgeService.clearNativeLoginFeedback()
        _pendingLoginUrl.value = null
        _agyLoginIssue.value = null
        var launched: Job? = null
        launched = scope.launch {
            _isAuthBusy.value = true
            try {
                val targetRuntimeId = accountRuntimeId()
                if (LocalServerManager.ownsAgyHub() && targetRuntimeId != null &&
                    LocalServerManager.currentAgyHubRpcBinding(targetRuntimeId) == null
                ) {
                    LocalServerManager.prepareLocalChatHost(application)
                    LocalServerManager.prepareAgyChat(application, targetRuntimeId)
                }
                val pinned = runCatching { captureAccountTarget(targetRuntimeId, strictAccount = false) }
                    .getOrElse { it.message?.let(_authFeedbackMessage::tryEmit); return@launch }
                withContext(pinned) { agyHubClient.login() }
                    .onSuccess { result ->
                        if (result == null) return@onSuccess
                        if (result.signedIn) {
                            _pendingLoginUrl.value = null
                            agyBridgeService.clearNativeLoginFeedback()
                            checkAgyAuthStatus(userInitiated = true)
                        } else if (!result.message.isNullOrBlank() || !result.verificationUrl.isNullOrBlank()) {
                            _agyLoginIssue.value = AgyLoginIssue(
                                message = result.message.orEmpty().ifBlank { "Sign-in requires verification" },
                                verificationUrl = result.verificationUrl,
                            )
                        }
                    }
                    .onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        _agyLoginIssue.value = AgyLoginIssue(message = err.message ?: "Sign-in failed")
                    }
            } finally {
                if (loginJob === launched) {
                    loginJob = null
                    _isAuthBusy.value = false
                }
            }
        }
        loginJob = launched
    }

    fun cancelAgyLogin() {
        loginJob?.cancel()
        loginJob = null
        agyBridgeService.clearNativeLoginFeedback()
        _pendingLoginUrl.value = null
        _isAuthBusy.value = false
    }

    fun onLoginCallbackForwarded() = checkAgyAuthStatus(userInitiated = false)

    fun logoutFromAgyHub() {
        scope.launch {
            _isAuthBusy.value = true
            try {
                val pinned = runCatching { captureAccountTarget(accountRuntimeId(), strictAccount = false) }
                    .getOrElse { it.message?.let(_authFeedbackMessage::tryEmit); return@launch }
                withContext(pinned) { agyHubClient.authLogout() }
                    .onSuccess { checkAgyAuthStatus() }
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
        val target = if (local) {
            if (rustBackend.isDraft(cid)) RuntimeEnvironments.current(application).id
            else nativeRuntimeId(cid) ?: RuntimeEnvironments.current(application).id
        } else null
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            manager.prepareLocalChatHost(application)
            manager.prepareAgyChat(application, target)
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
            if (cid.isBlank() || rustBackend.isDraft(cid)) RuntimeEnvironments.current(application).id
            else nativeRuntimeId(cid) ?: RuntimeEnvironments.current(application).id
        } else null
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            manager.prepareLocalChatHost(application)
            withTimeoutOrNull(20_000L) { manager.prepareAgyChat(application, target) }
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
            val target = if (cid.isBlank() || rustBackend.isDraft(cid)) RuntimeEnvironments.current(application).id
                else nativeRuntimeId(cid) ?: return null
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

    private fun reportNativeActionFailure(message: String) {
        _bridgeStatusMessage.value = message
    }

    private fun currentNativeTool(toolCall: ToolCall, messageId: String): Pair<Conversation, ToolCall>? {
        val conversation = rustBackend.currentConversation.value?.takeIf {
            it.agent == AgentKind.AGY && it.acpProvider == null && !it.paseo && !it.readOnly
        } ?: return null
        val current = messages.value.firstOrNull { it.conversationId == conversation.id && it.id == messageId }
            ?.toolCalls?.firstOrNull { it.id == toolCall.id } ?: return null
        return conversation to current
    }

    private fun submitNativeApproval(conversation: Conversation, tool: ToolCall, result: JsonElement) {
        val approval = rustBackend.pendingApprovals.value.singleOrNull { it.requestId == tool.id } ?: return
        rustBackend.respondCurrentApproval(
            conversationId = conversation.id, approval = approval, result = result,
            onFailure = ::reportNativeActionFailure,
        )
    }

    fun approveAndExecuteTerminalTool(toolCall: ToolCall, messageId: String, scope: String? = null) {
        val (conversation, tool) = currentNativeTool(toolCall, messageId) ?: return
        val requestedScope = scope ?: defaultApprovalScope.value ?: "PERMISSION_SCOPE_ONCE"
        if (tool.nativeApprovalScopes?.let { requestedScope !in it } == true) {
            reportNativeActionFailure("AGY 未提供此审批范围，请重新选择。")
            return
        }
        submitNativeApproval(conversation, tool, buildJsonObject {
            put("allow", true)
            put("scope", requestedScope)
            if (tool.command.isNotBlank()) put("proposedCommandLine", tool.command)
        })
    }

    fun rejectTerminalTool(toolCall: ToolCall, messageId: String, reason: String? = null) {
        val (conversation, tool) = currentNativeTool(toolCall, messageId) ?: return
        submitNativeApproval(conversation, tool, buildJsonObject {
            put("allow", false)
            reason?.takeIf { it.isNotBlank() }?.let { put("userDenyInstruction", it) }
            if (tool.command.isNotBlank()) put("proposedCommandLine", tool.command)
        })
    }

    fun terminateRunningTerminalTool(toolCall: ToolCall, messageId: String) {
        val (conversation, tool) = currentNativeTool(toolCall, messageId) ?: return
        val step = tool.stepIndex ?: return
        rustBackend.respondApproval(
            requestId = tool.id,
            result = buildJsonObject {
                put("action", "terminate")
                put("stepIndices", buildJsonArray { add(step) })
            },
            expectedConversationId = conversation.id,
            onFailure = ::reportNativeActionFailure,
        )
    }

    fun proceedAfterTermination(toolCall: ToolCall, messageId: String, userInstructions: String?) {
        val (conversation, tool) = currentNativeTool(toolCall, messageId) ?: return
        rustBackend.dispatchCurrentAgyAction(conversation.id, "ContinueAfterTermination", buildJsonObject {
            put("toolId", tool.id)
            userInstructions?.takeIf { it.isNotBlank() }?.let { put("userInstructions", it) }
        })
    }

    private fun respondToQuestion(
        toolCall: ToolCall,
        messageId: String,
        responses: List<AskQuestionResponseItemDto>,
        skipped: Boolean = false,
        cancelled: Boolean = false,
    ) {
        val (conversation, tool) = currentNativeTool(toolCall, messageId) ?: return
        submitNativeApproval(conversation, tool, buildJsonObject {
            put("interactionType", "ask_question")
            put("responses", SessionRuntimeJson.encodeToJsonElement(ListSerializer(AskQuestionResponseItemDto.serializer()), responses))
            if (skipped) put("skipped", true)
            if (cancelled) put("cancelled", true)
        })
    }

    fun submitUserChoices(
        toolCall: ToolCall,
        messageId: String,
        responses: List<AskQuestionResponseItemDto>,
        @Suppress("UNUSED_PARAMETER") summaryDisplay: String,
    ) = respondToQuestion(toolCall, messageId, responses)

    fun skipUserChoices(toolCall: ToolCall, messageId: String, responses: List<AskQuestionResponseItemDto> = emptyList()) =
        respondToQuestion(toolCall, messageId, responses, skipped = true)

    fun cancelUserChoices(toolCall: ToolCall, messageId: String) =
        respondToQuestion(toolCall, messageId, emptyList(), cancelled = true)

    fun retryMessage(messageId: String) {
        val id = rustBackend.currentConversation.value?.id ?: return
        rustBackend.dispatchCurrentAgyAction(id, "RetryUserMessage", buildJsonObject { put("messageId", messageId) }) { reply ->
            val notice = ((reply as? JsonObject)?.get("notice") as? JsonPrimitive)?.contentOrNull
            if (notice != null) reportNativeActionFailure(notice)
        }
    }

    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
        val conversation = rustBackend.currentConversation.value?.takeIf { it.id == targetMsg.conversationId } ?: return
        rustBackend.dispatchCurrentAgyAction(conversation.id, "RewindUserMessage", buildJsonObject {
            put("messageId", targetMsg.id)
        }) { reply ->
            val obj = reply as? JsonObject ?: return@dispatchCurrentAgyAction
            val draft = (obj["draftText"] as? JsonPrimitive)?.contentOrNull ?: return@dispatchCurrentAgyAction
            onRestored(draft)
            if ((obj["deleted"] as? JsonPrimitive)?.contentOrNull == "true") {
                rustBackend.startNewDraft(
                    workspace = conversation.workspaceUri.orEmpty().ifBlank { conversation.workingDirectory.orEmpty() },
                    modelId = rustBackend.selectedModelId.value,
                )
                rustBackend.refreshSessions()
            }
        }
    }
    fun sendQueuedNow(id: String) = mutateQueued(id, "SendQueuedMessageNow")
    fun deleteQueued(id: String) = mutateQueued(id, "DeleteQueuedMessage")

    private fun mutateQueued(id: String, action: String) {
        val conversation = rustBackend.currentConversation.value ?: return
        rustBackend.dispatchCurrentAgyAction(conversation.id, action, buildJsonObject { put("messageId", id) }) { receipt ->
            ((receipt as? JsonObject)?.get("notice") as? JsonPrimitive)?.contentOrNull?.let(::reportNativeActionFailure)
        }
    }
    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) =
        readNativeAccount(force = force, reportFailure = showToastFeedback)
    fun setNewChatCloudProject(@Suppress("UNUSED_PARAMETER") projectId: String?) = Unit
    fun startPersistentStream(conversationId: String) {
        val focused = rustBackend.currentConversation.value ?: return
        if (focused.id != conversationId || focused.agent != AgentKind.AGY || focused.acpProvider != null ||
            focused.paseo || rustBackend.isDraft(conversationId) || rustBackend.isLoadingConversation.value) return
        if (rustBackend.controls(conversationId)?.connection != AgentConnection.READY) {
            rustBackend.selectConversation(conversationId)
        }
    }

    fun requestContextCompaction(hubScope: SlashCommandsCache.Scope?, onDeclined: () -> Unit): Boolean {
        val conversation = rustBackend.currentConversation.value ?: return false
        if (hubScope == null || hubScope.cascadeId != conversation.id ||
            agyCommandScope(AuthPreferences.currentHubUrl, conversation, conversation.id) != hubScope) return false
        return rustBackend.compactConversation(
            id = conversation.id,
            params = buildJsonObject {
                hubScope.workspaceUri.takeIf { it.isNotBlank() }?.let { put("workspaceUri", it) }
                hubScope.projectId.takeIf { it.isNotBlank() }?.let { put("projectId", it) }
            },
            onFailure = { onDeclined() },
        )
    }
}
