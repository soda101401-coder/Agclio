package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import android.app.Application
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.NativeConversationCatalog
import ai.antigem.data.agent.HistoryReadTracker
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Codex chat backend. The bridge runs one `codex app-server` for every Codex chat (thread); this class lists threads
 * and reads their turns through it, follows its event stream (one WebSocket for all chats, replayed after a
 * reconnect), and starts turns, stops them, and answers approvals and questions. [CodexTranscript] turns the open
 * chat into the shared chat UI's messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CodexChatBackend(
    internal val application: Application,
    internal val backendScope: CoroutineScope,
    internal val store: ChatSessionStore,
    val prefs: CodexPreferences,
    val client: CodexBridgeClient = CodexBridgeClient(context = application),
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.CODEX
    val localTeam = CodexLocalTeam(this)

    internal val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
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

    internal val _state = MutableStateFlow(CodexState.CHECKING)
    val state: StateFlow<CodexState> = _state.asStateFlow()
    internal val _status = MutableStateFlow<CodexStatus?>(null)
    /** The bridge's last status answer (version, binary, error). */
    val status: StateFlow<CodexStatus?> = _status.asStateFlow()
    internal val _account = MutableStateFlow<CodexAccount?>(null)
    val account: StateFlow<CodexAccount?> = _account.asStateFlow()
    internal val _rateLimits = MutableStateFlow<CodexRateLimits?>(null)
    val rateLimits: StateFlow<CodexRateLimits?> = _rateLimits.asStateFlow()
    internal val _focusedNativeAccount = MutableStateFlow<Pair<String, NativeThreadAccount>?>(null)
    val focusedNativeAccount = _focusedNativeAccount.asStateFlow()
    val chatRateLimits: StateFlow<CodexRateLimits?> = createChatRateLimits()
    internal val _login = MutableStateFlow<CodexLogin?>(null)
    /** The sign-in in progress, if any. */
    val login: StateFlow<CodexLogin?> = _login.asStateFlow()
    internal val _startingLogin = MutableStateFlow(false)
    /** True while an account/login/start request is in flight for the current account scope. */
    val startingLoginState: StateFlow<Boolean> = _startingLogin.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    data class NativeServiceTier(val id: String, val name: String, val description: String, val catalogDefault: Boolean = false)
    class NativeServiceTierChoice internal constructor(
        internal val scope: CodexPreparedScope, val modelId: String, val tierId: String, internal val operation: Any = Any(),
    ) {
        val conversationId: String get() = scope.thread
    }
    internal val _nativeServiceTiers = MutableStateFlow<Map<String, List<NativeServiceTier>>>(emptyMap())
    val nativeServiceTiers: StateFlow<Map<String, List<NativeServiceTier>>> = _nativeServiceTiers.asStateFlow()
    internal val _nativeServiceTierChoice = MutableStateFlow<NativeServiceTierChoice?>(null)
    val nativeServiceTierChoice: StateFlow<NativeServiceTierChoice?> = _nativeServiceTierChoice.asStateFlow()

    internal val sessionControls = MutableStateFlow<Map<CodexSessionControlsKey, CodexSessionControls>>(emptyMap())

    internal val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()
    internal val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    internal val _selectedModelId = MutableStateFlow(prefs.model.value)
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
    internal val _efforts = MutableStateFlow<List<String>>(emptyList())
    /** Reasoning efforts the selected model supports. */
    val efforts: StateFlow<List<String>> = _efforts.asStateFlow()
    internal val preparedEffort = MutableStateFlow<CodexEffortChoice?>(null)
    internal val effortSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    internal val modelSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    internal val planSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    // Revisions already dispatched to CLI. Newer choices are next-turn input,
    // not server settings, and must survive unrelated native notifications.
    internal fun controlRevisions() = Triple(modelSelectionRevision.get(), effortSelectionRevision.get(), planSelectionRevision.get())
    @Volatile internal var submittedControls = Triple(0L, 0L, 0L)
    internal var nativeControlsRevision = 0L
    /** The current next-turn choice after accounting for any native readback. */
    val effort: StateFlow<String> get() = focusedCodexEffort

    internal data class PersistentRestore(val conversationId: String, val modelId: String, val effort: String)
    @Volatile internal var persistentRestore: PersistentRestore? = null

    private val focusedCodexEffort = observeCodexEffort().stateIn(backendScope, SharingStarted.Eagerly, "")
    internal val permissionSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    @Volatile internal var validatingPermission: Pair<String, Long>? = null
    internal val requestedPermission = MutableStateFlow("inherit")
    val permissionMode: StateFlow<String> = requestedPermission.asStateFlow()
    internal val _effectivePermission = MutableStateFlow<CodexEffectivePermission?>(null)
    val effectivePermission: StateFlow<CodexEffectivePermission?> = _effectivePermission.asStateFlow()

    internal var effectivePermissionJob: Job? = null

    // The native policy is already in force. Its display projection does not
    // belong on the send or event-consumption path.
    internal data class PermissionScope(val conversationId: String, val cwd: String?, val host: String, val generation: Long?)
    internal data class ScopedNativePermission(val mode: String, val scope: PermissionScope)
    internal val sessionPermissionChoices = java.util.concurrent.ConcurrentHashMap<String, ScopedNativePermission>()

    internal val _pendingApprovals = MutableStateFlow<List<CodexPending>>(emptyList())
    /** Approvals the chat on screen waits on (questions are shown in the chat instead). */
    val pendingApprovals: StateFlow<List<CodexPending>> = _pendingApprovals.asStateFlow()
    internal val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    /** Messages queued in Codex for the chat on screen (they run after the current turn). */
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    internal val nativeModePresets = MutableStateFlow<List<JsonObject>?>(null)
    internal val _planMode = MutableStateFlow<CodexPlanChoice?>(null)
    /** Local choice describes the next submission; otherwise show trustworthy session readback. */
    val planMode: StateFlow<Boolean?> = combine(
        currentConversation, _planMode, sessionControls, RustCodexRuntime.bindingRevision
    ) { conversation, plan, controls, _ ->
        val thread = conversation?.id ?: return@combine null
        val key = sessionControlsKey(thread)
        plan?.forSession(thread, key?.owner, conversation.workspaceUri, conversation.workingDirectory) ?: key?.let { controls[it]?.plan }
    }.stateIn(backendScope, SharingStarted.Eagerly, null)

    override fun observeChatOptions(modelId: String) : Flow<List<AgentControl>> = observeChatOptionsImpl(modelId)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) =
        selectChatOptionImpl(conversationId, modelId, optionId, choiceId)

    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? =
        codexControlBinding(conversationId, modelId, option.scope)

    override fun selectChatOption(request: AgentControlRequest) = selectTypedCodexControl(request)
    override fun selectConfirmedChatOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) =
        selectConfirmedTypedCodexControl(request, onComplete)

    fun observeNextTurnSpeed(modelId: String): Flow<AgentControl?> = observeQuickSpeed(modelId)
    override fun confirmedChatOptionsScope(): Any? =
        currentConversation.value?.takeIf { it.agent == kind && it.acpProvider == null && !it.paseo }
            ?.let { runCatching { permissionScope(it) }.getOrNull() }

    override fun selectConfirmedChatOption(
        conversationId: String?, modelId: String, optionId: String, choiceId: String,
        onComplete: (Boolean) -> Unit,
    ) = selectConfirmedChatOptionImpl(conversationId, modelId, optionId, choiceId, onComplete)

    internal val _lastPlan = MutableStateFlow<String?>(null)
    /** The plan of the chat's newest finished turn (plan mode), offered for implementing. */
    val lastPlan: StateFlow<String?> = _lastPlan.asStateFlow()

    internal val _slashCommands = MutableStateFlow(BUILTIN_COMMANDS)
    /** Codex's commands and the skills it has, for the "/" menu of a Codex chat. */
    val slashCommands = combine(_slashCommands, nativeModePresets, currentConversation) { commands, presets, conv ->
        val canPlan = codexCanStagePlan(conv?.id, presets)
        commands.filter { it.command != "/plan" || it.type != "command" || canPlan }
    }.stateIn(backendScope, SharingStarted.Eagerly, BUILTIN_COMMANDS.filterNot { it.command == "/plan" })
    // skill name → SKILL.md path (a "/name" message is sent as that skill)
    @Volatile internal var skillPaths: Map<String, String> = emptyMap()

    internal val _notice = MutableStateFlow<String?>(null)
    /** Retry / reroute notice of the chat on screen. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    internal val _cliJob = MutableStateFlow<CodexCliJob?>(null)
    /** The last install / update of Codex started from the app. */
    val cliJob: StateFlow<CodexCliJob?> = _cliJob.asStateFlow()

    internal val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts

    /** Called after each finished turn of the chat on screen. */
    var onTurnFinished: () -> Unit = {}

    // ---- below: only touched on [worker]
    internal val worker = Dispatchers.Default.limitedParallelism(1)
    internal var transcript = CodexTranscript(attachmentContext = application)
    /**
     * Live copies of chats that are not on screen but in the middle of a reply (left while it ran, or a reply that
     * started after leaving): Codex saves the answer only when it is finished, so coming back merges this in.
     */
    internal val shadows = HashMap<String, CodexTranscript>()
    /** Chats this backend sent a message to (their replies get a live copy when they run while not on screen). */
    internal val sentTo = HashSet<String>()
    /** The chat's history is loading: nothing half loaded goes on screen meanwhile. */
    internal var loadingHistory: CodexHistoryFocus? = null
    internal var latestHistoryRead: CodexHistoryRead? = null
    internal var attachedId: String? = null
    /**
     * The chat the screen asked for last, set at once on the caller's thread. The worker catches up later: a slower load
     * of a chat opened before must not show its result (or end the loading state) for the chat opened after it.
     */
    @Volatile internal var historyFocus = CodexHistoryFocus(null)
    internal var wantedId: String?
        get() = historyFocus.id
        set(value) { historyFocus = CodexHistoryFocus(value) }
    /** Threads that exist in Codex (a new chat exists only in the app until its first message). */
    internal val created = java.util.Collections.synchronizedSet(HashSet<String>())
    internal val running = HashSet<String>()
    internal val directoryPreferences = application.getSharedPreferences("codex_working_directories", android.content.Context.MODE_PRIVATE)
    internal val conversationCatalog = NativeConversationCatalog(
        _conversations,
        store,
        running,
        projectLocalRunning = true,
        exclude = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)::isIsolated,
    )
    internal val pendingAll = LinkedHashMap<String, CodexPending>()
    internal val _answeringRequests = MutableStateFlow<Set<String>>(emptySet())
    val answeringRequests = _answeringRequests.asStateFlow()
    internal class EventStream(val binding: RustCodexRuntime.Binding?) {
        var lastSeq = -1L
        var generation: Long? = null
        var snapshotNextSeq = 0L
    }
    internal val eventStreams = mutableMapOf<RustCodexRuntime.Binding?, EventStream>()
    internal var turnStartedAt = 0L
    internal var loopJob: Job? = null
    internal var eventsJob: Job? = null
    internal val foregroundReconnectRevision = MutableStateFlow(0L)
    internal var lastSlowTelemetryAtMs: Long = 0L
    internal val slowTelemetryPublisher = AgentCoalescingTask(backendScope, worker, 200) { emitSlowTelemetryNow() }
    @Volatile internal var pendingRateLimits: Pair<CodexRateLimits, RustCodexRuntime.Binding?>? = null
    internal val rateLimitsPublisher = AgentCoalescingTask(backendScope, worker, 200) { flushRateLimits() }
    internal val messagePublisher = AgentCoalescingTask(backendScope, worker, 40) { emitNow(forceSlowTelemetry = false) }
    internal val historyPublisher = AgentCoalescingTask(backendScope, kotlin.coroutines.EmptyCoroutineContext, 700) { refreshThreads() }
    // reasoning efforts per model id, and each model's default
    @Volatile internal var modelEfforts: Map<String, List<String>> = emptyMap()
    @Volatile internal var modelEffortDescriptions: Map<String, Map<String, String>> = emptyMap()
    @Volatile internal var modelDefaultEffort: Map<String, String> = emptyMap()

    // ------------------------------------------------------------------ lifecycle

    /** Codex is enabled: check the server, load account, models and chats, follow the event stream. */
    internal fun isFocusedNativeChat(conversation: Conversation? = store.currentConversation.value): Boolean =
        isFocusedNativeChatImpl(conversation)

    internal fun isFocusedDefaultChat(conversation: Conversation? = store.currentConversation.value): Boolean =
        isFocusedDefaultChatImpl(conversation)

    fun start() = startImpl()

    internal fun controlsDefault(binding: RustCodexRuntime.Binding?): Boolean = controlsDefaultImpl(binding)

    /** Codex was turned off: stop everything and forget its chats. */
    fun stop() = stopImpl()

    /** Leaves the chat on screen (another agent's chat opens). */
    override fun detach() = detachImpl()

    /** Selection changes reset only settings state; active threads retain their bindings. */
    fun onDefaultRuntimeChanged() = onDefaultRuntimeChangedImpl()

    override fun retryConnections() = retryConnectionsImpl()

    override fun onAppForegrounded() = onAppForegroundedImpl()
    fun resumeEventFeedAfterBackground() { foregroundReconnectRevision.value += 1 }

    /**
     * Asks the bridge whether Codex is there and signed in. An unreachable bridge right after the app starts keeps
     * "Checking…" and is asked again every 2 s (the local server is still coming up).
     */
    /** Marks an idle, retired local Codex daemon as not running instead of showing an error. */
    suspend fun markInactiveIfIdle() = markInactiveIfIdleImpl()

    suspend fun refreshStatus(showProgress: Boolean = false) = refreshStatusImpl(showProgress)

    /** Reads the selected settings account (starts its server if needed); READY or SIGNED_OUT. */
    suspend fun refreshAccount(ignoreTransientFailure: Boolean = false) = refreshAccountImpl(ignoreTransientFailure)

    internal var limitsJob: Job? = null

    suspend fun refreshRateLimits() = refreshRateLimitsImpl()

    internal fun limitsOf(o: JsonObject?) : CodexRateLimits? = limitsOfImpl(o)

    internal val cliObserver by lazy { createCliObserver() }

    fun startCliJob(action: String) = cliObserver.start(action)
    fun refreshCliJob() = cliObserver.refresh()

    fun restartServer(onDone: (String?) -> Unit = {}) = restartServerImpl(onDone)

    // ------------------------------------------------------------------ account

    // Native login snapshots are projected per instance, never shared across HOME directories.
    internal val loginAttempts = mutableMapOf<RustCodexRuntime.Binding?, CodexLogin>()
    internal val startingLogin = mutableSetOf<String>()
    internal val earlyLoginCompletions = mutableMapOf<Pair<RustCodexRuntime.Binding?, String>, JsonObject>()

    /**
     * Starts a ChatGPT sign-in. [deviceCode]: a code to type on any device (works with a remote server too);
     * otherwise a browser sign-in that comes back to Codex on this device (local server only).
     */
    fun startLogin(deviceCode: Boolean) = startLoginImpl(deviceCode)

    // Project the native start result; the CLI decides when an attempt ends.

    fun cancelLogin() = cancelLoginImpl()

    fun logout() = logoutImpl()

    // ------------------------------------------------------------------ models, threads

    internal val bootCache = CodexBootCache(application)
    internal val modelReadRevision = java.util.concurrent.atomic.AtomicLong()
    @Volatile internal var modelCatalogOwner: Pair<String, String?>? = null

    init {
        initCachedCatalog()
    }

    fun refreshModels() = refreshModelsImpl()

    internal val historyReads = HistoryReadTracker<RustCodexRuntime.Binding?>(::historyKey, { a, b -> a === b })

    private fun historyKey(binding: RustCodexRuntime.Binding?) = historyKeyImpl(binding)

    suspend fun refreshThreads() = refreshThreadsImpl()

    // The thread detail has the same native summary fields as thread/list.
    // Retain the existing archive classification; thread/read need not include it.

    // ------------------------------------------------------------------ AgentChatBackend

    override fun startNewChat() = startNewChatImpl()

    /** The folder of the fresh chat (nothing sent yet). */
    fun setWorkspaceOfNewChat(path: String) = setWorkspaceOfNewChatImpl(path)

    /** Marks the fresh Codex chat as targeting Codex Cloud (`codex exec --cloud [--env <envId>]`). */
    fun setNewChatCloudEnv(envId: String) = setNewChatCloudEnvImpl(envId)

    fun canChangeWorkingDirectory(): Boolean =
        !AuthPreferences.currentRemoteMode

    fun canChangeWorkspace(conversationId: String): Boolean =
        canChangeWorkingDirectory() || conversationId !in created

    fun updateWorkspace(path: String) : String? = updateWorkspaceImpl(path)

    fun changeWorkingDirectory(id: String, directory: String) : String? = changeWorkingDirectoryImpl(id, directory)

    internal fun saveWorkingDirectory(conversation: Conversation) = saveWorkingDirectoryImpl(conversation)

    override fun selectConversation(id: String) = selectConversationImpl(id)

    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean =
        submitMessage(content, onNotSent, onAccepted)

    fun nativeRuntimeId(threadId: String): String? = client.runtimeIdForThread(threadId)

    suspend fun prepareRustCommand(profile: String, command: String, id: String?, params: JsonObject) =
        prepareRustChatCommand(profile, command, id, params)

    data class NativeThreadAccount(val state: CodexState, val account: CodexAccount?, val limits: CodexRateLimits?)

    /** Query account and limits on one owning service, never the selected environment. */
    suspend fun nativeThreadAccount(threadId: String) : NativeThreadAccount? = nativeThreadAccountImpl(threadId)

    suspend fun refreshFocusedNativeAccount(threadId: String) = refreshFocusedNativeAccountImpl(threadId)

    /** Verify the official server's state before launching another UI for this thread.
     * This is a conservative preflight, not an exclusive ownership lease. */
    suspend fun verifyNativeTuiHandoff(threadId: String) : Result<Unit> = verifyNativeTuiHandoffImpl(threadId)

    /** Stops a chat's turn, open or not. */
    suspend fun interrupt(threadId: String) : Result<Unit> = interruptImpl(threadId)

    override fun stopStreaming() {
        currentConversation.value?.let(::stopStreaming)
    }

    override fun stopStreaming(conversation: Conversation) = stopStreamingImpl(conversation)

    override fun deleteConversation(id: String) = deleteConversationImpl(id)

    override fun forkConversation(id: String) = forkConversationImpl(id)

    override fun renameConversation(id: String, title: String) = renameConversationImpl(id, title)

    /** Archives / unarchives a chat. */
    override fun setArchived(id: String, archived: Boolean) = setArchivedImpl(id, archived)

    /** Messages of a chat that is not open (export / share from the sidebar). */
    suspend fun loadMessages(id: String) : List<ChatMessage> = loadMessagesImpl(id)

    // ------------------------------------------------------------------ chat controls

    override fun selectModel(modelId: String) = selectModelImpl(modelId)

    /** One explicit manual turn, scoped to this conversation and model. Null follows server defaults. */
    fun selectNativeServiceTier(tier: String?) = selectNativeServiceTierImpl(tier)

    /** Switches the model of any chat (open or not); applies to its next message. */
    suspend fun switchModelOf(threadId: String, modelId: String): Result<Unit> =
        client.rpc("thread/settings/update", buildJsonObject { put("threadId", threadId); put("model", modelId) }).map { }

    /**
     * Stage a mode change for this focused chat. The normal turn/queue pipeline still sends
     * the native effort value and keeps all existing permission checks.
     */
    fun setPersistentMode(conversationId: String, modelId: String, enabled: Boolean) = setPersistentModeImpl(conversationId, modelId, enabled)

    /** Plan mode on / off for the chat's next messages. */
    fun setPlanMode(on: Boolean?, expectedConversationId: String? = currentConversation.value?.id): Boolean =
        selectCodexMode(expectedConversationId, when (on) { true -> "plan"; false -> "build"; null -> "inherit" })

    internal data class ResolvedCodexTurnControls(
        val params: JsonObject,
        val collaborationMode: JsonObject?
    )

    /** Applies to the chat's next message (every turn carries the mode) and to new chats. */
    fun setPermissionMode(mode: String, expectedConversationId: String? = null) = setPermissionModeImpl(mode, expectedConversationId)

    /** Select only a server-advertised profile; never replace a rejected profile with a weaker sandbox. */
    suspend fun setNativePermissionProfile(id: String, expectedConversationId: String? = null) : Result<Unit> = setNativePermissionProfileImpl(id, expectedConversationId)

    // ------------------------------------------------------------------ commands, skills

    /** What a "/" command opens in the app instead of being sent (the chat screen handles it). */
    enum class AppCommand { MODEL_PICKER, SETTINGS, MCP, NEW_CHAT, GOAL, BACKGROUND_TERMINALS, SUBAGENTS }

    /** The app action of [text] ("/model", "/status"…), or null when it is not one. */
    fun appCommand(text: String): AppCommand? = appCommandImpl(text)

    suspend fun dispatchGoal(id: String, argument: String, objective: Boolean, budget: Long?) =
        dispatchBoundGoal(id, argument, objective, budget)

    data class NativeGoal(
        val threadId: String, val objective: String, val status: String,
        val tokenBudget: Long?, val tokensUsed: Long, val timeUsedSeconds: Long
    )

    internal val _goal = MutableStateFlow<NativeGoal?>(null)
    val goal: StateFlow<NativeGoal?> = _goal.asStateFlow()
    internal val goalRevision = java.util.concurrent.atomic.AtomicLong()
    internal val _goalLoaded = MutableStateFlow(false)
    val goalLoaded: StateFlow<Boolean> = _goalLoaded.asStateFlow()
    internal val _goalBusy = MutableStateFlow(false)
    val goalBusy: StateFlow<Boolean> = _goalBusy.asStateFlow()
    internal val _goalError = MutableStateFlow<String?>(null)
    val goalError: StateFlow<String?> = _goalError.asStateFlow()

    /** UI and slash commands share native goal operations. No synthetic prompts or retry loop. */
    fun goalAction(argument: String, objective: Boolean = false, tokenBudget: Long? = null, quiet: Boolean = false) = goalActionImpl(argument, objective, tokenBudget, quiet)

    data class NativeHook(
        val key: String, val event: String, val handlerType: String, val handler: String?,
        val source: String, val sourcePath: String, val cwd: String, val matcher: String?,
        val timeoutSec: Long?, val enabled: Boolean?, val managed: Boolean,
        val trustStatus: String, val currentHash: String?
    )

    data class NativeHooks(val hooks: List<NativeHook>, val diagnostics: List<String>)

    /** Inspect configured hooks without executing any or granting trust. */
    suspend fun nativeHooks(binding: RustCodexRuntime.Binding? = null) : Result<NativeHooks> = nativeHooksImpl(binding)

    suspend fun setNativeHookEnabled(hook: NativeHook, enabled: Boolean): Result<Unit> =
        writeNativeHookState(hook, "enabled", JsonPrimitive(enabled))

    // Only reviewed, inspectable non-plugin command hooks can be trusted in this UI.
    // Other handler types and plugin content review remain available in official TUI.
    suspend fun trustNativeHook(hook: NativeHook) : Result<Unit> = trustNativeHookImpl(hook)

    data class NativeFeature(
        val name: String, val stage: String, val title: String, val description: String,
        val enabled: Boolean, val defaultEnabled: Boolean
    )
    data class NativeFeatureWrite(val features: List<NativeFeature>, val overridden: Boolean)

    /** Server-advertised feature inventory, scoped to the server's defaults for new threads. */
    suspend fun nativeFeatures(binding: RustCodexRuntime.Binding? = null, settingsTarget: String? = null) : Result<List<NativeFeature>> = nativeFeaturesImpl(binding, settingsTarget)

    /** Persist only advertised beta features using the official TUI's config write/readback contract. */
    suspend fun setNativeFeature(name: String, enabled: Boolean, settingsTarget: String = mcpSettingsTarget()) : Result<NativeFeatureWrite> = setNativeFeatureImpl(name, enabled, settingsTarget)

    data class NativePermissionProfile(val id: String, val description: String?, val allowed: Boolean)
    data class NativePolicy(
        val profiles: List<NativePermissionProfile>?,
        val restrictions: Map<String, String>,
        val featureRequirements: Map<String, Boolean>,
        val diagnostics: List<String>
    )

    fun nativePermissionNeedsReview(): Boolean = nativePermissionNeedsReviewImpl()

    /** The native policy is the single source for quick and detailed permission catalogues. */
    suspend fun resolvePermissionCatalog(
        policy: NativePolicy, mode: String = permissionMode.value,
        needsReview: Boolean = nativePermissionNeedsReview(),
    ) : RustPermissionManager.CatalogResult? = resolvePermissionCatalogImpl(policy, mode, needsReview)

    /** Read effective policy; expose only safe, relevant fields, never provider credentials/config dumps. */
    suspend fun nativePolicy(binding: RustCodexRuntime.Binding? = null, settingsTarget: String? = null) : Result<NativePolicy> = nativePolicyImpl(binding, settingsTarget)

    data class NativeRemoteStatus(val status: String, val serverName: String, val environmentId: String?)
    data class NativeRemoteClient(val id: String, val name: String, val device: String?, val platform: String?, val lastSeen: Long?)

    // Pairing artifacts are short-lived secrets: do not use a data class or persist/log them.
    class NativeRemotePairing internal constructor(
        val manualCode: String, val environmentId: String, val expiresAt: Long
    )

    suspend fun nativeRemoteStatus(binding: RustCodexRuntime.Binding? = null): Result<NativeRemoteStatus> =
        client.rpc("remoteControl/status/read", binding = binding).mapCatching { parseNativeRemoteStatus(it) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Explicit host-side control only; never enable on connection or app launch. */
    suspend fun setNativeRemoteEnabled(enabled: Boolean) : Result<NativeRemoteStatus> = setNativeRemoteEnabledImpl(enabled)

    suspend fun nativeRemotePairing() : Result<NativeRemotePairing> = nativeRemotePairingImpl()

    suspend fun nativeRemotePairingClaimed(pairing: NativeRemotePairing) : Result<Boolean> = nativeRemotePairingClaimedImpl(pairing)

    suspend fun nativeRemoteClients(environmentId: String) : Result<List<NativeRemoteClient>> = nativeRemoteClientsImpl(environmentId)

    suspend fun revokeNativeRemoteClient(environmentId: String, clientId: String) : Result<Unit> = revokeNativeRemoteClientImpl(environmentId, clientId)

    data class NativeBackgroundTerminal(
        val itemId: String, val processId: String, val command: String, val cwd: String,
        val osPid: Long?, val cpuPercent: Double?, val rssKb: Long?,
        internal val generation: Long? = null
    )

    internal fun requireCurrentCodexThread(threadId: String) = requireCurrentCodexThreadImpl(threadId)

    data class NativeInstructionField(
        val key: String,
        val flag: Boolean,
        val reported: Boolean,
        val effective: String?,
        val userValue: String?
    )

    data class NativeInstructionSettings(
        val fields: List<NativeInstructionField>,
        val configFile: String,
        internal val version: String,
        internal val generation: Long?,
        internal val settingsTarget: String
    )

    data class NativeInstructionWrite(val settings: NativeInstructionSettings, val overridden: Boolean)

    /** One model-visible prompt block Codex assembles, including its compiled-in instructions. */
    data class PromptSection(val role: String, val text: String)

    /**
     * Codex compiles its base instructions into the CLI binary, so `config/read` cannot show
     * them. `debug prompt-input` is the CLI's own way to render exactly what the model
     * receives; this exposes that dump read-only.
     */
    suspend fun promptInputSections(target: String? = null) : Result<List<PromptSection>> = promptInputSectionsImpl(target)

    /**
     * Replaces Codex's compiled-in base instructions with [text] by writing a managed file and
     * pointing `model_instructions_file` at it. Passing null clears the user-layer
     * override; the native readback tells the caller whether another layer takes precedence.
     */
    suspend fun writeModelInstructions(
        text: String?,
        target: String = mcpSettingsTarget(),
    ) : Result<NativeInstructionWrite> = writeModelInstructionsImpl(text, target)

    // The documented Codex config keys, not an independent prompt store.
    internal val nativeInstructionKeys = createNativeInstructionKeys()

    suspend fun nativeInstructionSettings(target: String = mcpSettingsTarget()): Result<NativeInstructionSettings> = runCatching {
        readInstructionSettings(mcpBinding(null, target), target)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun writeNativeInstruction(expected: NativeInstructionSettings, key: String, value: String?) :
        Result<NativeInstructionWrite> = writeNativeInstructionImpl(expected, key, value)

    data class NativeMemoryStatus(val consolidatedThreads: Int, val ready: Boolean)
    data class NativeMemorySummary(
        val threadId: String, val summary: String?,
        internal val generation: Long, internal val account: CodexAccount?,
        val storageScope: String
    )

    data class NativeMemorySettings(
        val useMemories: Boolean?, val generateMemories: Boolean?, val featureEnabled: Boolean?,
        internal val configFile: String, internal val version: String,
        internal val generation: Long, internal val account: CodexAccount?
    )
    data class NativeMemorySettingsWrite(val settings: NativeMemorySettings, val overridden: Boolean)

    suspend fun nativeMemorySettings() : Result<NativeMemorySettings> = nativeMemorySettingsImpl()

    /** Same official config edit keys as /memories; change only the explicitly selected flag. */
    suspend fun setNativeMemorySetting(expected: NativeMemorySettings, generate: Boolean, enabled: Boolean) :
        Result<NativeMemorySettingsWrite> = setNativeMemorySettingImpl(expected, generate, enabled)

    /** Explicitly reviewed excerpts are global passive notes, not inferred project knowledge. */
    suspend fun shareNativeMemoryExcerpt(expected: NativeMemorySummary, excerpt: String) : Result<Boolean> = shareNativeMemoryExcerptImpl(expected, excerpt)

    /** Read the official experimental API only. Never create or resume a thread just to inspect memory. */
    suspend fun nativeMemoryStatus() : Result<NativeMemoryStatus> = nativeMemoryStatusImpl()

    suspend fun nativeMemorySummary() : Result<NativeMemorySummary> = nativeMemorySummaryImpl()

    /** Native thread-owned background sessions only; do not resume stored history merely to list processes. */
    suspend fun nativeBackgroundTerminals(threadId: String, binding: RustCodexRuntime.Binding? = null) : Result<List<NativeBackgroundTerminal>> = nativeBackgroundTerminalsImpl(threadId, binding)

    suspend fun terminateNativeBackgroundTerminal(threadId: String, terminal: NativeBackgroundTerminal) : Result<Boolean> = terminateNativeBackgroundTerminalImpl(threadId, terminal)

    suspend fun cleanNativeBackgroundTerminals(threadId: String) : Result<Unit> = cleanNativeBackgroundTerminalsImpl(threadId)

    data class NativeChild(
        val id: String, val title: String, val role: String?, val model: String?,
        val status: String, val archived: Boolean
    )
    data class NativeChildInventory(val children: List<NativeChild>, val truncated: Boolean)
    data class NativeChildHistory(val messages: List<ChatMessage>, val truncated: Boolean, val status: String)

    // Only server-confirmed ancestry enters this index. Tool activity is a discovery signal,
    // never authority to read a receiver's transcript.
    internal val nativeChildParents = java.util.concurrent.ConcurrentHashMap<String, String>()
    internal val _nativeChildrenRevision = MutableStateFlow(0L)
    val nativeChildrenRevision: StateFlow<Long> = _nativeChildrenRevision.asStateFlow()

    /** Read-only discovery independent of the sidebar's recent-thread limit. */
    suspend fun nativeChildren(parentId: String) : Result<NativeChildInventory> = nativeChildrenImpl(parentId)

    /** Hydrate a separate transcript; never attach/resume, send a turn, or replace the parent's transcript. */
    suspend fun nativeChildHistory(parentId: String, childId: String) : Result<NativeChildHistory> = nativeChildHistoryImpl(parentId, childId)

    data class NativeRuleFile(val path: String, val layer: String, val bindingId: String, val cwd: String?)
    data class NativeRuleInventory(val files: List<NativeRuleFile>, val diagnostics: List<String>, val truncated: Boolean)
    data class NativeRuleEvaluation(val decision: String?, val matches: String)

    // Keep the runtime lease bounded; a slow directory must not indefinitely delay chat RPCs.

    suspend fun nativeRuleFiles(): Result<NativeRuleInventory> = runCatching {
        withRuleBinding { binding -> ruleInventory(binding) }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun nativeRuleText(file: NativeRuleFile) : Result<String> = nativeRuleTextImpl(file)

    /** The CLI parses and matches tokens; the inspected command is never executed. */
    suspend fun evaluateNativeRule(file: NativeRuleFile, expectedText: String, tokens: List<String>) : Result<NativeRuleEvaluation> = evaluateNativeRuleImpl(file, expectedText, tokens)

    internal var skillsJob: Job? = null

    data class NativeSkill(
        val name: String, val path: String, val description: String,
        val scope: String?, val enabled: Boolean?, val pluginId: String? = null, val defaultPrompt: String? = null
    )

    /** The current CLI's working directory, including the runtime's project mapping. */
    fun nativePluginSettingsCwd(binding: RustCodexRuntime.Binding?) : String? = nativePluginSettingsCwdImpl(binding)

    /** Effective inventory from the official server, independent of the shared file installer. */
    suspend fun nativeSkills(force: Boolean = true, settingsTarget: String? = null) : Result<List<NativeSkill>> = nativeSkillsImpl(force, settingsTarget)

    suspend fun setNativeSkillEnabled(path: String, enabled: Boolean, settingsTarget: String = mcpSettingsTarget()) : Result<Unit> = setNativeSkillEnabledImpl(path, enabled, settingsTarget)

    /** The slash menu and settings use the same native inventory. */
    fun refreshSkills(force: Boolean = true, includeExtensions: Boolean = false) = refreshSkillsImpl(force, includeExtensions)

    /** Summarizes the chat so far (Codex's /compact): frees the context window. */
    fun compact() = compactImpl()

    /**
     * Codex's code review (/review) in this chat: [instructions] what to review, or null for the uncommitted changes of
     * the project.
     */
    fun startReview(instructions: String?) = startReviewImpl(instructions)

    // ------------------------------------------------------------------ retry & edit (Codex's thread/revert)

    /** Asks again: the chat goes back to right before the turn of reply [assistantMessageId] and its prompt is sent again. */
    fun regenerate(assistantMessageId: String) = regenerateImpl(assistantMessageId)

    /**
     * Edits a sent prompt: the chat goes back to right before its turn and the text returns to the input. Codex does not
     * undo file changes (only the chat history goes back).
     */
    fun editMessage(userMessageId: String, onRestored: (String) -> Unit) = editMessageImpl(userMessageId, onRestored)

    // ------------------------------------------------------------------ MCP servers (Codex's config.toml)

    /** Native configuration, connection and authentication are separate observations. */
    data class McpServer(val name: String, val config: JsonObject, val status: String?, val error: String?,
        val toolCount: Int, val authStatus: String? = null,
        val configurable: Boolean = true, val pluginId: String? = null, val httpOrigin: String? = null)

    internal val _mcpAuthEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val mcpAuthEvents: SharedFlow<String> = _mcpAuthEvents

    /** Settings targets remain independent of the thread currently displayed. */
    fun mcpSettingsTarget(): String = defaultAccountScope()

    /** Read all pages of the native status snapshot. A returned row is not proof of connection. */
    suspend fun mcpList(threadId: String? = null, expectedTarget: String = mcpSettingsTarget()) : Result<List<McpServer>> = mcpListImpl(threadId, expectedTarget)

    /** Start the Agent's own OAuth flow, not an application-owned MCP client. */
    suspend fun startMcpOAuth(name: String, threadId: String? = null,
        expectedTarget: String = mcpSettingsTarget()) : Result<String> = startMcpOAuthImpl(name, threadId, expectedTarget)

    /** Names of the MCP servers in Codex's config. */
    suspend fun configuredMcpServers(binding: RustCodexRuntime.Binding? = null, cwd: String? = null) : Result<JsonObject> = configuredMcpServersImpl(binding, cwd)

    suspend fun mcpServerNames(): Result<Set<String>> = mcpServerNamesImpl()

    /** Adds or edits a local MCP server in the native user config. */
    suspend fun addLocalMcp(name: String, command: List<String>, env: Map<String, String>,
        expectedTarget: String = mcpSettingsTarget(), threadId: String? = null,
        enabled: Boolean? = null, editing: Boolean = false) : Result<Unit> = addLocalMcpImpl(name, command, env, expectedTarget, threadId, enabled, editing)

    /** Adds or edits a remote (HTTP) MCP server in the native user config. */
    suspend fun addRemoteMcp(name: String, url: String, headers: Map<String, String>,
        expectedTarget: String = mcpSettingsTarget(), threadId: String? = null,
        enabled: Boolean? = null, editing: Boolean = false) : Result<Unit> = addRemoteMcpImpl(name, url, headers, expectedTarget, threadId, enabled, editing)

    suspend fun removeMcp(name: String, expectedTarget: String = mcpSettingsTarget(), threadId: String? = null): Result<Unit> =
        writeMcp(name, JsonNull, expectedTarget, threadId)

    // ------------------------------------------------------------------ approvals & questions

    /** Reply with the exact decision advertised by the live native request. */
    fun replyCommandDecision(key: String, decision: JsonElement) = replyCommandDecisionImpl(key, decision)

    /** Allows a request: once, or for the rest of the session ([always]). */
    fun approve(key: String, always: Boolean = false) = approveImpl(key, always)

    /** Allows a command and saves the rule Codex suggested (its command prefix), so it is never asked again. */
    fun approveRule(key: String) = approveRuleImpl(key)

    /** Declines a request; [feedback] (optional) is sent to Codex right after, in the same turn. */
    fun deny(key: String, feedback: String? = null) = denyImpl(key, feedback)

    fun replyElicitation(key: String, action: String, content: JsonObject?) = replyElicitationImpl(key, action, content)

    fun approveTool(toolCall: ToolCall) = pendingForTool(toolCall.id) { approve(it) }
    fun rejectTool(toolCall: ToolCall, reason: String?) = pendingForTool(toolCall.id) { deny(it, reason) }

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) = submitChoicesImpl(toolCall, responses)

    fun cancelChoices(toolCall: ToolCall) = cancelChoicesImpl(toolCall)

    // ------------------------------------------------------------------ queue

    internal var queueRefreshJob: Job? = null
    internal var queueReadSequence = 0L
    // Last visible queue, only for immediate local feedback. Re-read the input before mutating it.
    internal var queueClientIds: Pair<String, Map<String, String>>? = null

    /** "Send now": the queued message joins the running turn (Codex reads it at its next step) instead of waiting. */
    fun sendQueuedNow(id: String) = sendQueuedNowImpl(id)

    fun deleteQueued(id: String) = deleteQueuedImpl(id)

    // ------------------------------------------------------------------ events

    /** Hidden title threads: their reply ends here. */
    internal val titleRuns = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String?>>()
    internal val titleAnswers = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Chats already asked for a title in this run of the app. */
    internal val titleAsked = java.util.Collections.synchronizedSet(HashSet<String>())

    internal val historyRefreshQueue = ai.antigem.data.agent.HistoryRefreshQueue<RustCodexRuntime.Binding?>(
        backendScope, worker, ::historyKey, { refreshThreads(it) }
    )

    // streaming deltas arrive many times a second: the UI active lane updates at most every 40 ms
    internal fun emitNow(forceSlowTelemetry: Boolean = true) = emitNowImpl(forceSlowTelemetry)

    // ------------------------------------------------------------------ helpers

    internal fun textInput(text: String) = buildJsonObject {
        put("type", "text"); put("text", text); put("text_elements", JsonArray(emptyList()))
    }

    internal fun workspacePath(conv: Conversation): String? = conv.workspaceUri.removePrefix("file://").takeIf { it.startsWith("/") }

    companion object {
        internal const val TAG = "CodexBackend"
        /** Live copies kept of chats replying while not on screen. */
        internal const val MAX_SHADOWS = 12

        /** The small model Codex's own app names chats with (when the plan offers it; else the chat's model). */
        internal const val TITLE_MODEL = "gpt-5.6-luna"
        /** One title of at most 36 characters, as Codex's own app asks for it. */
        internal val TITLE_SCHEMA = createCodexTitleSchema()

        /** Codex's own commands in the "/" menu of a Codex chat. */
        val BUILTIN_COMMANDS = createCodexBuiltinCommands()
    }
}
