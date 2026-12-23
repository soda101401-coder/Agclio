package ai.antigem.data.agent.paseo

import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPaseoRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.ApprovalItem
import ai.antigem.data.session.PaseoV2Config
import ai.antigem.data.session.PaseoV2ConfigUpdateRequest
import ai.antigem.data.session.PaseoV2Status
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.SessionRuntimeJson
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.data.remote.SlashCommandItem
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

/** Thin V2 Paseo controller backed by [AgclioV2ServicesClient] and [RustAgentChatBackend]. */
class PaseoV2Controller(
    context: Context,
    private val scope: CoroutineScope,
    private val v2: AgclioV2ServicesClient,
    private val rustBackendProvider: () -> RustAgentChatBackend? = { null },
) {
    data class SessionControls(
        val model: String?,
        val modeId: String?,
        val thinkingOptionId: String?,
        val modeChoices: List<AgentControlChoice>,
        val options: List<PaseoOptionControl> = emptyList(),
    ) {
        val availableModes: Set<String> get() = modeChoices.mapTo(mutableSetOf()) { it.id }
    }

    private val app = context.applicationContext
    private val prefs = PaseoConnectionPreferences(app)

    private val _connectionConfig = MutableStateFlow(prefs.load())
    val connectionConfig: StateFlow<PaseoConnectionConfig> = _connectionConfig.asStateFlow()

    private val _status = MutableStateFlow(PaseoV2Status())
    val status: StateFlow<PaseoV2Status> = _status.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _startupPhase = MutableStateFlow(PaseoStartupPhase.IDLE)
    val startupPhase: StateFlow<PaseoStartupPhase> = _startupPhase.asStateFlow()

    private val _startupError = MutableStateFlow<String?>(null)
    val startupError: StateFlow<String?> = _startupError.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _toolsInjected = MutableStateFlow<Boolean?>(null)
    val toolsInjected: StateFlow<Boolean?> = _toolsInjected.asStateFlow()

    private val _providers = MutableStateFlow<List<PaseoProvider>>(emptyList())
    val providers: StateFlow<List<PaseoProvider>> = _providers.asStateFlow()

    private val _diagnostic = MutableStateFlow<PaseoDiagnostic?>(null)
    val diagnostic: StateFlow<PaseoDiagnostic?> = _diagnostic.asStateFlow()

    private val _connectionTest = MutableStateFlow<PaseoConnectionTest?>(null)
    val connectionTest: StateFlow<PaseoConnectionTest?> = _connectionTest.asStateFlow()

    private val _consoleUrl = MutableStateFlow<String?>(null)

    private val _localService = MutableStateFlow(PaseoLocalServiceStatus(runtimeId = RuntimeEnvironments.current(app).id))
    val localService: StateFlow<PaseoLocalServiceStatus> = _localService.asStateFlow()

    private val _teamDirectoryReady = MutableStateFlow(true)
    val teamDirectoryReady: StateFlow<Boolean> = _teamDirectoryReady.asStateFlow()

    private var directoryAttempt: Any? = null
    private var directoryServerId: String? = null
    private val _workspaces = MutableStateFlow<List<PaseoWorkspace>>(emptyList())
    val workspaces: StateFlow<List<PaseoWorkspace>> = _workspaces.asStateFlow()

    private val _hosts = MutableStateFlow<List<PaseoHost>>(emptyList())
    val hosts: StateFlow<List<PaseoHost>> = _hosts.asStateFlow()

    private val _profiles = MutableStateFlow<List<PaseoAgentProfile>>(emptyList())
    val profiles: StateFlow<List<PaseoAgentProfile>> = _profiles.asStateFlow()

    private val _usage = MutableStateFlow<Map<String, PaseoChatUsage>>(emptyMap())
    val usage: StateFlow<Map<String, PaseoChatUsage>> = _usage.asStateFlow()

    // Resolve the provider lazily: ChatViewModel creates the registry after this controller.
    private val projectedPermissions: StateFlow<Map<String, Pair<PaseoPermission, ApprovalItem>>> by lazy {
        val rust = rustBackendProvider()
            ?: return@lazy MutableStateFlow(emptyMap<String, Pair<PaseoPermission, ApprovalItem>>())
        combine(rust.currentConversation, rust.pendingApprovals) { conversation, pending ->
            if (conversation?.paseo != true) return@combine emptyMap()
            pending.mapNotNull { approval ->
                if (approval.kind != "paseo_permission" || approval.requestId.isBlank()) return@mapNotNull null
                val payload = approval.payload as? JsonObject ?: return@mapNotNull null
                val request = JSONObject(payload.toString())
                if (request.optString("id", approval.requestId) != approval.requestId) return@mapNotNull null
                request.put("id", approval.requestId)
                val card = PaseoPermission(conversation.id, request, request.optString("serverId"))
                card.key to (card to approval)
            }.toMap()
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    }
    val permissions: StateFlow<Map<String, PaseoPermission>> by lazy {
        projectedPermissions.map { entries -> entries.mapValues { it.value.first } }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())
    }

    private val _submissions = MutableStateFlow<Map<String, PaseoSubmission>>(emptyMap())
    val submissions: StateFlow<Map<String, PaseoSubmission>> = _submissions.asStateFlow()

    private val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    private val _runStates = MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap())
    val runStates: StateFlow<Map<String, AgentRunSnapshot>> = _runStates.asStateFlow()

    private val _sessionControls = MutableStateFlow<Map<String, SessionControls>>(emptyMap())
    val sessionControls: StateFlow<Map<String, SessionControls>> = _sessionControls.asStateFlow()

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _emptyConversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>>
        get() = rustBackendProvider()?.conversations ?: _emptyConversations

    private val _notStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean>
        get() = rustBackendProvider()?.isStreaming ?: _notStreaming

    var onDraftPromoted: ((draftId: String, formalId: String) -> Unit)? = null

    fun consoleWebUrl(): String =
        _consoleUrl.value?.takeIf { it.isNotBlank() } ?: _connectionConfig.value.endpoint
            .replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
            .removeSuffix("/ws")

    fun startOnAppLaunch() {
        val config = _connectionConfig.value
        if (!config.enabled) return
        scope.launch { reconnectSelected(startManagedDaemon = config.startupPolicy == PaseoStartupPolicy.MANAGED) }
    }

    fun refreshIfInUse() {
        if (!_connectionConfig.value.enabled) return
        scope.launch {
            refreshStatusAndConfig()
            if (_connected.value) refreshDirectory()
        }
    }

    fun refresh() = refreshProviders()

    fun refreshProviders(refresh: Boolean = true) {
        scope.launch {
            v2.paseoProviders(refresh = refresh)
                .onSuccess { raw -> _providers.value = parseProviders(raw) }
                .onFailure { _error.value = it.message }
        }
    }

    fun reconnect() {
        if (!_connectionConfig.value.enabled) {
            disconnect()
            return
        }
        scope.launch { reconnectSelected() }
    }

    private suspend fun reconnectSelected(startManagedDaemon: Boolean = true, enable: Boolean = false): Boolean {
        val config = _connectionConfig.value
        if (!config.enabled) return false
        val bridge = AuthPreferences.currentBridgeHttpUrl
        val remote = AuthPreferences.isRemoteEndpoint()
        val runtime = RuntimeEnvironments.current(app)
        fun stillCurrent(): Boolean = _connectionConfig.value.let {
            it.enabled && it.mode == config.mode && it.endpoint == config.endpoint &&
                it.authMode == config.authMode && it.dataDirectory == config.dataDirectory &&
                it.password == config.password && it.localCredential == config.localCredential &&
                AuthPreferences.currentBridgeHttpUrl == bridge &&
                AuthPreferences.isRemoteEndpoint() == remote &&
                (remote || RuntimeEnvironments.current(app).identity == runtime.identity)
        }

        _startupPhase.value = PaseoStartupPhase.CONNECTING
        _startupError.value = null
        _error.value = null
        try {
            if (startManagedDaemon && !remote && config.mode == PaseoConnectionMode.AUTO) {
                RustPaseoRuntime.ensureStarted(app, runtime)
            }
            if (!stillCurrent()) return false
            if (enable) {
                val updated = v2.paseoUpdateConfig(PaseoV2ConfigUpdateRequest(enabled = true)).getOrThrow()
                if (!stillCurrent()) return false
                applyConfig(updated)
            }
            val resp = v2.paseoConnect(
                probeOnly = false, refreshProviders = true, runtimeId = runtime.id.takeUnless { remote },
            ).getOrThrow()
            if (!stillCurrent()) return false
            applyStatus(resp.status)
            resp.providers?.let { _providers.value = parseProviders(it) }
            _startupPhase.value = if (_connected.value) PaseoStartupPhase.READY else PaseoStartupPhase.FAILED
            _startupError.value = resp.status.error
            rustBackendProvider()?.refreshSessions()
            if (_connected.value) refreshDirectory()
            return stillCurrent() && _connected.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!stillCurrent()) return false
            _connected.value = false
            _startupPhase.value = PaseoStartupPhase.FAILED
            _startupError.value = failure.message
            _error.value = failure.message
            return false
        }
    }

    fun disconnect() {
        clearDirectory()
        scope.launch {
            v2.paseoDisconnect().onSuccess(::applyStatus)
            _connected.value = false
            _startupPhase.value = PaseoStartupPhase.IDLE
        }
    }

    fun testConnection() {
        scope.launch {
            _connectionTest.value = PaseoConnectionTest("正在验证 Paseo 握手…")
            v2.paseoConnect(probeOnly = true, refreshProviders = false)
                .onSuccess { resp ->
                    applyStatus(resp.status)
                    val ok = resp.status.handshakeSuccessful && resp.status.authenticationSuccessful
                    _connectionTest.value = PaseoConnectionTest(
                        if (ok) "Paseo 握手与认证成功。" else (resp.status.error ?: "Paseo 连接失败。"),
                        success = ok,
                    )
                }
                .onFailure { _connectionTest.value = PaseoConnectionTest(it.message ?: "Paseo 连接测试失败。", success = false) }
        }
    }

    fun setEnabled(enabled: Boolean) {
        val next = _connectionConfig.value.copy(enabled = enabled)
        prefs.save(next)
        _connectionConfig.value = next
        if (enabled) {
            scope.launch { reconnectSelected(enable = true) }
        } else {
            scope.launch {
                val result = v2.paseoUpdateConfig(PaseoV2ConfigUpdateRequest(enabled = false))
                if (_connectionConfig.value.enabled) return@launch
                result.onSuccess(::applyConfig).onFailure { _error.value = it.message }
                disconnect()
            }
        }
    }

    fun setStartupPolicy(policy: PaseoStartupPolicy) {
        val next = _connectionConfig.value.copy(startupPolicy = policy)
        prefs.save(next)
        _connectionConfig.value = next
    }

    fun saveConnectionConfig(config: PaseoConnectionConfig) {
        clearDirectory()
        prefs.save(config)
        _connectionConfig.value = config
        scope.launch {
            v2.paseoUpdateConfig(
                PaseoV2ConfigUpdateRequest(
                    enabled = config.enabled,
                    mode = config.mode.name,
                    endpoint = config.endpoint,
                    authMode = config.authMode.name,
                    dataDirectory = config.dataDirectory,
                    password = config.password,
                    localCredential = config.localCredential,
                )
            ).onSuccess(::applyConfig).onFailure { _error.value = it.message }
        }
    }

    fun setDefaultPaseoSelection(provider: String?, model: String?, profileId: String?) {
        val cur = _connectionConfig.value
        val next = cur.copy(selection = cur.selection.copy(provider = provider, model = model, profileId = profileId))
        prefs.save(next)
        _connectionConfig.value = next
    }

    fun selectPaseoProvider(provider: String, model: String? = null) =
        setDefaultPaseoSelection(provider, model, null)

    suspend fun prepareLocalSession(): String? {
        val config = _connectionConfig.value
        if (AuthPreferences.isRemoteEndpoint() || config.mode != PaseoConnectionMode.AUTO) return null
        check(config.enabled) { "Paseo 未启用。" }
        val bridge = AuthPreferences.currentBridgeHttpUrl
        val runtime = RuntimeEnvironments.current(app)
        RustPaseoRuntime.ensureStarted(app, runtime)
        val current = _connectionConfig.value
        check(current.enabled && current.mode == config.mode &&
            !AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == bridge &&
            RuntimeEnvironments.current(app).identity == runtime.identity) { "Paseo 运行环境已切换。" }
        return runtime.id
    }

    suspend fun prepareTeam(providerId: String): Boolean {
        if (!_connected.value && !reconnectSelected()) {
            throw IllegalStateException(_startupError.value ?: "Paseo 未连接。")
        }
        val runtimeId = if (AuthPreferences.isRemoteEndpoint()) null else RuntimeEnvironments.current(app).id
        return v2.paseoPrepareTeam(providerId, runtimeId = runtimeId).map { resp ->
            _toolsInjected.value = resp.toolsInjected
            if (resp.models.isNotEmpty()) refreshProviders(refresh = false)
            resp.ready && resp.toolsInjected
        }.getOrThrow()
    }

    suspend fun orchestrationEnabled(enabled: Boolean? = null): Boolean {
        if (enabled != null) {
            return v2.paseoSetOrchestration(enabled).onSuccess { _toolsInjected.value = it }.getOrThrow()
        }
        return v2.paseoStatus().onSuccess(::applyStatus).getOrNull()?.toolsInjected == true
    }

    fun startNewChat(workspace: String = "", providerId: String? = null, modelId: String? = null) {
        val nativeWorkspace = _workspaces.value.firstOrNull { entry ->
            if (workspace.isBlank()) entry.id == _connectionConfig.value.selection.workspaceId
            else entry.workspaceDirectory == workspace || entry.projectRootPath == workspace
        }
        rustBackendProvider()?.startNewDraft(
            workspace = nativeWorkspace?.let { it.workspaceDirectory.ifBlank { it.projectRootPath } } ?: workspace,
            paseoProvider = providerId,
            modelId = modelId,
            paseoWorkspaceId = nativeWorkspace?.id,
        )
    }

    fun selectConversation(id: String) { rustBackendProvider()?.selectConversation(id) }
    fun detach() { rustBackendProvider()?.detach() }
    fun stopAgent(@Suppress("UNUSED_PARAMETER") id: String) { rustBackendProvider()?.stopStreaming() }

    fun setDraftProject(path: String) {
        val rust = rustBackendProvider() ?: return
        val currentId = rust.currentConversation.value?.id ?: return
        rust.selectDraftWorkspace(currentId, path)
    }

    fun sendMessage(
        text: String,
        activeTurnBehavior: String? = null,
        attachments: List<ChatAttachment> = emptyList(),
        @Suppress("UNUSED_PARAMETER") prepareContext: ((serverId: String, conversationId: String) -> Pair<String, (String) -> Unit>)? = null,
    ): Boolean {
        val rust = rustBackendProvider() ?: return false
        val id = rust.currentConversation.value?.id ?: return false
        return rust.sendMessageWithAttachments(
            content = text,
            attachments = attachments,
            conversationId = id.takeUnless(rust::isDraft),
            paseoTurnBehavior = activeTurnBehavior,
        )
    }

    fun answerPermission(displayed: PaseoPermission, action: PaseoPermissionAction) {
        if (displayed.isQuestion || action !in displayed.actions) return
        val response = JSONObject().put("behavior", action.behavior)
        action.id?.let { response.put("selectedActionId", it) }
        submitApproval(displayed, response)
    }

    fun answerQuestion(displayed: PaseoPermission, answers: Map<String, List<String>>?) {
        val form = displayed.questionForm ?: return
        val response = if (answers == null) form.dismissResponse() else form.answerResponse(answers) ?: return
        submitApproval(displayed, response)
    }

    private fun submitApproval(displayed: PaseoPermission, response: JSONObject) {
        val (current, approval) = projectedPermissions.value[displayed.key] ?: return
        if (current !== displayed) return
        rustBackendProvider()?.respondCurrentApproval(
            conversationId = displayed.agentId,
            approval = approval,
            result = SessionRuntimeJson.parseToJsonElement(response.toString()),
            onFailure = { _error.value = it },
        )
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> =
        rustBackendProvider()?.messages?.value?.filter { it.conversationId == conversationId }.orEmpty()

    suspend fun createAgent(
        title: String,
        cwd: String,
        prompt: String,
        settings: PaseoAgentSettings,
        parentId: String,
        requestedWorkspaceId: String,
        idempotencyKey: String? = null,
        openConversation: Boolean = true,
    ): Conversation {
        val rust = checkNotNull(rustBackendProvider()) { "Paseo 尚未连接。" }
        val nativeWorkspace = checkNotNull(_workspaces.value.firstOrNull { it.id == requestedWorkspaceId }) {
            "请先选择当前 Paseo Daemon 的工作区。"
        }
        val nativeCwd = nativeWorkspace.workspaceDirectory.ifBlank { nativeWorkspace.projectRootPath }
        check(nativeCwd.isNotBlank() && nativeCwd == cwd) { "Paseo 工作区已变化，请重新选择。" }
        val created = rust.createPaseoSession(
            parentId = parentId,
            params = buildJsonObject {
                put("callerAgentId", parentId)
                put("workspaceId", nativeWorkspace.id)
                put("cwd", nativeCwd)
                put("provider", settings.provider)
                put("title", title)
                put("initialPrompt", prompt)
                put("background", !openConversation)
                directoryServerId?.let { put("expectedServerId", it) }
                idempotencyKey?.let {
                    put("idempotencyKey", it)
                    put("clientMessageId", it)
                }
                settings.model?.let { put("model", it) }
                settings.modeId?.let { put("modeId", it) }
                settings.thinkingOptionId?.let { put("thinkingOptionId", it) }
                if (settings.features.isNotEmpty()) {
                    put("options", SessionRuntimeJson.parseToJsonElement(JSONObject(settings.features).toString()))
                }
            },
        ).getOrThrow()
        val id = created.key.conversationId
        rust.refreshSessions()
        if (openConversation) rust.selectConversation(id)
        return Conversation(
            id = id, sessionId = id, title = title, modelId = settings.model.orEmpty(),
            workingDirectory = nativeCwd, workspaceUri = nativeCwd,
            agent = paseoAgentKind(settings.provider) ?: AgentKind.AGY,
            paseo = true, paseoProvider = settings.provider, paseoWorkspaceId = nativeWorkspace.id,
            paseoParentAgentId = parentId, parentConversationId = parentId,
        )
    }

    fun refreshLocalService() = Unit
    suspend fun localServiceVersions(): List<String> = emptyList()
    suspend fun installedLocalServiceVersions(): List<String> = emptyList()
    fun installLocalService(@Suppress("UNUSED_PARAMETER") requestedVersion: String = "") = Unit
    fun refreshHosts() {
        scope.launch { refreshDirectory() }
    }

    fun selectHost(registrationId: String?) {
        val current = _connectionConfig.value
        val next = current.copy(selection = current.selection.copy(hostId = registrationId))
        prefs.save(next)
        _connectionConfig.value = next
    }

    fun addHost(input: PaseoHostInput) = mutateHost(buildJsonObject {
        put("action", "add")
        put("input", buildJsonObject {
            put("connection", input.connection)
            input.label?.let { put("label", it) }
            input.sourceKey?.let { put("sourceKey", it) }
            if (input.metadata.isNotEmpty()) put("metadata", buildJsonObject {
                input.metadata.forEach { (key, value) -> put(key, value) }
            })
        })
    })

    fun updateHost(
        registrationId: String,
        label: String? = null,
        enabled: Boolean? = null,
        connection: String? = null,
    ) = mutateHost(buildJsonObject {
        put("action", "update")
        put("registrationId", registrationId)
        put("patch", buildJsonObject {
            label?.let { put("label", it) }
            enabled?.let { put("enabled", it) }
            connection?.let { put("connection", it) }
        })
    })

    fun removeHost(registrationId: String) = mutateHost(buildJsonObject {
        put("action", "remove")
        put("registrationId", registrationId)
    })

    private fun mutateHost(body: JsonObject) {
        val config = _connectionConfig.value
        val runtimeId = RuntimeEnvironments.current(app).id
        scope.launch {
            v2.paseoMutateHost(body, runtimeId)
                .onSuccess {
                    if (_connectionConfig.value != config || RuntimeEnvironments.current(app).id != runtimeId) return@onSuccess
                    val removed = body["registrationId"]?.jsonPrimitive?.contentOrNull
                    if (body["action"]?.jsonPrimitive?.contentOrNull == "remove" &&
                        removed == _connectionConfig.value.selection.hostId
                    ) selectHost(null)
                    refreshDirectory()
                }
                .onFailure { _error.value = it.message }
        }
    }
    suspend fun readDefaultProviderControls(
        @Suppress("UNUSED_PARAMETER") provider: String,
        @Suppress("UNUSED_PARAMETER") model: String?,
        @Suppress("UNUSED_PARAMETER") cwd: String,
    ): List<PaseoOptionControl> = emptyList()
    fun setDefaultProviderOption(
        @Suppress("UNUSED_PARAMETER") provider: String,
        @Suppress("UNUSED_PARAMETER") model: String?,
        @Suppress("UNUSED_PARAMETER") key: String,
        @Suppress("UNUSED_PARAMETER") value: Any,
    ) = Unit
    fun fileRuntimeId(@Suppress("UNUSED_PARAMETER") conversationId: String): String? = null
    suspend fun loadChatQuota(@Suppress("UNUSED_PARAMETER") agentId: String, @Suppress("UNUSED_PARAMETER") modelId: String): ModelQuota? = null
    fun refreshSlashCommands() = Unit
    fun dismissSubmission(@Suppress("UNUSED_PARAMETER") id: String) = Unit
    fun sendQueuedNow(@Suppress("UNUSED_PARAMETER") id: String) = Unit
    fun deleteQueued(@Suppress("UNUSED_PARAMETER") id: String) = Unit
    fun close() = Unit

    private suspend fun refreshStatusAndConfig() {
        v2.paseoGetConfig().onSuccess(::applyConfig)
        v2.paseoStatus().onSuccess(::applyStatus)
    }

    private fun applyConfig(cfg: PaseoV2Config) {
        _consoleUrl.value = cfg.consoleUrl
    }

    private fun applyStatus(st: PaseoV2Status) {
        _status.value = st
        _toolsInjected.value = st.toolsInjected
        _connected.value = st.daemonOnline && st.handshakeSuccessful
        _diagnostic.value = PaseoDiagnostic(
            mode = runCatching { PaseoConnectionMode.valueOf(st.mode) }.getOrDefault(PaseoConnectionMode.AUTO),
            endpoint = st.endpoint,
            daemonOnline = st.daemonOnline,
            handshakeSuccessful = st.handshakeSuccessful,
            authenticationSuccessful = st.authenticationSuccessful,
            workspaceCount = 0,
            agentCount = 0,
            providerCount = st.providerCount,
            error = st.error,
            serverVersion = st.serverVersion,
            protocolVersion = st.protocolVersion?.toInt(),
            serverFeatures = st.serverFeatures.toSet(),
        )
    }

    private fun clearDirectory() {
        directoryAttempt = null
        directoryServerId = null
        _workspaces.value = emptyList()
        _hosts.value = emptyList()
        _profiles.value = emptyList()
    }

    private suspend fun refreshDirectory() {
        val config = _connectionConfig.value
        val runtimeId = RuntimeEnvironments.current(app).id
        val attempt = Any().also { directoryAttempt = it }
        fun current() = directoryAttempt === attempt &&
            _connectionConfig.value == config && RuntimeEnvironments.current(app).id == runtimeId
        v2.paseoDirectory(runtimeId).onSuccess { reply ->
            if (!current()) return@onSuccess
            fun entries(field: String): List<JSONObject> = (reply[field] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let { value -> JSONObject(value.toString()) } }
            directoryServerId = reply["serverId"]?.jsonPrimitive?.contentOrNull
            _workspaces.value = entries("workspaces").map(PaseoWorkspace::from).filter { it.id.isNotBlank() }
            _hosts.value = entries("hosts").map(PaseoHost::from).filter { it.registrationId.isNotBlank() }
            _profiles.value = entries("profiles").map { profile ->
                val options = profile.optJSONObject("options") ?: profile.optJSONObject("featureValues")
                PaseoAgentProfile(
                    id = profile.optString("id"),
                    name = profile.optString("name"),
                    provider = profile.optString("provider"),
                    model = profile.optString("model").takeIf(String::isNotBlank),
                    modeId = profile.optString("modeId").takeIf(String::isNotBlank),
                    thinkingOptionId = profile.optString("thinkingOptionId").takeIf(String::isNotBlank),
                    options = options?.let { obj -> obj.keys().asSequence().filterIsInstance<String>().associateWith { obj.opt(it) } },
                    notes = profile.optString("notes").takeIf(String::isNotBlank),
                )
            }.filter { it.id.isNotBlank() && it.provider.isNotBlank() }
            _diagnostic.value = _diagnostic.value?.copy(workspaceCount = _workspaces.value.size)
        }.onFailure { if (current()) _error.value = it.message }
    }

    private fun parseProviders(raw: List<JsonObject>): List<PaseoProvider> =
        raw.mapNotNull { runCatching { PaseoProvider.fromSnapshot(JSONObject(it.toString())) }.getOrNull() }
}
