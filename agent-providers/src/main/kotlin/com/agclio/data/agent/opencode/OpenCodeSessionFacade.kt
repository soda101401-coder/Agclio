package com.agclio.data.agent.opencode

import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.AgentCliJobObserver
import com.agclio.data.agent.AgentMessageActionsBackend
import com.agclio.data.agent.MessageEditOutcome
import com.agclio.data.agent.activeWorkspaceUri
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentControlScope
import com.agclio.data.remote.SlashCommandItem
import com.agclio.data.remote.dto.AskQuestionResponseItemDto
import com.agclio.data.local.RustOpenCodeRuntime
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.ApprovalItem
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.saveScopedProviderDefault
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.QueuedMessage
import com.agclio.domain.model.ToolCall
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin UI/settings facade replacing deleted legacy `OpenCodeChatBackend`.
 * Session lifecycle and streaming are owned by Rust `session-runtime-v2` via [rustBackend];
 * provider/MCP/PTY management stays wired to [client] and [v2Services].
 */
class OpenCodeSessionFacade(
    internal val application: Application,
    internal val scope: CoroutineScope,
    val prefs: OpenCodePreferences,
    val rustBackend: RustAgentChatBackend,
    private val v2Services: AgclioV2ServicesClient = AgclioV2ServicesClient.forSharedBridge(),
    val client: OpenCodeBridgeClient = OpenCodeBridgeClient(context = application),
) : AgentChatOptionsBackend, AgentMessageActionsBackend {

    companion object {
        @Volatile
        var activeInstance: OpenCodeSessionFacade? = null
            private set

        fun newId(prefix: String, descending: Boolean): String = OpenCodeIds.newId(prefix, descending)
    }

    init {
        activeInstance = this
    }

    data class NativeContextEntry(val type: String, val preview: String)
    class NativeContextSnapshot internal constructor(
        val sessionId: String,
        val count: Int,
        val entries: List<NativeContextEntry>,
        val canCompact: Boolean,
        internal val location: OpenCodeBridgeClient.McpLocation,
    )

    data class NativeRevertFile(
        val path: String,
        val additions: Long?,
        val deletions: Long?,
        val patch: String,
    )

    data class NativeRevertState(
        val sessionId: String,
        val messageId: String,
        val files: List<NativeRevertFile>,
        val reviewId: String,
        val unavailable: Boolean = false,
        val busy: Boolean = false,
    )

    class NativeImportReview internal constructor(
        val id: String,
        val title: String,
        val messageCount: Int,
        val parentId: String?,
        val directory: String,
        val carriesPermissions: Boolean,
        internal val info: JsonObject,
        internal val messages: JsonArray,
        internal val location: OpenCodeBridgeClient.McpLocation,
    ) {
        internal val submitted = AtomicBoolean(false)
    }

    class NativeMoveReview internal constructor(
        val id: String,
        val title: String,
        val source: String,
        val destination: String,
        internal val location: OpenCodeBridgeClient.McpLocation,
        internal val bridgeScope: String,
    ) {
        internal val submitted = AtomicBoolean(false)
    }

    class NativePluginInventory internal constructor(
        val directory: String,
        val entries: List<OpenCodeBridgeClient.NativePlugin>,
        val canCheck: Boolean,
        val canUpdate: Boolean,
        internal val location: OpenCodeBridgeClient.McpLocation,
    )

    data class ChildInteraction(
        val parentId: String,
        val sessionId: String,
        val title: String,
        val needsApproval: Boolean,
        val needsInput: Boolean,
    )

    data class ProviderLogin(
        val location: OpenCodeBridgeClient.McpLocation,
        val integrationId: String,
        val methodId: String,
        val attempt: OpenCodeAuth.Attempt? = null,
        val starting: Boolean = true,
        val completed: Boolean = false,
        val error: String? = null,
    ) {
        val active: Boolean get() = error == null && !completed && (starting || attempt != null)
    }

    val conversations: StateFlow<List<Conversation>> = rustBackend.conversations
    val currentConversation: StateFlow<Conversation?> = rustBackend.currentConversation
    val isStreaming: StateFlow<Boolean> = rustBackend.isStreaming
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = rustBackend.isStreaming
    private val settingsCatalog = MutableStateFlow(OpenCodeCatalog())
    private var settingsCatalogLocation: OpenCodeBridgeClient.McpLocation? = null
    private var settingsCatalogScope: String? = null
    private val chatCatalog = MutableStateFlow(OpenCodeCatalog())
    val allModels: StateFlow<List<AiModel>> = settingsCatalog.map { it.models }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val availableModels: StateFlow<List<AiModel>> = combine(allModels, prefs.hiddenModels, prefs.hiddenProviders) { models, hidden, providers ->
        models.filterNot { it.id in hidden || providerOf(it.id) in providers }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val chatAvailableModels: StateFlow<List<AiModel>> = combine(chatCatalog, prefs.hiddenModels, prefs.hiddenProviders) { catalog, hidden, providers ->
        catalog.models.filterNot { it.id in hidden || providerOf(it.id) in providers }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val selectedModelId: StateFlow<String> = rustBackend.selectedModelId

    val hiddenModels: StateFlow<Set<String>> = prefs.hiddenModels
    val hiddenProviders: StateFlow<Set<String>> = prefs.hiddenProviders

    // Existing native status reads retain one confirmed projection per exact owner.
    // No extra polls, launches, or probes are introduced for historical chats.
    internal val _statusReceipts = MutableStateFlow<Map<OpenCodeStatusOwner, OpenCodeStatusReceipt>>(emptyMap())
    val statusReceipts = _statusReceipts.asStateFlow()
    internal val pendingStatusOwner = MutableStateFlow<OpenCodeStatusOwner?>(null)
    private val selectedStatusOwner = observeOpenCodeStatusOwner().stateIn(scope, SharingStarted.Eagerly, statusOwner())
    private val selectedStatus = combine(selectedStatusOwner, statusReceipts) { owner, receipts ->
        scopedOpenCodeStatus(receipts, owner)
    }.stateIn(scope, SharingStarted.Eagerly, null)
    val state: StateFlow<OpenCodeState> = combine(selectedStatusOwner, selectedStatus, pendingStatusOwner) { owner, receipt, pending ->
        receipt?.takeIf { it.owner == owner }?.state ?: if (owner != null && owner == pending) OpenCodeState.CHECKING else OpenCodeState.OFFLINE
    }.stateIn(scope, SharingStarted.Eagerly, OpenCodeState.OFFLINE)
    val status: StateFlow<OpenCodeStatus?> = combine(selectedStatusOwner, selectedStatus) { owner, receipt ->
        receipt?.takeIf { it.owner == owner }?.status
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun statusOwner(runtimeId: String? = null): OpenCodeStatusOwner? = captureOpenCodeStatusOwner(runtimeId)

    private val _connectedProviders = MutableStateFlow<List<String>>(emptyList())
    val connectedProviders: StateFlow<List<String>> = _connectedProviders.asStateFlow()

    private val _providerSignIns = MutableStateFlow<List<ProviderLogin>>(emptyList())
    val providerSignIns: StateFlow<List<ProviderLogin>> = _providerSignIns.asStateFlow()

    private data class PendingCards(
        val permissions: List<Pair<ApprovalItem, OpenCodeTranscript.Permission>> = emptyList(),
        val forms: List<Pair<ApprovalItem, OpenCodeTranscript.Form>> = emptyList(),
    )

    private val _submittingForms = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val submittingForms: StateFlow<Set<Pair<String, String>>> = _submittingForms.asStateFlow()

    private val openCodeSessionId = currentConversation.map { conversation ->
        conversation?.takeIf { it.agent == com.agclio.domain.model.AgentKind.OPENCODE }?.id
    }.distinctUntilChanged()

    private val pendingCards = combine(openCodeSessionId, rustBackend.pendingApprovals) { sessionId, items ->
        if (sessionId == null) PendingCards()
        else PendingCards(
            items.mapNotNull { approval -> approval.openCodePermission(sessionId)?.let { approval to it } },
            items.mapNotNull { approval -> approval.openCodeForm(sessionId)?.let { approval to it } },
        )
    }.stateIn(scope, SharingStarted.Eagerly, PendingCards())
    val pendingPermissions = pendingCards.map { state -> state.permissions.map { it.second } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val pendingForms = pendingCards.map { state -> state.forms.map { it.second } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            pendingCards.collect { current ->
                val live = current.forms.mapTo(HashSet()) { (_, form) ->
                    form.sessionId to OpenCodeTranscript.formToolId(form.id)
                }
                _submittingForms.value = _submittingForms.value.intersect(live)
            }
        }
    }

    val childInteractions: StateFlow<List<ChildInteraction>> = conversations
        .map { it.openCodeChildInteractions() }
        .distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, emptyList())

    val queuedMessages = rustBackend.queuedMessages

    val isLoadingConversation: StateFlow<Boolean> = rustBackend.isLoadingConversation

    private val _chatModelsError = MutableStateFlow<String?>(null)
    val chatModelsError: StateFlow<String?> = _chatModelsError.asStateFlow()

    private val _chatIsRefreshingModels = MutableStateFlow(false)
    val chatIsRefreshingModels: StateFlow<Boolean> = _chatIsRefreshingModels.asStateFlow()

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    internal val _nativeRevert = MutableStateFlow<NativeRevertState?>(null)
    val nativeRevert: StateFlow<NativeRevertState?> = _nativeRevert.asStateFlow()

    internal val _nativeCompactionRequest = MutableStateFlow<String?>(null)
    val nativeCompactionRequest: StateFlow<String?> = _nativeCompactionRequest.asStateFlow()

    internal val _nativePluginChanges = MutableSharedFlow<NativePluginInventory>(extraBufferCapacity=1)
    val nativePluginChanges: SharedFlow<NativePluginInventory> = _nativePluginChanges.asSharedFlow()

    private val _cliJob = MutableStateFlow<OpenCodeCliJob?>(null)
    val cliJob: StateFlow<OpenCodeCliJob?> = _cliJob.asStateFlow()

    internal val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()


    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        combine(rustBackend.configOptions, chatCatalog) { native, catalog ->
            val observed = (native.ifEmpty { catalog.native?.configOptions.orEmpty() }).associateBy { it.id }
            val variants = catalog.variants[modelId].orEmpty()
            fun selected(id: String) = (observed[id]?.value as? JsonPrimitive)?.contentOrNull
            buildList {
                if (catalog.agents.isNotEmpty()) add(AgentControl("mode", "模式",
                    selected("agent"), catalog.agents, category = "mode"))
                openCodeChatVariantControl(variants, selected("variant"))?.let(::add)
                add(AgentControl("permission", "权限", selected("permission"),
                    permissionChoices(), category = "permission"))
            }
        }.distinctUntilChanged()

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val current = focusedOpenCode()
        if (current?.id != conversationId || (current == null && conversationId != null)) return
        val id = when (optionId) {
            "mode" -> "agent"
            "permission" -> "permission"
            "reasoning" -> "variant"
            else -> return
        }
        if (current == null) {
            selectDefaultChatOption(optionId, choiceId)
            return
        }
        if (rustBackend.isDraft(current.id)) {
            val owner = rustBackend.draftControlOwner(current.id) ?: return
            val catalog = chatCatalog.value.native ?: return
            val option = rustBackend.draftCatalogOptions(owner, catalog, modelId).firstOrNull { it.id == id } ?: return
            rustBackend.stageDraftControl(owner, option,
                if (choiceId == "default-model-variant") "default" else choiceId, modelId)
            return
        }
        val wire = when (optionId) {
            "mode" -> if (chatCatalog.value.agents.any { it.id == choiceId }) "agent" else return
            "permission" -> if (permissionChoices().any { it.id == choiceId }) "permissionMode" else return
            "reasoning" -> if (modelId == selectedModelId.value &&
                (choiceId == "default-model-variant" || choiceId in chatCatalog.value.variants[modelId].orEmpty())) "variant" else return
            else -> return
        }
        rustBackend.updateConfig(buildJsonObject {
            put(wire, if (choiceId == "default-model-variant") JsonNull else JsonPrimitive(choiceId))
        })
    }

    private fun permissionChoices() = listOf(
        AgentControlChoice(OpenCodePreferences.MODE_DEFAULT, "跟随 OpenCode 规则"),
        AgentControlChoice(OpenCodePreferences.MODE_ASK, "先询问"),
        AgentControlChoice(OpenCodePreferences.MODE_AUTO, "自动允许"),
    )

    fun observeDefaultChatOptions(): Flow<List<AgentControl>> =
        settingsCatalog.map { catalog ->
            val options = catalog.native?.configOptions.orEmpty().associateBy { it.id }
            fun selected(id: String) = (options[id]?.value as? JsonPrimitive)?.contentOrNull
            buildList {
                if (catalog.agents.isNotEmpty()) add(AgentControl("mode", "默认模式", selected("agent"),
                    catalog.agents, category = "mode", scope = AgentControlScope.GLOBAL))
                if (options.containsKey("permission")) add(AgentControl("permission", "默认审批", selected("permission"),
                    permissionChoices(), category = "permission", scope = AgentControlScope.GLOBAL))
            }
        }.distinctUntilChanged()

    fun selectDefaultChatOption(optionId: String, choiceId: String) {
        val catalog = settingsCatalog.value
        val location = settingsCatalogLocation ?: return
        val owner = settingsCatalogScope ?: return
        val id = when (optionId) {
            "mode" -> if (catalog.agents.any { it.id == choiceId }) "agent" else return
            "permission" -> if (permissionChoices().any { it.id == choiceId }) "permission" else return
            else -> return
        }
        if (catalog.native?.configOptions?.none { it.id == id } != false) return
        fun current() = settingsCatalog.value === catalog && settingsCatalogScope == owner &&
            settingsCatalogLocation === location && RustPublicServices.sharedBridgeScope() == owner
        scope.launch {
            try {
                client.verifyLocation(location)
                check(current()) { "OpenCode 设置所属环境已变化，请刷新。" }
                rustBackend.saveScopedProviderDefault(location.runtimeId, id, JsonPrimitive(choiceId),
                    mayDispatch = ::current).getOrThrow()
                if (current()) refreshModels()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (current()) _toasts.tryEmit(failure.message ?: "OpenCode 默认设置保存未确认。")
            }
        }
    }
    fun observeSpeedBaseIds(): Flow<Map<String, String>> = chatCatalog.map { it.speedBases }

    private var revertReadJob: kotlinx.coroutines.Job? = null

    fun start() {
        if (revertReadJob?.isActive != true) revertReadJob = scope.launch {
            launch { observeNativeInventoryChanges("openCodeCatalogChange").collect { change -> refreshCatalog(chat=true,nativeChange=change) } }
            launch { observeNativeInventoryChanges("openCodeSlashChange").collect { refreshSlashCommands(it) } }
            openCodeSessionId.collectLatest { id ->
                if (id == null || rustBackend.isDraft(id)) {
                    _nativeRevert.value = null
                    return@collectLatest
                }
                try {
                    refreshNativeRevert(id, locationForNativeSession(id))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (isCurrentNativeSession(id)) _nativeRevert.value = null
                }
            }
        }
        scope.launch { refreshStatus() }
    }
    fun stop() {
        revertReadJob?.cancel()
        revertReadJob = null
    }
    fun onAppForegrounded() = rustBackend.onAppForegrounded()
    fun retryConnections() = rustBackend.retryConnections()
    fun onDefaultRuntimeChanged() { scope.launch { refreshStatus() } }

    fun selectModel(modelId: String) = rustBackend.selectModel(modelId)

    fun providerOf(modelId: String): String = modelId.substringBefore('/')
    fun nativeRuntimeId(sessionId: String): String? = rustBackend.sessionRuntimeId(sessionId)

    suspend fun prepareNativeSessionHeaders(conversationId: String?, ownerRuntimeId: String?, start: Boolean): Map<String, String> {
        if (!client.usesRustRuntime()) return emptyMap()
        val knownOwner = ownerRuntimeId ?: conversationId?.let(rustBackend::sessionRuntimeId)
        check(ownerRuntimeId==null || conversationId==null || rustBackend.sessionRuntimeId(conversationId)?.let{it==ownerRuntimeId}!=false) { "OpenCode 会话所属运行环境已切换。" }
        check(conversationId == null || knownOwner != null) { "OpenCode 会话所属运行环境未确认，请先刷新会话列表。" }
        val runtimeId = knownOwner ?: RuntimeEnvironments.current(application).id
        val connection = if (start) RustOpenCodeRuntime.bindForRuntime(application, runtimeId)
            else RustOpenCodeRuntime.activeConnection(application, runtimeId) ?: error("OpenCode 未运行。")
        check(client.usesRustRuntime() && connection.runtimeId == runtimeId &&
            (knownOwner != null || RuntimeEnvironments.current(application).id == runtimeId)) { "OpenCode 运行环境已切换。" }
        return mapOf("x-agclio-opencode-generation" to connection.generation, AgclioSessionClient.INSTANCE_ID_HEADER to runtimeId)
    }
    private fun focusedOpenCode(): Conversation? = currentConversation.value?.takeIf {
        it.agent == com.agclio.domain.model.AgentKind.OPENCODE && it.acpProvider == null
    }

    suspend fun refreshStatus(showProgress: Boolean = false) = refreshScopedOpenCodeStatus(showProgress)

    fun restartServer(onDone: (String?) -> Unit = {}) {
        scope.launch {
            val owner = statusOwner()
            if (scopedOpenCodeStatus(_statusReceipts.value, owner) == null) pendingStatusOwner.value = owner
            try {
                val failure = client.restart().exceptionOrNull()
                if (failure is CancellationException) throw failure
                refreshStatus()
                onDone(failure?.message)
            } finally { pendingStatusOwner.compareAndSet(owner, null) }
        }
    }

    private suspend fun catalogLocation(conversation: Conversation?, start: Boolean): OpenCodeBridgeClient.McpLocation {
        val dir = conversation?.workingDirectory?.takeIf { it.startsWith("/") }
            ?: conversation?.workspaceUri?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        if (!client.usesRustRuntime()) return client.mcpLocation(dir)
        val realId = conversation?.id?.takeUnless(rustBackend::isDraft)
        val owner = realId?.let(::nativeRuntimeId)
        val headers = prepareNativeSessionHeaders(realId, owner, start = start)
        val runtimeId = checkNotNull(headers[AgclioSessionClient.INSTANCE_ID_HEADER])
        val binding = checkNotNull(RustOpenCodeRuntime.activeConnection(application, runtimeId))
        check(binding.generation == headers["x-agclio-opencode-generation"]) { "OpenCode 运行环境已切换。" }
        return OpenCodeBridgeClient.McpLocation(dir, binding.host.baseUrl, true, runtimeId, binding)
    }

    internal suspend fun locationForNativeSession(id: String): OpenCodeBridgeClient.McpLocation {
        if (client.usesRustRuntime()) {
            val runtimeId = nativeRuntimeId(id) ?: error("OpenCode 会话所属运行环境尚未确认，请刷新会话列表。")
            val binding = RustOpenCodeRuntime.activeConnection(application, runtimeId)
                ?: error("OpenCode 原生会话服务未运行。")
            return OpenCodeBridgeClient.McpLocation(null, binding.host.baseUrl, true, runtimeId, binding)
        }
        return client.mcpLocation(null, id)
    }

    private var settingsCatalogAttempt: Any? = null
    private var chatCatalogAttempt: Any? = null
    private var slashAttempt: Any? = null

    fun refreshModels() = refreshCatalog(chat = false)
    fun refreshChatModels() = refreshCatalog(chat = true)

    fun refreshSettingsFromNativeChange(change:OpenCodeInventoryChange) = refreshCatalog(chat=false,nativeChange=change)

    private fun refreshCatalog(chat: Boolean, nativeChange:OpenCodeInventoryChange?=null) {
        val request = Any()
        val conversation = if (chat) focusedOpenCode() else null
        if (chat) chatCatalogAttempt = request else settingsCatalogAttempt = request
        fun current() = if (chat) chatCatalogAttempt === request &&
            focusedOpenCode()?.let { it.id to it.workspaceUri } == conversation?.let { it.id to it.workspaceUri }
        else settingsCatalogAttempt === request
        scope.launch {
            if (chat && nativeChange==null) {
                _chatIsRefreshingModels.value = true
                _chatModelsError.value = null
            }
            try {
                // The draft catalog is already persisted by Rust under its exact owner.
                // Do not require an active OpenCode process to read it or drop its draft ID.
                val draftOwner = if (chat && nativeChange == null) conversation?.id?.let(rustBackend::draftControlOwner) else null
                if (draftOwner != null) {
                    val reply = rustBackend.readProviderControls(draftOwner.conversationId, draftOwner.runtimeId,
                        cwd = draftOwner.cwd, allowWake = false).getOrThrow()
                    check(reply.source in setOf("native", "atRestCached")) {
                        reply.catalogError ?: "OpenCode 模型目录尚未确认。"
                    }
                    val catalog = readOpenCodeCatalog(reply.catalog)
                    if (!current() || rustBackend.draftControlOwner(draftOwner.conversationId) != draftOwner) return@launch
                    chatCatalog.value = catalog
                    _connectedProviders.value = catalog.connected
                    if (catalog.models.isEmpty()) _chatModelsError.value = "OpenCode 未返回可用模型。"
                    return@launch
                }
                val location = catalogLocation(conversation, start = !chat && nativeChange==null)
                if (nativeChange!=null && !nativeChange.matches(location)) return@launch
                val ownerScope = RustPublicServices.sharedBridgeScope()
                val realId=conversation?.id?.takeUnless(rustBackend::isDraft)
                val proof=location.connection?.let { connection -> mapOf("x-agclio-opencode-generation" to connection.generation) }.orEmpty()
                val reply=rustBackend.readProviderControls(if (chat) conversation?.id else realId,location.runtimeId,proof,cwd=location.directory,
                    allowWake=nativeChange==null,refresh=nativeChange!=null).getOrThrow()
                val catalogError = reply.catalogError
                if (!catalogError.isNullOrBlank() && reply.catalog.configOptions.isEmpty() && reply.catalog.nativeExt == null) error(catalogError)
                val catalog=readOpenCodeCatalog(reply.catalog)
                client.verifyLocation(location)
                if (!current() || ownerScope != RustPublicServices.sharedBridgeScope()) return@launch
                if (chat) chatCatalog.value = catalog else {
                    settingsCatalogLocation = location
                    settingsCatalogScope = ownerScope
                    settingsCatalog.value = catalog
                }
                _connectedProviders.value = catalog.connected
                if (chat && catalog.models.isEmpty()) _chatModelsError.value = "OpenCode 未返回可用模型。"
                // Settings is a separate provider scope; reading it must never select a chat model.
                if (chat && selectedModelId.value.isBlank()) {
                    val selected = (reply.catalog.configOptions.firstOrNull { it.id == "model" }?.value as? JsonPrimitive)?.contentOrNull
                    val suggested = selected?.takeIf { id -> catalog.models.any { it.id == id } }
                        ?: catalog.models.firstOrNull { it.isDefault }?.id
                    if (suggested != null) rustBackend.selectModel(suggested)
                }
                if(nativeChange==null) rustBackend.refreshSessions()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (current() && chat) _chatModelsError.value = failure.message
            } finally {
                if (chat && current()) _chatIsRefreshingModels.value = false
            }
        }
    }

    fun refreshSlashCommands(nativeChange:OpenCodeInventoryChange?=null) {
        val request = Any()
        slashAttempt = request
        val conversation = focusedOpenCode()
        if (nativeChange==null) _slashCommands.value = emptyList()
        scope.launch {
            try {
                val location = catalogLocation(conversation, start = false)
                if (nativeChange!=null && !nativeChange.matches(location)) return@launch
                val commands = readNativeDirectory(location, "command_list", "/command").getOrThrow()
                val skills = readRegisteredSkills(location).getOrNull()
                client.verifyLocation(location)
                val now = focusedOpenCode()
                if (slashAttempt === request && now?.id == conversation?.id && now?.workspaceUri == conversation?.workspaceUri) {
                    val native = readNativeOpenCodeCommands(commands, skills)
                    val compact = conversation?.takeUnless { rustBackend.isDraft(it.id) }?.let {
                        SlashCommandItem("compact", "/compact", "原生上下文压缩", type = "command")
                    }
                    _slashCommands.value = (listOfNotNull(compact) + native).distinctBy(SlashCommandItem::command)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
            }
        }
    }

    /** Read the native directory through Rust without waking a stopped CLI.
     * Only old external peers lacking the native-action capability use their
     * original read-only native transport. */
    suspend fun readRegisteredSkills(location: OpenCodeBridgeClient.McpLocation): Result<JsonElement> =
        readNativeDirectory(location, "skill_list", "/skill")

    private val cliObserver by lazy {
        AgentCliJobObserver(scope, "OpenCode", _cliJob, client::startCliJob, client::cliJob,
            waitThroughMissing = false, notify = { _toasts.tryEmit(it) },
            onFinished = { refreshStatus() })
    }
    fun startCliJob(action: String) = cliObserver.start(action)
    fun refreshCliJob() = cliObserver.refresh()

    fun setModelEnabled(modelId: String, enabled: Boolean) {
        val next = prefs.hiddenModels.value.toMutableSet()
        if (enabled) next.remove(modelId) else next.add(modelId)
        prefs.setHiddenModels(next)
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        val next = prefs.hiddenProviders.value.toMutableSet()
        if (enabled) next.remove(providerId) else next.add(providerId)
        prefs.setHiddenProviders(next)
    }

    fun setProviderModelsEnabled(providerId: String, enabled: Boolean) {
        val ids = allModels.value.filter { providerOf(it.id) == providerId }.map { it.id }
        val next = prefs.hiddenModels.value.toMutableSet()
        if (enabled) next.removeAll(ids.toSet()) else next.addAll(ids)
        prefs.setHiddenModels(next)
    }

    fun providerSignIn(
        location: OpenCodeBridgeClient.McpLocation,
        integrationId: String,
        entries: List<ProviderLogin> = _providerSignIns.value,
    ): ProviderLogin? = entries.firstOrNull { it.location == location && it.integrationId == integrationId }

    fun startProviderSignIn(
        location: OpenCodeBridgeClient.McpLocation,
        integrationId: String,
        methodId: String,
        answer: Map<String, JsonElement>,
    ) {
        if (providerSignIn(location, integrationId)?.active == true) return
        fun replace(previous: ProviderLogin?, next: ProviderLogin) {
            _providerSignIns.value = _providerSignIns.value.filterNot { it === previous } + next
        }
        val previous = providerSignIn(location, integrationId)
        val starting = ProviderLogin(location, integrationId, methodId)
        replace(previous, starting)
        scope.launch {
            val opened = client.startOAuth(integrationId, methodId, answer, location)
            if (providerSignIn(location, integrationId) !== starting) return@launch
            val failure = opened.exceptionOrNull()
            if (failure is CancellationException) throw failure
            val attempt = opened.getOrNull()
            if (attempt == null) {
                replace(starting, starting.copy(starting = false, error = failure?.message ?: "OpenCode 未开始登录。"))
                return@launch
            }
            val pending = starting.copy(attempt = attempt, starting = false)
            replace(starting, pending)
            val deadlineMs = attempt.expiresAt?.takeIf { it > System.currentTimeMillis() }
                ?: (System.currentTimeMillis() + 15 * 60_000L)
            var consecutiveFailures = 0
            while (providerSignIn(location, integrationId) === pending) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    replace(pending, pending.copy(error = "登录已超时，请重试。"))
                    return@launch
                }
                val observed = client.oauthStatus(integrationId, attempt.id, location)
                if (providerSignIn(location, integrationId) !== pending) return@launch
                val error = observed.exceptionOrNull()
                if (error is CancellationException) throw error
                when (val actual = observed.getOrNull()) {
                    OpenCodeAuth.AttemptStatus.Complete -> {
                        replace(pending, pending.copy(completed = true))
                        refreshModels()
                        return@launch
                    }
                    is OpenCodeAuth.AttemptStatus.Failed -> {
                        replace(pending, pending.copy(error = actual.message))
                        return@launch
                    }
                    OpenCodeAuth.AttemptStatus.Pending -> {
                        consecutiveFailures = 0
                    }
                    null -> {
                        consecutiveFailures++
                        if (error is OpenCodeLocationChangedException || consecutiveFailures >= 5) {
                            replace(pending, pending.copy(error = error?.message ?: "无法查询登录状态，请重试。"))
                            return@launch
                        }
                    }
                }
                delay(1_500)
            }
        }
    }

    fun forgetProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
        val entry = providerSignIn(location, integrationId)?.takeUnless { it.active } ?: return
        _providerSignIns.value = _providerSignIns.value.filterNot { it === entry }
    }

    fun cancelProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
        val entry = providerSignIn(location, integrationId) ?: return
        _providerSignIns.value = _providerSignIns.value.filterNot { it === entry }
        val attempt = entry.attempt ?: return
        scope.launch {
            client.cancelOAuth(integrationId, attempt.id, location).onFailure { error ->
                if (error is CancellationException) throw error
                _toasts.tryEmit(error.message ?: "无法通知服务端取消登录。")
            }
        }
    }

    internal val revertLock = Mutex()
    @Volatile internal var revertScope: OpenCodeBridgeClient.McpLocation? = null
    @Volatile internal var revertRecord: JsonObject? = null

    internal fun activeOpenCodeSessionId(): String? = focusedOpenCode()?.id?.takeUnless(rustBackend::isDraft)
    internal fun isCurrentNativeSession(id: String): Boolean = activeOpenCodeSessionId() == id

    internal fun nativeTransferDirectory(): String? =
        if (com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
            activeWorkspaceUri().removePrefix("file://").takeIf { it.startsWith("/") }
        else RuntimeEnvironments.defaultUserWorkDirectory(application)

    fun replyPermission(permission: OpenCodeTranscript.Permission, decision: String, message: String? = null) {
        if (decision != "once" && decision != "always" && decision != "reject") return
        val (approval, _) = pendingCards.value.permissions.firstOrNull { (_, item) -> item === permission } ?: return
        rustBackend.respondCurrentApproval(permission.sessionId, approval, result = buildJsonObject {
            put("decision", decision)
            if (!message.isNullOrBlank()) put("message", message)
        }) { _toasts.tryEmit(it) }
    }

    fun replyPermission(requestId: String, decision: String, message: String? = null) {
        pendingCards.value.permissions.firstOrNull { (_, item) -> item.id == requestId }
            ?.second?.let { replyPermission(it, decision, message) }
    }

    private fun permissionForTool(toolCall: ToolCall) = pendingCards.value.permissions.firstOrNull { (_, item) ->
        item.toolCallId?.let(OpenCodeTranscript::safeId) == toolCall.id
    }?.second

    fun approveTool(toolCall: ToolCall) {
        permissionForTool(toolCall)?.let { replyPermission(it, "once") }
    }

    fun rejectTool(toolCall: ToolCall, reason: String? = null) {
        permissionForTool(toolCall)?.let { replyPermission(it, "reject", reason) }
    }

    private fun formForTool(toolCall: ToolCall) = pendingCards.value.forms.firstOrNull { (_, item) ->
        OpenCodeTranscript.formToolId(item.id) == toolCall.id
    }?.second

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) {
        val form = formForTool(toolCall) ?: return
        val answer = form.openCodeAnswer(responses) ?: run {
            _toasts.tryEmit("表单已变化，请重新检查。")
            return
        }
        replyNativeForm(form, answer)
    }

    fun cancelChoices(toolCall: ToolCall) {
        formForTool(toolCall)?.let { replyNativeForm(it, null) }
    }

    fun replyNativeForm(form: OpenCodeTranscript.Form, answer: JsonObject?) {
        val (approval, _) = pendingCards.value.forms.firstOrNull { (_, item) -> item === form } ?: return
        if (answer != null &&
            com.agclio.data.agent.acp.AcpElicitationForm.fromOpenCode(form.title, form.fields)?.accepts(answer) != true) {
            _toasts.tryEmit("表单内容无效，请检查原生字段。")
            return
        }
        val key = form.sessionId to OpenCodeTranscript.formToolId(form.id)
        if (key in _submittingForms.value) return
        _submittingForms.value += key
        if (!rustBackend.respondCurrentApproval(form.sessionId, approval,
                result = approval.openCodeFormReply(form, answer),
                error = if (answer == null) buildJsonObject { put("cancelled", true) } else null,
            ) { error ->
                _submittingForms.value -= key
                _toasts.tryEmit(error)
            }) {
            _submittingForms.value -= key
        }
    }

    override fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) =
        sendQueuedNow(queuedMessageId)

    override fun deleteQueued(conversation: Conversation, queuedMessageId: String) =
        deleteQueued(queuedMessageId)

    override fun retryMessage(conversation: Conversation, target: ChatMessage): Boolean {
        regenerate(target.id)
        return true
    }

    override fun editUserMessage(
        conversation: Conversation,
        target: ChatMessage,
        onOutcome: (MessageEditOutcome) -> Unit,
    ) = editMessage(target.id, restoreFiles = false) { onOutcome(MessageEditOutcome.RestoredInPlace(it)) }

    fun sendQueuedNow(id: String) {
        val sid = activeOpenCodeSessionId() ?: return
        if (queuedMessages.value.none { it.id == id && it.canSendNow }) return
        rustBackend.dispatchNativeAction(sid, "inbox_steer", buildJsonObject {
            put("itemId", id)
            put("delivery", "steer")
        })
    }

    fun deleteQueued(id: String) {
        val sid = activeOpenCodeSessionId() ?: return
        if (queuedMessages.value.none { it.id == id && it.canDelete }) return
        rustBackend.dispatchNativeAction(sid, "inbox_delete", buildJsonObject { put("itemId", id) })
    }

    fun editMessage(userMessageId: String, restoreFiles: Boolean, onRestored: (String) -> Unit) {
        val sid = activeOpenCodeSessionId() ?: return
        val target = rustBackend.messages.value.firstOrNull { it.id == userMessageId && it.role == MessageRole.USER } ?: return
        scope.launch {
            rustBackend.revertCurrentOpenCode(sid, buildJsonObject {
                put("messageID", target.id)
                put("files", restoreFiles)
            }).onSuccess {
                if (isCurrentNativeSession(sid)) onRestored(target.content)
            }.onFailure { failure -> if (isCurrentNativeSession(sid)) _toasts.tryEmit(failure.message ?: "OpenCode 未确认回退。") }
        }
    }

    fun regenerate(assistantMessageId: String) {
        val sid = activeOpenCodeSessionId() ?: return
        val messages = rustBackend.messages.value
        val index = messages.indexOfFirst { it.id == assistantMessageId && it.role == MessageRole.ASSISTANT }
        if (index <= 0) return
        val target = messages.subList(0, index).lastOrNull { it.role == MessageRole.USER } ?: return
        if (target.content.isBlank() && target.attachments.isEmpty()) return
        scope.launch {
            rustBackend.revertCurrentOpenCode(sid, buildJsonObject {
                put("messageID", target.id)
                put("files", false)
            }).onSuccess {
                if (isCurrentNativeSession(sid)) rustBackend.sendMessageWithAttachments(
                    content = target.content, attachments = target.attachments, conversationId = sid,
                )
            }.onFailure { failure -> if (isCurrentNativeSession(sid)) _toasts.tryEmit(failure.message ?: "OpenCode 未确认回退。") }
        }
    }

    fun canChangeWorkspace(conversationId: String): Boolean =
        focusedOpenCode()?.id == conversationId && rustBackend.isDraft(conversationId)

    fun setWorkspaceOfNewChat(path: String) {
        val id = focusedOpenCode()?.id ?: return
        rustBackend.selectDraftWorkspace(id, path)
    }

    suspend fun loadMessages(id: String): List<ChatMessage> {
        if (isCurrentNativeSession(id) && !rustBackend.isLoadingConversation.value) return rustBackend.messages.value
        return rustBackend.readOpenCodeMessages(id).getOrElse { failure ->
            _toasts.tryEmit(failure.message ?: "OpenCode 会话读取失败。")
            emptyList()
        }
    }

    suspend fun discoverNativeChild(parentId: String, childId: String): Result<Unit> = runCatching {
        require(childId.isNotBlank() && childId != parentId)
        val location = locationForNativeSession(parentId)
        val data = client.get("/session/${java.net.URLEncoder.encode(childId, "UTF-8").replace("+", "%20")}", location).getOrThrow().obj().o("data")
        client.verifyLocation(location)
        check(data.str("id") == childId && data.str("parentID") == parentId) { "OpenCode 尚未确认该子会话。" }
        location.runtimeId?.let { client.rememberSessionRuntime(childId, it) }
        rustBackend.refreshSessions()
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun exportNativeSession(id: String, sanitize: Boolean) = exportNativeSessionImpl(id, sanitize)

    internal fun modelRefJson(modelId: String, variant: String? = null): JsonObject? {
        val provider = modelId.substringBefore('/', "")
        val model = modelId.substringAfter('/', "")
        if (provider.isBlank() || model.isBlank()) return null
        return buildJsonObject {
            put("id", model)
            put("providerID", provider)
            if (!variant.isNullOrBlank()) put("variant", variant)
        }
    }

    suspend fun readNativeContext(id: String) = readNativeContextImpl(id)
    fun requestNativeCompaction(snapshot: NativeContextSnapshot) = requestNativeCompactionImpl(snapshot)
    fun settleNativeRevert(sessionId: String, messageId: String, reviewId: String, commit: Boolean) =
        settleNativeRevertImpl(sessionId, messageId, reviewId, commit)
    suspend fun prepareNativeImport(text: String) = prepareNativeImportImpl(text)
    suspend fun confirmNativeImport(review: NativeImportReview) = confirmNativeImportImpl(review)
    suspend fun prepareNativeMove(id: String) = prepareNativeMoveImpl(id)
    suspend fun confirmNativeMove(review: NativeMoveReview) = confirmNativeMoveImpl(review)
    suspend fun readNativePlugins(previous: NativePluginInventory? = null, checkUpdates: Boolean = false) =
        readNativePluginsImpl(previous, checkUpdates)
    suspend fun updateNativePlugin(snapshot: NativePluginInventory, reviewed: OpenCodeBridgeClient.NativePlugin) =
        updateNativePluginImpl(snapshot, reviewed)
    suspend fun installNativePlugin(snapshot: NativePluginInventory, packageSpec: String) =
        installNativePluginImpl(snapshot, packageSpec)
}
