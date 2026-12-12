package ai.antigem.data.agent.opencode

import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.withDraftWorkspace
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.HistoryReadTracker
import ai.antigem.data.agent.NativeConversationCatalog
import ai.antigem.data.agent.AgentCliJobObserver
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.ToolCall
import ai.antigem.data.agent.claude.BridgeStartup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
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

/**
 * OpenCode chat backend. The bridge runs one `opencode serve` for every OpenCode chat; this class reads sessions and
 * their messages from its API, follows its live event stream (one connection for all chats), and sends prompts,
 * stops, approvals and answers. [OpenCodeTranscript] turns the open chat into the shared chat UI's messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OpenCodeChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: OpenCodePreferences,
    val client: OpenCodeBridgeClient = OpenCodeBridgeClient(context = application),
) : AgentChatBackend, AgentChatOptionsBackend {

    override val kind = AgentKind.OPENCODE

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    // OpenCode keeps its own message state like Claude: the other agents never touch it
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

    private val _state = MutableStateFlow(OpenCodeState.CHECKING)
    val state: StateFlow<OpenCodeState> = _state.asStateFlow()
    private val _status = MutableStateFlow<OpenCodeStatus?>(null)
    /** The bridge's last status answer (version, binary, error). */
    val status: StateFlow<OpenCodeStatus?> = _status.asStateFlow()

    private val _allModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** Every model OpenCode offers, including the ones turned off in Settings → OpenCode → Providers. */
    val allModels: StateFlow<List<AiModel>> = _allModels.asStateFlow()
    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** The models in the picker: [allModels] minus the turned-off models and providers. */
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    /** OpenCode's default model ("provider/model"), from the last model refresh. */
    private var defaultModelId: String? = null
    val hiddenModels: StateFlow<Set<String>> = prefs.hiddenModels
    val hiddenProviders: StateFlow<Set<String>> = prefs.hiddenProviders
    private val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()
    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    private val _selectedModelId = MutableStateFlow(prefs.model.value)
    /** "provider/model" of the chat on screen (blank until OpenCode's default is known). */
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
    private val _providers = MutableStateFlow<List<OpenCodeProviderInfo>>(emptyList())
    val providers: StateFlow<List<OpenCodeProviderInfo>> = _providers.asStateFlow()

    private data class ModelSpeed(val baseId: String, val label: String, val faster: Boolean)
    private val _modelSpeeds = MutableStateFlow<Map<String, ModelSpeed>>(emptyMap())
    private val _modelVariants = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    /** Each model's thinking levels ("provider/model" → OpenCode's variant ids: "low", "high", "none"…), from the model list. */
    val modelVariants: StateFlow<Map<String, List<String>>> = _modelVariants.asStateFlow()
    /** Per-model token limits ("provider/model" → limit.{context,input,output}), from the model list. */
    @Volatile private var modelLimits: Map<String, OpenCodeModelLimits> = emptyMap()
    /** Compaction buffer config from OpenCode's `/config` endpoint (if exposed). */
    @Volatile private var compactionConfig: OpenCodeCompactionConfig? = null
    private val _variant = MutableStateFlow<String?>(null)
    private val draftVariantChoice = MutableStateFlow<String?>(null)
    /** Thinking level of the chat on screen (a variant of its model); null = the model's default. */
    val variant: StateFlow<String?> = _variant.asStateFlow()

    private val _agents = MutableStateFlow<List<OpenCodeAgent>>(emptyList())
    val agents: StateFlow<List<OpenCodeAgent>> = _agents.asStateFlow()

    /** Existing sessions with missing ownership must not use the default catalog. */
    private val created = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun requiresFocusedCatalog(conv: Conversation?): Boolean =
        !AuthPreferences.isRemoteEndpoint() && conv?.agent == AgentKind.OPENCODE &&
            conv.acpProvider == null && !conv.paseo &&
            (client.sessionRuntimeId(conv.id) != null || conv.id in created)

    private data class FocusedCatalog(
        val sessionId: String,
        val location: OpenCodeBridgeClient.McpLocation,
        val connected: List<String>,
        val models: List<AiModel>,
        val variants: Map<String, List<String>>,
        val speeds: Map<String, ModelSpeed>,
        val limits: Map<String, OpenCodeModelLimits>,
        val agents: List<OpenCodeAgent>
    )
    private val focusedCatalog = MutableStateFlow<FocusedCatalog?>(null)
    private val focusedCatalogError = MutableStateFlow<Pair<String, String>?>(null)
    private val focusedCatalogLoading = MutableStateFlow<String?>(null)
    val chatModelsError = combine(store.currentConversation, modelsError, focusedCatalogError) { conv, error, focused ->
        if (requiresFocusedCatalog(conv)) focused?.takeIf { it.first == conv?.id }?.second else error
    }.stateIn(backendScope, SharingStarted.Eagerly, null)
    val chatIsRefreshingModels = combine(store.currentConversation, isRefreshingModels, focusedCatalogLoading) { conv, loading, focused ->
        if (requiresFocusedCatalog(conv)) focused == conv?.id else loading
    }.stateIn(backendScope, SharingStarted.Eagerly, false)
    private fun focusedCatalogFor(id: String?) = focusedCatalog.value?.takeIf { it.sessionId == id }
    val chatAvailableModels = combine(store.currentConversation, availableModels, focusedCatalog, hiddenProviders, hiddenModels) { conv, defaults, focus, providers, hidden ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.models.orEmpty().filter { providerOf(it.id) !in providers && it.id !in hidden }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())
    val chatModelVariants = combine(store.currentConversation, modelVariants, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.variants.orEmpty()
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyMap())
    private fun currentModelSpeeds(): Map<String, ModelSpeed> {
        val conv = store.currentConversation.value
        return if (!requiresFocusedCatalog(conv)) _modelSpeeds.value
        else focusedCatalogFor(conv?.id)?.speeds.orEmpty()
    }

    private fun observeModelSpeeds() = combine(store.currentConversation, _modelSpeeds, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.speeds.orEmpty()
    }

    fun observeSpeedBaseIds(): Flow<Map<String, String>> =
        observeModelSpeeds().map { speeds -> speeds.mapValues { it.value.baseId } }

    private fun speedChoices(modelId: String, speeds: Map<String, ModelSpeed>, models: List<AiModel>): List<AgentControlChoice> {
        val base = speeds[modelId]?.baseId ?: modelId
        val available = models.map { it.id }.toSet()
        if (base !in available) return emptyList()
        val related = speeds.filter { (id, speed) -> id in available && speed.baseId == base && id != base }
        if (related.isEmpty()) return emptyList()
        fun choices(faster: Boolean) = related.entries.filter { it.value.faster == faster }
            .map { AgentControlChoice(it.key, it.value.label) }
        return choices(false) + AgentControlChoice(base, "标准") + choices(true)
    }

    val chatAgents = combine(store.currentConversation, agents, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.agents.orEmpty()
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())
    private val _agent = MutableStateFlow(prefs.agent.value)
    /** Agent of the chat on screen (build / plan / …). */
    val agent: StateFlow<String> = _agent.asStateFlow()
    private val effectivePermissionMode = MutableStateFlow("")
    val permissionMode: StateFlow<String> = effectivePermissionMode.asStateFlow()

    private fun observePermissionCatalog(): Flow<RustPermissionManager.CatalogResult?> =
        LocalServerManager.rustHostStatus
            .map { LocalServerManager.rustHostConnection().generation }
            .distinctUntilChanged()
            .flatMapLatest { generation ->
                flow {
                    emit(null)
                    if (generation != null) {
                        val catalog = try {
                            RustPermissionManager.catalog("opencode")
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) { null }
                        emit(catalog)
                    }
                }
            }

    private fun agentChoices(agents: List<OpenCodeAgent>) = agents.map {
        AgentControlChoice(it.id, it.name.replaceFirstChar { ch -> ch.uppercase() }, it.description)
    }

    private fun defaultPermissionChoice(id: String): AgentControlChoice? {
        val (label, description) = when (id) {
            OpenCodePreferences.MODE_AUTO -> R.string.agent_permission_allow_all to
                R.string.agent_permission_commands_edits_and_web_access_run_without_asking
            OpenCodePreferences.MODE_DEFAULT -> R.string.agent_permission_opencode_rules to
                R.string.agent_permission_opencode_s_own_rules_from_its_config_by_default_most_tools
            OpenCodePreferences.MODE_ASK -> R.string.agent_permission_ask_first to
                R.string.agent_permission_ask_before_commands_file_changes_and_web_access_reading_th
            else -> return null
        }
        return AgentControlChoice(id, application.getString(label), application.getString(description))
    }

    /** Defaults change only the preferences used when creating future sessions. */
    fun observeDefaultChatOptions(): Flow<List<AgentControl>> =
        combine(agents, prefs.agent, prefs.permissionMode, observePermissionCatalog()) { nativeAgents, selectedAgent, selectedMode, catalog ->
            listOf(
                AgentControl("permission", "新会话默认审批", selectedMode,
                    catalog?.options.orEmpty().filter { it.supported }.mapNotNull { defaultPermissionChoice(it.id) },
                    category = "permission", scope = AgentControlScope.GLOBAL),
                AgentControl("mode", application.getString(R.string.open_code_settings_screen_agent_for_new_chats),
                    selectedAgent, agentChoices(nativeAgents), category = "mode", scope = AgentControlScope.GLOBAL)
            ).filter { it.choices.isNotEmpty() }
        }

    fun selectDefaultChatOption(optionId: String, choiceId: String) {
        val draft = store.currentConversation.value?.takeIf {
            it.agent == AgentKind.OPENCODE && it.acpProvider == null && !it.paseo && it.id !in created
        }
        when (optionId) {
            "mode" -> if (agents.value.any { it.id == choiceId }) {
                prefs.setAgent(choiceId)
                if (draft != null) {
                    _agent.value = choiceId
                    if (draftVariantChoice.value == "inherit-model-variant") {
                        _variant.value = rememberedVariant(_selectedModelId.value)
                    }
                }
            }
            "permission" -> if (defaultPermissionChoice(choiceId) != null) {
                prefs.setPermissionMode(choiceId)
                if (draft != null) {
                    effectivePermissionMode.value = choiceId
                }
            }
        }
    }

    /** On-demand native capabilities for the focused model. No persistent extra subscription. */
    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> {
        val permissionChoices = observePermissionCatalog().map { catalog ->
            catalog?.shortcuts.orEmpty().map { AgentControlChoice(it.id, it.id, permissionKind = it.kind) }
        }
        val permission = combine(permissionMode, permissionChoices) { mode, choices ->
            AgentControl("permission", when (mode) {
                "" -> "权限 · 待同步"
                "custom" -> "权限 · 自定义"
                else -> "权限"
            }, mode, choices, category = "permission")
        }
        val selection = combine(variant, draftVariantChoice) { actual, draftChoice -> actual to draftChoice }
        val controls = combine(chatAgents, agent, chatModelVariants, selection, permission) { agents, activeAgent, variants, selected, permissions ->
            val (activeVariant, _) = selected
            val levels = variants[modelId].orEmpty()
            buildList {
                add(AgentControl("mode", "模式", activeAgent,
                    agentChoices(agents),
                    category = "mode"))
                // OpenCode variants may contain arbitrary model parameters, not just reasoning.
                val reasoningLevels = levels.isNotEmpty() && levels.all { it.lowercase() in setOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "maximum", "ultra") }
                if (levels.isNotEmpty()) add(AgentControl("reasoning", if (reasoningLevels) "推理" else "模型变体",
                    activeVariant?.takeIf { it in levels } ?: "default-model-variant",
                    listOf(AgentControlChoice("default-model-variant", "默认")) + levels.map { level ->
                        AgentControlChoice(level, level)
                    }, category = if (reasoningLevels) "thought_level" else "model_config",
                    placement = ai.antigem.data.agent.AgentControlPlacement.QUICK))
                add(permissions)
            }.filter { it.choices.isNotEmpty() }
        }
        val speeds = observeModelSpeeds()
        return combine(controls, speeds, chatAvailableModels) { options, nativeSpeeds, models ->
            val choices = speedChoices(modelId, nativeSpeeds, models)
            if (choices.isEmpty()) options else options + AgentControl("speed", "速度", modelId, choices, category = "speed")
        }
    }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val conv = store.currentConversation.value
        if (conv?.id != conversationId || (conv != null &&
                (conv.agent != kind || conv.acpProvider != null || conv.paseo))) return
        when (optionId) {
            "mode" -> if (chatAgents.value.any { it.id == choiceId }) selectAgent(choiceId)
            "reasoning" -> if (_selectedModelId.value == modelId) {
                if (choiceId == "inherit-model-variant" && conv != null && conv.id !in created) {
                    prefs.clearVariant(modelId)
                    draftVariantChoice.value = "inherit-model-variant"
                    _variant.value = rememberedVariant(modelId)
                } else if (choiceId == "default-model-variant" || choiceId in chatModelVariants.value[modelId].orEmpty()) {
                    setVariant(choiceId.takeUnless { it == "default-model-variant" })
                }
            }
            "speed" -> if (_selectedModelId.value == modelId && choiceId != modelId &&
                speedChoices(modelId, currentModelSpeeds(), chatAvailableModels.value).any { it.id == choiceId }) {
                val selectedVariant = _variant.value?.takeIf { it in chatModelVariants.value[choiceId].orEmpty() }
                if (conv != null && conv.id in created) updateSessionModel(conv, choiceId, selectedVariant)
                else {
                    val inherited = draftVariantChoice.value == "inherit-model-variant"
                    selectModel(choiceId)
                    if (inherited) {
                        prefs.clearVariant(choiceId)
                        draftVariantChoice.value = "inherit-model-variant"
                        _variant.value = rememberedVariant(choiceId)
                    } else setVariant(selectedVariant)
                }
            }
            "permission" -> if (choiceId in setOf(OpenCodePreferences.MODE_ASK, OpenCodePreferences.MODE_DEFAULT, OpenCodePreferences.MODE_AUTO))
                setPermissionMode(choiceId)
        }
    }

    private val _pendingForms = MutableStateFlow<List<OpenCodeTranscript.Form>>(emptyList())
    val pendingForms = _pendingForms.asStateFlow()
    private val _pendingPermissions = MutableStateFlow<List<OpenCodeTranscript.Permission>>(emptyList())
    val pendingPermissions: StateFlow<List<OpenCodeTranscript.Permission>> = _pendingPermissions.asStateFlow()

    data class ChildInteraction(val parentId: String, val sessionId: String, val title: String,
        val needsApproval: Boolean, val needsInput: Boolean)
    private val _childInteractions = MutableStateFlow<List<ChildInteraction>>(emptyList())
    val childInteractions = _childInteractions.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Retry / compaction notice of the chat on screen. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _cliJob = MutableStateFlow<OpenCodeCliJob?>(null)
    /** The last install / update of OpenCode started from the app. */
    val cliJob: StateFlow<OpenCodeCliJob?> = _cliJob.asStateFlow()

    private val _connectedProviders = MutableStateFlow<List<String>>(emptyList())
    /** Names of the built-in providers that have a saved key (OpenCode's own free models need none). */
    val connectedProviders: StateFlow<List<String>> = _connectedProviders.asStateFlow()
    val chatConnectedProviders = combine(store.currentConversation, connectedProviders, focusedCatalog) { conv, defaults, focus ->
        if (!requiresFocusedCatalog(conv)) defaults
        else focus?.takeIf { it.sessionId == conv?.id }?.connected.orEmpty()
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts
    private val _mcpRevision = MutableStateFlow(0L)
    val mcpRevision = _mcpRevision.asStateFlow()
    private val _nativePluginRevision = MutableStateFlow(0L)
    val nativePluginRevision = _nativePluginRevision.asStateFlow()

    data class NativeInboxItem(val id: String, val type: String, val delivery: String, val text: String)
    data class NativeInboxState(val sessionId: String? = null, val items: List<NativeInboxItem> = emptyList(),
        val unavailable: Boolean = false, val busyId: String? = null)
    private val _nativeInbox = MutableStateFlow(NativeInboxState())
    val nativeInbox = _nativeInbox.asStateFlow()
    private val _pendingQueued = MutableStateFlow<Pair<String, List<ai.antigem.domain.model.QueuedMessage>>?>(null)
    private val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()

    private fun publishQueuedMessages() {
        val activeId = attachedId ?: store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id
        if (activeId == null) {
            _queuedMessages.value = emptyList()
            return
        }
        val state = _nativeInbox.value
        val serverItems = if (state.sessionId == activeId) {
            state.items.map { item ->
                val isUser = item.type == "user"
                val enabled = isUser && !state.unavailable && state.busyId == null
                ai.antigem.domain.model.QueuedMessage(
                    id = item.id,
                    text = item.text.ifBlank {
                        when (item.type) {
                            "compaction" -> "上下文压缩"
                            "move" -> "工作区移动"
                            "synthetic" -> "后台通知"
                            else -> "待处理内容"
                        }
                    },
                    canSendNow = enabled && item.delivery == "queue",
                    canDelete = enabled,
                    isPending = state.busyId == item.id,
                    interruptsCurrentTurn = false,
                    delivery = openCodeInboxDelivery(isUser, item.delivery, state.unavailable)
                )
            }
        } else emptyList()
        val serverIds = serverItems.mapTo(HashSet()) { it.id }
        val localPending = _pendingQueued.value
            ?.takeIf { it.first == activeId }
            ?.second
            ?.filter { it.id !in serverIds }
            .orEmpty()
        _queuedMessages.value = serverItems + localPending
    }

    private fun addPendingQueued(sessionId: String, id: String, text: String, attachmentCount: Int) {
        val current = _pendingQueued.value?.takeIf { it.first == sessionId }?.second.orEmpty()
        val entry = ai.antigem.domain.model.QueuedMessage(
            id = id,
            text = text,
            attachmentCount = attachmentCount,
            canSendNow = false,
            canDelete = false,
            isPending = true,
            interruptsCurrentTurn = false,
            delivery = ai.antigem.domain.model.QueuedMessageDelivery.SUBMITTING
        )
        _pendingQueued.value = sessionId to (current.filterNot { it.id == id } + entry)
        publishQueuedMessages()
    }

    private fun removePendingQueued(sessionId: String, id: String) {
        val current = _pendingQueued.value ?: return
        if (current.first != sessionId) return
        val remaining = current.second.filterNot { it.id == id }
        _pendingQueued.value = if (remaining.isEmpty()) null else sessionId to remaining
        publishQueuedMessages()
    }

    private fun clearNativeInbox() {
        _nativeInbox.value = NativeInboxState()
        _pendingQueued.value = null
        _queuedMessages.value = emptyList()
    }
    private var permissionScope: OpenCodeBridgeClient.McpLocation? = null
    private var formScope: OpenCodeBridgeClient.McpLocation? = null
    private val pendingInteractionRequests = HashSet<Pair<String, String>>()
    private val _submittingForms = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val submittingForms = _submittingForms.asStateFlow()
    private var inboxScope: OpenCodeBridgeClient.McpLocation? = null
    private var inboxReadSequence = 0L
    private var inboxRefreshJob: Job? = null

    private suspend fun refreshNativeInbox(id: String, capturedScope: OpenCodeBridgeClient.McpLocation? = null) {
        val scope = capturedScope ?: client.mcpLocation(null, id)
        val sequence = ++inboxReadSequence
        val result = client.get("/session/$id/inbox", scope)
        if (sequence != inboxReadSequence || attachedId != id) return
        val data = result.getOrNull().obj().a("data")
        if (data == null) {
            // A read error is not proof that queued work has been delivered.
            if (_nativeInbox.value.sessionId == id) {
                _nativeInbox.value = _nativeInbox.value.copy(unavailable = true)
                publishQueuedMessages()
            }
            return
        }
        val items = data.mapNotNull { element ->
            val item = element.obj() ?: return@mapNotNull null
            val itemId = item.str("id") ?: return@mapNotNull null
            if (item.str("sessionID")?.let { it != id } == true) return@mapNotNull null
            val type = item.str("type") ?: return@mapNotNull null
            val payload = item.o("payload")
            val body = payload.str("text").orEmpty()
            // The server owns synthetic instructions; only omit their raw reminder
            // text from the user-facing queue. Never cancel or mutate native inbox items.
            if (type == "synthetic" && (body.trimStart().startsWith("<system-reminder>") ||
                    body.trimStart().startsWith("<system-update>"))) return@mapNotNull null
            NativeInboxItem(itemId, type, item.str("delivery").orEmpty(),
                if (type == "synthetic") payload.str("description")?.takeIf { it.isNotBlank() } ?: "系统上下文更新"
                else payload.str("text") ?: payload.str("description").orEmpty())
        }
        inboxScope = scope
        _nativeInbox.value = NativeInboxState(id, items, busyId = _nativeInbox.value.busyId.takeIf {
            _nativeInbox.value.sessionId == id
        })
        publishQueuedMessages()
    }

    private fun scheduleInboxRefresh(id: String, scope: OpenCodeBridgeClient.McpLocation? = null) {
        inboxRefreshJob?.cancel()
        inboxRefreshJob = backendScope.launch(worker) {
            delay(180)
            if (attachedId == id) refreshNativeInbox(id, scope)
        }
    }

    fun changeNativeInbox(sessionId: String, itemId: String, delivery: String?) {
        backendScope.launch(worker) {
            val snapshot = _nativeInbox.value
            val scope = inboxScope ?: return@launch
            if (attachedId != sessionId || snapshot.sessionId != sessionId || snapshot.unavailable ||
                snapshot.busyId != null || snapshot.items.none { it.id == itemId && it.type == "user" }) return@launch
            require(delivery == null || delivery in setOf("queue", "steer"))
            val itemSegment = java.net.URLEncoder.encode(itemId, "UTF-8").replace("+", "%20")
            val route = "/session/$sessionId/inbox/$itemSegment"
            _nativeInbox.value = snapshot.copy(busyId = itemId)
            publishQueuedMessages()
            try {
                val result = if (delivery == null) client.api("DELETE", route, location = scope)
                    else client.api("PATCH", route, buildJsonObject { put("delivery", delivery) }, scope)
                result.onFailure { _toasts.tryEmit("无法修改待处理消息：${it.message}") }
                if (attachedId == sessionId) refreshNativeInbox(sessionId, scope)
            } finally {
                if (_nativeInbox.value.sessionId == sessionId) {
                    _nativeInbox.value = _nativeInbox.value.copy(busyId = null)
                    publishQueuedMessages()
                }
            }
        }
    }

    fun sendQueuedNow(id: String) {
        val sessionId = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
        changeNativeInbox(sessionId, id, "steer")
    }

    fun deleteQueued(id: String) {
        val sessionId = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
        changeNativeInbox(sessionId, id, null)
    }

    data class NativeContextEntry(val type: String, val preview: String)
    class NativeContextSnapshot internal constructor(
        val sessionId: String, val count: Int, val entries: List<NativeContextEntry>,
        val canCompact: Boolean, internal val location: OpenCodeBridgeClient.McpLocation
    )
    private val _nativeCompactionRequest = MutableStateFlow<String?>(null)
    val nativeCompactionRequest = _nativeCompactionRequest.asStateFlow()

    private fun isCurrentNativeSession(id: String): Boolean =
        attachedId == id && store.currentConversation.value?.let { it.id == id && it.agent == AgentKind.OPENCODE } == true

    fun nativeRuntimeId(sessionId: String): String? = client.sessionRuntimeId(sessionId)

    suspend fun nativeSessionState(sessionId: String): OpenCodeState? {
        val runtimeId = client.sessionRuntimeId(sessionId) ?: return null
        if (ai.antigem.data.local.RustOpenCodeRuntime.isStarting(runtimeId)) return OpenCodeState.CHECKING
        return client.nativeSessionRunning(sessionId)?.let { running ->
            if (running) OpenCodeState.READY else OpenCodeState.OFFLINE
        }
    }

    /** Verify actual server state before resuming a session in its native TUI. */
    suspend fun verifyNativeTuiHandoff(id: String): Result<Unit> = withContext(worker) {
        runCatching {
            check(isCurrentNativeSession(id) && id in created) {
                "OpenCode 会话尚未建立或已切换。"
            }
            val location = client.mcpLocation(null, id)
            val active = client.get("/session/active", location).getOrThrow().obj().o("data")
                ?: error("无法确认 OpenCode 原生运行状态。")
            val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
                ?: error("无法确认 OpenCode 待处理任务。")
            val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
                ?: error("无法确认 OpenCode 会话。")
            client.verifyLocation(location)
            check(isCurrentNativeSession(id) && session.str("id") == id &&
                !transcript.isTurnActive && !active.containsKey(id) && inbox.isEmpty() &&
                (session["revert"] == null || session["revert"] == JsonNull)) {
                "OpenCode 会话仍在执行或存在待处理任务、暂存回退，不能确认交接。"
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /** Native active context, not the full history or the provider's final prompt. */
    suspend fun readNativeContext(id: String): Result<NativeContextSnapshot> = withContext(worker) {
        runCatching {
            check(isCurrentNativeSession(id) && id in created) { "当前会话尚未建立或已切换。" }
            val location = client.mcpLocation(null, id)
            val data = client.get("/session/$id/context", location).getOrThrow().obj().a("data")
                ?: error("OpenCode 未返回原生上下文列表。")
            client.verifyLocation(location)
            check(isCurrentNativeSession(id)) { "会话已切换。" }
            val entries = data.map { item ->
                val record = item.obj() ?: error("原生上下文记录无效。")
                val type = record.str("type") ?: error("原生上下文记录缺少类型。")
                NativeContextEntry(type, (record.str("text") ?: record.str("summary")
                    ?: record.str("description") ?: "").take(240))
            }
            NativeContextSnapshot(id, entries.size, entries.takeLast(20),
                location.isNativeConnected, location)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /** Let OpenCode queue and execute its own summary; do not synthesize a prompt. */
    fun requestNativeCompaction(snapshot: NativeContextSnapshot) {
        backendScope.launch(worker) {
            val id = snapshot.sessionId
            if (!snapshot.canCompact || !isCurrentNativeSession(id) || _nativeCompactionRequest.value != null) return@launch
            _nativeCompactionRequest.value = id
            try {
                val location = snapshot.location
                client.verifyLocation(location)
                val active = client.get("/session/active", location).getOrThrow().obj().o("data")
                    ?: error("无法确认原生任务状态。")
                val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
                    ?: error("无法确认原生待处理任务。")
                val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
                    ?: error("无法确认原生会话状态。")
                check(session.str("id") == id && (session["revert"] == null || session["revert"] == JsonNull) &&
                    isCurrentNativeSession(id) && !transcript.isTurnActive && !active.containsKey(id) &&
                    inbox.isEmpty()) { "会话忙碌或有待处理回退/任务，请稍后再试。" }
                val requestId = newId("msg", descending = false)
                val response = client.post("/session/$id/compact", buildJsonObject {
                    put("id", requestId)
                    put("delivery", "steer")
                }, location).getOrThrow().obj().o("data")
                check(response.str("id") == requestId && response.str("type") == "compaction") {
                    "压缩请求结果未确认，请检查原生待处理任务。"
                }
                _toasts.tryEmit("OpenCode 已接收压缩任务，等待原生执行。")
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                _toasts.tryEmit("压缩请求未确认：${failure.message}。请检查待处理任务，不会自动重试。")
            } finally {
                try {
                    if (isCurrentNativeSession(id)) refreshNativeInbox(id, snapshot.location)
                } finally {
                    _nativeCompactionRequest.value = null
                }
            }
        }
    }

    data class NativeRevertFile(val path: String, val additions: Long?, val deletions: Long?, val patch: String)
    data class NativeRevertState(val sessionId: String, val messageId: String, val files: List<NativeRevertFile>,
        val reviewId: String, val unavailable: Boolean = false, val busy: Boolean = false)
    private val _nativeRevert = MutableStateFlow<NativeRevertState?>(null)
    val nativeRevert = _nativeRevert.asStateFlow()
    private var revertScope: OpenCodeBridgeClient.McpLocation? = null
    private var revertRecord: JsonObject? = null
    private val revertLock = Mutex()
    private var revertRefreshJob: Job? = null

    // Only a successful session read is authoritative about the staged boundary.
    private fun publishNativeRevert(id: String, scope: OpenCodeBridgeClient.McpLocation, session: JsonObject?) {
        if (attachedId != id) return
        if (session == null || session.str("id") != id) {
            _nativeRevert.value?.takeIf { it.sessionId == id }?.let { _nativeRevert.value = it.copy(unavailable = true) }
            return
        }
        val revert = session.o("revert")
        val messageId = revert.str("messageID")
        if (session["revert"] != null && session["revert"] != JsonNull && messageId.isNullOrBlank()) {
            _nativeRevert.value?.takeIf { it.sessionId == id }?.let { _nativeRevert.value = it.copy(unavailable = true) }
            return
        }
        val previous = _nativeRevert.value
        val sameBoundary = previous?.sessionId == id && revertRecord == revert && client.sameServer(revertScope, scope)
        val reviewId = if (sameBoundary) previous!!.reviewId else java.util.UUID.randomUUID().toString()
        revertScope = scope
        revertRecord = revert
        _nativeRevert.value = if (messageId == null) null else NativeRevertState(
            id, messageId, revert.a("files").orEmpty().mapNotNull { item ->
                val file = item.obj() ?: return@mapNotNull null
                val path = file.str("file") ?: file.str("path") ?: return@mapNotNull null
                NativeRevertFile(path, file.long("additions"), file.long("deletions"), file.str("patch").orEmpty())
            }, reviewId = reviewId, busy = sameBoundary && previous?.busy == true
        )
    }

    private suspend fun refreshNativeRevert(id: String, scope: OpenCodeBridgeClient.McpLocation) {
        val info = client.get("/session/$id", scope).getOrNull().obj().o("data")
        publishNativeRevert(id, scope, info)
    }

    /** Settle only the boundary the user reviewed. Never clear another client's
     * staged revert in response to a transport error or a failed stage. */
    fun settleNativeRevert(sessionId: String, messageId: String, reviewId: String, commit: Boolean) {
        backendScope.launch(worker) {
            revertLock.withLock {
                val state = _nativeRevert.value ?: return@withLock
                val scope = revertScope ?: return@withLock
                val expected = revertRecord ?: return@withLock
                if (attachedId != sessionId || state.sessionId != sessionId || state.messageId != messageId ||
                    state.reviewId != reviewId || state.unavailable || state.busy || transcript.isTurnActive) {
                    _toasts.tryEmit("回退状态已变化或会话忙碌，请重新查看。")
                    return@withLock
                }
                _nativeRevert.value = state.copy(busy = true)
                try {
                    val current = client.get("/session/$sessionId", scope).getOrThrow().obj().o("data")
                    if (attachedId != sessionId || current.str("id") != sessionId ||
                        _nativeRevert.value?.reviewId != reviewId || transcript.isTurnActive || current.o("revert") != expected) {
                        publishNativeRevert(sessionId, scope, current)
                        _toasts.tryEmit("回退状态已变化，请重新查看。")
                        return@withLock
                    }
                    val result = if (commit) client.post("/session/$sessionId/revert/commit", location = scope)
                        else client.api("DELETE", "/session/$sessionId/revert", location = scope)
                    result.onFailure { _toasts.tryEmit("回退操作未确认：${it.message}") }
                    refreshNativeRevert(sessionId, scope)
                    if (attachedId == sessionId) reload(sessionId)
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    _toasts.tryEmit("无法确认回退状态：${failure.message}")
                    refreshNativeRevert(sessionId, scope)
                } finally {
                    _nativeRevert.value?.takeIf { it.sessionId == sessionId && it.reviewId == reviewId }
                        ?.let { _nativeRevert.value = it.copy(busy = false) }
                }
            }
        }
    }

    fun mcpDirectory(conversation: Conversation?): String? =
        conversation?.takeIf { it.agent == AgentKind.OPENCODE && !it.paseo && it.acpProvider == null }?.let { workspacePath(it) }

    suspend fun mcpSettingsLocation(conversation: Conversation?, globalDirectory: String? = null): OpenCodeBridgeClient.McpLocation = withContext(worker) {
        val direct = conversation?.takeIf { it.agent == AgentKind.OPENCODE && !it.paseo && it.acpProvider == null }
        val sessionId = direct?.id?.takeIf { client.sessionRuntimeId(it) != null || it in created }
        client.mcpLocation(if (direct != null) mcpDirectory(direct) else globalDirectory, sessionId)
    }

    /** Called after each finished turn. */
    var onTurnFinished: () -> Unit = {}

    // ---- below: only touched on [worker]
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val transcript = OpenCodeTranscript(attachmentContext = application)
    private var attachedId: String? = null
    private val running = HashSet<String>()
    private val conversationCatalog = NativeConversationCatalog(_conversations, store, running, projectLocalRunning = false)
    private var loopJob: Job? = null
    private var eventsJob: Job? = null
    private val messagePublisher = AgentCoalescingTask(backendScope, worker, 80, ::emitNow)
    private val historyPublisher = AgentCoalescingTask(backendScope, kotlin.coroutines.EmptyCoroutineContext, 700) { refreshSessions() }
    private var connected = false
    // when the open chat's turn last started (System.nanoTime), and when its last event came (System.currentTimeMillis)
    private var turnStartedAt = 0L
    private var lastActivityAt = 0L
    private var watchdogJob: Job? = null
    // retries counted for chats that are not open (the open one counts in its transcript)

    // ------------------------------------------------------------------ "/" menu: OpenCode's commands and skills

    private val _slashCommands = MutableStateFlow<List<ai.antigem.data.remote.SlashCommandItem>>(emptyList())
    /** OpenCode's commands (/init, /review…) and skills for the "/" menu, of the open chat's folder. */
    val slashCommands: StateFlow<List<ai.antigem.data.remote.SlashCommandItem>> = _slashCommands.asStateFlow()
    private var slashJob: Job? = null

    private data class SlashInventory(
        val items: List<ai.antigem.data.remote.SlashCommandItem>,
        val commandNames: Set<String>,
        val skillIds: Set<String>
    )

    private suspend fun readSlashInventory(location: OpenCodeBridgeClient.McpLocation): SlashInventory {
        val commands = client.get("/command", location).getOrThrow().obj()?.a("data")
            ?: error("OpenCode 未返回命令列表。")
        val skills = client.get("/skill", location).getOrThrow().obj()?.a("data")
            ?: error("OpenCode 未返回技能列表。")
        val cmdItems = commands.mapNotNull { it.obj() }.mapNotNull { c ->
            val n = c.str("name") ?: return@mapNotNull null
            ai.antigem.data.remote.SlashCommandItem(n, "/$n", c.str("description").orEmpty(), type = "command")
        }
        val skillItems = skills.mapNotNull { it.obj() }.mapNotNull { sk ->
            val id = sk.str("id") ?: return@mapNotNull null
            if (cmdItems.any { it.name == id }) return@mapNotNull null
            ai.antigem.data.remote.SlashCommandItem(id, "/$id",
                sk.str("description").orEmpty().lines().firstOrNull { it.isNotBlank() }.orEmpty(),
                type = "skill", argumentHint = "要做什么")
        }
        return SlashInventory(cmdItems + skillItems.sortedBy { it.name.lowercase() },
            cmdItems.map { it.name }.toSet(), skillItems.map { it.name }.toSet())
    }

    private suspend fun slashLocation(conv: Conversation?): OpenCodeBridgeClient.McpLocation {
        val sessionId = conv?.id?.takeIf { it in created }
        val binding = client.catalogLocation(sessionId)
        val dir = if (conv != null) workspacePath(conv)
            else ai.antigem.data.agent.activeWorkspaceUri().removePrefix("file://").takeIf { it.startsWith("/") }
        return OpenCodeBridgeClient.McpLocation(dir, binding.base, binding.native, binding.runtimeId, binding.connection)
    }

    fun refreshSlashCommands() {
        slashJob?.cancel()
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
        _slashCommands.value = emptyList()
        slashJob = backendScope.launch {
            delay(300)
            try {
                val location = slashLocation(conv)
                val inventory = readSlashInventory(location)
                client.verifyLocation(location)
                val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
                if (current?.id != conv?.id || current?.workspaceUri != conv?.workspaceUri) return@launch
                val compact = if (conv != null && conv.id in created && location.isNativeConnected)
                    listOf(ai.antigem.data.remote.SlashCommandItem("compact", "/compact", "原生上下文压缩", "command"))
                    else emptyList()
                _slashCommands.value = (compact + inventory.items).distinctBy { it.command }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Do not advertise stale commands after a failed native catalogue read.
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** OpenCode is enabled: check the server, load models and chats, follow the event stream. */
    private fun isFocusedNativeChat(conversation: Conversation? = store.currentConversation.value): Boolean =
        conversation?.agent == AgentKind.OPENCODE && conversation.acpProvider == null &&
            !conversation.paseo && !conversation.isCloud

    private fun isFocusedDefaultChat(conversation: Conversation? = store.currentConversation.value): Boolean {
        if (conversation == null || !isFocusedNativeChat(conversation)) return false
        val owner = client.sessionRuntimeId(conversation.id)
        return owner == null || owner == ai.antigem.data.local.RuntimeEnvironments.current(application).id
    }

    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = backendScope.launch {
            // Observe runtime transitions independently of the event stream.
            launch {
                combine(ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision,
                    ai.antigem.data.local.LocalServerManager.rustHostStatus,
                    store.currentConversation.map { isFocusedNativeChat(it) }.distinctUntilChanged()
                ) { rev, hostStatus, focused -> Triple(rev, hostStatus is ai.antigem.data.local.LocalServerStatus.Running, focused) }
                    .distinctUntilChanged()
                    .collectLatest { (_, hostRunning, focused) ->
                        if (client.usesRustRuntime() && hostRunning && focused) refreshStatus()
                    }
            }
            if (!client.usesRustRuntime()) {
                refreshStatus()
                refreshModels()
                refreshConfig()
                refreshSlashCommands()
            } else if (!isFocusedNativeChat() && ai.antigem.data.local.RustOpenCodeRuntime.activeConnections(application).isEmpty()) {
                _state.value = OpenCodeState.INACTIVE
            }
            while (isActive) {
                withContext(worker) {
                    val id = attachedId
                    val runtimeId = client.sessionRuntimeId(id)
                    if (id != null && runtimeId != null && !connected) {
                        // Passive history recovery must not start a stopped CLI.
                        // Foreground/open/retry operations can still bind its owner.
                        client.activeLocations().firstOrNull { it.native && it.runtimeId == runtimeId }
                            ?.let { reload(id, it) }
                    }
                }
                refreshSessionsPeriodically()
                delay(if (_state.value == OpenCodeState.READY) 60_000 else 15_000)
                if (_state.value != OpenCodeState.READY &&
                    (!client.usesRustRuntime() || isFocusedNativeChat())) refreshStatus()
            }
        }
        eventsJob = backendScope.launch(worker) {
            kotlinx.coroutines.coroutineScope {
                val jobs = mutableMapOf<OpenCodeBridgeClient.McpLocation, Job>()
                val auth = AuthPreferences.getInstance(application)
                combine(ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision,
                    ai.antigem.data.local.LocalServerManager.rustHostStatus,
                    auth.observeRemoteMode(), auth.agyBridgeHttpUrl) { _, _, _, _ -> Unit }.collect {
                    val desired = client.activeLocations()
                    // Locations are freshly allocated on each inventory read. Retain
                    // an event stream while its server generation is unchanged.
                    for (scope in jobs.keys.toList()) {
                        if (desired.none { client.sameServer(scope, it) } || jobs[scope]?.isActive != true)
                            jobs.remove(scope)?.cancel()
                    }
                    for (scope in desired) {
                        if (jobs.keys.none { client.sameServer(it, scope) }) {
                            jobs[scope] = launch { followEvents(scope) }

                        }
                    }
                }
            }
        }
    }

    private fun ownsFocusedSession(scope: OpenCodeBridgeClient.McpLocation): Boolean {
        if (!scope.native) return true
        val id = attachedId
        val runtimeId = client.sessionRuntimeId(id)
            ?: if (id == null || id !in created) ai.antigem.data.local.RuntimeEnvironments.current(application).id else return false
        return runtimeId == scope.runtimeId
    }

    private fun ownsSettingsOrFocusedSession(scope: OpenCodeBridgeClient.McpLocation): Boolean =
        ownsFocusedSession(scope) || (scope.native &&
            scope.runtimeId == ai.antigem.data.local.RuntimeEnvironments.current(application).id)

    private suspend fun followEvents(pinned: OpenCodeBridgeClient.McpLocation) {
        client.events(
                onConnected = { scope ->
                    withContext(worker) {
                        scheduleHistoryRefresh(scope)
                        if (ownsSettingsOrFocusedSession(scope)) {
                            _mcpRevision.value += 1
                            _nativePluginRevision.value += 1
                        }
                        if (!ownsFocusedSession(scope)) return@withContext
                        if (_state.value != OpenCodeState.READY) refreshStatus()
                        if (isFocusedNativeChat()) {
                            backendScope.launch {
                                if (isFocusedDefaultChat()) refreshModels()
                                if (requiresFocusedCatalog(store.currentConversation.value)) refreshChatModels()
                                refreshConfig()
                                refreshSlashCommands()
                            }
                        }
                        val id = attachedId?.takeIf { it in created }
                        if (id != null && !reload(id, scope) && attachedId == id && ownsFocusedSession(scope)) {
                            // A live SSE socket does not establish that the missed
                            // messages, execution and approval state were recovered.
                            // Retry through the existing stream backoff.
                            throw java.io.IOException("OpenCode 会话状态尚未同步")
                        }
                        if (ownsFocusedSession(scope)) connected = true
                    }
                },
                onDisconnected = { e ->
                    withContext(worker) {
                        if (ownsSettingsOrFocusedSession(pinned)) {
                            _mcpRevision.value += 1
                            _nativePluginRevision.value += 1
                        }
                        if (!ownsFocusedSession(pinned)) return@withContext
                        connected = false
                        effectivePermissionJob?.cancel(); effectivePermissionJob = null
                        permissionReadSequence++
                        focusedCatalog.value?.takeIf { client.sameServer(it.location, pinned) }?.let {
                            focusedCatalog.compareAndSet(it, null)
                        }
                        permissionScope = null
                        formScope = null
                        if (e is OpenCodeUnavailableException) {
                            _state.value = if (e.disabled) OpenCodeState.DISABLED else OpenCodeState.OUTDATED
                        } else if (pinned.native) {
                            // A disconnected event stream is not proof the service stopped.
                            backendScope.launch { refreshStatus() }
                        } else if (_state.value == OpenCodeState.READY) {
                            _state.value = OpenCodeState.OFFLINE
                        }
                        if (transcript.isTurnActive) {
                            _notice.value = "事件连接中断，正在重新同步 CLI 状态…"
                        }
                    }
                },
                pinned = pinned,
            ).collect { handleEvent(it, pinned) }
    }

    /** OpenCode was turned off: stop everything and forget its chats. */
    fun stop() {
        loopJob?.cancel(); loopJob = null
        eventsJob?.cancel(); eventsJob = null
        settingsCatalogRevision.incrementAndGet()
        focusedCatalogRevision.incrementAndGet()
        settingsCatalogJob?.cancel()
        focusedCatalogJob?.cancel()
        _isRefreshingModels.value = false
        focusedCatalogLoading.value = null
        historyPublisher.cancel()
        historyRefreshQueue.cancel()
        historyReads.clear()
        messagePublisher.cancel()
        watchdogJob?.cancel(); watchdogJob = null
        connected = false
        _state.value = OpenCodeState.DISABLED
        _status.value = null
        detach()
        _conversations.value = emptyList()
        backendScope.launch(worker) {
            if (ai.antigem.data.local.RustOpenCodeRuntime.isAgentEnabled(application)) return@launch
            val attempts = _providerSignIns.value
            _providerSignIns.value = emptyList()
            attempts.forEach { it.observation?.cancel() }
            conversationCatalog.localRows.clear()
            conversationCatalog.nativeRows = emptyList()
            running.clear()
            created.clear()
            runCatching { ai.antigem.data.local.RustOpenCodeRuntime.stopIfDisabled(application) }
        }
    }

    /** Leaves the chat on screen (another agent's chat opens). */
    override fun detach() {
        childInteractionRefresh.cancel()
        clearNativeInbox()
        _nativeRevert.value = null
        _childInteractions.value = emptyList()
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _pendingForms.value = emptyList()
        _pendingPermissions.value = emptyList()
        _notice.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        backendScope.launch(worker) {
            effectivePermissionJob?.cancel(); effectivePermissionJob = null
            permissionReadSequence++
            attachedId = null
            permissionScope = null
            formScope = null
            transcript.reset("")
            _messages.value = emptyList()
        }
    }

    /** Settings catalogue is invalidated independently of the live session catalogue. */
    fun onDefaultRuntimeChanged() {
        cliObserver.refresh()
        settingsCatalogRevision.incrementAndGet()
        settingsCatalogJob?.cancel()
        settingsCatalogLocation = null
        _isRefreshingModels.value = false
        _modelsError.value = null
        _status.value = null
        _state.value = OpenCodeState.CHECKING
        _providers.value = emptyList()
        _connectedProviders.value = emptyList()
        _allModels.value = emptyList()
        _availableModels.value = emptyList()
        _modelSpeeds.value = emptyMap()
        _modelVariants.value = emptyMap()
        modelLimits = emptyMap()
        defaultModelId = null
        _agents.value = emptyList()
        if (AuthPreferences.isRemoteEndpoint() || isFocusedDefaultChat()) retryConnections()
        else backendScope.launch {
            val selected = ai.antigem.data.local.RuntimeEnvironments.current(application).id
            client.activeLocations().firstOrNull { it.runtimeId == selected }?.let { scope ->
                refreshSessions(scope)
            }
        }
    }

    override fun retryConnections() {
        backendScope.launch {
            if (client.usesRustRuntime()) {
                try {
                    val conv = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }
                    val owner = conv?.let { client.sessionRuntimeId(it.id) }
                    if (conv != null && conv.id in created) client.catalogLocation(sessionId = conv.id)
                    else client.catalogLocation(expectedRuntimeId = owner)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    _toasts.tryEmit(failure.message ?: "无法连接 OpenCode 服务")
                }
            }
            backendScope.launch { refreshStatus(showProgress = true) }
            if (!client.usesRustRuntime() || !isFocusedNativeChat() || isFocusedDefaultChat()) refreshModels()
            if (!client.usesRustRuntime() || (isFocusedNativeChat() && !isFocusedDefaultChat())) refreshChatModels()
            refreshSessions()
            backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
        }
    }

    override fun checkpointKey(message: ChatMessage): String? =
        message.id.takeIf { message.role == ai.antigem.domain.model.MessageRole.USER && it.isNotBlank() }

    override fun onAppForegrounded() {
        backendScope.launch {
            if (_state.value != OpenCodeState.READY &&
                (!client.usesRustRuntime() || isFocusedNativeChat())) refreshStatus()
            refreshSessions()
            backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
        }
    }

    /**
     * Asks the bridge whether OpenCode is there. Right after the app starts the local server is still coming up: an
     * unreachable bridge then keeps "Checking…" and is asked again every 2 s (like Claude Code and Antigravity's
     * start-up grace) instead of showing OpenCode as unavailable. [showProgress]: a re-check the user asked for shows
     * "Checking…" meanwhile (the periodic one does not, so the state does not flicker).
     */
    private fun settingsRuntimeScope(): String = if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
        else ai.antigem.data.local.RuntimeEnvironments.current(application).id

    /** Marks an idle, retired local OpenCode daemon as not running instead of showing an error. */
    suspend fun markInactiveIfIdle() {
        if (!client.usesRustRuntime()) return
        if (isFocusedNativeChat() || ai.antigem.data.local.RustOpenCodeRuntime.activeConnections(application).isNotEmpty()) return
        if (_state.value !in setOf(OpenCodeState.DISABLED, OpenCodeState.NOT_INSTALLED, OpenCodeState.OUTDATED)) {
            _state.value = OpenCodeState.INACTIVE
            _status.value = _status.value?.copy(running = false, error = null)
        }
    }

    suspend fun refreshStatus(showProgress: Boolean = false) {
        val origin = settingsRuntimeScope()
        if (showProgress && _state.value != OpenCodeState.READY) _state.value = OpenCodeState.CHECKING
        val native = client.usesRustRuntime()
        val result = BridgeStartup.readStatus(retry = !native, onWaiting = {
            if (_state.value != OpenCodeState.READY) _state.value = OpenCodeState.CHECKING
        }, read = client::status)
        if (origin != settingsRuntimeScope()) return
        if (!native && result.isSuccess) BridgeStartup.markReached()
        result
            .onSuccess { st ->
                val inactiveIdle = native && !st.running && !st.starting && st.installed && !isFocusedNativeChat()
                _status.value = if (inactiveIdle) st.copy(error = null) else st
                _state.value = when {
                    st.starting -> OpenCodeState.CHECKING
                    !st.installed -> OpenCodeState.NOT_INSTALLED
                    inactiveIdle -> OpenCodeState.INACTIVE
                    native && !st.running && !st.error.isNullOrBlank() -> OpenCodeState.ERROR
                    native && !st.running -> OpenCodeState.INACTIVE
                    else -> OpenCodeState.READY
                }
            }
            .onFailure { e ->
                val inactiveIdle = native && !isFocusedNativeChat()
                _state.value = when {
                    e is OpenCodeUnavailableException && e.disabled -> OpenCodeState.DISABLED
                    e is OpenCodeUnavailableException && e.outdated -> OpenCodeState.OUTDATED
                    inactiveIdle -> OpenCodeState.INACTIVE
                    e is java.io.IOException -> OpenCodeState.OFFLINE
                    else -> OpenCodeState.ERROR
                }
                _status.value = OpenCodeStatus(error = if (inactiveIdle) null else e.message)
            }
    }

    private val cliObserver by lazy {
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

    fun restartServer(onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val r = client.restart()
            refreshStatus()
            refreshModels()
            onDone(r.exceptionOrNull()?.message)
        }
    }

    // ------------------------------------------------------------------ models, agents, sessions

    fun refreshModels() = refreshModelCatalog(null)

    fun refreshChatModels() {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE && it.acpProvider == null && !it.paseo } ?: return
        if (requiresFocusedCatalog(conv)) {
            if (client.sessionRuntimeId(conv.id) == null) {
                focusedCatalogRevision.incrementAndGet()
                focusedCatalogJob?.cancel()
                focusedCatalog.value = null
                focusedCatalogLoading.value = null
                focusedCatalogError.value = conv.id to "无法确认 OpenCode 会话所属环境，请刷新原生会话列表。"
                return
            }
            refreshModelCatalog(conv.id)
        } else refreshModelCatalog(null)
    }

    private val settingsCatalogRevision = java.util.concurrent.atomic.AtomicLong()
    private val focusedCatalogRevision = java.util.concurrent.atomic.AtomicLong()
    private var settingsCatalogJob: Job? = null
    private var focusedCatalogJob: Job? = null
    private var settingsCatalogOrigin: String? = null
    private var focusedCatalogKey: Pair<String?, String>? = null
    private var settingsCatalogLocation: OpenCodeBridgeClient.McpLocation? = null
    private var settingsCatalogPending = false
    private var focusedCatalogPending = false
    @Synchronized
    private fun refreshModelCatalog(sessionId: String?, nativeUpdate: Boolean = false) {
        val revisionCounter = if (sessionId == null) settingsCatalogRevision else focusedCatalogRevision
        val origin = if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
            else client.sessionRuntimeId(sessionId) ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val key = sessionId to origin
        if (sessionId == null && settingsCatalogJob?.isActive == true && settingsCatalogOrigin == origin ||
            sessionId != null && focusedCatalogJob?.isActive == true && focusedCatalogKey == key) {
            if (nativeUpdate) {
                if (sessionId == null) settingsCatalogPending = true else focusedCatalogPending = true
            }
            return
        }
        val revision = revisionCounter.incrementAndGet()
        fun current() = revisionCounter.get() == revision &&
            (if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
             else client.sessionRuntimeId(sessionId) ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id) == origin &&
            (sessionId == null || store.currentConversation.value?.id == sessionId)
        if (sessionId == null) { settingsCatalogPending = false; settingsCatalogJob?.cancel() }
        else { focusedCatalogPending = false; focusedCatalogJob?.cancel() }
        val job = backendScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (!current()) return@launch
            if (sessionId == null) _isRefreshingModels.value = true else {
                focusedCatalogLoading.value = sessionId
                focusedCatalogError.value = null
            }
            fun fail(message: String?) {
                if (!current()) return
                if (sessionId == null) _modelsError.value = message
                else {
                    if (focusedCatalog.value?.let { it.sessionId == sessionId && it.location.runtimeId == origin } != true) focusedCatalog.value = null
                    focusedCatalogError.value = sessionId to (message ?: "无法查询会话模型。")
                }
            }
            try {
                val location = client.catalogLocation(sessionId,
                    expectedRuntimeId = origin.takeUnless { it.startsWith("remote:") })
                if (!current() || (location.native && location.runtimeId != origin)) return@launch
                coroutineScope {
                    val oldFocus = focusedCatalog.value?.takeIf { it.sessionId == sessionId && client.sameServer(it.location, location) }
                    val sameSettings = sessionId == null && client.sameServer(settingsCatalogLocation, location)
                    if (sessionId == null && !sameSettings) {
                        settingsCatalogLocation = null
                        _allModels.value = emptyList()
                        _availableModels.value = emptyList()
                        _providers.value = emptyList()
                        _connectedProviders.value = emptyList()
                        _agents.value = emptyList()
                        _modelSpeeds.value = emptyMap()
                        _modelVariants.value = emptyMap()
                        modelLimits = emptyMap()
                        defaultModelId = null
                    } else if (sessionId != null && oldFocus == null) focusedCatalog.value = null
                    val oldModels = if (sessionId == null && sameSettings) _allModels.value else oldFocus?.models.orEmpty()
                    val cachedNames = if (sameSettings) _providers.value.associate { it.id to it.name } else oldModels.associate { providerOf(it.id) to it.baseName }
                    val cachedDefault = if (sameSettings) defaultModelId else oldModels.firstOrNull { it.isDefault }?.id
                    // Auxiliary reads cannot gate the model catalogue or erase its last known metadata on failure.
                    val integrations = async { kotlinx.coroutines.withTimeoutOrNull(5000L) { client.get("/integration", location).getOrNull() } }
                    val providers = async { kotlinx.coroutines.withTimeoutOrNull(5000L) { client.get("/provider", location).getOrNull() } }
                    val defaultResponse = async { kotlinx.coroutines.withTimeoutOrNull(5000L) { client.get("/model/default", location).getOrNull() } }
                    val modelResponse = async {
                        val first = client.get("/model", location)
                        // Cold plugin activation may initially return an empty catalogue. Events remain authoritative.
                        if (first.getOrNull().obj().a("data")?.isEmpty() == true) {
                            delay(250)
                            client.get("/model", location)
                        } else first
                    }
                    val agentsResponse = async { kotlinx.coroutines.withTimeoutOrNull(5000L) { client.get("/agent", location).getOrNull() } }
                    val result = modelResponse.await()
                    if (!current()) return@coroutineScope
                    result.onSuccess { res ->
                        val names = cachedNames
                        val defaultId = if (defaultResponse.isCompleted) defaultResponse.await().obj().o("data")?.let { d ->
                            val provider = d.str("providerID") ?: return@let null
                            val model = d.str("id") ?: return@let null
                            "$provider/$model"
                        } ?: cachedDefault else cachedDefault
                        val entries = res.obj().a("data") ?: error("OpenCode 模型目录返回格式异常。")
                        if (entries.isEmpty() && oldModels.isNotEmpty()) {
                            fail("OpenCode 暂未返回模型目录，保留上次目录；请稍后刷新。")
                            return@onSuccess
                        }
                        val list = entries.mapNotNull { it.obj() }
                            .filter { (it.str("type") ?: "chat") == "chat" && it.bool("enabled") != false && it.str("status") != "deprecated" }
                            .mapNotNull { m ->
                                val provider = m.str("providerID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                                val model = m.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                                val id = "$provider/$model"
                                val free = m.a("cost").orEmpty().firstOrNull().obj()?.let { c -> (c.dbl("input") ?: 1.0) == 0.0 && (c.dbl("output") ?: 1.0) == 0.0 } == true
                                val display = m.str("name") ?: m.str("id").orEmpty()
                                val family = when {
                                    id.contains("claude", ignoreCase = true) || display.contains("claude", ignoreCase = true) -> ai.antigem.domain.model.ModelFamily.CLAUDE
                                    id.contains("gemini", ignoreCase = true) || display.contains("gemini", ignoreCase = true) -> ai.antigem.domain.model.ModelFamily.GEMINI
                                    else -> ai.antigem.domain.model.ModelFamily.OTHER
                                }
                                AiModel(
                                    id = id,
                                    displayName = display,
                                    family = family,
                                    description = buildString {
                                        append(names[provider] ?: provider)
                                        m.o("limit").long("context")?.takeIf { it > 0 }?.let { append(" · ${it / 1000}K context") }
                                        if (free) append(" · free")
                                    },
                                    isDefault = id == defaultId,
                                    key = id,
                                    baseName = names[provider] ?: provider,
                                    supportsThinking = m.o("capabilities").bool("reasoning") == true || m.o("compatibility").str("reasoningField") != null,
                                    // OpenCode does not pass images to a model whose input lacks "image" (it tells the model it cannot read them)
                                    supportsImages = m.o("capabilities").a("input")?.let { input ->
                                        input.any { (it as? JsonPrimitive)?.content?.startsWith("image") == true }
                                    }
                                )
                            }
                            .sortedWith(compareBy({ !it.isDefault }, { it.baseName.lowercase() }, { it.displayName.lowercase() }))
                        val variants = res.obj().a("data").orEmpty().mapNotNull { it.obj() }.associate { m ->
                            "${m.str("providerID").orEmpty()}/${m.str("id")}" to m.a("variants").orEmpty().mapNotNull { v -> v.obj().str("id") }
                        }.filterValues { it.isNotEmpty() }
                        val speeds = res.obj().a("data").orEmpty().mapNotNull { raw ->
                            val m = raw.obj() ?: return@mapNotNull null
                            val speed = m.o("experimental").o("speed") ?: return@mapNotNull null
                            val provider = m.str("providerID") ?: return@mapNotNull null
                            val id = m.str("id") ?: return@mapNotNull null
                            val base = speed.str("base") ?: return@mapNotNull null
                            val label = speed.str("id") ?: return@mapNotNull null
                            val faster = speed.bool("faster") ?: return@mapNotNull null
                            "$provider/$id" to ModelSpeed("$provider/$base", label, faster)
                        }.toMap()
                        val limits = res.obj().a("data").orEmpty().mapNotNull { it.obj() }.mapNotNull { m ->
                            val limit = m.o("limit") ?: return@mapNotNull null
                            val context = limit.long("context")?.toInt()?.takeIf { it > 0 }
                            val input = limit.long("input")?.toInt()?.takeIf { it > 0 }
                            val output = limit.long("output")?.toInt()?.takeIf { it > 0 }
                            if (context == null && input == null && output == null) return@mapNotNull null
                            "${m.str("providerID").orEmpty()}/${m.str("id")}" to OpenCodeModelLimits(
                                context = context,
                                input = input,
                                output = output
                            )
                        }.toMap()
                        client.verifyLocation(location)
                        if (!current()) return@onSuccess
                        val connected = if (sameSettings) _connectedProviders.value else oldFocus?.connected.orEmpty()
                        val availableAgents = if (sameSettings) _agents.value else oldFocus?.agents.orEmpty()
                        if (sessionId != null) {
                            focusedCatalog.value = FocusedCatalog(sessionId, location, connected, list, variants, speeds, limits, availableAgents)
                            focusedCatalogError.value = if (list.isEmpty()) sessionId to "OpenCode 暂未返回可用模型。" else null
                            focusedCatalogLoading.value = null
                            backendScope.launch(worker) { if (attachedId == sessionId) emitNow() }
                        } else {
                            settingsCatalogLocation = location
                            if (!sameSettings) { _providers.value = emptyList(); _connectedProviders.value = emptyList(); _agents.value = emptyList() }
                            _modelSpeeds.value = speeds
                            _modelVariants.value = variants
                            modelLimits = limits
                            _allModels.value = list
                            defaultModelId = defaultId
                            publishModels()
                            saveCachedModels(origin, list, defaultId)
                            _isRefreshingModels.value = false
                        }
                        // Publish optional native metadata independently of the initial model result.
                        val providerNames = providers.await().obj().a("data")?.mapNotNull { p -> p.obj()?.let { OpenCodeProviderInfo(it.str("id") ?: return@mapNotNull null, it.str("name") ?: it.str("id")!!) } }
                        val actualDefault = defaultResponse.await().obj().o("data")?.let { d ->
                            val provider = d.str("providerID") ?: return@let null
                            val model = d.str("id") ?: return@let null
                            "$provider/$model"
                        } ?: defaultId
                        val actualConnected = integrations.await().obj().a("data")?.mapNotNull { it.obj() }
                            ?.filter { it.a("connections").orEmpty().isNotEmpty() }?.map { it.str("name") ?: it.str("id").orEmpty() }
                        val actualAgents = agentsResponse.await().obj().a("data")?.mapNotNull { it.obj() }
                            ?.filter { it.bool("hidden") != true && it.str("mode") != "subagent" }
                            ?.map { OpenCodeAgent(it.str("id").orEmpty(), it.str("name") ?: it.str("id").orEmpty(),
                                it.str("description").orEmpty(), OpenCodeTranscript.modelRef(it.o("model")), it.o("model").str("variant")) }
                        client.verifyLocation(location)
                        if (!current()) return@onSuccess
                        val updatedNames = providerNames?.associate { it.id to it.name }.orEmpty()
                        val updatedModels = list.map { model ->
                            val name = updatedNames[providerOf(model.id)] ?: model.baseName
                            model.copy(baseName = name, description = name + model.description.removePrefix(model.baseName), isDefault = model.id == actualDefault)
                        }.sortedWith(compareBy({ !it.isDefault }, { it.baseName.lowercase() }, { it.displayName.lowercase() }))
                        if (sessionId != null) {
                            focusedCatalog.value = FocusedCatalog(sessionId, location, actualConnected ?: connected, updatedModels, variants, speeds, limits, actualAgents ?: availableAgents)
                            backendScope.launch(worker) { if (attachedId == sessionId) emitNow() }
                        } else {
                            if (providerNames != null) _providers.value = providerNames
                            if (actualConnected != null) _connectedProviders.value = actualConnected
                            if (actualAgents != null) _agents.value = actualAgents
                            _allModels.value = updatedModels
                            defaultModelId = actualDefault
                            publishModels()
                            saveCachedModels(origin, updatedModels, actualDefault)
                        }
                    }
                    .onFailure { fail(it.message) }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(error.message)
            } finally {
                if (revisionCounter.get() == revision) {
                    if (sessionId == null) _isRefreshingModels.value = false else focusedCatalogLoading.value = null
                }
            }
        }
        if (sessionId == null) { settingsCatalogOrigin = origin; settingsCatalogJob = job }
        else { focusedCatalogKey = key; focusedCatalogJob = job }
        job.invokeOnCompletion { failure ->
            val rerun = synchronized(this) {
                val activeJob = if (sessionId == null) settingsCatalogJob else focusedCatalogJob
                if (activeJob !== job) false else {
                    val pending = if (sessionId == null) settingsCatalogPending else focusedCatalogPending
                    if (sessionId == null) { settingsCatalogJob = null; settingsCatalogPending = false }
                    else { focusedCatalogJob = null; focusedCatalogPending = false }
                    pending && failure == null && current()
                }
            }
            if (rerun) refreshModelCatalog(sessionId)
        }
        job.start()
    }

    /** The provider id of a "provider/model" id. */
    fun providerOf(modelId: String): String = modelId.substringBefore('/')

    fun isModelVisible(modelId: String): Boolean =
        providerOf(modelId) !in prefs.hiddenProviders.value && modelId !in prefs.hiddenModels.value

    /** Turns one model on or off in the picker. */
    fun setModelEnabled(modelId: String, enabled: Boolean) {
        prefs.setHiddenModels(if (enabled) prefs.hiddenModels.value - modelId else prefs.hiddenModels.value + modelId)
        publishModels()
    }

    /** Turns a whole provider on or off in the picker; its models keep their own on/off for when it is back on. */
    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        prefs.setHiddenProviders(if (enabled) prefs.hiddenProviders.value - providerId else prefs.hiddenProviders.value + providerId)
        publishModels()
    }

    /** Turns every model of a provider on or off at once. */
    fun setProviderModelsEnabled(providerId: String, enabled: Boolean) {
        val ids = _allModels.value.map { it.id }.filter { providerOf(it) == providerId }.toSet()
        prefs.setHiddenModels(if (enabled) prefs.hiddenModels.value - ids else prefs.hiddenModels.value + ids)
        publishModels()
    }

    /**
     * Puts the turned-on models of [allModels] in the picker, and picks the chat's model again when it is gone:
     * what was picked before (if still there), else OpenCode's default, else the first one.
     */
    private fun publishModels() {
        val all = _allModels.value
        val list = all.filter { isModelVisible(it.id) }
        _availableModels.value = list
        _modelsError.value = when {
            all.isEmpty() -> "OpenCode 暂未返回可用模型，请刷新模型目录或检查提供商。"
            list.isEmpty() -> "所有模型都已关闭：请到 设置 → OpenCode → 提供商 里开启一些。"
            else -> null
        }
        val cur = _selectedModelId.value
        if (cur.isBlank() || list.none { it.id == cur }) {
            val pick = prefs.model.value.takeIf { p -> list.any { it.id == p } }
                ?: defaultModelId?.takeIf { d -> list.any { it.id == d } }
                ?: list.firstOrNull()?.id.orEmpty()
            if (store.currentConversation.value?.agent != AgentKind.OPENCODE || store.currentConversation.value?.id !in created) {
                _selectedModelId.value = pick
                draftVariantChoice.value = preferredVariantChoice(pick)
                _variant.value = rememberedVariant(pick)
            }
        }
    }

    fun refreshAgents() = refreshModels()

    /** Reads OpenCode's server config (`compaction` buffer and official `warming` cache keepalive settings) if available. */
    fun refreshConfig() {
        backendScope.launch {
            val conversation = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
            val sessionId = conversation?.id?.takeIf { client.sessionRuntimeId(it) != null || it in created }
            val directory = mcpDirectory(conversation) ?: nativeTransferDirectory()
            val scope = try {
                client.mcpLocation(directory, sessionId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            val res = client.get("/config", scope).getOrNull() ?: return@launch
            // Config.latest chooses the last document declaring the requested field.
            val documents = (res as? JsonArray)?.mapNotNull { entry ->
                entry.obj()?.takeIf { it.str("type") == "document" }?.o("info")
            }
            val root = if (documents != null) buildJsonObject {
                for (key in listOf("compaction", "warming")) {
                    documents.lastOrNull { it.containsKey(key) }?.get(key)?.let { put(key, it) }
                }
            } else res.obj()?.let { it.o("data") ?: it } ?: return@launch
            val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
            if (current?.id != conversation?.id ||
                (mcpDirectory(current) ?: nativeTransferDirectory()) != directory) return@launch
            if (scope.native && sessionId == null &&
                scope.runtimeId != ai.antigem.data.local.RuntimeEnvironments.current(application).id) return@launch
            compactionConfig = OpenCodeTranscript.parseCompactionConfig(root.o("compaction"))
            backendScope.launch(worker) { if (attachedId != null) emitNow() }
        }
    }

    private val historyReads = HistoryReadTracker<OpenCodeBridgeClient.McpLocation>(::historyKey, client::sameServer)

    private suspend fun refreshSessionsPeriodically() {
        if (!client.usesRustRuntime()) return refreshSessions()
        val selected = ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val focused = store.currentConversation.value?.takeIf { isFocusedNativeChat(it) }?.id?.let(client::sessionRuntimeId)
        val active = setOf(selected, focused) + _conversations.value.filter { it.isRunning }.mapNotNull { client.sessionRuntimeId(it.id) }
        historyReads.refreshAll(client.activeLocations(), ::refreshSessions) { it.runtimeId in active }
    }

    private val sessionListScopes = mutableMapOf<String?, OpenCodeBridgeClient.McpLocation>()
    private fun historyKey(scope: OpenCodeBridgeClient.McpLocation) =
        scope.runtimeId ?: "remote:" + scope.base

    suspend fun refreshSessions() = historyReads.refreshAll(client.activeLocations(), ::refreshSessions)

    private suspend fun refreshSessions(scope: OpenCodeBridgeClient.McpLocation) = historyReads.refresh(
        scope, { try { client.verifyLocation(scope); true } catch (_: OpenCodeLocationChangedException) { false } },
        { startedAt -> readSessions(scope, startedAt) },
    )

    private suspend fun readSessions(scope: OpenCodeBridgeClient.McpLocation, startedAt: Long) {
        // One unfiltered cursor walk includes both root and child sessions.
        // Never infer children from titles or discard older ones on a partial page.
        val snapshot = client.readCursorPages("/session?limit=200&order=desc", scope, 20).getOrElse { return }
        val active = client.get("/session/active", scope).getOrNull().obj().o("data")
        val records = snapshot.items.associateBy { it.str("id").orEmpty() }.toMutableMap()
        // A long-running child may be older than the bounded list window.
        for (id in active?.keys.orEmpty().filterNot { it in records }.take(64)) {
            client.get("/session/$id", scope).getOrNull().obj().o("data")?.let { records[id] = it }
        }
        val list = records.values.mapNotNull { conversationOf(it, active) }
        withContext(worker) {
            currentCoroutineContext().ensureActive()
            try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return@withContext }
            list.forEach { client.rememberSessionRuntime(it.id, scope.runtimeId) }
            fun onScope(id: String) = !scope.native || client.sessionRuntimeId(id) == scope.runtimeId
            sessionListScopes[scope.runtimeId] = scope
            // A failed active-status request is not evidence that all turns stopped.
            if (active != null) {
                running.removeAll { onScope(it) }
                running.addAll(active.keys.filter { onScope(it) })
            }
            val current = list.filter { onScope(it.id) }
            val previous = if (!snapshot.complete) conversationCatalog.nativeRows else conversationCatalog.nativeRows.filterNot { onScope(it.id) }
            val merged = (current + previous).distinctBy { it.id }
            val listedIds = current.mapTo(HashSet()) { it.id }
            created.addAll(listedIds)
            conversationCatalog.localRows.keys.removeAll(listedIds)
            conversationCatalog.publish(merged)
            if (scope.native) historyReads.record(scope, startedAt)
        }
    }



    // Reuse the detail and active-status response already read by reload.
    private fun updateSessionSummary(id: String, session: JsonObject?, active: JsonObject,
        scope: OpenCodeBridgeClient.McpLocation): Boolean {
        if (session == null || session.str("id") != id ||
            (scope.native && client.sessionRuntimeId(id) != scope.runtimeId)) return false
        val summary = conversationOf(session, active) ?: return false
        created.add(id)
        conversationCatalog.acknowledge(summary)
        return true
    }

    private fun conversationOf(s: JsonObject, active: JsonObject?): Conversation? {
        val id = s.str("id") ?: return null
        val dir = s.o("location").str("directory").orEmpty()
        return Conversation(
            id = id,
            title = s.str("title")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() } ?: "New Chat",
            modelId = OpenCodeTranscript.modelRef(s.o("model")).orEmpty(),
            sessionId = id,
            createdAt = s.o("time").long("created") ?: 0L,
            updatedAt = s.o("time").long("updated") ?: 0L,
            isRunning = active?.containsKey(id) == true,
            workspaceUri = if (dir.isBlank()) "" else "file://$dir",
            parentConversationId = s.str("parentID")?.takeIf { it.isNotBlank() },
            // a sub-agent session is named after its task; the agent that ran it (e.g. "explore") labels it
            subagentRole = s.str("parentID")?.takeIf { it.isNotBlank() }?.let { s.str("title")?.takeIf { t -> t.isNotBlank() } ?: s.str("agent") },
            subagentTypeName = s.str("parentID")?.takeIf { it.isNotBlank() }?.let { s.str("agent") },
            agent = AgentKind.OPENCODE,
            archived = s.o("time").long("archived") != null
        )
    }

    /** Resolve a native descendant even if its creation event preceded the session directory refresh. */
    private suspend fun findInteractionChild(root: String, childId: String,
        scope: OpenCodeBridgeClient.McpLocation): Conversation? {
        var id = childId
        var child: Conversation? = null
        val seen = mutableSetOf<String>()
        while (id != root && seen.add(id)) {
            val existing = conversationCatalog.nativeRows.firstOrNull {
                it.id == id && (!scope.native || client.sessionRuntimeId(id) == scope.runtimeId)
            }
            val session = existing ?: client.get("/session/$id", scope).getOrNull().obj().o("data")
                ?.let { native -> conversationOf(native, null) } ?: return null
            if (child == null) child = session
            id = session.parentConversationId ?: return null
        }
        return child?.takeIf { id == root }
    }

    // Reuse the existing keyed refresh queue: an interaction invalidation is
    // independent of subsequent text, tool and lifecycle events.
    private val childInteractionRefresh = ai.antigem.data.agent.HistoryRefreshQueue<Triple<String, String, OpenCodeBridgeClient.McpLocation>>(
        backendScope, worker,
        { (root, child, scope) -> "${historyKey(scope)}:$root:$child" },
        { (root, child, scope) -> refreshChildInteraction(root, child, scope) },
        debounceMs = 0,
    )

    private suspend fun refreshChildInteraction(root: String, childId: String,
        scope: OpenCodeBridgeClient.McpLocation) {
        if (root == childId || !isCurrentNativeSession(root) || !ownsFocusedSession(scope)) return
        val child = findInteractionChild(root, childId, scope) ?: return
        val (permissions, forms) = coroutineScope {
            val permissionRead = async { client.get("/session/$childId/permission", scope).getOrNull().obj().a("data") }
            val formRead = async { client.get("/session/$childId/form", scope).getOrNull().obj().a("data") }
            permissionRead.await() to formRead.await()
        }
        if (!isCurrentNativeSession(root) || !ownsFocusedSession(scope)) return
        try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return }
        if (!isCurrentNativeSession(root)) return
        val old = _childInteractions.value.firstOrNull { it.parentId == root && it.sessionId == childId }
        val approval = permissions?.isNotEmpty() ?: old?.needsApproval ?: false
        val input = forms?.any { it.obj().o("state").str("status")?.let { status -> status == "pending" } ?: true }
            ?: old?.needsInput ?: false
        val others = _childInteractions.value.filter { it.parentId == root && it.sessionId != childId }
        _childInteractions.value = if (approval || input) others + ChildInteraction(root, childId, child.title, approval, input) else others
        if (conversationCatalog.nativeRows.none { it.id == childId }) conversationCatalog.publish(conversationCatalog.nativeRows + child)
    }

    /** A new child can be linked by its tool event before the next history inventory. */
    suspend fun discoverNativeChild(parentId: String, childId: String): Result<Unit> = withContext(worker) {
        runCatching {
            val scope = client.mcpLocation(null, parentId)
            val session = client.get("/session/$childId", scope).getOrThrow().obj().o("data")
            check(session?.str("parentID") == parentId && session.str("id") == childId) {
                "无法确认子 Agent 所属会话。"
            }
            val active = client.get("/session/active", scope).getOrNull().obj().o("data")
            client.verifyLocation(scope)
            if (active != null) {
                if (childId in active) running.add(childId) else running.remove(childId)
            }
            check(updateSessionSummary(childId, session, active ?: JsonObject(emptyMap()), scope))
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    // ------------------------------------------------------------------ AgentChatBackend

    private val catalogCachePrefs by lazy {
        application.getSharedPreferences("opencode_catalog_cache", android.content.Context.MODE_PRIVATE)
    }

    private fun currentCatalogOrigin(): String =
        if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
        else ai.antigem.data.local.RuntimeEnvironments.current(application).id

    private fun saveCachedModels(origin: String, models: List<AiModel>, defaultId: String?) {
        if (models.isEmpty()) return
        runCatching {
            val normalized = models.take(120).map { m ->
                if (defaultId != null) m.copy(isDefault = m.id == defaultId) else m
            }
            val payload = kotlinx.serialization.json.buildJsonObject {
                put("defaultId", kotlinx.serialization.json.JsonPrimitive(defaultId ?: ""))
                put("models", ai.antigem.data.agent.AgentModelCatalogCache.encodeModels(normalized, maxCount = 120))
            }.toString()
            catalogCachePrefs.edit().putString("catalog:$origin", payload).apply()
        }
    }

    private fun restoreCachedModelsIfEmpty(origin: String) {
        if (_availableModels.value.isNotEmpty()) return
        runCatching {
            val raw = catalogCachePrefs.getString("catalog:$origin", null) ?: return
            val root = ai.antigem.data.agent.AgentModelCatalogCache.parseElement(raw)
                ?.let { with(ai.antigem.data.agent.AgentModelCatalogCache) { it.asJsonObjectOrNull() } }
                ?: return
            val savedDefault = with(ai.antigem.data.agent.AgentModelCatalogCache) {
                root.stringValue("defaultId")?.takeIf { it.isNotBlank() }
            }
            val arr = with(ai.antigem.data.agent.AgentModelCatalogCache) { root.arrayValue("models") } ?: return
            val restored = arr.mapNotNull { item ->
                with(ai.antigem.data.agent.AgentModelCatalogCache) { item.asJsonObjectOrNull() }?.let { obj ->
                    ai.antigem.data.agent.AgentModelCatalogCache.decodeModel(
                        obj = obj,
                        defaultFamily = ai.antigem.domain.model.ModelFamily.OTHER,
                        defaultKey = { it },
                        defaultModelId = savedDefault,
                    )
                }
            }
            if (restored.isNotEmpty()) {
                _allModels.value = restored
                if (defaultModelId == null) defaultModelId = savedDefault
                publishModels()
            }
        }
    }

    override fun startNewChat() {
        childInteractionRefresh.cancel()
        _childInteractions.value = emptyList()
        clearNativeInbox()
        _nativeRevert.value = null
        restoreCachedModelsIfEmpty(currentCatalogOrigin())
        val id = newId("ses", descending = true)
        val conv = Conversation(
            id = id,
            title = "New Chat",
            modelId = _selectedModelId.value,
            sessionId = id,
            agent = AgentKind.OPENCODE
        ).withDraftWorkspace(ai.antigem.data.agent.nativeDraftWorkspace(application))
        _selectedModelId.value = prefs.model.value.takeIf { p -> _availableModels.value.any { it.id == p } }
            ?: defaultModelId?.takeIf { d -> _availableModels.value.any { it.id == d } }
            ?: _availableModels.value.firstOrNull()?.id.orEmpty()
        _agent.value = prefs.agent.value
        draftVariantChoice.value = preferredVariantChoice(_selectedModelId.value)
        _variant.value = rememberedVariant(_selectedModelId.value)
        effectivePermissionMode.value = prefs.permissionMode.value
        store.currentConversation.value = conv.copy(modelId = _selectedModelId.value)
        _conversationError.value = null
        _isLoadingConversation.value = false
        _isStreaming.value = false
        _pendingForms.value = emptyList()
        _pendingPermissions.value = emptyList()
        _notice.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        backendScope.launch(worker) {
            attachedId = id
            permissionScope = null
            formScope = null
            transcript.reset(id)
            emitNow()
        }
        if (_state.value != OpenCodeState.READY || settingsCatalogLocation == null) {
            backendScope.launch {
                if (client.usesRustRuntime() && store.currentConversation.value?.id == id &&
                    (_state.value != OpenCodeState.READY || settingsCatalogLocation == null)) {
                    retryConnections()
                }
            }
        }
    }

    fun canChangeWorkspace(conversationId: String): Boolean =
        conversationId !in created && !_isStreaming.value

    /** The folder of the fresh chat (nothing sent yet). */
    fun setWorkspaceOfNewChat(path: String) {
        val conv = store.currentConversation.value ?: return
        if (conv.agent != AgentKind.OPENCODE || conv.id in created || _isStreaming.value) return
        store.currentConversation.value = conv.withDraftWorkspace(path)
    }

    override fun selectConversation(id: String) {
        childInteractionRefresh.cancel()
        _childInteractions.value = emptyList()
        clearNativeInbox()
        _nativeRevert.value = null
        val conv = _conversations.value.find { it.id == id }
            ?: Conversation(id = id, title = "OpenCode 聊天", sessionId = id, agent = AgentKind.OPENCODE)
        created.add(id)
        store.currentConversation.value = conv
        if (conv.modelId.isNotBlank()) _selectedModelId.value = conv.modelId
        _variant.value = null
        _agent.value = ""
        effectivePermissionMode.value = ""
        _conversationError.value = null
        _isLoadingConversation.value = true
        _pendingForms.value = emptyList()
        _pendingPermissions.value = emptyList()
        _notice.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _messages.value = emptyList()
        backendScope.launch(worker) {
            attachedId = id
            permissionScope = null
            formScope = null
            transcript.reset(id)
            reload(id)
            _isLoadingConversation.value = false
        }
    }

    /** Loads the chat's messages, pending approvals and questions from OpenCode (on [worker]). */
    private suspend fun reload(id: String, capturedScope: OpenCodeBridgeClient.McpLocation? = null, recentOnly: Boolean = false): Boolean {
        val reloadStartedAt = System.nanoTime()
        val permissionSequenceAtStart = permissionReadSequence
        val scope = capturedScope ?: try {
            client.mcpLocation(null, id)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (attachedId == id) _conversationError.value = "无法连接此会话的 OpenCode 实例：${error.message}"
            return false
        }
        val history = client.readCursorPages("/session/$id/message?limit=200&order=desc", scope, if (recentOnly) 1 else 10)
            .getOrElse { e ->
                if (attachedId == id) _conversationError.value = "无法加载此聊天：${e.message}"
                return false
            }
        val items = history.items
        val (activeStatus, sessionInfo, interactions) = coroutineScope {
            val statusRead = async { client.get("/session/active", scope).getOrNull().obj().o("data") }
            val sessionRead = async { client.get("/session/$id", scope).getOrNull().obj().o("data") }
            val permissionRead = async { client.get("/session/$id/permission", scope).getOrNull().obj().a("data")?.mapNotNull { it.obj() } }
            val formRead = async { client.get("/session/$id/form", scope).getOrNull().obj().a("data")?.mapNotNull { it.obj() } }
            Triple(statusRead.await(), sessionRead.await(), permissionRead.await() to formRead.await())
        }
        if (activeStatus == null) {
            if (attachedId == id) _notice.value = "暂无法确认 CLI 任务状态，等待重新同步。"
            return false
        }
        val active = activeStatus.containsKey(id)
        val (perms, forms) = interactions
        try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return false }
        if (attachedId != id) return false
        if (!history.complete && !recentOnly) _conversationError.value = "历史尚未全部读取，当前仅显示最近一部分消息。"
        refreshNativeInbox(id, scope)
        if (attachedId != id) return false
        try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return false }
        // a turn started while this was loading (a message sent right after the last reply): the snapshot is older than
        // what is on screen, and the turn's end loads it again
        if (!active && transcript.isTurnActive && turnStartedAt > reloadStartedAt) return false
        if (recentOnly) {
            if (active || transcript.isTurnActive || turnStartedAt > reloadStartedAt) return false
            if (history.complete) transcript.loadHistory(items, false)
            else if (!transcript.mergeRecentHistory(items)) return reload(id, scope)
        } else transcript.loadHistory(items, active)
        permissionScope = scope.takeIf { perms != null }
        formScope = scope.takeIf { forms != null }
        if (perms != null) {
            transcript.pendingPermissions.clear()
            for (p in perms) permissionOf(p)?.let { transcript.addPermission(it) }
        }
        if (forms != null) transcript.pendingForms.clear()
        for (f in forms.orEmpty()) {
            if (f.o("state").str("status")?.let { it != "pending" } == true) continue
            val fid = f.str("id") ?: continue
            transcript.addForm(OpenCodeTranscript.Form(fid, id, f.str("title").orEmpty(), f.a("fields").orEmpty().mapNotNull { it.obj() },
                f.o("metadata") ?: JsonObject(emptyMap())))
        }
        publishNativeRevert(id, scope, sessionInfo)
        sessionInfo?.let { s ->
            if (s.str("id") == id) updateNativeLocation(s)
            OpenCodeTranscript.modelRef(s.o("model"))?.let {
                _selectedModelId.value = it
                _variant.value = s.o("model").str("variant")
            }
            if (permissionSequenceAtStart == permissionReadSequence && isCurrentNativeSession(id)) {
                s.str("agent")?.let { _agent.value = it }
                scheduleEffectivePermission(id, scope, s)
            }
        }
        if (active) {
            running.add(id)
            lastActivityAt = System.currentTimeMillis()
            startWatchdog()
        } else running.remove(id)
        val catalogUpdated = updateSessionSummary(id, sessionInfo, activeStatus, scope)
        if (!catalogUpdated) conversationCatalog.publish()
        emitNow()
        // Only active or previously observed requests need recovery; idle children are not queried.
        val candidates = activeStatus.keys.filter { childId ->
            conversationCatalog.nativeRows.any { it.id == childId && it.parentConversationId != null }
        } + _childInteractions.value.filter { it.parentId == id }.map { it.sessionId }
        for (childId in candidates.distinct()) {
            if (!isCurrentNativeSession(id)) break
            childInteractionRefresh.schedule(Triple(id, childId, scope))
        }
        return catalogUpdated
    }

    private fun permissionOf(p: JsonObject): OpenCodeTranscript.Permission? {
        val id = p.str("id") ?: return null
        return OpenCodeTranscript.Permission(
            id = id,
            sessionId = p.str("sessionID").orEmpty(),
            action = p.str("action").orEmpty(),
            resources = p.a("resources").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
            save = p.a("save").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
            toolCallId = p.o("source").str("id"),
            messageId = p.o("source").str("messageID"),
            metadata = p.o("metadata") ?: JsonObject(emptyMap())
        )
    }

    /** Everything that may have been missed while the event stream was down. */
    override fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean =
        submitMessage(content, onNotSent, onAccepted)

    private fun submitMessage(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit,
                              replayAttachments: List<ChatAttachment>? = null): Boolean {
        val atts = replayAttachments ?: store.attachments.value
        if (content.isBlank() && atts.isEmpty()) return false
        val conv = store.currentConversation.value ?: return false
        if (conv.agent != AgentKind.OPENCODE) return false
        if (_nativeInbox.value.sessionId == conv.id && _nativeInbox.value.items.any { it.type == "move" }) {
            _toasts.tryEmit("原生会话移动尚未完成，请等待工作区更新或取消待处理移动。")
            return false
        }
        if (_state.value.isBlocking && client.sessionRuntimeId(conv.id) == null) {
            _toasts.tryEmit("OpenCode 不可用：${_state.value.label}。请检查设置 → OpenCode。")
            return false
        }
        val text = content.trim()
        // Match the wire text, not collapsed custom prompt expansions.
        val slashName = Regex("""^/([A-Za-z0-9_.:-]+)(?=\s|$)""").find(text)?.groupValues?.get(1)
        if (slashName == "compact" && text == "/compact" && atts.isEmpty()) {
            backendScope.launch {
                readNativeContext(conv.id).onSuccess { requestNativeCompaction(it) }
                    .onFailure { _toasts.tryEmit("无法压缩：" + it.message) }
            }
            return true
        }
        if (replayAttachments == null) store.attachments.value = emptyList()
        val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
            val first = ai.antigem.data.remote.PromptExpansion.collapse(text.ifBlank { "Attachment" }).lines().firstOrNull { it.isNotBlank() } ?: "Chat"
            first.take(40) + if (first.length > 40) "..." else ""
        } else conv.title
        val updated = conv.copy(title = title, updatedAt = System.currentTimeMillis(), modelId = _selectedModelId.value)
        store.currentConversation.value = updated
        _isStreaming.value = true
        _conversationError.value = null
        val msgId = newId("msg", descending = false)
        backendScope.launch(worker) {
            val slashLocation = if (slashName != null) try {
                slashLocation(conv)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onNotSent(conv.id)
                _toasts.tryEmit("无法连接原生命令服务：" + failure.message)
                if (store.currentConversation.value?.id == conv.id) {
                    if (replayAttachments == null) store.attachments.value = atts
                    _isStreaming.value = false
                    _conversationError.value = failure.message
                }
                return@launch
            } else null
            val inventory = if (slashLocation != null) try {
                readSlashInventory(slashLocation).also {
                    require(slashName != null && (slashName in it.commandNames || slashName in it.skillIds)) {
                        "当前 OpenCode 会话不支持 /$slashName"
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onNotSent(conv.id)
                _toasts.tryEmit(failure.message ?: "原生命令不可用")
                if (store.currentConversation.value?.id == conv.id) {
                    if (replayAttachments == null) store.attachments.value = atts
                    _isStreaming.value = false
                    _conversationError.value = failure.message
                }
                return@launch
            } else null
            if (slashLocation != null && store.currentConversation.value?.let {
                    it.id == conv.id && it.workspaceUri == conv.workspaceUri
                } != true) {
                onNotSent(conv.id)
                return@launch
            }
            if (attachedId != conv.id) {
                attachedId = conv.id
                permissionScope = null
                formScope = null
                transcript.reset(conv.id)
            }
            // OpenCode was still replying in this chat: the message waits in its queue (its checkpoint is mid-turn)
            val busy = transcript.isTurnActive
            // images show as previews, other files sent by the app by name; files by path come from the text's list
            val inline = atts.filter { !it.base64.isNullOrBlank() }
            ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "opencode", msgId, atts)
            if (busy) {
                // Keep queued messages in the unified queued-messages card until OpenCode consumes them into the transcript.
                addPendingQueued(conv.id, msgId, text, atts.size)
            } else {
                transcript.addLocalPrompt(msgId, text, atts.filter { !it.reference && it !in inline }.map { it.name }, inline)
                turnStartedAt = System.nanoTime()
                lastActivityAt = System.currentTimeMillis()
                startWatchdog()
                emitNow()
            }
            if (conv.id !in created) {
                ensureMemoryMcpAttached(slashLocation).onFailure {
                    Log.w("OpenCodeChatBackend", "Unable to attach shared memory MCP", it)
                }
                conversationCatalog.localRows[conv.id] = updated
                running.add(conv.id)
                conversationCatalog.publish()
                val requestedPermission = effectivePermissionMode.value.ifBlank { prefs.permissionMode.value }
                val sessionRules = resolveRustPermissionRules(requestedPermission, _agent.value).getOrElse { err ->
                    onNotSent(conv.id)
                    fail(conv.id, msgId, "无法解析 OpenCode 权限规则", err)
                    return@launch
                }
                val body = buildJsonObject {
                    put("id", conv.id)
                    workspacePath(conv)?.let { dir -> put("location", buildJsonObject { put("directory", dir) }) }
                    val selectedVariant = if (draftVariantChoice.value == "inherit-model-variant")
                        rememberedVariant(_selectedModelId.value) else _variant.value
                    modelRefJson(_selectedModelId.value, selectedVariant)?.let { put("model", it) }
                    if (_agent.value.isNotBlank()) put("agent", _agent.value)
                    sessionRules?.let { put("permissions", it) }
                }
                val r = client.post("/session", body, slashLocation)
                if (r.isFailure) {
                    onNotSent(conv.id)
                    fail(conv.id, msgId, "无法启动 OpenCode 聊天", r.exceptionOrNull())
                    return@launch
                }
                created.add(conv.id)
                if (store.currentConversation.value?.id == conv.id) effectivePermissionMode.value = requestedPermission
            } else {
                running.add(conv.id)
                conversationCatalog.publish()
            }
            // project checkpoint (when on): the files right before OpenCode gets the message
            val checkpointRuntime = client.sessionRuntimeId(conv.id)
            if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
                val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
                if (busy) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.OPENCODE, conv.id, updated.workspaceUri, msgId, text, storage = storage)
                else ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.OPENCODE, conv.id, updated.workspaceUri, msgId, text, storage = storage)
            }
            val files = mutableListOf<JsonObject>()
            val notes = mutableListOf<String>()
            for (a in atts) attachmentPart(a, files, notes, replay = replayAttachments != null)
            val promptText = (listOf(text) + notes).filter { it.isNotBlank() }.joinToString("\n\n")
            // "/name …" picked from the "/" menu: one of OpenCode's commands runs through its command call (OpenCode
            // stores the command's own prompt as the message, so the typed one is dropped); a skill is attached
            if (slashName != null && inventory?.commandNames?.contains(slashName) == true) {
                val args = text.removePrefix("/$slashName").trim()
                val r = client.post("/session/${conv.id}/command", buildJsonObject {
                    put("name", slashName)
                    put("text", (listOf(args) + notes).filter { it.isNotBlank() }.joinToString("\n\n"))
                    if (files.isNotEmpty()) put("files", JsonArray(files))
                }, slashLocation)
                if (r.isFailure) {
                    if (busy) {
                        removePendingQueued(conv.id, msgId)
                        _toasts.tryEmit("OpenCode 没能执行 /$slashName：${r.exceptionOrNull()?.message ?: "未知错误"}")
                    } else {
                        fail(conv.id, msgId, "OpenCode 没能执行 /$slashName", r.exceptionOrNull())
                    }
                } else if (busy) {
                    if (attachedId == conv.id) refreshNativeInbox(conv.id, slashLocation)
                    removePendingQueued(conv.id, msgId)
                } else {
                    transcript.dropLocal(msgId)
                    emitNow()
                    onAccepted(conv.id)
                }
                return@launch
            }
            val r = client.post("/session/${conv.id}/prompt", buildJsonObject {
                put("id", msgId)
                put("text", promptText.ifBlank { "See the attached file." })
                if (files.isNotEmpty()) put("files", JsonArray(files))
                if (slashName != null && inventory?.skillIds?.contains(slashName) == true) put("skills", buildJsonArray { add(buildJsonObject { put("id", slashName) }) })
            }, slashLocation)
            if (r.isFailure) {
                if (busy) {
                    removePendingQueued(conv.id, msgId)
                    _toasts.tryEmit("OpenCode 没有接收这条消息：${r.exceptionOrNull()?.message ?: "未知错误"}")
                } else {
                    fail(conv.id, msgId, "OpenCode 没有接收这条消息", r.exceptionOrNull())
                }
            } else if (busy) {
                if (attachedId == conv.id) refreshNativeInbox(conv.id, slashLocation)
                removePendingQueued(conv.id, msgId)
            } else {
                onAccepted(conv.id)
            }
        }
        return true
    }

    /** Synchronize the shared MCP before a new OpenCode session is created; never replace an unrelated server. */
    private suspend fun ensureMemoryMcpAttached(
        preferredLocation: OpenCodeBridgeClient.McpLocation? = null,
    ): Result<Boolean> = runCatching {
        if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
        val runtimeId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val location = preferredLocation ?: client.catalogLocation(expectedRuntimeId = runtimeId)
        val existing = client.mcpList(location).getOrThrow()
            .firstOrNull { it.name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME }
        ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
            context = application,
            agent = AgentKind.OPENCODE,
            runtimeId = runtimeId,
            existingPresent = existing != null,
            existingConfig = existing?.config,
            onRemove = {
                client.removeMcp(
                    ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                    location = location,
                ).getOrThrow()
            },
            onUpsert = { endpoint, _ ->
                client.addRemoteMcp(
                    ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                    endpoint.url,
                    endpoint.headers,
                    location = location,
                ).getOrThrow()
            },
        )
    }

    private fun attachmentPart(a: ChatAttachment, files: MutableList<JsonObject>, notes: MutableList<String>, replay: Boolean = false) {
        val b64 = a.base64
        // a file by path is already listed in the message's text; only an image's shrunk copy is sent itself
        if (a.reference && b64.isNullOrBlank()) return
        val mime = a.mimeType ?: if (a.isImage) "image/png" else "application/octet-stream"
        if (b64.isNullOrBlank()) {
            if (a.path.startsWith("/")) notes.add("Attached file: ${a.path}")
            return
        }
        // A native historical payload already has its MIME and bytes. Let OpenCode resolve
        // supported media (including PDFs) instead of narrowing replay to our picker formats.
        if (replay || a.isImage || mime.startsWith("image/")) {
            files.add(buildJsonObject {
                put("uri", "data:$mime;base64,$b64")
                put("name", a.name)
                put("source", buildJsonObject { put("type", "inline") })
            })
            return
        }
        if (ai.antigem.data.files.AttachedFiles.decodeInlineText(a) != null) {
            files.add(buildJsonObject {
                put("uri", "data:text/plain;base64,$b64")
                put("name", a.name)
                put("source", buildJsonObject { put("type", "inline") })
            })
            return
        }
        notes.add("(The attachment ${a.name} could not be sent)")
    }

    private fun fail(id: String, msgId: String, title: String, e: Throwable?) {
        Log.w(TAG, "$title: ${e?.message}")
        running.remove(id)
        if (attachedId == id) {
            transcript.failLocalPrompt(msgId, title, e?.message ?: "未知错误")
            emitNow()
        }
        conversationCatalog.publish()
    }

    /** Stops a chat's turn, open or not. Reconcile a missing terminal event from native status. */
    suspend fun interrupt(id: String): Result<Unit> = withContext(worker) {
        runCatching {
            val started = turnStartedAt
            val scope = client.mcpLocation(null, id)
            val result = client.post("/session/$id/interrupt", location = scope)
            // An interrupt can itself fail when a session's location no longer exists.
            // Only the same server's active-session list can confirm that it is already idle.
            val active = client.get("/session/active", scope).getOrNull().obj().o("data")
            if (active != null && !active.containsKey(id)) {
                if (attachedId != id || turnStartedAt == started) {
                    if (running.remove(id)) conversationCatalog.publish()
                    if (attachedId == id && transcript.isTurnActive) {
                        transcript.apply("session.execution.interrupted", JsonObject(emptyMap()))
                        emitNow()
                    }
                }
            } else {
                result.getOrThrow()
            }
            Unit
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    override fun stopStreaming() {
        val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
        backendScope.launch(worker) {
            interrupt(id).onFailure { _toasts.tryEmit("无法停止：${it.message}") }
        }
    }

    override fun deleteConversation(id: String) {
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        backendScope.launch {
            val existed = id in created
            val r = if (existed) client.api("DELETE", "/session/$id") else Result.success(JsonNull)
            if (r.isFailure) {
                _toasts.tryEmit("无法删除聊天：${r.exceptionOrNull()?.message}")
                return@launch
            }
            backendScope.launch(worker) {
                conversationCatalog.localRows.remove(id)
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
            client.post("/session/$id/fork", buildJsonObject { })
                .onSuccess { res ->
                    val newId = res.obj().o("data").str("id") ?: res.obj().str("id")
                    refreshSessions()
                    if (newId != null) {
                        ai.antigem.data.files.AttachedFiles.shareCopies(application, id, newId)
                        selectConversation(newId)
                    }
                }
                .onFailure { _toasts.tryEmit("无法复制聊天：${it.message}") }
        }
    }

    /** Chats already checked for a title in this run of the app. */
    private val titleChecked = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * OpenCode names a new chat itself right after the first message, but only when its title call works: when it fails
     * (no small model, quota, …) the chat keeps no title and the app's first-message title stays. After the first reply,
     * once: if OpenCode set no title by then, one is made with the chat's own model in a single stateless call (only the
     * first message, no chat context) and saved as the chat's title.
     */
    private fun titleIfMissing(sessionId: String) {
        val prompts = transcript.userPrompts()
        if (prompts.size != 1 || !titleChecked.add(sessionId)) return
        val subject = ai.antigem.data.agent.titleSubject(prompts.first()).take(900)
        if (subject.isBlank()) return
        val model = modelRefJson(_selectedModelId.value)
        backendScope.launch {
            delay(6_000)
            val current = client.get("/session/$sessionId").getOrNull().obj().o("data").str("title")
            if (!current.isNullOrBlank()) return@launch
            // one stateless call with just this prompt (the chat's own context would be its whole system prompt, tools
            // and history); an OpenCode without it gets no title rather than that heavy call
            val text = client.post("/experimental/generate/text", buildJsonObject {
                put("prompt", "Name this conversation for a list of past chats: reply with a title of three to five words and " +
                    "nothing else (one line, no quotes, no trailing period). Name the subject; do not answer the request.\n\n" +
                    "First message:\n$subject")
                model?.let { put("model", it) }
            }).getOrNull().obj().o("data").str("text") ?: return@launch
            val title = ai.antigem.data.remote.PromptExpansion.cleanTitle(text).lines().firstOrNull { it.isNotBlank() }
                ?.trim()?.trim('"', '\'', '`')?.removeSuffix(".")?.take(60)?.takeIf { it.isNotBlank() } ?: return@launch
            client.api("PATCH", "/session/$sessionId", buildJsonObject { put("title", title) })
                .onSuccess { backendScope.launch(worker) { conversationCatalog.rename(sessionId, title) } }
                .onFailure { Log.w(TAG, "could not save the title of $sessionId: ${it.message}") }
        }
    }


    override fun renameConversation(id: String, title: String) {
        backendScope.launch {
            client.api("PATCH", "/session/$id", buildJsonObject { put("title", title) })
                .onSuccess { response ->
                    val session = response.obj().o("data")
                    val nativeTitle = session.str("title")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() }
                    if (session.str("id") == id && nativeTitle != null) {
                        withContext(worker) { conversationCatalog.rename(id, nativeTitle) }
                    } else if (!client.usesRustRuntime()) refreshSessions()
                    // Native session.renamed is authoritative when the response has no summary.
                }
                .onFailure { _toasts.tryEmit("无法重命名：${it.message}") }
        }
    }

    /** Archives / unarchives a chat (`PATCH /session/{id}` with `archived`); native events update the corresponding session. */
    override fun setArchived(id: String, archived: Boolean) {
        backendScope.launch {
            if (id !in created) return@launch
            client.api("PATCH", "/session/$id", buildJsonObject { put("archived", archived) })
                .onSuccess {
                    if (!client.usesRustRuntime() || !withContext(worker) { conversationCatalog.archive(id, archived) }) refreshSessions()
                }
                .onFailure { _toasts.tryEmit("无法${if (archived) "归档" else "取消归档"}聊天：${it.message}") }
        }
    }

    /** Export only from the generation that supplied the listed session identity. */
    suspend fun exportNativeSession(id: String, sanitize: Boolean): Result<String> = withContext(worker) {
        runCatching {
            val scope = client.mcpLocation(null, id)
            check(client.sameServer(sessionListScopes[scope.runtimeId], scope) && conversationCatalog.nativeRows.any { it.id == id }) {
                "会话列表已失效或该会话尚未建立，请刷新后重试。"
            }
            client.exportNativeSession(id, sanitize, scope).getOrThrow()
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /** The reviewed payload and destination remain bound to one native generation. */
    class NativeImportReview internal constructor(
        val id: String, val title: String, val messageCount: Int, val parentId: String?,
        val directory: String, val carriesPermissions: Boolean,
        internal val info: JsonObject, internal val messages: kotlinx.serialization.json.JsonArray,
        internal val location: OpenCodeBridgeClient.McpLocation
    ) {
        internal val submitted = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private fun nativeTransferDirectory(): String? = ai.antigem.data.agent.activeWorkspaceUri().removePrefix("file://")
        .takeIf { it.startsWith("/") }
        ?.let { ai.antigem.data.local.RuntimeEnvironments.projectPathForCurrent(application, it) }

    suspend fun prepareNativeImport(text: String): Result<NativeImportReview> = withContext(worker) {
        runCatching {
            val location = client.mcpLocation(null)
            check(location.isNativeConnected) { "OpenCode native service is not running" }
            val directory = nativeTransferDirectory() ?: error("请先通过现有工作区入口选择目标项目。")
            require(text.toByteArray(Charsets.UTF_8).size <= 16 * 1024 * 1024) { "归档超过 16 MiB 上限。" }
            val root = OpenCodeJson.parseToJsonElement(text).obj() ?: error("不是 OpenCode JSON 归档。")
            val data = if (root.containsKey("data")) root.o("data") ?: error("归档 data 无效。") else root
            val info = data.o("info") ?: error("归档缺少会话信息。")
            val messages = data.a("messages") ?: error("归档缺少原生消息。")
            val id = info.str("id")?.takeIf { it.isNotBlank() } ?: error("归档缺少会话 ID。")
            require(messages.all { it is JsonObject }) { "归档包含无效消息记录。" }
            client.verifyLocation(location)
            check(nativeTransferDirectory() == directory) { "目标工作区已切换，请重新选择文件。" }
            NativeImportReview(id, info.str("title").orEmpty(), messages.size, info.str("parentID"),
                directory, info["permissions"] != null && info["permissions"] != JsonNull, info, messages, location)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    suspend fun confirmNativeImport(review: NativeImportReview): Result<String> = withContext(worker) {
        runCatching {
            client.verifyLocation(review.location)
            check(nativeTransferDirectory() == review.directory) { "目标工作区已切换，请重新审阅。" }
            check(review.submitted.compareAndSet(false, true)) { "该审阅已经提交，请先刷新原生历史。" }
            val id = client.importNativeSession(review.info, review.messages, review.directory, review.location).getOrThrow()
            scheduleRefresh()
            id
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    class NativeMoveReview internal constructor(
        val id: String, val title: String, val source: String, val destination: String,
        internal val location: OpenCodeBridgeClient.McpLocation
    ) {
        internal val submitted = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private suspend fun readMoveSource(id: String, location: OpenCodeBridgeClient.McpLocation): JsonObject {
        check(client.sameServer(sessionListScopes[location.runtimeId], location) && conversationCatalog.nativeRows.any { it.id == id }) {
            "原生会话列表已失效，请刷新。"
        }
        check(store.currentConversation.value?.id != id) { "请先离开要移动的聊天，再操作历史记录。" }
        val active = client.get("/session/active", location).getOrThrow().obj().o("data")
            ?: error("无法确认原生运行状态。")
        val inbox = client.get("/session/$id/inbox", location).getOrThrow().obj().a("data")
            ?: error("无法确认原生待处理任务。")
        val session = client.get("/session/$id", location).getOrThrow().obj().o("data")
            ?: error("无法确认原生会话位置。")
        check(session.str("id") == id && session.str("parentID").isNullOrBlank()) { "仅支持从根会话发起移动。" }
        check(!active.containsKey(id) && inbox.isEmpty() &&
            (session["revert"] == null || session["revert"] == JsonNull) &&
            store.currentConversation.value?.id != id) { "会话有正在执行或待处理的任务、暂存回退，或已打开，请先处理。" }
        return session
    }

    suspend fun prepareNativeMove(id: String): Result<NativeMoveReview> = withContext(worker) {
        runCatching {
            val location = client.mcpLocation(null, id)
            val destination = nativeTransferDirectory() ?: error("请先通过工作区入口选择目标项目。")
            val session = readMoveSource(id, location)
            val source = session.o("location").str("directory") ?: error("会话缺少源目录。")
            check(source != destination) { "会话已在该工作区。" }
            check(nativeTransferDirectory() == destination) { "目标项目已切换，请重新审阅。" }
            client.verifyLocation(location)
            NativeMoveReview(id, session.str("title").orEmpty(), source, destination, location)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /** true means the root location was confirmed; false means accepted but not yet observed. */
    suspend fun confirmNativeMove(review: NativeMoveReview): Result<Boolean> = withContext(worker) {
        runCatching {
            client.verifyLocation(review.location)
            val before = readMoveSource(review.id, review.location)
            check(before.o("location").str("directory") == review.source &&
                nativeTransferDirectory() == review.destination) { "源会话或目标工作区已变化，请重新审阅。" }
            check(review.submitted.compareAndSet(false, true)) { "移动请求已经提交，请先检查历史和待处理任务。" }
            try {
                client.moveNativeSession(review.id, review.destination, review.location).getOrThrow()
                val after = client.get("/session/${review.id}", review.location).getOrNull().obj().o("data")
                val confirmed = after.str("id") == review.id &&
                    after.o("location").str("directory") == review.destination
                if (confirmed && after != null) updateNativeLocation(after)
                confirmed
            } finally { scheduleRefresh() }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /** A native location change also updates the active chat's app-side workspace metadata. */
    private fun updateNativeLocation(session: JsonObject) {
        val id = session.str("id") ?: return
        val directory = session.o("location").str("directory")?.takeIf { it.startsWith("/") } ?: return
        val uri = "file://$directory"
        conversationCatalog.nativeRows = conversationCatalog.nativeRows.map {
            if (it.id == id) it.copy(workspaceUri = uri, workingDirectory = directory) else it
        }
        store.currentConversation.value?.takeIf { it.id == id && it.agent == AgentKind.OPENCODE }?.let {
            store.currentConversation.value = it.copy(workspaceUri = uri, workingDirectory = directory)
        }
        conversationCatalog.publish()
    }

    class NativePluginInventory internal constructor(
        val directory: String, val entries: List<OpenCodeBridgeClient.NativePlugin>,
        val canCheck: Boolean, val canUpdate: Boolean,
        internal val location: OpenCodeBridgeClient.McpLocation
    )

    suspend fun readNativePlugins(previous: NativePluginInventory? = null, checkUpdates: Boolean = false):
        Result<NativePluginInventory> = withContext(worker) {
        runCatching {
            val directory = nativeTransferDirectory() ?: error("请先选择工作区。")
            val location = previous?.location ?: client.mcpLocation(directory)
            check(location.directory == directory) { "工作区已切换，请刷新插件目录。" }
            val items = client.listNativePlugins(location, checkUpdates).getOrThrow()
            check(nativeTransferDirectory() == directory) { "工作区已切换，请刷新插件目录。" }
            NativePluginInventory(directory, items, location.isNativeConnected,
                location.isNativeConnected, location)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    suspend fun updateNativePlugin(snapshot: NativePluginInventory, reviewed: OpenCodeBridgeClient.NativePlugin):
        Result<Unit> = withContext(worker) {
        runCatching {
            val target = reviewed.target ?: error("只能更新官方包插件。")
            check(reviewed.sourceType == "package" && reviewed.outdated && !reviewed.updating &&
                reviewed in snapshot.entries && snapshot.canUpdate)
            check(nativeTransferDirectory() == snapshot.directory) { "工作区已切换，请刷新。" }
            val fresh = client.listNativePlugins(snapshot.location).getOrThrow()
            check(fresh.any { it == reviewed }) { "插件状态已变化，请重新检查更新。" }
            val active = client.get("/session/active", snapshot.location).getOrThrow().obj().o("data")
                ?: error("无法确认运行中的会话。")
            check(active.isEmpty() && nativeTransferDirectory() == snapshot.directory) {
                "存在运行中的原生会话或工作区已变化，请稍后更新。"
            }
            client.updateNativePlugin(target, snapshot.location).getOrThrow()
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    suspend fun installNativePlugin(snapshot: NativePluginInventory, packageSpec: String): Result<Unit> =
        withContext(worker) {
            runCatching {
                val spec = packageSpec.trim()
                require(spec.length in 1..214 &&
                    spec.matches(Regex("^(@[a-z0-9-~][a-z0-9-._~]*/)?[a-z0-9-~][a-z0-9-._~]*(@[A-Za-z0-9._^~-]+)?$"))) {
                    "请输入有效的 npm 插件包名（例如 @tavily/opencode-plugin 或 opencode-mem）。"
                }
                check(!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                    "远程模式暂不支持直接安装 npm 插件，请在远程终端运行 opencode plugin add $spec。"
                }
                val runtime = ai.antigem.data.local.RuntimeEnvironments.current(application)
                check(runtime.isInstalled && runtime.supportsStdio) { "本地 OpenCode 运行环境不可用。" }
                check(nativeTransferDirectory() == snapshot.directory) { "工作区已切换，请刷新后重试。" }
                val binary = ai.antigem.data.local.RuntimeEnvironments.resolveManagedCli(runtime, "opencode")
                    ?: runtime.resolveExecutable("opencode", runtime.homePath, emptyMap())
                val result = runtime.executeArgv(
                    listOf(binary, "plugin", "add", spec),
                    timeoutSeconds = 180,
                    workingDir = snapshot.directory
                )
                check(result.exitCode == 0) {
                    val detail = result.output.trim().lines().lastOrNull { it.isNotBlank() }?.take(160)
                    if (detail.isNullOrBlank()) "安装插件失败（退出码 ${result.exitCode}）。"
                    else "安装插件失败：$detail"
                }
                _nativePluginRevision.value += 1
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }

    /** Messages of a chat that is not open (export / share from the sidebar). */
    suspend fun loadMessages(id: String): List<ChatMessage> {
        val scope = client.mcpLocation(null, id)
        val history = client.readCursorPages("/session/$id/message?limit=200&order=desc", scope, 50)
            .getOrElse { _toasts.tryEmit("无法读取会话历史：${it.message}"); return emptyList() }
        if (!history.complete) {
            _toasts.tryEmit("会话历史尚未完整读取，不能导出不完整记录。")
            return emptyList()
        }
        val t = OpenCodeTranscript(id, application)
        t.loadHistory(history.items, active = false)
        return t.toChatMessages(id)
    }

    // ------------------------------------------------------------------ chat controls

    override fun selectModel(modelId: String) {
        val variant = rememberedVariant(modelId)
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE } ?: return
        if (conv.id !in created) {
            _selectedModelId.value = modelId
            draftVariantChoice.value = preferredVariantChoice(modelId)
            _variant.value = variant
            prefs.setModel(modelId)
            store.currentConversation.value = conv.copy(modelId = modelId)
            return
        }
        updateSessionModel(conv, modelId, variant)
    }

    /** A variant is part of the native session's selected model. */
    fun setVariant(variant: String?) {
        val modelId = _selectedModelId.value
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE } ?: return
        if (conv.id !in created) {
            draftVariantChoice.value = variant ?: "default-model-variant"
            _variant.value = variant
            prefs.setVariant(modelId, variant)
            return
        }
        updateSessionModel(conv, modelId, variant)
    }

    private fun updateSessionModel(conv: Conversation, modelId: String, variant: String?) {
        val ref = modelRefJson(modelId, variant) ?: return
        backendScope.launch(worker) {
            val location = runCatching { client.mcpLocation(null, conv.id) }.getOrElse {
                _toasts.tryEmit("无法连接此会话的 OpenCode 实例：${it.message}")
                return@launch
            }
            val result = client.post("/session/${conv.id}/model", buildJsonObject { put("model", ref) }, location)
            if (result.isFailure) {
                _toasts.tryEmit("无法切换模型或推理档位：${result.exceptionOrNull()?.message}")
                return@launch
            }
            val session = client.get("/session/${conv.id}", location).getOrElse {
                if (isCurrentNativeSession(conv.id)) _toasts.tryEmit("模型设置已提交，当前状态暂未确认：${it.message}")
                return@launch
            }.obj().o("data")
            val actual = session?.o("model")
            val confirmedModel = OpenCodeTranscript.modelRef(actual)
            if (confirmedModel == null) {
                if (isCurrentNativeSession(conv.id)) _toasts.tryEmit("模型设置已提交，CLI 尚未返回实际模型。")
                return@launch
            }
            if (!isCurrentNativeSession(conv.id) || !ownsFocusedSession(location)) return@launch
            val confirmedVariant = actual.str("variant")
            store.currentConversation.value?.takeIf { it.id == conv.id }?.let {
                _selectedModelId.value = confirmedModel
                _variant.value = confirmedVariant
                store.currentConversation.value = it.copy(modelId = confirmedModel)
            }
        }
    }

    private fun preferredVariantChoice(modelId: String): String =
        if (prefs.hasVariantPreference(modelId)) prefs.variantFor(modelId) ?: "default-model-variant"
        else "inherit-model-variant"

    /** Resolve the native configured variant only when the user has not chosen an explicit default or override. */
    private fun rememberedVariant(modelId: String): String? {
        val conversation = store.currentConversation.value
        val focused = if (requiresFocusedCatalog(conversation)) focusedCatalogFor(conversation?.id) else null
        val levels = (if (requiresFocusedCatalog(conversation)) focused?.variants.orEmpty() else _modelVariants.value)[modelId].orEmpty()
        if (prefs.hasVariantPreference(modelId)) return prefs.variantFor(modelId)?.takeIf { it in levels }
        val configured = (if (requiresFocusedCatalog(conversation)) focused?.agents.orEmpty() else _agents.value)
            .firstOrNull { it.id == _agent.value } ?: return null
        val base = currentModelSpeeds()[modelId]?.baseId ?: modelId
        return configured.modelVariant?.takeIf {
            (configured.modelId == modelId || configured.modelId == base) && it in levels
        }
    }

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

    private val _providerSignIns = MutableStateFlow<List<ProviderLogin>>(emptyList())
    val providerSignIns = _providerSignIns.asStateFlow()

    fun providerSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String,
        entries: List<ProviderLogin> = _providerSignIns.value): ProviderLogin? =
        entries.firstOrNull { it.integrationId == integrationId &&
            it.location.directory == location.directory && client.sameServer(it.location, location) }

    private fun putProviderLogin(login: ProviderLogin) {
        val previous = providerSignIn(login.location, login.integrationId)
        _providerSignIns.value = _providerSignIns.value.filterNot { it === previous } + login
    }

    fun startProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String,
        methodId: String, answer: Map<String, JsonElement>) {
        backendScope.launch(worker) {
            if (providerSignIn(location, integrationId)?.active == true) return@launch
            var login = ProviderLogin(location, integrationId, methodId,
                observation = currentCoroutineContext()[Job])
            putProviderLogin(login)
            val started = client.startOAuth(integrationId, methodId, answer, location)
            if (providerSignIn(location, integrationId) !== login) return@launch
            val attempt = started.getOrNull()
            if (attempt == null) {
                putProviderLogin(login.copy(starting = false, observation = null,
                    error = started.exceptionOrNull()?.message ?: "无法发起登录。"))
                return@launch
            }
            login = login.copy(attempt = attempt, starting = false)
            putProviderLogin(login)
            while (providerSignIn(location, integrationId) === login) {
                // New Rust hosts wait for native changes. Older hosts return
                // immediately, so only short observations need a pacing delay.
                val began = System.nanoTime()
                val result = client.oauthStatus(integrationId, attempt.id, location)
                if (providerSignIn(location, integrationId) !== login) return@launch
                when (val status = result.getOrNull()) {
                    OpenCodeAuth.AttemptStatus.Pending -> Unit
                    OpenCodeAuth.AttemptStatus.Complete -> {
                        putProviderLogin(login.copy(completed = true, observation = null))
                        if (location.native && location.runtimeId == ai.antigem.data.local.RuntimeEnvironments.current(application).id ||
                            !location.native && AuthPreferences.isRemoteEndpoint() &&
                            location.base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) refreshModels()
                        return@launch
                    }
                    is OpenCodeAuth.AttemptStatus.Failed -> {
                        putProviderLogin(login.copy(error = status.message, observation = null))
                        return@launch
                    }
                    null -> {
                        // Transport failure is not an authentication failure.
                        // Retry observation without changing the CLI's login state.
                        val failure = result.exceptionOrNull()
                        if (failure is OpenCodeLocationChangedException) {
                            putProviderLogin(login.copy(error = failure.message, observation = null))
                            return@launch
                        }
                    }
                }
                val elapsed = (System.nanoTime() - began) / 1_000_000
                val remaining = 3_000L - elapsed
                if (remaining > 0) delay(remaining)
            }
        }
    }

    fun forgetProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
        backendScope.launch(worker) {
            val previous = providerSignIn(location, integrationId)
            if (previous != null && !previous.active) _providerSignIns.value = _providerSignIns.value.filterNot { it === previous }
        }
    }

    fun cancelProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
        backendScope.launch(worker) {
            val login = providerSignIn(location, integrationId) ?: return@launch
            val attempt = login.attempt ?: return@launch
            val result = client.cancelOAuth(integrationId, attempt.id, location)
            if (providerSignIn(location, integrationId) !== login) return@launch
            if (result.isSuccess) {
                _providerSignIns.value = _providerSignIns.value.filterNot { it === login }
                // Cancel only the HTTP observer after the native attempt was cancelled.
                login.observation?.cancel()
            } else _toasts.tryEmit(result.exceptionOrNull()?.message ?: "无法取消登录。")
        }
    }

    /** Switches the model of any chat (open or not); applies to its next message. */
    suspend fun switchModelOf(sessionId: String, modelId: String): Result<Unit> {
        val variant = prefs.variantFor(modelId)?.takeIf { v -> focusedCatalogFor(sessionId)?.variants?.get(modelId)?.contains(v) == true }
        val ref = modelRefJson(modelId, variant) ?: return Result.failure(IllegalArgumentException("不是 OpenCode 模型 ID：$modelId"))
        return client.post("/session/$sessionId/model", buildJsonObject { put("model", ref) }).map { }
    }

    private suspend fun resolveRustPermissionRules(mode: String, agent: String): Result<JsonArray?> =
        RustPermissionManager.openCodePermissionRules(application, mode, agent).mapCatching { array ->
            array?.let { Json.parseToJsonElement(it.toString()).jsonArray }
        }

    fun selectAgent(agentId: String) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
        if (conv == null || conv.id !in created) {
            _agent.value = agentId
            prefs.setAgent(agentId)
            if (draftVariantChoice.value == "inherit-model-variant") _variant.value = rememberedVariant(_selectedModelId.value)
            return
        }
        backendScope.launch(worker) {
            // This explicit action can change native rules, unlike rendering them.
            // Wait only for the already-running projection before preserving the mode.
            while (true) {
                val pending = effectivePermissionJob ?: break
                pending.join()
                if (effectivePermissionJob === pending) break
            }
            if (!isCurrentNativeSession(conv.id)) return@launch
            val mode = effectivePermissionMode.value
            val location = runCatching { client.mcpLocation(null, conv.id) }.getOrElse {
                _toasts.tryEmit("无法连接此会话的 OpenCode 实例：${it.message}")
                return@launch
            }
            val sessionRules = if (mode in setOf(OpenCodePreferences.MODE_ASK, OpenCodePreferences.MODE_DEFAULT, OpenCodePreferences.MODE_AUTO)) {
                resolveRustPermissionRules(mode, agentId).getOrElse { err ->
                    _toasts.tryEmit("无法解析 OpenCode 权限规则：${err.message}")
                    return@launch
                }
            } else null
            val result = client.post("/session/${conv.id}/agent", buildJsonObject { put("agent", agentId) }, location)
            if (result.isFailure) {
                _toasts.tryEmit("无法切换到 $agentId：${result.exceptionOrNull()?.message}")
                return@launch
            }
            // Existing sessions own their selected agent, not the new-chat default.
            if (mode in setOf(OpenCodePreferences.MODE_ASK, OpenCodePreferences.MODE_DEFAULT, OpenCodePreferences.MODE_AUTO)) {
                client.api("PATCH", "/session/${conv.id}", buildJsonObject {
                    put("permissions", sessionRules ?: JsonArray(emptyList()))
                }, location).onFailure { _toasts.tryEmit("无法同步审批设置：${it.message}") }
            }
            if (!refreshEffectivePermission(conv.id, location) && isCurrentNativeSession(conv.id))
                _toasts.tryEmit("Agent 已切换，实际会话设置暂未确认。")
        }
    }

    private var effectivePermissionJob: Job? = null
    private var permissionReadSequence = 0L

    private suspend fun refreshEffectivePermission(id: String, location: OpenCodeBridgeClient.McpLocation,
        confirmed: JsonObject? = null): Boolean {
        val sequence = ++permissionReadSequence
        val session = confirmed ?: client.get("/session/$id", location).getOrNull().obj().o("data") ?: return false
        val rules = (session["permissions"] as? JsonArray)?.let { org.json.JSONArray(it.toString()) }
        val nativeAgent = session.str("agent").orEmpty()
        val mode = RustPermissionManager.openCodeEffectiveMode(application, rules,
            nativeAgent).getOrNull().orEmpty()
        currentCoroutineContext().ensureActive()
        if (sequence == permissionReadSequence && isCurrentNativeSession(id) && ownsFocusedSession(location)) {
            if (nativeAgent.isNotBlank()) _agent.value = nativeAgent
            effectivePermissionMode.value = mode
        }
        return true
    }

    private fun scheduleEffectivePermission(id: String, scope: OpenCodeBridgeClient.McpLocation,
        confirmed: JsonObject? = null) {
        effectivePermissionJob?.cancel()
        permissionReadSequence++
        effectivePermissionJob = backendScope.launch(worker) {
            if (isCurrentNativeSession(id) && ownsFocusedSession(scope))
                refreshEffectivePermission(id, scope, confirmed)
        }
    }

    fun setPermissionMode(mode: String) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
        val agent = _agent.value
        backendScope.launch(worker) {
            val sessionRules = resolveRustPermissionRules(mode, agent).getOrElse { err ->
                _toasts.tryEmit("无法解析审批规则：${err.message}")
                return@launch
            }
            if (conv == null || conv.id !in created) {
                prefs.setPermissionMode(mode)
                if (store.currentConversation.value?.id == conv?.id) effectivePermissionMode.value = mode
                return@launch
            }
            val location = runCatching { client.mcpLocation(null, conv.id) }.getOrElse {
                _toasts.tryEmit("无法连接此会话的 OpenCode 实例：${it.message}")
                return@launch
            }
            val result = client.api("PATCH", "/session/${conv.id}", buildJsonObject {
                put("permissions", sessionRules ?: JsonArray(emptyList()))
            }, location)
            if (result.isSuccess) {
                val confirmed = result.getOrNull().obj().o("data")?.takeIf {
                    it.str("id") == conv.id && it.str("agent") != null && it["permissions"] is JsonArray
                }
                if (!refreshEffectivePermission(conv.id, location, confirmed) && isCurrentNativeSession(conv.id))
                    _toasts.tryEmit("审批设置已提交，实际权限暂未确认。")
            } else _toasts.tryEmit("无法更改审批设置：${result.exceptionOrNull()?.message}")
        }
    }

    // ------------------------------------------------------------------ approvals & questions

    /** [decision]: "once", "always" or "reject". */
    fun replyPermission(requestId: String, decision: String, message: String? = null) {
        backendScope.launch(worker) {
            val perm = transcript.pendingPermissions[requestId] ?: return@launch
            val sid = perm.sessionId
            val scope = permissionScope
            if (scope == null || !isCurrentNativeSession(sid) || decision !in setOf("once", "always", "reject")) {
                _toasts.tryEmit("审批状态尚未同步，请刷新后再操作。")
                if (isCurrentNativeSession(sid)) reload(sid)
                return@launch
            }
            val key = sid to requestId
            if (!pendingInteractionRequests.add(key)) return@launch
            try {
                val pending = client.get("/session/$sid/permission", scope).getOrThrow().obj().a("data")
                    ?: error("无法确认待审批请求。")
                check(pending.any { it.obj()?.let(::permissionOf) == perm } &&
                    isCurrentNativeSession(sid) && permissionScope == scope &&
                    transcript.pendingPermissions[requestId] == perm) { "审批请求已变化，请重新审阅。" }
                client.post("/session/$sid/permission/$requestId/reply", buildJsonObject {
                    put("decision", decision)
                    if (!message.isNullOrBlank()) put("message", message)
                }, scope).getOrThrow()
                if (isCurrentNativeSession(sid) && permissionScope == scope) {
                    transcript.removePermission(requestId, rejected = decision == "reject")
                    emitNow()
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _toasts.tryEmit("审批结果未确认：${e.message}。请检查状态，不会自动重试。")
            } finally {
                pendingInteractionRequests.remove(key)
                if (isCurrentNativeSession(sid) && permissionScope == scope) reload(sid, scope)
            }
        }
    }

    fun approveTool(toolCall: ToolCall) = permissionForTool(toolCall.id) { replyPermission(it, "once") }
    fun rejectTool(toolCall: ToolCall, reason: String?) = permissionForTool(toolCall.id) { replyPermission(it, "reject", reason) }

    private fun permissionForTool(toolCallId: String, action: (String) -> Unit) {
        backendScope.launch(worker) {
            transcript.pendingPermissions.values
                .firstOrNull { it.toolCallId != null && OpenCodeTranscript.safeId(it.toolCallId) == toolCallId }
                ?.let { action(it.id) }
        }
    }

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) {
        backendScope.launch(worker) {
            val form = transcript.pendingForms.values.firstOrNull { OpenCodeTranscript.formToolId(it.id) == toolCall.id } ?: return@launch
            if (!form.isQuestion) return@launch
            val questions = toolCall.questionnaire?.questions.orEmpty()
            if (questions.map { it.id } != form.questionKeys ||
                questions.size != responses.size ||
                questions.zip(responses).any { (q, r) -> q.prompt != r.question }) {
                _toasts.tryEmit("表单已变化，请重新审阅。")
                return@launch
            }
            val answer = buildJsonObject {
                for ((q, r) in questions.zip(responses)) {
                    if (r.skipped == true) continue
                    val key = q.id
                    val field = form.fields.firstOrNull { it.str("key") == key } ?: return@launch
                    val picked = r.selectedOptionIds.orEmpty()
                    val write = r.writeInResponse?.trim().orEmpty()
                    // OpenCode's native question dock omits unanswered fields and deduplicates custom choices.
                    if (picked.isEmpty() && write.isBlank()) continue
                    when (field.str("type")) {
                        "multiselect" -> put(key, buildJsonArray {
                            (picked + listOfNotNull(write.takeIf { it.isNotBlank() })).distinct()
                                .forEach { add(JsonPrimitive(it)) }
                        })
                        "boolean" -> picked.firstOrNull()?.let { put(key, it == "true") }
                        "integer" -> {
                            val number = write.toLongOrNull()
                            if (number == null) {
                                _toasts.tryEmit("请输入有效的整数：${q.prompt}")
                                return@launch
                            }
                            put(key, number)
                        }
                        "number" -> {
                            val number = write.toDoubleOrNull()?.takeIf { it.isFinite() }
                            if (number == null) {
                                _toasts.tryEmit("请输入有效的数字：${q.prompt}")
                                return@launch
                            }
                            put(key, number)
                        }
                        else -> {
                            val v = write.ifBlank { picked.joinToString(", ") }
                            if (v.isNotBlank()) put(key, v)
                        }
                    }
                }
            }
            settleForm(form, answer)
        }
    }

    fun cancelChoices(toolCall: ToolCall) {
        backendScope.launch(worker) {
            val form = transcript.pendingForms.values.firstOrNull { OpenCodeTranscript.formToolId(it.id) == toolCall.id } ?: return@launch
            settleForm(form, null)
        }
    }

    fun replyNativeForm(form: OpenCodeTranscript.Form, answer: JsonObject?) {
        backendScope.launch(worker) {
            if (form.isQuestion || transcript.pendingForms[form.id] !== form) return@launch
            if (answer != null && ai.antigem.data.agent.acp.AcpElicitationForm.fromOpenCode(form.title, form.fields)?.accepts(answer) != true) {
                _toasts.tryEmit("表单内容无效，请检查原生字段。")
                return@launch
            }
            settleForm(form, answer)
        }
    }

    private suspend fun settleForm(form: OpenCodeTranscript.Form, answer: JsonObject?) {
        val sid = form.sessionId
        val scope = formScope
        if (scope == null || !isCurrentNativeSession(sid)) {
            _toasts.tryEmit("表单状态尚未同步，请等待原生事件重新连接。")
            return
        }
        if (transcript.pendingForms[form.id] !== form) return
        val key = sid to OpenCodeTranscript.formToolId(form.id)
        if (key in _submittingForms.value) return
        _submittingForms.value += key
        try {
            // The native form ID, session and captured generation identify the write.
            // Native reply/cancel validates the pending form; do not reread the whole session.
            val route = "/session/$sid/form/${form.id}"
            if (answer == null) client.api("DELETE", route, location = scope).getOrThrow()
            else client.post("$route/reply", buildJsonObject { put("answer", answer) }, scope).getOrThrow()
            if (isCurrentNativeSession(sid) && formScope == scope && transcript.pendingForms[form.id] === form) {
                transcript.removeForm(form.id)
                emitNow()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (!isCurrentNativeSession(sid) || formScope != scope || transcript.pendingForms[form.id] !== form) return
            // A failed HTTP reply may have been accepted before the connection broke.
            // Recover only the native form state, and never replay a write automatically.
            val pending = client.get("/session/$sid/form", scope).getOrNull().obj().a("data")
            if (!isCurrentNativeSession(sid) || formScope != scope || transcript.pendingForms[form.id] !== form) return
            if (pending != null) {
                val item = pending.mapNotNull { it.obj() }.firstOrNull {
                    it.str("id") == form.id && it.str("sessionID") == sid &&
                        it.o("state").str("status") == "pending"
                }
                if (item == null) {
                    transcript.removeForm(form.id)
                    emitNow()
                    return
                }
                val fields = item.a("fields").orEmpty().mapNotNull { it.obj() }
                if (fields != form.fields) {
                    transcript.addForm(OpenCodeTranscript.Form(form.id, sid, item.str("title").orEmpty(),
                        fields, item.o("metadata") ?: JsonObject(emptyMap())))
                    emitNow()
                }
            }
            _toasts.tryEmit("OpenCode 表单操作未确认：${e.message}。不会自动重试。")
        } finally {
            _submittingForms.value -= key
        }
    }

    // ------------------------------------------------------------------ stuck turns

    /**
     * Watches the open chat's turn while it waits for the model: some providers (e.g. a busy NVIDIA NIM model) never
     * answer promptly. Silence is an observation, not proof of failure. The app
     * reports waiting but only the CLI or an explicit user stop ends execution.
     */
    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = backendScope.launch(worker) {
            var noticeShown = false
            while (isActive && transcript.isTurnActive) {
                delay(5_000)
                if (attachedId == null || !transcript.isTurnActive) break
                val quiet = System.currentTimeMillis() - lastActivityAt
                if (!transcript.isWaitingOnModel) {
                    if (noticeShown) {
                        if (transcript.retries == 0) transcript.setNotice(null)
                        noticeShown = false
                        emitNow()
                    }
                    continue
                }
                if (quiet >= STALL_NOTICE_MS) {
                    // Preserve the CLI's explicit retry/rate-limit notice.
                    if (transcript.retries == 0) {
                        transcript.setNotice("等待模型回答…… ${quiet / 1000} 秒")
                        noticeShown = true
                        emitNow()
                    }
                } else if (noticeShown) {
                    if (transcript.retries == 0) transcript.setNotice(null)
                    noticeShown = false
                    emitNow()
                }
            }
        }
    }

    // ------------------------------------------------------------------ retry & edit (OpenCode's revert)

    /** Asks again: the chat goes back to right before the prompt of reply [assistantMessageId] and sends it again. */
    fun regenerate(assistantMessageId: String) {
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != sid) return@launch
            if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
            val prompt = transcript.promptBefore(assistantMessageId)
            if (prompt == null || prompt.local) { _toasts.tryEmit("此处没有可重试的内容"); return@launch }
            val direct = prompt.images.filterNot { it.reference }
            val ready = withContext(Dispatchers.IO) {
                direct.mapNotNull { ai.antigem.data.files.AttachedFiles.prepareForSend(application, it) }
            }
            // Paths already present in the original prompt stay there. Native inline inputs must be replayable before reverting.
            if (prompt.attachmentNames.isNotEmpty() || ready.size != direct.size ||
                ready.any { it.base64.isNullOrBlank() }) {
                _toasts.tryEmit("原生历史未返回完整可发送的附件，请编辑消息后重新选择附件。")
                return@launch
            }
            // Attachment preparation can suspend; do not revert a changed or newly running session.
            if (attachedId != sid || store.currentConversation.value?.id != sid ||
                transcript.isTurnActive || transcript.promptBefore(assistantMessageId)?.id != prompt.id) {
                _toasts.tryEmit("会话状态已变化，未执行重新生成。")
                return@launch
            }
            if (!revertTo(sid, prompt.id, restoreFiles = false)) return@launch
            reload(sid)
            withContextMain {
                if (store.currentConversation.value?.id == sid && store.currentConversation.value?.agent == AgentKind.OPENCODE)
                    submitMessage(prompt.text, {}, {}, replayAttachments = ready)
            }
        }
    }

    /** Edits a sent prompt: the chat goes back to right before it (optionally restoring the files changed since) and its text returns to the input. */
    fun editMessage(userMessageId: String, restoreFiles: Boolean, onRestored: (String) -> Unit) {
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
        backendScope.launch(worker) {
            if (attachedId != sid) return@launch
            if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
            val prompt = transcript.userMessage(userMessageId)
            if (prompt == null || prompt.local) { _toasts.tryEmit("此消息暂时无法编辑"); return@launch }
            if (!revertTo(sid, prompt.id, restoreFiles)) return@launch
            reload(sid)
            withContextMain {
                if (store.currentConversation.value?.id == sid && store.currentConversation.value?.agent == AgentKind.OPENCODE)
                    onRestored(prompt.text)
            }
        }
    }

    private suspend fun revertTo(sid: String, messageId: String, restoreFiles: Boolean): Boolean = revertLock.withLock {
        val scope = client.mcpLocation(null, sid)
        val current = client.get("/session/$sid", scope).getOrNull().obj().o("data")
        if (current?.str("id") != sid || attachedId != sid) {
            _toasts.tryEmit("无法确认当前会话状态，未执行回退。")
            return@withLock false
        }
        publishNativeRevert(sid, scope, current)
        if (current["revert"] != null && current["revert"] != JsonNull) {
            _toasts.tryEmit("已有待确认回退，请先处理该回退。")
            return@withLock false
        }
        // Stage with files=true actually restores files in current v2. It is
        // not a read-only preview. Only an explicit restoreFiles request may do it.
        val staged = client.post("/session/$sid/revert/stage", buildJsonObject {
            put("messageID", messageId)
            put("files", restoreFiles)
        }, scope)
        if (staged.isFailure) {
            refreshNativeRevert(sid, scope)
            _toasts.tryEmit("回退阶段未确认：${staged.exceptionOrNull()?.message}，请检查原生回退状态。")
            return@withLock false
        }
        val expected = staged.getOrNull().obj().o("data")
        val after = client.get("/session/$sid", scope).getOrNull().obj().o("data")
        publishNativeRevert(sid, scope, after)
        if (expected.str("messageID") != messageId || after?.str("id") != sid ||
            after.o("revert") != expected || attachedId != sid || transcript.isTurnActive) {
            _toasts.tryEmit("回退边界未确认或已变化，请检查待确认回退。")
            return@withLock false
        }
        val committed = client.post("/session/$sid/revert/commit", location = scope)
        if (committed.isFailure) {
            refreshNativeRevert(sid, scope)
            _toasts.tryEmit("提交回退未确认：${committed.exceptionOrNull()?.message}。未自动撤销。")
            return@withLock false
        }
        // A successful HTTP response alone is not proof of settlement.
        val settled = client.get("/session/$sid", scope).getOrNull().obj().o("data")
        publishNativeRevert(sid, scope, settled)
        if (settled?.str("id") != sid || attachedId != sid ||
            (settled["revert"] != null && settled["revert"] != JsonNull)) {
            _toasts.tryEmit("回退提交后的状态尚未确认，未继续发送或编辑消息。")
            return@withLock false
        }
        true
    }

    private suspend fun withContextMain(block: () -> Unit) = kotlinx.coroutines.withContext(Dispatchers.Main) { block() }

    // ------------------------------------------------------------------ events

    private suspend fun handleEvent(e: JsonObject, scope: OpenCodeBridgeClient.McpLocation) {
        val type = e.str("type") ?: return
        val d = e.o("data") ?: JsonObject(emptyMap())
        when (type) {
            "mcp.status.changed", "mcp.tools.changed", "mcp.resources.changed" -> {
                if (ownsSettingsOrFocusedSession(scope)) _mcpRevision.value += 1
                return
            }
            "plugin.updated" -> {
                if (ownsSettingsOrFocusedSession(scope)) _nativePluginRevision.value += 1
                return
            }
            "agent.updated", "model.updated", "provider.updated", "integration.updated" -> {
                // These are location-wide inventory events, not session events.
                val settingsOwner = if (scope.native)
                    scope.runtimeId == ai.antigem.data.local.RuntimeEnvironments.current(application).id
                else AuthPreferences.isRemoteEndpoint() &&
                    scope.base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                if (settingsOwner) refreshModelCatalog(null, nativeUpdate = true)
                val conversation = store.currentConversation.value
                if (requiresFocusedCatalog(conversation) && ownsFocusedSession(scope) &&
                    client.sessionRuntimeId(conversation?.id) == scope.runtimeId) {
                    conversation?.id?.let { refreshModelCatalog(it, nativeUpdate = true) }
                }
                return
            }
        }
        val sid = d.str("sessionID") ?: d.o("form").str("sessionID")
        if (sid != null && scope.native) {
            client.rememberSessionRuntime(sid, scope.runtimeId)
            if (client.sessionRuntimeId(sid) != scope.runtimeId) return
        } else if (!ownsFocusedSession(scope)) return
        when (type) {
            "server.connected" -> return
            "config.updated" -> { refreshConfig(); return }
            "skill.updated", "command.updated" -> refreshSlashCommands()
            "session.created", "session.deleted", "session.forked" -> scheduleHistoryRefresh(scope)
            "session.archived", "session.unarchived" -> {
                if (sid == null || !conversationCatalog.archive(sid, type == "session.archived")) scheduleHistoryRefresh(scope)
            }
            "session.moved" -> {
                scheduleHistoryRefresh(scope)
                if (sid != null && sid == attachedId) backendScope.launch(worker) { if (attachedId == sid) reload(sid) }
            }
            "session.execution.started", "session.retry.scheduled" -> sid?.let {
                if (running.add(it)) conversationCatalog.publish()
            }
            "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted", "session.idle" ->
                sid?.let { if (running.remove(it)) conversationCatalog.publish() }
            "session.status" -> sid?.let {
                when ((d.o("status") ?: d).str("type")) {
                    "busy", "retry" -> if (running.add(it)) conversationCatalog.publish()
                    "idle" -> if (running.remove(it)) conversationCatalog.publish()
                }
            }
            "session.renamed" -> {
                val title = d.str("title")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() }
                if (sid != null && title != null) conversationCatalog.rename(sid, title)
            }
            "session.model.selected" -> if (sid != null) {
                OpenCodeTranscript.modelRef(d.o("model"))?.let { model ->
                    conversationCatalog.update(sid) { it.copy(modelId = model) }
                }
            }
        }
        if (sid == null || sid != attachedId) {
            val root = attachedId
            if (sid != null && root != null && ownsFocusedSession(scope) &&
                type in setOf("permission.asked", "permission.replied", "form.created", "form.replied", "form.cancelled",
                    "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted", "session.idle")) {
                childInteractionRefresh.schedule(Triple(root, sid, scope))
            }
            return
        }
        if (type.startsWith("session.revert.")) {
            revertRefreshJob?.cancel()
            revertRefreshJob = backendScope.launch(worker) {
                delay(180)
                revertLock.withLock {
                    if (attachedId == sid) reload(sid)
                }
            }
        }
        if (type.startsWith("session.inbox.") || type == "session.execution.started" ||
            type.startsWith("session.execution.") || type == "session.idle") scheduleInboxRefresh(sid, scope)
        lastActivityAt = System.currentTimeMillis()
        if (type == "session.execution.started") {
            turnStartedAt = System.nanoTime()
            startWatchdog()
        }
        val changed = transcript.apply(type, d)
        // First-turn interactions may arrive before any history reload.
        // The event stream's actual binding, not the currently selected server, owns them.
        if (changed && type == "permission.asked") permissionScope = scope
        if (changed && type == "form.created") formScope = scope
        when (type) {
            "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" -> {
                emitNow()
                if (type == "session.execution.succeeded") titleIfMissing(sid)
                onTurnFinished()
                // Only the newest stored page is needed for normal completion.
                val id = sid
                val started = turnStartedAt
                backendScope.launch(worker) {
                    delay(400) // Let native storage settle; the live result is already visible.
                    if (attachedId != id || transcript.isTurnActive || turnStartedAt != started || !reload(id, scope, recentOnly = true))
                        scheduleHistoryRefresh(scope)
                }
                return
            }
            "session.model.selected" -> OpenCodeTranscript.modelRef(d.o("model"))?.let {
                _selectedModelId.value = it
                _variant.value = d.o("model").str("variant")
            }
            "session.agent.selected" -> d.str("agent")?.let {
                _agent.value = it
                scheduleEffectivePermission(sid, scope)
            }
            "session.permissions" -> {
                val rules = d["permissions"] as? JsonArray
                if (rules != null) scheduleEffectivePermission(sid, scope, buildJsonObject {
                    put("agent", _agent.value)
                    put("permissions", rules)
                })
            }
        }
        if (changed) messagePublisher.schedule()
    }

    private val historyRefreshQueue = ai.antigem.data.agent.HistoryRefreshQueue<OpenCodeBridgeClient.McpLocation>(
        backendScope, worker, ::historyKey, { refreshSessions(it) }
    )

    private fun scheduleHistoryRefresh(scope: OpenCodeBridgeClient.McpLocation) {
        if (loopJob?.isActive == true) historyRefreshQueue.schedule(scope)
    }

    private fun scheduleRefresh() = historyPublisher.schedule()

    // streaming deltas arrive many times a second: the UI is updated at most every 80 ms
    private fun emitNow() {
        val id = attachedId ?: return
        _messages.value = transcript.toChatMessages(id)
        _pendingForms.value = transcript.pendingForms.values.filterNot { it.isQuestion }
        _pendingPermissions.value = transcript.pendingPermissions.values.toList()
        _isStreaming.value = transcript.isTurnActive
        _notice.value = when {
            transcript.compacting -> "正在压缩对话…"
            else -> transcript.retryNotice
        }
        _runState.value = transcript.buildRunSnapshot(id)
        if (transcript.isEmpty) {
            _contextState.value = ai.antigem.domain.model.ContextWindowState.EMPTY
            _sessionUsage.value = ai.antigem.domain.model.SessionUsageSummary.EMPTY
        } else {
            val limits = if (requiresFocusedCatalog(store.currentConversation.value)) focusedCatalogFor(id)?.limits?.get(_selectedModelId.value)
                else modelLimits[_selectedModelId.value]
            val maxCtx = limits?.effectiveContextTokens
            val threshold = OpenCodeTranscript.computeAutoCompactionThreshold(limits, compactionConfig)
            _contextState.value = transcript.buildContextWindowState(
                maxContextTokens = maxCtx,
                autoCompactionThresholdTokens = threshold
            )
            _sessionUsage.value = transcript.buildSessionUsageSummary(id)
        }
    }

    // ------------------------------------------------------------------ helpers


    private fun workspacePath(conv: Conversation): String? {
        val path = (conv.workingDirectory?.takeIf { it.isNotBlank() } ?: conv.workspaceUri.removePrefix("file://")).takeIf { it.startsWith("/") }
            ?: return null
        val environments = ai.antigem.data.local.RuntimeEnvironments
        val runtimeId = client.sessionRuntimeId(conv.id)
        if (runtimeId == null) return environments.projectPathForCurrent(application, path)
        val runtime = checkNotNull(environments.byId(application, runtimeId)) { "OpenCode 会话所属的运行环境不可用。" }
        return environments.projectPathForRuntime(application, runtime, path)
    }

    /** OpenCode's model reference: {id, providerID, variant}; no variant = the model's default thinking. */
    private fun modelRefJson(modelId: String, variant: String? = null): JsonObject? {
        val provider = modelId.substringBefore('/', "")
        val model = modelId.substringAfter('/', "")
        if (provider.isBlank() || model.isBlank()) return null
        return buildJsonObject {
            put("id", model)
            put("providerID", provider)
            if (!variant.isNullOrBlank()) put("variant", variant)
        }
    }

    companion object {
        private const val TAG = "OpenCodeBackend"
        /** Silence while waiting for the model before the notice shows, and before the turn is stopped. */
        private const val STALL_NOTICE_MS = 20_000L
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
