package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.preferences.AuthPreferences
import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.withDraftWorkspace
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.NativeConversationCatalog
import ai.antigem.data.agent.AgentCliJobObserver
import ai.antigem.data.agent.HistoryReadTracker
import ai.antigem.data.agent.claude.BridgeStartup
import ai.antigem.data.agent.acp.AcpElicitationForm
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.dbl
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.SupplementDelivery
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Whether Codex can be used, as the chat screen and the settings show it. */
enum class CodexState(val label: String) {
    CHECKING("检查中…"),
    READY("就绪"),
    SIGNED_OUT("未登录"),
    NOT_INSTALLED("未安装"),
    DISABLED("服务器上已停用"),
    OUTDATED("需要更新服务器"),
    INACTIVE("未运行"),
    OFFLINE("服务器离线"),
    ERROR("出错");

    /** Sending a message cannot work in this state. */
    val isBlocking get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE || this == SIGNED_OUT
}

/** The signed-in account (`account/read`). */
data class CodexAccount(val type: String, val email: String?, val plan: String?)

/** One usage-limit window (`account/rateLimits/read`): share used, its length and when it resets (epoch seconds). */
data class CodexLimitWindow(val usedPercent: Double, val windowMinutes: Long?, val resetsAt: Long?)

data class CodexRateLimits(val primary: CodexLimitWindow?, val secondary: CodexLimitWindow?, val plan: String?)

/** A sign-in in progress: open [url] (and type [code], for a device code sign-in). */
data class CodexLogin(val loginId: String, val url: String, val code: String?,
    internal val binding: RustCodexRuntime.Binding? = null)

/** A request Codex is waiting on: an approval or a question (answered through the bridge by [key]). */
data class CodexPending(
    val key: String,
    val method: String,
    val params: JsonObject,
    val threadId: String?,
    val turnId: String?,
    val itemId: String?,
    internal val binding: RustCodexRuntime.Binding? = null
) {
    val isQuestion get() = method == "item/tool/requestUserInput"
    val isElicitation get() = method == "mcpServer/elicitation/request"
    // Null is an older server; an empty array is an explicit native catalogue.
    val commandDecisions: JsonArray? get() = if (method == "item/commandExecution/requestApproval")
        params["availableDecisions"] as? JsonArray else null
}

/**
 * Codex chat backend. The bridge runs one `codex app-server` for every Codex chat (thread); this class lists threads
 * and reads their turns through it, follows its event stream (one WebSocket for all chats, replayed after a
 * reconnect), and starts turns, stops them, and answers approvals and questions. [CodexTranscript] turns the open
 * chat into the shared chat UI's messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CodexChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: CodexPreferences,
    val client: CodexBridgeClient = CodexBridgeClient(context = application),
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.CODEX

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()
    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()
    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    override val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()
    private val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    override val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()
    private val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    /** A turn of the chat on screen is running (also while it waits for an approval). */
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = isStreaming

    private val _state = MutableStateFlow(CodexState.CHECKING)
    val state: StateFlow<CodexState> = _state.asStateFlow()
    private val _status = MutableStateFlow<CodexStatus?>(null)
    /** The bridge's last status answer (version, binary, error). */
    val status: StateFlow<CodexStatus?> = _status.asStateFlow()
    private val _account = MutableStateFlow<CodexAccount?>(null)
    val account: StateFlow<CodexAccount?> = _account.asStateFlow()
    private val _rateLimits = MutableStateFlow<CodexRateLimits?>(null)
    val rateLimits: StateFlow<CodexRateLimits?> = _rateLimits.asStateFlow()
    private val _focusedNativeAccount = MutableStateFlow<Pair<String, NativeThreadAccount>?>(null)
    val focusedNativeAccount = _focusedNativeAccount.asStateFlow()
    val chatRateLimits: StateFlow<CodexRateLimits?> = combine(store.currentConversation, _rateLimits, focusedNativeAccount) { conv, defaults, focused ->
        val owner = conv?.takeIf { it.agent == AgentKind.CODEX }?.id?.let(::nativeRuntimeId)
        if (owner == null || owner == defaultAccountScope()) defaults
        else focused?.takeIf { it.first == conv?.id }?.second?.limits
    }.stateIn(backendScope, SharingStarted.Eagerly, null)
    private val _login = MutableStateFlow<CodexLogin?>(null)
    /** The sign-in in progress, if any. */
    val login: StateFlow<CodexLogin?> = _login.asStateFlow()
    private val _startingLogin = MutableStateFlow(false)
    /** True while an account/login/start request is in flight for the current account scope. */
    val startingLoginState: StateFlow<Boolean> = _startingLogin.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    data class NativeServiceTier(val id: String, val name: String, val description: String)
    data class NativeServiceTierChoice(val conversationId: String, val modelId: String, val tierId: String)
    private val _nativeServiceTiers = MutableStateFlow<Map<String, List<NativeServiceTier>>>(emptyMap())
    val nativeServiceTiers: StateFlow<Map<String, List<NativeServiceTier>>> = _nativeServiceTiers.asStateFlow()
    private val _nativeServiceTierChoice = MutableStateFlow<NativeServiceTierChoice?>(null)
    val nativeServiceTierChoice: StateFlow<NativeServiceTierChoice?> = _nativeServiceTierChoice.asStateFlow()

    /** Shared service-tier choices for the full model picker and next-turn controls. */
    fun serviceTierOptions(tiers: List<NativeServiceTier>?): List<NativeServiceTier> =
        if (tiers.isNullOrEmpty()) emptyList() else listOf(
            NativeServiceTier("default", application.getString(R.string.agent_control_standard), "")
        ) + tiers

    private val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()
    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    private val _selectedModelId = MutableStateFlow(prefs.model.value)
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
    private val _efforts = MutableStateFlow<List<String>>(emptyList())
    /** Reasoning efforts the selected model supports. */
    val efforts: StateFlow<List<String>> = _efforts.asStateFlow()
    private val _effort = MutableStateFlow(prefs.effort.value.takeUnless(::isCodexPersistentEffort).orEmpty())
    private val effortSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    private val modelSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    private val planSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    // Revisions already dispatched to CLI. Newer choices are next-turn input,
    // not server settings, and must survive unrelated native notifications.
    private fun controlRevisions() = Triple(modelSelectionRevision.get(), effortSelectionRevision.get(), planSelectionRevision.get())
    @Volatile private var submittedControls = Triple(0L, 0L, 0L)
    private var nativeControlsRevision = 0L
    /** Reasoning effort of the chat on screen. */
    val effort: StateFlow<String> = _effort.asStateFlow()

    data class PersistentModeSelection(val modelId: String, val enabled: Boolean)

    private data class PersistentRestore(val conversationId: String, val modelId: String, val effort: String)
    @Volatile private var persistentRestore: PersistentRestore? = null

    val persistentMode: Flow<PersistentModeSelection?> = combine(efforts, effort, selectedModelId) { _, current, modelId ->
        CodexPersistentModeOptions(modelEfforts[modelId].orEmpty()).persistentEffort?.let {
            PersistentModeSelection(modelId, isCodexPersistentEffort(current))
        }
    }.distinctUntilChanged()
    private val permissionSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var validatingPermission: Pair<String, Long>? = null
    private val requestedPermission = MutableStateFlow("inherit")
    val permissionMode: StateFlow<String> = requestedPermission.asStateFlow()
    private val _effectivePermission = MutableStateFlow<CodexEffectivePermission?>(null)
    val effectivePermission: StateFlow<CodexEffectivePermission?> = _effectivePermission.asStateFlow()

    private var effectivePermissionJob: Job? = null

    // The native policy is already in force. Its display projection does not
    // belong on the send or event-consumption path.
    private fun recordEffectivePermission(threadId: String, raw: JsonObject?, fromSettings: Boolean,
        binding: RustCodexRuntime.Binding?) {
        if (threadId != wantedId || threadId != store.currentConversation.value?.id || raw == null) return
        val sandboxKey = if (fromSettings) "sandboxPolicy" else "sandbox"
        if (!raw.containsKey("activePermissionProfile") && !raw.containsKey("approvalPolicy") &&
            !raw.containsKey(sandboxKey)) return
        val origin = defaultAccountScope()
        effectivePermissionJob?.cancel()
        effectivePermissionJob = backendScope.launch(worker) {
            val result = RustPermissionManager.codexEffectivePermission(application, threadId, raw.toString(), fromSettings)
                ?: return@launch
            ensureActive()
            if (threadId == wantedId && threadId == store.currentConversation.value?.id &&
                (if (binding == null) origin == defaultAccountScope() else RustCodexRuntime.isActiveBinding(application, binding))) {
                _effectivePermission.value = CodexEffectivePermission(result.threadId, result.profileId, result.approvalPolicy, result.sandboxType)
            }
        }
    }
    private data class PermissionScope(val conversationId: String, val cwd: String?, val host: String, val generation: Long?)
    private data class ScopedNativePermission(val mode: String, val scope: PermissionScope)
    private val sessionPermissionChoices = java.util.concurrent.ConcurrentHashMap<String, ScopedNativePermission>()

    private fun restorePermissionChoice(conv: Conversation) {
        val choice = sessionPermissionChoices[conv.id]
        requestedPermission.value = choice?.takeIf { runCatching { it.scope == permissionScope(conv) }.getOrDefault(false) }?.mode ?: "inherit"
    }

    private fun permissionScope(conv: Conversation): PermissionScope = PermissionScope(
        conv.id, executionDirectory(conv),
        RustCodexRuntime.runtimeForPaths(application, client.runtimeIdForThread(conv.id))?.identity?.id
            ?: AuthPreferences.currentBridgeHttpUrl,
        RustCodexRuntime.activeGeneration(application, client.runtimeIdForThread(conv.id))
    )

    /** A named profile can mean different permissions on another project or host. */
    fun nativePermissionNeedsReview(): Boolean {
        val mode = requestedPermission.value
        if (CodexPreferences.nativeProfileId(mode) == null) return false
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return true
        return !runCatching { sessionPermissionChoices[conv.id] == ScopedNativePermission(mode, permissionScope(conv)) }.getOrDefault(false)
    }

    private fun permissionScopeError(conv: Conversation, mode: String): String? {
        if (mode == "inherit") return null
        val matches = runCatching { sessionPermissionChoices[conv.id] == ScopedNativePermission(mode, permissionScope(conv)) }.getOrDefault(false)
        return if (matches) null else "原生权限配置需要在当前会话和工作区重新选择。请打开 Codex 权限设置。"
    }

    private val _pendingApprovals = MutableStateFlow<List<CodexPending>>(emptyList())
    /** Approvals the chat on screen waits on (questions are shown in the chat instead). */
    val pendingApprovals: StateFlow<List<CodexPending>> = _pendingApprovals.asStateFlow()
    private val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    /** Messages queued in Codex for the chat on screen (they run after the current turn). */
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    private val nativeModePresets = MutableStateFlow<List<JsonObject>>(emptyList())
    private val _planMode = MutableStateFlow<Boolean?>(null)
    /** Null follows the native thread's collaboration mode without overriding it. */
    val planMode: StateFlow<Boolean?> = _planMode.asStateFlow()

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> {
        val focused = currentConversation.map { it?.let { conv -> conv.id to conv.workingDirectory } }.distinctUntilChanged()
        val hostGeneration = LocalServerManager.rustHostStatus.map { LocalServerManager.rustHostConnection().generation }.distinctUntilChanged()
        val modes = combine(planMode, nativeModePresets) { plan, presets ->
            val choices = presets.mapNotNull { preset ->
                val id = when (preset.str("mode")) { "default" -> "build"; "plan" -> "plan"; else -> return@mapNotNull null }
                AgentControlChoice(id, application.getString(if (id == "plan") R.string.quick_permission_plan else R.string.codex_control_execute))
            }.distinctBy { it.id }.sortedBy { it.id != "build" }
            val selectedModeId = when (plan) {
                true -> "plan"
                false, null -> if (choices.any { it.id == "build" }) "build" else choices.firstOrNull()?.id
            }
            AgentControl("mode", "模式", selectedModeId,
                choices,
                category = "mode")
        }
        val reasoning = combine(efforts, effort, selectedModelId) { choices, selected, activeModel ->
            if (activeModel != modelId || isCodexPersistentEffort(selected)) return@combine null
            val advertised = CodexPersistentModeOptions(choices)
            val descriptions = modelEffortDescriptions[modelId].orEmpty()
            val resolvedEffort = advertised.regularEffort(selected, prefs.effort.value, modelDefaultEffort[modelId])
            AgentControl("reasoning", "推理", resolvedEffort, advertised.regularEfforts.map { e ->
                AgentControlChoice(e, when {
                    e.equals("medium", true) -> "Med"
                    e.equals("xhigh", true) -> "XHigh"
                    else -> e.replaceFirstChar { it.uppercase() }
                }, description = descriptions[e].orEmpty())
            }, category = "thought_level")
        }
        val speed = combine(focused, nativeServiceTiers, nativeServiceTierChoice) { target, tiers, selected ->
            if (target == null) null else AgentControl("speed", application.getString(R.string.codex_control_next_turn_speed),
                selected?.takeIf { it.conversationId == target.first && it.modelId == modelId }?.tierId,
                serviceTierOptions(tiers[modelId]).map { option ->
                    AgentControlChoice(option.id, option.name, option.description)
                }, category = "speed")
        }
        // Read the native policy once per focused service/workspace, not on each local choice.
        val permissions = combine(focused, hostGeneration, state) { target, generation, status ->
            Triple(target, generation, status)
        }.distinctUntilChanged().flatMapLatest { (target, generation, _) ->
            flow {
                emit(null as AgentControl?)
                if (generation == null) return@flow
                val policy = nativePolicy().getOrNull() ?: return@flow
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (currentConversation.value?.let { it.id to it.workingDirectory } != target) return@flow
                emitAll(combine(permissionMode, effectivePermission) { mode, _ ->
                    mode to nativePermissionNeedsReview()
                }.distinctUntilChanged().mapLatest { (mode, needsReview) ->
                    val catalog = resolvePermissionCatalog(policy, mode, needsReview)
                    val shortcuts = catalog?.shortcuts.orEmpty()
                    if (shortcuts.isEmpty()) null else {
                        val optionId = if (catalog?.source == "codex-native") "permission-profile" else "permission"
                        val selectedShortcut = shortcuts.firstOrNull { it.selected }
                        val activeNonShortcut = if (mode != "inherit" && !needsReview && selectedShortcut == null) {
                            catalog?.options?.firstOrNull { it.selected && shortcuts.none { s -> s.id == it.id } }
                        } else null
                        val displayedChoices = buildList {
                            add(AgentControlChoice("inherit", "默认"))
                            shortcuts.forEach { option ->
                                add(AgentControlChoice(option.id, option.id, permissionKind = option.kind))
                            }
                            if (activeNonShortcut != null) {
                                add(AgentControlChoice(activeNonShortcut.id, activeNonShortcut.id, permissionKind = activeNonShortcut.kind))
                            }
                        }
                        val selectedPermissionId = when {
                            mode == "inherit" || needsReview -> "inherit"
                            selectedShortcut != null -> selectedShortcut.id
                            activeNonShortcut != null -> activeNonShortcut.id
                            else -> "inherit"
                        }
                        AgentControl(
                            optionId,
                            "下一轮权限",
                            selectedPermissionId,
                            displayedChoices,
                            category = "permission",
                            confirmedWrite = optionId == "permission-profile"
                        )
                    }
                })
            }
        }
        return combine(modes, reasoning, speed, permissions) { mode, reasoningOption, speedOption, permission ->
            listOfNotNull(mode, reasoningOption, speedOption, permission).filter { it.choices.isNotEmpty() }
        }
    }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val conv = currentConversation.value
        if (conv?.id != conversationId || (conv != null && (conv.agent != kind || conv.acpProvider != null || conv.paseo)) ||
            selectedModelId.value != modelId) return
        when (optionId) {
            "mode" -> when (choiceId) {
                "inherit" -> setPlanMode(null)
                "build", "plan" -> {
                    val nativeId = if (choiceId == "build") "default" else "plan"
                    val preset = nativeModePresets.value.firstOrNull { it.str("mode") == nativeId } ?: return
                    val model = preset.str("model")?.takeIf { it.isNotBlank() && it != "null" }
                    if (model != null && model != selectedModelId.value) {
                        if (availableModels.value.none { it.id == model }) return
                        selectModel(model)
                    }
                    // Apply the server preset without changing the user's global effort preference.
                    if (preset.containsKey("reasoning_effort")) {
                        val value = preset["reasoning_effort"]
                        // Explicit null means clear; an omitted field means keep the selection.
                        if (value is JsonPrimitive && value != JsonNull && value.content in modelEfforts[selectedModelId.value].orEmpty()) {
                            effortSelectionRevision.incrementAndGet()
                            _effort.value = value.content
                        }
                    }
                    setPlanMode(nativeId == "plan")
                }
            }
            "reasoning" -> if (choiceId in efforts.value && !isCodexPersistentEffort(choiceId) &&
                !isCodexPersistentEffort(_effort.value)) selectEffort(choiceId)
            "speed" -> if (serviceTierOptions(nativeServiceTiers.value[modelId]).any { it.id == choiceId })
                selectNativeServiceTier(choiceId.ifBlank { null })
            "permission" -> setPermissionMode(choiceId, conversationId)
            "permission-profile" -> if (choiceId == "inherit") setPermissionMode(choiceId, conversationId)
                else if (conversationId != null) backendScope.launch {
                    setNativePermissionProfile(choiceId, conversationId).onFailure {
                        _toasts.tryEmit(it.message ?: "权限切换失败")
                    }
                }
        }
    }
    override fun confirmedChatOptionsScope(): Any? =
        currentConversation.value?.takeIf { it.agent == kind && it.acpProvider == null && !it.paseo }
            ?.let { runCatching { permissionScope(it) }.getOrNull() }

    override fun selectConfirmedChatOption(
        conversationId: String?, modelId: String, optionId: String, choiceId: String,
        onComplete: (Boolean) -> Unit,
    ) {
        val conv = currentConversation.value
        if (optionId != "permission-profile" || conv == null || conv.id != conversationId ||
            conv.agent != kind || conv.acpProvider != null || conv.paseo ||
            selectedModelId.value != modelId) {
            onComplete(false)
            return
        }
        if (choiceId == "inherit") {
            setPermissionMode(choiceId, conversationId)
            onComplete(requestedPermission.value == choiceId)
            return
        }
        backendScope.launch {
            var accepted = false
            try {
                val result = setNativePermissionProfile(choiceId, conversationId)
                accepted = result.isSuccess
                result.onFailure { _toasts.tryEmit(it.message ?: "权限切换失败") }
            } finally {
                onComplete(accepted)
            }
        }
    }

    private val _lastPlan = MutableStateFlow<String?>(null)
    /** The plan of the chat's newest finished turn (plan mode), offered for implementing. */
    val lastPlan: StateFlow<String?> = _lastPlan.asStateFlow()

    private val _slashCommands = MutableStateFlow(BUILTIN_COMMANDS)
    /** Codex's commands and the skills it has, for the "/" menu of a Codex chat. */
    val slashCommands: StateFlow<List<ai.antigem.data.remote.SlashCommandItem>> = _slashCommands.asStateFlow()
    // skill name → SKILL.md path (a "/name" message is sent as that skill)
    @Volatile private var skillPaths: Map<String, String> = emptyMap()

    private val _notice = MutableStateFlow<String?>(null)
    /** Retry / reroute notice of the chat on screen. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _cliJob = MutableStateFlow<CodexCliJob?>(null)
    /** The last install / update of Codex started from the app. */
    val cliJob: StateFlow<CodexCliJob?> = _cliJob.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts

    /** Called after each finished turn of the chat on screen. */
    var onTurnFinished: () -> Unit = {}

    // ---- below: only touched on [worker]
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private var transcript = CodexTranscript(attachmentContext = application)
    /**
     * Live copies of chats that are not on screen but in the middle of a reply (left while it ran, or a reply that
     * started after leaving): Codex saves the answer only when it is finished, so coming back merges this in.
     */
    private val shadows = HashMap<String, CodexTranscript>()
    /** Chats this backend sent a message to (their replies get a live copy when they run while not on screen). */
    private val sentTo = HashSet<String>()
    /** The chat's history is loading: nothing half loaded goes on screen meanwhile. */
    private var loadingHistory = false
    private var attachedId: String? = null
    /**
     * The chat the screen asked for last, set at once on the caller's thread. The worker catches up later: a slower load
     * of a chat opened before must not show its result (or end the loading state) for the chat opened after it.
     */
    @Volatile private var wantedId: String? = null
    /** Threads that exist in Codex (a new chat exists only in the app until its first message). */
    private val created = java.util.Collections.synchronizedSet(HashSet<String>())
    private val running = HashSet<String>()
    private val directoryPreferences = application.getSharedPreferences("codex_working_directories", android.content.Context.MODE_PRIVATE)
    private val conversationCatalog = NativeConversationCatalog(_conversations, store, running, projectLocalRunning = true)
    private val pendingAll = LinkedHashMap<String, CodexPending>()
    private val _answeringRequests = MutableStateFlow<Set<String>>(emptySet())
    val answeringRequests = _answeringRequests.asStateFlow()
    private class EventStream(val binding: RustCodexRuntime.Binding?) {
        var lastSeq = -1L
        var generation: Long? = null
        var snapshotNextSeq = 0L
    }
    private val eventStreams = mutableMapOf<RustCodexRuntime.Binding?, EventStream>()
    private var turnStartedAt = 0L
    private var loopJob: Job? = null
    private var eventsJob: Job? = null
    private val messagePublisher = AgentCoalescingTask(backendScope, worker, 80, ::emitNow)
    private val historyPublisher = AgentCoalescingTask(backendScope, kotlin.coroutines.EmptyCoroutineContext, 700) { refreshThreads() }
    // reasoning efforts per model id, and each model's default
    @Volatile private var modelEfforts: Map<String, List<String>> = emptyMap()
    @Volatile private var modelEffortDescriptions: Map<String, Map<String, String>> = emptyMap()
    @Volatile private var modelDefaultEffort: Map<String, String> = emptyMap()

    // ------------------------------------------------------------------ lifecycle

    /** Codex is enabled: check the server, load account, models and chats, follow the event stream. */
    private fun isFocusedNativeChat(conversation: Conversation? = store.currentConversation.value): Boolean =
        conversation?.agent == AgentKind.CODEX && conversation.acpProvider == null &&
            !conversation.paseo && !conversation.isCloud

    private fun isFocusedDefaultChat(conversation: Conversation? = store.currentConversation.value): Boolean {
        if (conversation == null || !isFocusedNativeChat(conversation)) return false
        val owner = nativeRuntimeId(conversation.id)
        return owner == null || owner == ai.antigem.data.local.RuntimeEnvironments.current(application).id
    }

    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = backendScope.launch {
            // Local status/account reads can launch app-server. Only the focused
            // chat requests that initial connection; the UI loads its own catalogue.
            launch {
                store.currentConversation.map { isFocusedDefaultChat(it) }.distinctUntilChanged().collect { focused ->
                    if (focused && client.usesRustRuntime()) {
                        refreshStatus()
                    }
                }
            }
            if (!client.usesRustRuntime()) {
                refreshStatus()
                if (_state.value == CodexState.READY || _state.value == CodexState.SIGNED_OUT) refreshModels()
                if (_state.value == CodexState.READY) refreshSkills()
            } else if (!isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null) {
                _state.value = CodexState.INACTIVE
            }
            while (isActive) {
                refreshThreadsPeriodically()
                delay(if (_state.value == CodexState.READY) 60_000 else 15_000)
                if (_state.value != CodexState.READY &&
                    (!client.usesRustRuntime() || isFocusedDefaultChat() ||
                        RustCodexRuntime.existingBinding(application) != null)) refreshStatus()
            }
        }
        eventsJob = backendScope.launch(worker) {
            kotlinx.coroutines.coroutineScope {
                val jobs = mutableMapOf<RustCodexRuntime.Binding?, Job>()
                val auth = AuthPreferences.getInstance(application)
                var remoteScope: String? = null
                combine(RustCodexRuntime.bindingRevision,
                    ai.antigem.data.local.LocalServerManager.rustHostStatus,
                    auth.observeRemoteMode(), auth.agyBridgeHttpUrl,
                    ai.antigem.data.local.RuntimeEnvironments.observeCurrent(application)) { _, _, _, _, _ -> Unit }.collect {
                    val selectedRemote = defaultAccountScope().takeIf { AuthPreferences.isRemoteEndpoint() }
                    if (remoteScope != selectedRemote) {
                        jobs.remove(null)?.cancel()
                        eventStreams.remove(null)
                        loginAttempts.remove(null)
                        earlyLoginCompletions.keys.removeAll { it.first == null }
                        remoteScope = selectedRemote
                    }
                    val bindings = if (client.usesRustRuntime()) RustCodexRuntime.activeBindings(application)
                        else listOf(null)
                    for (binding in jobs.keys.toList() - bindings.toSet()) {
                        jobs.remove(binding)?.cancel()
                        eventStreams.remove(binding)
                        loginAttempts.remove(binding)
                        pendingAll.values.removeAll { it.binding === binding }
                        emitNow()
                    }
                    for (binding in bindings) {
                        if (jobs[binding]?.isActive == true) continue
                        val stream = EventStream(binding)
                        eventStreams[binding] = stream
                        jobs[binding] = launch { followEvents(stream) }
                    }
                    publishLogin()
                }
            }
        }
    }

    private suspend fun followEvents(stream: EventStream) {
        var backoff = 1_000L
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            var off = false
            client.eventsOnBinding(if (stream.lastSeq >= 0) stream.lastSeq + 1 else -1, stream.binding).collect { event ->
                when (event) {
                    is CodexSocketEvent.Opened -> backoff = 1_000L
                    is CodexSocketEvent.Frame -> handleFrame(event.frame, stream)
                    is CodexSocketEvent.Closed -> if (controlsDefault(stream.binding)) {
                        if (event.disabled) { _state.value = CodexState.DISABLED; off = true }
                        if (event.outdated) { _state.value = CodexState.OUTDATED; off = true }
                        if (!off && _state.value == CodexState.READY) {
                            if (client.usesRustRuntime() && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null) {
                                _state.value = CodexState.INACTIVE
                                _status.value = _status.value?.copy(error = null)
                            } else {
                                backendScope.launch(worker) { if (_state.value == CodexState.READY) refreshStatus() }
                            }
                        }
                    }
                }
            }
            delay(if (off) 60_000 else backoff)
            backoff = (backoff * 2).coerceAtMost(15_000L)
        }
    }

    private fun controlsDefault(binding: RustCodexRuntime.Binding?): Boolean =
        if (binding == null) AuthPreferences.isRemoteEndpoint()
        else !AuthPreferences.isRemoteEndpoint() && RustCodexRuntime.existingBinding(application) === binding

    /** Codex was turned off: stop everything and forget its chats. */
    fun stop() {
        loopJob?.cancel(); loopJob = null
        eventsJob?.cancel(); eventsJob = null
        historyPublisher.cancel()
        limitsJob?.cancel(); limitsJob = null
        messagePublisher.cancel()
        historyRefreshQueue.cancel()
        historyReads.clear()
        detach()
        _conversations.value = emptyList()
        _login.value = null
        _account.value = null
        _rateLimits.value = null
        _status.value = null
        _state.value = CodexState.DISABLED
        backendScope.launch(worker) {
            loginAttempts.clear()
            startingLogin.clear()
            earlyLoginCompletions.clear()
            if (!RustCodexRuntime.isAgentEnabled(application)) {
                conversationCatalog.localRows.clear()
                conversationCatalog.nativeRows = emptyList()
                pendingAll.clear()
                running.clear()
                shadows.clear()
                sentTo.clear()
                created.clear()
                eventStreams.clear()
                runCatching { RustCodexRuntime.stopIfDisabled(application) }
            }
        }
    }

    /** Leaves the chat on screen (another agent's chat opens). */
    override fun detach() {
        _effectivePermission.value = null
        nativeChildParents.clear()
        requestedPermission.value = "inherit"
        _nativeServiceTierChoice.value = null
        _nativeServiceTiers.value = emptyMap()
        nativeModePresets.value = emptyList()
        wantedId = null
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _pendingApprovals.value = emptyList()
        _queuedMessages.value = emptyList()
        _notice.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        backendScope.launch(worker) {
            effectivePermissionJob?.cancel(); effectivePermissionJob = null
            queueRefreshJob?.cancel(); queueRefreshJob = null
            queueReadSequence++
            switchTo(null)
            _messages.value = emptyList()
        }
    }

    /** Selection changes reset only settings state; active threads retain their bindings. */
    fun onDefaultRuntimeChanged() {
        cliObserver.refresh()
        limitsJob?.cancel(); limitsJob = null
        _account.value = null
        _rateLimits.value = null
        _status.value = null
        _state.value = CodexState.CHECKING
        if (AuthPreferences.isRemoteEndpoint() || isFocusedDefaultChat()) retryConnections()
        else backendScope.launch {
            // Switching back to an existing service does not produce another
            // attachment event. Refresh the selected history without disturbing
            // the open conversation in another environment.
            RustCodexRuntime.existingBinding(application)?.let { refreshThreads(it) }
        }
    }

    override fun retryConnections() {
        backendScope.launch {
            if (!client.usesRustRuntime() || !isFocusedNativeChat() || isFocusedDefaultChat()) {
                refreshStatus(showProgress = true)
            }
            refreshModels()
            refreshThreads()
            backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
        }
    }

    override fun onAppForegrounded() {
        backendScope.launch {
            if (!client.usesRustRuntime() || RustCodexRuntime.existingBinding(application) != null) refreshStatus()
            refreshThreads()
            backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
        }
    }

    /**
     * Asks the bridge whether Codex is there and signed in. An unreachable bridge right after the app starts keeps
     * "Checking…" and is asked again every 2 s (the local server is still coming up).
     */
    /** Marks an idle, retired local Codex daemon as not running instead of showing an error. */
    suspend fun markInactiveIfIdle() {
        if (!client.usesRustRuntime()) return
        if (isFocusedDefaultChat() || RustCodexRuntime.existingBinding(application) != null) return
        if (_state.value !in setOf(CodexState.DISABLED, CodexState.NOT_INSTALLED, CodexState.OUTDATED)) {
            _state.value = CodexState.INACTIVE
            _status.value = _status.value?.copy(error = null)
        }
    }

    suspend fun refreshStatus(showProgress: Boolean = false) {
        val origin = defaultAccountScope()
        if (showProgress && _state.value != CodexState.READY) _state.value = CodexState.CHECKING
        val usesRust = client.usesRustRuntime()
        val result = BridgeStartup.readStatus(retry = !usesRust, onWaiting = {
            if (_state.value != CodexState.READY) _state.value = CodexState.CHECKING
        }, read = client::status)
        if (origin != defaultAccountScope()) return
        if (!usesRust && result.isSuccess) BridgeStartup.markReached()
        result
            .onSuccess { st ->
                _status.value = st
                if (!st.installed) {
                    _state.value = CodexState.NOT_INSTALLED
                    return
                }
                refreshAccount()
            }
            .onFailure { e ->
                val inactiveIdle = usesRust && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
                _state.value = when {
                    e is CodexUnavailableException && e.disabled -> CodexState.DISABLED
                    e is CodexUnavailableException && e.outdated -> CodexState.OUTDATED
                    inactiveIdle -> CodexState.INACTIVE
                    e is java.io.IOException -> CodexState.OFFLINE
                    else -> CodexState.ERROR
                }
                _status.value = CodexStatus(error = if (inactiveIdle) null else e.message)
            }
    }

    private fun defaultAccountScope(): String =
        if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
        else ai.antigem.data.local.RuntimeEnvironments.current(application).id

    /** Reads the selected settings account (starts its server if needed); READY or SIGNED_OUT. */
    suspend fun refreshAccount(ignoreTransientFailure: Boolean = false) {
        val origin = defaultAccountScope()
        val binding = try { client.captureLocalBinding() } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (origin == defaultAccountScope() && !ignoreTransientFailure) {
                val inactiveIdle = client.usesRustRuntime() && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
                _state.value = if (inactiveIdle) CodexState.INACTIVE else CodexState.ERROR
                _status.value = (_status.value ?: CodexStatus()).copy(error = if (inactiveIdle) null else failure.message)
            }
            return
        }
        refreshAccountOn(binding, origin, ignoreTransientFailure)
    }

    private suspend fun refreshAccountOn(binding: RustCodexRuntime.Binding?, origin: String,
        ignoreTransientFailure: Boolean = false) {
        fun current() = origin == defaultAccountScope() && controlsDefault(binding)
        if (!current()) return
        client.rpc("account/read", buildJsonObject { put("refreshToken", false) }, binding = binding)
            .onSuccess { res ->
                if (!current()) return@onSuccess
                val o = res.obj()
                val acc = o.o("account")
                val next = acc?.let { CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType")) }
                if (_account.value != next) _rateLimits.value = null
                _account.value = next
                _state.value = nativeAccountState(o)
                if (acc != null) refreshRateLimitsOn(binding, origin, next)
            }
            .onFailure { e ->
                if (!current() || ignoreTransientFailure) return@onFailure
                val inactiveIdle = client.usesRustRuntime() && !isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null
                _state.value = if (inactiveIdle) CodexState.INACTIVE else CodexState.ERROR
                _status.value = (_status.value ?: CodexStatus()).copy(error = if (inactiveIdle) null else e.message)
            }
    }

    private fun nativeAccountState(response: JsonObject?): CodexState = when {
        response?.o("account") != null -> CodexState.READY
        response?.str("requiresOpenaiAuth") == "true" -> CodexState.SIGNED_OUT
        response?.str("requiresOpenaiAuth") == "false" -> CodexState.READY
        else -> CodexState.CHECKING
    }

    private var limitsJob: Job? = null

    /** Reads the usage limits again shortly (a burst of finished turns asks once). */
    private fun refreshRateLimitsSoon(binding: RustCodexRuntime.Binding?) {
        if (limitsJob?.isActive == true) return
        val origin = defaultAccountScope()
        val account = _account.value
        limitsJob = backendScope.launch {
            delay(1_500)
            refreshRateLimitsOn(binding, origin, account)
        }
    }

    suspend fun refreshRateLimits() {
        val origin = defaultAccountScope()
        val binding = try { client.captureLocalBinding() } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { return }
        refreshRateLimitsOn(binding, origin, _account.value)
    }

    private suspend fun refreshRateLimitsOn(binding: RustCodexRuntime.Binding?, origin: String, account: CodexAccount?) {
        fun current() = origin == defaultAccountScope() && controlsDefault(binding) && _account.value == account
        if (!current() || account == null) return
        client.rpc("account/rateLimits/read", binding = binding).onSuccess { res ->
            if (current()) _rateLimits.value = limitsOf(res.obj().o("rateLimits"))
        }
    }

    private fun limitsOf(o: JsonObject?): CodexRateLimits? {
        if (o == null) return null
        fun window(w: JsonObject?) = w?.let { raw ->
            raw.dbl("usedPercent")?.let { used -> CodexLimitWindow(used, raw.long("windowDurationMins"), raw.long("resetsAt")) }
        }
        return CodexRateLimits(window(o.o("primary")), window(o.o("secondary")), o.str("planType"))
    }

    private val cliObserver by lazy {
        AgentCliJobObserver(backendScope, "Codex", _cliJob, client::startCliJob, client::cliJob,
            waitThroughMissing = true, notify = { _toasts.tryEmit(it) },
            onFinished = { ok ->
                refreshStatus()
                if (ok) {
                    refreshModels()
                    refreshThreads()
                }
            })
    }

    fun startCliJob(action: String) = cliObserver.start(action)
    fun refreshCliJob() = cliObserver.refresh()

    fun restartServer(onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val r = client.restart()
            refreshStatus()
            refreshModels()
            onDone(r.exceptionOrNull()?.message)
        }
    }

    // ------------------------------------------------------------------ account

    // Native login snapshots are projected per instance, never shared across HOME directories.
    private val loginAttempts = mutableMapOf<RustCodexRuntime.Binding?, CodexLogin>()
    private val startingLogin = mutableSetOf<String>()
    private val earlyLoginCompletions = mutableMapOf<Pair<RustCodexRuntime.Binding?, String>, JsonObject>()

    private fun publishLogin() {
        val selected = RustCodexRuntime.existingBinding(application)
        _login.value = if (AuthPreferences.isRemoteEndpoint()) loginAttempts[null]
            else selected?.let { loginAttempts[it] }
        _startingLogin.value = defaultAccountScope() in startingLogin
    }

    /**
     * Starts a ChatGPT sign-in. [deviceCode]: a code to type on any device (works with a remote server too);
     * otherwise a browser sign-in that comes back to Codex on this device (local server only).
     */
    fun startLogin(deviceCode: Boolean) {
        val origin = defaultAccountScope()
        backendScope.launch(Dispatchers.IO) {
            val acquired = withContext(worker) {
                if (origin != defaultAccountScope()) return@withContext false
                if (!startingLogin.add(origin)) return@withContext false
                _startingLogin.value = true
                true
            }
            if (!acquired) return@launch
            var owner: RustCodexRuntime.Binding? = null
            var dispatched = false
            try {
                val type = if (deviceCode) "chatgptDeviceCode" else "chatgpt"
                val binding = client.captureLocalBinding()
                owner = binding
                val shouldDispatch = withContext(worker) {
                    if (origin != defaultAccountScope() || !controlsDefault(binding)) return@withContext false
                    if (loginAttempts[binding] != null) {
                        publishLogin()
                        return@withContext false
                    }
                    true
                }
                if (!shouldDispatch) return@launch
                dispatched = true
                val rpcResult = client.rpc("account/login/start", buildJsonObject { put("type", type) }, binding = binding)
                withContext(worker) {
                    rpcResult
                        .onSuccess { res ->
                            val login = nativeLogin(res.obj(), binding)
                            if (login == null) {
                                _toasts.tryEmit("无法启动登录：Codex 未返回完整的授权信息。")
                                return@onSuccess
                            }
                            if (binding == null && origin != defaultAccountScope()) return@onSuccess
                            loginAttempts[binding] = login
                            publishLogin()
                            val completion = earlyLoginCompletions.remove(binding to login.loginId)
                            if (completion != null) completeLogin(login.loginId, completion, binding)
                        }
                        .onFailure { _toasts.tryEmit("无法启动登录：${it.message}") }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _toasts.tryEmit("无法启动登录：${failure.message}")
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + worker) {
                    startingLogin.remove(origin)
                    if (dispatched) earlyLoginCompletions.keys.removeAll { it.first === owner }
                    publishLogin()
                }
            }
        }
    }

    // Project the native start result; the CLI decides when an attempt ends.
    private fun nativeLogin(result: JsonObject?, binding: RustCodexRuntime.Binding?): CodexLogin? {
        val id = result.str("loginId")?.takeIf(String::isNotBlank) ?: return null
        val browser = result.str("authUrl")?.takeIf(String::isNotBlank)
        if (browser != null) return CodexLogin(id, browser, null, binding)
        val url = result.str("verificationUrl")?.takeIf(String::isNotBlank) ?: return null
        val code = result.str("userCode")?.takeIf(String::isNotBlank) ?: return null
        return CodexLogin(id, url, code, binding)
    }

    fun cancelLogin() {
        val login = _login.value ?: return
        val origin = defaultAccountScope()
        backendScope.launch(worker) {
            if (loginAttempts[login.binding] != login ||
                (login.binding == null && origin != defaultAccountScope())) return@launch
            client.rpc("account/login/cancel", buildJsonObject { put("loginId", login.loginId) }, binding = login.binding)
                .onSuccess { result ->
                    if (loginAttempts[login.binding] != login) return@onSuccess
                    when (result.obj().str("status")) {
                        "canceled", "notFound" -> {
                            loginAttempts.remove(login.binding)
                            publishLogin()
                        }
                        else -> _toasts.tryEmit("无法确认 Codex 登录已取消。")
                    }
                }
                .onFailure {
                    if (loginAttempts[login.binding] == login) _toasts.tryEmit("无法取消登录：${it.message}")
                }
        }
    }

    private fun completeLogin(id: String, params: JsonObject, binding: RustCodexRuntime.Binding?) {
        if (loginAttempts[binding]?.loginId != id) {
            val origin = binding?.runtime?.id ?: defaultAccountScope()
            if (origin in startingLogin && earlyLoginCompletions.size < 16) earlyLoginCompletions[binding to id] = params
            return
        }
        loginAttempts.remove(binding)
        publishLogin()
        if (params.str("success") == "true") {
            finishSuccessfulLogin(binding)
        } else {
            params.str("error")?.takeIf { it != "Login was not completed" }
                ?.let { _toasts.tryEmit("Codex 登录失败：$it") }
        }
    }

    private fun finishSuccessfulLogin(binding: RustCodexRuntime.Binding?) {
        _toasts.tryEmit("已登录 Codex")
        val origin = defaultAccountScope()
        backendScope.launch {
            if (origin == defaultAccountScope() && controlsDefault(binding)) {
                refreshAccountOn(binding, origin)
                if (origin == defaultAccountScope() && controlsDefault(binding)) refreshModels()
            }
            if (binding != null) refreshThreads(binding)
            else if (origin == defaultAccountScope() && controlsDefault(null)) refreshThreads()
        }
    }

    fun logout() {
        val origin = defaultAccountScope()
        backendScope.launch(worker) {
            try {
                if (origin != defaultAccountScope()) return@launch
                val binding = client.captureLocalBinding()
                if (origin != defaultAccountScope() || !controlsDefault(binding)) return@launch
                client.rpc("account/logout", binding = binding)
                    .onSuccess {
                        if (origin == defaultAccountScope() && controlsDefault(binding)) refreshAccountOn(binding, origin)
                    }
                    .onFailure { _toasts.tryEmit("无法退出登录：${it.message}") }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _toasts.tryEmit("无法退出登录：${failure.message}")
            }
        }
    }

    // ------------------------------------------------------------------ models, threads

    private fun modelCatalogScope(): String {
        if (AuthPreferences.isRemoteEndpoint()) return "remote:" + AuthPreferences.currentBridgeHttpUrl
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
        return nativeRuntimeId(conv?.id.orEmpty())
            ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
    }

    private val bootCache = CodexBootCache(application)
    private val modelReadRevision = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var modelCatalogOwner: Pair<String, String?>? = null

    private fun restoreCachedCatalog(origin: String): Boolean {
        val cached = bootCache.loadCatalog(origin) ?: return false
        modelEfforts = cached.efforts
        modelEffortDescriptions = cached.effortDescriptions
        modelDefaultEffort = cached.defaultEfforts
        _availableModels.value = cached.models
        val cur = _selectedModelId.value
        if (cur.isBlank() || cached.models.none { it.id == cur }) {
            _selectedModelId.value = prefs.model.value.takeIf { p -> cached.models.any { it.id == p } }
                ?: cached.models.firstOrNull { it.isDefault }?.id.orEmpty()
        }
        syncEfforts()
        return true
    }

    init {
        val origin = defaultAccountScope()
        if (restoreCachedCatalog(origin)) {
            modelCatalogOwner = origin to null
        }
    }

    private fun modelCatalogThreadId(): String? = store.currentConversation.value?.takeIf {
        isFocusedNativeChat(it) && !it.id.startsWith("codex-new-")
    }?.id

    private suspend fun readNativeModels(binding: RustCodexRuntime.Binding?, provider: String? = null): List<JsonObject> {
        val models = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = client.rpc("model/list", buildJsonObject {
                put("limit", 100)
                provider?.let { put("modelProvider", it) }
                cursor?.let { put("cursor", it) }
            }, binding = binding).getOrThrow().obj()
            models.addAll(page.a("data").orEmpty().mapNotNull { it.obj() })
            cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() && it != "null" }
            if (cursor != null) check(seen.add(cursor)) { "Repeated Codex model cursor" }
        } while (cursor != null)
        return models.distinctBy { it.str("id") }
    }

    fun refreshModels() {
        val origin = modelCatalogScope()
        val threadId = modelCatalogThreadId()
        val bindingThreadId = threadId ?: store.currentConversation.value?.takeIf {
            it.agent == AgentKind.CODEX && nativeRuntimeId(it.id) != null
        }?.id
        val owner = origin to threadId
        val revision = modelReadRevision.incrementAndGet()
        if (modelCatalogOwner != owner) {
            modelCatalogOwner = owner
            nativeModePresets.value = emptyList()
            publishNativeServiceTiers(emptyMap())
            if (threadId != null || !restoreCachedCatalog(origin)) {
                _availableModels.value = emptyList()
                modelEfforts = emptyMap()
                modelEffortDescriptions = emptyMap()
                modelDefaultEffort = emptyMap()
                _efforts.value = emptyList()
            }
        }
        backendScope.launch {
            _isRefreshingModels.value = true
            try {
                val binding = client.captureLocalBinding(bindingThreadId)
                fun current() = modelReadRevision.get() == revision && modelCatalogScope() == origin &&
                    modelCatalogThreadId() == threadId &&
                    (binding == null || (binding.runtime.id == origin && RustCodexRuntime.isActiveBinding(application, binding)))
                if (!current()) return@launch
                val provider = threadId?.let { id ->
                    val response = client.rpc("thread/read", buildJsonObject { put("threadId", id) }, binding = binding)
                        .getOrThrow().obj()
                    (response.o("thread").str("modelProvider") ?: response.str("modelProvider"))
                        ?.takeIf { it.isNotBlank() && it != "null" }
                }
                if (!current()) return@launch
                runCatching { readNativeModels(binding, provider) }
                    .onSuccess { models ->
                        if (!current()) return@onSuccess
                        val raw = models.filter { it.str("hidden") != "true" && !it.str("id").isNullOrBlank() }
                        val nextEfforts = raw.associate { m ->
                            m.str("id").orEmpty() to m.a("supportedReasoningEfforts").orEmpty()
                                .mapNotNull { it.obj().str("reasoningEffort")?.takeIf(String::isNotBlank) }.distinct()
                        }
                        val nextEffortDescriptions = raw.associate { m ->
                            m.str("id").orEmpty() to m.a("supportedReasoningEfforts").orEmpty()
                                .mapNotNull { entry ->
                                    val obj = entry.obj()
                                    val key = obj.str("reasoningEffort")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                                    val desc = obj.str("description")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                                    key to desc
                                }.toMap()
                        }
                        val nextDefaults = raw.associate { m -> m.str("id").orEmpty() to m.str("defaultReasoningEffort").orEmpty() }
                        val list = raw.map { m ->
                            val id = m.str("id").orEmpty()
                            val modalities = m.a("inputModalities")
                            val supportsImages = modalities?.let { arr ->
                                arr.any { el -> (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.equals("image", ignoreCase = true) == true }
                            }
                            AiModel(
                                id = id,
                                displayName = m.str("displayName")?.ifBlank { null } ?: id,
                                family = ModelFamily.OTHER,
                                supportsThinking = nextEfforts[id].orEmpty().isNotEmpty(),
                                description = m.str("description").orEmpty(),
                                isDefault = m.str("isDefault") == "true",
                                key = id,
                                baseName = "OpenAI",
                                supportsImages = supportsImages
                            )
                        }
                        val tiers = readNativeServiceTiers(raw, binding)
                        if (!current()) return@onSuccess
                        modelEfforts = nextEfforts
                        modelEffortDescriptions = nextEffortDescriptions
                        modelDefaultEffort = nextDefaults
                        _availableModels.value = list
                        if (threadId == null && list.isNotEmpty()) {
                            bootCache.saveCatalog(origin, list, nextEfforts, nextEffortDescriptions, nextDefaults)
                        }
                        publishNativeServiceTiers(tiers)
                        _modelsError.value = if (list.isEmpty()) "没有可用的模型：请在 设置 → Codex 里登录 Codex。" else null
                        val cur = _selectedModelId.value
                        if (cur.isBlank() || list.none { it.id == cur }) {
                            val conv = store.currentConversation.value
                            if (conv?.agent != AgentKind.CODEX || conv.id !in created) {
                                _selectedModelId.value = prefs.model.value.takeIf { p -> list.any { it.id == p } }
                                    ?: list.firstOrNull { it.isDefault }?.id.orEmpty()
                            }
                        }
                        syncEfforts()
                        // Optional discovery, as in the native TUI. Do not delay publishing models.
                        val presets = kotlinx.coroutines.withTimeoutOrNull(2_000) {
                            client.rpc("collaborationMode/list", buildJsonObject {}, binding = binding)
                                .getOrNull().obj().a("data").orEmpty().mapNotNull { it.obj() }
                                .filter { it.str("mode") in setOf("default", "plan") }
                        }.orEmpty()
                        if (current()) nativeModePresets.value = presets
                    }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        if (current()) {
                            publishNativeServiceTiers(emptyMap())
                            nativeModePresets.value = emptyList()
                            _modelsError.value = it.message
                        }
                    }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (modelReadRevision.get() == revision && modelCatalogScope() == origin && modelCatalogThreadId() == threadId)
                    _modelsError.value = error.message
            } finally {
                if (modelReadRevision.get() == revision) _isRefreshingModels.value = false
            }
        }
    }

    /** The effort list of the selected model; blank or unsupported effort falls back to saved/default. */
    private fun syncEfforts() {
        val model = _selectedModelId.value
        val list = modelEfforts[model].orEmpty()
        _efforts.value = list
        if (model in modelEfforts && list.isNotEmpty() && (_effort.value.isBlank() || _effort.value !in list)) {
            _effort.value = CodexPersistentModeOptions(list)
                .regularEffort(prefs.effort.value, modelDefaultEffort[model]).orEmpty()
        }
    }

    private val historyReads = HistoryReadTracker<RustCodexRuntime.Binding?>(::historyKey, { a, b -> a === b })

    private suspend fun refreshThreadsPeriodically() {
        if (!client.usesRustRuntime()) return refreshThreads()
        val selected = ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val focused = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }?.id?.let(::nativeRuntimeId)
        val active = setOf(selected, focused) + _conversations.value.filter { it.isRunning }.mapNotNull { nativeRuntimeId(it.id) }
        historyReads.refreshAll(RustCodexRuntime.activeBindings(application), ::refreshThreads) { it?.runtime?.id in active }
    }

    private fun historyKey(binding: RustCodexRuntime.Binding?) =
        binding?.runtime?.id ?: "remote:" + AuthPreferences.currentBridgeHttpUrl

    suspend fun refreshThreads() = historyReads.refreshAll(
        if (client.usesRustRuntime()) RustCodexRuntime.activeBindings(application) else listOf(null), ::refreshThreads,
    )

    private suspend fun refreshThreads(binding: RustCodexRuntime.Binding?) = historyReads.refresh(
        binding, { binding == null || RustCodexRuntime.isActiveBinding(application, binding) },
        { startedAt -> readThreads(binding, startedAt) },
    )

    private suspend fun readThreads(binding: RustCodexRuntime.Binding?, startedAt: Long) {
        val base = listOf("cli", "vscode", "exec", "appServer")
        // subAgentThreadSpawn: agents a chat spawned, nested under it in the sidebar (review / compact threads stay out).
        // A Codex that does not know that kind yet gets the old list.
        var sources = buildJsonArray { (base + "subAgentThreadSpawn").forEach { add(JsonPrimitive(it)) } }
        fun listCall(src: kotlinx.serialization.json.JsonArray) = buildJsonObject {
            put("limit", 100); put("sortKey", "updated_at"); put("sourceKinds", src)
        }
        val res = client.rpc("thread/list", listCall(sources), binding = binding).getOrNull() ?: run {
            sources = buildJsonArray { base.forEach { add(JsonPrimitive(it)) } }
            client.rpc("thread/list", listCall(sources), binding = binding).getOrElse { return }
        }
        val archived = client.rpc("thread/list", buildJsonObject {
            put("limit", 50); put("sortKey", "updated_at"); put("archived", true); put("sourceKinds", sources)
        }, binding = binding).getOrNull()
        val list = res.obj().a("data").orEmpty().mapNotNull { conversationOf(it.obj(), false) } +
            archived.obj().a("data").orEmpty().mapNotNull { conversationOf(it.obj(), true) }
        val active = res.obj().a("data").orEmpty().mapNotNull { it.obj() }
            .filter { it.o("status").str("type") == "active" }.mapNotNull { it.str("id") }.toSet()
        withContext(worker) {
            if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return@withContext
            list.forEach { client.rememberThreadBinding(it.id, binding) }
            val scoped = list.filter { threadOnBinding(it.id, binding) }
            val listedIds = scoped.mapTo(HashSet()) { it.id }
            created.addAll(listedIds)
            running.removeAll { it !in active && it in listedIds }
            running.addAll(active.intersect(listedIds))
            conversationCatalog.localRows.keys.removeAll(listedIds)
            val normalComplete = res.obj().str("nextCursor").let { it.isNullOrBlank() || it == "null" }
            val archiveComplete = archived != null && archived.obj().str("nextCursor").let { it.isNullOrBlank() || it == "null" }
            val retained = conversationCatalog.nativeRows.filter { old ->
                old.id !in listedIds && (!threadOnBinding(old.id, binding) ||
                    if (old.archived) !archiveComplete else !normalComplete)
            }
            conversationCatalog.publish(retained + scoped)
            if (binding != null) historyReads.record(binding, startedAt)
        }
    }


    /** Only native ancestry establishes ownership; a fork or a similar title is not a child. */
    private fun nativeParentId(t: JsonObject?): String? {
        val source = t.o("source").o("subAgent")
        val spawn = source.o("threadSpawn") ?: source.o("thread_spawn")
        return (t.str("parentThreadId") ?: spawn.str("parentThreadId") ?: spawn.str("parent_thread_id"))
            ?.takeIf { it.isNotBlank() && it != "null" && it != t.str("id") }
    }

    // The thread detail has the same native summary fields as thread/list.
    // Retain the existing archive classification; thread/read need not include it.
    private fun updateThreadSummary(id: String, thread: JsonObject?, binding: RustCodexRuntime.Binding?): Boolean {
        if (thread.str("id") != id || !threadOnBinding(id, binding)) return false
        if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return false
        val previous = conversationCatalog.nativeRows.firstOrNull { it.id == id }
        val summary = conversationOf(thread, previous?.archived ?: false) ?: return false
        created.add(id)
        conversationCatalog.acknowledge(summary)
        return true
    }

    private fun conversationOf(t: JsonObject?, archived: Boolean): Conversation? {
        val id = t.str("id") ?: return null
        val cwd = t.str("cwd").orEmpty()
        // the preview is the first message as sent: its hidden blocks (even cut off) never become the title
        val title = t.str("name")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() }
            ?: t.str("preview")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.lines()?.firstOrNull { it.isNotBlank() }?.trim()?.let { if (it.length > 60) it.take(60) + "…" else it }
            ?: "New Chat"
        // a spawned sub-agent: {"source": {"subAgent": {"thread_spawn": {parent_thread_id, depth, agent_nickname, agent_role}}}}
        val subAgent = t.o("source").o("subAgent")
        val spawn = subAgent.o("threadSpawn") ?: subAgent.o("thread_spawn")
        val parent = nativeParentId(t)
        return Conversation(
            id = id,
            title = title,
            modelId = t.str("model").orEmpty(),
            sessionId = id,
            createdAt = (t.long("createdAt") ?: 0L) * 1000,
            updatedAt = (t.long("updatedAt") ?: t.long("createdAt") ?: 0L) * 1000,
            isRunning = t.o("status").str("type") == "active",
            workspaceUri = directoryPreferences.getString("workspace:$id", null)
                ?: if (cwd.isBlank()) "" else "file://$cwd",
            workingDirectory = directoryPreferences.getString("cwd:$id", null)?.takeIf { it.isNotBlank() },
            parentConversationId = parent,
            subagentRole = if (parent == null) null else (t.str("agentNickname") ?: spawn.str("agent_nickname") ?: t.str("agentRole") ?: spawn.str("agent_role")),
            subagentTypeName = if (parent == null) null else (t.str("agentRole") ?: spawn.str("agent_role")),
            nestingDepth = (spawn.long("depth") ?: 0L).toInt(),
            agent = AgentKind.CODEX,
            archived = archived
        )
    }

    // ------------------------------------------------------------------ AgentChatBackend

    override fun startNewChat() {
        persistentRestore = null
        _effectivePermission.value = null
        _nativeServiceTierChoice.value = null
        val id = "codex-new-" + UUID.randomUUID()
        client.pinDraftRuntime(id)
        val draftCatalog = _availableModels.value.takeIf { modelCatalogOwner == (defaultAccountScope() to null) }.orEmpty()
        _selectedModelId.value = prefs.model.value.takeIf { p -> draftCatalog.any { it.id == p } }
            ?: draftCatalog.firstOrNull { it.isDefault }?.id.orEmpty()
        _effort.value = prefs.effort.value
            .takeIf { _selectedModelId.value.isNotBlank() && !isCodexPersistentEffort(it) }.orEmpty()
        syncEfforts()
        val workspace = ai.antigem.data.agent.nativeDraftWorkspace(application, client.runtimeIdForThread(id))
        val draftConv = Conversation(
            id = id, title = "New Chat", modelId = _selectedModelId.value, sessionId = id,
            agent = AgentKind.CODEX
        ).withDraftWorkspace(workspace)
        val savedPermission = prefs.permissionMode.value
        val restoredPermission = if (savedPermission in CodexPreferences.MODES || CodexPreferences.nativeProfileId(savedPermission) != null) {
            runCatching { permissionScope(draftConv) }.getOrNull()?.let { scope ->
                sessionPermissionChoices[id] = ScopedNativePermission(savedPermission, scope)
                savedPermission
            } ?: "inherit"
        } else {
            "inherit"
        }
        requestedPermission.value = restoredPermission
        store.currentConversation.value = draftConv
        _planMode.value = null
        submittedControls = controlRevisions()
        wantedId = id
        _conversationError.value = null
        _isLoadingConversation.value = false
        _isStreaming.value = false
        _pendingApprovals.value = emptyList()
        _queuedMessages.value = emptyList()
        _notice.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        backendScope.launch(worker) {
            switchTo(id)
            emitNow()
        }
    }

    /** The folder of the fresh chat (nothing sent yet). */
    fun setWorkspaceOfNewChat(path: String) {
        val conv = store.currentConversation.value ?: return
        if (conv.agent != AgentKind.CODEX || conv.id in created) return
        store.currentConversation.value = conv.withDraftWorkspace(path)
    }

    fun canChangeWorkingDirectory(): Boolean =
        !AuthPreferences.currentRemoteMode

    fun canChangeWorkspace(conversationId: String): Boolean =
        canChangeWorkingDirectory() || conversationId !in created

    fun updateWorkspace(path: String): String? {
        val conversation = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return application.getString(R.string.agent_working_directory_unavailable)
        val updated = conversation.withDraftWorkspace(path)
        if (updated.workingDirectory != null) validateExecutionDirectory(updated)?.let { return it }
        store.currentConversation.value = updated
        restorePermissionChoice(updated)
        if (updated.workingDirectory != null) {
            saveWorkingDirectory(updated)
        } else if (updated.id in created) {
            directoryPreferences.edit()
                .remove("cwd:${updated.id}")
                .remove("workspace:${updated.id}")
                .apply()
        }
        return null
    }

    fun changeWorkingDirectory(id: String, directory: String): String? {
        val conversation = store.currentConversation.value?.takeIf { it.id == id && it.agent == AgentKind.CODEX }
            ?: return null
        if (!canChangeWorkingDirectory()) return application.getString(R.string.agent_working_directory_unavailable)
        if (_isStreaming.value || _queuedMessages.value.isNotEmpty()) {
            return application.getString(R.string.agent_working_directory_busy)
        }
        val updated = conversation.copy(
            workingDirectory = directory,
            workspaceUri = if (conversation.id.startsWith("codex-new-")) ai.antigem.data.agent.workspaceUri(directory)
                else conversation.workspaceUri,
        )
        validateExecutionDirectory(updated)?.let { return it }
        store.currentConversation.value = updated
        saveWorkingDirectory(updated)
        return null
    }

    private fun saveWorkingDirectory(conversation: Conversation) {
        val directory = conversation.workingDirectory ?: return
        if (conversation.id !in created) return
        directoryPreferences.edit()
            .putString("cwd:${conversation.id}", directory)
            .putString("workspace:${conversation.id}", conversation.workspaceUri)
            .apply()
    }

    private fun executionDirectory(conversation: Conversation, pinnedRuntime: ai.antigem.data.local.RuntimeEnvironment? = null): String? {
        val project = workspacePath(conversation)
        val runtimeId = client.runtimeIdForThread(conversation.id)
        val runtime = pinnedRuntime ?: RustCodexRuntime.runtimeForPaths(application, runtimeId)
        val requested = conversation.workingDirectory?.takeIf { it.isNotBlank() } ?: project
        if (runtime != null) {
            return RustCodexRuntime.workingDirectory(application, runtime, requested)
        }
        check(runtimeId == null) { "此会话所属的 Codex 环境不可用：$runtimeId" }
        if (!canChangeWorkingDirectory()) return project
        return requested.orEmpty()
            .ifEmpty { LocalEnvironmentManager.getHomeDir(application).absolutePath }
    }

    private fun validateExecutionDirectory(conversation: Conversation): String? {
        if (!canChangeWorkingDirectory()) return null
        val unavailable = application.getString(R.string.agent_working_directory_unavailable)
        return runCatching {
            // Selecting a project must not require a running CLI. Sending still
            // validates the directory against the actual pinned service binding.
            val draftRuntime = if (conversation.id.startsWith("codex-new-")) {
                client.runtimeIdForThread(conversation.id)?.let {
                    ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
                }
            } else null
            val path = executionDirectory(conversation, draftRuntime) ?: return null
            if (draftRuntime == null && !RustCodexRuntime.managesLocal(application)) {
                val directory = java.io.File(path)
                check(directory.isAbsolute && directory.isDirectory && directory.canExecute()) { "$unavailable $path" }
            }
        }.exceptionOrNull()?.let { it.message ?: unavailable }
    }

    override fun selectConversation(id: String) {
        persistentRestore = null
        _effectivePermission.value = null
        _nativeServiceTierChoice.value = null
        val conv = _conversations.value.find { it.id == id }
            ?: Conversation(id = id, title = "Codex 聊天", sessionId = id, agent = AgentKind.CODEX)
        store.currentConversation.value = conv
        restorePermissionChoice(conv)
        _selectedModelId.value = conv.modelId
        _effort.value = ""
        syncEfforts()
        _planMode.value = null
        submittedControls = controlRevisions()
        wantedId = id
        _conversationError.value = null
        _isLoadingConversation.value = true
        _pendingApprovals.value = emptyList()
        _queuedMessages.value = emptyList()
        _notice.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _messages.value = emptyList()
        backendScope.launch(worker) {
            // another chat was opened meanwhile: this one's load is no longer wanted
            if (wantedId != id) return@launch
            // a chat left in the middle of a reply comes back with what was streamed meanwhile
            switchTo(id)
            if (id.startsWith("codex-new-")) {
                client.pinDraftRuntime(id)
                emitNow()
            } else {
                created.add(id)
                loadingHistory = true
                try {
                    reload(id, restoreChoices = true)
                } finally {
                    loadingHistory = false
                }
                emitNow()
            }
            if (wantedId == id) _isLoadingConversation.value = false
        }
    }

    /** Loads the chat's turns (without loading the thread in Codex: reading needs no subscription). On [worker]. */
    private suspend fun reload(id: String, restoreChoices: Boolean = false, completedTurnId: String? = null): Boolean {
        val effortRevisionAtStart = effortSelectionRevision.get()
        val modelRevisionAtStart = modelSelectionRevision.get()
        val planRevisionAtStart = planSelectionRevision.get()
        val nativeRevisionAtStart = nativeControlsRevision
        val reloadStartedAt = System.nanoTime()
        val binding = try {
            client.captureLocalBinding(id)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (attachedId == id) _conversationError.value = "无法连接此会话的 Codex 实例：${failure.message}"
            return false
        }
        val readResponse = client.rpc("thread/read", buildJsonObject { put("threadId", id) }, binding = binding).getOrElse { e ->
            if (attachedId == id) _conversationError.value = "无法加载此聊天：${e.message}"
            return false
        }.obj()
        val read = readResponse.o("thread")
        val turns = mutableListOf<JsonObject>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = client.rpc("thread/turns/list", buildJsonObject {
                put("threadId", id); put("limit", if (completedTurnId == null) 30 else 1); put("itemsView", "full"); put("sortDirection", "desc")
                cursor?.let { put("cursor", it) }
            }, binding = binding).getOrElse { e ->
                if (attachedId == id) _conversationError.value = "无法加载此聊天：${e.message}"
                return false
            }.obj()
            turns.addAll(page.a("data").orEmpty().mapNotNull { it.obj() })
            cursor = page.str("nextCursor")
        } while (completedTurnId == null && cursor != null && ++pages < 4)
        if (attachedId != id) return false
        val active = read.o("status").str("type") == "active"
        if (completedTurnId != null && (active || transcript.isTurnActive || turnStartedAt > reloadStartedAt)) return false
        // a turn started while this was loading: the snapshot is older than what is on screen, its end reloads again
        if (!active && transcript.isTurnActive && turnStartedAt > reloadStartedAt) return false
        // each turn's model and token use: Codex's record on disk (history has neither)
        val meta = client.turnsMeta(id, binding).getOrNull()
        if (attachedId != id || wantedId != id) return false
        if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) {
            _conversationError.value = "Codex 服务实例已变化，请重新加载会话。"
            return false
        }
        recordEffectivePermission(id, JsonObject(read.orEmpty() + readResponse.orEmpty()), fromSettings = false, binding = binding)
        if (attachedId != id || wantedId != id) return false
        if (completedTurnId != null) {
            if (transcript.isTurnActive || turnStartedAt > reloadStartedAt) return false
            val completed = turns.singleOrNull()?.takeIf { it.str("id") == completedTurnId }
            if (completed == null || !transcript.mergeCompletedTurn(completed)) {
                return reload(id)
            }
            meta?.get(completedTurnId)?.let { transcript.applyMeta(mapOf(completedTurnId to it)) }
        } else {
            transcript.loadHistory(turns.asReversed(), active)
            meta?.let { transcript.applyMeta(it) }
        }
        transcript.model = read.str("model")
        if (restoreChoices && nativeControlsRevision == nativeRevisionAtStart) {
            // Current thread settings take precedence over historical turn metadata.
            // Preserve any next-turn choice that has not yet been dispatched.
            val last = turns.firstNotNullOfOrNull { t -> t.str("id")?.let { meta?.get(it) }?.takeIf { it.model != null } }
            if (modelSelectionRevision.get() == modelRevisionAtStart && modelRevisionAtStart == submittedControls.first) {
                (read.str("model") ?: readResponse.str("model") ?: last?.model)?.takeIf { it.isNotBlank() }?.let { _selectedModelId.value = it }
            }
            // A thread read can finish after the user has chosen the effort for the next turn.
            if (modelSelectionRevision.get() == submittedControls.first &&
                effortSelectionRevision.get() == effortRevisionAtStart && effortRevisionAtStart == submittedControls.second) {
                (read.str("reasoningEffort") ?: readResponse.str("reasoningEffort") ?: last?.effort)?.takeIf { it.isNotBlank() }?.let { _effort.value = it }
            }
            if (planSelectionRevision.get() == planRevisionAtStart && planRevisionAtStart == submittedControls.third) {
                when ((read.o("collaborationMode") ?: readResponse.o("collaborationMode")).str("mode")) {
                    "plan" -> _planMode.value = true
                    "default" -> _planMode.value = false
                }
            }
            _efforts.value = modelEfforts[_selectedModelId.value].orEmpty()
        }
        if (active) running.add(id) else running.remove(id)
        val catalogUpdated = updateThreadSummary(id, read, binding)
        if (!catalogUpdated) conversationCatalog.publish()
        refreshQueue(id)
        emitNow()
        // Optional feature discovery must not block chat history or mark it as failed.
        if (completedTurnId == null) backendScope.launch(worker) {
            if (attachedId == id && wantedId == id && !_goalBusy.value) readGoal(id)
        }
        return catalogUpdated
    }

    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean =
        submitMessage(content, onNotSent, onAccepted)

    private fun submitMessage(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit,
                              replayInput: JsonArray? = null, replayAttachments: List<ChatAttachment> = emptyList()): Boolean {
        val atts = if (replayInput == null) store.attachments.value else replayAttachments
        if (content.isBlank() && atts.isEmpty() && replayInput.isNullOrEmpty()) return false
        val conv = store.currentConversation.value ?: return false
        if (conv.agent != AgentKind.CODEX) return false
        // commands are read without the app's hidden notes (its global context goes in front of messages)
        if (replayInput == null && atts.isEmpty() && runCommand(conv, ai.antigem.data.remote.PromptExpansion.collapse(content).trim())) return true
        if (_state.value.isBlocking && client.runtimeIdForThread(conv.id) == null) {
            _toasts.tryEmit("Codex 不可用：${_state.value.label}。请检查设置 → Codex。")
            return false
        }
        if (validatingPermission == (conv.id to permissionSelectionRevision.get())) {
            _toasts.tryEmit("权限正在确认，请确认完成后重新发送。")
            return false
        }
        val selectedMode = requestedPermission.value
        permissionScopeError(conv, selectedMode)?.let {
            _toasts.tryEmit(it)
            return false
        }
        val runtimeId = client.runtimeIdForThread(conv.id)
        val expectedLocal = RustCodexRuntime.managesLocal(application)
        val expectedHost = AuthPreferences.currentBridgeHttpUrl
        val selectedModel = _selectedModelId.value
        val selectedEffort = _effort.value
        val selectedPlanMode = _planMode.value
        val selectedControls = controlRevisions()
        val selectedTier = _nativeServiceTierChoice.value?.takeIf {
            it.conversationId == conv.id && it.modelId == selectedModel
        }
        if (replayInput == null) store.attachments.value = emptyList()
        val text = content.trim()
        val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
            val first = ai.antigem.data.remote.PromptExpansion.collapse(text.ifBlank { "Attachment" }).lines().firstOrNull { it.isNotBlank() } ?: "Chat"
            first.take(40) + if (first.length > 40) "..." else ""
        } else conv.title
        val updated = conv.copy(title = title, updatedAt = System.currentTimeMillis(), modelId = selectedModel)
        store.currentConversation.value = updated
        _conversationError.value = null
        _isStreaming.value = true
        val clientId = "agm_" + UUID.randomUUID()
        backendScope.launch(worker) {
            fun restoreBeforeSend(message: String) {
                onNotSent(conv.id)
                _toasts.tryEmit(message)
                if (store.currentConversation.value?.id == conv.id) {
                    if (replayInput == null && store.attachments.value.isEmpty()) store.attachments.value = atts
                    if (!transcript.isTurnActive) _isStreaming.value = false
                    _conversationError.value = message
                }
            }
            if (wantedId != conv.id || store.currentConversation.value?.id != conv.id) {
                restoreBeforeSend("会话已切换，消息未发送。")
                return@launch
            }
            val binding = try {
                if (conv.id in created) client.captureLocalBinding(conv.id) else client.bindForNewSession(conv.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                restoreBeforeSend(error.message ?: "无法连接 Codex 服务。")
                return@launch
            }
            fun sameService(): Boolean = if (binding != null) {
                RustCodexRuntime.isActiveBinding(application, binding)
            } else !RustCodexRuntime.managesLocal(application) && AuthPreferences.currentBridgeHttpUrl == expectedHost
            if (expectedLocal != (binding != null) ||
                (runtimeId != null && binding?.runtime?.id != runtimeId) || !sameService()) {
                restoreBeforeSend("Codex 服务已切换，消息未发送。")
                return@launch
            }
            if (wantedId != conv.id || store.currentConversation.value?.id != conv.id) {
                restoreBeforeSend("会话已切换，消息未发送。")
                return@launch
            }
            val isNew = conv.id !in created
            // Resolve the receiving session's directory once, using its pinned
            // runtime. Thread/start and turn/start consume the same native path.
            val cwd = try {
                if (isNew || canChangeWorkingDirectory()) executionDirectory(conv, binding?.runtime) else null
            } catch (failure: Exception) {
                restoreBeforeSend(failure.message ?: "Codex 工作目录不可用。")
                return@launch
            }
            if (canChangeWorkingDirectory() && binding == null && cwd != null) {
                val directory = java.io.File(cwd)
                if (!directory.isAbsolute || !directory.isDirectory || !directory.canExecute()) {
                    restoreBeforeSend("${application.getString(R.string.agent_working_directory_unavailable)} $cwd")
                    return@launch
                }
            }
            if (attachedId != conv.id) switchTo(conv.id)
            val busy = !isNew && transcript.isTurnActive
            val requestedMode = selectedMode
            permissionScopeError(conv, requestedMode)?.let {
                restoreBeforeSend(it)
                return@launch
            }
            val requestedTier = selectedTier
            val notes = mutableListOf<String>()
            val inputs = mutableListOf<JsonObject>()
            try {
                if (replayInput == null) for (a in atts) attachmentInput(a, workspacePath(updated).orEmpty(), inputs, notes, binding)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                restoreBeforeSend(error.message ?: "附件上传失败，消息未发送。")
                return@launch
            }
            if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id ||
                permissionScopeError(conv, requestedMode) != null) {
                restoreBeforeSend("会话、权限或服务已切换，消息未发送。")
                return@launch
            }
            ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "codex", clientId, atts)
            val promptText = (listOf(text) + notes).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { "See the attached file." }
            // "/skill-name …": the skill goes along as Codex's own skill input
            val skill = Regex("^/([A-Za-z0-9_.:-]+)(\\s|$)").find(ai.antigem.data.remote.PromptExpansion.collapse(text).trim())?.groupValues?.get(1)?.let { n -> skillPaths[n]?.let { n to it } }
            val skillInput = skill?.let { (n, path) -> buildJsonObject { put("type", "skill"); put("name", n); put("path", path) } }
            val extensionInputs = CodexExtensionSelection.inputs(promptText) + listOfNotNull(skillInput)
            val input = replayInput ?: JsonArray(listOf(textInput(promptText)) + extensionInputs.distinct() + inputs)
            if (busy) {
                // Queue input has no per-message controls. Reuse the same Rust mapping
                // as turn/start to update the native settings inherited by future turns.
                val controls = resolveRustTurnControls(requestedMode, forTurn = true,
                    model = selectedModel, effort = selectedEffort, planMode = selectedPlanMode
                ).getOrElse {
                    restoreBeforeSend("无法解析 Codex 后续轮次设置：${it.message}")
                    return@launch
                }
                val changes = buildJsonObject {
                    selectedModel.takeIf { it.isNotBlank() }?.let { put("model", it) }
                    selectedEffort.takeIf { it.isNotBlank() }?.let { put("effort", it) }
                    controls.params.forEach { (key, value) -> put(key, value) }
                    if (selectedPlanMode != null) controls.collaborationMode?.let { put("collaborationMode", it) }
                }
                if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id ||
                    permissionScopeError(conv, requestedMode) != null) {
                    restoreBeforeSend("Codex 会话或权限已切换，消息未加入队列。")
                    return@launch
                }
                if (changes.isNotEmpty()) {
                    submittedControls = selectedControls
                    client.rpc("thread/settings/update", buildJsonObject {
                        put("threadId", conv.id)
                        changes.forEach { (key, value) -> put(key, value) }
                    }, binding = binding).getOrElse {
                        restoreBeforeSend("Codex 未接受后续轮次设置，消息未加入队列：${it.message}")
                        return@launch
                    }
                }
                if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id) {
                    restoreBeforeSend("Codex 会话已切换，消息未加入队列。")
                    return@launch
                }
                // Codex is working on this chat: the message waits in Codex's queue and runs after the current turn
                // (its project checkpoint, when on, is marked mid-turn and never holds the reply up)
                ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.CODEX, conv.id, updated.workspaceUri, clientId, text,
                    storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(binding?.runtime?.id))
                sentTo.add(conv.id)
                client.rpc("thread/queue/add", buildJsonObject {
                    put("threadId", conv.id); put("input", input); put("clientUserMessageId", clientId)
                }, binding = binding).onSuccess {
                    if (!sameService()) return@onSuccess
                    onAccepted(conv.id)
                    // Queue entries carry input only. They use the thread's native settings at dispatch.
                    _toasts.tryEmit(if (requestedTier != null)
                        "已加入 Codex 队列，按会话设置运行；单轮服务档位保留至下次直接发送。"
                    else "已加入 Codex 队列，将按执行时的原生会话设置运行。")
                    if (attachedId == conv.id && !transcript.isTurnActive)
                        client.rpc("thread/queue/start", buildJsonObject { put("threadId", conv.id) }, binding = binding)
                    refreshQueue(conv.id)
                }.onFailure { error ->
                    if ((error is CodexRpcException && error.outcomeUnknown) || error is java.io.IOException) {
                        _toasts.tryEmit("Codex 队列接收结果尚未确认，请检查队列，不要重复发送。")
                        if (sameService()) refreshQueue(conv.id)
                    } else restoreBeforeSend("无法将消息加入队列：${error.message}")
                }
                return@launch
            }
            // images show as previews, other files sent by the app by name; files by path come from the text's list
            val inline = atts.filter { !it.base64.isNullOrBlank() }
            transcript.addLocalPrompt(
                clientId, text, atts.filter { !it.reference && it !in inline }.map { it.name }, startsTurn = true, images = inline
            )
            turnStartedAt = System.nanoTime()
            _isStreaming.value = true
            emitNow()
            var threadId = conv.id
            if (isNew) {
                conversationCatalog.localRows[conv.id] = updated
                conversationCatalog.publish()
                val mode = requestedMode
                val threadPermParams = resolveRustPermissionParams(mode, forTurn = false).getOrElse { err ->
                    onNotSent(conv.id)
                    fail(clientId, "无法解析 Codex 权限参数", err)
                    return@launch
                }.first
                val r = client.rpc("thread/start", buildJsonObject {
                    cwd?.let { put("cwd", it) }
                    selectedModel.takeIf { it.isNotBlank() }?.let { put("model", it) }
                    threadPermParams.forEach { (k, v) -> put(k, v) }
                    put("serviceName", "Agclio")
                }, binding = binding)
                val tid = r.getOrNull().obj().o("thread").str("id")
                if (tid == null) {
                    onNotSent(conv.id)
                    fail(clientId, "无法启动 Codex 聊天", r.exceptionOrNull())
                    return@launch
                }
                threadId = tid
                client.rememberThreadBinding(tid, binding)
                remap(conv.id, tid)
                recordEffectivePermission(tid, r.getOrNull().obj(), fromSettings = false, binding = binding)
            }
            running.add(threadId)
            sentTo.add(threadId)
            conversationCatalog.publish()
            // the turn runs on the model picked now (its card and the "Switched to" divider show it)
            selectedModel.takeIf { it.isNotBlank() }?.let { transcript.model = it }
            // project checkpoint (when on): the files right before Codex gets the message
            val checkpoint = ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.CODEX, threadId, updated.workspaceUri, clientId, text,
                storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(binding?.runtime?.id))
            val mode = requestedMode
            val turnControls = resolveRustTurnControls(
                mode = mode,
                forTurn = true,
                model = selectedModel,
                effort = selectedEffort,
                planMode = selectedPlanMode
            ).getOrElse { err ->
                onNotSent(threadId)
                fail(clientId, "无法解析 Codex 权限参数", err)
                return@launch
            }
            if (!sameService()) {
                onNotSent(threadId)
                if (attachedId == threadId && wantedId == threadId)
                    fail(clientId, "Codex 服务已切换，消息未发送", null)
                else running.remove(threadId)
                return@launch
            }
            if (wantedId == threadId && store.currentConversation.value?.id == threadId)
                submittedControls = selectedControls
            val r = client.rpc("turn/start", buildJsonObject {
                put("threadId", threadId)
                if (canChangeWorkingDirectory()) cwd?.let { put("cwd", it) }
                put("input", input)
                put("clientUserMessageId", clientId)
                selectedModel.takeIf { it.isNotBlank() }?.let { put("model", it) }
                selectedEffort.takeIf { it.isNotBlank() }?.let { put("effort", it) }
                // the model's thinking comes as a summary only when asked for: the chat shows it as the thinking block
                put("summary", "detailed")
                requestedTier?.tierId?.let { put("serviceTierForTurn", it) }
                turnControls.params.forEach { (k, v) -> put(k, v) }
                if (selectedPlanMode != null) turnControls.collaborationMode?.let { put("collaborationMode", it) }
            }, binding = binding)
            if (r.isSuccess && sameService()) onAccepted(threadId)
            if (r.isSuccess && requestedTier != null)
                _nativeServiceTierChoice.compareAndSet(requestedTier, null)
            if (r.isFailure) {
                val error = r.exceptionOrNull()
                if ((error is CodexRpcException && error.outcomeUnknown) || error is java.io.IOException) {
                    // A lost response is not a rejection. Do not resend or remove the local prompt.
                    _toasts.tryEmit("Codex 接收结果尚未确认，请检查会话状态，不要重复发送。")
                    if (attachedId == threadId && wantedId == threadId) reload(threadId)
                    scheduleRefresh()
                } else {
                    onNotSent(threadId)
                    fail(clientId, "Codex 没有接收这条消息", error)
                }
            }
            // the chat knows the message by its turn id once Codex has it
            else if (checkpoint != null) r.getOrNull().obj().o("turn").str("id")?.let { turnId ->
                backendScope.launch { ai.antigem.data.checkpoint.ProjectCheckpoints.bind(updated.workspaceUri, checkpoint, turnId) }
            }
        }
        return true
    }

    /**
     * Makes [id] the chat on screen (null: none). The chat left keeps a live copy when its reply is still running; the
     * chat opened takes over its live copy, if it has one (on [worker]).
     */
    private fun switchTo(id: String?) {
        val left = attachedId
        if (left != id) {
            goalRevision.incrementAndGet()
            _goal.value = null
            _goalError.value = null
            _goalLoaded.value = false
        }
        if (left != null && left != id && !left.startsWith("codex-new-") &&
            (transcript.isTurnActive || (transcript.hasPendingSupplements && shadows.size < MAX_SHADOWS))) {
            shadows[left] = transcript
        }
        transcript = id?.let { shadows.remove(it) } ?: CodexTranscript(id.orEmpty(), application)
        transcript.threadId = id.orEmpty()
        attachedId = id
    }

    /** A new chat got its thread id: the app's temporary id is replaced everywhere (on [worker]). */
    private fun remap(tempId: String, threadId: String) {
        created.add(threadId)
        client.forgetDraftRuntime(tempId)
        val local = conversationCatalog.localRows.remove(tempId)
        if (attachedId == tempId) {
            attachedId = threadId
            transcript.threadId = threadId
        }
        if (wantedId == tempId) wantedId = threadId
        persistentRestore?.takeIf { it.conversationId == tempId }?.let {
            persistentRestore = it.copy(conversationId = threadId)
        }
        sessionPermissionChoices.remove(tempId)?.let {
            sessionPermissionChoices[threadId] = it.copy(scope = it.scope.copy(conversationId = threadId))
        }
        val cur = store.currentConversation.value
        if (cur?.id == tempId) store.currentConversation.value = cur.copy(id = threadId, sessionId = threadId)
        conversationCatalog.localRows[threadId] = (local ?: cur ?: Conversation(id = threadId, agent = AgentKind.CODEX)).copy(id = threadId, sessionId = threadId)
        conversationCatalog.localRows[threadId]?.let(::saveWorkingDirectory)
        // thread/start only creates the thread. Delivery is confirmed by turn/start.
        ai.antigem.data.context.GlobalContext.forget(tempId)
        // files copied for the first message were kept under the temporary id
        ai.antigem.data.files.AttachedFiles.moveCopies(application, tempId, threadId)
        conversationCatalog.publish()
    }

    private suspend fun attachmentInput(a: ChatAttachment, project: String, inputs: MutableList<JsonObject>, notes: MutableList<String>,
        binding: RustCodexRuntime.Binding?) {
        val b64 = a.base64
        // a file by path is already listed in the message's text; only an image's shrunk copy is sent itself
        if (a.reference && b64.isNullOrBlank() && a.path.isNotBlank()) return
        if (b64.isNullOrBlank()) {
            require(a.path.startsWith("/")) { "无法读取附件：${a.name}" }
            if (a.isImage) inputs.add(buildJsonObject { put("type", "localImage"); put("path", a.path) })
            else notes.add("Attached file: ${a.path}")
            return
        }
        val mime = a.mimeType.orEmpty()
        // Keep direct images within the RPC budget; larger batches retain the native localImage compatibility path.
        val inlineLimit = if (binding != null) 4 * 1024 * 1024 else 1024 * 1024
        val inlineUsed = inputs.sumOf { it.str("url")?.length ?: 0 }
        if ((a.isImage || mime.startsWith("image/")) && b64.length <= inlineLimit - inlineUsed) {
            inputs.add(buildJsonObject {
                put("type", "image")
                put("url", "data:${mime.ifBlank { "image/png" }};base64,$b64")
            })
            return
        }
        ai.antigem.data.files.AttachedFiles.decodeInlineText(a)?.let { content ->
            inputs.add(textInput("Attached file: ${a.name}\n$content"))
            return
        }
        // Preserve the existing compatibility input for unsupported binary attachments.
        val path = client.upload(a.name, b64, project, binding).getOrThrow()
        if (a.isImage || mime.startsWith("image/")) inputs.add(buildJsonObject { put("type", "localImage"); put("path", path) })
        else notes.add("Attached file `${a.name}` (saved at $path)")
    }

    private fun fail(clientId: String, title: String, e: Throwable?) {
        Log.w(TAG, "$title: ${e?.message}")
        transcript.removeLocalPrompt(clientId)
        transcript.addError(title, e?.message ?: "未知错误")
        attachedId?.let { running.remove(it) }
        conversationCatalog.publish()
        emitNow()
    }

    fun nativeRuntimeId(threadId: String): String? = client.runtimeIdForThread(threadId)

    data class NativeThreadAccount(val state: CodexState, val account: CodexAccount?, val limits: CodexRateLimits?)

    /** Query account and limits on one owning service, never the selected environment. */
    suspend fun nativeThreadAccount(threadId: String): NativeThreadAccount? {
        val runtimeId = nativeRuntimeId(threadId) ?: return null
        val offline = NativeThreadAccount(CodexState.OFFLINE, null, null)
        val binding = RustCodexRuntime.existingBinding(application, runtimeId) ?: return offline
        val response = client.rpc("account/read", buildJsonObject { put("refreshToken", false) },
            timeoutMs = 3_000, binding = binding).getOrNull().obj() ?: return offline
        val account = response.o("account")?.let {
            CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType"))
        }
        val limits = if (account != null) client.rpc("account/rateLimits/read",
            timeoutMs = 3_000, binding = binding).getOrNull()?.obj()?.o("rateLimits")?.let(::limitsOf) else null
        if (!RustCodexRuntime.isActiveBinding(application, binding) || nativeRuntimeId(threadId) != runtimeId) return offline
        return NativeThreadAccount(
            nativeAccountState(response),
            account, limits
        )
    }

    suspend fun refreshFocusedNativeAccount(threadId: String) {
        if (nativeRuntimeId(threadId) == defaultAccountScope()) {
            refreshRateLimits()
            return
        }
        val snapshot = nativeThreadAccount(threadId)
        if (store.currentConversation.value?.id == threadId) {
            _focusedNativeAccount.value = snapshot?.let { threadId to it }
        }
    }

    /** Verify the official server's state before launching another UI for this thread.
     * This is a conservative preflight, not an exclusive ownership lease. */
    suspend fun verifyNativeTuiHandoff(threadId: String): Result<Unit> = runCatching {
        requireCurrentCodexThread(threadId)
        check(threadId in created) { "当前会话尚未创建。" }
        fun requireIdle(raw: JsonElement) {
            val thread = raw.obj().o("thread")
            check(thread.str("id") == threadId) { "无法确认当前 Codex 会话身份。" }
            check(thread.o("status").str("type") in setOf("idle", "notLoaded")) {
                "官方服务尚未确认会话空闲，请等待任务结束或打开独立终端。"
            }
        }
        suspend fun read(method: String, extra: JsonObject = buildJsonObject {}): JsonElement =
            client.rpc(method, buildJsonObject {
                put("threadId", threadId)
                extra.forEach { (name, value) -> put(name, value) }
            }, timeoutMs = 5_000).getOrThrow()
        requireIdle(read("thread/read"))
        val turns = read("thread/turns/list", buildJsonObject {
            put("limit", 1); put("sortDirection", "desc")
        }).obj().a("data") ?: error("无法确认任务历史。")
        check(turns.isEmpty() || turns.first().obj().str("status") in setOf("completed", "interrupted", "failed")) {
            "最近一轮任务尚未结束。"
        }
        suspend fun optional(method: String): JsonElement? {
            val response = client.rpc(method, buildJsonObject { put("threadId", threadId) }, timeoutMs = 5_000)
            return response.getOrElse {
                if (it is CodexRpcException && it.code == -32601) null else throw it
            }
        }
        optional("thread/queue/list")?.let { response ->
            val queue = response.obj().a("data") ?: error("无法确认后台队列状态。")
            check(queue.isEmpty()) { "仍有排队消息，请等待队列结束或清理后再接管。" }
        }
        optional("thread/goal/get")?.let { response ->
            val goal = response.obj()?.get("goal") ?: error("无法确认持续目标状态。")
            if (goal != JsonNull) check(goal.obj().str("status") in setOf("paused", "blocked", "usageLimited", "budgetLimited", "complete")) {
                "持续目标仍在运行，请暂停目标后再接管。"
            }
        }
        check(client.pendingRequests().getOrThrow().none { request ->
            val params = request.o("params")
            (params.str("threadId") ?: params.str("conversationId")) == threadId
        }) { "当前会话还有待处理审批或问题。" }
        requireIdle(read("thread/read"))
        requireCurrentCodexThread(threadId)
        Unit
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Stops a chat's turn, open or not. */
    suspend fun interrupt(threadId: String): Result<Unit> {
        val knownTurn = if (threadId == attachedId) transcript.activeTurnId else null
        val turnId = knownTurn ?: run {
            val result = client.rpc("thread/turns/list", buildJsonObject {
                put("threadId", threadId); put("limit", 1); put("sortDirection", "desc")
            }).getOrElse { return Result.failure(it) }
            val turns = result.obj().a("data")
                ?: return Result.failure(java.io.IOException("无法确认 Codex 当前任务状态"))
            val turn = turns.firstOrNull().obj()
            if (turn?.str("status") == "inProgress") {
                turn.str("id") ?: return Result.failure(java.io.IOException("Codex 未返回活动任务 ID"))
            } else {
                if (turns.isNotEmpty() && turn?.str("status") !in setOf("completed", "interrupted", "failed")) {
                    return Result.failure(java.io.IOException("无法确认 Codex 当前任务已停止"))
                }
                return Result.success(Unit)
            }
        }
        return client.rpc("turn/interrupt", buildJsonObject { put("threadId", threadId); put("turnId", turnId) }).map { }
    }

    override fun stopStreaming() {
        val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
        backendScope.launch(worker) {
            interrupt(id).onFailure { _toasts.tryEmit("无法停止：${it.message}") }
        }
    }

    override fun deleteConversation(id: String) {
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        backendScope.launch {
            if (id in created) {
                val r = client.rpc("thread/delete", buildJsonObject { put("threadId", id) })
                if (r.isFailure) {
                    _toasts.tryEmit("无法删除聊天：${r.exceptionOrNull()?.message}")
                    return@launch
                }
            }
            backendScope.launch(worker) {
                conversationCatalog.localRows.remove(id)
                sessionPermissionChoices.remove(id)
                client.forgetDraftRuntime(id)
                directoryPreferences.edit().remove("cwd:$id").remove("workspace:$id").apply()
                conversationCatalog.nativeRows = conversationCatalog.nativeRows.filter { it.id != id }
                created.remove(id)
                conversationCatalog.publish()
            }
            if (store.currentConversation.value?.id == id) startNewChat()
            ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
        }
    }

    override fun forkConversation(id: String) {
        backendScope.launch {
            if (id !in created) return@launch
            client.rpc("thread/fork", buildJsonObject { put("threadId", id); put("excludeTurns", true) })
                .onSuccess { res ->
                    val newId = res.obj().o("thread").str("id")
                    refreshThreads()
                    if (newId != null) {
                        ai.antigem.data.files.AttachedFiles.shareCopies(application, id, newId)
                        selectConversation(newId)
                    }
                }
                .onFailure { _toasts.tryEmit("无法复制聊天：${it.message}") }
        }
    }

    override fun renameConversation(id: String, title: String) {
        backendScope.launch {
            if (id !in created) {
                backendScope.launch(worker) {
                    conversationCatalog.localRows[id]?.let { conversationCatalog.localRows[id] = it.copy(title = title) }
                    conversationCatalog.publish()
                }
                store.currentConversation.value?.takeIf { it.id == id }?.let { store.currentConversation.value = it.copy(title = title) }
                return@launch
            }
            client.rpc("thread/name/set", buildJsonObject { put("threadId", id); put("name", title) })
                .onSuccess { backendScope.launch(worker) { conversationCatalog.rename(id, title) } }
                .onFailure { _toasts.tryEmit("无法重命名：${it.message}") }
        }
    }

    /** Archives / unarchives a chat. */
    override fun setArchived(id: String, archived: Boolean) {
        backendScope.launch {
            if (id !in created) return@launch
            client.rpc(if (archived) "thread/archive" else "thread/unarchive", buildJsonObject { put("threadId", id) })
                .onSuccess {
                    // Local app-server also emits one event for each affected child.
                    // Preserve the list refresh for older remote deployments.
                    if (!client.usesRustRuntime() || !withContext(worker) { conversationCatalog.archive(id, archived) }) refreshThreads()
                }
                .onFailure { _toasts.tryEmit("无法${if (archived) "归档" else "取消归档"}聊天：${it.message}") }
        }
    }

    /** Messages of a chat that is not open (export / share from the sidebar). */
    suspend fun loadMessages(id: String): List<ChatMessage> {
        val origin = defaultAccountScope()
        val binding = try { client.captureLocalBinding(id) } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { return emptyList() }
        val res = client.rpc("thread/turns/list", buildJsonObject {
            put("threadId", id); put("limit", 100); put("itemsView", "full"); put("sortDirection", "desc")
        }, binding = binding).getOrNull() ?: return emptyList()
        val t = CodexTranscript(id, application)
        t.loadHistory(res.obj().a("data").orEmpty().mapNotNull { it.obj() }.asReversed(), active = false)
        client.turnsMeta(id, binding).getOrNull()?.let { t.applyMeta(it) }
        if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return emptyList()
        if (binding == null && origin != defaultAccountScope()) return emptyList()
        return t.toChatMessages(id, emptySet(), null)
    }

    // ------------------------------------------------------------------ chat controls

    private fun effortDisplayLabel(effort: String): String = when (effort.lowercase()) {
        "none", "off" -> "关闭"
        "minimal" -> "极低"
        "low" -> "低"
        "medium" -> "中"
        "high" -> "高"
        "xhigh", "max" -> "极高"
        else -> effort
    }

    override fun selectModel(modelId: String) {
        modelSelectionRevision.incrementAndGet()
        val previousEffort = _effort.value
        if (_selectedModelId.value != modelId) {
            _nativeServiceTierChoice.value = null
            persistentRestore = null
            if (isCodexPersistentEffort(previousEffort)) _effort.value = ""
        }
        _selectedModelId.value = modelId
        val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
        if (current == null || current.id !in created) prefs.setModel(modelId)
        syncEfforts()
        val supportedEfforts = _efforts.value
        val activeEffort = _effort.value
        if (previousEffort.isNotBlank() && !isCodexPersistentEffort(previousEffort) && supportedEfforts.isNotEmpty() && previousEffort !in supportedEfforts && activeEffort.isNotBlank() && activeEffort != previousEffort) {
            _toasts.tryEmit(
                "当前模型不支持「${effortDisplayLabel(previousEffort)}」推理档位，已切换为「${effortDisplayLabel(activeEffort)}」"
            )
        }
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
        store.currentConversation.value = conv.copy(modelId = modelId)
    }

    /** Match official TUI catalog/feature/managed-policy constraints; no automatic paid-tier selection. */
    private fun publishNativeServiceTiers(catalog: Map<String, List<NativeServiceTier>>) {
        _nativeServiceTiers.value = catalog
        val choice = _nativeServiceTierChoice.value ?: return
        val options = catalog[choice.modelId]
        if (serviceTierOptions(options).none { it.id == choice.tierId }) {
            if (_nativeServiceTierChoice.compareAndSet(choice, null))
                _toasts.tryEmit("原服务档位已不可用，后续轮次跟随会话设置。")
        }
    }

    private suspend fun readNativeServiceTiers(models: List<JsonObject>, binding: RustCodexRuntime.Binding?): Map<String, List<NativeServiceTier>> {
        val advertised = models.filter { it.a("serviceTiers") != null }
        if (advertised.isEmpty()) return emptyMap()
        val flags = nativeFeatures(binding).getOrNull()?.associate { it.name to it.enabled }
        val policy = client.rpc("configRequirements/read", binding = binding)
        if (policy.isFailure || flags == null) return emptyMap()
        val response = policy.getOrThrow().obj()
        val required = response.o("requirements").o("featureRequirements")
        val fast = flags["fast_mode"] == true && required.str("fast_mode") != "false"
        val ultra = flags["ultrafast_mode"] == true && required.str("ultrafast_mode") != "false" &&
            (response.str("supportsIndependentSpeedModes") == "true" || required.str("fast_mode") != "false")
        return advertised.mapNotNull { model ->
            val id = model.str("id") ?: return@mapNotNull null
            val tiers = model.a("serviceTiers").orEmpty().mapNotNull { item ->
                val raw = item.obj()
                val tier = raw.str("id") ?: return@mapNotNull null
                val allowed = when (tier) { "flex" -> true; "ultrafast" -> ultra; else -> fast }
                if (!allowed || tier == "default") null else NativeServiceTier(tier,
                    if (tier in setOf("fast", "priority")) application.getString(R.string.agent_control_fast) else raw.str("name") ?: tier,
                    if (tier in setOf("fast", "priority")) application.getString(R.string.codex_control_fast_description)
                    else raw.str("description").orEmpty())
            }.distinctBy { it.id }
            id to tiers
        }.toMap()
    }

    /** One explicit manual turn, scoped to this conversation and model. Null follows server defaults. */
    fun selectNativeServiceTier(tier: String?) {
        if (tier == null) {
            _nativeServiceTierChoice.value = null
            return
        }
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
        val model = _selectedModelId.value
        if (serviceTierOptions(_nativeServiceTiers.value[model]).none { it.id == tier }) return
        _nativeServiceTierChoice.value = NativeServiceTierChoice(conv.id, model, tier)
    }

    /** Switches the model of any chat (open or not); applies to its next message. */
    suspend fun switchModelOf(threadId: String, modelId: String): Result<Unit> =
        client.rpc("thread/settings/update", buildJsonObject { put("threadId", threadId); put("model", modelId) }).map { }

    /**
     * Stage a mode change for this focused chat. The normal turn/queue pipeline still sends
     * the native effort value and keeps all existing permission checks.
     */
    fun setPersistentMode(conversationId: String, modelId: String, enabled: Boolean) {
        val current = store.currentConversation.value ?: return
        if (current.id != conversationId || !isFocusedNativeChat(current) || _selectedModelId.value != modelId) return
        val options = CodexPersistentModeOptions(modelEfforts[modelId].orEmpty())
        val nativeEffort = options.persistentEffort ?: return
        val previous = _effort.value
        if (enabled == isCodexPersistentEffort(previous)) return
        val next: String
        if (enabled) {
            persistentRestore = previous.takeIf { it in options.regularEfforts }
                ?.let { PersistentRestore(conversationId, modelId, it) }
            next = nativeEffort
        } else {
            val restored = persistentRestore?.takeIf { it.conversationId == conversationId && it.modelId == modelId }?.effort
            next = options.regularEffort(restored, prefs.effort.value, modelDefaultEffort[modelId]) ?: return
            persistentRestore = null
        }
        effortSelectionRevision.incrementAndGet()
        _effort.value = next
    }

    private fun selectEffort(effort: String) {
        effortSelectionRevision.incrementAndGet()
        _effort.value = effort
        prefs.setEffort(effort)
    }

    /** Reasoning efforts [modelId] supports (empty until the models are loaded). */
    fun effortsOf(modelId: String): List<String> = modelEfforts[modelId].orEmpty()

    /** The effort [modelId] uses by default, null when not known. */
    fun defaultEffortOf(modelId: String): String? = modelDefaultEffort[modelId]?.takeIf { it.isNotBlank() }

    /** Plan mode on / off for the chat's next messages. */
    fun setPlanMode(on: Boolean?) {
        planSelectionRevision.incrementAndGet()
        _planMode.value = on
    }

    /** Apply the actual next-turn settings, without replacing a newer local choice. */
    private fun observeThreadControls(threadId: String, settings: JsonObject?) {
        val model = settings.str("model")?.takeIf { it.isNotBlank() }
        if (model != null) {
            conversationCatalog.update(threadId, updateFocus = false) { it.copy(modelId = model) }
        }
        if (wantedId != threadId || store.currentConversation.value?.id != threadId || settings == null) return
        nativeControlsRevision++
        val submitted = submittedControls
        val followModel = modelSelectionRevision.get() == submitted.first
        if (followModel && model != null) {
            if (_selectedModelId.value != model) _nativeServiceTierChoice.value = null
            _selectedModelId.value = model
            _efforts.value = modelEfforts[model].orEmpty()
            store.currentConversation.updateFocusedConversation(threadId) { it.copy(modelId = model) }
        }
        if (followModel && effortSelectionRevision.get() == submitted.second && settings.containsKey("effort")) {
            _effort.value = settings.str("effort").orEmpty()
        }
        if (planSelectionRevision.get() == submitted.third) {
            when (settings.o("collaborationMode").str("mode")) {
                "plan", "default" -> {
                    _planMode.value = settings.o("collaborationMode").str("mode") == "plan"
                }
            }
        }
    }

    private data class ResolvedCodexTurnControls(
        val params: JsonObject,
        val collaborationMode: JsonObject?
    )

    private suspend fun resolveRustTurnControls(
        mode: String,
        forTurn: Boolean,
        model: String? = null,
        effort: String? = null,
        planMode: Boolean? = null
    ): Result<ResolvedCodexTurnControls> =
        // Native inheritance with no collaboration override has no parameters
        // to translate. Omit them instead of making an empty mapping RPC.
        if (mode == "inherit" && (!forTurn || planMode == null)) {
            Result.success(ResolvedCodexTurnControls(JsonObject(emptyMap()), null))
        } else RustPermissionManager.codexPermissionParams(
            application, mode, forTurn, model, effort, planMode == true
        ).mapCatching { result ->
            ResolvedCodexTurnControls(
                params = Json.parseToJsonElement(result.params.toString()).jsonObject,
                collaborationMode = result.collaborationMode?.let { Json.parseToJsonElement(it.toString()).jsonObject }
            )
        }

    private suspend fun resolveRustPermissionParams(mode: String, forTurn: Boolean): Result<Pair<JsonObject, JsonObject?>> =
        resolveRustTurnControls(mode, forTurn).map { it.params to it.collaborationMode }

    /** Applies to the chat's next message (every turn carries the mode) and to new chats. */
    fun setPermissionMode(mode: String, expectedConversationId: String? = null) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
        if (expectedConversationId != null && conv.id != expectedConversationId) return
        if (mode == "inherit") sessionPermissionChoices.remove(conv.id)
        else if (mode in CodexPreferences.MODES) sessionPermissionChoices[conv.id] = ScopedNativePermission(mode, permissionScope(conv))
        else return
        prefs.setPermissionMode(mode)
        permissionSelectionRevision.incrementAndGet()
        requestedPermission.value = mode
    }

    /** Select only a server-advertised profile; never replace a rejected profile with a weaker sandbox. */
    suspend fun setNativePermissionProfile(id: String, expectedConversationId: String? = null): Result<Unit> = runCatching {
        check(!_isStreaming.value && _queuedMessages.value.isEmpty()) { "请在当前轮次及队列结束后切换权限配置。" }
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
            ?: error("请先打开 Codex 会话。")
        check(expectedConversationId == null || conv.id == expectedConversationId) { "当前会话已切换，请重新选择权限。" }
        val selectionRevision = permissionSelectionRevision.incrementAndGet()
        val validation = conv.id to selectionRevision
        validatingPermission = validation
        try {
            val binding = client.captureLocalBinding(conv.id.takeIf { it in created })
            val scope = permissionScope(conv)
            if (binding != null) check(scope.generation == binding.generation) { "Codex 服务已切换。" }
            val profile = nativePolicy(binding).getOrThrow().profiles?.singleOrNull { it.id == id && it.allowed }
                ?: error("当前服务或工作区未允许此权限配置。")
            val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }
                ?: error("当前会话已切换。")
            check(permissionScope(current) == scope) { "当前会话、工作区或服务已切换，请重新选择。" }
            check(!_isStreaming.value && _queuedMessages.value.isEmpty()) { "请在当前轮次及队列结束后切换权限配置。" }
            check(permissionSelectionRevision.get() == selectionRevision) { "已有更新的权限选择。" }
            val mode = CodexPreferences.nativeMode(profile.id)
            sessionPermissionChoices[conv.id] = ScopedNativePermission(mode, scope)
            prefs.setPermissionMode(mode)
            requestedPermission.value = mode
        } finally {
            if (validatingPermission == validation) validatingPermission = null
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    // ------------------------------------------------------------------ commands, skills

    /** What a "/" command opens in the app instead of being sent (the chat screen handles it). */
    enum class AppCommand { MODEL_PICKER, SETTINGS, MCP, NEW_CHAT, GOAL, BACKGROUND_TERMINALS, SUBAGENTS }

    /** The app action of [text] ("/model", "/status"…), or null when it is not one. */
    fun appCommand(text: String): AppCommand? = when (text.trim().lowercase()) {
        "/model", "/models" -> AppCommand.MODEL_PICKER
        "/status", "/usage", "/limits", "/account", "/login", "/logout" -> AppCommand.SETTINGS
        "/mcp" -> AppCommand.MCP
        "/goal" -> AppCommand.GOAL
        "/agents", "/subagents" -> AppCommand.SUBAGENTS
        "/ps", "/clean" -> AppCommand.BACKGROUND_TERMINALS
        "/new", "/clear" -> AppCommand.NEW_CHAT
        else -> null
    }

    data class NativeGoal(
        val threadId: String, val objective: String, val status: String,
        val tokenBudget: Long?, val tokensUsed: Long, val timeUsedSeconds: Long
    )

    private val _goal = MutableStateFlow<NativeGoal?>(null)
    val goal: StateFlow<NativeGoal?> = _goal.asStateFlow()
    private val goalRevision = java.util.concurrent.atomic.AtomicLong()
    private val _goalLoaded = MutableStateFlow(false)
    val goalLoaded: StateFlow<Boolean> = _goalLoaded.asStateFlow()
    private val _goalBusy = MutableStateFlow(false)
    val goalBusy: StateFlow<Boolean> = _goalBusy.asStateFlow()
    private val _goalError = MutableStateFlow<String?>(null)
    val goalError: StateFlow<String?> = _goalError.asStateFlow()

    private fun parseGoal(raw: JsonObject?): NativeGoal? {
        val id = raw.str("threadId") ?: return null
        val objective = raw.str("objective") ?: return null
        val status = raw.str("status") ?: return null
        return NativeGoal(id, objective, status, raw.long("tokenBudget"),
            raw.long("tokensUsed") ?: return null, raw.long("timeUsedSeconds") ?: return null)
    }

    private fun publishGoal(id: String, value: NativeGoal?) {
        if (attachedId == id && wantedId == id && (value == null || value.threadId == id)) {
            goalRevision.incrementAndGet()
            _goal.value = value
            _goalLoaded.value = true
        }
    }

    private suspend fun readGoal(id: String, binding: RustCodexRuntime.Binding? = null): Result<NativeGoal?> {
        val revision = goalRevision.get()
        return client.rpc("thread/goal/get", buildJsonObject { put("threadId", id) }, timeoutMs = 8_000, binding = binding)
            .mapCatching { response ->
                val envelope = response.obj() ?: error("Invalid Codex goal response")
                val raw = envelope["goal"] ?: error("Missing Codex goal")
                if (raw == JsonNull) null else parseGoal(raw.obj())?.takeIf { it.threadId == id }
                    ?: error("Invalid Codex goal")
            }.onSuccess {
                if (goalRevision.get() == revision) publishGoal(id, it)
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                if (attachedId == id && wantedId == id && goalRevision.get() == revision) {
                    _goalLoaded.value = false
                }
            }
    }

    /** UI and slash commands share native goal operations. No synthetic prompts or retry loop. */
    fun goalAction(argument: String, objective: Boolean = false, tokenBudget: Long? = null, quiet: Boolean = false) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
        runGoalCommand(conv, argument.trim(), objective, tokenBudget, quiet)
    }

    private fun runGoalCommand(
        conv: Conversation, arg: String, forceObjective: Boolean = false,
        initialBudget: Long? = null, quiet: Boolean = false
    ) {
        backendScope.launch(worker) {
            if (wantedId != conv.id || store.currentConversation.value?.id != conv.id || _goalBusy.value) return@launch
            var id = conv.id
            fun fail(message: String) {
                if (wantedId == id) _goalError.value = message
                _toasts.tryEmit(message)
            }
            _goalBusy.value = true
            _goalError.value = null
            try {
                if (_state.value.isBlocking) {
                    fail("Codex 不可用：${_state.value.label}")
                    return@launch
                }
                val op = arg.substringBefore(' ').lowercase()
                val isStatus = !forceObjective && (arg.isBlank() || arg.equals("status", ignoreCase = true))
                val isPause = !forceObjective && arg.equals("pause", ignoreCase = true)
                val isResume = !forceObjective && arg.equals("resume", ignoreCase = true)
                val isClear = !forceObjective && arg.equals("clear", ignoreCase = true)
                val isBudget = !forceObjective && op == "budget"
                val budget = if (isBudget) arg.substringAfter(' ', "").trim().toLongOrNull() else initialBudget
                if ((isBudget && budget == null) || (budget != null && budget <= 0)) {
                    fail("用法：/goal budget <正整数 Token>")
                    return@launch
                }
                val isObjective = !isStatus && !isPause && !isResume && !isClear && !isBudget
                if (isObjective && arg.isBlank()) { fail("请输入目标"); return@launch }
                val binding = if (id in created) client.captureLocalBinding(id) else client.bindForNewSession(id)
                if (id !in created) {
                    if (!isObjective) {
                        if (isStatus) publishGoal(id, null)
                        if (!quiet) _toasts.tryEmit("当前聊天没有目标。使用 /goal 目标 创建。")
                        return@launch
                    }
                    if (attachedId != id) switchTo(id)
                    id = createThread(conv, binding) ?: return@launch
                }
                if (wantedId != id || store.currentConversation.value?.id != id) return@launch
                if (isStatus) {
                    readGoal(id, binding).onSuccess { goal ->
                        if (!quiet) _toasts.tryEmit(if (goal == null) "当前聊天没有目标" else
                            "${goal.status} · ${goal.tokensUsed}/${goal.tokenBudget ?: "不限"} Token · ${goal.timeUsedSeconds}s · ${goal.objective}")
                    }.onFailure { fail("无法读取 Codex Goal：${it.message}") }
                    return@launch
                }
                if (isClear) {
                    val revision = goalRevision.get()
                    client.rpc("thread/goal/clear", buildJsonObject { put("threadId", id); put("origin", "user") }, binding = binding)
                        .mapCatching { it.obj().str("cleared")?.toBooleanStrictOrNull() ?: error("Invalid clear response") }
                        .onSuccess { cleared ->
                            if (cleared && goalRevision.get() == revision) publishGoal(id, null)
                            readGoal(id, binding).onSuccess { remaining ->
                                if (remaining == null) _toasts.tryEmit(if (cleared) "目标已清除" else "当前没有可清除的目标")
                                else fail("目标仍存在，请检查当前状态。")
                            }.onFailure { fail("清除结果尚未确认，请刷新：${it.message}") }
                        }.onFailure { fail("无法清除目标：${it.message}") }
                    return@launch
                }
                if (isObjective || isResume) sentTo.add(id)
                val revision = goalRevision.get()
                client.rpc("thread/goal/set", buildJsonObject {
                    put("threadId", id)
                    put("origin", "user")
                    if (isObjective) put("objective", arg)
                    if (isObjective || isResume) put("status", "active")
                    if (isPause) put("status", "paused")
                    if (budget != null) put("tokenBudget", budget)
                }, binding = binding).mapCatching { result ->
                    parseGoal(result.obj().o("goal"))?.takeIf { it.threadId == id } ?: error("Invalid Codex goal response")
                }.onSuccess {
                    if (goalRevision.get() == revision) publishGoal(id, it)
                    _toasts.tryEmit("Goal · ${it.status} · ${it.tokensUsed}/${it.tokenBudget ?: "不限"} Token")
                }.onFailure { fail("无法更新目标：${it.message}") }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(error.message ?: "Codex Goal 操作未确认，请刷新。")
            } finally { _goalBusy.value = false }
        }
    }

    data class NativeHook(
        val key: String, val event: String, val handlerType: String, val handler: String?,
        val source: String, val sourcePath: String, val cwd: String, val matcher: String?,
        val timeoutSec: Long?, val enabled: Boolean?, val managed: Boolean,
        val trustStatus: String, val currentHash: String?
    )

    data class NativeHooks(val hooks: List<NativeHook>, val diagnostics: List<String>)

    /** Inspect configured hooks without executing any or granting trust. */
    suspend fun nativeHooks(binding: RustCodexRuntime.Binding? = null): Result<NativeHooks> = runCatching {
        val cwd = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.let { executionDirectory(it) }
            ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        val response = client.rpc("hooks/list", buildJsonObject {
            cwd?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
        }, binding = binding).getOrThrow()
        val entries = response.obj().a("data") ?: error("Invalid Codex hooks inventory")
        val hooks = mutableListOf<NativeHook>()
        val diagnostics = mutableListOf<String>()
        for (entry in entries.mapNotNull { it.obj() }) {
            val directory = entry.str("cwd").orEmpty()
            entry.a("warnings").orEmpty().forEach { warning -> diagnostics.add(warning.toString()) }
            entry.a("errors").orEmpty().mapNotNull { it.obj() }.forEach {
                diagnostics.add(listOfNotNull(it.str("path"), it.str("message")).joinToString(": "))
            }
            for (hook in entry.a("hooks").orEmpty().mapNotNull { it.obj() }) {
                val key = hook.str("key") ?: continue
                val type = hook.str("handlerType").orEmpty()
                val handler = when (type) {
                    "command" -> hook.str("command")
                    "mcpTool" -> listOfNotNull(hook.str("server"), hook.str("tool")).joinToString(" / ")
                    else -> null
                }
                hooks.add(NativeHook(key, hook.str("eventName").orEmpty(), type, handler,
                    hook.str("source").orEmpty(), hook.str("sourcePath").orEmpty(), directory,
                    hook.str("matcher"), hook.long("timeoutSec"), hook.str("enabled")?.toBooleanStrictOrNull(),
                    hook.str("isManaged") != "false", hook.str("trustStatus").orEmpty(), hook.str("currentHash")))
            }
        }
        NativeHooks(hooks.distinctBy { it.cwd to it.key }, diagnostics)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Match official TUI hooks_rpc.rs: merge only the selected hook state, preserving all others. */
    private suspend fun writeNativeHookState(hook: NativeHook, field: String, value: JsonElement): Result<Unit> = runCatching {
        val binding = client.captureLocalBinding()
        val current = nativeHooks(binding).getOrThrow().hooks.singleOrNull { it.cwd == hook.cwd && it.key == hook.key }
            ?: error("Hook is no longer present in the selected workspace.")
        check(!current.managed && current.currentHash == hook.currentHash && !current.currentHash.isNullOrBlank()) {
            "Hook has changed or is managed; refresh and review it again."
        }
        client.rpc("config/batchWrite", buildJsonObject {
            put("edits", buildJsonArray {
                add(buildJsonObject {
                    put("keyPath", "hooks.state")
                    put("value", buildJsonObject {
                        put(current.key, buildJsonObject { put(field, value) })
                    })
                    put("mergeStrategy", "upsert")
                })
            })
            put("reloadUserConfig", true)
        }, binding = binding).getOrThrow()
        Unit
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun setNativeHookEnabled(hook: NativeHook, enabled: Boolean): Result<Unit> =
        writeNativeHookState(hook, "enabled", JsonPrimitive(enabled))

    // Only reviewed, inspectable non-plugin command hooks can be trusted in this UI.
    // Other handler types and plugin content review remain available in official TUI.
    suspend fun trustNativeHook(hook: NativeHook): Result<Unit> {
        val hash = hook.currentHash
        if (hook.managed || hook.source == "plugin" || hook.handlerType != "command" ||
            hook.handler.isNullOrBlank() || hash.isNullOrBlank() ||
            hook.trustStatus !in setOf("untrusted", "modified")) {
            return Result.failure(IllegalArgumentException("Hook requires review in the official TUI."))
        }
        return writeNativeHookState(hook, "trusted_hash", JsonPrimitive(hash))
    }

    data class NativeFeature(
        val name: String, val stage: String, val title: String, val description: String,
        val enabled: Boolean, val defaultEnabled: Boolean
    )
    data class NativeFeatureWrite(val features: List<NativeFeature>, val overridden: Boolean)

    /** Server-advertised feature inventory, scoped to the server's defaults for new threads. */
    suspend fun nativeFeatures(binding: RustCodexRuntime.Binding? = null, settingsTarget: String? = null): Result<List<NativeFeature>> = runCatching {
        val pinned = if (settingsTarget != null) mcpBinding(null, settingsTarget) else binding ?: client.captureLocalBinding()
        val result = linkedMapOf<String, NativeFeature>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(10) {
            val response = client.rpc("experimentalFeature/list", buildJsonObject {
                put("limit", 100)
                cursor?.let { put("cursor", it) }
            }, binding = pinned).getOrThrow()
            val page = response.obj().a("data") ?: error("Invalid Codex features response")
            check(page.size <= 100) { "Unexpected feature page size" }
            for (entry in page.mapNotNull { it.obj() }) {
                val name = entry.str("name") ?: continue
                val enabled = entry.str("enabled")?.toBooleanStrictOrNull() ?: continue
                val defaultEnabled = entry.str("defaultEnabled")?.toBooleanStrictOrNull() ?: continue
                result[name] = NativeFeature(name, entry.str("stage").orEmpty(),
                    entry.str("displayName") ?: name, entry.str("description").orEmpty(), enabled, defaultEnabled)
            }
            val next = response.obj().str("nextCursor")
            if (next.isNullOrBlank() || next == "null") return@runCatching result.values.toList()
            check(seen.add(next)) { "Repeated feature pagination cursor" }
            cursor = next
        }
        error("Feature discovery exceeded 10 pages")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Persist only advertised beta features using the official TUI's config write/readback contract. */
    suspend fun setNativeFeature(name: String, enabled: Boolean, settingsTarget: String = mcpSettingsTarget()): Result<NativeFeatureWrite> = runCatching {
        val binding = mcpBinding(null, settingsTarget)
        val feature = nativeFeatures(binding).getOrThrow().singleOrNull { it.name == name && it.stage == "beta" }
            ?: error("This feature is no longer advertised as beta.")
        val value = if (enabled || feature.defaultEnabled || name == "daemon_auto_start") JsonPrimitive(enabled) else JsonNull
        val response = client.rpc("config/batchWrite", buildJsonObject {
            put("edits", buildJsonArray {
                add(buildJsonObject {
                    put("keyPath", "features." + JsonPrimitive(name).toString())
                    put("value", value)
                    put("mergeStrategy", "replace")
                })
            })
            put("reloadUserConfig", true)
        }, binding = binding).getOrThrow()
        val status = response.obj().str("status")
        check(status == "ok" || status == "okOverridden") { "Unknown config write outcome; refresh before retrying." }
        val features = nativeFeatures(binding).getOrThrow()
        if (name in setOf("fast_mode", "ultrafast_mode")) {
            publishNativeServiceTiers(emptyMap())
            refreshModels()
        }
        NativeFeatureWrite(features, status == "okOverridden" ||
            features.none { it.name == name && it.enabled == enabled })
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    data class NativePermissionProfile(val id: String, val description: String?, val allowed: Boolean)
    data class NativePolicy(
        val profiles: List<NativePermissionProfile>?,
        val restrictions: Map<String, String>,
        val featureRequirements: Map<String, Boolean>,
        val diagnostics: List<String>
    )

    /** The native policy is the single source for quick and detailed permission catalogues. */
    suspend fun resolvePermissionCatalog(
        policy: NativePolicy, mode: String = permissionMode.value,
        needsReview: Boolean = nativePermissionNeedsReview(),
    ): RustPermissionManager.CatalogResult? {
        val ctx = org.json.JSONObject().put("currentMode", mode).put("needsReview", needsReview)
            .put("diagnostics", org.json.JSONArray(policy.diagnostics))
            .put("restrictions", org.json.JSONObject().apply { policy.restrictions.forEach { (k, v) -> put(k, v) } })
            .apply {
                policy.profiles?.let { profiles ->
                    put("profiles", org.json.JSONArray().apply {
                        profiles.forEach { profile ->
                            put(org.json.JSONObject().put("id", profile.id).put("allowed", profile.allowed)
                                .apply { profile.description?.let { put("description", it) } })
                        }
                    })
                }
            }
        return try {
            RustPermissionManager.catalog(source = "codex", codexContext = ctx)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
    }

    /** Read effective policy; expose only safe, relevant fields, never provider credentials/config dumps. */
    suspend fun nativePolicy(binding: RustCodexRuntime.Binding? = null, settingsTarget: String? = null): Result<NativePolicy> = runCatching {
        val conversation = if (settingsTarget == null) store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !it.paseo && it.acpProvider == null } else null
        val pinned = if (settingsTarget != null) mcpBinding(null, settingsTarget) else binding ?: client.captureLocalBinding(conversation?.id?.takeIf { it in created })
        val cwd = conversation?.let { executionDirectory(it) }
        val diagnostics = mutableListOf<String>()
        val restrictions = linkedMapOf<String, String>()
        val featureRequirements = linkedMapOf<String, Boolean>()
        val response = client.rpc("configRequirements/read", buildJsonObject {}, binding = pinned)
        response.onSuccess { raw ->
            val requirements = raw.obj().o("requirements")
            listOf("allowedApprovalPolicies", "allowedSandboxModes", "allowedPermissionProfiles",
                "defaultPermissions", "allowManagedHooksOnly", "allowRemoteControl",
                "allowLoginShell", "allowedWebSearchModes", "allowBrowserAndComputerUse").forEach { key ->
                requirements?.get(key)?.takeUnless { it == JsonNull }?.let { restrictions[key] = it.toString() }
            }
            requirements?.o("featureRequirements")?.forEach { (key, value) ->
                (value as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { featureRequirements[key] = it }
            }
        }.onFailure { diagnostics.add("configRequirements/read: " + it.message) }
        val profiles = runCatching {
            val values = linkedMapOf<String, NativePermissionProfile>()
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            repeat(10) {
                val raw = client.rpc("permissionProfile/list", buildJsonObject {
                    put("limit", 100)
                    cwd?.let { put("cwd", it) }
                    cursor?.let { put("cursor", it) }
                }, binding = pinned).getOrThrow()
                val page = raw.obj().a("data") ?: error("Invalid permission profile response")
                check(page.size <= 100)
                for (item in page.mapNotNull { it.obj() }) {
                    val id = item.str("id") ?: continue
                    val allowed = item.str("allowed")?.toBooleanStrictOrNull() ?: continue
                    values[id] = NativePermissionProfile(id, item.str("description"), allowed)
                }
                val next = raw.obj().str("nextCursor")
                if (next.isNullOrBlank() || next == "null") return@runCatching values.values.toList()
                check(seen.add(next)) { "Repeated permission profile cursor" }
                cursor = next
            }
            error("Permission profile discovery exceeded 10 pages")
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            diagnostics.add("permissionProfile/list: " + it.message)
        }.getOrNull()
        NativePolicy(profiles, restrictions, featureRequirements, diagnostics)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    data class NativeRemoteStatus(val status: String, val serverName: String, val environmentId: String?)
    data class NativeRemoteClient(val id: String, val name: String, val device: String?, val platform: String?, val lastSeen: Long?)

    // Pairing artifacts are short-lived secrets: do not use a data class or persist/log them.
    class NativeRemotePairing internal constructor(
        val manualCode: String, val environmentId: String, val expiresAt: Long
    )

    private fun parseNativeRemoteStatus(raw: JsonElement): NativeRemoteStatus {
        val status = raw.obj().str("status") ?: error("Invalid remote control status")
        return NativeRemoteStatus(status, raw.obj().str("serverName").orEmpty(), raw.obj().str("environmentId"))
    }

    suspend fun nativeRemoteStatus(binding: RustCodexRuntime.Binding? = null): Result<NativeRemoteStatus> =
        client.rpc("remoteControl/status/read", binding = binding).mapCatching { parseNativeRemoteStatus(it) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Explicit host-side control only; never enable on connection or app launch. */
    suspend fun setNativeRemoteEnabled(enabled: Boolean): Result<NativeRemoteStatus> =
        client.rpc(if (enabled) "remoteControl/enable" else "remoteControl/disable",
            buildJsonObject { put("ephemeral", false) })
            .mapCatching { parseNativeRemoteStatus(it) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun nativeRemotePairing(): Result<NativeRemotePairing> = runCatching {
        val binding = client.captureLocalBinding()
        val status = nativeRemoteStatus(binding).getOrThrow()
        check(status.status == "connected" && !status.environmentId.isNullOrBlank()) { "Remote control is not connected." }
        val raw = client.rpc("remoteControl/pairing/start", buildJsonObject { put("manualCode", true) }, binding = binding).getOrThrow().obj()
        val id = raw.str("environmentId") ?: error("Missing pairing environment")
        check(id == status.environmentId) { "Remote environment changed. Refresh and retry." }
        val code = raw.str("manualPairingCode")?.takeIf { it.isNotBlank() } ?: error("No manual pairing code returned.")
        val expires = raw.long("expiresAt") ?: error("Missing pairing expiration")
        check(expires > System.currentTimeMillis() / 1000) { "Pairing code has expired." }
        NativeRemotePairing(code, id, expires)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun nativeRemotePairingClaimed(pairing: NativeRemotePairing): Result<Boolean> = runCatching {
        check(pairing.expiresAt > System.currentTimeMillis() / 1000) { "Pairing code has expired." }
        val binding = client.captureLocalBinding()
        val status = nativeRemoteStatus(binding).getOrThrow()
        check(status.status == "connected" && status.environmentId == pairing.environmentId) { "Remote environment changed." }
        client.rpc("remoteControl/pairing/status", buildJsonObject {
            put("manualPairingCode", pairing.manualCode)
        }, binding = binding).getOrThrow().obj().str("claimed")?.toBooleanStrictOrNull() ?: error("Invalid pairing status")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun nativeRemoteClients(environmentId: String): Result<List<NativeRemoteClient>> = runCatching {
        val binding = client.captureLocalBinding()
        val status = nativeRemoteStatus(binding).getOrThrow()
        check(status.status == "connected" && status.environmentId == environmentId) { "Remote environment changed." }
        val devices = linkedMapOf<String, NativeRemoteClient>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(10) {
            val raw = client.rpc("remoteControl/client/list", buildJsonObject {
                put("environmentId", environmentId)
                put("limit", 100)
                cursor?.let { put("cursor", it) }
            }, binding = binding).getOrThrow().obj()
            val page = raw.a("data") ?: error("Invalid remote device list")
            check(page.size <= 100) { "Unexpected remote device page size" }
            for (entry in page.mapNotNull { it.obj() }) {
                val id = entry.str("clientId") ?: continue
                devices[id] = NativeRemoteClient(id, entry.str("displayName") ?: id,
                    entry.str("deviceModel") ?: entry.str("deviceType"), entry.str("platform"), entry.long("lastSeenAt"))
            }
            val next = raw.str("nextCursor")
            if (next.isNullOrBlank() || next == "null") return@runCatching devices.values.toList()
            check(seen.add(next)) { "Repeated device pagination cursor" }
            cursor = next
        }
        error("Device discovery exceeded 10 pages")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun revokeNativeRemoteClient(environmentId: String, clientId: String): Result<Unit> = runCatching {
        val binding = client.captureLocalBinding()
        val status = nativeRemoteStatus(binding).getOrThrow()
        check(status.status == "connected" && status.environmentId == environmentId) { "Remote environment changed." }
        client.rpc("remoteControl/client/revoke", buildJsonObject {
            put("environmentId", environmentId)
            put("clientId", clientId)
        }, binding = binding).getOrThrow()
        Unit
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    data class NativeBackgroundTerminal(
        val itemId: String, val processId: String, val command: String, val cwd: String,
        val osPid: Long?, val cpuPercent: Double?, val rssKb: Long?,
        internal val generation: Long? = null
    )

    private fun requireCurrentCodexThread(threadId: String) {
        val current = store.currentConversation.value
        check(current?.agent == AgentKind.CODEX && current.id == threadId && wantedId == threadId) {
            "当前 Codex 会话已切换，请重新打开管理面板。"
        }
    }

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
    suspend fun promptInputSections(target: String? = null): Result<List<PromptSection>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val runtime = ai.antigem.data.local.RuntimeEnvironments.current(application)
                val exe = ai.antigem.data.local.RuntimeEnvironments.resolveManagedCli(runtime, "codex")
                    ?: runtime.resolveExecutable("codex", runtime.homePath)
                val dir = target?.takeIf { it.startsWith("/") && java.io.File(it).isDirectory }
                    ?: runtime.homePath
                val res = runtime.executeArgv(
                    listOf(exe, "debug", "prompt-input"),
                    timeoutSeconds = 90,
                    workingDir = dir,
                )
                if (res.exitCode != 0) {
                    error(res.output.trim().takeLast(400).ifBlank { "无法读取 Codex 内置指令" })
                }
                parsePromptSections(res.output)
            }
        }

    private fun parsePromptSections(raw: String): List<PromptSection> {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        require(start >= 0 && end > start) { "Codex 未返回可解析的指令内容" }
        val array = org.json.JSONArray(raw.substring(start, end + 1))
        val sections = ArrayList<PromptSection>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optString("type") != "message") continue
            val content = item.opt("content")
            val text = when (content) {
                is String -> content
                is org.json.JSONArray -> (0 until content.length()).mapNotNull { i ->
                    content.optJSONObject(i)?.optString("text")?.takeIf { part -> part.isNotBlank() }
                }.joinToString("\n")
                else -> ""
            }
            if (text.isNotBlank()) {
                sections += PromptSection(item.optString("role").ifBlank { "developer" }, text)
            }
        }
        return sections
    }

    /**
     * Replaces Codex's compiled-in base instructions with [text] by writing a managed file and
     * pointing `model_instructions_file` at it. Passing null clears the override so the
     * built-in prompt comes back.
     */
    suspend fun writeModelInstructions(
        text: String?,
        target: String = mcpSettingsTarget(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = nativeInstructionSettings(target).getOrThrow()
            if (text == null) {
                writeNativeInstruction(settings, "model_instructions_file", null).getOrThrow()
                return@runCatching
            }
            val runtime = ai.antigem.data.local.RuntimeEnvironments.current(application)
            val dir = runtime.homePath.trimEnd('/') + "/.codex"
            val mkdir = runtime.executeArgv(listOf("mkdir", "-p", dir), timeoutSeconds = 20)
            check(mkdir.exitCode == 0) { "无法创建指令目录：${mkdir.output.take(200)}" }
            val path = "$dir/agclio-model-instructions.md"
            if (text.isEmpty()) {
                val truncate = runtime.executeArgv(listOf("sh", "-c", ": > \"$path\""), timeoutSeconds = 20)
                check(truncate.exitCode == 0) { "无法清空指令文件" }
            } else {
                val bytes = text.toByteArray(Charsets.UTF_8)
                var first = true
                var offset = 0
                while (offset < bytes.size) {
                    val end = minOf(offset + 12_000, bytes.size)
                    val command = if (first) "cat > \"$path\"" else "cat >> \"$path\""
                    val written = runtime.executeArgvWithInput(
                        listOf("sh", "-c", command),
                        bytes.copyOfRange(offset, end),
                        timeoutSeconds = 30,
                    )
                    check(written.exitCode == 0) { "写入指令文件失败：${written.output.take(200)}" }
                    first = false
                    offset = end
                }
            }
            writeNativeInstruction(settings, "model_instructions_file", path).getOrThrow()
        }
    }

    // The documented Codex config keys, not an independent prompt store.
    private val nativeInstructionKeys = linkedMapOf(
        "developer_instructions" to false,
        "model_instructions_file" to false,
        "experimental_compact_prompt_file" to false,
        "include_environment_context" to true,
        "include_environment_context_time" to true,
        "include_permissions_instructions" to true,
        "include_apps_instructions" to true,
        "include_collaboration_mode_instructions" to true
    )

    private suspend fun readInstructionSettings(binding: RustCodexRuntime.Binding?, target: String): NativeInstructionSettings {
        checkMcpSettingsBinding(binding, target)
        val response = client.rpc("config/read", buildJsonObject { put("includeLayers", true) },
            timeoutMs = 10_000, binding = binding).getOrThrow().obj() ?: error("Invalid config response")
        val config = response["config"] as? JsonObject ?: error("Missing effective config")
        val layers = response.a("layers")?.mapNotNull { it.obj() }.orEmpty()
        val user = layers.singleOrNull { layer ->
            val name = layer.o("name") ?: return@singleOrNull false
            name.str("type") == "user" && (name["profile"] == null || name["profile"] == JsonNull) &&
                layer.str("disabledReason").isNullOrBlank()
        } ?: error("当前服务未返回可确认的用户配置层。")
        val file = user.o("name").str("file")?.takeIf { it.startsWith("/") } ?: error("Invalid user config path")
        val version = user.str("version")?.takeIf { it.isNotBlank() } ?: error("Missing config version")
        val userConfig = user["config"] as? JsonObject ?: error("Missing user config")
        fun value(raw: JsonElement?, flag: Boolean): String? {
            if (raw == null || raw == JsonNull) return null
            val primitive = raw as? JsonPrimitive ?: return null
            return if (flag) primitive.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()?.toString()
                else primitive.takeIf { it.isString }?.content
        }
        val fields = nativeInstructionKeys.map { (key, flag) ->
            // A missing boolean is unknown, never silently displayed as off.
            val effective = value(config[key], flag)
            val own = value(userConfig[key], flag)
            NativeInstructionField(key, flag, if (flag) effective != null || own != null
                else config.containsKey(key) || userConfig.containsKey(key), effective, own)
        }
        checkMcpSettingsBinding(binding, target)
        return NativeInstructionSettings(fields, file, version, binding?.generation, target)
    }

    suspend fun nativeInstructionSettings(target: String = mcpSettingsTarget()): Result<NativeInstructionSettings> = runCatching {
        readInstructionSettings(mcpBinding(null, target), target)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun writeNativeInstruction(expected: NativeInstructionSettings, key: String, value: String?):
        Result<NativeInstructionWrite> = runCatching {
        val flag = nativeInstructionKeys[key] ?: error("Unknown native instruction setting")
        val binding = mcpBinding(null, expected.settingsTarget)
        check(binding?.generation == expected.generation) { "Codex 服务已切换，请重新读取。" }
        val current = readInstructionSettings(binding, expected.settingsTarget)
        check(current == expected) { "原生配置已变化，请重新读取。" }
        val field = current.fields.single { it.key == key }
        check(!flag || field.reported) { "此版本未返回该开关的原生状态。" }
        val wireValue: JsonElement = if (value == null) JsonNull else if (flag)
            JsonPrimitive(value.toBooleanStrict()) else JsonPrimitive(value)
        val response = client.rpc("config/batchWrite", buildJsonObject {
            put("filePath", current.configFile)
            put("expectedVersion", current.version)
            put("reloadUserConfig", true)
            put("edits", buildJsonArray {
                add(buildJsonObject {
                    put("keyPath", key)
                    put("value", wireValue)
                    put("mergeStrategy", "replace")
                })
            })
        }, timeoutMs = 10_000, binding = binding).getOrThrow().obj()
        val status = response.str("status")
        check(status == "ok" || status == "okOverridden") { "配置写入结果未知，请重新读取。" }
        val after = readInstructionSettings(binding, expected.settingsTarget)
        val updated = after.fields.single { it.key == key }
        check(updated.userValue == value) { "原生用户配置未确认写入，请重新读取。" }
        NativeInstructionWrite(after, status == "okOverridden" || (value != null && updated.effective != value))
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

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

    private suspend fun memoryAccount(binding: RustCodexRuntime.Binding): CodexAccount? {
        val response = client.rpc("account/read", buildJsonObject { put("refreshToken", false) },
            binding = binding).getOrThrow().obj() ?: error("Invalid Codex account response")
        return response.o("account")?.let { CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType")) }
    }

    private suspend fun verifyMemoryBinding(binding: RustCodexRuntime.Binding, expectedAccount: CodexAccount?) {
        check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
            RustCodexRuntime.isActiveBinding(application, binding) &&
            memoryAccount(binding) == expectedAccount &&
            RustCodexRuntime.isActiveBinding(application, binding)) {
            "Codex 账号或服务已切换，请重新读取。"
        }
    }

    private suspend fun readMemorySettings(binding: RustCodexRuntime.Binding): NativeMemorySettings {
        val expectedAccount = memoryAccount(binding)
        verifyMemoryBinding(binding, expectedAccount)
        val response = client.rpc("config/read", buildJsonObject { put("includeLayers", true) },
            timeoutMs = 10_000, binding = binding).getOrThrow().obj() ?: error("Invalid config response")
        val config = response["config"] as? JsonObject ?: error("Missing effective config")
        val memory = config["memories"] as? JsonObject
        val feature = nativeFeatures(binding).getOrThrow().singleOrNull { it.name == "memories" }
        check(memory != null || feature != null) { "当前 Codex 未声明原生记忆配置能力。" }
        val user = response.a("layers")?.mapNotNull { it.obj() }?.singleOrNull { layer ->
            val name = layer.o("name") ?: return@singleOrNull false
            name.str("type") == "user" && (name["profile"] == null || name["profile"] == JsonNull) &&
                layer.str("disabledReason").isNullOrBlank()
        } ?: error("当前服务未返回可确认的用户配置层。")
        val file = user.o("name").str("file")?.takeIf { it.startsWith("/") } ?: error("Invalid user config path")
        val version = user.str("version")?.takeIf { it.isNotBlank() } ?: error("Missing config version")
        fun flag(key: String): Boolean? {
            val value = memory?.get(key) ?: return null
            if (value == JsonNull) return null
            return (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()
                ?: error("Invalid memory config flag")
        }
        verifyMemoryBinding(binding, expectedAccount)
        return NativeMemorySettings(flag("use_memories"), flag("generate_memories"), feature?.enabled,
            file, version, binding.generation, expectedAccount)
    }

    suspend fun nativeMemorySettings(): Result<NativeMemorySettings> = runCatching {
        val binding = requireNotNull(client.captureLocalBinding()) { "原生记忆设置需要本地 Codex 服务。" }
        readMemorySettings(binding)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Same official config edit keys as /memories; change only the explicitly selected flag. */
    suspend fun setNativeMemorySetting(expected: NativeMemorySettings, generate: Boolean, enabled: Boolean):
        Result<NativeMemorySettingsWrite> = runCatching {
        val binding = requireNotNull(client.captureLocalBinding()) { "原生记忆设置需要本地 Codex 服务。" }
        check(binding.generation == expected.generation) { "Codex 服务已切换，请重新读取。" }
        verifyMemoryBinding(binding, expected.account)
        val current = readMemorySettings(binding)
        check(current == expected) { "原生记忆配置已变化，请重新读取。" }
        val response = client.rpc("config/batchWrite", buildJsonObject {
            put("filePath", expected.configFile)
            put("expectedVersion", expected.version)
            put("reloadUserConfig", true)
            put("edits", buildJsonArray {
                add(buildJsonObject {
                    put("keyPath", if (generate) "memories.generate_memories" else "memories.use_memories")
                    put("value", enabled)
                    put("mergeStrategy", "replace")
                })
            })
        }, timeoutMs = 10_000, binding = binding).getOrThrow().obj()
        val status = response.str("status")
        check(status == "ok" || status == "okOverridden") { "配置写入结果未知，请重新读取。" }
        verifyMemoryBinding(binding, expected.account)
        val after = readMemorySettings(binding)
        NativeMemorySettingsWrite(after, status == "okOverridden" ||
            (if (generate) after.generateMemories else after.useMemories) != enabled)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Explicitly reviewed excerpts are global passive notes, not inferred project knowledge. */
    suspend fun shareNativeMemoryExcerpt(expected: NativeMemorySummary, excerpt: String): Result<Boolean> = runCatching {
        val memory = ai.antigem.data.memory.MemoryBridgeClient
        val text = excerpt.trim()
        require(text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size <= 32 * 1024 &&
            expected.summary?.contains(text) == true) { "请选择原始摘要中的非空片段（最多 32 KiB）。" }
        val binding = requireNotNull(client.captureLocalBinding(expected.threadId))
        // The public store now supports explicit runtime and HOME identity.
        // Keep both the native summary and the import pinned to that store.
        val storage = ai.antigem.data.local.RustPublicServices.memoryScope(binding.runtime.id)
        check(expected.account != null && !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
            storage == expected.storageScope &&
            ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(storage)) {
            "此会话所属的公共记忆存储已变化或不可用，请重新读取。"
        }
        val fresh = nativeMemorySummary().getOrThrow()
        check(fresh == expected) { "原生摘要或会话已变化，请重新读取并确认。" }
        val notes = memory.list(expected.storageScope).getOrThrow().second
        check(binding.generation == expected.generation &&
            ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(expected.storageScope))
        verifyMemoryBinding(binding, expected.account)
        requireCurrentCodexThread(expected.threadId)
        val origin = ai.antigem.data.memory.NativeMemoryOrigin.capture(
            "codex", "summary", expected.threadId, checkNotNull(expected.summary), text)
        if (origin.alreadyImported(notes, null)) return@runCatching false
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val saved = memory.save(id = null, file = "codex-memory-" + hash.take(24) + ".md",
            scope = "global", project = null, mode = "passive",
            description = "Codex 原生记忆摘要 · 已审核片段 · 会话 ${expected.threadId}",
            text = text, storageScope = expected.storageScope,
            origin = origin).getOrThrow()
        check(!saved.isProject && !saved.isAlways && saved.text.trim() == text) { "公共记忆保存结果异常，请核对。" }
        ai.antigem.data.memory.AgentMemory.changed()
        true
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Read the official experimental API only. Never create or resume a thread just to inspect memory. */
    suspend fun nativeMemoryStatus(): Result<NativeMemoryStatus> = runCatching {
        val binding = requireNotNull(client.captureLocalBinding()) { "原生记忆查询需要本地 Codex 服务。" }
        val accountBefore = memoryAccount(binding)
        verifyMemoryBinding(binding, accountBefore)
        val response = client.rpc("memory/status", buildJsonObject {}, timeoutMs = 10_000, binding = binding).getOrThrow()
        verifyMemoryBinding(binding, accountBefore)
        val raw = response.obj() ?: error("Invalid memory status response")
        val count = raw.long("v2ConsolidatedThreads")?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
            ?: error("Invalid consolidated thread count")
        val ready = raw.str("v2Ready")?.toBooleanStrictOrNull() ?: error("Invalid memory readiness")
        NativeMemoryStatus(count.toInt(), ready)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun nativeMemorySummary(): Result<NativeMemorySummary> = runCatching {
        val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !it.paseo }?.id
            ?: error("请先打开一个本地 Codex 会话。")
        requireCurrentCodexThread(id)
        check(attachedId == id && id in created) { "请先连接当前原生会话。" }
        val binding = requireNotNull(client.captureLocalBinding(id)) { "原生记忆查询需要本地 Codex 服务。" }
        val accountBefore = memoryAccount(binding)
        val storageScope = ai.antigem.data.local.RustPublicServices.memoryScope(binding.runtime.id)
        verifyMemoryBinding(binding, accountBefore)
        val response = client.rpc("thread/memory/read", buildJsonObject { put("threadId", id) },
            timeoutMs = 10_000, binding = binding).getOrThrow()
        requireCurrentCodexThread(id)
        verifyMemoryBinding(binding, accountBefore)
        check(attachedId == id && ai.antigem.data.local.RustPublicServices.memoryScope(binding.runtime.id) == storageScope) {
            "Codex 会话或公共记忆环境已切换，请重新查询。"
        }
        val raw = response.obj() ?: error("Invalid memory summary response")
        val value = raw["summary"] ?: error("Missing memory summary")
        val summary = if (value == JsonNull) null else (value as? JsonPrimitive)
            ?.takeIf { it.isString }?.content ?: error("Invalid memory summary")
        NativeMemorySummary(id, summary, binding.generation, accountBefore, storageScope)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    private suspend fun existingBackgroundTerminalBinding(threadId: String): RustCodexRuntime.Binding? =
        if (!client.usesRustRuntime()) null else
            checkNotNull(RustCodexRuntime.existingBinding(application, checkNotNull(client.runtimeIdForThread(threadId)) {
                "无法确认 Codex 会话所属运行环境。"
            })) { "当前 Codex 实例未连接，无法查询后台终端。" }

    /** Native thread-owned background sessions only; do not resume stored history merely to list processes. */
    suspend fun nativeBackgroundTerminals(threadId: String, binding: RustCodexRuntime.Binding? = null): Result<List<NativeBackgroundTerminal>> = runCatching {
        requireCurrentCodexThread(threadId)
        if (threadId !in created) return@runCatching emptyList()
        val pinned = binding ?: existingBackgroundTerminalBinding(threadId)
        val values = linkedMapOf<String, NativeBackgroundTerminal>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(10) {
            val response = client.rpc("thread/backgroundTerminals/list", buildJsonObject {
                put("threadId", threadId)
                put("limit", 100)
                cursor?.let { put("cursor", it) }
            }, binding = pinned).getOrThrow().obj()
            requireCurrentCodexThread(threadId)
            val page = response.a("data") ?: error("Invalid background terminal response")
            check(page.size <= 100)
            for (entry in page.mapNotNull { it.obj() }) {
                val processId = entry.str("processId") ?: continue
                val itemId = entry.str("itemId") ?: continue
                values[processId] = NativeBackgroundTerminal(itemId, processId, entry.str("command").orEmpty(),
                    entry.str("cwd").orEmpty(), entry.long("osPid"),
                    entry.str("cpuPercent")?.toDoubleOrNull(), entry.long("rssKb"), pinned?.generation)
            }
            val next = response.str("nextCursor")
            if (next.isNullOrBlank() || next == "null") return@runCatching values.values.toList()
            check(seen.add(next)) { "Repeated background terminal cursor" }
            cursor = next
        }
        error("Background terminal discovery exceeded 10 pages")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun terminateNativeBackgroundTerminal(threadId: String, terminal: NativeBackgroundTerminal): Result<Boolean> = runCatching {
        requireCurrentCodexThread(threadId)
        val binding = existingBackgroundTerminalBinding(threadId)
        check(terminal.generation == binding?.generation) { "Codex 实例已重启，请重新查询后台终端。" }
        val current = nativeBackgroundTerminals(threadId, binding).getOrThrow().singleOrNull {
            it.processId == terminal.processId && it.itemId == terminal.itemId && it.command == terminal.command
        } ?: error("后台终端已经结束或发生变化。")
        requireCurrentCodexThread(threadId)
        client.rpc("thread/backgroundTerminals/terminate", buildJsonObject {
            put("threadId", threadId)
            put("processId", current.processId)
        }, binding = binding).getOrThrow().obj().str("terminated")?.toBooleanStrictOrNull() ?: error("Invalid termination response")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun cleanNativeBackgroundTerminals(threadId: String): Result<Unit> = runCatching {
        requireCurrentCodexThread(threadId)
        check(threadId in created) { "当前会话尚未创建" }
        val binding = existingBackgroundTerminalBinding(threadId)
        client.rpc("thread/backgroundTerminals/clean", buildJsonObject {
            put("threadId", threadId)
        }, binding = binding).getOrThrow()
        Unit
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    data class NativeChild(
        val id: String, val title: String, val role: String?, val model: String?,
        val status: String, val archived: Boolean
    )
    data class NativeChildInventory(val children: List<NativeChild>, val truncated: Boolean)
    data class NativeChildHistory(val messages: List<ChatMessage>, val truncated: Boolean, val status: String)

    private fun nativeChildStatus(status: JsonObject?, latestTurn: JsonObject? = null): String =
        when (val type = status.str("type")) {
            "active" -> {
                val flags = status.a("activeFlags").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                when {
                    "waitingOnApproval" in flags -> "waitingOnApproval"
                    "waitingOnUserInput" in flags -> "waitingOnUserInput"
                    else -> "active"
                }
            }
            "idle", "notLoaded" -> when (val outcome = latestTurn.str("status")) {
                "completed", "failed", "interrupted" -> outcome
                else -> type
            }
            else -> type ?: "unknown"
        }

    // Only server-confirmed ancestry enters this index. Tool activity is a discovery signal,
    // never authority to read a receiver's transcript.
    private val nativeChildParents = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val _nativeChildrenRevision = MutableStateFlow(0L)
    val nativeChildrenRevision: StateFlow<Long> = _nativeChildrenRevision.asStateFlow()

    private fun rememberNativeChild(id: String, parentId: String) {
        if (id != parentId && nativeChildParents.size < 2048) nativeChildParents[id] = parentId
    }

    private fun invalidateNativeChildren(parentId: String?) {
        if (parentId != null && parentId == wantedId)
            _nativeChildrenRevision.update { it + 1 }
    }

    private fun observeNativeChildEvent(method: String, p: JsonObject, tid: String?) {
        val parent = wantedId ?: return
        if (method == "thread/started") {
            val thread = p.o("thread")
            val id = thread.str("id")
            val owner = nativeParentId(thread)
            if (id != null && owner == parent) {
                rememberNativeChild(id, parent)
                invalidateNativeChildren(parent)
            }
        }
        if (tid == parent && method in setOf("item/started", "item/completed")) {
            val item = p.o("item")
            if (item.str("type") in setOf("collabAgentToolCall", "subAgentActivity")) {
                invalidateNativeChildren(parent)
            }
        }
        if (tid != null && nativeChildParents[tid] == parent &&
            method in setOf("thread/status/changed", "thread/archived", "thread/unarchived",
                "thread/deleted", "thread/name/updated", "turn/started", "turn/completed", "item/completed")) {
            invalidateNativeChildren(parent)
        }
    }

    /** Read-only discovery independent of the sidebar's recent-thread limit. */
    suspend fun nativeChildren(parentId: String): Result<NativeChildInventory> = runCatching {
        requireCurrentCodexThread(parentId)
        if (parentId !in created) return@runCatching NativeChildInventory(emptyList(), false)
        val binding = client.captureLocalBinding(parentId)
        val children = linkedMapOf<String, NativeChild>()
        var truncated = false
        var nativeParentFilter = true
        for (archived in listOf(false, true)) {
            var cursor: String? = null
            val seen = mutableSetOf<String>()
            suspend fun page() = client.rpc("thread/list", buildJsonObject {
                put("limit", 100)
                put("archived", archived)
                put("sourceKinds", buildJsonArray { add(JsonPrimitive("subAgentThreadSpawn")) })
                put("modelProviders", JsonArray(emptyList()))
                if (nativeParentFilter) put("parentThreadId", parentId)
                cursor?.let { put("cursor", it) }
            }, timeoutMs = 10_000, binding = binding)
            for (pageIndex in 0 until 10) {
                var response = page()
                // Older servers may reject the experimental relationship filter.
                // The existing ancestry check also covers servers that ignore it.
                if (nativeParentFilter && cursor == null &&
                    (response.exceptionOrNull() as? CodexRpcException)?.code == -32602) {
                    nativeParentFilter = false
                    response = page()
                }
                val result = response.getOrThrow().obj()
                requireCurrentCodexThread(parentId)
                val page = result.a("data") ?: error("Invalid child thread list")
                check(page.size <= 100) { "Unexpected child thread page size" }
                for (thread in page.mapNotNull { it.obj() }) {
                    if (nativeParentId(thread) != parentId) continue
                    val child = conversationOf(thread, archived) ?: continue
                    client.rememberThreadBinding(child.id, binding)
                    rememberNativeChild(child.id, parentId)
                    children[child.id] = NativeChild(child.id, child.title, child.subagentRole,
                        child.modelId.takeIf { it.isNotBlank() }, nativeChildStatus(thread.o("status")), archived)
                }
                val next = result.str("nextCursor")
                if (next.isNullOrBlank() || next == "null") break
                check(seen.add(next)) { "Repeated child thread cursor" }
                cursor = next
                if (pageIndex == 9) truncated = true
            }
        }
        NativeChildInventory(children.values.toList(), truncated)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Hydrate a separate transcript; never attach/resume, send a turn, or replace the parent's transcript. */
    suspend fun nativeChildHistory(parentId: String, childId: String): Result<NativeChildHistory> = runCatching {
        requireCurrentCodexThread(parentId)
        check(childId.isNotBlank() && childId != parentId)
        val binding = client.captureLocalBinding(parentId)
        val thread = client.rpc("thread/read", buildJsonObject {
            put("threadId", childId)
        }, timeoutMs = 10_000, binding = binding).getOrThrow().obj().o("thread")
        check(thread.str("id") == childId && nativeParentId(thread) == parentId) {
            "无法确认子 Agent 属于当前会话。"
        }
        client.rememberThreadBinding(childId, binding)
        rememberNativeChild(childId, parentId)
        val turns = mutableListOf<JsonObject>()
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        var truncated = false
        for (pageIndex in 0 until 4) {
            requireCurrentCodexThread(parentId)
            val response = client.rpc("thread/turns/list", buildJsonObject {
                put("threadId", childId)
                put("limit", 30)
                put("itemsView", "full")
                put("sortDirection", "desc")
                cursor?.let { put("cursor", it) }
            }, timeoutMs = 10_000, binding = binding).getOrThrow().obj()
            val page = response.a("data") ?: error("Invalid child history")
            check(page.size <= 30)
            turns.addAll(page.mapNotNull { it.obj() })
            val next = response.str("nextCursor")
            if (next.isNullOrBlank() || next == "null") break
            check(seen.add(next)) { "Repeated child history cursor" }
            cursor = next
            if (pageIndex == 3) truncated = true
        }
        requireCurrentCodexThread(parentId)
        val transcript = CodexTranscript(childId, application)
        transcript.model = thread.str("model")
        transcript.loadHistory(turns.asReversed(), thread.o("status").str("type") == "active")
        NativeChildHistory(transcript.toChatMessages(childId, emptySet(), null), truncated,
            nativeChildStatus(thread.o("status"), turns.firstOrNull()))
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    data class NativeRuleFile(val path: String, val layer: String, val bindingId: String, val cwd: String?)
    data class NativeRuleInventory(val files: List<NativeRuleFile>, val diagnostics: List<String>, val truncated: Boolean)
    data class NativeRuleEvaluation(val decision: String?, val matches: String)

    /**
     * Inspect user/project rule files in the exact local Codex runtime.
     * This is a file inventory, not a claim to enumerate every managed policy.
     */
    private fun ruleCwd(): String? = store.currentConversation.value
        ?.takeIf { it.agent == AgentKind.CODEX }?.let { executionDirectory(it) }

    // Keep the runtime lease bounded; a slow directory must not indefinitely delay chat RPCs.
    private suspend fun <T : Any> withRuleBinding(action: suspend (RustCodexRuntime.Binding) -> T): T =
        kotlinx.coroutines.withTimeoutOrNull(30_000L) {
            RustCodexRuntime.withExistingBinding(application, action = action)
        } ?: error("规则操作超时，请刷新后重试。")

    suspend fun nativeRuleFiles(): Result<NativeRuleInventory> = runCatching {
        withRuleBinding { binding -> ruleInventory(binding) }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    private suspend fun ruleDirectories(binding: RustCodexRuntime.Binding, cwd: String?): Map<String, String> {
        val layers = client.readOnBinding(binding, "config/read", buildJsonObject {
            put("includeLayers", true)
            cwd?.let { put("cwd", it) }
        }, timeoutMs = 5_000).obj().a("layers") ?: error("当前服务未返回配置层。")
        val dirs = linkedMapOf<String, String>()
        for (layer in layers.mapNotNull { it.obj() }) {
            val name = layer.o("name")
            val type = name.str("type") ?: continue
            val folder = when (type) {
                "user" -> name.str("file")?.substringBeforeLast('/')
                "project" -> name.str("dotCodexFolder")
                else -> null
            }?.takeIf { it.startsWith("/") && it.isNotBlank() } ?: continue
            if (!layer.str("disabledReason").isNullOrBlank()) continue
            dirs[folder.trimEnd('/') + "/rules"] = type
        }
        return dirs
    }

    private suspend fun ruleInventory(binding: RustCodexRuntime.Binding): NativeRuleInventory {
        val cwd = ruleCwd()
        val dirs = ruleDirectories(binding, cwd)
        val found = linkedMapOf<String, NativeRuleFile>()
        val diagnostics = mutableListOf<String>()
        var truncated = dirs.size > 4
        for ((dir, type) in dirs.entries.take(4)) {
            val response = runCatching {
                client.readOnBinding(binding, "fs/readDirectory", buildJsonObject { put("path", dir) }, timeoutMs = 4_000)
            }
            if (response.isFailure) {
                val error = response.exceptionOrNull()
                if (error is kotlinx.coroutines.CancellationException) throw error
                diagnostics.add("$dir：${error?.message ?: "无法读取目录"}")
                continue
            }
            val entries = response.getOrThrow().obj().a("entries") ?: error("Invalid rule directory response")
            for (entry in entries.mapNotNull { it.obj() }) {
                val fileName = entry.str("fileName") ?: continue
                if (!fileName.endsWith(".rules") || fileName.contains('/') || fileName.contains('\\') ||
                    fileName.contains('\u0000') || entry.str("isFile") != "true") continue
                if (found.size >= 64) { truncated = true; break }
                val path = "$dir/$fileName"
                found[path] = NativeRuleFile(path, type, binding.bindingId, cwd)
            }
            if (found.size >= 64) break
        }
        check(ruleCwd() == cwd) { "工作目录已切换，请刷新。" }
        return NativeRuleInventory(found.values.toList(), diagnostics, truncated)
    }

    private suspend fun checkRuleFile(binding: RustCodexRuntime.Binding, file: NativeRuleFile) {
        check(file.bindingId == binding.bindingId && ruleCwd() == file.cwd) {
            "运行环境或工作目录已切换，请刷新。"
        }
        val name = file.path.substringAfterLast('/')
        val dir = file.path.substringBeforeLast('/')
        check(name.endsWith(".rules") && !name.contains('\\') && '\u0000' !in name &&
            ruleDirectories(binding, file.cwd)[dir] == file.layer) {
            "规则文件不再属于当前配置层，请刷新。"
        }
        val meta = client.readOnBinding(binding, "fs/getMetadata", buildJsonObject { put("path", file.path) },
            timeoutMs = 4_000).obj()
        check(meta.str("isFile") == "true" && meta.str("isSymlink") == "false") { "不读取非普通文件或符号链接。" }
        val size = meta.long("sizeBytes") ?: error("服务未返回文件大小，无法安全读取。")
        check(size in 0..262144) { "规则文件超过 256 KiB 的检查上限。" }
    }

    private suspend fun readRuleText(binding: RustCodexRuntime.Binding, file: NativeRuleFile): String {
        val encoded = client.readOnBinding(binding, "fs/readFile", buildJsonObject { put("path", file.path) },
            timeoutMs = 4_000).obj().str("dataBase64") ?: error("Invalid rule file response")
        check(encoded.length <= 350000) { "规则文件过大。" }
        val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
        check(bytes.size <= 262144)
        // Do not silently replace invalid UTF-8: the displayed text must match the policy input.
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    suspend fun nativeRuleText(file: NativeRuleFile): Result<String> = runCatching {
        withRuleBinding { binding ->
            checkRuleFile(binding, file)
            readRuleText(binding, file).also {
                check(ruleCwd() == file.cwd) { "工作目录已切换，请刷新。" }
            }
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** The CLI parses and matches tokens; the inspected command is never executed. */
    suspend fun evaluateNativeRule(file: NativeRuleFile, expectedText: String, tokens: List<String>): Result<NativeRuleEvaluation> = runCatching {
        check(tokens.isNotEmpty() && tokens.size <= 64 && tokens.all { it.isNotEmpty() && it.length <= 4096 && '\u0000' !in it })
        withRuleBinding { binding ->
            checkRuleFile(binding, file)
            check(readRuleText(binding, file) == expectedText) { "规则内容已变化，请重新查看。" }
            val result = binding.runtime.executeArgv(
                listOf(binding.executable, "execpolicy", "check", "--rules", file.path, "--") + tokens,
                timeoutSeconds = 10, workingDir = file.cwd ?: binding.runtime.homePath, environment = binding.environment
            )
            check(ruleCwd() == file.cwd && readRuleText(binding, file) == expectedText) {
                "校验期间规则或工作目录发生变化，请刷新。"
            }
            check(result.exitCode == 0) { result.output.take(4096).ifBlank { "官方规则校验失败（${result.exitCode}）" } }
            val raw = kotlinx.serialization.json.Json.parseToJsonElement(result.output).obj() ?: error("Invalid execpolicy result")
            val matches = raw.a("matchedRules") ?: error("Missing matchedRules")
            NativeRuleEvaluation(raw.str("decision"), matches.toString())
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    private var skillsJob: Job? = null

    data class NativeSkill(
        val name: String, val path: String, val description: String,
        val scope: String?, val enabled: Boolean?, val pluginId: String? = null, val defaultPrompt: String? = null
    )

    private suspend fun nativeExtensionScope(settingsTarget: String? = null): Pair<RustCodexRuntime.Binding?, String?> {
        val conversation = if (settingsTarget == null) store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !it.paseo && it.acpProvider == null && !it.isCloud } else null
        val binding = if (settingsTarget != null) mcpBinding(null, settingsTarget) else client.captureLocalBinding(conversation?.id)
        val project = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        val cwd = conversation?.let { executionDirectory(it, binding?.runtime) }
            ?: project?.let { path -> binding?.runtime?.let { ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, it, path) } ?: path }
        return binding to cwd
    }

    /** The current CLI's working directory, including the runtime's project mapping. */
    fun nativePluginSettingsCwd(binding: RustCodexRuntime.Binding?): String? {
        val path = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")
            ?.takeIf { it.startsWith("/") } ?: return null
        return binding?.runtime?.let { ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, it, path) } ?: path
    }

    /** Effective inventory from the official server, independent of the shared file installer. */
    suspend fun nativeSkills(force: Boolean = true, settingsTarget: String? = null): Result<List<NativeSkill>> = runCatching {
        val (binding, cwd) = nativeExtensionScope(settingsTarget)
        val res = client.rpc("skills/list", buildJsonObject {
            cwd?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
            if (force) put("forceReload", true)
        }, binding = binding).getOrThrow()
        if (settingsTarget != null) checkMcpSettingsBinding(binding, settingsTarget)
        val entries = res.obj().a("data") ?: error("Codex returned no skills inventory.")
        entries.mapNotNull { it.obj() }.flatMap { entry ->
            entry.a("skills").orEmpty().mapNotNull { it.obj() }
        }.mapNotNull { skill ->
            val name = skill.str("name") ?: return@mapNotNull null
            val path = skill.str("path") ?: return@mapNotNull null
            NativeSkill(name, path, skill.o("interface").str("shortDescription")?.ifBlank { null }
                ?: skill.str("shortDescription")?.ifBlank { null }
                ?: skill.str("description").orEmpty(), skill.str("scope"),
                skill.str("enabled")?.toBooleanStrictOrNull(), skill.str("pluginId"), skill.o("interface").str("defaultPrompt"))
        }.distinctBy { it.path }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun setNativeSkillEnabled(path: String, enabled: Boolean, settingsTarget: String = mcpSettingsTarget()): Result<Unit> = runCatching {
        val binding = mcpBinding(null, settingsTarget)
        client.rpc("skills/config/write", buildJsonObject {
            put("path", path)
            put("enabled", enabled)
        }, binding = binding).getOrThrow()
        refreshSkills(force = true)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Native plugin IDs and configured MCP server names; no second plugin registry. */
    private suspend fun nativeExtensionItems(): List<ai.antigem.data.remote.SlashCommandItem> {
        val (binding, cwd) = nativeExtensionScope()
        val params = buildJsonObject {
            cwd?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
        }
        val plugins = client.rpc("plugin/installed", params, binding = binding).getOrNull()?.obj()
            .a("marketplaces").orEmpty().flatMap { market ->
                market.obj().a("plugins").orEmpty().flatMap pluginEntry@ { entry ->
                    val plugin = entry.obj() ?: return@pluginEntry emptyList()
                    val id = plugin.str("id") ?: return@pluginEntry emptyList()
                    val name = plugin.str("name") ?: return@pluginEntry emptyList()
                    if (plugin.str("installed") != "true" || plugin.str("enabled") != "true" ||
                        plugin.str("availability") == "DISABLED_BY_ADMIN" ||
                        !CodexExtensionSelection.validPluginId(id)) return@pluginEntry emptyList()
                    val item = ai.antigem.data.remote.SlashCommandItem(
                        name = name, command = "/plugin:$id",
                        description = plugin.o("interface").str("shortDescription").orEmpty(),
                        type = "plugin", pluginName = id, path = "plugin://$id"
                    )
                    val starters = plugin.o("interface").a("defaultPrompt").orEmpty()
                        .mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { prompt -> prompt.isNotBlank() } }
                    listOf(item) + starters.mapIndexed { index, prompt ->
                        item.copy(command = "${item.command}:${index + 1}", argumentHint = prompt)
                    }
                }
            }.distinctBy { it.command }
        val mcp = configuredMcpServers(binding, cwd).getOrNull().orEmpty().mapNotNull { (name, config) ->
            if (config.obj()?.get("enabled") == JsonPrimitive(false) ||
                !CodexExtensionSelection.validName(name)) return@mapNotNull null
            ai.antigem.data.remote.SlashCommandItem(
                name = name, command = "/mcp:$name", description = "Codex MCP 服务",
                type = "mcp", path = name
            )
        }
        return plugins + mcp
    }

    /** The slash menu and settings use the same native inventory. */
    fun refreshSkills(force: Boolean = true, includeExtensions: Boolean = false) {
        skillsJob?.cancel()
        skillPaths = emptyMap()
        _slashCommands.value = BUILTIN_COMMANDS
        val conversation = store.currentConversation.value
        val origin = modelCatalogScope()
        fun sameScope(): Boolean {
            val current = store.currentConversation.value
            return current?.id == conversation?.id && current?.workingDirectory == conversation?.workingDirectory &&
                current?.workspaceUri == conversation?.workspaceUri && modelCatalogScope() == origin
        }
        skillsJob = backendScope.launch {
            val skills = nativeSkills(force).getOrNull().orEmpty().filter { it.enabled != false }
            if (!sameScope()) return@launch
            // A typed shortcut is only safe when the native name is unambiguous.
            skillPaths = skills.groupBy { it.name }.filterValues { it.size == 1 }
                .mapValues { it.value.single().path }
            val commands = BUILTIN_COMMANDS + skills.map { skill ->
                ai.antigem.data.remote.SlashCommandItem(
                    name = skill.name, command = "/${skill.name}",
                    description = skill.description, pluginName = skill.pluginId, path = skill.path,
                    type = "skill", argumentHint = skill.defaultPrompt.orEmpty()
                )
            }
            _slashCommands.value = commands
            if (includeExtensions) {
                val extensions = nativeExtensionItems()
                if (sameScope()) _slashCommands.value = commands + extensions
            }
        }
    }

    /** Runs a Codex command typed as a message ("/compact", "/review …", "/plan …", "/fork"); false when it is not one. */
    private fun runCommand(conv: Conversation, text: String): Boolean {
        if (!text.startsWith("/")) return false
        val name = text.substringBefore(' ').lowercase()
        val arg = text.substringAfter(' ', "").trim()
        when (name) {
            "/goal" -> runGoalCommand(conv, arg)
            "/compact" -> compact()
            "/review" -> startReview(arg.ifBlank { null })
            "/plan" -> {
                setPlanMode(true)
                if (arg.isBlank()) _toasts.tryEmit("计划模式已开启：Codex 会先制定计划，再动手修改。")
                // the task itself goes out as a normal message, now in plan mode
                else backendScope.launch(Dispatchers.Main) { sendMessage(arg) }
            }
            "/fork" -> if (conv.id in created) forkConversation(conv.id) else _toasts.tryEmit("请先发送消息：目前还没有内容可复制。")
            "/stop" -> stopStreaming()
            else -> return false
        }
        return true
    }

    /** Summarizes the chat so far (Codex's /compact): frees the context window. */
    fun compact() {
        val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
        backendScope.launch(worker) {
            if (id !in created) { _toasts.tryEmit("暂无可压缩的内容。"); return@launch }
            if (transcript.isTurnActive) { _toasts.tryEmit("请先等待回复完成"); return@launch }
            _isStreaming.value = true
            client.rpc("thread/compact/start", buildJsonObject { put("threadId", id) })
                .onFailure { _isStreaming.value = false; _toasts.tryEmit("无法压缩：${it.message}") }
        }
    }

    /**
     * Codex's code review (/review) in this chat: [instructions] what to review, or null for the uncommitted changes of
     * the project.
     */
    fun startReview(instructions: String?) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
        backendScope.launch(worker) {
            if (transcript.isTurnActive) { _toasts.tryEmit("请先等待回复完成"); return@launch }
            val id = if (conv.id in created) conv.id else createThread(conv) ?: return@launch
            _isStreaming.value = true
            client.rpc("review/start", buildJsonObject {
                put("threadId", id)
                put("target", if (instructions == null) buildJsonObject { put("type", "uncommittedChanges") }
                else buildJsonObject { put("type", "custom"); put("instructions", instructions) })
            }).onFailure { _isStreaming.value = false; _toasts.tryEmit("无法启动审查：${it.message}") }
        }
    }

    /** Creates the thread of the fresh chat [conv] now (on [worker]); its id, or null after a toast. */
    private suspend fun createThread(conv: Conversation, binding: RustCodexRuntime.Binding? = null): String? {
        val newSessionBinding = binding ?: try {
            client.bindForNewSession(conv.id)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _toasts.tryEmit(failure.message ?: "无法连接 Codex 服务。")
            return null
        }
        validateExecutionDirectory(conv)?.let {
            _toasts.tryEmit(it)
            return null
        }
        val mode = requestedPermission.value
        permissionScopeError(conv, mode)?.let {
            _toasts.tryEmit(it)
            return null
        }
        val threadPermParams = resolveRustPermissionParams(mode, forTurn = false).getOrElse { err ->
            _toasts.tryEmit("无法解析 Codex 权限参数：${err.message}")
            return null
        }.first
        ensureMemoryMcpAttached(newSessionBinding).onFailure {
            Log.w("CodexChatBackend", "Unable to attach shared memory MCP", it)
        }
        val r = client.rpc("thread/start", buildJsonObject {
            executionDirectory(conv, newSessionBinding?.runtime)?.let { put("cwd", it) }
            _selectedModelId.value.takeIf { it.isNotBlank() }?.let { put("model", it) }
            threadPermParams.forEach { (k, v) -> put(k, v) }
            put("serviceName", "Agclio")
        }, binding = newSessionBinding)
        val tid = r.getOrNull().obj().o("thread").str("id")
        if (tid == null) {
            _toasts.tryEmit("无法启动 Codex 聊天：${r.exceptionOrNull()?.message}")
            return null
        }
        conversationCatalog.localRows[conv.id] = conv
        client.rememberThreadBinding(tid, newSessionBinding)
        remap(conv.id, tid)
        recordEffectivePermission(tid, r.getOrNull().obj(), fromSettings = false, binding = newSessionBinding)
        return tid
    }

    /** Synchronize the shared MCP before a new Codex thread is created; keep unrelated names untouched. */
    private suspend fun ensureMemoryMcpAttached(binding: RustCodexRuntime.Binding?): Result<Boolean> = runCatching {
        if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
        val configured = configuredMcpServers(binding).getOrThrow()
        val existing = configured[ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME] as? JsonObject
        val runtimeId = binding?.runtime?.id
            ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
        ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
            context = application,
            agent = AgentKind.CODEX,
            runtimeId = runtimeId,
            existingPresent = existing != null,
            existingConfig = existing,
            onRemove = {
                removeMcp(
                    ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                    expectedTarget = mcpSettingsTarget(),
                ).getOrThrow()
            },
            onUpsert = { endpoint, replacing ->
                addRemoteMcp(
                    ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                    endpoint.url,
                    endpoint.headers,
                    expectedTarget = mcpSettingsTarget(),
                    editing = replacing,
                ).getOrThrow()
            },
        )
    }

    /**
     * Starts a new chat and creates its thread right away (callers need the real id before the first
     * message). [projectPath] null = the active project.
     */
    suspend fun createChatNow(projectPath: String? = null, modelId: String? = null): String {
        startNewChat()
        projectPath?.takeIf { it.isNotBlank() }?.let { setWorkspaceOfNewChat(it) }
        modelId?.takeIf { it.isNotBlank() }?.let { selectModel(it) }
        val conv = store.currentConversation.value ?: error("无法创建聊天")
        return kotlinx.coroutines.withContext(worker) { createThread(conv) } ?: error("无法创建 Codex 聊天")
    }

    // ------------------------------------------------------------------ retry & edit (Codex's thread/revert)

    /** Asks again: the chat goes back to right before the turn of reply [assistantMessageId] and its prompt is sent again. */
    fun regenerate(assistantMessageId: String) {
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != sid || wantedId != sid) return@launch
            if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
            val turn = transcript.turnOfItem(assistantMessageId)
            // Native revert removes the entire turn, including any user steering messages.
            // Replaying only its initial prompt would silently discard those later inputs.
            if (turn != null && turn.items.values.count { it.type == "userMessage" } > 1) {
                _toasts.tryEmit("此轮包含多条用户输入，暂不能完整重新生成；原历史已保留。")
                return@launch
            }
            val original = turn?.let { transcript.replayPrompt(it) }
            if (turn == null || original == null) { _toasts.tryEmit("此处没有可重试的原生消息"); return@launch }
            val (input, message) = original
            // A history response may omit image payloads. Never roll back and then silently resend an incomplete prompt.
            val imageInputs = input.count { it.obj()?.str("type") in setOf("image", "localImage") }
            if (message.attachments.count { it.isImage && !it.reference && !it.localUri.isNullOrBlank() } > imageInputs ||
                input.any { part ->
                    val obj = part.obj()
                    when (obj.str("type")) {
                        "image" -> obj.str("url").isNullOrBlank()
                        "localImage" -> obj.str("path").isNullOrBlank()
                        "audio" -> obj.str("url").isNullOrBlank() && obj.str("data").isNullOrBlank()
                        "localAudio" -> obj.str("path").isNullOrBlank()
                        else -> obj == null
                    }
                }) {
                _toasts.tryEmit("原生历史未返回完整附件，请编辑消息后重新选择附件。")
                return@launch
            }
            if (!revertTo(sid, turn.id)) return@launch
            reload(sid)
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                if (store.currentConversation.value?.id == sid && attachedId == sid)
                    submitMessage(message.content, {}, {}, replayInput = input, replayAttachments = message.attachments)
            }
        }
    }

    /**
     * Edits a sent prompt: the chat goes back to right before its turn and the text returns to the input. Codex does not
     * undo file changes (only the chat history goes back).
     */
    fun editMessage(userMessageId: String, onRestored: (String) -> Unit) {
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != sid || wantedId != sid) return@launch
            if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
            val turn = transcript.turnOfItem(userMessageId)
            if (turn == null) { _toasts.tryEmit("此消息暂时无法编辑"); return@launch }
            val text = turn.items[userMessageId]?.json?.a("content").orEmpty().mapNotNull { it.obj() }
                .filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
                .ifBlank { transcript.promptOf(turn).orEmpty() }
            if (!revertTo(sid, turn.id)) return@launch
            reload(sid)
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                if (store.currentConversation.value?.id == sid && attachedId == sid) onRestored(text)
            }
        }
    }

    private suspend fun revertTo(sid: String, turnId: String): Boolean {
        val r = client.rpc("thread/revert", buildJsonObject { put("threadId", sid); put("beforeTurnId", turnId) })
        r.onFailure { _toasts.tryEmit("无法在聊天中回退：${it.message}") }
        return r.isSuccess
    }

    // ------------------------------------------------------------------ MCP servers (Codex's config.toml)

    /** Native configuration, connection and authentication are separate observations. */
    data class McpServer(val name: String, val config: JsonObject, val status: String?, val error: String?,
        val toolCount: Int, val authStatus: String? = null,
        val configurable: Boolean = true, val pluginId: String? = null, val httpOrigin: String? = null)

    private val _mcpAuthEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val mcpAuthEvents: SharedFlow<String> = _mcpAuthEvents

    /** Settings targets remain independent of the thread currently displayed. */
    fun mcpSettingsTarget(): String = defaultAccountScope()

    private suspend fun mcpBinding(threadId: String?, expectedTarget: String): RustCodexRuntime.Binding? {
        check(threadId == null || threadId in created) { "请先连接 Codex 会话。" }
        if (threadId == null || AuthPreferences.isRemoteEndpoint() || expectedTarget.startsWith("remote:")) {
            check(expectedTarget == mcpSettingsTarget()) { "MCP 设置环境已变化，请刷新。" }
        }
        val binding = client.captureLocalBinding(threadId)
        if (threadId == null || binding == null) checkMcpSettingsBinding(binding, expectedTarget)
        return binding
    }

    private fun checkMcpSettingsBinding(binding: RustCodexRuntime.Binding?, expectedTarget: String) {
        check(expectedTarget == mcpSettingsTarget() && (binding == null ||
            (binding.runtime.id == expectedTarget && RustCodexRuntime.isActiveBinding(application, binding)))) {
            "MCP 设置环境或服务已变化，请刷新。"
        }
    }

    /** Read all pages of the native status snapshot. A returned row is not proof of connection. */
    suspend fun mcpList(threadId: String? = null, expectedTarget: String = mcpSettingsTarget()): Result<List<McpServer>> = runCatching {
        val binding = mcpBinding(threadId, expectedTarget)
        val cwd = store.currentConversation.value?.takeIf { it.id == threadId }
            ?.let { executionDirectory(it, binding?.runtime) }
        val cfg = configuredMcpServers(binding, cwd).getOrThrow()
        val live = mutableMapOf<String, JsonObject>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var statusError: String? = null
        try {
            do {
                val page = client.rpc("mcpServerStatus/list", buildJsonObject {
                    put("detail", "toolsAndAuthOnly")
                    threadId?.let { put("threadId", it) }
                    cursor?.let { put("cursor", it) }
                }, timeoutMs = 60_000, binding = binding).getOrThrow().obj() ?: error("Invalid MCP status response")
                val rows = page.a("data") ?: error("Missing MCP status data")
                rows.mapNotNull { it.obj() }.forEach { row ->
                    val name = row.str("name") ?: return@forEach
                    // Multiple environment registrations with the same name are
                    // ambiguous in this user-configuration view; don't claim a connection.
                    if (name in live) live[name] = JsonObject(emptyMap()) else live[name] = row
                }
                cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
                cursor?.let { check(cursors.size < 100 && cursors.add(it)) { "Invalid MCP status pagination" } }
            } while (cursor != null)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (cfg.isEmpty()) throw error
            statusError = error.message ?: "无法读取 Codex MCP 实时状态"
        }
        if (threadId == null) checkMcpSettingsBinding(binding, expectedTarget)
        else if (binding != null) check(RustCodexRuntime.isActiveBinding(application, binding)) { "Codex 服务已变化。" }
        (cfg.keys + live.keys).sorted().map { name ->
            val st = live[name]
            val pluginId = st.str("pluginId")
            val configurable = name in cfg && pluginId == null
            val config = if (configurable) cfg[name].obj() ?: JsonObject(emptyMap()) else JsonObject(emptyMap())
            McpServer(
                name = name,
                config = config,
                status = st.str("runtimeStatus") ?: if (config["enabled"] == JsonPrimitive(false)) "disabled" else null,
                error = st.str("toolsError") ?: statusError.takeIf { st == null },
                toolCount = st.o("tools")?.size ?: 0,
                authStatus = st.str("authStatus"),
                configurable = configurable,
                pluginId = pluginId,
                httpOrigin = st.str("httpOrigin")
            )
        }
    }

    /** Start the Agent's own OAuth flow, not an application-owned MCP client. */
    suspend fun startMcpOAuth(name: String, threadId: String? = null,
        expectedTarget: String = mcpSettingsTarget()): Result<String> = runCatching {
        val binding = mcpBinding(threadId, expectedTarget)
        if (threadId == null) checkMcpSettingsBinding(binding, expectedTarget)
        val response = client.rpc("mcpServer/oauth/login", buildJsonObject {
            put("name", name)
            threadId?.let { put("threadId", it) }
        }, timeoutMs = 60_000, binding = binding).getOrThrow().obj() ?: error("Invalid MCP authorization response")
        val url = response.str("authorizationUrl") ?: response.str("authorization_url")
            ?: error("Codex did not return an authorization URL")
        val uri = java.net.URI(url)
        check(uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "Invalid MCP authorization URL"
        }
        url
    }

    /** Names of the MCP servers in Codex's config. */
    suspend fun configuredMcpServers(binding: RustCodexRuntime.Binding? = null, cwd: String? = null): Result<JsonObject> = runCatching {
        client.rpc("config/read", buildJsonObject { put("includeLayers", false); cwd?.let { put("cwd", it) } }, binding = binding).getOrThrow().obj()
            .o("config").o("mcp_servers") ?: JsonObject(emptyMap())
    }

    suspend fun mcpServerNames(): Result<Set<String>> = configuredMcpServers().map { it.keys }

    private suspend fun writeMcp(name: String, value: JsonElement, expectedTarget: String, threadId: String?,
        editing: Boolean = false): Result<Unit> = runCatching {
        val binding = mcpBinding(threadId, expectedTarget)
        val response = client.rpc("config/read", buildJsonObject { put("includeLayers", true) },
            timeoutMs = 10_000, binding = binding).getOrThrow().obj() ?: error("Invalid config response")
        val user = response.a("layers").orEmpty().mapNotNull { it.obj() }.singleOrNull { layer ->
            val source = layer.o("name") ?: return@singleOrNull false
            source.str("type") == "user" && (source["profile"] == null || source["profile"] == JsonNull) &&
                layer.str("disabledReason").isNullOrBlank()
        } ?: error("当前服务未返回可确认的用户配置层。")
        val file = user.o("name").str("file")?.takeIf { it.startsWith("/") } ?: error("Invalid user config path")
        val version = user.str("version")?.takeIf { it.isNotBlank() } ?: error("Missing config version")
        val old = user.o("config").o("mcp_servers")?.get(name) as? JsonObject
        val effective = response.o("config").o("mcp_servers")?.get(name)
        val replacement = if (value is JsonObject) {
            if (editing || old != null) check(old != null) { "该服务不属于用户配置层，请编辑其原生来源。" }
            else check(effective == null || effective == JsonNull) { "同名服务来自其他配置层，请使用不同名称。" }
            // Replace only fields owned by the shared editor; retain native timeouts,
            // tool filters, auth options and future extension fields.
            val owned = setOf("command", "args", "env", "url", "http_headers")
            JsonObject(old.orEmpty().filterKeys { it !in owned } + value)
        } else {
            check(old != null) { "该服务不属于用户配置层，请编辑其原生来源。" }
            value
        }
        if (threadId == null) checkMcpSettingsBinding(binding, expectedTarget)
        val result = client.rpc("config/batchWrite", buildJsonObject {
            put("filePath", file)
            put("expectedVersion", version)
            put("edits", JsonArray(listOf(buildJsonObject {
                put("keyPath", "mcp_servers.${JsonPrimitive(name)}")
                put("value", replacement)
                put("mergeStrategy", "replace")
            })))
            put("reloadUserConfig", true)
        }, binding = binding).getOrThrow().obj()
        check(result.str("status") in setOf("ok", "okOverridden")) { "配置写入结果未知，请刷新。" }
        client.rpc("config/mcpServer/reload", binding = binding).getOrThrow()
        Unit
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** Adds or edits a local MCP server in the native user config. */
    suspend fun addLocalMcp(name: String, command: List<String>, env: Map<String, String>,
        expectedTarget: String = mcpSettingsTarget(), threadId: String? = null,
        enabled: Boolean? = null, editing: Boolean = false): Result<Unit> {
        if (command.isEmpty()) return Result.failure(IllegalArgumentException("命令为空"))
        return writeMcp(name, buildJsonObject {
            put("command", command.first())
            if (command.size > 1) put("args", JsonArray(command.drop(1).map { JsonPrimitive(it) }))
            if (env.isNotEmpty()) put("env", JsonObject(env.mapValues { JsonPrimitive(it.value) }))
            enabled?.let { put("enabled", it) }
        }, expectedTarget, threadId, editing)
    }

    /** Adds or edits a remote (HTTP) MCP server in the native user config. */
    suspend fun addRemoteMcp(name: String, url: String, headers: Map<String, String>,
        expectedTarget: String = mcpSettingsTarget(), threadId: String? = null,
        enabled: Boolean? = null, editing: Boolean = false): Result<Unit> =
        writeMcp(name, buildJsonObject {
            put("url", url)
            if (headers.isNotEmpty()) put("http_headers", JsonObject(headers.mapValues { JsonPrimitive(it.value) }))
            enabled?.let { put("enabled", it) }
        }, expectedTarget, threadId, editing)

    suspend fun removeMcp(name: String, expectedTarget: String = mcpSettingsTarget(), threadId: String? = null): Result<Unit> =
        writeMcp(name, JsonNull, expectedTarget, threadId)

    // ------------------------------------------------------------------ approvals & questions

    /** Reply with the exact decision advertised by the live native request. */
    fun replyCommandDecision(key: String, decision: JsonElement) {
        backendScope.launch(worker) {
            val p = pendingAll[key] ?: return@launch
            if (p.commandDecisions == null) return@launch
            answer(p, buildJsonObject { put("decision", decision) })
        }
    }

    /** Allows a request: once, or for the rest of the session ([always]). */
    fun approve(key: String, always: Boolean = false) {
        backendScope.launch(worker) {
            val p = pendingAll[key] ?: return@launch
            val result: JsonElement = when (p.method) {
                "item/permissions/requestApproval" -> buildJsonObject {
                    put("permissions", p.params.o("permissions") ?: JsonObject(emptyMap()))
                    put("scope", if (always) "session" else "turn")
                }
                "mcpServer/elicitation/request" -> {
                    _toasts.tryEmit("请在原生表单中完成回答。")
                    return@launch
                }
                "applyPatchApproval", "execCommandApproval" -> buildJsonObject { put("decision", if (always) "approved_for_session" else "approved") }
                else -> buildJsonObject { put("decision", if (always) "acceptForSession" else "accept") }
            }
            answer(p, result)
        }
    }

    /** Allows a command and saves the rule Codex suggested (its command prefix), so it is never asked again. */
    fun approveRule(key: String) {
        backendScope.launch(worker) {
            val p = pendingAll[key] ?: return@launch
            val rule = p.params.a("proposedExecpolicyAmendment") ?: return@launch
            answer(p, buildJsonObject {
                put("decision", buildJsonObject { put("acceptWithExecpolicyAmendment", buildJsonObject { put("execpolicy_amendment", rule) }) })
            })
        }
    }

    /** Declines a request; [feedback] (optional) is sent to Codex right after, in the same turn. */
    fun deny(key: String, feedback: String? = null) {
        backendScope.launch(worker) {
            val p = pendingAll[key] ?: return@launch
            val result: JsonElement = when (p.method) {
                "item/permissions/requestApproval" -> buildJsonObject { put("permissions", JsonObject(emptyMap())); put("scope", "turn") }
                "mcpServer/elicitation/request" -> buildJsonObject { put("action", "decline"); put("content", JsonNull); put("_meta", JsonNull) }
                "applyPatchApproval", "execCommandApproval" -> buildJsonObject { put("decision", "denied") }
                else -> buildJsonObject { put("decision", "decline") }
            }
            if (!answer(p, result) || p.isElicitation) return@launch
            val note = feedback?.trim().orEmpty()
            val tid = p.threadId ?: return@launch
            if (note.isNotBlank() && p.turnId != null) {
                client.rpc("turn/steer", buildJsonObject {
                    put("threadId", tid); put("expectedTurnId", p.turnId); put("input", JsonArray(listOf(textInput(note))))
                }).onFailure { _toasts.tryEmit("Codex 没有收到你的备注：${it.message}") }
            }
        }
    }

    fun replyElicitation(key: String, action: String, content: JsonObject?) {
        backendScope.launch(worker) {
            val p = pendingAll[key]?.takeIf { it.isElicitation } ?: return@launch
            val result = codexElicitationResponse(p.params, action, content) ?: run {
                _toasts.tryEmit("表单内容与 Codex 原生请求不匹配。")
                return@launch
            }
            answer(p, result)
        }
    }

    private suspend fun answer(p: CodexPending, result: JsonElement): Boolean {
        if (pendingAll[p.key] !== p || p.key in _answeringRequests.value) return false
        val decisions = p.commandDecisions
        val decision = (result as? JsonObject)?.get("decision")
        if (decisions != null && (decision == null || decision !in decisions)) {
            _toasts.tryEmit("Codex 未提供此审批操作，请使用原生请求中的选项。")
            return false
        }
        _answeringRequests.value += p.key
        try {
            val r = client.reply(p.key, result, p.binding)
            if (r.isSuccess) {
                pendingAll.remove(p.key)
                emitNow()
                return true
            }
            val failure = r.exceptionOrNull()
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // Never resend an ambiguous approval: the other client or the server may have resolved it.
            val stream = eventStreams[p.binding]
            val seq = stream?.lastSeq
            val generation = stream?.generation
            val snapshot = client.pendingRequests(p.binding)
            if (stream != null && eventStreams[p.binding] === stream &&
                seq == stream.lastSeq && generation == stream.generation && snapshot.isSuccess) {
                pendingAll.values.removeAll { it.binding === p.binding }
                snapshot.getOrThrow().forEach { request ->
                    val key = request.str("key") ?: return@forEach
                    pendingAll[key] = pendingOf(key, request.str("method").orEmpty(),
                        request.o("params") ?: JsonObject(emptyMap()), p.binding)
                }
                emitNow()
            }
            _toasts.tryEmit(if (snapshot.isSuccess && pendingAll[p.key] == null)
                "请求已不在待处理列表，可能已由其他客户端处理。"
                else "回复结果未确认，请检查请求状态后再操作：${failure?.message.orEmpty()}")
            return false
        } finally {
            _answeringRequests.value -= p.key
        }
    }

    fun approveTool(toolCall: ToolCall) = pendingForTool(toolCall.id) { approve(it) }
    fun rejectTool(toolCall: ToolCall, reason: String?) = pendingForTool(toolCall.id) { deny(it, reason) }

    private fun pendingForTool(toolCallId: String, action: (String) -> Unit) {
        backendScope.launch(worker) {
            pendingAll.values.firstOrNull { it.itemId != null && CodexTranscript.safeId(it.itemId) == toolCallId }?.let { action(it.key) }
        }
    }

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) {
        backendScope.launch(worker) {
            val p = pendingAll.values.firstOrNull { it.isQuestion && CodexTranscript.questionToolId(it.key) == toolCall.id } ?: return@launch
            val nativeIds = p.params.a("questions").orEmpty().mapNotNull { it.obj()?.str("id") }
            val questions = toolCall.questionnaire?.questions.orEmpty()
            if (questions.map { it.id } != nativeIds) return@launch
            val answers = codexQuestionAnswers(questions, responses) ?: return@launch
            answer(p, buildJsonObject { put("answers", answers) })
        }
    }

    fun cancelChoices(toolCall: ToolCall) {
        backendScope.launch(worker) {
            val p = pendingAll.values.firstOrNull { it.isQuestion && CodexTranscript.questionToolId(it.key) == toolCall.id } ?: return@launch
            answer(p, buildJsonObject { put("answers", JsonObject(emptyMap())) })
        }
    }

    // ------------------------------------------------------------------ queue

    private var queueRefreshJob: Job? = null
    private var queueReadSequence = 0L
    // Last visible queue, only for immediate local feedback. Re-read the input before mutating it.
    private var queueClientIds: Pair<String, Map<String, String>>? = null

    private suspend fun readNativeQueue(threadId: String, capturedBinding: RustCodexRuntime.Binding? = null): Result<List<JsonObject>> = runCatching {
        val binding = capturedBinding ?: client.captureLocalBinding(threadId)
        val entries = mutableListOf<JsonObject>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = client.rpc("thread/queue/list", buildJsonObject {
                put("threadId", threadId)
                cursor?.let { put("cursor", it) }
            }, binding = binding).getOrThrow().obj() ?: error("Codex 未返回队列。")
            entries += page.a("data").orEmpty().mapNotNull { it.obj() }
            cursor = page.str("nextCursor")
            check(cursor == null || cursors.add(cursor)) { "Codex 队列分页未推进。" }
        } while (cursor != null)
        entries
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    private suspend fun refreshQueue(threadId: String, binding: RustCodexRuntime.Binding? = null) {
        val sequence = ++queueReadSequence
        val entries = readNativeQueue(threadId, binding).getOrNull() ?: return
        if (sequence != queueReadSequence || attachedId != threadId || wantedId != threadId) return
        if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return
        val clientIds = entries.mapNotNull { q ->
            val id = q.str("id") ?: return@mapNotNull null
            id to (q.str("clientUserMessageId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null)
        }.toMap()
        queueClientIds = threadId to clientIds
        _queuedMessages.value = entries.mapNotNull { q ->
            val id = q.str("id") ?: return@mapNotNull null
            val parts = q.a("input").orEmpty().mapNotNull { it.obj() }
            QueuedMessage(
                id = id,
                text = parts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() },
                attachmentCount = parts.count { it.str("type") != "text" }
            )
        }
        if (transcript.reconcileRequeuedSupplements(clientIds.values.toSet())) emitNow()
    }

    /** "Send now": the queued message joins the running turn (Codex reads it at its next step) instead of waiting. */
    fun sendQueuedNow(id: String) {
        val tid = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }?.id ?: return
        val expectedHost = AuthPreferences.currentBridgeHttpUrl
        val expectedLocal = RustCodexRuntime.managesLocal(application)
        backendScope.launch(worker) {
            if (attachedId != tid || wantedId != tid) return@launch
            val entry = _queuedMessages.value.singleOrNull { it.id == id } ?: return@launch
            val turnId = transcript.activeTurnId
            if (turnId == null) {
                client.rpc("thread/queue/start", buildJsonObject { put("threadId", tid); put("queuedSubmissionId", id) })
                    .onFailure { _toasts.tryEmit("Codex 未确认立即发送：${it.message}") }
                refreshQueue(tid)
                return@launch
            }
            val target = transcript
            val clientId = queueClientIds?.takeIf { it.first == tid }?.second?.get(id)
            if (clientId == null) {
                _toasts.tryEmit("未确认待发送消息的原生标识，请查看最新队列。")
                refreshQueue(tid)
                return@launch
            }
            if (target.hasLocalSupplement(clientId)) return@launch
            target.addLocalPrompt(clientId, entry.text,
                List(entry.attachmentCount) { "attachment" }, startsTurn = false)
            emitNow()

            fun updateDelivery(delivery: SupplementDelivery) {
                target.updateLocalSupplement(clientId, delivery)
                if (transcript === target) emitNow()
            }
            fun removePreview() {
                target.removeLocalSupplement(clientId)
                if (transcript === target) emitNow()
            }
            val binding = try {
                client.captureLocalBinding(tid)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                removePreview()
                throw cancelled
            } catch (error: Exception) {
                removePreview()
                _toasts.tryEmit("无法连接此 Codex 会话，原消息未移动：${error.message}")
                return@launch
            }
            fun sameService(): Boolean = if (binding != null) {
                expectedLocal && RustCodexRuntime.isActiveBinding(application, binding)
            } else !expectedLocal && !RustCodexRuntime.managesLocal(application) && AuthPreferences.currentBridgeHttpUrl == expectedHost
            fun sameTurn(): Boolean =
                transcript === target && attachedId == tid && wantedId == tid && target.activeTurnId == turnId && sameService()

            val item = readNativeQueue(tid, binding).getOrElse {
                removePreview()
                _toasts.tryEmit("无法读取待发送消息：${it.message}")
                return@launch
            }.firstOrNull { it.str("id") == id && it.str("clientUserMessageId") == clientId }
            val input = item.a("input")
            if (item == null || input == null || input.isEmpty() || !sameTurn() || !target.hasLocalSupplement(clientId)) {
                if (sameService()) refreshQueue(tid, binding)
                removePreview()
                _toasts.tryEmit("待发送消息或当前轮次已变化，未移动队列消息。")
                return@launch
            }
            val nativeParts = input.mapNotNull { it.obj() }
            target.updateLocalSupplement(
                clientId, SupplementDelivery.SENDING,
                text = nativeParts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() },
                attachmentNames = nativeParts.filter { it.str("type") != "text" }.map { part ->
                    part.str("path")?.substringAfterLast('/') ?: part.str("name") ?: "attachment"
                }
            )
            emitNow()
            var settled = false
            try {
                val removed = client.rpc("thread/queue/delete", buildJsonObject {
                    put("threadId", tid); put("queuedSubmissionId", id)
                }, binding = binding)
                if (removed.getOrNull().obj().str("deleted") != "true") {
                    if (removed.isSuccess) {
                        if (sameService()) refreshQueue(tid, binding)
                        removePreview()
                    } else updateDelivery(SupplementDelivery.UNCONFIRMED)
                    _toasts.tryEmit("未确认移出队列，请核对消息状态。")
                    settled = true
                    return@launch
                }

                // A confirmed deletion owns this input. On a definite rejection restore it once
                // to the same native queue; a transport failure is not proof of rejection.
                val result = if (sameService() && target.activeTurnId == turnId) {
                    client.rpc("turn/steer", buildJsonObject {
                        put("threadId", tid); put("expectedTurnId", turnId); put("input", input)
                        put("clientUserMessageId", clientId)
                        item["responsesapiClientMetadata"]?.let { put("responsesapiClientMetadata", it) }
                    }, binding = binding)
                } else null
                val error = result?.exceptionOrNull()
                when {
                    result?.isSuccess == true -> updateDelivery(SupplementDelivery.WAITING_FOR_AGENT)
                    sameService() && (result == null || (error is CodexRpcException && !error.outcomeUnknown)) -> {
                        val restored = client.rpc("thread/queue/add", buildJsonObject {
                            put("threadId", tid); put("input", input); put("clientUserMessageId", clientId)
                            item["responsesapiClientMetadata"]?.let { put("responsesapiClientMetadata", it) }
                        }, binding = binding)
                        if (restored.isSuccess) {
                            updateDelivery(SupplementDelivery.REQUEUED)
                            _toasts.tryEmit("未能补充到当前轮次，已重新加入 Codex 队列。")
                        } else updateDelivery(SupplementDelivery.UNCONFIRMED)
                    }
                    else -> {
                        updateDelivery(SupplementDelivery.UNCONFIRMED)
                        _toasts.tryEmit("补充消息接收结果尚未确认，请查看对话，不要重复发送。")
                    }
                }
                settled = true
            } finally {
                if (!settled) updateDelivery(SupplementDelivery.UNCONFIRMED)
                if (sameService() && attachedId == tid && wantedId == tid) refreshQueue(tid, binding)
            }
        }
    }

    fun deleteQueued(id: String) {
        val tid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != tid || wantedId != tid || _queuedMessages.value.none { it.id == id }) return@launch
            client.rpc("thread/queue/delete", buildJsonObject { put("threadId", tid); put("queuedSubmissionId", id) })
                .onFailure { _toasts.tryEmit("无法移除消息：${it.message}") }
            refreshQueue(tid)
        }
    }

    // ------------------------------------------------------------------ events

    private fun threadOnBinding(id: String, binding: RustCodexRuntime.Binding?): Boolean =
        binding == null || client.runtimeIdForThread(id) == binding.runtime.identity.id

    private suspend fun handleFrame(f: JsonObject, stream: EventStream) {
        val binding = stream.binding
        when (f.str("type")) {
            "bridge_state" -> {
                val st = f.o("state")
                pendingAll.values.removeAll { it.binding === binding }
                st.a("pending").orEmpty().mapNotNull { it.obj() }.forEach { r ->
                    val key = r.str("key") ?: return@forEach
                    pendingAll[key] = pendingOf(key, r.str("method").orEmpty(), r.o("params") ?: JsonObject(emptyMap()), binding)
                }
                val next = st.long("next_seq") ?: 0L
                stream.snapshotNextSeq = next
                val bufStart = st.long("buffer_start") ?: 0L
                when (f.str("event")) {
                    "attached" -> {
                        st.o("login_completion")?.let { completion ->
                            completion.str("loginId")?.let { completeLogin(it, completion, binding) }
                        }
                        // A reconnect restores an in-progress native attempt instead
                        // of requiring a second login. Older remote bridges omit this field.
                        if (st?.containsKey("login_start") == true) {
                            val native = nativeLogin(st.o("login_start"), binding)
                            val origin = binding?.runtime?.id ?: defaultAccountScope()
                            if (native != null) {
                                loginAttempts[binding] = native
                            } else if (origin !in startingLogin) {
                                loginAttempts.remove(binding)
                            }
                            publishLogin()
                        }
                        val generation = st.long("generation")
                        val changed = stream.generation != null && generation != null && stream.generation != generation
                        val since = stream.lastSeq + 1
                        val missed = stream.lastSeq >= 0 && (bufStart > since || next < since)
                        stream.generation = generation
                        // On an intact reconnect the bridge replays frames from
                        // since. Do not advance past them before they are applied.
                        // On a new process or missing buffer, reload native history
                        // and skip the obsolete replay prefix instead.
                        val needsNativeRefresh = stream.lastSeq < 0 || changed || missed
                        if (needsNativeRefresh) {
                            stream.lastSeq = next - 1
                            if (changed || missed) {
                                running.removeAll { threadOnBinding(it, binding) }
                                conversationCatalog.publish()
                                resync(binding)
                            }
                            scheduleHistoryRefresh(binding)
                        }
                        if (controlsDefault(binding)) {
                            if (needsNativeRefresh || _state.value != CodexState.READY) {
                                backendScope.launch { refreshStatus() }
                            }
                        } else if (needsNativeRefresh && binding != null) {
                            store.currentConversation.value?.takeIf {
                                it.agent == AgentKind.CODEX && nativeRuntimeId(it.id) == binding.runtime.id
                            }?.let { conversation ->
                                backendScope.launch { refreshFocusedNativeAccount(conversation.id) }
                            }
                        }
                    }
                    "exited" -> {
                        if (loginAttempts.remove(binding) != null) {
                            if (controlsDefault(binding)) _toasts.tryEmit("Codex 登录服务已停止，请重新登录。")
                            publishLogin()
                        }
                        // every running turn ended with the process
                        running.removeAll { threadOnBinding(it, binding) }
                        conversationCatalog.publish()
                        resync(binding)
                        f.str("error")?.takeIf { it.isNotBlank() }?.let { _toasts.tryEmit("Codex 已停止：${it.take(160)}") }
                    }
                }
                emitNow()
            }
            "bridge_line" -> {
                val seq = f.long("seq")
                if (seq != null) {
                    if (seq <= stream.lastSeq) return
                    if (stream.lastSeq >= 0 && seq > stream.lastSeq + 1) {
                        stream.lastSeq = seq
                        resync(binding)
                        return
                    }
                    stream.lastSeq = seq
                }
                val d = f.o("data") ?: return
                val method = d.str("method") ?: return
                val params = d.o("params") ?: JsonObject(emptyMap())
                val key = f.str("key")
                // Older approval events are represented by the authoritative
                // attached snapshot. Replaying them would transiently resurrect
                // a resolved request or overwrite a newer approval state.
                if (seq != null && seq < stream.snapshotNextSeq &&
                    (d.containsKey("id") || method == "serverRequest/resolved")) return
                if (d.containsKey("id") && key != null) {
                    val p = pendingOf(key, method, params, binding)
                    pendingAll[key] = p
                    if (p.threadId == attachedId) emitNow()
                } else {
                    handleNotification(method, params, key, binding)
                }
            }
        }
    }

    private fun pendingOf(key: String, method: String, params: JsonObject, binding: RustCodexRuntime.Binding?) = CodexPending(
        key = key, method = method, params = params,
        threadId = params.str("threadId") ?: params.str("conversationId"),
        turnId = params.str("turnId"),
        itemId = params.str("itemId") ?: params.str("callId"),
        binding = binding,
    )

    private suspend fun handleNotification(method: String, p: JsonObject, key: String?, binding: RustCodexRuntime.Binding?) {
        val tid = p.str("threadId") ?: p.o("thread").str("id")
        if (tid != null) {
            client.rememberThreadBinding(tid, binding)
            if (!threadOnBinding(tid, binding)) return
        }
        observeNativeChildEvent(method, p, tid)
        // a hidden thread that only makes a title: its reply is the title, nothing of it shows anywhere
        if (tid != null && titleRuns.containsKey(tid)) {
            if (method == "item/completed" && p.o("item").str("type") == "agentMessage") p.o("item").str("text")?.let { titleAnswers[tid] = it }
            if (method == "turn/completed") titleRuns[tid]?.complete(titleAnswers.remove(tid))
            return
        }
        when (method) {
            "serverRequest/resolved" -> if (key != null) {
                val resolved = pendingAll.remove(key)
                if (resolved != null && (resolved.threadId == attachedId || tid == attachedId)) emitNow()
            }
            "thread/status/changed" -> if (tid != null) {
                val active = p.o("status").str("type") == "active"
                if (if (active) running.add(tid) else running.remove(tid)) conversationCatalog.publish()
                if (!active && tid == attachedId && transcript.isTurnActive && p.o("status").str("type") == "idle") {
                    transcript.settleAll()
                    messagePublisher.schedule()
                }
            }
            "thread/started", "thread/deleted" -> scheduleHistoryRefresh(binding)
            "thread/archived", "thread/unarchived" -> {
                if (tid == null || !conversationCatalog.archive(tid, method == "thread/archived")) scheduleHistoryRefresh(binding)
            }
            "skills/changed" -> {
                val focused = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }
                if (focused == null) {
                    if (controlsDefault(binding)) refreshSkills(force = false)
                } else if (binding == null && controlsDefault(null) ||
                    binding != null && modelCatalogScope() == binding.runtime.id) {
                    refreshSkills(force = false)
                }
            }
            "thread/goal/updated" -> if (tid != null) parseGoal(p.o("goal"))?.let { publishGoal(tid, it) }
            "thread/goal/cleared" -> if (tid != null) publishGoal(tid, null)
            "thread/settings/updated" -> if (tid != null) {
                val settings = p.o("threadSettings")
                observeThreadControls(tid, settings)
                recordEffectivePermission(tid, settings, fromSettings = true, binding = binding)
            }
            "thread/name/updated" -> if (tid != null) p.str("threadName")?.let { conversationCatalog.rename(tid, it) }
            "account/rateLimits/updated" -> limitsOf(p.o("rateLimits"))?.let { limits ->
                if (controlsDefault(binding)) _rateLimits.value = limits
                val current = _focusedNativeAccount.value
                if (current != null && binding != null &&
                    RustCodexRuntime.isActiveBinding(application, binding) &&
                    nativeRuntimeId(current.first) == binding.runtime.id) {
                    _focusedNativeAccount.compareAndSet(current, current.first to current.second.copy(limits = limits))
                }
            }
            "account/updated" -> {
                if (controlsDefault(binding)) {
                    val origin = defaultAccountScope()
                    _rateLimits.value = null
                    backendScope.launch { refreshAccountOn(binding, origin) }
                }
                val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id
                if (!controlsDefault(binding) && id != null && binding != null && nativeRuntimeId(id) == binding.runtime.id) {
                    backendScope.launch { refreshFocusedNativeAccount(id) }
                }
            }
            "account/login/completed" -> p.str("loginId")?.let { completeLogin(it, p, binding) }
            "mcpServer/oauthLogin/completed" -> {
                val origin = binding?.runtime?.id ?: defaultAccountScope().takeIf { controlsDefault(null) }
                origin?.let { _mcpAuthEvents.tryEmit(it) }
            }
            "thread/queue/changed" -> if (tid != null && tid == attachedId) {
                // A native queue invalidation must not hold up subsequent stream frames.
                queueRefreshJob?.cancel()
                queueRefreshJob = backendScope.launch(worker) {
                    if (attachedId == tid && wantedId == tid) refreshQueue(tid, binding)
                }
            }
            "model/rerouted" -> if (tid == attachedId) _toasts.tryEmit("Codex 已从 ${p.str("fromModel")} 切换到 ${p.str("toModel")}")
        }
        if (tid != null && tid != attachedId) {
            // a reply running in a chat that is not on screen: keep its live copy current
            if (method == "turn/started" && tid in sentTo && shadows.size < MAX_SHADOWS) shadows.getOrPut(tid) { CodexTranscript(tid, application) }
            shadows[tid]?.let { sh ->
                sh.apply(method, p)
                val idle = method == "thread/status/changed" && p.o("status").str("type") != "active"
                if (method == "turn/completed" || idle) shadows.remove(tid)
            }
            return
        }
        if (tid == null) return
        when (method) {
            "turn/started" -> { turnStartedAt = System.nanoTime(); _notice.value = null }
            "error" -> if (p.str("willRetry") == "true") {
                _notice.value = "Reconnecting… ${p.o("error").str("message").orEmpty().take(140)}"
                messagePublisher.schedule()
            }
            "model/safetyBuffering/updated",
            "item/mcpToolCall/progress",
            "turn/diff/updated",
            "hook/started",
            "hook/completed",
            "item/autoApprovalReview/started",
            "item/autoApprovalReview/completed",
            "modelProvider/authRecoveryStarted",
            "modelProvider/authRecoveryCompleted" -> {
                if (transcript.apply(method, p)) messagePublisher.schedule()
                return
            }
        }
        val changed = transcript.apply(method, p)
        if (method == "turn/completed") {
            _notice.value = null
            emitNow()
            requestTitleOnce(tid)
            onTurnFinished()
            // Native rate-limit events update the observed account. Only recover a missing snapshot.
            if (controlsDefault(binding) && _rateLimits.value == null) refreshRateLimitsSoon(binding)
            // Reconcile the finished native turn, not the full transcript.
            val id = tid
            val finishedTurn = p.o("turn").str("id")
            val started = turnStartedAt
            backendScope.launch(worker) {
                delay(500) // Native storage can settle after the completion notification.
                if (attachedId != id || transcript.isTurnActive || turnStartedAt != started ||
                    !reload(id, completedTurnId = finishedTurn))
                    scheduleHistoryRefresh(binding)
            }
            return
        }
        if (changed) messagePublisher.schedule()
    }

    /** Hidden title threads: their reply ends here. */
    private val titleRuns = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String?>>()
    private val titleAnswers = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Chats already asked for a title in this run of the app. */
    private val titleAsked = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * Codex's app-server never names a chat: its own terminal app does, after the first message, by running one turn in
     * a hidden read-only thread (its small title model at low effort when the plan has it) and saving the answer with
     * `thread/name/set`. The same here, once, after the first reply of a new chat. The hidden thread gets no chat
     * history: only the title instructions and the first message (plus the tool text every Codex thread carries).
     */
    private fun requestTitleOnce(threadId: String) {
        if (threadId !in created) return
        val prompts = transcript.prompts()
        if (prompts.size != 1 || !titleAsked.add(threadId)) return
        val subject = ai.antigem.data.agent.titleSubject(prompts.first())
        if (subject.isBlank()) return
        val fallbackModel = _conversations.value.firstOrNull { it.id == threadId }?.modelId.orEmpty()
        backendScope.launch {
            // like Codex's own app: no MCP servers for the hidden thread (nothing to start, nothing it could call)
            val binding = try { client.captureLocalBinding(threadId) } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { return@launch }
            val models = client.rpc("model/list", buildJsonObject { put("limit", 100) }, binding = binding)
                .getOrNull().obj().a("data").orEmpty().mapNotNull { it.obj().str("id") }
            val model = if (TITLE_MODEL in models) TITLE_MODEL else fallbackModel
            val mcp = configuredMcpServers(binding).getOrDefault(JsonObject(emptyMap())).keys
            val temp = client.rpc("thread/start", buildJsonObject {
                if (model.isNotBlank()) put("model", model)
                put("sandbox", "read-only")
                put("approvalPolicy", "never")
                put("ephemeral", true)
                // as small as app-server allows (measured ~8.3k input tokens instead of ~12k): no environments, extra
                // tools or workspace roots (like Codex's own app), and a one-line base prompt instead of the coding one
                put("environments", JsonArray(emptyList()))
                put("dynamicTools", JsonArray(emptyList()))
                put("runtimeWorkspaceRoots", JsonArray(emptyList()))
                put("selectedCapabilityRoots", JsonArray(emptyList()))
                put("baseInstructions", "You write short titles for chats. Follow the user's instructions exactly.")
                if (mcp.isNotEmpty()) put("config", buildJsonObject {
                    put("mcp_servers", buildJsonObject { mcp.forEach { name -> put(name, buildJsonObject { put("enabled", false) }) } })
                })
            }, binding = binding).getOrNull().obj().o("thread").str("id") ?: return@launch
            val done = kotlinx.coroutines.CompletableDeferred<String?>()
            titleRuns[temp] = done
            try {
                val prompt = titlePrompt(subject)
                val started = client.rpc("turn/start", buildJsonObject {
                    put("threadId", temp)
                    put("input", JsonArray(listOf(textInput(prompt))))
                    put("outputSchema", TITLE_SCHEMA)
                    if (model == TITLE_MODEL) put("effort", "low")
                }, binding = binding)
                if (started.isFailure) return@launch
                val answer = kotlinx.coroutines.withTimeoutOrNull(90_000) { done.await() } ?: return@launch
                val title = runCatching { CodexJson.parseToJsonElement(answer).obj().str("title") }.getOrNull()
                    ?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it).trim().take(60) }
                    ?.takeIf { it.isNotBlank() } ?: return@launch
                client.rpc("thread/name/set", buildJsonObject { put("threadId", threadId); put("name", title) }, binding = binding)
                    .onSuccess { backendScope.launch(worker) { conversationCatalog.rename(threadId, title) } }
            } finally {
                titleRuns.remove(temp)
                titleAnswers.remove(temp)
                client.rpc("thread/unsubscribe", buildJsonObject { put("threadId", temp) }, binding = binding)
            }
        }
    }

    /** Codex's own title instructions (its terminal app), at most 960 bytes in all. */
    private fun titlePrompt(subject: String): String {
        val prefix = "Generate a concise, single-line task title of at most 36 characters and under five words where possible. " +
            "Start with an imperative verb. Capitalize only the first word unless the user's language, proper nouns, acronyms, " +
            "or code terms require otherwise. Preserve ticket references exactly. Write in the user's language. " +
            "Do not use quotes, markdown, or trailing punctuation. Do not answer the request.\n\nUser prompt:\n"
        val room = 960 - prefix.toByteArray().size
        val sb = StringBuilder()
        var used = 0
        for (ch in subject.trim()) {
            val n = ch.toString().toByteArray().size
            if (used + n > room) break
            sb.append(ch)
            used += n
        }
        return prefix + sb
    }


    /** Everything that may have been missed while the event stream was down (on [worker]). */
    private suspend fun resync(binding: RustCodexRuntime.Binding?) {
        scheduleHistoryRefresh(binding)
        val id = attachedId?.takeIf { threadOnBinding(it, binding) } ?: return
        effectivePermissionJob?.cancel(); effectivePermissionJob = null
        _effectivePermission.value = null
        sessionPermissionChoices.remove(id)
        requestedPermission.value = "inherit"
        nativeChildParents.clear()
        invalidateNativeChildren(wantedId)
        if (id in created) reload(id)
    }

    private val historyRefreshQueue = ai.antigem.data.agent.HistoryRefreshQueue<RustCodexRuntime.Binding?>(
        backendScope, worker, ::historyKey, { refreshThreads(it) }
    )

    private fun scheduleHistoryRefresh(binding: RustCodexRuntime.Binding?) {
        if (loopJob?.isActive == true) historyRefreshQueue.schedule(binding)
    }

    private fun scheduleRefresh() = historyPublisher.schedule()

    // streaming deltas arrive many times a second: the UI is updated at most every 80 ms
    private fun emitNow() {
        val id = attachedId ?: return
        // a chat opened before the one now wanted: nothing of it goes on screen
        if (wantedId != null && wantedId != id) return
        if (loadingHistory) return
        val mine = pendingAll.values.filter { it.threadId == id }
        val awaiting = mine.filter { !it.isQuestion }.mapNotNull { it.itemId }.toSet()
        val question = mine.firstOrNull { it.isQuestion }?.let { q ->
            CodexTranscript.Question(q.key, q.turnId, q.params.a("questions").orEmpty().mapNotNull { it.obj() },
                isBlocking = q.params["isBlocking"] != JsonPrimitive(false))
        }
        _messages.value = transcript.toChatMessages(id, awaiting, question)
        _pendingApprovals.value = mine.filter { !it.isQuestion }
        _isStreaming.value = transcript.isTurnActive
        _lastPlan.value = if (transcript.isTurnActive) null else transcript.lastPlan
        _runState.value = transcript.buildRunSnapshot(id, awaiting, question, _notice.value)
        _contextState.value = transcript.buildContextWindowState()
        _sessionUsage.value = transcript.buildSessionUsageSummary(id)
    }

    /** Leaves plan mode and asks Codex to carry out the plan it proposed. */
    fun implementPlan() {
        setPlanMode(false)
        _lastPlan.value = null
        sendMessage("Implement the plan.")
    }

    // ------------------------------------------------------------------ helpers

    private fun textInput(text: String) = buildJsonObject {
        put("type", "text"); put("text", text); put("text_elements", JsonArray(emptyList()))
    }

    private fun workspacePath(conv: Conversation): String? = conv.workspaceUri.removePrefix("file://").takeIf { it.startsWith("/") }

    companion object {
        private const val TAG = "CodexBackend"
        /** Live copies kept of chats replying while not on screen. */
        private const val MAX_SHADOWS = 12

        /** The small model Codex's own app names chats with (when the plan offers it; else the chat's model). */
        private const val TITLE_MODEL = "gpt-5.6-luna"
        /** One title of at most 36 characters, as Codex's own app asks for it. */
        private val TITLE_SCHEMA = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("title", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 36) })
            })
            put("required", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("title"))))
            put("additionalProperties", false)
        }

        /** Codex's own commands in the "/" menu of a Codex chat. */
        val BUILTIN_COMMANDS = listOf(
            ai.antigem.data.remote.SlashCommandItem("goal", "/goal", "原生持续目标、预算与进度管理", "app"),
            ai.antigem.data.remote.SlashCommandItem("agents", "/agents", "查看原生子 Agent 及独立执行历史", "app"),
            ai.antigem.data.remote.SlashCommandItem("ps", "/ps", "查看和管理 Codex 原生后台终端", "app"),
            ai.antigem.data.remote.SlashCommandItem("compact", "/compact", "总结此前的对话以释放上下文", "command"),
            ai.antigem.data.remote.SlashCommandItem("review", "/review", "检查尚未提交的改动（或：/review 要检查什么）", "command"),
            ai.antigem.data.remote.SlashCommandItem("plan", "/plan", "计划模式：动手前先规划（或：/plan 任务）", "command"),
            ai.antigem.data.remote.SlashCommandItem("fork", "/fork", "把这个聊天复制成新聊天", "command"),
            ai.antigem.data.remote.SlashCommandItem("model", "/model", "选择模型", "app"),
            ai.antigem.data.remote.SlashCommandItem("status", "/status", "账号、额度限制和设置", "app"),
            ai.antigem.data.remote.SlashCommandItem("mcp", "/mcp", "Codex 可用的 MCP 服务", "app"),
            ai.antigem.data.remote.SlashCommandItem("new", "/new", "新建 Codex 聊天", "app")
        )
    }
}

/** The common questionnaire preserves Codex's native IDs and response order. */
internal fun codexQuestionAnswers(
    questions: List<ai.antigem.domain.model.ChoiceQuestion>,
    responses: List<AskQuestionResponseItemDto>,
): JsonObject? {
    if (questions.size != responses.size || questions.zip(responses).any { (q, r) -> q.prompt != r.question })
        return null
    return buildJsonObject {
        questions.zip(responses).forEach { (q, r) ->
            val values = if (r.skipped == true) emptyList() else
                r.selectedOptionIds.orEmpty() + listOfNotNull(r.writeInResponse?.trim()?.takeIf { it.isNotBlank() }
                    ?.let { "user_note: $it" })
            // The native manual response includes every question, including unanswered ones.
            // An explicit skip-all (including automatic resolution) sends an empty map.
            if (!responses.all { it.skipped == true })
                put(q.id, buildJsonObject { put("answers", JsonArray(values.map { JsonPrimitive(it) })) })
        }
    }
}

/** Standard MCP form mode uses the same flat typed schema as ACP. */
internal fun codexElicitationResponse(params: JsonObject, action: String, content: JsonObject?): JsonObject? {
    if (action !in setOf("accept", "decline", "cancel")) return null
    if (action == "accept" && (content == null || AcpElicitationForm.parse(params)?.accepts(content) != true)) return null
    return buildJsonObject {
        put("action", action)
        put("content", if (action == "accept") content ?: JsonNull else JsonNull)
        put("_meta", JsonNull)
    }
}
