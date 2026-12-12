package ai.antigem.data.agent.claude

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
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
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    private val prefs: ClaudePreferences,
    private val client: ClaudeBridgeClient = ClaudeBridgeClient(context = application),
    private val uiHooks: ai.antigem.data.agent.AgentUiHooks = ai.antigem.data.agent.AgentUiHooks.NoOp
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.CLAUDE

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    // Claude keeps its own message / error state: the Antigravity backend writes the shared store and must never
    // touch a Claude chat (ChatViewModel shows the state of the agent that owns the chat on screen)
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _startupStatus = MutableStateFlow<String?>(null)
    /** Set while a sent message waits for the claude process to boot (seconds on a phone), or while compacting. */
    val startupStatus: StateFlow<String?> = _startupStatus.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    override val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()
    private val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    override val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()
    private val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    private val _isTurnActive = MutableStateFlow(false)
    /** A turn is in progress (including while waiting for an approval). */
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isTurnActive.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    // ---- models & chat controls
    private val _modelInfos = MutableStateFlow<List<ClaudeModelInfo>>(emptyList())
    /** Models from the CLI's `initialize` (with supported effort levels). */
    val modelInfos: StateFlow<List<ClaudeModelInfo>> = _modelInfos.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** The CLI's models; empty until they are loaded (no placeholder). */
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _modelsError = MutableStateFlow<String?>(null)
    /** Why the model list could not be loaded (null while loading or after success). */
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()

    private val _selectedModelId = MutableStateFlow("default")
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _activeModel = MutableStateFlow<String?>(null)
    /** Resolved model id the session is actually using (from the CLI). */
    val activeModel: StateFlow<String?> = _activeModel.asStateFlow()

    private val _effort = MutableStateFlow<String?>(null)
    /** null = the model's default effort. */
    val effort: StateFlow<String?> = _effort.asStateFlow()

    private val _appliedEffort = MutableStateFlow<String?>(null)
    /** The effort the running process really uses (`get_settings().applied.effort`), null until known. */
    val appliedEffort: StateFlow<String?> = _appliedEffort.asStateFlow()

    private val _controlMessages = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** A chat control the CLI refused (shown as a toast), or other short notices. */
    val controlMessages: kotlinx.coroutines.flow.SharedFlow<String> = _controlMessages

    private val _thinkingEnabled = MutableStateFlow(true)
    val thinkingEnabled: StateFlow<Boolean> = _thinkingEnabled.asStateFlow()

    private val _permissionMode = MutableStateFlow("")
    private val controlMutex = Mutex()
    val permissionMode: StateFlow<String> = _permissionMode.asStateFlow()

    private fun effortLabel(level: String?): String = when (level) {
        null -> application.getString(R.string.claude_ui_kit_effort_default)
        "none" -> "关闭"
        "low" -> application.getString(R.string.claude_ui_kit_effort_low)
        "medium" -> application.getString(R.string.claude_ui_kit_effort_medium)
        "high" -> application.getString(R.string.claude_ui_kit_effort_high)
        "xhigh" -> application.getString(R.string.claude_ui_kit_effort_xhigh)
        "max" -> application.getString(R.string.claude_ui_kit_effort_max)
        else -> level.replaceFirstChar { it.uppercase() }
    }

    /** Default configuration and chat controls share the native model catalog and capability contract. */
    fun observeDefaultChatOptions(config: ClaudeConfigManager): Flow<List<AgentControl>> =
        combine(config.settings, modelInfos, outputStyles) { settings, models, styles ->
            defaultChatOptions(settings, models, styles)
        }.distinctUntilChanged()

    private fun defaultChatOptions(settings: JsonObject?, models: List<ClaudeModelInfo>, styles: List<String>): List<AgentControl> {
        settings ?: return emptyList()
        fun str(key: String) = (settings[key] as? JsonPrimitive)?.contentOrNull
        val model = str("model") ?: "default"
        val defaultLabel = effortLabel(null)
        val selectableModels = models.filterNot { it.disabled }
        val modelInfo = selectableModels.firstOrNull { it.value == model }
            ?: selectableModels.singleOrNull { it.resolvedModel == model }
        val levels = modelInfo?.supportedEffortLevels.orEmpty()
        val effort = claudeConfiguredEffort(settings, modelInfo, model)?.takeIf { it in levels } ?: "default"
        val thinking = (settings["alwaysThinkingEnabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull?.toBooleanStrictOrNull()
        return buildList {
            add(AgentControl("model", application.getString(R.string.claude_settings_screen_default_model), model,
                (selectableModels.map {
                    AgentControlChoice(it.value, it.presentationName(), it.description)
                } + AgentControlChoice("default", defaultLabel)).distinctBy { it.id },
                category = "model", scope = AgentControlScope.GLOBAL))
            if (levels.isNotEmpty()) add(AgentControl("effortLevel", application.getString(R.string.claude_settings_screen_default_effort), effort,
                (listOf(AgentControlChoice("default", defaultLabel)) + levels.map { AgentControlChoice(it, effortLabel(it)) }).distinctBy { it.id },
                category = "thought_level", scope = AgentControlScope.GLOBAL))
            if (thinking != null) add(AgentControl("alwaysThinkingEnabled", application.getString(R.string.claude_chat_controls_thinking),
                thinking.toString(), listOf(AgentControlChoice("true", "开启"), AgentControlChoice("false", "关闭")),
                category = "thought_level", scope = AgentControlScope.GLOBAL, type = AgentControlType.TOGGLE,
                description = application.getString(R.string.claude_settings_screen_reason_before_answering)))
            if (styles.isNotEmpty()) add(AgentControl("outputStyle", application.getString(R.string.claude_settings_screen_output_style),
                str("outputStyle") ?: "default", styles.distinct().map { AgentControlChoice(it, it) },
                scope = AgentControlScope.GLOBAL, description = application.getString(R.string.claude_settings_screen_how_claude_writes_its_replies)))
        }
    }

    fun selectDefaultChatOption(config: ClaudeConfigManager, id: String, choice: String) {
        val control = defaultChatOptions(config.settings.value, modelInfos.value, outputStyles.value)
            .firstOrNull { it.id == id } ?: return
        if (control.choices.none { it.id == choice }) return
        val value = when {
            control.type == AgentControlType.TOGGLE -> JsonPrimitive(choice.toBooleanStrict())
            choice == "default" -> null
            else -> JsonPrimitive(choice)
        }
        if (id == "effortLevel") {
            val settings = config.settings.value ?: return
            val model = (settings["model"] as? JsonPrimitive)?.contentOrNull ?: "default"
            val info = modelInfos.value.firstOrNull { it.value == model }
                ?: modelInfos.value.singleOrNull { it.resolvedModel == model }
            config.saveSettings(claudeWriteConfiguredEffort(settings, info, model, value))
        } else config.setValue(id, value)
    }

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> {
        val custom = providerOf(modelId).isNotEmpty()
        val modelInfo = modelInfos.map { models -> models.firstOrNull { it.value == modelId && !it.disabled }.takeUnless { custom } }
            .distinctUntilChanged()
        val reasoning = combine(modelInfo, effort, appliedEffort, thinkingEnabled) { info, selected, applied, thinking ->
            val levels = info?.supportedEffortLevels.orEmpty()
            when {
                levels.isNotEmpty() -> AgentControl("reasoning", "推理", selected ?: "default",
                    (listOf<String?>(null) + levels).map { level ->
                        AgentControlChoice(level ?: "default", effortLabel(level) +
                            if (level == null && applied != null) " (${effortLabel(applied)})" else "")
                    }, category = "thought_level")
                info != null && !custom && info.supportsThinkingOff != false -> AgentControl("thinking",
                    application.getString(R.string.claude_chat_controls_thinking), thinking.toString(),
                    listOf(AgentControlChoice("true", application.getString(R.string.agclio_composer_on)),
                        AgentControlChoice("false", application.getString(R.string.agclio_ui_off))), category = "thought_level",
                    type = AgentControlType.TOGGLE)
                else -> null
            }
        }
        val hostGeneration = LocalServerManager.rustHostStatus.map { LocalServerManager.rustHostConnection().generation }
            .distinctUntilChanged()
        val permissions = combine(modelInfo, permissionMode, hostGeneration) { info, mode, generation ->
            Triple(info, mode, generation)
        }.flatMapLatest { (info, mode, generation) ->
            flow {
                emit(null as AgentControl?)
                if (generation == null || (info == null && !custom)) return@flow
                val catalog = try {
                    RustPermissionManager.catalog(source = "claude", claudeContext = org.json.JSONObject()
                        .put("currentMode", mode).put("customProvider", custom)
                        .put("supportsAutoMode", info?.supportsAutoMode == true))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }
                val shortcuts = catalog?.shortcuts.orEmpty()
                if (shortcuts.isNotEmpty()) {
                    val selectedShortcut = shortcuts.firstOrNull { it.selected }
                    val activeNonShortcut = if (selectedShortcut == null) {
                        catalog?.options?.firstOrNull { it.selected && shortcuts.none { s -> s.id == it.id } }
                    } else null
                    val displayed = buildList {
                        shortcuts.forEach { add(AgentControlChoice(it.id, it.id, permissionKind = it.kind)) }
                        if (activeNonShortcut != null) {
                            add(AgentControlChoice(activeNonShortcut.id, activeNonShortcut.id, permissionKind = activeNonShortcut.kind))
                        }
                    }
                    val selectedPermissionId = selectedShortcut?.id
                        ?: activeNonShortcut?.id
                        ?: displayed.firstOrNull { it.id == "default" }?.id
                        ?: displayed.firstOrNull()?.id
                    emit(AgentControl("permission", "权限", selectedPermissionId, displayed, category = "permission"))
                }
            }
        }
        val nativeFlags = combine(modelInfo, sessionFlags) { info, flags ->
            buildList {
                if (info?.supportsFastMode == true && flags.fast != null) {
                    add(AgentControl("speed", "Fast", (flags.fast != "off").toString(),
                        listOf(AgentControlChoice("false", "关闭"), AgentControlChoice("true", "开启")),
                        category = "speed", type = AgentControlType.TOGGLE,
                        description = listOfNotNull(
                            "快速模式可能增加费用。",
                            "当前冷却中".takeIf { flags.fast == "cooldown" },
                            flags.fastDisabledReason?.takeUnless { it in setOf("sdk_opt_in_required", "pending") }
                        ).joinToString(" · ")))
                }
                if (flags.ultracodeAvailable == true && flags.ultracodeRequested != null) {
                    add(AgentControl("ultracode", "Ultracode", flags.ultracodeRequested.toString(),
                        listOf(AgentControlChoice("false", "关闭"), AgentControlChoice("true", "开启")),
                        category = "model_config", type = AgentControlType.TOGGLE,
                        description = "每次任务启用动态工作流"))
                }
            }
        }
        return combine(reasoning, permissions, nativeFlags) { reasoningOption, permissionOption, flags ->
            listOfNotNull(reasoningOption, permissionOption) + flags
        }
    }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val conv = store.currentConversation.value ?: return
        if (conv.id != conversationId || conv.agent != kind || conv.acpProvider != null || conv.paseo ||
            selectedModelId.value != modelId) return
        val custom = providerOf(modelId).isNotEmpty()
        val info = modelInfos.value.firstOrNull { it.value == modelId && !it.disabled }.takeUnless { custom }
        when (optionId) {
            "reasoning" -> if (info?.supportedEffortLevels.orEmpty().isNotEmpty() &&
                (choiceId == "default" || choiceId in info?.supportedEffortLevels.orEmpty()))
                setEffort(choiceId.takeUnless { it == "default" })
            "thinking" -> if (info != null && info.supportedEffortLevels.isEmpty() && choiceId in setOf("true", "false"))
                setThinking(choiceId == "true")
            "permission" -> setPermissionMode(choiceId)
            "speed" -> if (info?.supportsFastMode == true && sessionFlags.value.fast != null &&
                choiceId in setOf("true", "false")) setSessionFlag("fastMode", choiceId == "true")
            "ultracode" -> if (sessionFlags.value.ultracodeAvailable == true &&
                sessionFlags.value.ultracodeRequested != null && choiceId in setOf("true", "false"))
                setSessionFlag("ultracode", choiceId == "true")
        }
    }

    private data class SessionFlags(
        val fast: String? = null,
        val fastDisabledReason: String? = null,
        val ultracodeAvailable: Boolean? = null,
        val ultracodeRequested: Boolean? = null,
        val reportsUnanswered: Boolean = false
    )
    private val sessionFlags = MutableStateFlow(SessionFlags())

    /** Only live native settings are changed; the CLI's next report owns the displayed state. */
    private fun setSessionFlag(key: String, enabled: Boolean) {
        val owner = store.currentConversation.value?.takeIf { it.agent == kind }?.id ?: return
        val model = _selectedModelId.value
        backendScope.launch(worker) {
            controlMutex.withLock {
                val connection = socket ?: return@withLock
                fun current() = processLive && attachedId == owner &&
                    store.currentConversation.value?.id == owner && socket === connection && _selectedModelId.value == model
                if (!current()) return@withLock
                suspend fun apply(value: Boolean): Boolean {
                    val reply = request(ClaudeControlRequestBody(subtype = "apply_flag_settings",
                        settings = buildJsonObject { put(key, JsonPrimitive(value)) }), timeoutMs = 15_000)
                    if (!current()) return false
                    if (reply?.subtype != "success") {
                        _controlMessages.tryEmit(reply?.error ?: "Claude Code 未确认配置变更")
                        return false
                    }
                    return true
                }
                // Match the upstream adapter: reset a stale Fast flag before opting in again.
                if (key == "fastMode" && enabled && !apply(false)) return@withLock
                if (apply(enabled)) syncApplied()
            }
        }
    }

    private val _fastModeState = MutableStateFlow("off")
    val fastModeState: StateFlow<String> = _fastModeState.asStateFlow()

    private val _outputStyles = MutableStateFlow<List<String>>(emptyList())
    val outputStyles: StateFlow<List<String>> = _outputStyles.asStateFlow()

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    // ---- custom providers (Anthropic-compatible APIs; their models are "@provider/model")
    private val _settingsConflicts = MutableStateFlow<List<String>>(emptyList())
    /** ANTHROPIC_* keys of settings.json that provider chats override. */
    val settingsConflicts: StateFlow<List<String>> = _settingsConflicts.asStateFlow()
    private val _providers = MutableStateFlow<List<ClaudeProvider>>(emptyList())
    val providers: StateFlow<List<ClaudeProvider>> = _providers.asStateFlow()

    private val _settingsEndpoint = MutableStateFlow<String?>(null)
    /** settings.json sends every chat to this endpoint (offered for moving into a provider). */
    val settingsEndpoint: StateFlow<String?> = _settingsEndpoint.asStateFlow()

    // the CLI's own models; [availableModels] adds the providers' models after them
    private var officialModels: List<AiModel> = emptyList()

    /** A model of another provider was chosen in a chat that already has messages: waits for the user's answer. */
    data class ProviderSwitch(val modelId: String, val fromLabel: String, val toLabel: String, val resendTokens: Long?)

    private val _pendingProviderSwitch = MutableStateFlow<ProviderSwitch?>(null)
    val pendingProviderSwitch: StateFlow<ProviderSwitch?> = _pendingProviderSwitch.asStateFlow()

    // ---- live indicators
    private val _cacheInfo = MutableStateFlow<ClaudeTranscript.CacheInfo?>(null)
    val cacheInfo: StateFlow<ClaudeTranscript.CacheInfo?> = _cacheInfo.asStateFlow()

    private val _contextUsage = MutableStateFlow<ClaudeContextUsage?>(null)
    val contextUsage: StateFlow<ClaudeContextUsage?> = _contextUsage.asStateFlow()

    private val _rateLimits = MutableStateFlow<Map<String, ClaudeUnifiedWindow>>(emptyMap())
    val rateLimits: StateFlow<Map<String, ClaudeUnifiedWindow>> = _rateLimits.asStateFlow()
    /** The stream's windows that a newer usage fetch replaced: not shown again until the stream sends new ones. */
    @Volatile private var supersededLimits: Map<String, ClaudeUnifiedWindow>? = null

    /**
     * A fresh plan-usage fetch is newer than the windows the last reply carried: drop those so the fetched numbers show
     * (otherwise they stay up all day until the next message). The next rate-limit event from a reply shows again.
     */
    fun dropLiveRateLimits() {
        supersededLimits = transcript.rateLimits
        _rateLimits.value = emptyMap()
    }

    private val _sessionCost = MutableStateFlow(0.0)
    val sessionCost: StateFlow<Double> = _sessionCost.asStateFlow()

    private val _needsLogin = MutableStateFlow(false)
    /** The last turn failed because the CLI is not signed in. */
    val needsLogin: StateFlow<Boolean> = _needsLogin.asStateFlow()

    private val _pendingPermissions = MutableStateFlow<List<ClaudeTranscript.PendingPermission>>(emptyList())
    /** Tool approvals and plan approvals waiting for the user (questions are answered on their card). */
    val pendingPermissions: StateFlow<List<ClaudeTranscript.PendingPermission>> = _pendingPermissions.asStateFlow()

    /** Called after a turn so plan usage can refresh. */
    var onTurnFinished: () -> Unit = {}

    // ---- everything below is only touched on [worker]
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val transcript = ClaudeTranscript(application).also { it.isCustomProvider = { providerOf(_selectedModelId.value).isNotEmpty() } }
    private var attachedId: String? = null
    private var socket: ClaudeSocket? = null
    private var socketJob: Job? = null
    private val messagePublisher = AgentCoalescingTask(backendScope, worker, 40, ::emitNow)
    private var lastSeq = -1L
    private var processLive = false
    private val outbox = ArrayDeque<String>()
    private val replies = HashMap<String, CompletableDeferred<ClaudeControlResponseInner>>()
    // the permission mode was changed in this chat; untouched it is left to the user's settings.json default
    @Volatile private var modeTouched = false
    // model / effort / thinking were changed in this chat (a new chat otherwise follows the settings.json defaults)
    @Volatile private var controlsTouched = false
    // settings.json defaults for new chats: model, effortLevel, alwaysThinkingEnabled
    @Volatile private var chatDefaults = ChatDefaults()
    // the mode new chats start in: the bridge's default (Auto unless the user set one in settings.json)
    @Volatile private var defaultPermissionMode = prefs.cachedDefaultMode()
    // true once the user explicitly selects a permission mode in-app so new chats & panel stay aligned
    @Volatile private var userSelectedDefaultMode = prefs.hasUserDefaultMode()
    private val localConversations = LinkedHashMap<String, Conversation>()
    // controls of chats opened in this app session (model / effort / thinking), by chat id
    private val chatControls = HashMap<String, ChatControls>()
    // a sent message is waiting for the process the bridge spawns for it
    private var awaitingProcess = false
    // shows the start-up notice only when the process takes a while (a quick start just shows the typing dots)
    private var startupNoticeJob: Job? = null
    private val _isCompacting = MutableStateFlow(false)
    /** /compact (or auto-compaction) is running: the notice and the working row say so. */
    val isCompacting: StateFlow<Boolean> = _isCompacting.asStateFlow()
    // opening a chat whose process is live: its newest output is replayed from the bridge buffer up to this seq;
    // the chat is shown once (complete) when it arrives
    private var replayUntilSeq: Long? = null
    private var replayDeadline: Job? = null
    // messages sent while Claude was replying, not delivered yet: chat id → (uuid → entry); kept across chat switches
    private val queuedByChat = HashMap<String, LinkedHashMap<String, ai.antigem.domain.model.QueuedMessage>>()
    // Worker-owned, bounded native command UUIDs; no optimistic acceptance.
    private val contextReceipts = LinkedHashMap<String, Pair<String, (String) -> Unit>>()
    private val workspaceAgentsDelivered = LinkedHashMap<String, String>()
    private var loopJob: Job? = null
    private val titleRefreshes = HashMap<String, Job>()
    private val historyLock = Mutex()
    private var lastHistoryRead: Pair<String, Long>? = null

    /** Loads the session list and model info and keeps the list fresh (Claude Code is enabled). */
    fun start() {
        if (loopJob?.isActive == true) return
        prefs.cachedInfo()?.let { applyInfo(it.copy(commands = emptyList())) }
        loopJob = backendScope.launch {
            refreshInfo(force = false)
            refreshProviders()
            loadChatDefaults()
            while (isActive) {
                refreshSessions()
                // The attached native stream already publishes the active turn's status.
                // Keep the faster catalog fallback for tasks without that stream.
                val focused = attachedId.takeIf { socketJob?.isActive == true && !AuthPreferences.isRemoteEndpoint() }
                delay(if (_conversations.value.any { it.isRunning && it.id != focused }) 5_000 else 30_000)
            }
        }
    }

    /** Claude Code was turned off: stop polling and forget its chats. */
    fun stop() {
        loopJob?.cancel()
        loopJob = null
        detach()
        _conversations.value = emptyList()
        synchronized(localConversations) { localConversations.clear() }
    }

    // ------------------------------------------------------------------ AgentChatBackend

    override fun startNewChat() {
        val id = UUID.randomUUID().toString()
        val conv = Conversation(
            id = id,
            title = "New Chat",
            modelId = _selectedModelId.value,
            sessionId = id,
            workspaceUri = ai.antigem.data.agent.nativeDraftWorkspace(application),
            agent = AgentKind.CLAUDE
        )
        showConversation(conv, loading = false)
        applyChatDefaults()
        _cacheInfo.value = null
        _contextUsage.value = null
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        backendScope.launch(worker) {
            detachLocked()
            transcript.reset(id)
            attachedId = id
            publishQueue()
        }
    }

    fun canChangeWorkspace(): Boolean = _messages.value.isEmpty()

    /** Sets the folder of the fresh chat that was just started (nothing sent yet), without changing the active project. */
    fun setWorkspaceOfNewChat(path: String) {
        val conv = store.currentConversation.value ?: return
        if (conv.agent != AgentKind.CLAUDE || _messages.value.isNotEmpty()) return
        val uri = ai.antigem.data.agent.appWorkspaceUri(application, path)
        val updated = conv.copy(workspaceUri = uri)
        store.currentConversation.value = updated
        upsertLocal(updated)
    }

    override fun selectConversation(id: String) {
        val conv = _conversations.value.find { it.id == id }
            ?: Conversation(id = id, title = "Claude 聊天", sessionId = id, agent = AgentKind.CLAUDE, readOnly = ClaudeTranscript.isSubagentId(id))
        _contextUsage.value = null
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        showConversation(conv, loading = true)
        backendScope.launch(worker) {
            detachLocked()
            attachedId = id
            publishQueue()
            loadAndAttach(id)
        }
    }

    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean {
        val atts = store.attachments.value
        if (content.isBlank() && atts.isEmpty()) return false
        val conv = store.currentConversation.value ?: return false
        if (conv.agent != AgentKind.CLAUDE) return false
        if (ClaudeTranscript.isSubagentId(conv.id)) { _controlMessages.tryEmit("子智能体聊天只能查看"); return false }
        store.attachments.value = emptyList()
        sendPrompt(conv, content.trim(), atts, onAccepted, onNotSent)
        return true
    }

    private fun sendPrompt(conv: Conversation, text: String, atts: List<ChatAttachment>,
        onAccepted: ((String) -> Unit)? = null, onNotSent: ((String) -> Unit)? = null) {
        val displayText = text.ifBlank { if (atts.any { it.isImage }) "Image" else "Attachment" }
        val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
            val first = ai.antigem.data.remote.PromptExpansion.collapse(displayText).lines().firstOrNull { it.isNotBlank() } ?: "Chat"
            first.take(40) + if (first.length > 40) "..." else ""
        } else conv.title
        val updated = conv.copy(title = title, updatedAt = System.currentTimeMillis(), modelId = _selectedModelId.value)
        store.currentConversation.value = updated
        upsertLocal(updated)
        _runState.value = AgentRunSnapshot(conversationId = conv.id, agent = AgentKind.CLAUDE, phase = AgentRunPhase.WAITING_MODEL)
        _isTurnActive.value = true
        _isStreaming.value = true
        _needsLogin.value = false

        val uuid = UUID.randomUUID().toString()
        backendScope.launch(worker) {
            if (attachedId != conv.id) {
                detachLocked()
                transcript.reset(conv.id)
                attachedId = conv.id
            }
            // A live, generation-pinned native socket is already the send
            // binding. Enter recovery/launch only when it is not available.
            ensureMemoryMcpAttached().onFailure {
                Log.w(TAG, "Unable to attach shared memory MCP", it)
            }
            val prepared = if (!AuthPreferences.isRemoteEndpoint() && processLive &&
                socketJob?.isActive == true && socket?.isCurrent() == true) {
                Result.success(false)
            } else client.prepareSend(conv.id, spawnConfig(), isOnDisk(conv.id))
            if (attachedId != conv.id || store.currentConversation.value?.id != conv.id) {
                onNotSent?.invoke(conv.id)
                return@launch
            }
            if (prepared.isFailure) {
                onNotSent?.invoke(conv.id)
                transcript.addLocalUserMessage(uuid, displayText, atts)
                transcript.addError("Claude Code 未启动", prepared.exceptionOrNull()?.message ?: "会话绑定失败")
                transcript.endTurn()
                emitNow()
                return@launch
            }
            val checkpointRuntime = if (AuthPreferences.isRemoteEndpoint()) null else
                runCatching { ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(application, conv.id) }.getOrNull()
            val checkpointStorage = if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null)
                ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime) else null
            if (prepared.getOrThrow()) {
                contextReceipts.clear()
                socketJob?.cancel()
                socketJob = null
                socket?.close()
                socket = null
                outbox.clear()
                lastSeq = -1
                processLive = false
            }
            ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "claude", uuid, atts)
            if (onAccepted != null) {
                contextReceipts[uuid] = conv.id to onAccepted
                while (contextReceipts.size > 128) contextReceipts.remove(contextReceipts.keys.first())
            }
            val wireText = prependWorkspaceAgentsIfNeeded(conv, text, checkpointRuntime)
            if (processLive && transcript.isTurnActive) {
                // Claude is replying: the CLI queues it (command_lifecycle "queued") and delivers it at the next tool
                // boundary, or as the next turn. Its replay adds it to the chat once it is delivered ("started").
                synchronized(queuedByChat) {
                    queuedByChat.getOrPut(conv.id) { LinkedHashMap() }[uuid] = ai.antigem.domain.model.QueuedMessage(
                        id = uuid,
                        text = displayText,
                        attachmentCount = atts.size,
                        canSendNow = true, // interrupts the current reply; the CLI then runs the queued message
                        canDelete = true,
                        interruptsCurrentTurn = true
                    )
                }
                publishQueue()
                // project checkpoint (when on): sent while Claude works, so marked mid-turn; its reply never waits for it
                if (checkpointStorage != null) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.CLAUDE, conv.id, conv.workspaceUri, uuid, displayText, storage = checkpointStorage)
                val frame = ClaudeJson.encodeToString(ClaudeUserMessage(uuid = uuid, message = ClaudeOutgoingMessage(buildBlocks(wireText, atts))))
                ensureConnected(conv.id)
                send(frame)
                return@launch
            }
            transcript.addLocalUserMessage(uuid, displayText, atts)
            if (!processLive) {
                awaitingProcess = true
                startupNoticeJob?.cancel()
                startupNoticeJob = backendScope.launch(worker) {
                    delay(STARTUP_NOTICE_DELAY_MS)
                    if (awaitingProcess) _startupStatus.value = "正在启动 Claude Code…"
                }
            }
            emitNow()
            // project checkpoint (when on): the files right before Claude gets the message. Suspend on IO
            // instead of runBlocking so the single-threaded worker stays responsive for events/cancel.
            if (checkpointStorage != null && ai.antigem.data.checkpoint.ProjectCheckpoints.mayCheckpoint(conv.workspaceUri, checkpointStorage)) {
                withContext(Dispatchers.IO) {
                    ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.CLAUDE, conv.id, conv.workspaceUri, uuid, displayText, storage = checkpointStorage)
                }
            }
            val frame = ClaudeJson.encodeToString(ClaudeUserMessage(uuid = uuid, message = ClaudeOutgoingMessage(buildBlocks(wireText, atts))))
            ensureConnected(conv.id)
            send(frame)
        }
    }

    /**
     * Claude Code does not natively read workspace `AGENTS.md`. Bridge the unified project
     * instructions as a hidden first-message block (re-sent on edit or after compaction) so
     * one project-level `AGENTS.md` applies across every engine without creating `CLAUDE.md`.
     */
    private suspend fun prependWorkspaceAgentsIfNeeded(
        conv: Conversation,
        text: String,
        runtimeId: String?,
    ): String {
        if (AuthPreferences.isRemoteEndpoint() || text.trimStart().startsWith("/")) return text
        val workspace = conv.workspaceUri.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() } ?: return text
        val manager = ai.antigem.data.agent.agy.AgyNativeConfigManager(application)
        val target = ai.antigem.data.agent.agy.AgyNativeConfigTarget(
            ai.antigem.data.agent.agy.AgyNativeConfigKind.AGENTS_MD,
            workspace = workspace,
        )
        val snap = runCatching {
            if (runtimeId != null) manager.inspectForRuntime(target, runtimeId) else manager.inspect(target)
        }.getOrNull() ?: return text
        val body = snap.text.trim()
        if (!snap.exists || body.isEmpty()) return text
        val fp = java.security.MessageDigest.getInstance("SHA-256")
            .digest(body.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val alreadySent = synchronized(workspaceAgentsDelivered) { workspaceAgentsDelivered[conv.id] == fp }
        if (alreadySent) return text
        synchronized(workspaceAgentsDelivered) {
            workspaceAgentsDelivered.remove(conv.id)
            workspaceAgentsDelivered[conv.id] = fp
            while (workspaceAgentsDelivered.size > 200) workspaceAgentsDelivered.remove(workspaceAgentsDelivered.keys.first())
        }
        val note = "[Agclio project instructions from workspace AGENTS.md — apply these project-wide instructions to this conversation.]\n\n$body"
        return ai.antigem.data.remote.PromptExpansion.labeled("", note) + text
    }

    /** Synchronize the shared MCP before a new Claude process starts; never overwrite another server. */
    private suspend fun ensureMemoryMcpAttached(): Result<Boolean> = runCatching {
        if (processLive || AuthPreferences.isRemoteEndpoint()) return@runCatching false
        val runtimeId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val existing = client.mcpServers(targetRuntimeId = runtimeId).getOrThrow().servers
            .firstOrNull { it.name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME }
        suspend fun removeExisting() {
            client.removeMcpServer(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                scope = "user",
                cwd = null,
                targetRuntimeId = runtimeId,
            ).getOrThrow().also { check(it.success) { "Claude shared memory MCP removal failed" } }
        }
        ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
            context = application,
            agent = AgentKind.CLAUDE,
            runtimeId = runtimeId,
            existingPresent = existing != null,
            existingConfig = existing?.config,
            onRemove = { removeExisting() },
            onUpsert = { endpoint, replacing ->
                if (replacing) removeExisting()
                client.addMcpServer(
                    ClaudeMcpAddRequest(
                        name = ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                        scope = "user",
                        transport = "http",
                        url = endpoint.url,
                        headers = endpoint.headers,
                    ),
                    targetRuntimeId = runtimeId,
                ).getOrThrow().also { check(it.success) { "Claude shared memory MCP add failed" } }
            },
        )
    }

    override fun checkpointKey(message: ChatMessage): String? =
        message.id.takeIf { it.startsWith("user_") }?.removePrefix("user_")

    private val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())
    /** The open chat's messages waiting for Claude to finish (shown in the queued-messages card). */
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()

    private fun publishQueue() {
        val id = attachedId ?: store.currentConversation.value?.id
        _queuedMessages.value = synchronized(queuedByChat) { id?.let { queuedByChat[it]?.values?.toList() }.orEmpty() }
    }

    /** A queued message was delivered (or dropped): out of the queue. */
    private fun dequeue(chatId: String?, uuid: String) {
        chatId ?: return
        val removed = synchronized(queuedByChat) { queuedByChat[chatId]?.remove(uuid) != null }
        if (removed) publishQueue()
    }

    /** The process is gone: the open chat's queued messages were never delivered. */
    private fun dropQueued(reason: String) {
        val dropped = synchronized(queuedByChat) { attachedId?.let { queuedByChat.remove(it) } }
        if (dropped.isNullOrEmpty()) return
        publishQueue()
        transcript.addError(
            if (dropped.size == 1) "排队消息未发送" else "${dropped.size} 条排队消息未发送",
            reason + "\n\n" + dropped.values.joinToString("\n") { "• " + it.text.take(120) }
        )
    }

    /** "Send now": interrupts the current reply; the CLI then runs the queued messages. */
    fun sendQueuedNow(id: String) {
        val chatId = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != chatId || store.currentConversation.value?.id != chatId) return@launch
            if (synchronized(queuedByChat) { queuedByChat[chatId]?.containsKey(id) == true })
                interruptAttachedTurn()
        }
    }

    /** Removes a pending queued user message via Claude Code's `cancel_async_message` control request. */
    fun deleteQueued(id: String) {
        val chatId = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != chatId || store.currentConversation.value?.id != chatId) return@launch
            if (synchronized(queuedByChat) { queuedByChat[chatId]?.containsKey(id) != true }) return@launch
            val reply = request(
                ClaudeControlRequestBody(subtype = "cancel_async_message", message_uuid = id),
                timeoutMs = 10_000
            )
            when {
                reply == null -> _controlMessages.tryEmit("取消排队消息超时，请稍后重试")
                reply.subtype == "error" -> _controlMessages.tryEmit(
                    reply.error?.takeIf { it.isNotBlank() } ?: "当前 Claude Code CLI 版本暂不支持取消排队消息"
                )
                else -> {
                    val cancelled = reply.response?.get("cancelled")?.jsonPrimitive?.booleanOrNull
                    if (cancelled == false) {
                        _controlMessages.tryEmit("该排队消息已进入执行，无法取消")
                    } else {
                        contextReceipts.remove(id)
                        dequeue(chatId, id)
                    }
                }
            }
        }
    }

    /** Check history and native process ownership before handing a saved chat to the TUI. */
    suspend fun verifyNativeTuiHandoff(id: String): Result<Unit> = withContext(worker) {
        runCatching {
            fun current() = store.currentConversation.value?.let {
                it.id == id && it.agent == AgentKind.CLAUDE && !it.readOnly
            } == true && attachedId == id
            check(current() && !transcript.isTurnActive && !_isTurnActive.value &&
                !awaitingProcess && outbox.isEmpty() && transcript.pendingList().isEmpty()) {
                "Claude 会话尚未就绪或仍有待处理交互。"
            }
            val saved = client.listSessions().getOrThrow().sessions.firstOrNull { it.id == id }
            check(saved != null && !saved.subagent && !saved.busy && current() &&
                !transcript.isTurnActive && !_isTurnActive.value && !awaitingProcess &&
                outbox.isEmpty() && transcript.pendingList().isEmpty()) {
                "Claude 原生历史不存在或会话仍在运行，请打开独立终端。"
            }
            ai.antigem.data.local.RustClaudeRuntime.prepareNativeTuiHandoff(id)
            check(current() && !_isTurnActive.value) { "Claude 会话已切换。" }
            detachLocked()
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    override fun stopStreaming() {
        val chatId = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId == chatId) interruptAttachedTurn()
        }
    }

    private suspend fun interruptAttachedTurn() {
        if (socket == null) {
            transcript.endTurn()
            emitNow()
            return
        }
        sendControl(ClaudeControlRequestBody(subtype = "interrupt"))
    }

    override fun deleteConversation(id: String) {
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        _conversations.value = _conversations.value.filter { it.id != id }
        synchronized(localConversations) { localConversations.remove(id) }
        backendScope.launch(worker) {
            if (attachedId == id) detachLocked()
            client.delete(id).mapCatching {
                check(it.success) { it.error ?: "原生会话删除未获确认" }
            }.onSuccess {
                ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
            }.onFailure { Log.w(TAG, "delete $id failed: ${it.message}") }
        }
        if (store.currentConversation.value?.id == id) startNewChat()
    }

    /** Copies the chat on the bridge (it is a chat of its own right away) and opens the copy. */
    override fun forkConversation(id: String) {
        val source = _conversations.value.find { it.id == id } ?: return
        val newId = UUID.randomUUID().toString()
        val title = "${source.title} (fork)"
        backendScope.launch {
            client.fork(source.id, newId, title)
                .mapCatching { if (!it.success) error(it.error ?: "桥接服务拒绝了请求") }
                .onSuccess {
                    val now = System.currentTimeMillis()
                    upsertLocal(source.copy(id = newId, sessionId = newId, title = title, createdAt = now, updatedAt = now, isRunning = false))
                    ai.antigem.data.files.AttachedFiles.shareCopies(application, id, newId)
                    withContext(Dispatchers.Main) { selectConversation(newId) }
                    refreshSessions()
                }
                .onFailure { _controlMessages.tryEmit("无法分叉此聊天：${it.message}") }
        }
    }

    override fun retryConnections() {
        backendScope.launch(worker) {
            val id = attachedId ?: return@launch
            if (store.currentConversation.value?.id != id) return@launch
            // a chat not on disk yet has no history to reload: just reconnect (its output is in the bridge buffer)
            if (isOnDisk(id)) loadAndAttach(id) else ensureConnected(id)
        }
        backendScope.launch { refreshSessions() }
    }

    override fun onAppForegrounded() {
        backendScope.launch { refreshSessions() }
        backendScope.launch(worker) {
            val id = attachedId ?: return@launch
            if (socketJob?.isActive != true && isOnDisk(id)) loadAndAttach(id)
        }
    }

    /** The bridge lists the chat (its transcript exists); a chat only known locally has not been written yet. */
    fun nativeRuntimeId(id: String): String? = if (AuthPreferences.isRemoteEndpoint()) null else
        runCatching { ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(application, id) }.getOrNull()

    fun requiresNativeAccount(id: String): Boolean = !AuthPreferences.isRemoteEndpoint() &&
        (nativeRuntimeId(id) != null || isOnDisk(id))

    private fun isOnDisk(id: String) =
        _conversations.value.any { it.id == id } && synchronized(localConversations) { id !in localConversations }

    /** Stops listening to the current chat (another agent's chat is being opened). */
    override fun detach() {
        _isStreaming.value = false
        _isTurnActive.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _isLoadingConversation.value = false
        _pendingPermissions.value = emptyList()
        _contextUsage.value = null
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        backendScope.launch(worker) { detachLocked() }
    }

    // ------------------------------------------------------------------ approvals, plans & questions

    fun approveTool(toolCall: ToolCall) = respondTool(toolCall.id) { p ->
        ClaudePermissionResult(behavior = "allow", updatedInput = p.input, toolUseID = p.toolUseId) to "RUNNING"
    }

    /** Allow and remember: applies the CLI's [suggestionIndex]-th permission suggestion (a rule, a directory, a mode). */
    fun approveToolAlways(toolUseId: String, suggestionIndex: Int) = respondTool(toolUseId) { p ->
        val suggestion = p.suggestions?.getOrNull(suggestionIndex)
        ClaudePermissionResult(
            behavior = "allow",
            updatedInput = p.input,
            updatedPermissions = suggestion?.let { JsonArray(listOf(it)) },
            toolUseID = p.toolUseId
        ) to "RUNNING"
    }

    fun rejectTool(toolCall: ToolCall, reason: String? = null) = rejectToolById(toolCall.id, reason)

    fun rejectToolById(toolUseId: String, reason: String?, interrupt: Boolean = false) = respondTool(toolUseId) { p ->
        val message = reason?.takeIf { it.isNotBlank() } ?: "User rejected this tool call."
        ClaudePermissionResult(behavior = "deny", message = message, interrupt = interrupt.takeIf { it }, toolUseID = p.toolUseId) to "REJECTED"
    }

    /** The native permission response approves ExitPlanMode and changes mode atomically. */
    fun approvePlan(toolUseId: String, nextMode: String) {
        if (nextMode !in setOf("acceptEdits", "default", "auto")) return
        respondTool(toolUseId) { p ->
            ClaudePermissionResult(behavior = "allow", updatedInput = p.input, toolUseID = p.toolUseId,
                updatedPermissions = JsonArray(listOf(buildJsonObject {
                    put("type", "setMode")
                    put("mode", nextMode)
                    put("destination", "session")
                }))) to "RUNNING"
        }
    }

    /** Plan rejected: Claude keeps planning with the feedback. */
    fun keepPlanning(toolUseId: String, feedback: String) = rejectToolById(
        toolUseId,
        feedback.ifBlank { "The user wants you to keep planning. Revise the plan before calling ExitPlanMode again." }
    )

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>, summaryDisplay: String) {
        backendScope.launch(worker) {
            val p = transcript.pendingFor(toolCall.id) ?: return@launch
            if (p.toolName != "AskUserQuestion") return@launch
            val input = claudeQuestionInput(p.input, responses, sessionFlags.value.reportsUnanswered) ?: return@launch
            if (!respond(p.requestId, ClaudePermissionResult(behavior = "allow", updatedInput = input, toolUseID = p.toolUseId))) return@launch
            transcript.markPermissionAnswered(p.toolUseId, "RUNNING", summaryDisplay)
            emitNow()
        }
    }

    fun skipChoices(toolCall: ToolCall) = respondTool(toolCall.id) { p ->
        val input = checkNotNull(claudeQuestionInput(p.input, null, sessionFlags.value.reportsUnanswered))
        ClaudePermissionResult(behavior = "allow", updatedInput = input, toolUseID = p.toolUseId) to "RUNNING"
    }

    fun cancelChoices(toolCall: ToolCall) = respondTool(toolCall.id) { p ->
        ClaudePermissionResult(behavior = "deny", message = "The user cancelled the question.", interrupt = true, toolUseID = p.toolUseId) to "REJECTED"
    }

    private fun respondTool(toolUseId: String, build: (ClaudeTranscript.PendingPermission) -> Pair<ClaudePermissionResult, String>) {
        backendScope.launch(worker) {
            val p = transcript.pendingFor(toolUseId) ?: return@launch
            val (result, status) = build(p)
            if (!respond(p.requestId, result)) return@launch
            transcript.markPermissionAnswered(p.toolUseId, status, result.message?.takeIf { status == "REJECTED" })
            emitNow()
        }
    }

    // ------------------------------------------------------------------ chat controls

    override fun selectModel(modelId: String) {
        val previous = _selectedModelId.value
        if (providerOf(modelId) != providerOf(previous)) {
            // the endpoint is fixed when the process starts: another provider means a new process
            val conv = store.currentConversation.value
            if (conv != null && (_messages.value.isNotEmpty() || isOnDisk(conv.id))) {
                _pendingProviderSwitch.value = ProviderSwitch(
                    modelId = modelId,
                    fromLabel = modelLabel(previous),
                    toLabel = modelLabel(modelId),
                    resendTokens = _contextUsage.value?.totalTokens?.takeIf { it > 0 } ?: _cacheInfo.value?.recacheTokens?.takeIf { it > 0 }
                )
                return
            }
            switchProvider(modelId)
            return
        }
        val sameProvider = providerOf(modelId)
        if (sameProvider.isNotEmpty()) {
            // context window, output limit and thinking budget are fixed when the process starts: a model of the same
            // provider with other limits needs a new process (the chat is resumed, nothing is lost)
            val p = _providers.value.find { it.id == sameProvider }
            if (p != null && p.limitsOf(rawModel(modelId)) != p.limitsOf(rawModel(previous))) {
                _controlMessages.tryEmit("${modelLabel(modelId)} 有不同的限制：聊天将重新启动以应用这些限制")
                switchProvider(modelId)
                return
            }
        }
        applyControl(
            // a provider's process knows its models by their own id
            live = ClaudeControlRequestBody(subtype = "set_model", model = rawModel(modelId)),
            spawn = BridgeConfigFrame(model = modelId),
            what = "模型",
            commit = {
                controlsTouched = true
                val previousEffort = _effort.value
                setSelectedModel(modelId)
                val info = _modelInfos.value.find { it.value == modelId }
                val levels = info?.supportedEffortLevels.orEmpty()
                if (!processLive) {
                    val nextEffort = configuredEffort(modelId)
                    _effort.value = nextEffort
                    if (previousEffort != null && previousEffort != nextEffort && levels.isNotEmpty() && previousEffort !in levels) {
                        _controlMessages.tryEmit("当前模型不支持「$previousEffort」推理强度，已恢复为模型默认档位")
                    }
                } else {
                    if (previousEffort != null && levels.isNotEmpty() && previousEffort !in levels) {
                        setEffort(null)
                        _controlMessages.tryEmit("当前模型不支持「$previousEffort」推理强度，已恢复为模型默认档位")
                    }
                }
                val supportsAuto = providerOf(modelId).isEmpty() && info?.supportsAutoMode == true
                if (_permissionMode.value == "auto" && info != null && !supportsAuto) {
                    setPermissionMode("default")
                    _controlMessages.tryEmit("当前模型不支持自动权限模式，已切换为「手动确认」")
                }
            },
            // the bridge remembers the chat's model for its next start (a reopened chat stays on the provider)
            configureLive = true
        )
    }

    /** The user confirmed moving this chat to [ProviderSwitch.modelId]'s provider. */
    fun confirmProviderSwitch() {
        val sw = _pendingProviderSwitch.value ?: return
        _pendingProviderSwitch.value = null
        switchProvider(sw.modelId)
    }

    fun cancelProviderSwitch() {
        _pendingProviderSwitch.value = null
    }

    /** Opens a new chat (same folder) on the model of the pending switch instead of moving this one. */
    fun startNewChatWithPendingModel() {
        val sw = _pendingProviderSwitch.value ?: return
        _pendingProviderSwitch.value = null
        val workspace = store.currentConversation.value?.workspaceUri
        startNewChat()
        if (!workspace.isNullOrBlank()) store.currentConversation.value?.let { store.currentConversation.value = it.copy(workspaceUri = workspace) }
        switchProvider(sw.modelId)
    }

    // a provider switch waiting for the running reply to end
    @Volatile private var queuedRestart: String? = null

    /**
     * Moves the chat to [modelId] of another provider: the process is stopped and the next prompt starts a new one
     * there, resuming the chat from its transcript. A running reply finishes first.
     */
    private fun switchProvider(modelId: String) {
        controlsTouched = true
        val previousEffort = _effort.value
        setSelectedModel(modelId)
        if (providerOf(modelId).isNotEmpty()) {
            _effort.value = null
            if (previousEffort != null) {
                _controlMessages.tryEmit("自定义提供商不支持推理强度档位，已恢复为默认")
            }
            if (_permissionMode.value == "auto") {
                modeTouched = true
                _permissionMode.value = "default"
                _controlMessages.tryEmit("自定义提供商不支持自动权限模式，已切换为「手动确认」")
            }
        }
        if (_isTurnActive.value) {
            queuedRestart = modelId
            _controlMessages.tryEmit("本条回复后切换到 ${modelLabel(modelId)}")
            return
        }
        restartOn(modelId)
    }

    private fun restartOn(modelId: String) {
        backendScope.launch(worker) {
            if (socket == null && !processLive) return@launch // not connected: the next connect sends the new model
            val id = attachedId
            if (id != null && client.ownsRustChat(id)) {
                client.restartSession(id).onFailure { _controlMessages.tryEmit("Claude 重启失败：${it.message}") }
                return@launch
            }
            send(ClaudeJson.encodeToString(BridgeConfigFrame(type = "bridge_restart", model = modelId, effort = _effort.value ?: "default")))
        }
    }

    private fun setSelectedModel(modelId: String) {
        _selectedModelId.value = modelId
        val conv = store.currentConversation.value
        if (conv != null && conv.agent == AgentKind.CLAUDE) store.currentConversation.value = conv.copy(modelId = modelId)
    }

    /** level: low | medium | high | xhigh | max, or null for the model default. */
    fun setEffort(level: String?) {
        val owner = store.currentConversation.value?.id ?: return
        val modelId = _selectedModelId.value
        backendScope.launch(worker) {
            val resolved = RustPermissionManager.claudeEffortControl(application, level).getOrElse { err ->
                _controlMessages.tryEmit(err.message ?: "无效的推理强度")
                return@launch
            }
            if (store.currentConversation.value?.id != owner || _selectedModelId.value != modelId) return@launch
            applyControl(
                live = ClaudeControlRequestBody(
                    subtype = "apply_flag_settings",
                    settings = buildJsonObject {
                        put("effortLevel", resolved.effort?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                        if (sessionFlags.value.ultracodeRequested == true) put("ultracode", JsonPrimitive(true))
                    }
                ),
                spawn = BridgeConfigFrame(effort = resolved.spawnEffort),
                what = "推理强度",
                commit = { controlsTouched = true; _effort.value = resolved.effort }
            )
        }
    }

    fun setThinking(enabled: Boolean) {
        val owner = store.currentConversation.value?.id ?: return
        val modelId = _selectedModelId.value
        backendScope.launch(worker) {
            val providerId = providerOf(modelId)
            val customProvider = providerId.isNotEmpty()
            val customBudget = if (customProvider) {
                _providers.value.find { it.id == providerId }?.limitsOf(rawModel(modelId))?.thinkingBudget ?: 0
            } else 0
            val resolved = RustPermissionManager.claudeThinkingControl(
                application, enabled, customProvider, customBudget
            ).getOrElse { err ->
                _controlMessages.tryEmit(err.message ?: "无法设置思考模式")
                return@launch
            }
            if (store.currentConversation.value?.id != owner || _selectedModelId.value != modelId) return@launch
            applyControl(
                live = if (!resolved.sendLive) null else ClaudeControlRequestBody(
                    subtype = "set_max_thinking_tokens",
                    max_thinking_tokens = resolved.maxThinkingTokens,
                    thinking_display = resolved.thinkingDisplay
                ),
                spawn = BridgeConfigFrame(thinking = resolved.spawnThinking),
                what = "思考",
                commit = { controlsTouched = true; _thinkingEnabled.value = resolved.enabled }
            )
        }
    }

    /** default (Manual) | acceptEdits | plan | auto | dontAsk */
    fun setPermissionMode(mode: String) {
        val owner = store.currentConversation.value?.id ?: return
        backendScope.launch(worker) {
            val selected = _selectedModelId.value
            val customProvider = providerOf(selected).isNotEmpty()
            val supportsAuto = !customProvider && _modelInfos.value.firstOrNull { it.value == selected }?.supportsAutoMode == true
            val validatedMode = RustPermissionManager.claudePermissionParams(
                application, mode, customProvider, supportsAuto
            ).getOrElse { err ->
                _controlMessages.tryEmit(err.message ?: "当前模型不支持该权限模式")
                return@launch
            }
            if (store.currentConversation.value?.id != owner) return@launch
            applyControl(
                live = ClaudeControlRequestBody(subtype = "set_permission_mode", mode = validatedMode),
                spawn = BridgeConfigFrame(permission_mode = validatedMode),
                what = "模式",
                commit = {
                    modeTouched = true
                    userSelectedDefaultMode = true
                    _permissionMode.value = validatedMode
                    defaultPermissionMode = validatedMode
                    prefs.saveDefaultMode(validatedMode, userSelected = true)
                }
            )
        }
    }

    /** An active CLI confirms the requested change before the controls publish it. */
    private fun applyControl(
        live: ClaudeControlRequestBody?,
        spawn: BridgeConfigFrame,
        what: String,
        commit: () -> Unit,
        configureLive: Boolean = false
    ) {
        val owner = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
        backendScope.launch(worker) {
            controlMutex.withLock {
                if (store.currentConversation.value?.id != owner || attachedId != owner) return@withLock
                val connection = socket
                val native = client.ownsRustChat(owner)
                if (!processLive) {
                    if (!native && connection != null) send(ClaudeJson.encodeToString(spawn))
                    commit()
                    return@withLock
                }
                if (connection == null || live == null) {
                    _controlMessages.tryEmit("当前 Claude 进程无法实时应用${what}变更")
                    return@withLock
                }
                val reply = request(live, timeoutMs = 15_000)
                if (attachedId != owner || store.currentConversation.value?.id != owner || socket !== connection) return@withLock
                when {
                    reply == null -> {
                        _controlMessages.tryEmit("Claude Code 未确认${what}变更")
                        syncApplied()
                    }
                    reply.subtype == "error" -> {
                        _controlMessages.tryEmit("Claude Code 拒绝了${what}变更：${reply.error ?: "未知错误"}")
                    }
                    else -> {
                        commit()
                        if (configureLive && (!native || spawn.model?.startsWith("@") == true))
                            send(ClaudeJson.encodeToString(spawn))
                        syncApplied()
                    }
                }
            }
        }
    }

    /** Reads only server-reported applied model and effort. */
    private suspend fun syncApplied() {
        val owner = attachedId ?: return
        val connection = socket ?: return
        if (!processLive || store.currentConversation.value?.id != owner) return
        val response = request(ClaudeControlRequestBody(subtype = "get_settings"), timeoutMs = 15_000)?.response ?: return
        if (attachedId != owner || store.currentConversation.value?.id != owner || socket !== connection) return
        val applied = runCatching { ClaudeJson.decodeFromJsonElement<ClaudeGetSettingsResult>(response) }.getOrNull()?.applied ?: return
        val flags = response["applied"] as? JsonObject
        fun flag(key: String) = (flags?.get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull?.toBooleanStrictOrNull()
        sessionFlags.value = sessionFlags.value.copy(
            ultracodeAvailable = flag("ultracodeAvailable"),
            ultracodeRequested = flag("ultracodeRequested")
        )
        applied.model?.let { selectResolvedModel(it) }
        _appliedEffort.value = applied.effort
        if ((response["applied"] as? JsonObject)?.containsKey("effort") == true) _effort.value = applied.effort
    }

    /**
     * Shows the model alias that runs [resolved] (a full id like `claude-opus-5-5`). The current choice is kept when
     * it already resolves to it (e.g. "default" → Opus 5.5).
     */
    private fun selectResolvedModel(resolved: String) {
        val provider = providerOf(_selectedModelId.value)
        if (provider.isNotEmpty()) {
            // a provider's process reports the model's own id; a router (openrouter/free) reports the model it picked,
            // which is not one of the provider's models: the choice stays
            val known = _providers.value.find { it.id == provider }?.models?.any { it.id == resolved } == true
            if (known && rawModel(_selectedModelId.value) != resolved) setSelectedModel("@$provider/$resolved")
            return
        }
        val infos = _modelInfos.value
        val current = infos.find { it.value == _selectedModelId.value }
        if (current?.value == resolved || current?.resolvedModel == resolved) return
        val match = infos.firstOrNull { it.value == resolved } ?: infos.firstOrNull { it.resolvedModel == resolved && it.value != "default" }
            ?: infos.firstOrNull { it.resolvedModel == resolved }
        setSelectedModel(match?.value ?: resolved)
    }

    /** New chats start with the settings.json defaults (the Chat defaults page). */
    private fun applyChatDefaults() {
        controlsTouched = false
        val d = chatDefaults
        _selectedModelId.value = d.model ?: "default"
        _effort.value = configuredEffort(_selectedModelId.value)
        _appliedEffort.value = null
        _thinkingEnabled.value = d.thinking
    }

    /** Reads the defaults for new chats from settings.json (and applies them to a new chat nothing was sent in). */
    fun loadChatDefaults() {
        backendScope.launch {
            client.settings().onSuccess { resp ->
                if (!resp.success) return@onSuccess
                val st = resp.settings
                fun str(key: String) = (st[key] as? JsonPrimitive)?.contentOrNull
                chatDefaults = ChatDefaults(
                    model = str("model"),
                    settings = st,
                    thinking = str("alwaysThinkingEnabled")?.toBooleanStrictOrNull() ?: true
                )
                val cur = store.currentConversation.value
                if (!controlsTouched && cur != null && cur.agent == AgentKind.CLAUDE && !isOnDisk(cur.id) && _messages.value.isEmpty()) {
                    applyChatDefaults()
                }
            }
        }
    }

    private data class ChatDefaults(val model: String? = null, val settings: JsonObject = JsonObject(emptyMap()), val thinking: Boolean = true)

    private fun configuredEffort(modelId: String): String? {
        if (providerOf(modelId).isNotEmpty()) return null
        val info = modelInfos.value.firstOrNull { it.value == modelId }
            ?: modelInfos.value.singleOrNull { it.resolvedModel == modelId }
        val value = claudeConfiguredEffort(chatDefaults.settings, info, modelId)
        return value?.takeIf { info == null || it in info.supportedEffortLevels }
    }

    private data class ChatControls(val model: String, val effort: String?, val thinking: Boolean)

    // ------------------------------------------------------------------ edit / regenerate / rewind / export

    /**
     * Edits the prompt with [userMessageId] in place, like the CLI's rewind: the chat is cut right before that
     * prompt (the next message continues from there) and the prompt text is returned for the input box. With
     * [restoreCode], files changed since that prompt are restored first.
     */
    fun editMessage(userMessageId: String, restoreCode: Boolean, onRestored: (String) -> Unit) {
        val conv = store.currentConversation.value ?: return
        val userUuid = userMessageId.removePrefix("user_")
        backendScope.launch(worker) {
            if (attachedId != conv.id) return@launch
            val text = transcript.userText(userUuid).orEmpty()
            if (restoreCode) rewindFilesLocked(userUuid)
            if (rewindLocked(conv.id, userUuid)) withContext(Dispatchers.Main) {
                if (store.currentConversation.value?.id == conv.id) onRestored(text)
            }
        }
    }

    /** Regenerates the reply [assistantMessageId]: the chat is cut before its prompt and that prompt is sent again. */
    fun regenerate(assistantMessageId: String) {
        val conv = store.currentConversation.value ?: return
        backendScope.launch(worker) {
            if (attachedId != conv.id) return@launch
            val userUuid = transcript.userBefore(assistantMessageId) ?: return@launch
            val text = transcript.userText(userUuid).orEmpty()
            val attachments = transcript.userAttachments(userUuid)
            val direct = attachments.filterNot { it.reference }
            val ready = withContext(Dispatchers.IO) {
                direct.mapNotNull { ai.antigem.data.files.AttachedFiles.prepareForSend(application, it) }
            }
            if (ready.size != direct.size) {
                _controlMessages.tryEmit("部分历史附件已不可读取，请编辑消息后重新选择。")
                return@launch
            }
            val refs = ai.antigem.data.files.AttachedFiles.refsOf(attachments)
            val prompt = if (refs.isEmpty()) text else listOf(text, ai.antigem.data.files.AttachedFiles.block(refs))
                .filter { it.isNotBlank() }.joinToString("\n\n")
            if (rewindLocked(conv.id, userUuid)) {
                withContext(Dispatchers.Main) {
                    store.currentConversation.value?.takeIf { it.id == conv.id }?.let { sendPrompt(it, prompt, ready) }
                }
            }
        }
    }

    /** Cuts chat [id] right before the prompt [userUuid] on the bridge and reloads it. */
    private suspend fun rewindLocked(id: String, userUuid: String): Boolean {
        _isLoadingConversation.value = true
        val res = client.rewind(id, userUuid).mapCatching { if (!it.success) error(it.error ?: "桥接服务拒绝了请求") }
        if (res.isFailure) {
            _isLoadingConversation.value = false
            _controlMessages.tryEmit("无法编辑此消息：${res.exceptionOrNull()?.message}")
            return false
        }
        if (store.currentConversation.value?.id != id) return false
        detachLocked()
        attachedId = id
        loadAndAttach(id)
        return true
    }

    /** Restores files changed since [userUuid] (Claude's file checkpoints). Returns the CLI's summary. */
    fun rewindFiles(userMessageId: String, dryRun: Boolean, onResult: (ClaudeRewindResult?) -> Unit) {
        backendScope.launch(worker) {
            val r = rewindFilesLocked(userMessageId.removePrefix("user_"), dryRun)
            withContext(Dispatchers.Main) { onResult(r) }
        }
    }

    private suspend fun rewindFilesLocked(userUuid: String, dryRun: Boolean = false): ClaudeRewindResult? {
        val id = attachedId ?: return null
        ensureConnected(id)
        val reply = request(ClaudeControlRequestBody(subtype = "rewind_files", user_message_id = userUuid, dry_run = dryRun)) ?: return null
        return reply.response?.let { runCatching { ClaudeJson.decodeFromJsonElement<ClaudeRewindResult>(it) }.getOrNull() }
            ?: ClaudeRewindResult(error = reply.error)
    }

    /** The conversation as plain text (the CLI's /export format). */
    fun exportConversation(onResult: (ClaudeExportResult?) -> Unit) {
        backendScope.launch(worker) {
            val id = attachedId
            val res = if (id == null) null else {
                ensureConnected(id)
                request(ClaudeControlRequestBody(subtype = "export_conversation"))?.response
                    ?.let { runCatching { ClaudeJson.decodeFromJsonElement<ClaudeExportResult>(it) }.getOrNull() }
            }
            withContext(Dispatchers.Main) { onResult(res) }
        }
    }

    /**
     * Loads a Claude conversation's messages without opening it (sidebar export / share). Asks
     * for the whole transcript: a chat whose process is still running (it stays up after a reply) otherwise came back
     * without the part written since that process started — for a chat started in it, empty.
     */
    suspend fun loadMessages(conversationId: String): List<ChatMessage> {
        val h = client.history(conversationId, full = true).getOrNull() ?: return emptyList()
        val t = ClaudeTranscript(application).apply { reset(conversationId) }
        h.entries.forEach { t.applyHistory(it) }
        t.finishHistory()
        return t.toChatMessages()
    }

    override fun renameConversation(id: String, title: String) {
        val clean = title.trim().ifBlank { return }
        _conversations.updateConversationRow(id) { it.copy(title = clean) }
        store.currentConversation.updateFocusedConversation(id) { it.copy(title = clean) }
        backendScope.launch {
            client.rename(id, clean).onFailure { Log.w(TAG, "rename failed: ${it.message}") }
            refreshSessions()
        }
    }

    /** Archives / unarchives a chat on the bridge (a chat without a transcript yet cannot be archived). */
    override fun setArchived(id: String, archived: Boolean) {
        val before = _conversations.value.find { it.id == id }?.archived ?: return
        if (before == archived) return
        _conversations.updateConversationRow(id) { it.copy(archived = archived) }
        store.currentConversation.updateFocusedConversation(id) { it.copy(archived = archived) }
        backendScope.launch {
            client.archive(id, archived)
                .mapCatching { if (!it.success) error(it.error ?: "桥接服务拒绝了请求") }
                .onFailure { e ->
                    Log.w(TAG, "archive $id failed: ${e.message}")
                    _conversations.updateConversationRow(id) { it.copy(archived = before) }
                    uiHooks.onErrorMessage("无法${if (archived) "归档" else "取消归档"}聊天：${e.message}")
                }
            refreshSessions()
        }
    }

    /** The context window the user saved for a custom model (0 = unknown or a Claude model). */
    fun contextLengthOf(modelId: String): Long {
        val provider = providerOf(modelId).ifEmpty { return 0 }
        return _providers.value.find { it.id == provider }?.limitsOf(rawModel(modelId))?.context ?: 0
    }

    /** The CLI assumes a window of its own for unknown models; with the real one the total, share and free space are right. */
    private fun ClaudeContextUsage.withRealWindow(window: Long): ClaudeContextUsage {
        if (window <= 0) return this
        return copy(
            maxTokens = window,
            percentage = totalTokens * 100.0 / window,
            categories = categories.map { if (it.name.startsWith("Free space", ignoreCase = true)) it.copy(tokens = (window - totalTokens).coerceAtLeast(0)) else it }
        )
    }

    fun refreshContextUsage() {
        backendScope.launch(worker) {
            if (!processLive || socket == null) return@launch
            request(ClaudeControlRequestBody(subtype = "get_context_usage"))?.response?.let {
                _contextUsage.value = runCatching { ClaudeJson.decodeFromJsonElement<ClaudeContextUsage>(it) }.getOrNull()
                    ?.withRealWindow(contextLengthOf(_selectedModelId.value))
                publishContextState()
            }
        }
    }

    // ------------------------------------------------------------------ models / sessions / info

    /** The folder whose skills and commands the "/" menu shows: the open Claude chat's project, else the active project. */
    private fun slashCwd(): String? =
        store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.workspaceUri?.removePrefix("file://")?.takeIf { it.startsWith("/") }
            ?: ai.antigem.data.agent.activeWorkspaceUri().removePrefix("file://").takeIf { it.startsWith("/") }

    /** The folder the commands on show were read in; the latest request (an older answer arriving late is dropped). */
    private data class InfoScope(val cwd: String?, val sessionId: String?, val runtimeId: String?, val endpoint: String)
    @Volatile private var infoScope: InfoScope? = null
    private val infoRequests = java.util.concurrent.atomic.AtomicInteger()

    private fun currentInfoScope(): InfoScope {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }
        val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
        val session = conv?.id?.takeIf { isOnDisk(it) || (attachedId == it && processLive) }
        val runtime = if (!remote && session == null)
            ai.antigem.data.local.RuntimeEnvironments.current(application).id else null
        return InfoScope(slashCwd(), session, runtime,
            if (remote) ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl else "local")
    }

    /** The "/" menu follows the open chat's project and execution environment. */
    fun refreshInfoForChat() {
        if (currentInfoScope() != infoScope) refreshInfo(force = false)
    }

    fun refreshInfo(force: Boolean = true) {
        val scope = currentInfoScope()
        if (scope != infoScope) _slashCommands.value = emptyList()
        val request = infoRequests.incrementAndGet()
        backendScope.launch {
            _isRefreshingModels.value = true
            client.info(refresh = force, cwd = scope.cwd, sessionId = scope.sessionId,
                targetRuntimeId = scope.runtimeId)
                .onSuccess { resp ->
                    val info = resp.info
                    if (request != infoRequests.get() || currentInfoScope() != scope) return@onSuccess
                    if (resp.success && info != null) {
                        infoScope = scope
                        applyInfo(info)
                        if (scope.sessionId == null) prefs.saveInfo(info)
                        _modelsError.value = null
                        resp.default_mode?.let { mode ->
                            if (!userSelectedDefaultMode) {
                                defaultPermissionMode = mode
                                if (scope.sessionId == null) prefs.saveDefaultMode(mode)
                            }
                            if (!processLive && !modeTouched) _permissionMode.value = defaultPermissionMode
                        }
                    } else {
                        _slashCommands.value = emptyList()
                        infoScope = null
                        _modelsError.value = resp.error ?: "Claude Code 没有返回模型列表"
                    }
                }
                .onFailure {
                    if (request == infoRequests.get() && currentInfoScope() == scope) {
                        _slashCommands.value = emptyList()
                        infoScope = null
                        _modelsError.value = it.message ?: "无法连接本地服务"
                    }
                }
            if (request == infoRequests.get()) _isRefreshingModels.value = false
        }
    }

    /** Models, slash commands and defaults from the CLI's `initialize` (live or cached). */
    private fun applyInfo(info: ClaudeInitializeInfo) {
        if (info.models.isNotEmpty()) {
            _modelInfos.value = info.models
            officialModels = info.models.filterNot { it.disabled }.map { m ->
                AiModel(
                    id = m.value,
                    displayName = m.presentationName(),
                    family = ai.antigem.domain.model.ModelFamily.CLAUDE,
                    description = m.description,
                    key = m.value,
                    baseName = m.displayName.ifBlank { m.value }
                )
            }
            publishModels()
            val conv = store.currentConversation.value
            if (!controlsTouched && conv?.agent == kind && !isOnDisk(conv.id) && _messages.value.isEmpty())
                _effort.value = configuredEffort(_selectedModelId.value)
        }
        _slashCommands.value = info.commands
            .filter { it.name !in HIDDEN_COMMANDS && !it.description.startsWith("(removed)") }
            .map { c ->
                val appDescription = APP_COMMANDS[c.name]
                SlashCommandItem(
                    name = c.name,
                    command = "/${c.name}",
                    description = appDescription ?: c.menuDescription.ifBlank { c.description },
                    argumentHint = if (appDescription != null) "" else c.argumentHint,
                    type = when {
                        appDescription != null -> "app"
                        c.builtin && !c.name.contains(':') -> "command"
                        else -> "skill"
                    }
                )
            }
        _outputStyles.value = info.available_output_styles
        info.fast_mode_state?.let { _fastModeState.value = it }
    }

    /** Claude's models, then every provider's models ("@provider/model", described by the provider's name). */
    private fun publishModels() {
        _availableModels.value = officialModels + _providers.value.flatMap { p ->
            p.models.map { m ->
                val ref = "@${p.id}/${m.id}"
                AiModel(
                    id = ref,
                    displayName = m.name?.takeIf { it.isNotBlank() } ?: m.id,
                    family = ai.antigem.domain.model.ModelFamily.OTHER,
                    description = listOfNotNull(p.name, m.contextLabel(p)).joinToString(" · "),
                    key = ref,
                    baseName = m.id
                )
            }
        }
    }

    /** Readable name of a model id, with the provider for a custom one ("Gemma 4 31B · OpenRouter"). */
    fun modelLabel(modelId: String): String {
        val provider = providerOf(modelId)
        val model = _availableModels.value.find { it.id == modelId }
        if (provider.isEmpty()) return "Claude " + (model?.displayName ?: modelId)
        val providerName = _providers.value.find { it.id == provider }?.name ?: provider
        return (model?.displayName ?: rawModel(modelId)) + " · " + providerName
    }

    suspend fun refreshProviders() {
        client.providers().onSuccess { resp ->
            if (!resp.success) return@onSuccess
            _providers.value = resp.providers
            _settingsEndpoint.value = resp.settings_endpoint?.takeIf { it.isNotBlank() }
            _settingsConflicts.value = resp.settings_conflicts
            publishModels()
        }.onFailure { Log.w(TAG, "providers failed: ${it.message}") }
    }

    /** Adds or updates [provider]; [onDone] gets the error, or null when it was saved. */
    fun saveProvider(provider: ClaudeProvider, onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val err = client.saveProvider(provider).fold({ if (it.success) null else it.error ?: "桥接服务拒绝了请求" }, { it.message ?: "失败" })
            if (err == null) refreshProviders()
            withContext(Dispatchers.Main) { onDone(err) }
        }
    }

    fun deleteProvider(id: String) {
        backendScope.launch {
            client.deleteProvider(id).onFailure { _controlMessages.tryEmit("无法移除此提供商：${it.message}") }
            refreshProviders()
        }
    }

    fun fetchProviderModels(id: String, freeOnly: Boolean, onResult: (Result<List<ClaudeProviderModel>>) -> Unit) {
        backendScope.launch {
            val res = client.fetchProviderModels(id, freeOnly).mapCatching { if (it.success) it.models else error(it.error ?: "提供商没有响应") }
            withContext(Dispatchers.Main) { onResult(res) }
        }
    }

    /** Restarts chat [id]'s process (when idle) so its next message uses the current provider settings. */
    fun restartChat(id: String, onDone: (String) -> Unit) {
        backendScope.launch {
            onDone(
                client.restartSession(id).fold(
                    { if (it.success) "已重启：下一条消息会使用当前的提供商设置" else it.error ?: "无法重启聊天" },
                    { it.message ?: "无法连接本地服务" }
                )
            )
        }
    }

    /** Restarts the idle running chats of provider [id]; [onDone] gets (restarted, busy) or an error. */
    fun restartProviderChats(id: String, onDone: (restarted: Int, busy: Int, error: String?) -> Unit) {
        backendScope.launch {
            client.restartProviderSessions(id).fold(
                { onDone(it.restarted, it.busy, if (it.success) null else it.error ?: "本地服务拒绝了请求") },
                { onDone(0, 0, it.message ?: "连不上桥接服务") }
            )
        }
    }

    /** Fetches the model list with the editor form's values, so an unsaved provider can be fetched too. */
    fun fetchFormModels(provider: ClaudeProvider, freeOnly: Boolean, onResult: (ClaudeFetchOutcome) -> Unit) {
        backendScope.launch {
            onResult(
                client.fetchFormModels(provider, freeOnly).fold(
                    { if (it.success) ClaudeFetchOutcome(it.models, null, it.raw) else ClaudeFetchOutcome(error = it.error ?: "提供商没有回答", raw = it.raw) },
                    { ClaudeFetchOutcome(error = it.message ?: "连不上桥接服务") }
                )
            )
        }
    }

    /** Sends one tiny request to [model] with [provider]'s current form values; [onResult] gets the outcome. */
    fun testProvider(provider: ClaudeProvider, model: String, onResult: (ClaudeProviderTestResult) -> Unit) {
        backendScope.launch {
            val res = client.testProvider(provider, model).fold(
                { it.result ?: ClaudeProviderTestResult(error = it.error ?: "桥接服务没有回应") },
                { ClaudeProviderTestResult(error = it.message ?: "连不上桥接服务") }
            )
            onResult(res)
        }
    }

    fun importSettingsProvider(onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val err = client.importSettingsProvider().fold({ if (it.success) null else it.error ?: "桥接服务拒绝了请求" }, { it.message ?: "失败" })
            if (err == null) {
                refreshProviders()
                loadChatDefaults()
            }
            withContext(Dispatchers.Main) { onDone(err) }
        }
    }

    /**
     * A slash command the app answers itself, or null to send [text] to Claude. Commands with arguments that only
     * change a chat control (`/model opus`, `/effort high`, `/rename x`) are applied through the app's controls so
     * the chips stay in sync.
     */
    fun appCommand(text: String): ClaudeAppCommand? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/")) return null
        val command = Regex("""^/([A-Za-z0-9_.:-]+)(?:\s+([\s\S]*))?$""").matchEntire(trimmed) ?: return null
        val name = command.groupValues[1].lowercase()
        val arg = command.groupValues[2].trim()
        return when (name) {
            "usage", "cost" -> ClaudeAppCommand.Usage
            "context" -> ClaudeAppCommand.Context
            "mcp" -> if (arg.isBlank()) ClaudeAppCommand.Mcp else null
            "config" -> if (arg.isBlank()) ClaudeAppCommand.Settings else null
            "permissions", "allowed-tools" -> if (arg.isBlank()) ClaudeAppCommand.Permissions else null
            "plugin" -> if (arg.isBlank()) ClaudeAppCommand.Plugins else null
            "skills" -> if (arg.isBlank()) ClaudeAppCommand.Skills else null
            "memory" -> if (arg.isBlank()) ClaudeAppCommand.Memory else null
            "login" -> if (arg.isBlank()) ClaudeAppCommand.Account else null

            "clear", "new" -> ClaudeAppCommand.NewChat
            "model" -> if (arg.isBlank()) ClaudeAppCommand.ModelPicker else {
                selectModel(arg)
                ClaudeAppCommand.Done("已请求切换模型：$arg，以 CLI 确认为准")
            }
            "effort" -> when {
                arg.isBlank() -> ClaudeAppCommand.ModelPicker
                arg.equals("auto", true) || arg.equals("default", true) -> {
                    setEffort(null)
                    ClaudeAppCommand.Done("已请求恢复模型默认推理强度")
                }
                arg.equals("status", true) -> ClaudeAppCommand.Done(
                    "当前推理强度："+(_appliedEffort.value ?: _effort.value ?: "模型默认")
                )
                arg.lowercase() in setOf("low", "medium", "high", "xhigh", "max") -> {
                    setEffort(arg.lowercase())
                    ClaudeAppCommand.Done("已请求设置推理强度：${effortName(arg)}")
                }
                else -> null // e.g. /effort ultracode: the native CLI owns the subcommand

            }
            "plan" -> if (arg.isBlank()) {
                setPermissionMode("plan")
                ClaudeAppCommand.Done("已请求进入计划模式")
            } else null
            "rename" -> if (arg.isBlank()) null else {
                store.currentConversation.value?.id?.let { renameConversation(it, arg) }
                ClaudeAppCommand.Done("已请求重命名聊天")
            }
            else -> null
        }
    }

    private fun effortName(level: String) = if (level.equals("xhigh", true)) "超高" else level.lowercase()

    /** Chats already asked for a title in this run of the app. */
    private val titleAsked = HashSet<String>()

    /**
     * Claude Code names a chat only when its client asks (the VS Code extension does; a chat run through the bridge never
     * got one, so it kept its first message as the title). After the first reply of a new chat, ask once: the title is
     * saved in the chat's transcript, where the bridge's chat list reads it.
     */
    private fun requestTitleOnce() {
        val id = attachedId ?: return
        val prompts = _messages.value.filter { it.role == ai.antigem.domain.model.MessageRole.USER }
        if (prompts.size != 1 || !titleAsked.add(id)) return
        val first = prompts.first()
        val typed = ai.antigem.data.remote.PromptExpansion.cleanTitle(first.content).trim()
        val files = first.attachments.map { it.name }.filter { it.isNotBlank() }
        val description = listOfNotNull(
            typed.takeIf { it.isNotBlank() },
            files.takeIf { it.isNotEmpty() }?.let { "Attached files: " + it.joinToString(", ") }
        ).joinToString("\n").take(2_000)
        if (description.isBlank()) return
        backendScope.launch(worker) {
            val reply = request(ClaudeControlRequestBody(subtype = "generate_session_title", description = description, persist = true), 60_000)
            val title = reply?.response?.get("title")?.jsonPrimitive?.contentOrNull
                ?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it).trim() }
            if (title.isNullOrBlank()) {
                Log.w(TAG, "no title for $id: ${reply?.error ?: "no reply"}")
                return@launch
            }
            _conversations.updateConversationRow(id) { it.copy(title = title) }
            synchronized(localConversations) { localConversations[id]?.let { localConversations[id] = it.copy(title = title) } }
            store.currentConversation.updateFocusedConversation(id) { it.copy(title = title) }
        }
    }

    /** The CLI writes a chat's AI title shortly after the first reply: look again a few times. */
    private fun scheduleTitleRefresh() {
        val id = attachedId ?: return
        titleRefreshes[id]?.cancel()
        val firstReply = _messages.value.count { it.role == ai.antigem.domain.model.MessageRole.USER } == 1
        titleRefreshes[id] = backendScope.launch {
            val waits = if (firstReply) longArrayOf(1_500, 6_000, 15_000) else longArrayOf(1_500)
            for (wait in waits) {
                delay(wait)
                if (loopJob?.isActive != true) break
                refreshSessions()
            }
        }
    }

    suspend fun refreshSessions() {
        val requestedAt = android.os.SystemClock.elapsedRealtimeNanos()
        val endpoint = if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl else "local"
        historyLock.withLock {
            val currentEndpoint = if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl else "local"
            if (endpoint != currentEndpoint) return@withLock
            if (lastHistoryRead?.let { it.first == endpoint && it.second >= requestedAt } == true) return@withLock
            val startedAt = android.os.SystemClock.elapsedRealtimeNanos()
            client.listSessions().onSuccess { resp ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (endpoint != (if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl else "local"))
                    return@onSuccess
                // A stopped polling loop must not publish its cancelled read.
            val fromBridge = resp.sessions.map { s ->
                Conversation(
                    id = s.id,
                    // an older bridge makes titles from the raw first prompt, hidden blocks included
                    title = ai.antigem.data.remote.PromptExpansion.cleanTitle(s.title).ifBlank { "Claude 聊天" },
                    sessionId = s.id,
                    createdAt = s.created_at,
                    updatedAt = s.updated_at,
                    isRunning = s.busy,
                    workspaceUri = ai.antigem.data.agent.appWorkspaceUri(application, s.cwd),
                    agent = AgentKind.CLAUDE,
                    archived = s.archived,
                    // a subagent nests under the chat (or subagent) that started it and can only be read
                    parentConversationId = s.parent_id.takeIf { s.subagent && it.isNotBlank() },
                    subagentRole = if (s.subagent) s.title.ifBlank { s.agent_type } else null,
                    subagentTypeName = s.agent_type.takeIf { s.subagent && it.isNotBlank() },
                    readOnly = s.subagent
                )
            }
            val ids = fromBridge.map { it.id }.toSet()
            val locals = synchronized(localConversations) {
                localConversations.keys.removeAll(ids)
                localConversations.values.toList()
            }
            val openId = store.currentConversation.value?.id
            val openRunning = _isTurnActive.value
            _conversations.value = mergeAgentConversations(locals, fromBridge)
                .map { if (it.id == openId) it.copy(isRunning = it.isRunning || openRunning) else it }
            val cur = store.currentConversation.value
            if (cur != null && cur.agent == AgentKind.CLAUDE) {
                fromBridge.find { it.id == cur.id }?.let { fresh ->
                    if (fresh.title != cur.title && fresh.title.isNotBlank()) {
                        store.currentConversation.value = cur.copy(title = fresh.title)
                    }
                }
            }
                lastHistoryRead = endpoint to startedAt
            }.onFailure { Log.w(TAG, "session list failed: ${it.message}") }
        }
    }

    // ------------------------------------------------------------------ socket

    private fun showConversation(conv: Conversation, loading: Boolean) {
        // the chat being left keeps its controls for when it is opened again (its process may still run with them)
        store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE && it.id != conv.id }?.let { prev ->
            synchronized(chatControls) { chatControls[prev.id] = ChatControls(_selectedModelId.value, _effort.value, _thinkingEnabled.value) }
        }
        modeTouched = false
        controlsTouched = false
        _permissionMode.value = if (loading) "" else defaultPermissionMode
        _appliedEffort.value = null
        sessionFlags.value = SessionFlags()
        val remembered = synchronized(chatControls) { chatControls[conv.id] }
        if (remembered != null) {
            controlsTouched = true
            _selectedModelId.value = remembered.model
            _effort.value = remembered.effort
            _thinkingEnabled.value = remembered.thinking
        } else {
            _effort.value = configuredEffort(conv.modelId ?: chatDefaults.model ?: "default")
            _thinkingEnabled.value = chatDefaults.thinking
        }
        store.currentConversation.value = conv
        _messages.value = emptyList()
        _conversationError.value = null
        _isLoadingConversation.value = loading
        _isStreaming.value = false
        _isTurnActive.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _pendingPermissions.value = emptyList()
        _needsLogin.value = false
    }

    private suspend fun loadAndAttach(id: String) {
        _isLoadingConversation.value = true
        val res = client.history(id)
        if (attachedId != id) return
        if (ClaudeTranscript.isSubagentId(id)) {
            res.onSuccess { h -> showSubagent(id, h) }
                .onFailure { _isLoadingConversation.value = false; _conversationError.value = "无法加载子智能体：${it.message}" }
            return
        }
        res.onSuccess { h ->
            transcript.reset(id)
            h.entries.forEach { transcript.applyHistory(it) }
            transcript.finishHistory()
            lastSeq = h.state.buffer_start_seq - 1
            processLive = h.state.live
            transcript.permissionMode?.let { _permissionMode.value = it }
            // resuming a chat continues on the model it last used (a running process is checked once attached)
            if (!controlsTouched) {
                when {
                    h.model_ref.isNotBlank() -> setSelectedModel(h.model_ref)
                    providerOf(_selectedModelId.value).isNotEmpty() -> _selectedModelId.value = chatDefaults.model ?: "default"
                }
            }
            if (!h.state.live && !controlsTouched) transcript.sessionModel?.let { selectResolvedModel(it) }
            val newest = h.state.next_seq - 1
            if (h.state.live && newest >= h.state.buffer_start_seq) {
                // the rest of the chat is in the bridge buffer: keep the loading state until it is replayed
                replayUntilSeq = newest
                replayDeadline?.cancel()
                // safety net only: the replay normally ends within a moment
                replayDeadline = backendScope.launch(worker) {
                    delay(3_000)
                    if (attachedId == id) finishReplay()
                }
            } else {
                finishReplay()
            }
            if (!client.ownsRustChat(id) || h.state.live) connect(id, h.state.buffer_start_seq)
        }.onFailure {
            if (it.isBridgeUnreachable() && BridgeStartup.isStartingUp()) {
                // the app just started and the local server is not up yet: keep loading and try again
                backendScope.launch(worker) {
                    delay(2_000)
                    if (attachedId == id) loadAndAttach(id)
                }
                return
            }
            _isLoadingConversation.value = false
            _conversationError.value = "无法加载 Claude 聊天：${it.message}"
        }
    }

    /**
     * A subagent's transcript, read-only: no process and no live connection (Claude cannot resume a subagent). While it
     * is running its transcript is read again every few seconds.
     */
    private fun showSubagent(id: String, h: ClaudeHistoryResponse) {
        transcript.reset(id)
        h.entries.forEach { transcript.applyHistory(it) }
        transcript.finishHistory()
        processLive = false
        emitNow()
        _isLoadingConversation.value = false
        if (_conversations.value.find { it.id == id }?.isRunning != true) return
        backendScope.launch(worker) {
            delay(4_000)
            if (attachedId != id) return@launch
            refreshSessions()
            val fresh = client.history(id).getOrNull() ?: return@launch
            if (attachedId == id) showSubagent(id, fresh)
        }
    }

    private fun finishReplay() {
        replayUntilSeq = null
        replayDeadline?.cancel()
        replayDeadline = null
        emitNow()
        _isLoadingConversation.value = false
    }

    private fun ensureConnected(id: String) {
        if (socketJob?.isActive == true) return
        if (client.ownsRustChat(id) && !awaitingProcess && !processLive && outbox.isEmpty()) return
        connect(id, if (lastSeq >= 0) lastSeq + 1 else -1)
    }

    private fun connect(id: String, since: Long) {
        socketJob?.cancel()
        socketJob = backendScope.launch(worker) {
            var nextSince = since
            while (isActive && attachedId == id) {
                var terminal = false
                client.connect(id, nextSince, spawnConfig()).collect { ev ->
                    when (ev) {
                        is ClaudeSocketEvent.Opened -> {
                            socket = ev.socket
                            while (outbox.isNotEmpty()) {
                                if (!ev.socket.send(outbox.first())) break
                                outbox.removeFirst()
                            }
                        }
                        is ClaudeSocketEvent.Frame -> if (attachedId == id) handleFrame(ev.frame)
                        is ClaudeSocketEvent.Closed -> {
                            socket = null
                            if (ev.error != null) Log.w(TAG, "socket closed: ${ev.error}")
                            terminal = ev.terminal
                            if (terminal && ev.error != null && attachedId == id) {
                                handleFrame(BridgeFrame(type = "bridge_error", error = ev.error))
                            }
                            if (terminal) outbox.clear()
                        }
                    }
                }
                socket = null
                if (attachedId != id || terminal) break
                delay(1500)
                nextSince = if (lastSeq >= 0) lastSeq + 1 else -1
            }
        }
    }

    private fun spawnConfig(): BridgeConfigFrame {
        val conv = store.currentConversation.value
        val cwd = conv?.workspaceUri?.removePrefix("file://")?.takeIf { it.isNotBlank() }
        return BridgeConfigFrame(
            cwd = cwd,
            // always explicit, so the process runs exactly what the controls show ("default" clears an older choice)
            model = _selectedModelId.value.ifBlank { "default" },
            permission_mode = _permissionMode.value.takeIf { it.isNotBlank() && (modeTouched || userSelectedDefaultMode) },
            effort = _effort.value ?: "default",
            thinking = if (_thinkingEnabled.value) "on" else "off"
        )
    }

    private fun handleFrame(frame: BridgeFrame) {
        when (frame.type) {
            "bridge_line" -> {
                val seq = frame.seq ?: return
                if (seq <= lastSeq) return
                if (lastSeq >= 0 && seq > lastSeq + 1) {
                    // frames were lost on the way: attach again from the first missing one (the bridge buffer
                    // still has it), otherwise e.g. a lost `result` leaves the turn running forever
                    Log.w(TAG, "missed frames ${lastSeq + 1}..${seq - 1}: re-attaching")
                    attachedId?.let { id ->
                        socket = null
                        connect(id, lastSeq + 1)
                    }
                    return
                }
                lastSeq = seq
                val data = frame.data
                val isReply = data?.get("type")?.jsonPrimitive?.contentOrNull == "control_response"
                if (isReply) deliverReply(data!!)
                val type = if (data != null && !isReply) transcript.applyLive(data) else ""
                // a queued message was delivered (its replay, or command_lifecycle started / completed / cancelled)
                when (type) {
                    "command_lifecycle" -> {
                        val state = data?.get("state")?.jsonPrimitive?.contentOrNull
                        if (state != "queued") data?.get("command_uuid")?.jsonPrimitive?.contentOrNull?.let { dequeue(attachedId, it) }
                    }
                    "user" -> data?.get("uuid")?.jsonPrimitive?.contentOrNull?.let { dequeue(attachedId, it) }
                }
                // Only matching native UUIDs confirm the exact submitted prompt.
                val receiptId = when (type) {
                    "user" -> data?.get("uuid")?.jsonPrimitive?.contentOrNull
                    "command_lifecycle" -> if (data?.get("state")?.jsonPrimitive?.contentOrNull in setOf("started", "completed"))
                        data?.get("command_uuid")?.jsonPrimitive?.contentOrNull else null
                    else -> null
                }
                receiptId?.let { uuid ->
                    contextReceipts[uuid]?.takeIf { it.first == attachedId }?.let { (id, receipt) ->
                        contextReceipts.remove(uuid)
                        receipt(id)
                    }
                }
                if (type == "command_lifecycle" && data?.get("state")?.jsonPrimitive?.contentOrNull == "cancelled")
                    data?.get("command_uuid")?.jsonPrimitive?.contentOrNull?.let { contextReceipts.remove(it) }
                if (data != null && (type == "result" ||
                        (type == "system" && data["subtype"]?.jsonPrimitive?.contentOrNull == "init"))) {
                    val fast = (data["fast_mode_state"] as? JsonPrimitive)?.contentOrNull
                    if (fast in setOf("off", "on", "cooldown")) {
                        sessionFlags.value = sessionFlags.value.copy(fast = fast,
                            fastDisabledReason = (data["fast_mode_disabled_reason"] as? JsonPrimitive)?.contentOrNull)
                        _fastModeState.value = fast ?: "off"
                    }
                    if (type == "system" && data["subtype"]?.jsonPrimitive?.contentOrNull == "init") {
                        sessionFlags.value = sessionFlags.value.copy(reportsUnanswered =
                            (data["capabilities"] as? JsonArray).orEmpty().any {
                                it == JsonPrimitive("ask_user_question_unanswered_v1")
                            })
                    }
                }
                val replayTarget = replayUntilSeq
                if (replayTarget != null) {
                    // old output being replayed while the chat opens: no side effects, show it once at the end.
                    // Every buffered line counts, control replies included (often the newest line).
                    if (seq >= replayTarget) finishReplay()
                    return
                }
                if (data == null || isReply) return
                if (awaitingProcess && type != "stream_event" && type != "rate_limit_event" && type != "command_lifecycle") {
                    awaitingProcess = false
                    clearStartupNotice()
                }
                if (retryNoticeShown && (type == "stream_event" || type == "assistant" || type == "result")) {
                    retryNoticeShown = false
                    _startupStatus.value = null
                }
                when (type) {
                    "result" -> {
                        queuedRestart?.let {
                            queuedRestart = null
                            restartOn(it)
                        }
                        endCompactingNotice()
                        requestTitleOnce()
                        scheduleTitleRefresh()
                        onTurnFinished()
                        refreshContextUsage()
                    }
                    "system" -> when (data["subtype"]?.jsonPrimitive?.contentOrNull) {
                        "api_retry" -> showRetryNotice(data)
                        "session_title_changed" -> {
                            val title = data["title"]?.jsonPrimitive?.contentOrNull?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }
                            val cur = store.currentConversation.value
                            if (!title.isNullOrBlank() && cur != null && cur.id == attachedId) {
                                store.currentConversation.value = cur.copy(title = title)
                                _conversations.updateConversationRow(cur.id) { it.copy(title = title) }
                                synchronized(localConversations) { localConversations[cur.id]?.let { localConversations[cur.id] = it.copy(title = title) } }
                            }
                        }
                        "init" -> {
                            processLive = true
                            transcript.permissionMode?.let { _permissionMode.value = it }
                            // confirm what the process really runs (not inline: the reply arrives on this worker)
                            backendScope.launch(worker) { syncApplied() }
                        }
                        "status" -> {
                            transcript.permissionMode?.let { _permissionMode.value = it }
                            if (data["status"]?.jsonPrimitive?.contentOrNull == "compacting") {
                                _isCompacting.value = true
                                _startupStatus.value = "正在压缩对话…"
                            } else endCompactingNotice()
                        }
                        "compact_boundary" -> {
                            endCompactingNotice()
                            // the chat's first message (with the app's global context) was summarized away: resend it next time
                            val compactChatId = attachedId ?: store.currentConversation.value?.id
                            ai.antigem.data.context.GlobalContext.forget(compactChatId)
                            ai.antigem.data.memory.AgentMemory.resendAfterCompaction(compactChatId)
                            if (!compactChatId.isNullOrBlank()) synchronized(workspaceAgentsDelivered) { workspaceAgentsDelivered.remove(compactChatId) }
                            contextReceipts.clear()
                        }
                    }
                }
                if (type == "stream_event") messagePublisher.schedule() else emitNow()
            }
            "bridge_state" -> {
                val st = frame.state ?: return
                processLive = st.live
                if (!st.live) sessionFlags.value = SessionFlags()
                when (frame.event) {
                    "attached" -> {
                        if (lastSeq >= 0 && lastSeq + 1 < st.buffer_start_seq) {
                            // output was dropped from the buffer while we were away: reload from the transcript
                            // (a chat not written to disk yet keeps what it shows)
                            val id = attachedId
                            if (id != null && isOnDisk(id)) {
                                backendScope.launch(worker) { loadAndAttach(id) }
                                return
                            }
                        }
                        // no process and nothing sent on this connection: a turn shown as running is over (the
                        // process exited while we were away). A just-sent message starts the process itself.
                        if (!st.live && transcript.isTurnActive && !awaitingProcess) transcript.endTurn()
                        if (replayUntilSeq != null && st.next_seq - 1 <= lastSeq) finishReplay()
                        // a running process may use other settings than this app last showed for the chat
                        if (st.live) backendScope.launch(worker) { syncApplied() }
                    }
                    "spawned" -> {
                        // only when the start-up notice is already shown (a slow start)
                        if (awaitingProcess && _startupStatus.value != null) _startupStatus.value = "Claude Code 正在启动…"
                    }
                    "exited" -> {
                        sessionFlags.value = SessionFlags()
                        awaitingProcess = false
                        clearStartupNotice()
                        if (replayUntilSeq != null) finishReplay()
                        failReplies("Claude 进程已退出")
                        dropQueued("Claude Code 在送达前就停止了。")
                        val err = frame.error.orEmpty()
                        if (transcript.isTurnActive || (frame.exit_code ?: 0) != 0) {
                            if ((frame.exit_code ?: 0) != 0) {
                                transcript.addError("Claude Code 已停止", err.ifBlank { "claude 进程以代码 ${frame.exit_code} 退出。" })
                            }
                            transcript.endTurn()
                        }
                    }
                }
                emitNow()
            }
            "bridge_error" -> {
                val err = frame.error.orEmpty()
                awaitingProcess = false
                clearStartupNotice()
                if (replayUntilSeq != null) finishReplay()
                failReplies(err)
                dropQueued(err)
                transcript.addError(
                    if (err.contains("not found", ignoreCase = true)) "Claude Code 未安装" else "Claude Code 不可用",
                    if (err.contains("not found", ignoreCase = true)) "$err\n\n请到 设置 → Claude Code → 账号与 CLI 安装。" else err
                )
                transcript.endTurn()
                emitNow()
            }
        }
    }

    // the "Provider error … retrying" notice is showing: the next model output (or the result) removes it
    private var retryNoticeShown = false

    /** "Provider rate limit (HTTP 429). Retrying in 18s · attempt 6 of 10" from a `system/api_retry` line. */
    private fun showRetryNotice(data: JsonObject) {
        val attempt = data["attempt"]?.jsonPrimitive?.intOrNull ?: return
        val max = data["max_retries"]?.jsonPrimitive?.intOrNull
        val delaySec = ((data["retry_delay_ms"]?.jsonPrimitive?.longOrNull ?: 0L) + 999) / 1000
        val status = data["error_status"]?.jsonPrimitive?.intOrNull
        val reason = when {
            status == 429 -> "rate limit (HTTP 429)"
            status == 401 || status == 403 -> "the key was rejected (HTTP $status)"
            status == 402 -> "payment or balance problem (HTTP 402)"
            status != null && status >= 500 -> "the provider is having problems (HTTP $status)"
            status != null -> "HTTP $status"
            else -> "cannot reach the provider"
        }
        retryNoticeShown = true
        _startupStatus.value = "提供商出错：$reason。${delaySec} 秒后重试 · 第 $attempt 次${if (max != null) "，共 $max 次" else ""}"
    }

    private fun clearStartupNotice() {
        startupNoticeJob?.cancel()
        startupNoticeJob = null
        _isCompacting.value = false
        _startupStatus.value = null
    }

    private fun endCompactingNotice() {
        if (!_isCompacting.value) return
        _isCompacting.value = false
        _startupStatus.value = null
    }

    private fun deliverReply(data: JsonObject) {
        val ev = runCatching { ClaudeJson.decodeFromJsonElement<ClaudeControlResponseEvent>(data) }.getOrNull() ?: return
        replies.remove(ev.response.request_id)?.complete(ev.response)
    }

    private fun failReplies(error: String) {
        replies.values.forEach { it.complete(ClaudeControlResponseInner(subtype = "error", error = error)) }
        replies.clear()
    }

    /** Sends a control request and waits for its reply (null on timeout). Starts the process if needed. */
    private suspend fun request(body: ClaudeControlRequestBody, timeoutMs: Long = 30_000): ClaudeControlResponseInner? {
        val owner = attachedId ?: return null
        if (client.ownsRustChat(owner)) {
            if (!processLive || socket == null) return null
            return client.requestControl(owner, body, timeoutMs).getOrElse {
                ClaudeControlResponseInner(subtype = "error", error = it.message)
            }
        }
        val id = "app_${UUID.randomUUID()}"
        val deferred = CompletableDeferred<ClaudeControlResponseInner>()
        replies[id] = deferred
        send(ClaudeJson.encodeToString(ClaudeControlRequest(request_id = id, request = body)))
        // the reply arrives on this same worker: wait without blocking it
        val result = withContext(Dispatchers.IO) { withTimeoutOrNull(timeoutMs) { deferred.await() } }
        replies.remove(id)
        return result
    }

    private fun send(text: String) {
        val s = socket
        if (s == null || !s.send(text)) outbox.addLast(text)
    }

    private fun sendControl(body: ClaudeControlRequestBody) {
        send(ClaudeJson.encodeToString(ClaudeControlRequest(request_id = "app_${UUID.randomUUID()}", request = body)))
    }

    private fun respond(requestId: String, result: ClaudePermissionResult): Boolean {
        // A permission response belongs to this live request, not the reconnecting prompt outbox.
        val sent = socket?.send(ClaudeJson.encodeToString(ClaudeControlResponse(
            ClaudeControlResponseBody(request_id = requestId, response = result)))) == true
        if (!sent) _controlMessages.tryEmit("Claude Code 连接尚未恢复，未发送此次回答或审批。")
        return sent
    }

    private fun detachLocked() {
        _rateLimits.value = emptyMap()
        supersededLimits = null
        _needsLogin.value = false
        contextReceipts.clear()
        socketJob?.cancel()
        socketJob = null
        socket?.close()
        socket = null
        messagePublisher.cancel()
        outbox.clear()
        failReplies("chat closed")
        attachedId = null
        lastSeq = -1
        processLive = false
        sessionFlags.value = SessionFlags()
        awaitingProcess = false
        clearStartupNotice()
        replayUntilSeq = null
        replayDeadline?.cancel()
        replayDeadline = null
    }

    private fun emitNow() {
        messagePublisher.cancel()
        if (replayUntilSeq != null) return
        val id = attachedId ?: return
        if (store.currentConversation.value?.id != id) return
        val msgs = transcript.toChatMessages()
        _messages.value = msgs
        val active = transcript.isTurnActive
        _runState.value = transcript.runSnapshot(_isCompacting.value)
        _isTurnActive.value = active
        _conversations.updateConversationRow(id) { if (it.isRunning == active) it else it.copy(isRunning = active) }
        _isStreaming.value = active && !transcript.hasPending()
        _pendingPermissions.value = transcript.pendingList().filter { it.toolName != "AskUserQuestion" }
        _cacheInfo.value = transcript.cacheInfo
        // identity check: each rate-limit event builds a new map, so only the dropped one stays hidden
        _rateLimits.value = transcript.rateLimits.takeUnless { it === supersededLimits }.orEmpty()
        if (transcript.sessionCostUsd > 0) _sessionCost.value = transcript.sessionCostUsd
        _needsLogin.value = transcript.needsLogin
        transcript.sessionModel?.let { _activeModel.value = it }
        _sessionUsage.value = transcript.buildSessionUsageSummary(id)
        publishContextState()
    }

    private fun publishContextState() {
        val now = System.currentTimeMillis()
        val usage = _contextUsage.value
        val activeModelId = _activeModel.value?.takeIf { it.isNotBlank() }
            ?: _selectedModelId.value.takeIf { it.isNotBlank() }
        val compacting = _isCompacting.value
        val compactions = transcript.compactionCount
        if (usage != null && (usage.totalTokens > 0 || usage.maxTokens > 0 || usage.categories.isNotEmpty())) {
            val groups = usage.categories
                .filter { it.tokens > 0 && it.kind != "free" && !it.name.startsWith("Free space", ignoreCase = true) }
                .map {
                    ContextTokenGroup(
                        name = it.name,
                        tokens = it.tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        category = it.kind ?: it.name
                    )
                }
            _contextState.value = ContextWindowState(
                currentTokens = if (usage.totalTokens > 0) {
                    MetricValue.exact(usage.totalTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
                } else MetricValue.unknown(),
                maxContextTokens = if (usage.maxTokens > 0) {
                    MetricValue.exact(usage.maxTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
                } else MetricValue.unknown(),
                isCompacting = compacting,
                compactionCount = compactions,
                tokenGroups = groups,
                modelId = activeModelId,
                updatedAtMs = now
            )
            return
        }
        val recache = _cacheInfo.value?.recacheTokens?.takeIf { it > 0 }
        val configuredMax = contextLengthOf(_selectedModelId.value).takeIf { it > 0 }
            ?: _availableModels.value.find { it.id == _selectedModelId.value }?.nativeMaxTokens?.toLong()?.takeIf { it > 0 }
        if (recache == null && configuredMax == null && !compacting && compactions == 0) {
            _contextState.value = ContextWindowState.EMPTY
            return
        }
        _contextState.value = ContextWindowState(
            currentTokens = if (recache != null) {
                MetricValue.lastKnown(recache.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
            } else MetricValue.unknown(),
            maxContextTokens = if (configuredMax != null) {
                MetricValue.exact(configuredMax.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), now)
            } else MetricValue.unknown(),
            isCompacting = compacting,
            compactionCount = compactions,
            modelId = activeModelId,
            updatedAtMs = now
        )
    }

    private fun upsertLocal(conv: Conversation) {
        val inBridge = _conversations.value.any { it.id == conv.id }
        if (!inBridge) synchronized(localConversations) { localConversations[conv.id] = conv }
        _conversations.value = mergeAgentConversations(listOf(conv), _conversations.value)
    }


    /**
     * The prompt's content blocks. Images (already shrunk by the app) go inline, so Claude sees them directly. Other
     * files never come here as data: the message's text lists them by path (see AttachedFiles) and Claude opens them
     * in place with its tools.
     */
    private fun buildBlocks(text: String, atts: List<ChatAttachment>): List<ClaudeContentBlock> {
        val blocks = mutableListOf<ClaudeContentBlock>()
        val notes = mutableListOf<String>()
        for (a in atts) {
            val b64 = a.base64
            if (a.reference && b64.isNullOrBlank()) continue
            val mime = a.mimeType?.lowercase().orEmpty()
            if (b64.isNullOrBlank()) {
                notes.add("[Attachment ${a.name} could not be read]")
                continue
            }
            if (mime in IMAGE_TYPES && b64.length * 3L / 4 <= INLINE_IMAGE_BYTES) {
                blocks.add(ClaudeContentBlock(type = "image", source = ClaudeBlockSource("base64", mime, b64)))
                continue
            }
            val inlineText = ai.antigem.data.files.AttachedFiles.decodeInlineText(a)
            if (inlineText != null) {
                blocks.add(ClaudeContentBlock(type = "text", text = "Attached file: ${a.name}\n$inlineText"))
                continue
            }
            notes.add("[Attachment ${a.name} could not be sent]")
        }
        val fullText = (notes + listOf(text))
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        if (fullText.isNotBlank() || blocks.isEmpty()) blocks.add(ClaudeContentBlock(type = "text", text = fullText.ifBlank { " " }))
        return blocks
    }

    companion object {
        private const val TAG = "ClaudeChatBackend"

        /** The provider id of a custom model ("@openrouter/x" → "openrouter"), "" for Claude's own models. */
        fun providerOf(modelId: String): String = if (modelId.startsWith("@")) modelId.drop(1).substringBefore('/') else ""

        /** The model's own id (without "@provider/"). */
        fun rawModel(modelId: String): String = if (modelId.startsWith("@")) modelId.substringAfter('/') else modelId

        private val IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
        /** The API takes inline images up to about 5 MB of base64; the app's shrunk images stay well below. */
        private const val INLINE_IMAGE_BYTES = 3_500_000L

        /** The start-up notice appears only when Claude Code takes longer than this to answer a sent message. */
        private const val STARTUP_NOTICE_DELAY_MS = 4_000L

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
        private val HIDDEN_COMMANDS = setOf(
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

/** "128K context · 8K output", or null when the context window is unknown (own value, else the provider's default). */
fun ClaudeProviderModel.contextLabel(provider: ClaudeProvider? = null): String? {
    val limits = provider?.limitsOf(this)
    val ctx = limits?.context ?: context_length
    val out = limits?.maxOutput ?: max_output_tokens
    if (ctx <= 0) return null
    return "${tokenLabel(ctx)} context" + if (out > 0) " · ${tokenLabel(out)} output" else ""
}

/** "thinking 16K", "no thinking", or null when the model inherits a provider that sends no budget. */
fun ClaudeProviderModel.thinkingLabel(provider: ClaudeProvider): String? {
    val budget = provider.limitsOf(this).thinkingBudget
    return when {
        budget > 0 -> "thinking ${tokenLabel(budget.toLong())}"
        thinking_mode == "off" -> "no thinking"
        else -> null
    }
}

/** 128000 → "128K", 1000000 → "1M". */
fun tokenLabel(n: Long): String = when {
    n >= 1_000_000 -> (n / 1_000_000.0).let { if (it % 1.0 == 0.0) "${it.toLong()}M" else String.format(java.util.Locale.US, "%.1fM", it) }
    n >= 1000 -> "${(n + 500) / 1000}K"
    else -> n.toString()
}


/** Native AskUserQuestion input: single picks retain notes; multi-select answers use CLI quoting. */
internal fun claudeQuestionInput(
    input: JsonObject,
    responses: List<AskQuestionResponseItemDto>?,
    reportsUnanswered: Boolean
): JsonObject? {
    val questions = ClaudeTranscript.questionnaireFrom(input).questions
    if (responses != null && (questions.size != responses.size ||
            questions.zip(responses).any { (q, r) -> q.prompt != r.question })) return null
    val answers = linkedMapOf<String, JsonElement>()
    val annotations = linkedMapOf<String, JsonElement>()
    for ((index, q) in questions.withIndex()) {
        val response = responses?.get(index)
        val selected = if (response == null || response.skipped == true) emptyList() else
            response.selectedOptionIds.orEmpty().map { id -> q.options.find { it.id == id }?.label ?: return null }
        val note = response?.takeUnless { it.skipped == true }?.writeInResponse?.trim().orEmpty()
        if (!q.isMultiSelect && selected.size > 1) return null
        val answer = if (q.isMultiSelect) {
            (selected + listOfNotNull(note.takeIf { it.isNotEmpty() })).joinToString(", ") {
                if (it.contains(", ") || it.contains('"')) JsonPrimitive(it).toString() else it
            }
        } else selected.firstOrNull() ?: note
        if (answer.isNotEmpty()) {
            answers[q.prompt] = JsonPrimitive(answer)
            if (!q.isMultiSelect && selected.isNotEmpty() && note.isNotEmpty())
                annotations[q.prompt] = buildJsonObject { put("notes", note) }
        } else if (reportsUnanswered) {
            annotations[q.prompt] = buildJsonObject { put("unanswered", if (responses == null) "dismissed" else "skipped") }
        }
    }
    return JsonObject((input - "annotations") + ("answers" to JsonObject(answers)) +
        if (annotations.isEmpty()) emptyMap() else mapOf("annotations" to JsonObject(annotations)))
}


/** Native modelSettings takes precedence over the legacy top-level effortLevel. */
private fun canonicalClaudeModelSettingsKey(value: String): String =
    value.trim().lowercase().replace(Regex("-(\\d+m)$"), "[$1]")

private fun claudeEffortSettingsKeys(info: ClaudeModelInfo?, modelId: String): List<String> =
    listOfNotNull(info?.resolvedModel, info?.value, modelId).filter { it.isNotBlank() }.distinct()

internal fun claudeConfiguredEffort(settings: JsonObject, info: ClaudeModelInfo?, modelId: String): String? {
    val models = settings["modelSettings"] as? JsonObject
    for (key in claudeEffortSettingsKeys(info, modelId)) {
        val exact = (models?.get(key) as? JsonObject)?.get("effortLevel") as? JsonPrimitive
        if (exact?.isString == true) return exact.content
        val canonical = canonicalClaudeModelSettingsKey(key)
        val entry = models?.entries?.firstOrNull { canonicalClaudeModelSettingsKey(it.key) == canonical }?.value as? JsonObject
        val value = entry?.get("effortLevel") as? JsonPrimitive
        if (value?.isString == true) return value.content
    }
    return (settings["effortLevel"] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

internal fun claudeWriteConfiguredEffort(settings: JsonObject, info: ClaudeModelInfo?, modelId: String, value: JsonElement?): JsonObject {
    val models = (settings["modelSettings"] as? JsonObject).orEmpty()
    val candidates = claudeEffortSettingsKeys(info, modelId)
    // Keep the native key spelling already in use. Prefer a resolved ID for a new entry.
    val existing = candidates.firstNotNullOfOrNull { id ->
        models.keys.firstOrNull { it == id }
            ?: models.keys.firstOrNull { canonicalClaudeModelSettingsKey(it) == canonicalClaudeModelSettingsKey(id) }
    }
    val key = existing ?: info?.resolvedModel?.takeIf { it.isNotBlank() && it != "default" }
    if (key == null) return JsonObject(if (value == null) settings - "effortLevel" else settings + ("effortLevel" to value))
    val entry = (models[key] as? JsonObject).orEmpty()
    val updated = if (value == null) entry - "effortLevel" else entry + ("effortLevel" to value)
    val next = if (updated.isEmpty()) models - key else models + (key to JsonObject(updated))
    return JsonObject(if (next.isEmpty()) settings - "modelSettings" else settings + ("modelSettings" to JsonObject(next)))
}
