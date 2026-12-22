package ai.antigem.data.agent.claude

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.local.LocalServerManager
import ai.antigem.core.resources.R
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextTokenGroup
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Claude Code chat backend. The bridge runs one `claude` process per conversation; this class attaches to the
 * conversation's WebSocket, sends prompts / control messages, and maps stream-json events into the shared chat state
 * ([store]) through [ClaudeTranscript]. It also owns the per-chat controls (model, effort, thinking, permission mode)
 * and the live indicators (prompt cache, context window, plan limits).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClaudeChatBackend(
    internal val application: Application,
    internal val backendScope: CoroutineScope,
    internal val store: ChatSessionStore,
    internal val prefs: ClaudePreferences,
    internal val client: ClaudeBridgeClient = ClaudeBridgeClient(context = application),
    internal val uiHooks: ai.antigem.data.agent.AgentUiHooks = ai.antigem.data.agent.AgentUiHooks.NoOp
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.CLAUDE
    val localTeam = ClaudeLocalTeam(this)

    internal val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    // Claude keeps its own message / error state: the Antigravity backend writes the shared store and must never
    // touch a Claude chat (ChatViewModel shows the state of the agent that owns the chat on screen)
    internal val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    internal val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    internal val _startupStatus = MutableStateFlow<String?>(null)
    /** Set while a sent message waits for the claude process to boot (seconds on a phone), or while compacting. */
    val startupStatus: StateFlow<String?> = _startupStatus.asStateFlow()

    internal val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    internal val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    override val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()
    internal val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    override val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()
    internal val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    internal val _isTurnActive = MutableStateFlow(false)
    /** A turn is in progress (including while waiting for an approval). */
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isTurnActive.asStateFlow()

    internal val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    // ---- models & chat controls
    internal val _modelInfos = MutableStateFlow<List<ClaudeModelInfo>>(emptyList())
    /** Models from the CLI's `initialize` (with supported effort levels). */
    val modelInfos: StateFlow<List<ClaudeModelInfo>> = _modelInfos.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** The CLI's models; empty until they are loaded (no placeholder). */
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    internal val _modelsError = MutableStateFlow<String?>(null)
    /** Why the model list could not be loaded (null while loading or after success). */
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()

    internal val _selectedModelId = MutableStateFlow("default")
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    internal val _activeModel = MutableStateFlow<String?>(null)
    /** Resolved model id the session is actually using (from the CLI). */
    val activeModel: StateFlow<String?> = _activeModel.asStateFlow()

    internal val _effort = MutableStateFlow<String?>(null)
    /** null = the model's default effort. */
    val effort: StateFlow<String?> = _effort.asStateFlow()

    internal val _appliedEffort = MutableStateFlow<String?>(null)
    /** The effort the running process really uses (`get_settings().applied.effort`), null until known. */
    val appliedEffort: StateFlow<String?> = _appliedEffort.asStateFlow()

    internal val _controlMessages = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** A chat control the CLI refused (shown as a toast), or other short notices. */
    val controlMessages: kotlinx.coroutines.flow.SharedFlow<String> = _controlMessages

    internal val _thinkingEnabled = MutableStateFlow(true)
    val thinkingEnabled: StateFlow<Boolean> = _thinkingEnabled.asStateFlow()

    internal val _permissionMode = MutableStateFlow("")
    internal val composerPlanPermissions = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val controlMutex = Mutex()
    val permissionMode: StateFlow<String> = _permissionMode.asStateFlow()


    internal data class SessionFlags(
        val fast: String? = null,
        val fastDisabledReason: String? = null,
        val ultracodeAvailable: Boolean? = null,
        val ultracodeRequested: Boolean? = null,
        val reportsUnanswered: Boolean = false
    )
    internal val sessionFlags = MutableStateFlow(SessionFlags())


    internal val _fastModeState = MutableStateFlow("off")
    val fastModeState: StateFlow<String> = _fastModeState.asStateFlow()

    internal val _outputStyles = MutableStateFlow<List<String>>(emptyList())
    val outputStyles: StateFlow<List<String>> = _outputStyles.asStateFlow()

    internal val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    internal val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    // ---- custom providers (Anthropic-compatible APIs; their models are "@provider/model")
    internal val _settingsConflicts = MutableStateFlow<List<String>>(emptyList())
    /** ANTHROPIC_* keys of settings.json that provider chats override. */
    val settingsConflicts: StateFlow<List<String>> = _settingsConflicts.asStateFlow()
    internal val _providers = MutableStateFlow<List<ClaudeProvider>>(emptyList())
    val providers: StateFlow<List<ClaudeProvider>> = _providers.asStateFlow()

    internal val _settingsEndpoint = MutableStateFlow<String?>(null)
    /** settings.json sends every chat to this endpoint (offered for moving into a provider). */
    val settingsEndpoint: StateFlow<String?> = _settingsEndpoint.asStateFlow()

    // the CLI's own models; [availableModels] adds the providers' models after them
    internal var officialModels: List<AiModel> = emptyList()

    /** A model of another provider was chosen in a chat that already has messages: waits for the user's answer. */
    data class ProviderSwitch(val modelId: String, val fromLabel: String, val toLabel: String, val resendTokens: Long?)

    internal val _pendingProviderSwitch = MutableStateFlow<ProviderSwitch?>(null)
    val pendingProviderSwitch: StateFlow<ProviderSwitch?> = _pendingProviderSwitch.asStateFlow()

    // ---- live indicators
    internal val _cacheInfo = MutableStateFlow<ClaudeTranscript.CacheInfo?>(null)
    val cacheInfo: StateFlow<ClaudeTranscript.CacheInfo?> = _cacheInfo.asStateFlow()

    internal val _contextUsage = MutableStateFlow<ClaudeContextUsage?>(null)
    val contextUsage: StateFlow<ClaudeContextUsage?> = _contextUsage.asStateFlow()

    internal val _rateLimits = MutableStateFlow<Map<String, ClaudeUnifiedWindow>>(emptyMap())
    val rateLimits: StateFlow<Map<String, ClaudeUnifiedWindow>> = _rateLimits.asStateFlow()
    /** The stream's windows that a newer usage fetch replaced: not shown again until the stream sends new ones. */
    @Volatile internal var supersededLimits: Map<String, ClaudeUnifiedWindow>? = null

    /**
     * A fresh plan-usage fetch is newer than the windows the last reply carried: drop those so the fetched numbers show
     * (otherwise they stay up all day until the next message). The next rate-limit event from a reply shows again.
     */
    fun dropLiveRateLimits() {
        supersededLimits = transcript.rateLimits
        _rateLimits.value = emptyMap()
    }

    internal val _sessionCost = MutableStateFlow(0.0)
    val sessionCost: StateFlow<Double> = _sessionCost.asStateFlow()

    internal val _needsLogin = MutableStateFlow(false)
    /** The last turn failed because the CLI is not signed in. */
    val needsLogin: StateFlow<Boolean> = _needsLogin.asStateFlow()

    internal val _pendingPermissions = MutableStateFlow<List<ClaudeTranscript.PendingPermission>>(emptyList())
    /** Tool approvals and plan approvals waiting for the user (questions are answered on their card). */
    val pendingPermissions: StateFlow<List<ClaudeTranscript.PendingPermission>> = _pendingPermissions.asStateFlow()

    /** Called after a turn so plan usage can refresh. */
    var onTurnFinished: () -> Unit = {}

    // ---- everything below is only touched on [worker]
    internal val worker = Dispatchers.Default.limitedParallelism(1)
    internal val transcript = ClaudeTranscript(application).also { it.isCustomProvider = { providerOf(_selectedModelId.value).isNotEmpty() } }
    internal var attachedId: String? = null
        set(value) {
            if (field != value) attachmentRevision++
            field = value
        }
    internal var attachmentRevision = 0L
        private set

    internal fun ownsAttachment(id: String, revision: Long): Boolean =
        attachedId == id && attachmentRevision == revision

    internal fun ownsSelectedAttachment(id: String, revision: Long): Boolean =
        ownsAttachment(id, revision) &&
            store.currentConversation.value?.let { it.id == id && it.agent == AgentKind.CLAUDE } == true

    internal var historyLoadOwner: Any? = null
    internal var socket: ClaudeSocket? = null
    internal var socketJob: Job? = null
    internal val messagePublisher = AgentCoalescingTask(backendScope, worker, 40L, { emitNow(forceTelemetry = false) })
    internal var lastTelemetryEmitAtMs = 0L
    internal var lastTelemetryConversationId: String? = null
    internal var lastTelemetryTurnActive: Boolean? = null
    internal var lastSeq = -1L
    internal var processLive = false
    internal val outbox = ArrayDeque<String>()
    internal val replies = HashMap<String, CompletableDeferred<ClaudeControlResponseInner>>()
    // the permission mode was changed in this chat; untouched it is left to the user's settings.json default
    @Volatile internal var modeTouched = false
    // model / effort / thinking were changed in this chat (a new chat otherwise follows the settings.json defaults)
    @Volatile internal var controlsTouched = false
    // settings.json defaults for new chats: model, effortLevel, alwaysThinkingEnabled
    @Volatile internal var chatDefaults = ChatDefaults()
    // the mode new chats start in: the bridge's default (Auto unless the user set one in settings.json)
    @Volatile internal var defaultPermissionMode = prefs.cachedDefaultMode()
    // true once the user explicitly selects a permission mode in-app so new chats & panel stay aligned
    @Volatile internal var userSelectedDefaultMode = prefs.hasUserDefaultMode()
    internal val localConversations = LinkedHashMap<String, Conversation>()
    // controls of chats opened in this app session (model / effort / thinking), by chat id
    internal val chatControls = HashMap<String, ChatControls>()
    // a sent message is waiting for the process the bridge spawns for it
    internal var awaitingProcess = false
    // shows the start-up notice only when the process takes a while (a quick start just shows the typing dots)
    internal var startupNoticeJob: Job? = null
    internal var outboxWatchdogJob: Job? = null
    internal val _isCompacting = MutableStateFlow(false)
    /** /compact (or auto-compaction) is running: the notice and the working row say so. */
    val isCompacting: StateFlow<Boolean> = _isCompacting.asStateFlow()
    // opening a chat whose process is live: its newest output is replayed from the bridge buffer up to this seq;
    // the chat is shown once (complete) when it arrives
    internal var replayUntilSeq: Long? = null
    internal var replayDeadline: Job? = null
    // messages sent while Claude was replying, not delivered yet: chat id → (uuid → entry); kept across chat switches
    internal val queuedByChat = HashMap<String, LinkedHashMap<String, ai.antigem.domain.model.QueuedMessage>>()
    // Worker-owned, bounded native command UUIDs; no optimistic acceptance.
    internal val contextReceipts = LinkedHashMap<String, Pair<String, (String) -> Unit>>()
    internal val workspaceAgentsDelivered = LinkedHashMap<String, String>()
    internal var loopJob: Job? = null
    internal val titleRefreshes = HashMap<String, Job>()
    internal val historyLock = Mutex()
    internal var lastHistoryRead: Pair<String, Long>? = null


    internal val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())
    /** The open chat's messages waiting for Claude to finish (shown in the queued-messages card). */
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()


    // a provider switch waiting for the running reply to end
    @Volatile internal var queuedRestart: String? = null


    internal data class ChatDefaults(val model: String? = null, val settings: JsonObject = JsonObject(emptyMap()), val thinking: Boolean = true)


    internal data class ChatControls(val model: String, val effort: String?, val thinking: Boolean)


    /** The folder the commands on show were read in; the latest request (an older answer arriving late is dropped). */
    internal data class InfoScope(val cwd: String?, val sessionId: String?, val runtimeId: String?, val endpoint: String)
    @Volatile internal var infoScope: InfoScope? = null
    internal val infoRequests = java.util.concurrent.atomic.AtomicInteger()


    /** Chats already asked for a title in this run of the app. */
    internal val titleAsked = HashSet<String>()


    // the "Provider error … retrying" notice is showing: the next model output (or the result) removes it
    internal var retryNoticeShown = false


    // ------------------------------------------------------------------ chat options & controls

    /** Default configuration and chat controls share the native model catalog and capability contract. */
    fun observeDefaultChatOptions(config: ClaudeConfigManager): Flow<List<AgentControl>> =
        observeDefaultChatOptionsImpl(config)

    fun selectDefaultChatOption(config: ClaudeConfigManager, id: String, choice: String) =
        selectDefaultChatOptionImpl(config, id, choice)

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        observeChatOptionsImpl(modelId)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) =
        selectChatOptionImpl(conversationId, modelId, optionId, choiceId)

    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl) =
        thinkingControlBinding()?.takeIf { option.id == "permission" && it.scope == option.scope &&
            it.conversationId == conversationId && it.modelId == modelId }

    override fun selectConfirmedChatOption(request: AgentControlRequest,
        onComplete: (AgentControlWriteState) -> Unit) = selectConfirmedPermission(request, onComplete)

    override fun selectModel(modelId: String) = selectModelImpl(modelId)

    /** The user confirmed moving this chat to [ProviderSwitch.modelId]'s provider. */
    fun confirmProviderSwitch() = confirmProviderSwitchImpl()

    fun cancelProviderSwitch() = cancelProviderSwitchImpl()

    /** Opens a new chat (same folder) on the model of the pending switch instead of moving this one. */
    fun startNewChatWithPendingModel() = startNewChatWithPendingModelImpl()

    fun setEffort(level: String?) = setEffortImpl(level)

    fun setThinking(enabled: Boolean) = setThinkingImpl(enabled)

    fun setComposerPlanMode(planning: Boolean) {
        val owner = currentConversation.value?.id ?: return
        setPermissionModeImpl(if (planning) "plan" else null, expectedOwner = owner)
    }

    fun loadChatDefaults() = loadChatDefaultsImpl()

    // ------------------------------------------------------------------ lifecycle & connection

    /** Loads the session list and model info and keeps the list fresh (Claude Code is enabled). */
    fun start() = startImpl()

    /** Claude Code was turned off: stop polling and forget its chats. */
    fun stop() = stopImpl()

    override fun startNewChat() = startNewChatImpl()

    fun canChangeWorkspace(): Boolean = _messages.value.isEmpty()

    /** Sets the folder of the fresh chat that was just started (nothing sent yet), without changing the active project. */
    fun setWorkspaceOfNewChat(path: String) = setWorkspaceOfNewChatImpl(path)

    override fun selectConversation(id: String) = selectConversationImpl(id)

    suspend fun verifyNativeTuiHandoff(id: String): Result<Unit> = verifyNativeTuiHandoffImpl(id)

    override fun retryConnections() = retryConnectionsImpl()

    override fun onAppForegrounded() = onAppForegroundedImpl()

    /** The bridge lists the chat (its transcript exists); a chat only known locally has not been written yet. */
    fun nativeRuntimeId(id: String): String? = if (AuthPreferences.isRemoteEndpoint()) null else
        runCatching { ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(application, id) }.getOrNull()

    fun requiresNativeAccount(id: String): Boolean = !AuthPreferences.isRemoteEndpoint() &&
        (nativeRuntimeId(id) != null || isOnDisk(id))

    /** Stops listening to the current chat (another agent's chat is being opened). */
    override fun detach() = detachImpl()

    // ------------------------------------------------------------------ messaging, queue, approvals & rewind

    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean =
        sendMessageWithReceiptImpl(content, onNotSent, onAccepted)

    override fun checkpointKey(message: ChatMessage): String? =
        message.id.takeIf { it.startsWith("user_") }?.removePrefix("user_")

    fun sendQueuedNow(id: String) = sendQueuedNowImpl(id)

    fun deleteQueued(id: String) = deleteQueuedImpl(id)

    override fun stopStreaming() = stopStreamingImpl()

    fun approveTool(toolCall: ToolCall) = approveToolImpl(toolCall)

    /** Allow and remember: applies the CLI's [suggestionIndex]-th permission suggestion (a rule, a directory, a mode). */
    fun approveToolAlways(toolUseId: String, suggestionIndex: Int) = approveToolAlwaysImpl(toolUseId, suggestionIndex)

    fun rejectTool(toolCall: ToolCall, reason: String? = null) = rejectToolImpl(toolCall, reason)

    fun rejectToolById(toolUseId: String, reason: String?, interrupt: Boolean = false) =
        rejectToolByIdImpl(toolUseId, reason, interrupt)

    fun approvePlan(toolUseId: String, nextMode: String) = approvePlanImpl(toolUseId, nextMode)

    fun keepPlanning(toolUseId: String, feedback: String) = keepPlanningImpl(toolUseId, feedback)

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>, summaryDisplay: String) =
        submitChoicesImpl(toolCall, responses, summaryDisplay)

    fun skipChoices(toolCall: ToolCall) = skipChoicesImpl(toolCall)

    fun cancelChoices(toolCall: ToolCall) = cancelChoicesImpl(toolCall)

    fun editMessage(userMessageId: String, restoreCode: Boolean, onRestored: (String) -> Unit) =
        editMessageImpl(userMessageId, restoreCode, onRestored)

    fun regenerate(assistantMessageId: String) = regenerateImpl(assistantMessageId)

    /** The conversation as plain text (the CLI's /export format). */
    fun exportConversation(onResult: (ClaudeExportResult?) -> Unit) = exportConversationImpl(onResult)

    // ------------------------------------------------------------------ catalog, providers & sessions

    override fun deleteConversation(id: String) {
        localTeam.onSessionDeleted(id)
        deleteConversationImpl(id)
    }

    /** Copies the chat on the bridge (it is a chat of its own right away) and opens the copy. */
    override fun forkConversation(id: String) = forkConversationImpl(id)

    suspend fun loadMessages(conversationId: String): List<ChatMessage> = loadMessagesImpl(conversationId)

    override fun renameConversation(id: String, title: String) = renameConversationImpl(id, title)

    /** Archives / unarchives a chat on the bridge (a chat without a transcript yet cannot be archived). */
    override fun setArchived(id: String, archived: Boolean) = setArchivedImpl(id, archived)

    fun contextLengthOf(modelId: String): Long = contextLengthOfImpl(modelId)

    fun refreshContextUsage() = refreshContextUsageImpl()

    /** The "/" menu follows the open chat's project and execution environment. */
    fun refreshInfoForChat() = refreshInfoForChatImpl()

    fun refreshInfo(force: Boolean = true) = refreshInfoImpl(force)

    fun modelLabel(modelId: String): String = modelLabelImpl(modelId)

    suspend fun refreshProviders() = refreshProvidersImpl()

    fun saveProvider(provider: ClaudeProvider, onDone: (String?) -> Unit = {}) = saveProviderImpl(provider, onDone)

    fun deleteProvider(id: String) = deleteProviderImpl(id)

    fun fetchProviderModels(id: String, freeOnly: Boolean, onResult: (Result<List<ClaudeProviderModel>>) -> Unit) =
        fetchProviderModelsImpl(id, freeOnly, onResult)

    fun restartChat(id: String, onDone: (String) -> Unit) {
        localTeam.onSessionClosed(id)
        restartChatImpl(id, onDone)
    }

    fun restartProviderChats(id: String, onDone: (restarted: Int, busy: Int, error: String?) -> Unit) =
        restartProviderChatsImpl(id, onDone)

    fun fetchFormModels(provider: ClaudeProvider, freeOnly: Boolean, onResult: (ClaudeFetchOutcome) -> Unit) =
        fetchFormModelsImpl(provider, freeOnly, onResult)

    fun testProvider(provider: ClaudeProvider, model: String, onResult: (ClaudeProviderTestResult) -> Unit) =
        testProviderImpl(provider, model, onResult)

    fun importSettingsProvider(onDone: (String?) -> Unit = {}) = importSettingsProviderImpl(onDone)

    fun appCommand(text: String): ClaudeAppCommand? = appCommandImpl(text)

    suspend fun refreshSessions() = refreshSessionsImpl()

    companion object {
        internal const val TAG = "ClaudeChatBackend"

        /** The provider id of a custom model ("@openrouter/x" → "openrouter"), "" for Claude's own models. */
        fun providerOf(modelId: String): String = if (modelId.startsWith("@")) modelId.drop(1).substringBefore('/') else ""

        /** The model's own id (without "@provider/"). */
        fun rawModel(modelId: String): String = if (modelId.startsWith("@")) modelId.substringAfter('/') else modelId

        internal val IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
        /** The API takes inline images up to about 5 MB of base64; the app's shrunk images stay well below. */
        internal const val INLINE_IMAGE_BYTES = 3_500_000L

        /** The start-up notice appears only when Claude Code takes longer than this to answer a sent message. */
        internal const val STARTUP_NOTICE_DELAY_MS = 4_000L

        /** Built-in commands whose terminal view the app replaces with its own screen (see [appCommand]). */
        val APP_COMMANDS = mapOf(
            "usage" to "套餐额度与本聊天的花费",
            "context" to "上下文窗口用量",
            "model" to "选择模型",
            "effort" to "设置推理强度",
            "mcp" to "MCP 服务",
            "config" to "Claude Code 设置",
            "permissions" to "原生权限规则",
            "allowed-tools" to "原生权限规则",
            "plugin" to "插件管理",
            "skills" to "技能管理",
            "memory" to "原生记忆与指令",
            "login" to "账户登录",
            "clear" to "新建聊天"
        )

        /** Built-ins that do nothing useful in the app (terminal-only views, internal or removed commands). */
        internal val HIDDEN_COMMANDS = setOf(
            "color", "focus", "heapdump", "__remote-workflow", "workflow-launch-exec", "extra-usage", "agents", "import"
        )

        /** Permission modes in the order the mode menu shows them. */
        val PERMISSION_MODES = listOf(
            "default" to "Manual",
            "acceptEdits" to "自动接受编辑",
            "plan" to "Plan",
            "auto" to "Auto",
            "dontAsk" to "Don't ask"
        )
    }
}
