package com.agclio.ui.chat


import com.agclio.data.session.draftCloudTransportRuntimeId
import com.agclio.data.agent.AgentConnection
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyBridgeService
import com.agclio.data.remote.AgyHubClient
import com.agclio.data.remote.AgyHubStatus
import com.agclio.data.remote.SlashCommandsCache
import com.agclio.data.remote.SystemConnectionState
import com.agclio.data.remote.dto.AskQuestionResponseItemDto
import com.agclio.data.remote.services.AgyHubPinnedOperation
import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.AgentMessageActionsBackend
import com.agclio.data.agent.MessageEditOutcome
import com.agclio.data.agent.AgentControl
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.toAgentControl
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgyQuotaGroups
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ArtifactSnapshot
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ModelGroupPrefs
import com.agclio.domain.model.ModelQuota
import com.agclio.domain.model.PendingToolApproval
import com.agclio.domain.model.QueuedMessage
import com.agclio.domain.model.QueuedMessageDelivery
import com.agclio.domain.model.QuotaAgent
import com.agclio.domain.model.QuotaSummaryResponse
import com.agclio.domain.model.ToolCall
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    internal val application: Application,
    private val scope: CoroutineScope,
    private val authPrefs: AuthPreferences,
    val rustBackend: RustAgentChatBackend,
    private val v2Services: AgclioV2ServicesClient,
    val agyHubClient: AgyHubClient = AgyHubClient(),
    val agyBridgeService: AgyBridgeService = AgyBridgeService.instance,
) : AgentChatOptionsBackend, AgentMessageActionsBackend {
    data class NativeVoiceStart(
        val conversationId: String,
        val localBinding: LocalServerManager.AgyHubRpcBinding?,
        val hubUrl: String,
        val isCurrent: () -> Boolean,
    )

    data class AgyDictationTarget(
        val hubUrl: String,
        val pinned: AgyHubPinnedOperation,
        val cascadeId: String?,
    )

    val systemConnectionState: StateFlow<SystemConnectionState> = agyBridgeService.systemConnectionState
    val hubStatus: StateFlow<AgyHubStatus> = agyBridgeService.hubStatus

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = combine(
        rustBackend.availableModels, _availableModels,
    ) { rust, facade -> rust.ifEmpty { facade } }
        .distinctUntilChanged().stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val enabledModels: StateFlow<List<AiModel>> = combine(availableModels, authPrefs.enabledModelIds) { models, enabled ->
        if (enabled.isNullOrEmpty()) models
        else models.filter { it.id in enabled || it.key in enabled }.ifEmpty { models }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())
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
        rustBackend.updateConfig(buildJsonObject { put("configId", JsonPrimitive(optionId)); put("value", value) })
    }
    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = rustBackend.isStreaming

    val isServerOnline: StateFlow<Boolean?> = hubStatus
        .map { when (it.status) { "online" -> true; "stopped", "error" -> false; else -> null } }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    val isBridgeOnline: StateFlow<Boolean?> = systemConnectionState
        .map { it.isBridgeOnline }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    val isReconnecting: StateFlow<Boolean> = systemConnectionState
        .map { !it.isBridgeOnline }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), false)

    val preferredModelName: StateFlow<String> = authPrefs.preferredModelName
        .map { it.orEmpty() }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), "")

    val isConversationsLoading: StateFlow<Boolean> = rustBackend.isLoadingConversation

    private val _artifacts = MutableStateFlow<List<ArtifactSnapshot>>(emptyList())
    val artifacts: StateFlow<List<ArtifactSnapshot>> = _artifacts.asStateFlow()

    val pendingApprovals: StateFlow<List<PendingToolApproval>> = combine(
        rustBackend.pendingApprovals, messages, rustBackend.currentConversation,
    ) { approvals, rows, conversation ->
        val id = conversation?.id ?: return@combine emptyList()
        val permissionRequests = approvals.filterNot { it.kind == "ask_question" || it.kind == "elicitation" }
        val active = permissionRequests.mapTo(HashSet()) { it.requestId }
        val matched = rows.asSequence().filter { it.conversationId == id }.flatMap { message ->
            message.toolCalls.asSequence().filter { it.id in active }.map { PendingToolApproval(it, message.id) }
        }.distinctBy { it.toolCall.id }.toMutableList()
        val matchedIds = matched.mapTo(HashSet()) { it.toolCall.id }
        val fallbackMsgId = rows.lastOrNull { it.conversationId == id }?.id ?: id
        permissionRequests.filter { it.requestId !in matchedIds }.forEach { item ->
            matched.add(
                PendingToolApproval(
                    toolCall = com.agclio.domain.model.ToolCall(
                        id = item.requestId,
                        name = item.kind.ifBlank { "tool" },
                        command = item.preview?.takeIf { it.isNotBlank() } ?: item.title,
                        status = "PENDING_APPROVAL",
                        interactionType = item.kind.takeIf { it.isNotBlank() },
                        actionTitle = item.title.takeIf { it.isNotBlank() },
                        nativeApprovalScopes = item.options.mapNotNull { option ->
                            option.id.takeIf { it.startsWith("scope:") }?.removePrefix("scope:")
                        }.ifEmpty { listOf("PERMISSION_SCOPE_ONCE") },
                    ),
                    messageId = fallbackMsgId,
                )
            )
        }
        matched
    }.distinctUntilChanged().stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _quotaSummary = MutableStateFlow<QuotaSummaryResponse?>(null)
    val quotaSummary: StateFlow<QuotaSummaryResponse?> = combine(
        _quotaSummary, RustBridgeControlStore.scopedAuthCatalog, rustBackend.currentConversation,
        rustBackend.nativeExt, AgentPersistentStorage.observeActiveProfile(application),
    ) { legacy, catalog, conversation, ext, _ ->
        val selectedRuntime = accountRuntimeId()
        val profile = if (AuthPreferences.isRemoteEndpoint()) AgentPersistentStorage.DEFAULT_PROFILE
            else AgentPersistentStorage.activeProfile(application)
        // A confirmed chat must not borrow the selected/default Hub while its native binding resolves.
        val existing = conversation?.takeIf { it.agent == AgentKind.AGY && it.acpProvider == null && !rustBackend.isDraft(it.id) }
        val boundRuntime = existing?.let { nativeRuntimeId(it.id) }
        if (existing != null && LocalServerManager.ownsAgyHub() && boundRuntime == null) return@combine null
        val runtime = boundRuntime ?: selectedRuntime
        val hub = (ext as? JsonObject)?.get("agyHub") as? JsonObject
        val generation = if (existing != null && (hub?.get("runtimeId") as? JsonPrimitive)?.contentOrNull == runtime)
            (hub?.get("generation") as? JsonPrimitive)?.contentOrNull
        else runtime?.let(LocalServerManager::currentAgyHubRpcBinding)?.generation?.toString()
        val status = RustBridgeControlStore.currentAuthRow(catalog, ProviderId.AGY, profile, runtime)
        val legacyVerified = runtime == selectedRuntime && presentedAccountScope == RustPublicServices.sharedBridgeScope() &&
            presentedAccount?.isCurrentAccount(selectedRuntime) == true
        projectScopedAgyQuotaSummary(status, generation, legacy.takeIf { legacyVerified }, _agyAuthInfo.value.email.takeIf { legacyVerified })
    }.distinctUntilChanged().stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)
    val quotas: StateFlow<List<ModelQuota>> = combine(
        availableModels, quotaSummary, ModelGroupPrefs.overrides(QuotaAgent.AGY),
        ModelGroupPrefs.pillWindow(QuotaAgent.AGY),
    ) { models, summary, overrides, window ->
        val groups = AgyQuotaGroups.groups(summary)
        models.mapNotNull { AgyQuotaGroups.groupOf(it, groups, overrides)?.toModelQuota(it.id, window) }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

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

    val queuedMessages = rustBackend.queuedMessages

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
        val submitted = _activeSideQuestion.value
        val origin = RustBridgeControlStore.captureAgySessionScope()
        val runtimeId = nativeRuntimeId(parentConversationId)
        val model = rustBackend.selectedModelId.value
        scope.launch {
            RustBridgeControlStore.agySessionAction(origin, parentConversationId, "AskSideQuestion", buildJsonObject {
                put("question", cleanQuestion)
                model.takeIf { it.isNotBlank() }?.let { put("modelEnum", it) }
                workspaceUri?.let { put("workspaceUri", it) }
                if (cloudProjectId != null) put("cloud", true)
            }, runtimeId).onSuccess { raw ->
                if (_activeSideQuestion.value !== submitted) return@onSuccess
                val receipt = raw as? JsonObject
                val sideId = (receipt?.get("sideCascadeId") as? JsonPrimitive)?.contentOrNull
                val accepted = receipt?.get("accepted") == JsonPrimitive(true) && !sideId.isNullOrBlank()
                _activeSideQuestion.value = submitted?.copy(
                    sideCascadeId = sideId, isRunning = false,
                    error = if (accepted) null else "Side question was not accepted.",
                )
            }.onFailure { err ->
                if (_activeSideQuestion.value === submitted) _activeSideQuestion.value = submitted?.copy(
                    isRunning = false, error = err.message ?: "Side question request failed.",
                )
            }
        }
    }
    fun clearPendingLoginUrl() { _pendingLoginUrl.value = null }
    fun isPendingLoginUrlCurrent(url: String): Boolean =
        _pendingLoginUrl.value == url && loginScopeCurrent?.invoke() == true
    fun clearAgyLoginIssue() { _agyLoginIssue.value = null }

    fun nativeRuntimeId(id: String): String? = rustBackend.sessionRuntimeId(id)

    fun activeHubUrl(@Suppress("UNUSED_PARAMETER") conversationId: String? = null): String =
        AuthPreferences.currentHubUrl

    fun modelOfChat(@Suppress("UNUSED_PARAMETER") conversationId: String): String =
        rustBackend.selectedModelId.value

    private var cloudHistoryObservation: Job? = null
    private var cloudHistoryRead: Job? = null

    private fun observeCloudHistory() {
        if (cloudHistoryObservation?.isActive == true) return
        cloudHistoryObservation = scope.launch {
            RustBridgeControlStore.agyCloudLoading.collect { loading ->
                if (!loading && RustBridgeControlStore.currentAgyCloudOwner() != null) rustBackend.refreshSessions()
            }
        }
    }

    private fun refreshCloudHistoryIfEnabled(prepare: Boolean = false) {
        if (!RustBridgeControlStore.agyCloudEnabled.value || cloudHistoryRead?.isActive == true) return
        cloudHistoryRead = scope.launch {
            // Read-only native flag/project warmup; local history has already been requested independently.
            RustBridgeControlStore.refreshAgyCloudProjects(prepare = prepare)
        }
    }

    fun start() {
        observeCloudHistory()
        rustBackend.refreshSessions()
        checkAgyAuthStatus()
        refreshCloudHistoryIfEnabled()
    }
    fun onDrawerOpened() {
        rustBackend.refreshSessions()
        refreshCloudHistoryIfEnabled(prepare = true)
    }
    fun onAppForegrounded() {
        rustBackend.onAppForegrounded()
        checkAgyAuthStatus()
        refreshCloudHistoryIfEnabled()
    }
    fun retryConnections() = rustBackend.retryConnections()
    fun dispose() {
        cloudHistoryObservation?.cancel(); cloudHistoryObservation = null
        cloudHistoryRead?.cancel(); cloudHistoryRead = null
        rustBackend.detach()
    }

    // Native account/catalog reads also work before a chat exists. A displayed
    // native chat owns its runtime; a draft or account page uses the selected Hub.
    private fun accountRuntimeId(): String? = if (LocalServerManager.ownsAgyHub()) {
        val active = rustBackend.currentConversation.value?.takeIf {
            it.agent == AgentKind.AGY && it.acpProvider == null && !rustBackend.isDraft(it.id)
        }
        if (active == null) {
            val draft = rustBackend.currentConversation.value
            if (draft?.isCloud == true)
                rustBackend.draftCloudTransportRuntimeId(draft.id)
            else RuntimeEnvironments.current(application).id
        } else nativeRuntimeId(active.id) ?: if (active.isCloud) null else RuntimeEnvironments.current(application).id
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
    private var loginScopeCurrent: (() -> Boolean)? = null

    init {
        observeQuotaReceipts()
        scope.launch {
            rustBackend.nativeExt.map {
                rustBackend.currentConversation.value?.id?.let(::nativeRuntimeId)
            }.distinctUntilChanged().collect { if (it != null) checkAgyAuthStatus() }
        }
        scope.launch {
            agyBridgeService.loginUrlEvents.collect { url ->
                if (url.isNotBlank() && loginScopeCurrent?.invoke() == true) {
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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeQuotaReceipts() {
        scope.launch {
            rustBackend.currentConversation.map { it?.takeIf { c -> c.agent == AgentKind.AGY && c.acpProvider == null && !rustBackend.isDraft(c.id) }?.id }
                .distinctUntilChanged().flatMapLatest { id ->
                    if (id == null) flowOf(null) else rustBackend.observeFocusedSnapshot(id)
                }.map { snap ->
                    val receipt = (snap?.nativeExt as? JsonObject)?.get("agyQuotaRefresh") as? JsonObject
                    if (snap == null || receipt == null) null else Triple(snap.key, snap.bridgeEpoch, receipt)
                }.distinctUntilChanged().collectLatest { observation ->
                    val (key, _, receipt) = observation ?: return@collectLatest
                    val runtime = (receipt["runtimeId"] as? JsonPrimitive)?.contentOrNull ?: return@collectLatest
                    val generation = (receipt["generation"] as? JsonPrimitive)?.contentOrNull ?: return@collectLatest
                    fun current() = rustBackend.currentConversation.value?.id == key.conversationId &&
                        nativeRuntimeId(key.conversationId) == runtime &&
                        ((rustBackend.nativeExt.value as? JsonObject)?.get("agyHub") as? JsonObject)?.let {
                            (it["generation"] as? JsonPrimitive)?.contentOrNull == generation
                        } == true
                    if (current()) RustBridgeControlStore.readScopedAuthStatus(ProviderId.AGY, runtime, key.profile,
                        probe = false, mayPublish = ::current)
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
            _isAuthBusy.value = loginJob?.isActive == true
            if (reportFailure) it.message?.let(_authFeedbackMessage::tryEmit)
            return
        }
        val binding = runtimeId?.let(LocalServerManager::currentAgyHubRpcBinding)
        var launched: Job? = null
        launched = scope.launch(pinned) {
            _isAuthBusy.value = showAuthBusy || loginJob?.isActive == true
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
                            response.quotaSummary?.let { _quotaSummary.value = it }
                            // This aggregate Rust account response already uses the same native model projector as control_catalog. No second Hub query.
                            response.models?.let { models ->
                                _availableModels.value = models
                                AgyHubClient.updateModelRegistry(models)
                            }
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
                if (accountRead === launched) {
                    accountRead = null
                    _isAuthBusy.value = loginJob?.isActive == true
                }
            }
        }
        accountRead = launched
    }

    fun loginToAgyHub(targetRuntimeId: String? = null) {
        if (loginJob?.isActive == true) return
        val local = LocalServerManager.ownsAgyHub()
        val runtimeId = targetRuntimeId ?: accountRuntimeId()
        val runtime = runtimeId?.let { RuntimeEnvironments.byId(application, it) }
        val profile = if (local) AgentPersistentStorage.activeProfile(application) else AgentPersistentStorage.DEFAULT_PROFILE
        val destination = AuthPreferences.currentBridgeHttpUrl
        fun current() = local == LocalServerManager.ownsAgyHub() && destination == AuthPreferences.currentBridgeHttpUrl &&
            (!local || (runtime != null && RuntimeEnvironments.byId(application, runtime.id)?.identity == runtime.identity &&
                AgentPersistentStorage.activeProfile(application) == profile &&
                if (targetRuntimeId != null) RuntimeEnvironments.current(application).identity == runtime.identity
                else accountRuntimeId() == runtimeId))
        agyBridgeService.clearNativeLoginFeedback()
        _pendingLoginUrl.value = null
        _agyLoginIssue.value = null
        val launched = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            _isAuthBusy.value = true
            try {
                val result = admitNativeAgyLogin(
                    local, runtimeId, ::current,
                    wakeHost = { LocalServerManager.prepareLocalChatHost(application) },
                    wakeHub = { LocalServerManager.prepareAgyChat(application, it) },
                    dispatchNative = {
                        val pinned = captureAccountTarget(runtimeId, strictAccount = false)
                        loginScopeCurrent = { current() && runCatching { pinned.verify() }.isSuccess }
                        withContext(pinned) { agyHubClient.login(profile = profile) }.getOrThrow()
                    },
                )
                check(current()) { "AGY 登录所属运行环境已变化，请重新登录。" }
                if (result == null || result.signedIn) {
                    _pendingLoginUrl.value = null
                    agyBridgeService.clearNativeLoginFeedback()
                    if (runtimeId == accountRuntimeId()) checkAgyAuthStatus(userInitiated = result?.signedIn == true)
                } else {
                    _agyLoginIssue.value = AgyLoginIssue(
                        message = result.message.orEmpty().ifBlank { "登录未完成，请重试或检查浏览器授权状态。" },
                        verificationUrl = result.verificationUrl,
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (cancelled is kotlinx.coroutines.TimeoutCancellationException)
                    _agyLoginIssue.value = AgyLoginIssue(message = "AGY Hub 启动或原生登录超时。")
                else throw cancelled
            } catch (failure: Exception) {
                _agyLoginIssue.value = AgyLoginIssue(message = failure.message ?: "AGY 原生登录失败")
            } finally {
                if (loginJob === kotlinx.coroutines.currentCoroutineContext()[Job]) {
                    loginJob = null
                    loginScopeCurrent = null
                    _isAuthBusy.value = false
                }
            }
        }
        loginJob = launched
        launched.start()
    }

    fun cancelAgyLogin() {
        loginJob?.cancel()
        loginJob = null
        loginScopeCurrent = null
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
                val profile = if (LocalServerManager.ownsAgyHub()) AgentPersistentStorage.activeProfile(application)
                    else AgentPersistentStorage.DEFAULT_PROFILE
                withContext(pinned) { agyHubClient.authLogout(profile = profile) }
                    .onSuccess { checkAgyAuthStatus() }
                    .onFailure { err ->
                        err.message?.let { _authFeedbackMessage.tryEmit(it) }
                    }
            } finally {
                _isAuthBusy.value = false
            }
        }
    }

    suspend fun ensureAgyHubReadyForDictation(conversationId: String?): Result<AgyDictationTarget> = runCatching {
        val cid = conversationId?.trim()?.takeIf { it.isNotBlank() }
        val manager = LocalServerManager
        val local = manager.ownsAgyHub()
        val draft = cid?.let(rustBackend::isDraft) == true
        val route = agyDictationServiceRoute(
            nativeCascadeId = cid,
            isDraft = draft,
            local = local,
            selectedRuntimeId = if (local) RuntimeEnvironments.current(application).id else null,
            nativeRuntimeId = if (local && cid != null && !draft) {
                nativeRuntimeId(cid) ?: manager.agyHubCascadeRuntimeId(application, cid)
            } else null,
        )
        val target = route.runtimeId
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            manager.prepareLocalChatHost(application)
            // The APP already owns the actual 45-second startup and its errors.
            // A nested 20-second timeout used to abandon a cold AGY service.
            manager.prepareAgyChat(application, target)
        }
        val pinned = AgyHubPinnedOperation.capture(target)
        val localBinding = if (local) {
            checkNotNull(target?.let { manager.currentAgyHubRpcBinding(it) }) {
                "The original AGY Hub instance is unavailable."
            }
        } else null
        val hubUrl = localBinding?.let { "http://127.0.0.1:${it.port}" } ?: activeHubUrl(cid)
        pinned.verify()
        AgyDictationTarget(hubUrl, pinned, route.cascadeId)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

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
            it.agent == AgentKind.AGY && it.acpProvider == null && !it.readOnly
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

    /**
     * A real Rust request may arrive before its matching transcript message. Reply to the exact
     * request that rendered the card, including that case; never use a fabricated tool's command.
     */
    internal fun answerComposerApproval(
        conversationId: String,
        approval: com.agclio.data.session.ApprovalItem,
        allow: Boolean,
        approvalScope: String?,
        reason: String?,
    ): Boolean = rustBackend.respondCurrentApproval(
        conversationId = conversationId,
        approval = approval,
        result = agyComposerApprovalReply(
            allow, approvalScope ?: defaultApprovalScope.value, reason,
        ),
        onFailure = ::reportNativeActionFailure,
    )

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
        // Cancelling a running command is not answering a pending permission.
        rustBackend.dispatchCurrentAgyAction(conversation.id, "CancelCascadeSteps", buildJsonObject {
            put("stepIndices", buildJsonArray { add(step) })
        })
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

    override fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) =
        sendQueuedNow(queuedMessageId)

    override fun deleteQueued(conversation: Conversation, queuedMessageId: String) =
        deleteQueued(queuedMessageId)

    override fun retryMessage(conversation: Conversation, target: ChatMessage): Boolean {
        retryMessage(target.id)
        return true
    }

    override fun editUserMessage(
        conversation: Conversation,
        target: ChatMessage,
        onOutcome: (MessageEditOutcome) -> Unit,
    ) = revertAndEditLastUserMessage(target) { onOutcome(MessageEditOutcome.RestoredInPlace(it)) }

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
    fun startPersistentStream(conversationId: String) {
        val focused = rustBackend.currentConversation.value ?: return
        if (focused.id != conversationId || focused.agent != AgentKind.AGY || focused.acpProvider != null ||
            rustBackend.isDraft(conversationId) || rustBackend.isLoadingConversation.value) return
        if (rustBackend.controls(conversationId)?.connection != AgentConnection.READY) {
            rustBackend.selectConversation(conversationId)
        }
    }

    internal fun commandScope(hubUrl: String, conversation: Conversation?): SlashCommandsCache.Scope {
        val existing = conversation?.id?.takeUnless(rustBackend::isDraft)
        val runtime = if (!AuthPreferences.isRemoteEndpoint()) {
            if (existing == null) RuntimeEnvironments.current(application).id else nativeRuntimeId(existing)
        } else null
        return agyCommandScope(hubUrl, conversation, existing, runtime)
    }

    fun requestContextCompaction(hubScope: SlashCommandsCache.Scope?, onDeclined: () -> Unit): Boolean {
        val conversation = rustBackend.currentConversation.value ?: return false
        if (hubScope == null || hubScope.cascadeId != conversation.id ||
            commandScope(AuthPreferences.currentHubUrl, conversation) != hubScope) return false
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
