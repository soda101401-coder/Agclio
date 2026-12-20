package ai.antigem.data.agent.opencode

import android.app.Application
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.HistoryReadTracker
import ai.antigem.data.agent.NativeConversationCatalog
import ai.antigem.data.agent.AgentCliJobObserver
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom

/** Whether OpenCode can be used, as the chat screen and the settings show it. */
enum class OpenCodeState(val label: String) {
    CHECKING("检查中…"),
    READY("就绪"),
    NOT_INSTALLED("未安装"),
    DISABLED("服务器上已停用"),
    OUTDATED("需要更新服务器"),
    INACTIVE("未运行"),
    OFFLINE("服务器离线"),
    ERROR("出错");

    /** Sending a message cannot work in this state. */
    val isBlocking get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE
}

/** One agent of OpenCode (build, plan, or the user's own). */
data class OpenCodeAgent(val id: String, val name: String, val description: String,
    val modelId: String? = null, val modelVariant: String? = null)

/** A provider OpenCode knows (built-in integration or a custom one). */
data class OpenCodeProviderInfo(val id: String, val name: String)

internal data class OpenCodeTeamEvent(
    val sessionId: String,
    val type: String,
    val data: JsonObject = JsonObject(emptyMap()),
)

/**
 * OpenCode chat backend. The bridge runs one `opencode serve` for every OpenCode chat; this class reads sessions and
 * their messages from its API, follows its live event stream (one connection for all chats), and sends prompts,
 * stops, approvals and answers. [OpenCodeTranscript] turns the open chat into the shared chat UI's messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OpenCodeChatBackend(
    internal val application: Application,
    internal val backendScope: CoroutineScope,
    internal val store: ChatSessionStore,
    val prefs: OpenCodePreferences,
    val client: OpenCodeBridgeClient = OpenCodeBridgeClient(context = application),
) : AgentChatBackend, AgentChatOptionsBackend, ai.antigem.data.agent.AgentMessageDeliveryBackend {

    override val kind = AgentKind.OPENCODE

    internal val teamSessionEvents = MutableSharedFlow<OpenCodeTeamEvent>(extraBufferCapacity = 64)
    val localTeam = OpenCodeLocalTeam(this)

    init {
        activeInstance = this
    }

    internal val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    // OpenCode keeps its own message state like Claude: the other agents never touch it
    internal val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    internal val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()
    internal val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()
    internal val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    internal val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    override val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()
    internal val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    override val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()
    internal val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    /** A turn of the chat on screen is running (also while it waits for an approval). */
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = isStreaming

    internal val _state = MutableStateFlow(OpenCodeState.CHECKING)
    val state: StateFlow<OpenCodeState> = _state.asStateFlow()
    internal val _status = MutableStateFlow<OpenCodeStatus?>(null)
    /** The bridge's last status answer (version, binary, error). */
    val status: StateFlow<OpenCodeStatus?> = _status.asStateFlow()

    internal val _allModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** Every model OpenCode offers, including the ones turned off in Settings → OpenCode → Providers. */
    val allModels: StateFlow<List<AiModel>> = _allModels.asStateFlow()
    internal val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** The models in the picker: [allModels] minus the turned-off models and providers. */
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    /** OpenCode's default model ("provider/model"), from the last model refresh. */
    internal var defaultModelId: String? = null
    val hiddenModels: StateFlow<Set<String>> = prefs.hiddenModels
    val hiddenProviders: StateFlow<Set<String>> = prefs.hiddenProviders
    internal val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()
    internal val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    internal val _selectedModelId = MutableStateFlow(prefs.model.value)
    /** "provider/model" of the chat on screen (blank until OpenCode's default is known). */
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
    internal val _providers = MutableStateFlow<List<OpenCodeProviderInfo>>(emptyList())
    val providers: StateFlow<List<OpenCodeProviderInfo>> = _providers.asStateFlow()

    internal data class ModelSpeed(val baseId: String, val label: String, val faster: Boolean)
    internal val _modelSpeeds = MutableStateFlow<Map<String, ModelSpeed>>(emptyMap())
    internal val _modelVariants = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    /** Each model's thinking levels ("provider/model" → OpenCode's variant ids: "low", "high", "none"…), from the model list. */
    val modelVariants: StateFlow<Map<String, List<String>>> = _modelVariants.asStateFlow()
    /** Per-model token limits ("provider/model" → limit.{context,input,output}), from the model list. */
    @Volatile internal var modelLimits: Map<String, OpenCodeModelLimits> = emptyMap()
    /** Compaction buffer config from OpenCode's `/config` endpoint (if exposed). */
    @Volatile internal var compactionConfig: OpenCodeCompactionConfig? = null
    internal val _variant = MutableStateFlow<String?>(null)
    internal val draftVariantChoice = MutableStateFlow<String?>(null)
    /** Thinking level of the chat on screen (a variant of its model); null = the model's default. */
    val variant: StateFlow<String?> = _variant.asStateFlow()

    internal val _agents = MutableStateFlow<List<OpenCodeAgent>>(emptyList())
    val agents: StateFlow<List<OpenCodeAgent>> = _agents.asStateFlow()

    /** Existing sessions with missing ownership must not use the default catalog. */
    internal val created = java.util.Collections.synchronizedSet(HashSet<String>())

    internal data class FocusedCatalog(
        val sessionId: String,
        val location: OpenCodeBridgeClient.McpLocation,
        val connected: List<String>,
        val models: List<AiModel>,
        val variants: Map<String, List<String>>,
        val speeds: Map<String, ModelSpeed>,
        val limits: Map<String, OpenCodeModelLimits>,
        val agents: List<OpenCodeAgent>
    )
    internal val focusedCatalog = MutableStateFlow<FocusedCatalog?>(null)
    internal val focusedCatalogError = MutableStateFlow<Pair<String, String>?>(null)
    internal val focusedCatalogLoading = MutableStateFlow<String?>(null)
    val chatModelsError = combine(store.currentConversation, modelsError, focusedCatalogError) { conv, error, focused ->
        if (requiresFocusedCatalog(conv)) focused?.takeIf { it.first == conv?.id }?.second else error
    }.stateIn(backendScope, SharingStarted.Eagerly, null)
    val chatIsRefreshingModels = combine(store.currentConversation, isRefreshingModels, focusedCatalogLoading) { conv, loading, focused ->
        if (requiresFocusedCatalog(conv)) focused == conv?.id else loading
    }.stateIn(backendScope, SharingStarted.Eagerly, false)
    val chatAvailableModels = combine(store.currentConversation, availableModels, focusedCatalog, hiddenProviders, hiddenModels) { conv, defaults, focus, providers, hidden ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.models.orEmpty().filter { providerOf(it.id) !in providers && it.id !in hidden }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())
    val chatModelVariants = combine(store.currentConversation, modelVariants, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.variants.orEmpty()
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyMap())

    fun observeSpeedBaseIds(): Flow<Map<String, String>> =
        observeModelSpeeds().map { speeds -> speeds.mapValues { it.value.baseId } }

    val chatAgents = combine(store.currentConversation, agents, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.agents.orEmpty()
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())
    internal val _agent = MutableStateFlow(prefs.agent.value)
    /** Agent of the chat on screen (build / plan / …). */
    val agent: StateFlow<String> = _agent.asStateFlow()
    internal val effectivePermissionMode = MutableStateFlow("")
    val permissionMode: StateFlow<String> = effectivePermissionMode.asStateFlow()

    /** Defaults change only the preferences used when creating future sessions. */
    fun observeDefaultChatOptions(): Flow<List<AgentControl>> = observeDefaultChatOptionsImpl()

    fun selectDefaultChatOption(optionId: String, choiceId: String) = selectDefaultChatOptionImpl(optionId, choiceId)

    /** On-demand native capabilities for the focused model. No persistent extra subscription. */
    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> = observeChatOptionsImpl(modelId)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) = selectChatOptionImpl(conversationId, modelId, optionId, choiceId)

    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl) =
        permissionControlBinding()?.takeIf { option.id == "permission" && it.scope == option.scope &&
            it.conversationId == conversationId && it.modelId == modelId }

    override fun selectConfirmedChatOption(request: AgentControlRequest,
        onComplete: (AgentControlWriteState) -> Unit) =
        if (request.optionId == "permission") setPermissionModeImpl(request.choiceId, request.binding, onComplete)
        else onComplete(AgentControlWriteState.Rejected())

    internal val _pendingForms = MutableStateFlow<List<OpenCodeTranscript.Form>>(emptyList())
    val pendingForms = _pendingForms.asStateFlow()
    internal val _pendingPermissions = MutableStateFlow<List<OpenCodeTranscript.Permission>>(emptyList())
    val pendingPermissions: StateFlow<List<OpenCodeTranscript.Permission>> = _pendingPermissions.asStateFlow()

    data class ChildInteraction(val parentId: String, val sessionId: String, val title: String,
        val needsApproval: Boolean, val needsInput: Boolean)
    internal val _childInteractions = MutableStateFlow<List<ChildInteraction>>(emptyList())
    val childInteractions = _childInteractions.asStateFlow()

    internal val _notice = MutableStateFlow<String?>(null)
    /** Retry / compaction notice of the chat on screen. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    internal val _cliJob = MutableStateFlow<OpenCodeCliJob?>(null)
    /** The last install / update of OpenCode started from the app. */
    val cliJob: StateFlow<OpenCodeCliJob?> = _cliJob.asStateFlow()

    internal val _connectedProviders = MutableStateFlow<List<String>>(emptyList())
    /** Names of the built-in providers that have a saved key (OpenCode's own free models need none). */
    val connectedProviders: StateFlow<List<String>> = _connectedProviders.asStateFlow()
    val chatConnectedProviders = combine(store.currentConversation, connectedProviders, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.connected.orEmpty()
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    internal val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts
    internal val promptRetries = OpenCodePromptRetries()
    val rejectedPromptMessages: StateFlow<List<ChatMessage>> get() = promptRetries.messages

    override fun localDeliveryMessages(conversationId: String) =
        rejectedPromptMessages.map { messages -> messages.filter { it.conversationId == conversationId } }

    override fun retryMessageDelivery(conversationId: String, messageId: String) =
        retryRejectedPromptImpl(conversationId, messageId)
    internal val _mcpRevision = MutableStateFlow(0L)
    val mcpRevision = _mcpRevision.asStateFlow()
    internal val _nativePluginRevision = MutableStateFlow(0L)
    val nativePluginRevision = _nativePluginRevision.asStateFlow()

    data class NativeInboxItem(val id: String, val type: String, val delivery: String, val text: String)
    data class NativeInboxState(val sessionId: String? = null, val items: List<NativeInboxItem> = emptyList(),
        val unavailable: Boolean = false, val busyId: String? = null)
    internal val _nativeInbox = MutableStateFlow(NativeInboxState())
    val nativeInbox = _nativeInbox.asStateFlow()
    internal val _pendingQueued = MutableStateFlow<Pair<String, List<ai.antigem.domain.model.QueuedMessage>>?>(null)
    internal val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()

    internal var permissionScope: OpenCodeBridgeClient.McpLocation? = null
    internal var formScope: OpenCodeBridgeClient.McpLocation? = null
    internal val pendingInteractionRequests = HashSet<Pair<String, String>>()
    internal val _submittingForms = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val submittingForms = _submittingForms.asStateFlow()
    internal var inboxScope: OpenCodeBridgeClient.McpLocation? = null
    internal var inboxReadSequence = 0L
    internal var inboxRefreshJob: Job? = null

    fun changeNativeInbox(sessionId: String, itemId: String, delivery: String?) = changeNativeInboxImpl(sessionId, itemId, delivery)

    fun sendQueuedNow(id: String) = sendQueuedNowImpl(id)

    fun deleteQueued(id: String) = deleteQueuedImpl(id)

    data class NativeContextEntry(val type: String, val preview: String)
    class NativeContextSnapshot internal constructor(
        val sessionId: String, val count: Int, val entries: List<NativeContextEntry>,
        val canCompact: Boolean, internal val location: OpenCodeBridgeClient.McpLocation
    )
    internal val _nativeCompactionRequest = MutableStateFlow<String?>(null)
    val nativeCompactionRequest = _nativeCompactionRequest.asStateFlow()

    fun nativeRuntimeId(sessionId: String): String? = client.sessionRuntimeId(sessionId)

    suspend fun nativeSessionState(sessionId: String): OpenCodeState? = nativeSessionStateImpl(sessionId)

    /** Verify actual server state before resuming a session in its native TUI. */
    suspend fun verifyNativeTuiHandoff(id: String): Result<Unit> = verifyNativeTuiHandoffImpl(id)

    /** Native active context, not the full history or the provider's final prompt. */
    suspend fun readNativeContext(id: String): Result<NativeContextSnapshot> = readNativeContextImpl(id)

    /** Let OpenCode queue and execute its own summary; do not synthesize a prompt. */
    fun requestNativeCompaction(snapshot: NativeContextSnapshot) = requestNativeCompactionImpl(snapshot)

    data class NativeRevertFile(val path: String, val additions: Long?, val deletions: Long?, val patch: String)
    data class NativeRevertState(val sessionId: String, val messageId: String, val files: List<NativeRevertFile>,
        val reviewId: String, val unavailable: Boolean = false, val busy: Boolean = false)
    internal val _nativeRevert = MutableStateFlow<NativeRevertState?>(null)
    val nativeRevert = _nativeRevert.asStateFlow()
    internal var revertScope: OpenCodeBridgeClient.McpLocation? = null
    internal var revertRecord: JsonObject? = null
    internal val revertLock = Mutex()
    internal val nativeControlLane = OpenCodeNativeControlLane()
    internal val draftControlRevision = java.util.concurrent.atomic.AtomicLong()
    internal var revertRefreshJob: Job? = null
    internal var conversationLoadJob: Job? = null

    /** Settle only the boundary the user reviewed. Never clear another client's
     * staged revert in response to a transport error or a failed stage. */
    fun settleNativeRevert(sessionId: String, messageId: String, reviewId: String, commit: Boolean) = settleNativeRevertImpl(sessionId, messageId, reviewId, commit)

    fun mcpDirectory(conversation: Conversation?): String? =
        conversation?.takeIf { it.agent == AgentKind.OPENCODE && !it.paseo && it.acpProvider == null }?.let { workspacePath(it) }

    suspend fun mcpSettingsLocation(conversation: Conversation?, globalDirectory: String? = null): OpenCodeBridgeClient.McpLocation = mcpSettingsLocationImpl(conversation, globalDirectory)

    /** Called after each finished turn. */
    var onTurnFinished: () -> Unit = {}

    // ---- below: only touched on [worker]
    internal val worker = Dispatchers.Default.limitedParallelism(1)
    internal val transcript = OpenCodeTranscript(attachmentContext = application)
    internal var attachedId: String? = null
    internal val running = HashSet<String>()
    internal val conversationCatalog = NativeConversationCatalog(
        _conversations,
        store,
        running,
        projectLocalRunning = false,
        exclude = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)::isIsolated,
    )
    internal var loopJob: Job? = null
    internal var eventsJob: Job? = null
    internal val foregroundReconnectRevision = MutableStateFlow(0L)
    internal val messagePublisher = AgentCoalescingTask(backendScope, worker, 80, { emitNow() })
    internal val historyPublisher = AgentCoalescingTask(backendScope, kotlin.coroutines.EmptyCoroutineContext, 700) { refreshSessions() }
    private val _focusedEventStreamConnected = MutableStateFlow(false)
    val focusedEventStreamConnected: StateFlow<Boolean> = _focusedEventStreamConnected.asStateFlow()
    internal var connected: Boolean
        get() = _focusedEventStreamConnected.value
        set(value) { _focusedEventStreamConnected.value = value }
    // when the open chat's turn last started (System.nanoTime), and when its last event came (System.currentTimeMillis)
    internal var turnStartedAt = 0L
    internal var lastActivityAt = 0L
    internal var watchdogJob: Job? = null
    // retries counted for chats that are not open (the open one counts in its transcript)

    // ------------------------------------------------------------------ "/" menu: OpenCode's commands and skills

    internal val _slashCommands = MutableStateFlow<List<ai.antigem.data.remote.SlashCommandItem>>(emptyList())
    /** OpenCode's commands (/init, /review…) and skills for the "/" menu, of the open chat's folder. */
    val slashCommands: StateFlow<List<ai.antigem.data.remote.SlashCommandItem>> = _slashCommands.asStateFlow()
    internal var slashJob: Job? = null

    internal data class SlashInventory(
        val items: List<ai.antigem.data.remote.SlashCommandItem>,
        val commandNames: Set<String>,
        val skillIds: Set<String>
    )

    fun refreshSlashCommands() = refreshSlashCommandsImpl()

    // ------------------------------------------------------------------ lifecycle

    fun start() = startImpl()

    /** OpenCode was turned off: stop everything and forget its chats. */
    fun stop() = stopImpl()

    /** Leaves the chat on screen (another agent's chat opens). */
    override fun detach() = detachImpl()

    /** Settings catalogue is invalidated independently of the live session catalogue. */
    fun onDefaultRuntimeChanged() = onDefaultRuntimeChangedImpl()

    override fun retryConnections() = retryConnectionsImpl()

    override fun checkpointKey(message: ChatMessage): String? =
        message.id.takeIf { message.role == ai.antigem.domain.model.MessageRole.USER && it.isNotBlank() }

    override fun onAppForegrounded() = onAppForegroundedImpl()

    /** Marks an idle, retired local OpenCode daemon as not running instead of showing an error. */
    suspend fun markInactiveIfIdle() = markInactiveIfIdleImpl()

    suspend fun refreshStatus(showProgress: Boolean = false) = refreshStatusImpl(showProgress)

    internal val cliObserver by lazy {
        AgentCliJobObserver(backendScope, "OpenCode", _cliJob, client::startCliJob, client::cliJob,
            waitThroughMissing = false, notify = { _toasts.tryEmit(it) },
            onFinished = { ok ->
                refreshStatus()
                if (ok) {
                    refreshModels()
                    refreshSessions()
                }
            })
    }

    fun startCliJob(action: String) = cliObserver.start(action)
    fun refreshCliJob() = cliObserver.refresh()

    fun restartServer(onDone: (String?) -> Unit = {}) = restartServerImpl(onDone)

    // ------------------------------------------------------------------ models, agents, sessions

    fun refreshModels() = refreshModelCatalog(null)

    fun refreshChatModels() = refreshChatModelsImpl()

    internal val settingsCatalogRevision = java.util.concurrent.atomic.AtomicLong()
    internal val focusedCatalogRevision = java.util.concurrent.atomic.AtomicLong()
    internal var settingsCatalogJob: Job? = null
    internal var focusedCatalogJob: Job? = null
    internal var settingsCatalogOrigin: String? = null
    internal var focusedCatalogKey: Pair<String?, String>? = null
    internal var settingsCatalogLocation: OpenCodeBridgeClient.McpLocation? = null
    internal var settingsCatalogPending = false
    internal var focusedCatalogPending = false

    /** The provider id of a "provider/model" id. */
    fun providerOf(modelId: String): String = modelId.substringBefore('/')

    fun isModelVisible(modelId: String): Boolean =
        providerOf(modelId) !in prefs.hiddenProviders.value && modelId !in prefs.hiddenModels.value

    /** Turns one model on or off in the picker. */
    fun setModelEnabled(modelId: String, enabled: Boolean) = setModelEnabledImpl(modelId, enabled)

    /** Turns a whole provider on or off in the picker; its models keep their own on/off for when it is back on. */
    fun setProviderEnabled(providerId: String, enabled: Boolean) = setProviderEnabledImpl(providerId, enabled)

    /** Turns every model of a provider on or off at once. */
    fun setProviderModelsEnabled(providerId: String, enabled: Boolean) = setProviderModelsEnabledImpl(providerId, enabled)

    /** Reads OpenCode's server config (`compaction` buffer and official `warming` cache keepalive settings) if available. */
    fun refreshConfig() = refreshConfigImpl()

    internal val historyReads = HistoryReadTracker<OpenCodeBridgeClient.McpLocation>({ historyKey(it) }, client::sameServer)

    internal val sessionListScopes = mutableMapOf<String?, OpenCodeBridgeClient.McpLocation>()

    suspend fun refreshSessions() = historyReads.refreshAll(client.activeLocations(), { refreshSessions(it) })

    // Reuse the existing keyed refresh queue: an interaction invalidation is
    // independent of subsequent text, tool and lifecycle events.
    internal val childInteractionRefresh = ai.antigem.data.agent.HistoryRefreshQueue<Triple<String, String, OpenCodeBridgeClient.McpLocation>>(
        backendScope, worker,
        { (root, child, scope) -> "${historyKey(scope)}:$root:$child" },
        { (root, child, scope) -> refreshChildInteraction(root, child, scope) },
        debounceMs = 0,
    )

    /** A new child can be linked by its tool event before the next history inventory. */
    suspend fun discoverNativeChild(parentId: String, childId: String): Result<Unit> = discoverNativeChildImpl(parentId, childId)

    // ------------------------------------------------------------------ AgentChatBackend

    internal val catalogCachePrefs by lazy {
        application.getSharedPreferences("opencode_catalog_cache", android.content.Context.MODE_PRIVATE)
    }

    override fun startNewChat() = startNewChatImpl()

    fun canChangeWorkspace(conversationId: String): Boolean =
        conversationId !in created && !_isStreaming.value

    /** The folder of the fresh chat (nothing sent yet). */
    fun setWorkspaceOfNewChat(path: String) = setWorkspaceOfNewChatImpl(path)

    override fun selectConversation(id: String) = selectConversationImpl(id)

    /** Everything that may have been missed while the event stream was down. */
    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean =
        submitMessage(content, onNotSent, onAccepted)

    /** Stops a chat's turn, open or not. Reconcile a missing terminal event from native status. */
    suspend fun interrupt(id: String): Result<Unit> = interruptImpl(id)

    override fun stopStreaming() {
        currentConversation.value?.let(::stopStreaming)
    }

    override fun stopStreaming(conversation: Conversation) = stopStreamingImpl(conversation)

    override fun deleteConversation(id: String) = deleteConversationImpl(id)

    override fun forkConversation(id: String) = forkConversationImpl(id)

    /** Chats already checked for a title in this run of the app. */
    internal val titleChecked = java.util.Collections.synchronizedSet(HashSet<String>())

    override fun renameConversation(id: String, title: String) = renameConversationImpl(id, title)

    /** Archives / unarchives a chat (`PATCH /session/{id}` with `archived`); native events update the corresponding session. */
    override fun setArchived(id: String, archived: Boolean) = setArchivedImpl(id, archived)

    /** Export only from the generation that supplied the listed session identity. */
    suspend fun exportNativeSession(id: String, sanitize: Boolean): Result<String> = exportNativeSessionImpl(id, sanitize)

    /** The reviewed payload and destination remain bound to one native generation. */
    class NativeImportReview internal constructor(
        val id: String, val title: String, val messageCount: Int, val parentId: String?,
        val directory: String, val carriesPermissions: Boolean,
        internal val info: JsonObject, internal val messages: kotlinx.serialization.json.JsonArray,
        internal val location: OpenCodeBridgeClient.McpLocation
    ) {
        internal val submitted = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    suspend fun prepareNativeImport(text: String): Result<NativeImportReview> = prepareNativeImportImpl(text)

    suspend fun confirmNativeImport(review: NativeImportReview): Result<String> = confirmNativeImportImpl(review)

    class NativeMoveReview internal constructor(
        val id: String, val title: String, val source: String, val destination: String,
        internal val location: OpenCodeBridgeClient.McpLocation
    ) {
        internal val submitted = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    suspend fun prepareNativeMove(id: String): Result<NativeMoveReview> = prepareNativeMoveImpl(id)

    /** true means the root location was confirmed; false means accepted but not yet observed. */
    suspend fun confirmNativeMove(review: NativeMoveReview): Result<Boolean> = confirmNativeMoveImpl(review)

    class NativePluginInventory internal constructor(
        val directory: String, val entries: List<OpenCodeBridgeClient.NativePlugin>,
        val canCheck: Boolean, val canUpdate: Boolean,
        internal val location: OpenCodeBridgeClient.McpLocation
    )

    suspend fun readNativePlugins(previous: NativePluginInventory? = null, checkUpdates: Boolean = false): Result<NativePluginInventory> = readNativePluginsImpl(previous, checkUpdates)

    suspend fun updateNativePlugin(snapshot: NativePluginInventory, reviewed: OpenCodeBridgeClient.NativePlugin): Result<Unit> = updateNativePluginImpl(snapshot, reviewed)

    suspend fun installNativePlugin(snapshot: NativePluginInventory, packageSpec: String): Result<Unit> = installNativePluginImpl(snapshot, packageSpec)

    /** Messages of a chat that is not open (export / share from the sidebar). */
    suspend fun loadMessages(id: String): List<ChatMessage> = loadMessagesImpl(id)

    // ------------------------------------------------------------------ chat controls

    override fun selectModel(modelId: String) = selectModelImpl(modelId)

    /** A variant is part of the native session's selected model. */
    fun setVariant(variant: String?) = setVariantImpl(variant)

    /** The native authentication attempt outlives the settings sheet. */
    data class ProviderLogin(
        val location: OpenCodeBridgeClient.McpLocation,
        val integrationId: String,
        val methodId: String,
        val attempt: OpenCodeAuth.Attempt? = null,
        val starting: Boolean = true,
        val completed: Boolean = false,
        val error: String? = null,
        internal val observation: Job? = null,
    ) {
        val active: Boolean get() = error == null && !completed && (starting || attempt != null)
    }

    internal val _providerSignIns = MutableStateFlow<List<ProviderLogin>>(emptyList())
    val providerSignIns = _providerSignIns.asStateFlow()

    fun providerSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String, entries: List<ProviderLogin> = _providerSignIns.value): ProviderLogin? = providerSignInImpl(location, integrationId, entries)

    fun startProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String, methodId: String, answer: Map<String, JsonElement>) = startProviderSignInImpl(location, integrationId, methodId, answer)

    fun forgetProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) = forgetProviderSignInImpl(location, integrationId)

    fun cancelProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) = cancelProviderSignInImpl(location, integrationId)

    /** Switches the model of any chat (open or not); applies to its next message. */
    suspend fun switchModelOf(sessionId: String, modelId: String): Result<Unit> = switchModelOfImpl(sessionId, modelId)

    fun selectAgent(agentId: String) = selectAgentImpl(agentId)

    internal var effectivePermissionJob: Job? = null
    internal var permissionReadSequence = 0L

    fun setPermissionMode(mode: String) = setPermissionModeImpl(mode)

    // ------------------------------------------------------------------ approvals & questions

    /** [decision]: "once", "always" or "reject". */
    fun replyPermission(requestId: String, decision: String, message: String? = null) = replyPermissionImpl(requestId, decision, message)

    fun approveTool(toolCall: ToolCall) = permissionForTool(toolCall.id) { replyPermission(it, "once") }
    fun rejectTool(toolCall: ToolCall, reason: String?) = permissionForTool(toolCall.id) { replyPermission(it, "reject", reason) }

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) = submitChoicesImpl(toolCall, responses)

    fun cancelChoices(toolCall: ToolCall) = cancelChoicesImpl(toolCall)

    fun replyNativeForm(form: OpenCodeTranscript.Form, answer: JsonObject?) = replyNativeFormImpl(form, answer)

    // ------------------------------------------------------------------ stuck turns

    // ------------------------------------------------------------------ retry & edit (OpenCode's revert)

    /** Asks again: the chat goes back to right before the prompt of reply [assistantMessageId] and sends it again. */
    fun regenerate(assistantMessageId: String) = regenerateImpl(assistantMessageId)

    /** Edits a sent prompt: the chat goes back to right before it (optionally restoring the files changed since) and its text returns to the input. */
    fun editMessage(userMessageId: String, restoreFiles: Boolean, onRestored: (String) -> Unit) = editMessageImpl(userMessageId, restoreFiles, onRestored)

    // ------------------------------------------------------------------ events

    internal val historyRefreshQueue = ai.antigem.data.agent.HistoryRefreshQueue<OpenCodeBridgeClient.McpLocation>(
        backendScope, worker, { historyKey(it) }, { refreshSessions(it) }
    )

    // ------------------------------------------------------------------ helpers

    companion object {
        @Volatile internal var activeInstance: OpenCodeChatBackend? = null
        internal const val TAG = "OpenCodeBackend"
        /** Silence while waiting for the model before the notice shows, and before the turn is stopped. */
        internal const val STALL_NOTICE_MS = 20_000L
        private val random = SecureRandom()
        private const val BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        private var lastMs = 0L
        private var counter = 0L

        /**
         * An id in OpenCode's own format ("ses_" / "msg_" + 12 hex digits of time + 14 random characters), so ids made
         * by the app sort like OpenCode's: sessions newest first (descending), messages oldest first.
         */
        @Synchronized
        fun newId(prefix: String, descending: Boolean): String {
            val now = System.currentTimeMillis()
            if (now != lastMs) { lastMs = now; counter = 0 }
            counter++
            var value = now * 0x1000 + counter
            if (descending) value = value.inv()
            val hex = StringBuilder()
            for (i in 5 downTo 0) hex.append(String.format("%02x", (value shr (i * 8)) and 0xff))
            val rnd = StringBuilder()
            repeat(14) { rnd.append(BASE62[random.nextInt(BASE62.length)]) }
            return "${prefix}_$hex$rnd"
        }
    }
}
