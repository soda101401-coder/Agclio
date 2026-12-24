package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.ToolCall
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Thin Rust-v2 facade for Codex.
 *
 * Session streaming, conversation catalog, approvals, queue, and transcript projection live in
 * [RustAgentChatBackend] (`ProviderId.CODEX`); this facade retains Codex-specific account/limits,
 * native inspection/extensions/MCP, controls, cloud workspace, and settings RPCs.
 */
class CodexSessionFacade(
    internal val application: Application,
    internal val backendScope: CoroutineScope,
    internal val store: ChatSessionStore,
    val prefs: CodexPreferences,
    val rustBackend: RustAgentChatBackend,
    val client: CodexBridgeClient = CodexBridgeClient(context = application),
) : AgentChatOptionsBackend {

    init { client.projectedRuntimeId = rustBackend::sessionRuntimeId }

    val kind: AgentKind = AgentKind.CODEX
    val localTeam = CodexLocalTeam(this)

    // --- Core session flows delegated to RustAgentChatBackend ---
    val conversations: StateFlow<List<Conversation>> = rustBackend.conversations
    val currentConversation: StateFlow<Conversation?> = rustBackend.currentConversation
    val messages: StateFlow<List<ChatMessage>> = rustBackend.messages
    val conversationError: StateFlow<String?> = rustBackend.conversationError
    val isStreaming: StateFlow<Boolean> = rustBackend.isStreaming
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = rustBackend.isStreaming
    val isLoadingConversation: StateFlow<Boolean> = rustBackend.isLoadingConversation
    val runState: StateFlow<AgentRunSnapshot> = rustBackend.runState

    internal val _state = MutableStateFlow(CodexState.CHECKING)
    val state: StateFlow<CodexState> = _state.asStateFlow()
    internal val _status = MutableStateFlow<CodexStatus?>(null)
    val status: StateFlow<CodexStatus?> = _status.asStateFlow()
    internal val _account = MutableStateFlow<CodexAccount?>(null)
    val account: StateFlow<CodexAccount?> = _account.asStateFlow()
    internal val _rateLimits = MutableStateFlow<CodexRateLimits?>(null)
    val rateLimits: StateFlow<CodexRateLimits?> = _rateLimits.asStateFlow()
    internal val _focusedNativeAccount = MutableStateFlow<Pair<String, NativeThreadAccount>?>(null)
    val focusedNativeAccount = _focusedNativeAccount.asStateFlow()
    val chatRateLimits: StateFlow<CodexRateLimits?> = createChatRateLimits()
    internal val _login = MutableStateFlow<CodexLogin?>(null)
    val login: StateFlow<CodexLogin?> = _login.asStateFlow()
    internal val _startingLogin = MutableStateFlow(false)
    val startingLoginState: StateFlow<Boolean> = _startingLogin.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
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
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    internal val _selectedModelId = MutableStateFlow(prefs.model.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
    internal val _efforts = MutableStateFlow<List<String>>(emptyList())
    val efforts: StateFlow<List<String>> = _efforts.asStateFlow()
    internal val preparedEffort = MutableStateFlow<CodexEffortChoice?>(null)
    internal val effortSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    internal val modelSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    internal val planSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    internal fun controlRevisions() = Triple(modelSelectionRevision.get(), effortSelectionRevision.get(), planSelectionRevision.get())
    internal var nativeControlsRevision = 0L
    @Volatile internal var modelEfforts: Map<String, List<String>> = emptyMap()
    @Volatile internal var modelEffortDescriptions: Map<String, Map<String, String>> = emptyMap()
    @Volatile internal var modelDefaultEffort: Map<String, String> = emptyMap()
    @Volatile internal var persistentRestore: PersistentRestore? = null
    @Volatile internal var validatingPermission: Pair<String, Long>? = null
    @Volatile internal var skillPaths: Map<String, String> = emptyMap()
    private val focusedCodexEffort = observeCodexEffort().stateIn(backendScope, SharingStarted.Eagerly, "")
    val effort: StateFlow<String> get() = focusedCodexEffort
    internal data class PersistentRestore(val conversationId: String, val modelId: String, val effort: String)
    internal val permissionSelectionRevision = java.util.concurrent.atomic.AtomicLong()
    internal val requestedPermission = MutableStateFlow("inherit")
    val permissionMode: StateFlow<String> = requestedPermission.asStateFlow()
    internal val _effectivePermission = MutableStateFlow<CodexEffectivePermission?>(null)
    val effectivePermission: StateFlow<CodexEffectivePermission?> = _effectivePermission.asStateFlow()
    internal var effectivePermissionJob: Job? = null
    internal data class PermissionScope(val conversationId: String, val cwd: String?, val host: String, val generation: Long?)
    internal data class ScopedNativePermission(val mode: String, val scope: PermissionScope)
    internal val sessionPermissionChoices = java.util.concurrent.ConcurrentHashMap<String, ScopedNativePermission>()

    val pendingApprovals: StateFlow<List<CodexPending>> = rustBackend.pendingApprovals.map { items ->
        items.map { item ->
            val raw = item.payload.obj()
            CodexPending(
                key = item.requestId,
                method = raw?.str("method") ?: item.kind,
                params = raw?.o("params") ?: raw ?: JsonObject(emptyMap()),
                threadId = raw?.o("params")?.str("threadId") ?: currentConversation.value?.id,
                turnId = raw?.o("params")?.str("turnId"),
                itemId = raw?.o("params")?.str("itemId"),
            )
        }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    val queuedMessages: StateFlow<List<QueuedMessage>> = rustBackend.nativeExt.map { native ->
        val raw = native.obj()?.o("codex")?.a("queued") ?: native.obj()?.a("queued") ?: return@map emptyList()
        raw.mapNotNull { el ->
            val obj = el.obj() ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val text = obj.str("text") ?: obj.str("content").orEmpty()
            QueuedMessage(id = id, text = text)
        }
    }.stateIn(backendScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    internal val nativeModePresets = MutableStateFlow<List<JsonObject>?>(null)
    internal val _planMode = MutableStateFlow<CodexPlanChoice?>(null)
    val planMode: StateFlow<Boolean?> = combine(
        currentConversation, _planMode, sessionControls, RustCodexRuntime.bindingRevision,
    ) { conversation, plan, controls, _ ->
        val thread = conversation?.id ?: return@combine null
        val key = sessionControlsKey(thread)
        plan?.forSession(thread, key?.owner, conversation.workspaceUri, conversation.workingDirectory) ?: key?.let { controls[it]?.plan }
    }.stateIn(backendScope, SharingStarted.Eagerly, null)

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> = observeChatOptionsImpl(modelId)
    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) =
        selectChatOptionImpl(conversationId, modelId, optionId, choiceId)
    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? =
        codexControlBinding(conversationId, modelId, option.scope)
    override fun selectChatOption(request: AgentControlRequest) = selectTypedCodexControl(request)
    override fun selectConfirmedChatOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) =
        selectConfirmedTypedCodexControl(request, onComplete)
    fun observeNextTurnSpeed(modelId: String): Flow<AgentControl?> = observeQuickSpeed(modelId)
    override fun confirmedChatOptionsScope(): Any? =
        currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id?.let { id ->
            Triple(id, defaultAccountScope(), nativeRuntimeId(id))
        }
    override fun selectConfirmedChatOption(
        conversationId: String?, modelId: String, optionId: String, choiceId: String,
        onComplete: (Boolean) -> Unit,
    ) = selectConfirmedChatOptionImpl(conversationId, modelId, optionId, choiceId, onComplete)

    internal val _lastPlan = MutableStateFlow<String?>(null)
    val lastPlan: StateFlow<String?> = _lastPlan.asStateFlow()
    internal val _slashCommands = MutableStateFlow(BUILTIN_COMMANDS)
    val slashCommands = combine(_slashCommands, nativeModePresets, currentConversation) { commands, presets, conv ->
        val canPlan = codexCanStagePlan(conv?.id, presets)
        if (canPlan) commands else commands.filterNot { it.name == "plan" }
    }.stateIn(backendScope, SharingStarted.Eagerly, BUILTIN_COMMANDS)

    internal val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()
    internal val _cliJob = MutableStateFlow<CodexCliJob?>(null)
    val cliJob: StateFlow<CodexCliJob?> = _cliJob.asStateFlow()
    internal val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts

    internal val worker = Dispatchers.Default.limitedParallelism(1)
    internal val attachedId: String?
        get() = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !rustBackend.isDraft(it.id) }?.id
    internal val wantedId: String?
        get() = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id
    internal val created = java.util.Collections.synchronizedSet(HashSet<String>())
    internal val _answeringRequests = MutableStateFlow<Set<String>>(emptySet())
    val answeringRequests = _answeringRequests.asStateFlow()
    internal var loopJob: Job? = null
    internal var limitsJob: Job? = null
    internal val loginAttempts = mutableMapOf<RustCodexRuntime.Binding?, CodexLogin>()
    internal val startingLogin = mutableSetOf<String>()
    internal val earlyLoginCompletions = mutableMapOf<Pair<RustCodexRuntime.Binding?, String>, JsonObject>()
    internal val modelReadRevision = java.util.concurrent.atomic.AtomicLong()
    internal var modelCatalogOwner: Pair<String, String?>? = null
    internal val cloudWorkspace = CodexCloudWorkspace

    // Cloud-only state holders used by CodexCloudWorkspace
    internal val _cloudConversations = MutableStateFlow<List<Conversation>>(emptyList())
    internal val _cloudStreaming = MutableStateFlow(false)
    internal val _cloudRunState = MutableStateFlow(AgentRunSnapshot.IDLE)

    internal fun isFocusedNativeChat(conversation: Conversation? = store.currentConversation.value): Boolean =
        isFocusedNativeChatImpl(conversation)
    internal fun isFocusedDefaultChat(conversation: Conversation? = store.currentConversation.value): Boolean =
        isFocusedDefaultChatImpl(conversation)
    internal fun controlsDefault(binding: RustCodexRuntime.Binding?): Boolean = controlsDefaultImpl(binding)

    fun start() = startImpl()
    fun stop() = stopImpl()
    fun detach() = detachImpl()
    fun onDefaultRuntimeChanged() = onDefaultRuntimeChangedImpl()
    fun retryConnections() = retryConnectionsImpl()
    fun onAppForegrounded() = onAppForegroundedImpl()
    fun resumeEventFeedAfterBackground() = rustBackend.onAppForegrounded()
    suspend fun markInactiveIfIdle() = markInactiveIfIdleImpl()

    suspend fun refreshStatus(showProgress: Boolean = false) = refreshStatusImpl(showProgress)
    suspend fun refreshAccount(ignoreTransientFailure: Boolean = false) = refreshAccountImpl(ignoreTransientFailure)
    suspend fun refreshRateLimits() = refreshRateLimitsImpl()
    internal fun limitsOf(o: JsonObject?): CodexRateLimits? = limitsOfImpl(o)
    internal val cliObserver by lazy { createCliObserver() }
    fun startCliJob(action: String) = cliObserver.start(action)
    fun refreshCliJob() = cliObserver.refresh()
    fun restartServer(onDone: (String?) -> Unit = {}) = restartServerImpl(onDone)
    fun startLogin(deviceCode: Boolean) = startLoginImpl(deviceCode)
    fun cancelLogin() = cancelLoginImpl()
    fun logout() = logoutImpl()
    fun refreshModels() = refreshModelsImpl()

    fun setWorkspaceOfNewChat(path: String) {
        val id = wantedId ?: return
        rustBackend.selectDraftWorkspace(id, path)
    }

    fun setNewChatCloudEnv(envId: String) {
        val current = store.currentConversation.value ?: return
        if (current.agent != AgentKind.CODEX) return
        store.currentConversation.value = current.copy(cloudProjectId = envId.ifBlank { null })
    }

    fun canChangeWorkingDirectory(): Boolean = !AuthPreferences.isRemoteEndpoint()
    fun canChangeWorkspace(conversationId: String): Boolean = rustBackend.isDraft(conversationId)

    fun updateWorkspace(path: String): String? {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return null
        if (!canChangeWorkspace(conv.id)) return "已有消息的 Codex 会话无法更改工作目录。"
        rustBackend.selectDraftWorkspace(conv.id, path)
        return null
    }

    fun changeWorkingDirectory(id: String, directory: String): String? {
        if (!canChangeWorkingDirectory()) return "远程模式不支持修改本地工作目录。"
        val current = store.currentConversation.value?.takeIf { it.id == id } ?: return "Codex 会话已切换。"
        if (rustBackend.isDraft(id)) {
            rustBackend.selectDraftWorkingDirectory(id,directory)
            return null
        }
        val runtimeId=rustBackend.sessionRuntimeId(id) ?: return "请重新打开 Codex 会话后修改工作目录。"
        val binding=ai.antigem.data.local.RustCodexRuntime.existingBinding(application,runtimeId)
            ?: return "Codex 原运行环境尚未就绪。"
        val cwd=runCatching { ai.antigem.data.local.RustCodexRuntime.workingDirectory(application,binding.runtime,directory) }
            .getOrElse { return it.message ?: "Codex 工作目录不可用。" }
        backendScope.launch {
            val result=rustBackend.configureSession(id,kotlinx.serialization.json.buildJsonObject { put("configId","cwd");put("value",cwd) })
            result.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; _toasts.tryEmit(it.message ?: "Codex 工作目录未确认更新。") }
        }
        return null
    }

    fun nativeRuntimeId(threadId: String): String? = rustBackend.sessionRuntimeId(threadId) ?: client.runtimeIdForThread(threadId)

    suspend fun prepareRustCommand(profile: String, command: String, id: String?, params: JsonObject) =
        prepareRustChatCommand(profile, command, id, params)

    data class NativeThreadAccount(val state: CodexState, val account: CodexAccount?, val limits: CodexRateLimits?)
    suspend fun nativeThreadAccount(threadId: String): NativeThreadAccount? = nativeThreadAccountImpl(threadId)
    suspend fun refreshFocusedNativeAccount(threadId: String) = refreshFocusedNativeAccountImpl(threadId)
    suspend fun verifyNativeTuiHandoff(threadId: String): Result<Unit> = verifyNativeTuiHandoffImpl(threadId)
    suspend fun interrupt(threadId: String): Result<Unit> = runCatching {
        val binding = RustCodexRuntime.existingBinding(application, nativeRuntimeId(threadId))
        client.rpc("turn/interrupt", buildJsonObject { put("threadId", threadId) }, timeoutMs = 5_000, binding = binding).getOrThrow()
    }

    fun stopStreaming() = rustBackend.stopStreaming()
    fun forkConversation(id: String) = rustBackend.forkConversation(id)

    suspend fun loadMessages(id: String): List<ChatMessage> {
        if (currentConversation.value?.id == id) return rustBackend.messages.value
        val binding = RustCodexRuntime.existingBinding(application, nativeRuntimeId(id))
        val response = client.rpc("thread/turns/list", buildJsonObject {
            put("threadId", id)
            put("limit", 50)
            put("itemsView", "full")
            put("sortDirection", "desc")
        }, timeoutMs = 10_000, binding = binding).getOrNull()?.obj() ?: return emptyList()
        val turns = response.a("data").orEmpty().mapNotNull { it.obj() }.asReversed()
        return projectSimpleCodexTurns(id, turns)
    }

    fun selectModel(modelId: String) {
        selectModelImpl(modelId)
        rustBackend.selectModel(modelId)
    }

    fun selectNativeServiceTier(tier: String?) = selectNativeServiceTierImpl(tier)

    suspend fun switchModelOf(threadId: String, modelId: String): Result<Unit> = runCatching {
        val conv = conversations.value.firstOrNull { it.id == threadId }
        val cwd = conv?.let { executionDirectory(it) }
        val binding = RustCodexRuntime.existingBinding(application, nativeRuntimeId(threadId))
        client.rpc("thread/config/update", buildJsonObject {
            put("threadId", threadId)
            put("model", modelId)
            cwd?.let { put("cwd", it) }
        }, timeoutMs = 10_000, binding = binding).getOrThrow()
    }

    fun setPersistentMode(conversationId: String, modelId: String, enabled: Boolean) =
        setPersistentModeImpl(conversationId, modelId, enabled)

    fun setPlanMode(on: Boolean?, expectedConversationId: String? = currentConversation.value?.id): Boolean =
        selectCodexMode(expectedConversationId, when (on) { true -> "plan"; false -> "build"; null -> "inherit" })

    internal data class ResolvedCodexTurnControls(
        val params: JsonObject,
        val collaborationMode: JsonObject?,
    )

    fun setPermissionMode(mode: String, expectedConversationId: String? = null) =
        setPermissionModeImpl(mode, expectedConversationId)

    suspend fun setNativePermissionProfile(id: String, expectedConversationId: String? = null): Result<Unit> =
        setNativePermissionProfileImpl(id, expectedConversationId)

    enum class AppCommand { MODEL_PICKER, SETTINGS, MCP, NEW_CHAT, GOAL, BACKGROUND_TERMINALS, SUBAGENTS }
    fun appCommand(text: String): AppCommand? = appCommandImpl(text)

    suspend fun dispatchGoal(id: String, argument: String, objective: Boolean, budget: Long?) =
        dispatchBoundGoal(id, argument, objective, budget)

    data class NativeGoal(
        val threadId: String, val objective: String, val status: String,
        val tokenBudget: Long?, val tokensUsed: Long, val timeUsedSeconds: Long,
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
    fun goalAction(argument: String, objective: Boolean = false, tokenBudget: Long? = null, quiet: Boolean = false) =
        goalActionImpl(argument, objective, tokenBudget, quiet)

    data class NativeHook(
        val key: String, val event: String, val handlerType: String, val handler: String?,
        val source: String, val sourcePath: String, val cwd: String, val matcher: String?,
        val timeoutSec: Long?, val enabled: Boolean?, val managed: Boolean,
        val trustStatus: String, val currentHash: String?,
    )
    data class NativeHooks(val hooks: List<NativeHook>, val diagnostics: List<String>)
    suspend fun nativeHooks(binding: RustCodexRuntime.Binding? = null): Result<NativeHooks> = nativeHooksImpl(binding)
    suspend fun setNativeHookEnabled(hook: NativeHook, enabled: Boolean): Result<Unit> =
        writeNativeHookState(hook, "enabled", JsonPrimitive(enabled))
    suspend fun trustNativeHook(hook: NativeHook): Result<Unit> = trustNativeHookImpl(hook)

    data class NativeFeature(
        val name: String, val stage: String, val title: String, val description: String,
        val enabled: Boolean, val defaultEnabled: Boolean,
    )
    data class NativeFeatureWrite(val features: List<NativeFeature>, val overridden: Boolean)
    suspend fun nativeFeatures(binding: RustCodexRuntime.Binding? = null, settingsTarget: String? = null): Result<List<NativeFeature>> =
        nativeFeaturesImpl(binding, settingsTarget)
    suspend fun setNativeFeature(name: String, enabled: Boolean, settingsTarget: String = mcpSettingsTarget()): Result<NativeFeatureWrite> =
        setNativeFeatureImpl(name, enabled, settingsTarget)

    data class NativePermissionProfile(val id: String, val description: String?, val allowed: Boolean)
    data class NativePolicy(
        val profiles: List<NativePermissionProfile>?,
        val restrictions: Map<String, String>,
        val featureRequirements: Map<String, Boolean>,
        val diagnostics: List<String>,
    )
    fun nativePermissionNeedsReview(): Boolean = nativePermissionNeedsReviewImpl()
    suspend fun resolvePermissionCatalog(
        policy: NativePolicy,
        mode: String = permissionMode.value,
        needsReview: Boolean = nativePermissionNeedsReview(),
    ): RustPermissionManager.CatalogResult? = resolvePermissionCatalogImpl(policy, mode, needsReview)
    suspend fun nativePolicy(binding: RustCodexRuntime.Binding? = null, settingsTarget: String? = null): Result<NativePolicy> =
        nativePolicyImpl(binding, settingsTarget)

    data class NativeRemoteStatus(val status: String, val serverName: String, val environmentId: String?)
    data class NativeRemoteClient(val id: String, val name: String, val device: String?, val platform: String?, val lastSeen: Long?)
    class NativeRemotePairing internal constructor(val manualCode: String, val environmentId: String, val expiresAt: Long)
    suspend fun nativeRemoteStatus(binding: RustCodexRuntime.Binding? = null): Result<NativeRemoteStatus> =
        client.rpc("remoteControl/status/read", binding = binding).mapCatching { parseNativeRemoteStatus(it) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    suspend fun setNativeRemoteEnabled(enabled: Boolean): Result<NativeRemoteStatus> = setNativeRemoteEnabledImpl(enabled)
    suspend fun nativeRemotePairing(): Result<NativeRemotePairing> = nativeRemotePairingImpl()
    suspend fun nativeRemotePairingClaimed(pairing: NativeRemotePairing): Result<Boolean> = nativeRemotePairingClaimedImpl(pairing)
    suspend fun nativeRemoteClients(environmentId: String): Result<List<NativeRemoteClient>> = nativeRemoteClientsImpl(environmentId)
    suspend fun revokeNativeRemoteClient(environmentId: String, clientId: String): Result<Unit> = revokeNativeRemoteClientImpl(environmentId, clientId)

    data class NativeBackgroundTerminal(
        val itemId: String, val processId: String, val command: String, val cwd: String,
        val osPid: Long?, val cpuPercent: Double?, val rssKb: Long?,
        internal val generation: Long? = null,
    )
    internal fun requireCurrentCodexThread(threadId: String) = requireCurrentCodexThreadImpl(threadId)

    data class NativeInstructionField(val key: String, val flag: Boolean, val reported: Boolean, val effective: String?, val userValue: String?)
    data class NativeInstructionSettings(
        val fields: List<NativeInstructionField>, val configFile: String,
        internal val version: String, internal val generation: Long?, internal val settingsTarget: String,
    )
    data class NativeInstructionWrite(val settings: NativeInstructionSettings, val overridden: Boolean)
    data class PromptSection(val role: String, val text: String)
    suspend fun promptInputSections(target: String? = null): Result<List<PromptSection>> = promptInputSectionsImpl(target)
    suspend fun writeModelInstructions(text: String?, target: String = mcpSettingsTarget()): Result<NativeInstructionWrite> =
        writeModelInstructionsImpl(text, target)
    internal val nativeInstructionKeys = createNativeInstructionKeys()
    suspend fun nativeInstructionSettings(target: String = mcpSettingsTarget()): Result<NativeInstructionSettings> = runCatching {
        readInstructionSettings(mcpBinding(null, target), target)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    suspend fun writeNativeInstruction(expected: NativeInstructionSettings, key: String, value: String?): Result<NativeInstructionWrite> =
        writeNativeInstructionImpl(expected, key, value)

    data class NativeMemoryStatus(val consolidatedThreads: Int, val ready: Boolean)
    data class NativeMemorySummary(
        val threadId: String, val summary: String?, internal val generation: Long,
        internal val account: CodexAccount?, val storageScope: String,
    )
    data class NativeMemorySettings(
        val useMemories: Boolean?, val generateMemories: Boolean?, val featureEnabled: Boolean?,
        internal val configFile: String, internal val version: String,
        internal val generation: Long, internal val account: CodexAccount?,
    )
    data class NativeMemorySettingsWrite(val settings: NativeMemorySettings, val overridden: Boolean)
    suspend fun nativeMemorySettings(): Result<NativeMemorySettings> = nativeMemorySettingsImpl()
    suspend fun setNativeMemorySetting(expected: NativeMemorySettings, generate: Boolean, enabled: Boolean): Result<NativeMemorySettingsWrite> =
        setNativeMemorySettingImpl(expected, generate, enabled)
    suspend fun shareNativeMemoryExcerpt(expected: NativeMemorySummary, excerpt: String): Result<Boolean> =
        shareNativeMemoryExcerptImpl(expected, excerpt)
    suspend fun nativeMemoryStatus(): Result<NativeMemoryStatus> = nativeMemoryStatusImpl()
    suspend fun nativeMemorySummary(): Result<NativeMemorySummary> = nativeMemorySummaryImpl()

    suspend fun nativeBackgroundTerminals(threadId: String, binding: RustCodexRuntime.Binding? = null): Result<List<NativeBackgroundTerminal>> =
        nativeBackgroundTerminalsImpl(threadId, binding)
    suspend fun terminateNativeBackgroundTerminal(threadId: String, terminal: NativeBackgroundTerminal): Result<Boolean> =
        terminateNativeBackgroundTerminalImpl(threadId, terminal)
    suspend fun cleanNativeBackgroundTerminals(threadId: String): Result<Unit> = cleanNativeBackgroundTerminalsImpl(threadId)

    data class NativeChild(val id: String, val title: String, val role: String?, val model: String?, val status: String, val archived: Boolean)
    data class NativeChildInventory(val children: List<NativeChild>, val truncated: Boolean)
    data class NativeChildHistory(val messages: List<ChatMessage>, val truncated: Boolean, val status: String)
    internal val nativeChildParents = java.util.concurrent.ConcurrentHashMap<String, String>()
    internal val _nativeChildrenRevision = MutableStateFlow(0L)
    val nativeChildrenRevision: StateFlow<Long> = _nativeChildrenRevision.asStateFlow()
    suspend fun nativeChildren(parentId: String): Result<NativeChildInventory> = nativeChildrenImpl(parentId)
    suspend fun nativeChildHistory(parentId: String, childId: String): Result<NativeChildHistory> = nativeChildHistoryImpl(parentId, childId)

    data class NativeRuleFile(val path: String, val layer: String, val bindingId: String, val cwd: String?)
    data class NativeRuleInventory(val files: List<NativeRuleFile>, val diagnostics: List<String>, val truncated: Boolean)
    data class NativeRuleEvaluation(val decision: String?, val matches: String)
    suspend fun nativeRuleFiles(): Result<NativeRuleInventory> = runCatching {
        withRuleBinding { binding -> ruleInventory(binding) }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    suspend fun nativeRuleText(file: NativeRuleFile): Result<String> = nativeRuleTextImpl(file)
    suspend fun evaluateNativeRule(file: NativeRuleFile, expectedText: String, tokens: List<String>): Result<NativeRuleEvaluation> =
        evaluateNativeRuleImpl(file, expectedText, tokens)

    internal var skillsJob: Job? = null
    data class NativeSkill(
        val name: String, val path: String, val description: String,
        val scope: String?, val enabled: Boolean?, val pluginId: String? = null, val defaultPrompt: String? = null,
    )
    fun nativePluginSettingsCwd(binding: RustCodexRuntime.Binding?): String? = nativePluginSettingsCwdImpl(binding)
    suspend fun nativeSkills(force: Boolean = true, settingsTarget: String? = null): Result<List<NativeSkill>> =
        nativeSkillsImpl(force, settingsTarget)
    suspend fun setNativeSkillEnabled(path: String, enabled: Boolean, settingsTarget: String = mcpSettingsTarget()): Result<Unit> =
        setNativeSkillEnabledImpl(path, enabled, settingsTarget)
    fun refreshSkills(force: Boolean = true, includeExtensions: Boolean = false) = refreshSkillsImpl(force, includeExtensions)

    fun compact() = compactImpl()
    fun startReview(instructions: String?) = startReviewImpl(instructions)

    fun regenerate(assistantMessageId: String) {
        val id = attachedId ?: return
        val messages = rustBackend.messages.value
        val index = messages.indexOfFirst { it.id == assistantMessageId && it.role == MessageRole.ASSISTANT }
        if (index < 0) return
        val target = messages.subList(0, index).lastOrNull { it.role == MessageRole.USER } ?: return
        rustBackend.dispatchNativeAction(id, "regenerate", buildJsonObject {
            put("messageId", assistantMessageId)
            put("userMessageId", target.id)
        })
    }

    data class McpServer(
        val name: String, val config: JsonObject, val status: String?, val error: String?,
        val toolCount: Int, val authStatus: String? = null,
        val configurable: Boolean = true, val pluginId: String? = null, val httpOrigin: String? = null,
    )
    internal val _mcpAuthEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val mcpAuthEvents: SharedFlow<String> = _mcpAuthEvents
    fun mcpSettingsTarget(): String = defaultAccountScope()
    suspend fun mcpList(threadId: String? = null, expectedTarget: String = mcpSettingsTarget()): Result<List<McpServer>> =
        mcpListImpl(threadId, expectedTarget)
    suspend fun startMcpOAuth(name: String, threadId: String? = null, expectedTarget: String = mcpSettingsTarget()): Result<String> =
        startMcpOAuthImpl(name, threadId, expectedTarget)
    suspend fun configuredMcpServers(binding: RustCodexRuntime.Binding? = null, cwd: String? = null): Result<JsonObject> =
        configuredMcpServersImpl(binding, cwd)
    suspend fun mcpServerNames(): Result<Set<String>> = mcpServerNamesImpl()
    suspend fun addLocalMcp(
        name: String, command: List<String>, env: Map<String, String>,
        expectedTarget: String = mcpSettingsTarget(), threadId: String? = null,
        enabled: Boolean? = null, editing: Boolean = false,
    ): Result<Unit> = addLocalMcpImpl(name, command, env, expectedTarget, threadId, enabled, editing)
    suspend fun addRemoteMcp(
        name: String, url: String, headers: Map<String, String>,
        expectedTarget: String = mcpSettingsTarget(), threadId: String? = null,
        enabled: Boolean? = null, editing: Boolean = false,
    ): Result<Unit> = addRemoteMcpImpl(name, url, headers, expectedTarget, threadId, enabled, editing)
    suspend fun removeMcp(name: String, expectedTarget: String = mcpSettingsTarget(), threadId: String? = null): Result<Unit> =
        writeMcp(name, JsonNull, expectedTarget, threadId)

    // --- Approvals, questions, elicitations & queue via RustAgentChatBackend ---
    private fun answerRequest(key: String, payload: JsonElement) {
        rustBackend.respondApproval(key, result = payload)
    }

    fun replyCommandDecision(key: String, decision: JsonElement) {
        val pending = pendingApprovals.value.firstOrNull { it.key == key } ?: return
        val reply = codexApprovalDecision(pending, decision) ?: return
        answerRequest(key, reply)
    }

    fun approve(key: String, always: Boolean = false) {
        val pending = pendingApprovals.value.firstOrNull { it.key == key } ?: return
        val reply = codexApprovalReply(pending, allow = true, forSession = always) ?: return
        answerRequest(key, reply)
    }

    fun approveRule(key: String) {
        val pending = pendingApprovals.value.firstOrNull { it.key == key } ?: return
        val reply = codexApprovalRuleReply(pending) ?: return
        answerRequest(key, reply)
    }

    fun deny(key: String, feedback: String? = null) {
        val pending = pendingApprovals.value.firstOrNull { it.key == key } ?: return
        val base = codexApprovalReply(pending, allow = false) ?: return
        val reply = if (!feedback.isNullOrBlank()) buildJsonObject {
            base.forEach { (k, v) -> put(k, v) }
            put("feedback", feedback)
        } else base
        answerRequest(key, reply)
    }

    fun replyElicitation(key: String, action: String, content: JsonObject?) {
        val pending = pendingApprovals.value.firstOrNull { it.key == key } ?: return
        val reply = codexElicitationResponse(pending.params, action, content) ?: return
        answerRequest(key, reply)
    }

    fun approveTool(toolCall: ToolCall) {
        val key = pendingApprovals.value.firstOrNull { it.itemId == toolCall.id || it.key == toolCall.id }?.key ?: return
        approve(key)
    }

    fun rejectTool(toolCall: ToolCall, reason: String?) {
        val key = pendingApprovals.value.firstOrNull { it.itemId == toolCall.id || it.key == toolCall.id }?.key ?: return
        deny(key, reason)
    }

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) {
        val pending = pendingApprovals.value.firstOrNull {
            it.isQuestion && (CodexTranscript.questionToolId(it.key) == toolCall.id || it.key == toolCall.id)
        } ?: return
        val rawQuestions = pending.params.a("questions").orEmpty().mapNotNull { it.obj() }
        val questionnaire = codexQuestionnaire(CodexTranscript.Question(pending.key, pending.turnId, rawQuestions)) ?: return
        val answers = codexQuestionAnswers(questionnaire.questions, responses) ?: return
        answerRequest(pending.key, buildJsonObject { put("answers", answers) })
    }

    fun cancelChoices(toolCall: ToolCall) {
        val pending = pendingApprovals.value.firstOrNull {
            it.isQuestion && (CodexTranscript.questionToolId(it.key) == toolCall.id || it.key == toolCall.id)
        } ?: return
        answerRequest(pending.key, buildJsonObject { put("answers", JsonObject(emptyMap())) })
    }

    fun sendQueuedNow(id: String) {
        val sid = attachedId ?: return
        rustBackend.dispatchNativeAction(sid, "send_queued_now", buildJsonObject { put("id", id) })
    }

    fun deleteQueued(id: String) {
        val sid = attachedId ?: return
        rustBackend.dispatchNativeAction(sid, "delete_queued", buildJsonObject { put("id", id) })
    }

    internal fun textInput(text: String) = buildJsonObject {
        put("type", "text")
        put("text", text)
    }

    internal fun workspacePath(conv: Conversation): String? =
        conv.workspaceUri.removePrefix("file://").takeIf { it.startsWith("/") }

    internal fun threadOnBinding(id: String, binding: RustCodexRuntime.Binding?): Boolean =
        binding == null || client.runtimeIdForThread(id) == binding.runtime.identity.id

    internal fun executionDirectory(
        conversation: Conversation,
        pinnedRuntime: ai.antigem.data.local.RuntimeEnvironment? = null,
    ): String? {
        val project = workspacePath(conversation)
        val runtimeId = client.runtimeIdForThread(conversation.id)
        val runtime = pinnedRuntime ?: RustCodexRuntime.runtimeForPaths(application, runtimeId)
        val requested = conversation.workingDirectory?.takeIf { it.isNotBlank() } ?: project
        if (runtime != null) return RustCodexRuntime.workingDirectory(application, runtime, requested)
        check(runtimeId == null) { "此会话所属的 Codex 环境不可用：$runtimeId" }
        if (!canChangeWorkingDirectory()) return project
        return requested.orEmpty().ifEmpty { LocalEnvironmentManager.getHomeDir(application).absolutePath }
    }

    companion object {
        internal const val TAG = "CodexBackend"
        val BUILTIN_COMMANDS = createCodexBuiltinCommands()
    }
}

internal fun projectSimpleCodexTurns(conversationId: String, turns: List<JsonObject>): List<ChatMessage> {
    val out = mutableListOf<ChatMessage>()
    var seq = 0
    for (turn in turns) {
        val turnId = turn.str("id") ?: "t$seq"
        val items = turn.a("items").orEmpty().mapNotNull { it.obj() }
        for (item in items) {
            val type = item.str("type").orEmpty()
            val itemId = item.str("id") ?: "${turnId}_$seq"
            when (type) {
                "userMessage" -> {
                    val text = item.a("content").orEmpty().mapNotNull { it.obj()?.str("text") }
                        .joinToString("\n").trim()
                    if (text.isNotEmpty()) {
                        out += ChatMessage(id = itemId, conversationId = conversationId, role = MessageRole.USER, content = text, sequence = seq++)
                    }
                }
                "agentMessage" -> {
                    val text = item.str("text").orEmpty().trim()
                    if (text.isNotEmpty()) {
                        out += ChatMessage(id = itemId, conversationId = conversationId, role = MessageRole.ASSISTANT, content = text, sequence = seq++)
                    }
                }
            }
        }
    }
    return out
}
