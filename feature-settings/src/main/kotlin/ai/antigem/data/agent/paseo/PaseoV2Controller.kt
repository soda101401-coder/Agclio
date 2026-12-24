package ai.antigem.data.agent.paseo

import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ai.antigem.data.local.RustPaseoRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.ApprovalItem
import ai.antigem.data.session.PaseoV2Config
import ai.antigem.data.session.PaseoV2ConfigUpdateRequest
import ai.antigem.data.session.PaseoV2Status
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.SessionRuntimeJson
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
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

/** Native receipt is the only authority; the old app prefs are one-time migration input. */
suspend fun readNativePaseoConfig(context:Context,client:AgclioV2ServicesClient,stamp:String):PaseoV2Config {
    check(RustPublicServices.sharedBridgeScope()==stamp){"Rust Bridge 已切换"}
    val prefs=PaseoConnectionPreferences(context)
    val legacy=prefs.pendingLegacyConfig().takeUnless { AuthPreferences.isRemoteEndpoint() }
    val result=if(legacy!=null) client.paseoUpdateConfig(PaseoV2ConfigUpdateRequest(enabled=legacy.enabled,mode=legacy.mode.name,endpoint=legacy.endpoint,authMode=legacy.authMode.name,dataDirectory=legacy.dataDirectory,password=legacy.password,localCredential=legacy.localCredential,importAndroidLegacy=true)).getOrThrow() else client.paseoGetConfig().getOrThrow()
    check(RustPublicServices.sharedBridgeScope()==stamp){"Rust Bridge 已切换"}
    if(legacy!=null)prefs.markLegacyConfigAcknowledged()
    return result
}

/** Thin V2 Paseo controller backed by [AgclioV2ServicesClient] and [RustAgentChatBackend]. */
class PaseoV2Controller(
    context: Context,
    private val scope: CoroutineScope,
    private val v2: AgclioV2ServicesClient,
    private val rustBackendProvider: () -> RustAgentChatBackend? = { null },
) {
    private val app = context.applicationContext
    private val prefs = PaseoConnectionPreferences(app)

    private val configMutex=Mutex()
    private var observedScope:String?=null
    private val _observedConfigScope=MutableStateFlow<String?>(null)
    val observedConfigScope:StateFlow<String?> = _observedConfigScope.asStateFlow()
    private val _connectionConfig=MutableStateFlow(PaseoConnectionConfig.default().copy(selection=prefs.load().selection))
    private fun pinned()=AgclioV2ServicesClient.forPinnedSharedBridge().also { it.onWakeRequired=v2.onWakeRequired }
    private fun scopeNow()=RustPublicServices.sharedBridgeScope()
    private suspend fun readAuthority(client:AgclioV2ServicesClient,stamp:String):PaseoV2Config {
        check(scopeNow()==stamp){"Rust Bridge 已切换"}
        val cfg=readNativePaseoConfig(app,client,stamp)
        check(scopeNow()==stamp){"Rust Bridge 已切换"}
        applyConfig(cfg,stamp)
        return cfg
    }
    private fun runtimeFor(config:PaseoConnectionConfig):String? = RuntimeEnvironments.current(app).id.takeIf { !AuthPreferences.isRemoteEndpoint() && config.mode==PaseoConnectionMode.AUTO }
    private fun sameConnection(stamp:String,config:PaseoConnectionConfig,runtimeId:String?):Boolean = scopeNow()==stamp && _connectionConfig.value.let { now -> now.enabled==config.enabled && now.mode==config.mode && now.endpoint==config.endpoint && now.authMode==config.authMode && now.dataDirectory==config.dataDirectory } && runtimeFor(config)==runtimeId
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

    fun consoleWebUrl(): String =
        _consoleUrl.value?.takeIf { it.isNotBlank() } ?: _connectionConfig.value.endpoint
            .replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
            .removeSuffix("/ws")

    fun refreshIfInUse() {
        scope.launch {
            refreshStatusAndConfig()
            if (_connected.value) refreshDirectory()
        }
    }

    fun refresh() = refreshProviders()

    fun refreshProviders(refresh: Boolean = true) { scope.launch {
        val stamp=scopeNow();val client=pinned()
        try { configMutex.withLock{readAuthority(client,stamp)};val cfg=_connectionConfig.value;val runtimeId=runtimeFor(cfg)
            val raw=client.paseoProviders(refresh=refresh,runtimeId=runtimeId).getOrThrow()
            if(sameConnection(stamp,cfg,runtimeId))_providers.value=parseProviders(raw)
        }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(scopeNow()==stamp)_error.value=failure.message}
    } }

    fun reconnect() { scope.launch { reconnectSelected() } }

    private suspend fun reconnectSelected(wakeLocalDaemon:Boolean=false):Boolean {
        val stamp=scopeNow(); val client=pinned(); val remote=AuthPreferences.isRemoteEndpoint()
        val runtime=RuntimeEnvironments.current(app)
        val config = try {configMutex.withLock{readAuthority(client,stamp)};_connectionConfig.value} catch(cancelled:CancellationException){throw cancelled} catch(failure:Exception){if(scopeNow()==stamp){_startupError.value=failure.message;_error.value=failure.message;_startupPhase.value=PaseoStartupPhase.FAILED};return false}
        if(!config.enabled)return false
        fun current()=scopeNow()==stamp && _connectionConfig.value.let { it.enabled&&it.mode==config.mode&&it.endpoint==config.endpoint&&it.authMode==config.authMode&&it.dataDirectory==config.dataDirectory } && (remote||RuntimeEnvironments.current(app).identity==runtime.identity)
        _startupPhase.value=PaseoStartupPhase.CONNECTING;_startupError.value=null;_error.value=null
        try {
            if(wakeLocalDaemon&&!remote&&config.mode==PaseoConnectionMode.AUTO)RustPaseoRuntime.ensureStarted(app,runtime)
            if(!current())return false
            val resp=client.paseoConnect(probeOnly=false,refreshProviders=true,runtimeId=runtime.id.takeIf{!remote&&config.mode==PaseoConnectionMode.AUTO}).getOrThrow()
            if(!current())return false
            applyStatus(resp.status);resp.providers?.let{_providers.value=parseProviders(it)}
            _startupPhase.value=if(_connected.value)PaseoStartupPhase.READY else PaseoStartupPhase.FAILED
            _startupError.value=resp.status.error;rustBackendProvider()?.refreshSessions()
            if(_connected.value)refreshDirectory()
            return current()&&_connected.value
        }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(!current())return false;_connected.value=false;_startupPhase.value=PaseoStartupPhase.FAILED;_startupError.value=failure.message;_error.value=failure.message;return false}
    }

    fun disconnect() {
        clearDirectory()
        scope.launch {
            val stamp=scopeNow();pinned().paseoDisconnect().onSuccess { if(scopeNow()==stamp)applyStatus(it) }
            if(scopeNow()==stamp){_connected.value=false;_startupPhase.value=PaseoStartupPhase.IDLE}
        }
    }

    fun testConnection() { scope.launch {
        val stamp=scopeNow();val client=pinned();_connectionTest.value=PaseoConnectionTest("正在验证 Paseo 握手…")
        try {configMutex.withLock{readAuthority(client,stamp)};val cfg=_connectionConfig.value;val runtimeId=runtimeFor(cfg)
            val resp=client.paseoConnect(probeOnly=true,refreshProviders=false,runtimeId=runtimeId).getOrThrow()
            if(!sameConnection(stamp,cfg,runtimeId))return@launch
            applyStatus(resp.status);val ok=resp.status.handshakeSuccessful && resp.status.authenticationSuccessful
            _connectionTest.value=PaseoConnectionTest(if(ok)"Paseo 握手与认证成功。" else resp.status.error?:"Paseo 连接失败。",success=ok)
        }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(scopeNow()==stamp)_connectionTest.value=PaseoConnectionTest(failure.message?:"Paseo 连接测试失败。",success=false)}
    } }

    fun setEnabled(enabled:Boolean){scope.launch {
        val stamp=scopeNow();val client=pinned()
        try {
            configMutex.withLock {
                readAuthority(client,stamp)
                val current=_connectionConfig.value
                val runtime=RuntimeEnvironments.current(app)
                val host=AuthPreferences.hostOf(current.endpoint)
                val external=current.mode==PaseoConnectionMode.MANUAL&&host.isNotBlank()&&!AuthPreferences.isLoopbackHost(host)
                check(!enabled||AuthPreferences.isRemoteEndpoint()||external||(runtime.isInstalled&&runtime.supportsStdio)){"Install and select a local environment first"}
                val cfg=client.paseoUpdateConfig(PaseoV2ConfigUpdateRequest(enabled=enabled)).getOrThrow()
                check(scopeNow()==stamp);applyConfig(cfg,stamp)
            }
            if(scopeNow()!=stamp)return@launch
            if(enabled)reconnectSelected()else{clearDirectory();client.paseoDisconnect().onSuccess{if(scopeNow()==stamp)applyStatus(it)};if(scopeNow()==stamp){_connected.value=false;_startupPhase.value=PaseoStartupPhase.IDLE}}
        }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(scopeNow()==stamp)_error.value=failure.message}
    }}

    fun saveConnectionConfig(config:PaseoConnectionConfig,onResult:(Result<Unit>)->Unit={}){scope.launch {
        val stamp=scopeNow();val client=pinned()
        val result=runCatching {configMutex.withLock {
            readAuthority(client,stamp);val before=_connectionConfig.value
            val sameEndpoint=before.endpoint==config.endpoint
            val cfg=client.paseoUpdateConfig(PaseoV2ConfigUpdateRequest(mode=config.mode.name,endpoint=config.endpoint,authMode=config.authMode.name,dataDirectory=config.dataDirectory.takeIf{sameEndpoint||it!=before.dataDirectory},password=config.password?.takeIf(String::isNotBlank),localCredential=config.localCredential?.takeIf(String::isNotBlank))).getOrThrow()
            check(scopeNow()==stamp);applyConfig(cfg,stamp)
        }}.onFailure{if(it is CancellationException)throw it;if(scopeNow()==stamp)_error.value=it.message}
        onResult(result)
    }}

    fun setDefaultPaseoSelection(provider: String?, model: String?, profileId: String?) {
        val cur = _connectionConfig.value
        val next = cur.copy(selection = cur.selection.copy(provider = provider, model = model, profileId = profileId))
        prefs.saveSelection(next.selection)
        _connectionConfig.value = next
    }

    fun selectPaseoProvider(provider: String, model: String? = null) {
        val rust=rustBackendProvider() ?: return
        val chat=rust.currentConversation.value ?: return
        if(rust.isDraft(chat.id)){setDefaultPaseoSelection(provider,model,null);return}
        if(chat.paseoProvider!=provider || model==null)return
        scope.launch {
            rust.readProviderControls(conversationId=chat.id).getOrElse { _error.value=it.message;return@launch }
            if(rust.currentConversation.value?.id!=chat.id)return@launch
            rust.selectOption(chat.id,"model",model)
        }
    }

    suspend fun prepareLocalSession(runtimeId: String? = null): String? {
        val stamp=scopeNow();val client=pinned()
        configMutex.withLock { readAuthority(client,stamp) }
        val config = _connectionConfig.value
        if (AuthPreferences.isRemoteEndpoint() || config.mode != PaseoConnectionMode.AUTO) return null
        check(config.enabled) { "Paseo 未启用。" }
        val bridge = AuthPreferences.currentBridgeHttpUrl
        val runtime = runtimeId?.let { checkNotNull(RuntimeEnvironments.byId(app, it)) { "Paseo 会话所属运行环境不可用" } }
            ?: RuntimeEnvironments.current(app)
        RustPaseoRuntime.ensureStarted(app, runtime)
        val current = _connectionConfig.value
        check(scopeNow()==stamp && current.enabled && current.mode == config.mode &&
            !AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == bridge &&
            (if (runtimeId == null) RuntimeEnvironments.current(app).identity else RuntimeEnvironments.byId(app, runtimeId)?.identity) == runtime.identity) { "Paseo 运行环境已切换。" }
        scope.launch { refreshStatusAndConfig(); if (_connected.value) refreshDirectory() }
        return runtime.id
    }

    suspend fun prepareTeam(providerId: String): Boolean {
        if (!_connected.value && !reconnectSelected(wakeLocalDaemon=true))throw IllegalStateException(_startupError.value?:"Paseo 未连接。")
        val stamp=scopeNow();val client=pinned();configMutex.withLock{readAuthority(client,stamp)}
        val cfg=_connectionConfig.value;val runtimeId=runtimeFor(cfg)
        val resp=client.paseoPrepareTeam(providerId,runtimeId=runtimeId).getOrThrow()
        check(sameConnection(stamp,cfg,runtimeId)){"Paseo 连接已切换"}
        _toolsInjected.value=resp.toolsInjected
        if(resp.models.isNotEmpty())refreshProviders(refresh=false)
        return resp.ready&&resp.toolsInjected
    }

    suspend fun orchestrationEnabled(enabled:Boolean?=null):Boolean {
        val stamp=scopeNow();val client=pinned();configMutex.withLock{readAuthority(client,stamp)}
        val cfg=_connectionConfig.value;val runtimeId=runtimeFor(cfg)
        if(enabled!=null){val actual=client.paseoSetOrchestration(enabled,runtimeId=runtimeId).getOrThrow();check(sameConnection(stamp,cfg,runtimeId));_toolsInjected.value=actual;return actual}
        val status=client.paseoStatus().getOrThrow();check(sameConnection(stamp,cfg,runtimeId));applyStatus(status);return status.toolsInjected==true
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

    fun setDraftProject(path: String) {
        val rust = rustBackendProvider() ?: return
        val currentId = rust.currentConversation.value?.id ?: return
        rust.selectDraftWorkspace(currentId, path)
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

    fun refreshHosts() {
        scope.launch { refreshDirectory() }
    }

    fun selectHost(registrationId: String?) {
        val current = _connectionConfig.value
        val next = current.copy(selection = current.selection.copy(hostId = registrationId))
        prefs.saveSelection(next.selection)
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

    private fun mutateHost(body:JsonObject) { scope.launch {
        val stamp=scopeNow();val client=pinned()
        try{configMutex.withLock{readAuthority(client,stamp)};val cfg=_connectionConfig.value;val runtimeId=runtimeFor(cfg)
            client.paseoMutateHost(body,runtimeId).getOrThrow()
            if(!sameConnection(stamp,cfg,runtimeId))return@launch
            val removed=body["registrationId"]?.jsonPrimitive?.contentOrNull
            if(body["action"]?.jsonPrimitive?.contentOrNull=="remove" && removed==_connectionConfig.value.selection.hostId)selectHost(null)
            refreshDirectory()
        }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(scopeNow()==stamp)_error.value=failure.message}
    } }
    fun close() = Unit

    private suspend fun refreshStatusAndConfig() {
        val stamp=scopeNow();val client=pinned()
        try {configMutex.withLock {readAuthority(client,stamp)};client.paseoStatus().onSuccess{if(scopeNow()==stamp)applyStatus(it)}}catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(scopeNow()==stamp)_error.value=failure.message}
    }

    private fun applyConfig(cfg:PaseoV2Config,stamp:String) {
        check(scopeNow()==stamp)
        _consoleUrl.value=cfg.consoleUrl
        val old=_connectionConfig.value
        val next=old.copy(enabled=cfg.enabled,mode=PaseoConnectionMode.valueOf(cfg.mode.uppercase()),endpoint=cfg.endpoint,authMode=PaseoAuthMode.valueOf(cfg.authMode.uppercase()),dataDirectory=cfg.dataDirectory,password=null,localCredential=null)
        if(observedScope!=stamp||next!=old){clearDirectory();_connected.value=false}
        observedScope=stamp;_connectionConfig.value=next;_observedConfigScope.value=stamp
    }

    private fun applyStatus(st: PaseoV2Status) {
        _status.value = st
        _toolsInjected.value = st.toolsInjected
        _connected.value = st.daemonOnline && st.handshakeSuccessful && st.authenticationSuccessful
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
        val stamp=scopeNow();val client=pinned()
        val config = try{configMutex.withLock{readAuthority(client,stamp)};_connectionConfig.value}catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){if(scopeNow()==stamp)_error.value=failure.message;return}
        val runtimeId = runtimeFor(config)
        val attempt = Any().also { directoryAttempt = it }
        fun current() = directoryAttempt === attempt && sameConnection(stamp,config,runtimeId)
        client.paseoDirectory(runtimeId).onSuccess { reply ->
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
        }.onFailure { if(it is CancellationException)throw it;if (current()) _error.value = it.message }
    }

    private fun parseProviders(raw: List<JsonObject>): List<PaseoProvider> =
        raw.mapNotNull { runCatching { PaseoProvider.fromSnapshot(JSONObject(it.toString())) }.getOrNull() }
}
