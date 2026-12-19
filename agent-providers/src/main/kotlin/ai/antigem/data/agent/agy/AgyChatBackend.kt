package ai.antigem.data.agent.agy

import ai.antigem.core.resources.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AgyChatModelPrefs
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import android.util.Log
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.domain.model.agyReasoningVariants
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.domain.model.PendingToolApproval
import kotlinx.coroutines.CoroutineScope

/**
 * Antigravity (agy --hub) chat backend: conversation sync, live trajectory stream, prompts, approvals,
 * auth, models and quotas. Moved out of ChatViewModel unchanged; it writes the on-screen chat state into [store].
 */
class AgyChatBackend(
    internal val application: Application,
    internal val backendScope: CoroutineScope,
    internal val authPrefs: AuthPreferences,
    internal val store: ChatSessionStore,
    internal val isNetworkConnectedProvider: () -> Boolean,
    internal val onHubOnline: () -> Unit,
    internal val uiHooks: ai.antigem.data.agent.AgentUiHooks = ai.antigem.data.agent.AgentUiHooks.NoOp
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.AGY

    internal val _conversations = store.conversations

    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    internal val _currentConversation = store.currentConversation

    override val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    internal val _messages = store.messages

    // A send-now belongs to the visible feed until the native trajectory echoes its exact id.
    // Keep these local rows out of the shared transcript and its caches.
    internal val pendingSupplements = MutableStateFlow<Map<QueueKey, ChatMessage>>(emptyMap())
    internal var supplementSettleJob: Job? = null

    override val messages: StateFlow<List<ChatMessage>> = combine(
        _messages, _currentConversation, pendingSupplements
    ) { native, current, pending ->
        if (current == null || current.agent != AgentKind.AGY || current.acpProvider != null || pending.isEmpty()) native
        else {
            val origin = conversationQueueOrigin(current.id)
            withPendingAgySupplements(native, pending.filterKeys {
                it.conversation == current.id && it.origin == origin
            }.values.toList())
        }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    internal val _conversationError = store.conversationError

    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    internal val _userEmail = store.userEmail

    internal val _attachments = store.attachments

    internal val _terminatedToolDialog = store.terminatedToolDialog

    internal fun isNetworkConnected(): Boolean = isNetworkConnectedProvider()

    val agyBridgeService = ai.antigem.data.remote.AgyBridgeService.instance

    val systemConnectionState: StateFlow<ai.antigem.data.remote.SystemConnectionState> = agyBridgeService.systemConnectionState

    val hubStatus: StateFlow<ai.antigem.data.remote.AgyHubStatus> = agyBridgeService.hubStatus

    val agyHubClient = ai.antigem.data.remote.AgyHubClient()

    val securityManager = AgySecuritySettingsManager(application, backendScope, agyHubClient, store)

    val localTeam = AgyLocalTeam(this)

    val trajectoryEngine = ai.antigem.domain.chat.TrajectoryEngine(application)

    internal val _hasReceivedInitialSync = MutableStateFlow(false)

    val hasReceivedInitialSync: StateFlow<Boolean> = _hasReceivedInitialSync.asStateFlow()

    internal val _isConversationsLoading = MutableStateFlow(true)

    val isConversationsLoading: StateFlow<Boolean> = _isConversationsLoading.asStateFlow()

    val artifacts: StateFlow<List<ai.antigem.domain.model.ArtifactSnapshot>> = trajectoryEngine.artifacts

    override val runState: StateFlow<ai.antigem.domain.model.AgentRunSnapshot> = trajectoryEngine.runState

    override val contextState: StateFlow<ai.antigem.domain.model.ContextWindowState> = trajectoryEngine.contextState

    override val sessionUsage: StateFlow<ai.antigem.domain.model.SessionUsageSummary> = trajectoryEngine.sessionUsage

    val pendingApprovals: StateFlow<List<PendingToolApproval>> = _messages.map { msgs ->
        msgs.filter { it.role == ai.antigem.domain.model.MessageRole.ASSISTANT }
            .flatMap { msg ->
                msg.toolCalls.filter { it.status == "PENDING_APPROVAL" && it.toolType != ai.antigem.domain.model.ToolType.ASK_CHOICE }
                    .distinctBy { it.trajectoryId to it.stepIndex }
                    .map { PendingToolApproval(it, msg.id) }
            }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    internal val _isStreaming = MutableStateFlow(false)

    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())

    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    /** The model each chat was last given (the picker shows it when the chat is opened). */
    internal val chatModels = java.util.concurrent.ConcurrentHashMap<String, String>()

    init {
        // the usage pill under a reply names its model, as the "Switched to …" divider does
        trajectoryEngine.modelDisplayName = { id ->
            _availableModels.value.firstOrNull { it.id == id || it.key == id }?.displayName?.takeIf { it.isNotBlank() } ?: id
        }
    }

    internal val _enabledModelIds = MutableStateFlow<Set<String>?>(null)

    val enabledModelIds: StateFlow<Set<String>?> = _enabledModelIds.asStateFlow()

    internal val _enabledModels = MutableStateFlow<List<AiModel>>(emptyList())

    val enabledModels: StateFlow<List<AiModel>> = _enabledModels.asStateFlow()

    internal val _isRefreshingModels = MutableStateFlow(false)

    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    internal val _selectedModelId = MutableStateFlow("")

    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    /** The model the user last picked (the saved default); new chats start on it. */
    @Volatile internal var pickedModelId = ""

    val preferredModelName: StateFlow<String> = authPrefs.preferredModelName
        .map { it ?: "" }
        .stateIn(backendScope, SharingStarted.Eagerly, "")

    internal val _quotas = MutableStateFlow<List<ModelQuota>>(emptyList())

    val quotas: StateFlow<List<ModelQuota>> = _quotas.asStateFlow()

    internal val _quotaSummary = MutableStateFlow<ai.antigem.domain.model.QuotaSummaryResponse?>(null)

    val quotaSummary: StateFlow<ai.antigem.domain.model.QuotaSummaryResponse?> = _quotaSummary.asStateFlow()

    internal val bootCache = AgyBootCache(application)

    /** Live state for an inline `/btw` side question branched off the active conversation. */
    data class SideQuestionState(
        val parentConversationId: String,
        val sideCascadeId: String? = null,
        val question: String,
        val answer: String = "",
        val isRunning: Boolean = true,
        val error: String? = null,
        val toolCallCount: Int = 0
    )

    internal val _activeSideQuestion = MutableStateFlow<SideQuestionState?>(null)
    val activeSideQuestion: StateFlow<SideQuestionState?> = _activeSideQuestion.asStateFlow()

    internal var sideQuestionJob: Job? = null

    fun dismissSideQuestion() = dismissSideQuestionImpl()

    init {
        chatModels.putAll(AgyChatModelPrefs.loadAll(application))
        // moving a model to another quota group, or switching the pill between 5h and 7d, updates the pill right away
        ai.antigem.domain.model.ModelGroupPrefs.init(application)
        restoreBootCache()
        backendScope.launch {
            combine(
                ai.antigem.domain.model.ModelGroupPrefs.overrides(ai.antigem.domain.model.QuotaAgent.AGY),
                ai.antigem.domain.model.ModelGroupPrefs.pillWindow(ai.antigem.domain.model.QuotaAgent.AGY)
            ) { _, _ -> }.collect { recomputeQuotas() }
        }
    }

    internal val _isLoadingConversation = MutableStateFlow(true)

    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    fun setModelEnabled(modelId: String, isEnabled: Boolean) = setModelEnabledImpl(modelId, isEnabled)

    internal val _bridgeStatusMessage = MutableStateFlow<String?>(null)

    val bridgeStatusMessage: StateFlow<String?> = _bridgeStatusMessage.asStateFlow()

    internal val knownDaemonCascadeIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // Creation is a lifecycle fact, not a conversation title. Retain drafts
    // across a failed first send until the Hub confirms creation.
    internal val unstartedCascadeIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    internal val protectedChineseAutoTitleIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun nativeRuntimeId(id: String): String? =
        ai.antigem.data.local.LocalServerManager.agyHubCascadeRuntimeId(application, id)

    @Volatile
    internal var isPromptInFlight = false

    @Volatile
    internal var hasSeenTurnActivity = false

    @Volatile
    internal var hasStartedRunning = false

    internal val _isServerOnline = MutableStateFlow<Boolean?>(null)

    val isServerOnline: StateFlow<Boolean?> = _isServerOnline.asStateFlow()

    internal val _isReconnecting = MutableStateFlow(false)

    val isReconnecting: StateFlow<Boolean> = _isReconnecting.asStateFlow()

    internal val _isBridgeOnline = MutableStateFlow<Boolean?>(null)

    val isBridgeOnline: StateFlow<Boolean?> = _isBridgeOnline.asStateFlow()

    internal var bridgeHealthJob: Job? = null

    fun checkBridgeHealth() = checkBridgeHealthImpl()

    internal val _agyAuthInfo = MutableStateFlow(ai.antigem.data.remote.AgyHubClient.AgyAuthInfo(status = ai.antigem.data.remote.AgyHubClient.AgyAuthStatus.CHECKING))

    val agyAuthInfo: StateFlow<ai.antigem.data.remote.AgyHubClient.AgyAuthInfo> = _agyAuthInfo.asStateFlow()

    internal val _isAuthBusy = MutableStateFlow(false)

    val isAuthBusy: StateFlow<Boolean> = _isAuthBusy.asStateFlow()

    internal val _authFeedbackMessage = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 1)

    val authFeedbackMessage: SharedFlow<String> = _authFeedbackMessage.asSharedFlow()

    internal val _pendingLoginUrl = MutableStateFlow<String?>(null)

    val pendingLoginUrl: StateFlow<String?> = _pendingLoginUrl.asStateFlow()

    fun clearPendingLoginUrl() {
        _pendingLoginUrl.value = null
    }

    /** Why agy refused the account after the Google sign-in; [verificationUrl] only when the account can fix it there. */
    data class AgyLoginIssue(val message: String, val verificationUrl: String? = null)

    internal val _agyLoginIssue = MutableStateFlow<AgyLoginIssue?>(null)

    val agyLoginIssue: StateFlow<AgyLoginIssue?> = _agyLoginIssue.asStateFlow()

    fun clearAgyLoginIssue() {
        _agyLoginIssue.value = null
    }

    internal var loginRpcJob: Job? = null

    internal val loginRevision = java.util.concurrent.atomic.AtomicLong()

    internal val authReadRevision = java.util.concurrent.atomic.AtomicLong()

    internal val quotaReadRevision = java.util.concurrent.atomic.AtomicLong()

    internal var lastAuthCheckTimeMs = 0L

    fun onDrawerOpened() = onDrawerOpenedImpl()

    fun cancelAgyLogin() = cancelAgyLoginImpl()

    /** [accountChanged]: the agy login was swapped; quotas and models are reloaded for the new account. */
    fun checkAgyAuthStatus(userInitiated: Boolean = false, accountChanged: Boolean = false) = checkAgyAuthStatusImpl(userInitiated, accountChanged)

    /** An active login already observes its originating endpoint. */
    fun onLoginCallbackForwarded() = onLoginCallbackForwardedImpl()

    fun loginToAgyHub() = loginToAgyHubImpl()

    fun logoutFromAgyHub() = logoutFromAgyHubImpl()

    internal val _activeInstances = MutableStateFlow<List<ai.antigem.data.remote.AgyActiveInstance>>(emptyList())

    val activeInstances: StateFlow<List<ai.antigem.data.remote.AgyActiveInstance>> = _activeInstances.asStateFlow()

    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        _activeInstances,
        _conversations
    ) { instances, convs ->
        instances.isNotEmpty() || convs.any { it.isRunning || it.notFullyIdle || it.hasActivity }
    }.stateIn(backendScope, SharingStarted.WhileSubscribed(5000), false)

    // Conversation running & background states derived from the sidebar summary stream (_conversations) and the
    // open chat's live stream (StreamAgentStateUpdates). Both use the hub rule (`status == RUNNING`) for running,
    // and `!fullyIdle` / `hasActivity` for background work. Without a stream frame yet, the summary decides.
    internal data class StreamRunState(val conversationId: String, val loopRunning: Boolean, val fullyIdle: Boolean)

    internal val _streamRun = MutableStateFlow<StreamRunState?>(null)

    internal val quotaAfterRunJobs = mutableMapOf<String?, Job>()

    init {
        // The last running chat in each environment owns its own quota refresh.
        backendScope.launch {
            fun owner(id: String): String? =
                if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) nativeRuntimeId(id) else null
            var previous = emptySet<String?>()
            combine(_conversations, _streamRun) { chats, stream ->
                buildSet<String?> {
                    chats.filter { it.isRunning }.forEach { add(owner(it.id)) }
                    stream?.takeIf { it.loopRunning }?.let { add(owner(it.conversationId)) }
                }
            }.distinctUntilChanged().collect { running ->
                (previous - running).forEach { id ->
                    if (id != null || !ai.antigem.data.local.LocalServerManager.ownsAgyHub())
                        refreshQuotaAfterRun(id)
                }
                previous = running
            }
        }
    }

    // A just-sent (not queued) message shows the chat as running right away, until the stream confirms it
    // (the hub web UI does the same), so the Send button turns into Stop at once.
    internal data class OptimisticSend(val conversationId: String, val tag: String)

    internal val _optimisticSend = MutableStateFlow<OptimisticSend?>(null)

    internal var optimisticTimeoutJob: Job? = null

    val isCurrentChatActivelyRunning: StateFlow<Boolean> = combine(
        _conversations,
        _currentConversation,
        systemConnectionState,
        _streamRun,
        _optimisticSend
    ) { convList, current, conn, stream, optimistic ->
        val curId = current?.id ?: return@combine false
        if (!conn.isHubOnline) return@combine false
        if (optimistic?.conversationId == curId) return@combine true
        stream?.takeIf { it.conversationId == curId }?.loopRunning
            ?: (convList.find { it.id == curId } ?: current).isRunning
    }.distinctUntilChanged()

    .stateIn(backendScope, SharingStarted.Eagerly, false)

    val isCurrentChatBackgroundActive: StateFlow<Boolean> = combine(
        combine(_conversations, _currentConversation, ::Pair),
        systemConnectionState,
        _activeInstances,
        _streamRun,
        isCurrentChatActivelyRunning
    ) { (convList, current), conn, instances, stream, activelyRunning ->
        val curId = current?.id ?: return@combine false
        val conv = convList.find { it.id == curId } ?: current
        val activeInst = instances.find { it.conversationId == curId }
        val streamBusy = stream?.takeIf { it.conversationId == curId }?.let { !it.fullyIdle } == true
        // a summary still RUNNING while the loop is idle is background work (subagents, background tasks)
        conn.isHubOnline && !activelyRunning &&
            (streamBusy || conv.isRunning || conv.notFullyIdle || conv.hasActivity || activeInst != null)
    }.distinctUntilChanged()

    .stateIn(backendScope, SharingStarted.Eagerly, false)

    // ---- queued messages (sent while the agent was working; the daemon delivers them when it is done)
    internal val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())

    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()

    // queued sends from this app the daemon's queue does not list yet: chat id → (client tag → entry)
    internal val localQueued = java.util.concurrent.ConcurrentHashMap<String, LinkedHashMap<String, ai.antigem.domain.model.QueuedMessage>>()

    // Never hide a native queued entry just because an operation was sent.
    // An ambiguous promotion is not retried: the first send may already have been accepted.
    internal data class QueueOrigin(val hub: String, val bridge: String, val host: String?,
        val generation: Long?, val account: Long, val execution: Long, val runtimeId: String?)

    internal data class QueueKey(val origin: QueueOrigin, val conversation: String, val message: String)

    internal val queueActions = java.util.concurrent.ConcurrentHashMap.newKeySet<QueueKey>()

    internal val promotedOrUncertain = java.util.concurrent.ConcurrentHashMap.newKeySet<QueueKey>()

    fun conversationSecurityProject(conversation: Conversation?): AgyHubClient.ProjectItem? =
        securityManager.projectFor(conversation, unstarted = conversation?.id in unstartedCascadeIds)

    fun canConfigureConversationSecurity(conversation: Conversation?): Boolean =
        securityManager.settingsMatchConversation(conversation, unstarted = conversation?.id in unstartedCascadeIds)

    /** Read-only projection of model variants and the currently bound Hub security settings. */
    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> = observeChatOptionsImpl(modelId)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) = selectChatOptionImpl(conversationId, modelId, optionId, choiceId)

    override fun confirmedChatOptionsScope(): Any? = confirmedChatOptionsScopeImpl()

    override fun selectConfirmedChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String,
                                           onComplete: (Boolean) -> Unit) = selectConfirmedChatOptionImpl(conversationId, modelId, optionId, choiceId, onComplete)

    internal data class AccountPresentation(
        val models: List<AiModel>,
        val summary: ai.antigem.domain.model.QuotaSummaryResponse?,
        val auth: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo,
        val username: String?,
        val modelId: String
    )

    internal val accountPresentations = mutableMapOf<String, Pair<QueueOrigin, AccountPresentation>>()

    internal var presentedOrigin: QueueOrigin? = null

    val connectionState: StateFlow<ai.antigem.data.remote.BridgeConnectionState> = combine(_isServerOnline, isCurrentChatActivelyRunning) { online, streaming ->
        when {
            online == false -> ai.antigem.data.remote.BridgeConnectionState.OFFLINE_ERROR
            streaming -> ai.antigem.data.remote.BridgeConnectionState.STREAMING
            online == true -> ai.antigem.data.remote.BridgeConnectionState.CONNECTED_READY
            else -> ai.antigem.data.remote.BridgeConnectionState.CONNECTING
        }
    }.stateIn(backendScope, SharingStarted.Eagerly, ai.antigem.data.remote.BridgeConnectionState.CONNECTING)

    internal var streamingJob: Job? = null

    internal var persistentStreamJob: Job? = null

    @Volatile internal var activeStreamConversationId: String? = null

    @Volatile internal var currentTurnStartStep: Int = 0

    @Volatile internal var totalStepsCount: Int = 0

    @Volatile internal var currentAssistantMsgId: String? = null

    @Volatile internal var currentTrajectoryId: String = ""

    private val monitoringStarted = AtomicBoolean(false)

    /** Starts hub monitoring, conversation sync and auth checks (formerly ChatViewModel.init). */
    fun start() {
        // The ViewModel owns these observers. A native Hub stop/start changes
        // their observed binding, not the lifetime of the observers themselves.
        if (monitoringStarted.compareAndSet(false, true)) startImpl()
    }

    fun refreshActiveInstances() = refreshActiveInstancesImpl()

    fun terminateInstance(conversationId: String) = terminateInstanceImpl(conversationId)

    internal var syncJob: Job? = null

    internal var cloudSyncJob: Job? = null

    internal val summariesLock = Any()

    /**
     * Keeps the Antigravity cloud chats (Remote Agents) in the chat list, next to the hub's own. Quietly does nothing
     * for an account or hub without cloud agents.
     */
    @Volatile internal var cloudSyncHealthy = false

    fun syncAgyConversations(force: Boolean = false) = syncAgyConversationsImpl(force)

    /**
     * Retries all connections: both sidebar conversation list and active chat stream
     */
    override fun retryConnections() = retryConnectionsImpl()

    /**
     * Called when the app comes into focus / foreground.
     * Checks both RPC streams and reconnects if dropped.
     */
    override fun onAppForegrounded() = onAppForegroundedImpl()

    fun canChangeWorkspace(conversationId: String): Boolean =
        conversationId.isBlank() || (!knownDaemonCascadeIds.contains(conversationId) && _messages.value.isEmpty())

    fun onProjectChanged(projectPath: String) = onProjectChangedImpl(projectPath)

    override fun startNewChat() = startNewChatImpl()

    override fun selectConversation(id: String) = selectConversationImpl(id)

    /**
     * The project chooser picked a cloud project ([projectId]) or a local one (null). New chats start there, and the
     * chat on screen moves there too while nothing was sent in it yet.
     */
    fun setNewChatCloudProject(projectId: String?) = setNewChatCloudProjectImpl(projectId)

    /** Active HTTP hub URL for [conversationId] (local managed port when owned, else remote hub URL). */
    fun activeHubUrl(conversationId: String? = null): String =
        (if (conversationId.isNullOrBlank()) queueOrigin() else conversationQueueOrigin(conversationId)).hub

    fun startPersistentStream(conversationId: String) = startPersistentStreamImpl(conversationId)

    data class NativeVoiceStart(
        val conversationId: String,
        val localBinding: LocalServerManager.AgyHubRpcBinding?,
        val hubUrl: String,
        val isCurrent: () -> Boolean,
    )

    /** Prepares an existing AGY draft or history entry without changing its runtime ownership rules. */
    suspend fun ensureCascadeStartedForVoice(conversationId: String): Result<NativeVoiceStart> {
        val cid = conversationId.trim()
        val conv = (_currentConversation.value?.takeIf { it.id == cid }
            ?: _conversations.value.firstOrNull { it.id == cid })
            ?.takeIf { cid.isNotBlank() && it.agent == AgentKind.AGY && it.acpProvider == null && !it.paseo }
            ?: return Result.failure(IllegalStateException("Open an AGY Hub chat before starting native voice."))
        if (conv.isCloud || !conv.cloudProjectId.isNullOrBlank()) {
            return Result.failure(IllegalStateException("cloud_chat_no_voice"))
        }
        val isKnownOnDaemon = cid in knownDaemonCascadeIds ||
            (cid !in unstartedCascadeIds && conv.stepCount > 0)
        val newAllowed = !isKnownOnDaemon && cid in unstartedCascadeIds
        val manager = LocalServerManager
        val local = manager.ownsAgyHub()
        val target = targetRuntime(conv)
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            withTimeoutOrNull(45_000L) {
                manager.ensureAgyHubStarted(application, target)?.join()
                manager.agyHubStatuses.first { statuses ->
                    statuses[target]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                }
            }
        }
        val pinned = runCatching {
            checkCascadeOwner(conv, newAllowed = newAllowed, runtimeId = target)
            ai.antigem.data.remote.services.AgyHubPinnedOperation.capture(target)
        }.getOrElse { return Result.failure(it) }
        val localBinding = if (local) {
            target?.let { manager.currentAgyHubRpcBinding(it) }
                ?.takeIf { it.loggedIn != false && it.port > 0 && it.csrf.isNotBlank() }
                ?: return Result.failure(IllegalStateException("AGY Hub is not ready for voice."))
        } else null
        val hubUrl = localBinding?.let { "http://127.0.0.1:${it.port}" } ?: activeHubUrl(cid)
        if (isKnownOnDaemon && local && !localCascadeMatches(cid)) {
            return Result.failure(IllegalStateException("AGY 会话所属环境尚未连接或无法确认，请恢复原环境。"))
        }

        if (!isKnownOnDaemon) {
            val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(modelOfChat(cid))
            val convWorkspace = conv.workspaceUri.orEmpty()
            val workspaceUri = if (convWorkspace.isBlank()) "" else {
                val path = convWorkspace.removePrefix("file://")
                val runtime = pinned.runtimeId?.let {
                    ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
                }
                val mapped = if (runtime == null) path else
                    ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, runtime, path)
                "file://$mapped"
            }
            val startRes = kotlinx.coroutines.withContext(Dispatchers.IO + pinned) {
                agyHubClient.startCascade(
                    cascadeId = cid,
                    modelEnum = modelEnum,
                    workspaceUri = workspaceUri,
                    hubUrl = hubUrl,
                    cloudProjectId = conv.cloudProjectId,
                )
            }
            if (startRes.isFailure && !isAlreadyOnHub(startRes.exceptionOrNull()?.message)) {
                return Result.failure(startRes.exceptionOrNull() ?: IllegalStateException("Failed to start AGY conversation for voice."))
            }
        }
        currentCoroutineContext().ensureActive()
        runCatching { pinned.verify() }.getOrElse { return Result.failure(it) }
        if (!isKnownOnDaemon && local && !rememberCascadeOwner(cid, pinned.runtimeId)) {
            return Result.failure(IllegalStateException("Unable to verify the AGY voice conversation's runtime."))
        }
        knownDaemonCascadeIds.add(cid)
        unstartedCascadeIds.remove(cid)
        val verifyCurrent: () -> Boolean = { runCatching { pinned.verify() }.isSuccess }
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            if (verifyCurrent()) startPersistentStream(cid)
        }
        return Result.success(NativeVoiceStart(cid, localBinding, hubUrl, verifyCurrent))
    }

    data class AgyDictationTarget(
        val hubUrl: String,
        val pinned: ai.antigem.data.remote.services.AgyHubPinnedOperation,
    )

    suspend fun ensureAgyHubReadyForDictation(conversationId: String): Result<AgyDictationTarget> = runCatching {
        val cid = conversationId.trim()
        val conv = if (cid.isBlank()) null else {
            (_currentConversation.value?.takeIf { it.id == cid }
                ?: _conversations.value.firstOrNull { it.id == cid })
                ?.takeIf { it.agent == AgentKind.AGY && it.acpProvider == null && !it.paseo }
        }
        val manager = LocalServerManager
        val local = manager.ownsAgyHub()
        val target = if (local) {
            if (conv != null && !conv.isCloud) targetRuntime(conv)
            else if (conv == null) ai.antigem.data.local.RuntimeEnvironments.current(application).id
            else null
        } else null
        if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
            withTimeoutOrNull(15_000L) {
                manager.ensureAgyHubStarted(application, target)?.join()
                manager.agyHubStatuses.first { statuses ->
                    statuses[target]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                }
            }
        }
        val pinned = ai.antigem.data.remote.services.AgyHubPinnedOperation.capture(target)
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
            val conv = if (cid.isBlank()) null else {
                (_currentConversation.value?.takeIf { it.id == cid }
                    ?: _conversations.value.firstOrNull { it.id == cid })
                    ?.takeIf { it.agent == AgentKind.AGY && it.acpProvider == null && !it.paseo }
            }
            val target = if (conv != null && !conv.isCloud) targetRuntime(conv)
                else if (conv == null) ai.antigem.data.local.RuntimeEnvironments.current(application).id
                else null
            val localBinding = target?.let { manager.currentAgyHubRpcBinding(it) }
                ?.takeIf { it.loggedIn != false && it.port > 0 && it.csrf.isNotBlank() }
                ?: return null
            return "http://127.0.0.1:${localBinding.port}" to localBinding
        }
        return activeHubUrl(cid).takeIf { it.isNotBlank() }?.let { it to null }
    }

    override fun deleteConversation(id: String) = deleteConversationImpl(id)

    /** Renames a chat: the daemon stores the title in its annotations and the summaries stream pushes it back. */
    override fun renameConversation(id: String, title: String) = renameConversationImpl(id, title)

    /** Archives / unarchives a chat: the daemon stores it in the chat's annotations and the summaries stream pushes it back. */
    override fun setArchived(id: String, archived: Boolean) = setArchivedImpl(id, archived)

    override fun forkConversation(id: String) = forkConversationImpl(id, forkAtStepIndex = null)

    fun forkConversation(id: String, forkAtStepIndex: Int?) = forkConversationImpl(id, forkAtStepIndex)

    fun setPinned(id: String, pinned: Boolean) = setPinnedImpl(id, pinned)

    fun setMarkedAsUnread(id: String, unread: Boolean) = setMarkedAsUnreadImpl(id, unread)

    fun markConversationViewed(id: String, viewedAtMs: Long = System.currentTimeMillis()) =
        markConversationViewedImpl(id, viewedAtMs)

    internal fun persistChatModel(chatId: String, modelId: String) {
        if (chatId.isBlank() || modelId.isBlank()) return
        chatModels[chatId] = modelId
        AgyChatModelPrefs.put(application, chatId, modelId)
    }

    internal fun removePersistedChatModel(chatId: String) {
        if (chatId.isBlank()) return
        chatModels.remove(chatId)
        AgyChatModelPrefs.remove(application, chatId)
    }

    fun rememberChatModel(chatId: String, modelId: String) {
        rememberChatModelImpl(chatId, modelId)
        persistChatModel(chatId, modelId)
    }

    /** The model a message to [chatId] should use: the one set for that chat, else the picker's. */
    fun modelOfChat(chatId: String): String = chatModels[chatId] ?: _selectedModelId.value

    override fun selectModel(modelId: String) {
        val conv = _currentConversation.value?.takeIf { it.agent == AgentKind.AGY }
        if (conv != null && conv.id !in unstartedCascadeIds && _messages.value.isNotEmpty()) {
            rememberChatModel(conv.id, modelId)
            _bridgeStatusMessage.value = null
            val updated = conv.copy(modelId = modelId)
            _currentConversation.value = updated
            _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
        } else {
            selectModelImpl(modelId)
            conv?.let { persistChatModel(it.id, modelId) }
        }
    }

    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean = sendMessageWithReceiptImpl(content, onNotSent, onAccepted)

    fun requestContextCompaction(scope: ai.antigem.data.remote.SlashCommandsCache.Scope, onNotSent: (String) -> Unit): Boolean {
        val conv = _currentConversation.value ?: return false
        if (scope.cascadeId.isBlank() || scope.cascadeId != conv.id || conv.readOnly || conv.acpProvider != null ||
            conv.paseo || conv.id in unstartedCascadeIds || _attachments.value.isNotEmpty() ||
            isCurrentChatActivelyRunning.value || isCurrentChatBackgroundActive.value ||
            (conv.id !in knownDaemonCascadeIds && conv.stepCount <= 0)) return false
        return sendMessageWithReceiptImpl("/compact", onNotSent, {}, scope)
    }

    /**
     * Legacy single-entry promotion is a send followed by delete, NOT an atomic
     * native reprioritize operation. Never retry an ambiguous send or hide the
     * original entry if the following delete fails.
     * NEXT_INVOCATION is step-boundary steering, not interruption.
     */
    fun sendQueuedNow(id: String) = sendQueuedNowImpl(id)

    /** Native deletion; leave the row visible until a real queue update removes it. */
    fun deleteQueued(id: String) = deleteQueuedImpl(id)

    fun retryMessage(messageId: String) = retryMessageImpl(messageId)

    /** Restore the input only after the owning Hub confirms the native rewind. */
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) = revertAndEditLastUserMessageImpl(targetMsg, onRestored)

    internal var lastStreamUpdateTime = 0L

    override fun stopStreaming() {
        localTeam.cancel(currentConversation.value?.id)
        stopStreamingImpl()
    }

    fun applyQuotaSummary(summary: ai.antigem.domain.model.QuotaSummaryResponse) = applyQuotaSummaryImpl(summary)

    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) = refreshQuotasImpl(force, showToastFeedback)

    fun approveAndExecuteTerminalTool(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        scope: String? = null
    ) = approveAndExecuteTerminalToolImpl(toolCall, messageId, scope)

    fun rejectTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) = rejectTerminalToolImpl(toolCall, messageId, reason)

    fun approveAllPendingTools(list: List<PendingToolApproval>) = approveAllPendingToolsImpl(list)

    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) = rejectAllPendingToolsImpl(list, reason)

    fun terminateRunningTerminalTool(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) = terminateRunningTerminalToolImpl(toolCall, messageId)

    fun proceedAfterTermination(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) = proceedAfterTerminationImpl(toolCall, messageId, userInstructions)

    fun submitUserChoices(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>,
        summaryDisplay: String
    ) = submitUserChoicesImpl(toolCall, messageId, responses, summaryDisplay)

    fun skipUserChoices(
        toolCall: ai.antigem.domain.model.ToolCall,
        messageId: String,
        responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto> = emptyList()
    ) = skipUserChoicesImpl(toolCall, messageId, responses)

    fun cancelUserChoices(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) = cancelUserChoicesImpl(toolCall, messageId)

    fun resetQuotaState() = resetQuotaStateImpl()

    /** Stops streaming the current AGY chat because another agent's chat is being opened. */
    override fun detach() = detachImpl()

    fun dispose() {
        localTeam.onStop()
        disposeImpl()
    }

}
