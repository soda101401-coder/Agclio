package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.withDraftWorkspace
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshMcpServerView
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshJobOutputFrame
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * [AgentChatBackend] implementation for DeepSeek Harness (`@deepseek-ai/dsh`, `dsh web`),
 * delegating runtime lifecycle, official DeepSeek Account OAuth sign-in (WeChat / Phone /
 * Password without external API key), RPC/Mux streaming, and session management to
 * [DshBackendService].
 */
class DshChatBackend(
    context: Context,
    parentScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val store: ChatSessionStore? = null,
    private val nativeChat: DshNativeChat? = null,
    private val onCurrentConversationChanged: (Conversation?) -> Unit = {}
) : AgentChatBackend, AgentChatOptionsBackend, ai.antigem.data.agent.AgentRuntimeFailureBackend {

    private val scope: CoroutineScope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[kotlinx.coroutines.Job]) + Dispatchers.IO
    )

    @Volatile
    private var attached = false

    private val app = context.applicationContext
    val service = DshBackendService(app, scope,
        preferences = nativeChat?.remoteRoute?.preferences ?: DshPreferences(app), nativeSettingsOwner = nativeChat)
    val localTeam = DshLocalTeam(this)

    init {
        activeInstance = this
        nativeChat?.remoteRoute?.retireLegacy = {
            if (service.rpc != null || service.mux != null) service.connectionTransitions.stop {
                service.disconnect(stopLocalEngine = false)
            }
        }
        // Serialize the display publication with UI attach/detach. An IO
        // callback must not restore DSH after the user selects another Agent.
        scope.launch(Dispatchers.Main.immediate) {
            service.currentConversation.collect { conv ->
                if (attached && conv != null && !usesNativeChat()) {
                    onCurrentConversationChanged(conv)
                }
            }
        }
    }
    fun usesNativeChat(): Boolean = nativeChat != null && (service.preferences.remoteBaseUrl.value.isBlank() ||
        nativeChat.remoteRoute?.configured() == true)
    private fun localChat(): DshNativeChat? = nativeChat.takeIf { usesNativeChat() }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> chatState(legacy: StateFlow<T>, native: StateFlow<T>?): StateFlow<T> =
        if (native == null) legacy else combine(
            service.preferences.remoteBaseUrl,
            ai.antigem.data.preferences.AuthPreferences.getInstance(app).observeRemoteMode(),
        ) { _, _ -> usesNativeChat() }.flatMapLatest { useNative ->
            if (useNative) native else legacy
        }.stateIn(scope, SharingStarted.Eagerly, if (usesNativeChat()) native.value else legacy.value)

    val accountManager: DshAccountManager get() = service.accountManager
    val runtimeStatus: StateFlow<DshLocalRuntime.Status> get() = service.runtimeStatus
    val accountState: StateFlow<DshAccountManager.State> get()=service.accountState
    val pendingInteractions: StateFlow<DshPendingInteractions> = chatState(service.pendingInteractions, nativeChat?.pending)
    val connected: StateFlow<Boolean> = chatState(service.connected,nativeChat?.let { service.accountState.map { state -> state.connected }.stateIn(scope, SharingStarted.Eagerly, false) })
    val chatConnected: StateFlow<Boolean> = chatState(service.connected, nativeChat?.let {
        combine(DshLocalRuntime.status, service.preferences.remoteBaseUrl,
            it.remoteRoute?.connected ?: MutableStateFlow(false)) { status, base, remote ->
            if (base.isBlank()) status.isRunning else remote
        }.stateIn(scope, SharingStarted.Eagerly, false)
    })
    val chatAccountState get()=service.accountState
    private val accountBindingGate=kotlinx.coroutines.sync.Mutex()
    private suspend fun bindNativeAccount(allowWake:Boolean):Boolean=accountBindingGate.withLock{
        val chat=localChat()?:return@withLock false
        if(service.accountManager.hasCurrentNativeAccess())return@withLock true
        val bound=chat.accountAccess(allowWake)?:return@withLock false
        check(bound.current());service.accountManager.attachNative(bound);true
    }
    init { scope.launch {
        combine(chatConnected,service.accountState,DshLocalRuntime.status){ready,state,status->Triple(ready,state.connected,status.baseUrl)}.distinctUntilChanged().collect{(ready,_,_)->
            if(ready&&usesNativeChat()&&!accountManager.hasCurrentNativeAccess())try{bindNativeAccount(false)}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){}
        }
    }}
    suspend fun warmChat() { localChat()?.let { it.warmChat(); bindNativeAccount(false); return }; service.ensureLocalRpcReady(allowOnDemandWake = true) }
    val modelCatalog: StateFlow<DshModelCatalog> = chatState(service.modelCatalog, nativeChat?.modelCatalog)
    val reasoningEffort: StateFlow<String> = chatState(service.reasoningEffort, nativeChat?.reasoning)
    val remoteBaseUrl: StateFlow<String> get() = service.preferences.remoteBaseUrl
    val remoteHostHeader: StateFlow<String> get() = service.preferences.remoteHostHeader
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val mcpServers:StateFlow<List<DshMcpServerView>> = chatState(service.mcpServers,nativeChat?.let{native->
        connected.flatMapLatest{ready->if(ready)native.mcpEvents().catch{if(it is CancellationException)throw it}else kotlinx.coroutines.flow.flowOf(emptyList<DshMcpServerView>())}.stateIn(scope,SharingStarted.WhileSubscribed(5_000),emptyList())
    })
    val runtimeSkills: StateFlow<List<DshSkillInfo>> get() = service.runtimeSkills
    val pluginInstallRequestId: StateFlow<String?> get() = service.pluginInstallRequestId
    val pluginDownloadActive: StateFlow<Boolean> get() = service.pluginDownloadActive
    val slashCommands: StateFlow<List<SlashCommandItem>> = chatState(service.slashCommands, nativeChat?.commands)
    val queuedMessages: StateFlow<List<QueuedMessage>> = chatState(service.queuedMessages, nativeChat?.queue)
    val permissionPresets: StateFlow<List<DshPermissionPreset>> = chatState(service.permissionPresets, nativeChat?.permissionPresets)
    val activePermissionPreset: StateFlow<String> = chatState(service.activePermissionPreset, nativeChat?.activePermission)
    val defaultPermissionPreset: StateFlow<String> = chatState(service.defaultPermissionPreset, nativeChat?.defaultPermissionPreset)

    suspend fun setDefaultPermissionPreset(preset: String): Result<Unit> =
        localChat()?.setDefaultPermissionPreset(preset) ?: service.setDefaultPermissionPreset(preset)
    val agentPresets: StateFlow<List<DshAgentPreset>> = chatState(service.agentPresets, nativeChat?.agentPresets)
    val activeAgentPreset: StateFlow<String> = chatState(service.activeAgentPreset, nativeChat?.activeAgent)
    val planModeActive: StateFlow<Boolean> = chatState(service.planModeActive, nativeChat?.plan)
    val actionCards: StateFlow<List<DshActionCard>> = chatState(service.actionCards, nativeChat?.actionCards)
    val goalState: StateFlow<DshGoalState?> = chatState(service.goalState, nativeChat?.goalState)
    val agentTeamState: StateFlow<DshAgentTeamState?> = chatState(service.agentTeamState, nativeChat?.agentTeamState)
    val backgroundJobs: StateFlow<List<DshBackgroundJob>> get() = service.backgroundJobs
    val schedules: StateFlow<List<DshScheduleEntry>> get() = service.schedules
    val accountAlert: StateFlow<DshAccountAlert?> get() = service.accountAlert
    val accountNotifications: StateFlow<List<DshAccountNotification>> get() = service.accountNotifications
    val trajectory: StateFlow<DshTrajectorySnapshot> get() = service.trajectory

    fun close() {
        runCatching { service.mux?.close() }
        service.mux = null
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    override val kind: AgentKind = AgentKind.DSH
    override val conversations: StateFlow<List<Conversation>> = chatState(service.conversations, nativeChat?.backend?.conversations)
    override val currentConversation: StateFlow<Conversation?> = chatState(service.currentConversation, nativeChat?.current)
    override val messages: StateFlow<List<ChatMessage>> = chatState(service.messages, nativeChat?.backend?.messages)
    override val isStreaming: StateFlow<Boolean> = chatState(service.isStreaming, nativeChat?.backend?.isStreaming)

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = chatState(_isLoadingConversation.asStateFlow(), nativeChat?.backend?.isLoadingConversation)

    override val conversationError: StateFlow<String?> = chatState(service.error, nativeChat?.backend?.conversationError)
    override val availableModels: StateFlow<List<AiModel>> = chatState(service.availableModels, nativeChat?.models)
    override val selectedModelId: StateFlow<String> = chatState(service.selectedModelId, nativeChat?.backend?.selectedModelId)

    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = chatState(_isRefreshingModels.asStateFlow(), nativeChat?.refreshing)

    override val runState: StateFlow<AgentRunSnapshot> = chatState(service.runState, nativeChat?.backend?.runState)
    override val contextState: StateFlow<ContextWindowState> = chatState(service.contextState, nativeChat?.backend?.contextState)
    override val sessionUsage: StateFlow<SessionUsageSummary> = chatState(service.sessionUsage, nativeChat?.backend?.sessionUsage)
    val toasts: SharedFlow<String> get() = service.toasts

    fun start(autoInstallIfMissing: Boolean = false, userInitiated: Boolean = true) {
        val chat = localChat()
        if (chat != null) {
            if (chat.remoteRoute?.configured() == true || AuthPreferences.isRemoteEndpoint()) {
                chat.refresh(userInitiated)
                return
            }
            val target = localTarget()
            val transition = service.connectionTransitions.generation
            scope.launch { startNativeLocal(chat, target, autoInstallIfMissing, userInitiated, transition) }
            return
        }
        scope.launch { service.connectLocal(autoInstallIfMissing = autoInstallIfMissing, userInitiated = userInitiated) }
    }

    fun stop(stopLocalEngine: Boolean = false) {
        scope.launch {
            nativeChat?.remoteRoute?.disconnect()
            service.disconnect(stopLocalEngine = stopLocalEngine)
        }
    }

    /** Starts official DeepSeek OAuth login (WeChat / Phone / Password, no external API key). */
    private suspend fun <T> accountResult(block:suspend ()->T):Result<T> = try {Result.success(block())}catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){Result.failure(failure)}
    fun startOfficialSignIn(autoInstallIfMissing: Boolean = true) {
        scope.launch {
            if(usesNativeChat()){
                accountResult {
                    if(autoInstallIfMissing&&service.preferences.remoteBaseUrl.value.isBlank()&&!service.probeLocalEngine().installed)service.installLocalEngine().getOrThrow()
                    check(bindNativeAccount(true)){"DSH native account unavailable"}
                    accountManager.startSignIn(autoOpenBrowser=false).getOrThrow()
                }.onFailure{service._error.value=it.message}
            }else service.startOfficialSignIn(autoInstallIfMissing = autoInstallIfMissing)
        }
    }

    fun cancelOfficialSignIn() {
        scope.launch { accountResult {
            check(!usesNativeChat()||bindNativeAccount(false)){"DSH native account unavailable"}
            accountManager.cancelSignIn().getOrThrow()
        }.onFailure{service._error.value=it.message} }
    }

    fun signOutOfficialAccount() {
        scope.launch { accountResult {
            check(!usesNativeChat()||bindNativeAccount(false)){"DSH native account unavailable"}
            accountManager.signOut().getOrThrow()
        }.onFailure{service._error.value=it.message} }
    }

    fun refreshAccountInfo() {
        scope.launch {
            if(usesNativeChat()){accountResult {if(bindNativeAccount(false))accountManager.refreshState()}.onFailure{service._error.value=it.message}}else service.onAppForegrounded()
        }
    }

    suspend fun refreshBalance() {
        accountResult { if(!usesNativeChat()||bindNativeAccount(false))service.accountManager.refreshBalanceOnly() }.onFailure{service._error.value=it.message}
    }

    fun setManualApiKey(apiKey: String, onDone: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = accountResult {
                check(!usesNativeChat()||bindNativeAccount(true)){"DSH native account unavailable"}
                accountManager.setApiKey(apiKey).getOrThrow()
            }
            if(result.isSuccess){if(usesNativeChat())localChat()?.refresh()else service.refreshCatalogAndSessions()}
            onDone(result)
        }
    }

    fun clearManualApiKey(onDone: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = accountResult {
                check(!usesNativeChat()||bindNativeAccount(true)){"DSH native account unavailable"}
                accountManager.clearApiKey().getOrThrow()
            }
            if(result.isSuccess){if(usesNativeChat())localChat()?.refresh()else service.refreshCatalogAndSessions()}
            onDone(result)
        }
    }

    fun installLocalEngine() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            service.installLocalEngine()
        }
    }

    private data class LocalTarget(
        val profile: String, val runtimeId: String, val generation: String?,
        val persistenceScope: String, val executorRevision: Long,
        val bridgeOwner: java.util.concurrent.atomic.AtomicReference<String?>,
    )

    private fun localTarget(): LocalTarget {
        val runtimeId = RuntimeEnvironments.current(app).id
        return LocalTarget(AgentPersistentStorage.activeProfile(app), runtimeId,
            DshLocalRuntime.selectedSession(app)?.generation,
            RustPublicServices.memoryScope(runtimeId), LinuxEnvironmentManager.executorChanges.value,
            java.util.concurrent.atomic.AtomicReference(LocalServerManager.rustHostConnection().generation))
    }

    private fun LocalTarget.current(): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || remoteBaseUrl.value.isNotBlank() ||
            AgentPersistentStorage.activeProfile(app) != profile ||
            RuntimeEnvironments.current(app).id != runtimeId ||
            RustPublicServices.memoryScope(runtimeId) != persistenceScope ||
            LinuxEnvironmentManager.executorChanges.value != executorRevision) return false
        // Cold Start may obtain its first Bridge; once observed, pin that owner.
        val active = LocalServerManager.rustHostConnection().generation
        if (active != null) bridgeOwner.compareAndSet(null, active)
        return bridgeOwner.get() == active
    }

    // Explicit local startup uses the same Rust v2 controls as chat; do not establish
    // a second native mux just to display the settings page.
    private suspend fun startNativeLocal(
        chat: DshNativeChat, target: LocalTarget, autoInstall: Boolean, userInitiated: Boolean,
        transition: DshConnectionTransitions.Generation = service.connectionTransitions.generation,
    ) {
        fun current() = target.current() && service.connectionTransitions.isCurrent(transition)
        if (!current()) return
        accountResult {
            if (autoInstall && !service.probeLocalEngine().installed) {
                check(current()) { "DSH runtime changed" }
                service.installLocalEngine().getOrThrow()
            }
            if (!current()) return@accountResult
            if (userInitiated) service.userDisconnected.set(false)
            service._error.value = null
            chat.refresh(userInitiated, stillRequested = ::current,
                onFailure = { service._error.value = it })
        }.onFailure { if (current()) service._error.value = it.message }
    }

    private suspend fun restartNativeLocal(chat: DshNativeChat, target: LocalTarget,
        previousTransition: DshConnectionTransitions.Generation): Boolean {
        if (target.bridgeOwner.get() == null || !target.current() ||
            !service.connectionTransitions.isCurrent(previousTransition)) return false
        return accountResult {
            // Cancel the old settings/account transport without stopping the daemon twice.
            val transition = service.connectionTransitions.replace(previousTransition) {
                check(target.current()) { "DSH runtime changed" }
                service.disconnect(stopLocalEngine = false)
            } ?: return@accountResult false
            fun current() = target.current() && service.connectionTransitions.isCurrent(transition)
            val renewed = DshLocalRuntime.restart(app, target.runtimeId, target.profile, target.generation,
                stillRequested = ::current)
            check(current() && renewed.profile == target.profile && renewed.runtimeId == target.runtimeId &&
                renewed.generation != target.generation) { "DSH runtime changed" }
            service.userDisconnected.set(false)
            service._error.value = null
            chat.refresh(userInitiated = true, stillRequested = ::current,
                onFailure = { service._error.value = it })
            true
        }.onFailure { if (target.current()) service._error.value = it.message }.getOrDefault(false)
    }

    fun restartLocalEngine() {
        val target = localTarget()
        val chat = localChat()
        val transition = service.connectionTransitions.generation
        scope.launch {
            if (chat != null) restartNativeLocal(chat, target, transition)
            else service.restartLocalEngine()
        }
    }

    fun webConsoleSession(): DshWebConsoleSession? = service.webConsoleSession()

    suspend fun restartForConsole(previous: DshWebConsoleSession): DshWebConsoleSession? {
        if (previous.isRemote || !previous.isCurrent()) return null
        val target = localTarget()
        val chat = localChat()
        val transition = service.connectionTransitions.generation
        return scope.async {
            if (!previous.isCurrent()) return@async null
            if (chat != null) {
                if (previous.runtimeId != target.runtimeId || previous.generation != target.generation ||
                    previous.profile != target.profile || !restartNativeLocal(chat, target, transition)) return@async null
            } else if (service.restartLocalEngine().isFailure) return@async null
            if (previous.isCurrent()) return@async null
            webConsoleSession()?.takeIf {
                !it.isRemote && it.runtimeId == previous.runtimeId &&
                    (chat == null || it.profile == target.profile && it.generation != previous.generation)
            }
        }.await()
    }

    fun probeLocalEngine() {
        scope.launch {
            service.probeLocalEngine()
        }
    }

    fun refreshSlashCommands() {
        localChat()?.let { it.refreshCommands(); return }
        scope.launch {
            service.refreshSlashCommandsAndSkills()
        }
    }

    suspend fun listPluginBundles(): Result<List<DshPluginBundle>> = service.listPluginBundles()

    suspend fun listPluginEntries(): Result<List<DshPluginEntry>> = service.listPluginEntries()

    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): Result<DshPluginOperationResult> =
        service.setPluginEntryEnabled(entryId, enabled)

    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): Result<DshPluginOperationResult> =
        service.setPluginBundleEnabled(name, enabled)

    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null
    ): Result<DshPluginOperationResult> = service.installPluginBundle(spec, enabled, registry)

    suspend fun cancelPluginInstall(): Result<Unit> = service.cancelPluginInstall()

    suspend fun removePluginBundle(name: String): Result<DshPluginOperationResult> =
        service.removePluginBundle(name)

    suspend fun updatePluginBundle(name: String, version: String): Result<DshPluginOperationResult> =
        service.updatePluginBundle(name, version)

    suspend fun pluginRegistries(): Result<DshPluginRegistries> = service.pluginRegistries()

    suspend fun listMarketIndexes(): Result<List<DshMarketIndexSummary>> = service.listMarketIndexes()

    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): Result<List<DshMarketPlugin>> = service.searchMarket(url, text, offset, limit)

    suspend fun describeSettings(): Result<List<DshSettingsNamespace>> {
        val native = localChat()
        return service.describeSettings().onSuccess { rows ->
            if (native != null && localChat() === native) native.acceptPermissionSettings(rows)
        }
    }

    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): Result<DshSettingsNamespace> = service.mutateSettings(ns, ops, expectedRevision)

    suspend fun listProviders(): Result<List<DshProviderInfo>> = service.listProviders()

    suspend fun listConfigurableProviders(): Result<List<DshConfigurableProvider>> =
        service.listConfigurableProviders()

    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): Result<List<DshDiscoveredModel>> = service.discoverModels(
        settingsNs = settingsNs,
        provider = provider,
        baseURL = baseURL,
        api = api,
        apiKey = apiKey
    )

    suspend fun describeCredentials(refs: List<String>): Result<Map<String, DshCredentialInfo>> =
        service.describeCredentials(refs)

    suspend fun setCredential(ref: String, value: String): Result<Unit> =
        service.setCredential(ref, value)

    suspend fun unsetCredential(ref: String): Result<Unit> =
        service.unsetCredential(ref)

    suspend fun refreshGoal(): Result<DshGoalState?> = localChat()?.refreshGoal() ?: Result.success(service.goalState.value)
    suspend fun editGoal(objective: String): Result<DshGoalState?> = localChat()?.goalAction("goal_edit", objective) ?: service.editGoal(objective)
    suspend fun pauseGoal(): Result<DshGoalState?> = localChat()?.goalAction("goal_pause") ?: service.pauseGoal()
    suspend fun resumeGoal(): Result<DshGoalState?> = localChat()?.goalAction("goal_resume") ?: service.resumeGoal()
    suspend fun clearGoal(): Result<Unit> = localChat()?.goalAction("goal_clear")?.map { Unit } ?: service.clearGoal()
    suspend fun setAgentTeamEnabled(enabled: Boolean): Result<Unit> = localChat()?.setAgentTeamEnabled(enabled) ?: service.setAgentTeamEnabled(enabled)
    fun followJobOutput(jobId: String, from: Long? = null): Flow<DshJobOutputFrame>? = service.followJobOutput(jobId, from)
    suspend fun killJob(jobId: String): Result<String> = localChat()?.killJob(jobId) ?: service.killJob(jobId)
    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>>? = service.watchConnectorAccounts()
    suspend fun startConnectorOperation(key: String, operation: String): Result<String> =
        service.startConnectorOperation(key, operation)
    suspend fun cancelConnectorOperation(key: String, id: String): Result<Unit> =
        service.cancelConnectorOperation(key, id)
    suspend fun sessionRefCandidates(query: String): Result<List<DshSessionRefCandidate>> =
        localChat()?.sessionRefCandidates(query) ?: service.sessionRefCandidates(query)

    fun dismissAccountAlert() = service.dismissAccountAlert()

    fun dismissAccountNotification(id: String) = service.dismissAccountNotification(id)

    suspend fun refreshAccountNotifications(): Result<List<DshAccountNotification>> =
        service.refreshAccountNotifications()

    suspend fun refreshSchedules(): Result<List<DshScheduleEntry>> = service.refreshSchedules()

    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): Result<DshScheduleEntry?> = service.createSchedule(title, prompt, timing, targetSessionId)

    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): Result<DshScheduleEntry?> = service.setScheduleActive(id, active, expectedUpdatedAt)

    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null): Result<Unit> =
        service.deleteSchedule(id, expectedUpdatedAt)

    suspend fun runScheduleNow(id: String): Result<Unit> = service.runScheduleNow(id)

    suspend fun deleteInactiveSchedules(): Result<Int> = service.deleteInactiveSchedules()

    suspend fun scheduleHistory(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> =
        service.scheduleHistory(id, limit)

    suspend fun markSessionUnread(sessionId: String): Result<Unit> = localChat()?.markSessionUnread(sessionId) ?: service.markSessionUnread(sessionId)

    suspend fun refreshModelCatalog(): Result<DshModelCatalog> = localChat()?.refreshModelCatalog() ?: service.refreshModelCatalog()

    suspend fun configuredMcpServers(): Result<Map<String, JsonObject>> = service.configuredMcpServers()

    suspend fun upsertMcpServer(name: String, config: JsonObject, replaceExisting: Boolean = false): Result<Unit> =
        service.upsertMcpServer(name, config, replaceExisting)

    suspend fun renameMcpServer(previousName: String, name: String, config: JsonObject): Result<Unit> =
        service.renameMcpServer(previousName, name, config)

    suspend fun removeMcpServer(name: String): Result<Unit> = service.removeMcpServer(name)

    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Result<Unit> =
        service.setMcpServerEnabled(name, enabled)

    suspend fun ensureMemoryMcpAttached(force: Boolean = true): Result<Boolean> =
        service.ensureMemoryMcpAttached(force)

    suspend fun probeMcpServer(name: String): Result<DshMcpProbeResult> = service.probeMcpServer(name)

    suspend fun restartMcpServer(name: String): Result<Unit> = service.restartMcpServer(name)

    suspend fun executeSlashCommand(commandLine: String): Result<JsonElement> =
        localChat()?.slash(commandLine) ?: service.executeSlashCommand(commandLine)

    fun connectRemote(baseUrlOrLaunchUrl: String, hostHeader: String? = null) {
        scope.launch {
            nativeChat?.remoteRoute?.disconnect()
            service.connectRemote(baseUrlOrLaunchUrl, hostHeader)
        }
    }

    fun disconnectRemoteAndUseLocal() {
        scope.launch {
            nativeChat?.remoteRoute?.disconnect()
            service.connectionTransitions.stop {
                service.clearRemoteEndpoint()
                service.disconnect(stopLocalEngine = false)
            }
            val chat = localChat()
            if (chat != null) {
                if (AuthPreferences.isRemoteEndpoint()) chat.refresh(userInitiated = true)
                else startNativeLocal(chat, localTarget(), autoInstall = false, userInitiated = true)
            } else service.connectLocal(userInitiated = true)
        }
    }

    fun startChat() { localChat()?.let { it.refresh(userInitiated = true); return }; start(autoInstallIfMissing = false) }

    fun refreshModels() {
        localChat()?.let { it.refresh(); return }
        if (remoteBaseUrl.value.isNotBlank()) return onAppForegrounded()
        scope.launch {
            _isRefreshingModels.value = true
            try {
                val wasConnected = service.connected.value
                if (!wasConnected && service.connectLocal(userInitiated = false).isFailure) return@launch
                if (wasConnected || service.availableModels.value.isEmpty()) {
                    service.refreshCatalogAndSessions(coalesce = !wasConnected)
                }
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        localChat()?.options(modelId, ::permissionPresetLabel) { draft, unknown ->
            app.getString(when {
                draft -> R.string.dsh_preset_title
                unknown -> R.string.dsh_preset_current_unconfirmed
                else -> R.string.dsh_preset_current
            })
        } ?: combine(
            combine(modelCatalog, service.preferences.reasoningEffort, currentConversation, service._sessionControls) { catalog, draftEffort, chat, projection ->
                val live = chat?.let { projection?.displayedModel(it.id, catalog.defaultSelection) }
                Triple(catalog, if (chat == null) draftEffort else live?.reasoningEffort.orEmpty(), chat?.let { live?.compositeId == modelId })
            },
            combine(
                permissionPresets, activePermissionPreset, currentConversation,
                defaultPermissionPreset, service.catalogDefaultPermissionPreset,
            ) { presets, active, chat, preferred, catalogDefault ->
                val draft = chat == null
                val selected = if (draft) {
                    preferred.takeIf { id -> presets.any { it.id == id } } ?: catalogDefault
                } else active
                Triple(presets, selected, draft)
            },
            combine(agentPresets, activeAgentPreset, service.agentPresetLock, currentConversation) { presets, active, lock, chat ->
                val staged = if (chat == null) service.currentDshDraftPreset(service.stagedAgentPreset) else null
                dshAgentPresetControl(presets, if (staged != null) "" else active, lock?.forSession(chat?.id), draft = chat == null)
                    ?.copy(transition = staged?.let { AgentControlTransition(it, AgentControlWriteState.PreparedForNextTurn) })
            },
            combine(currentConversation, connected, slashCommands, service._sessionControls) { chat, online, commands, projection ->
                if (chat?.sessionId.isNullOrBlank() || chat?.readOnly == true || !online ||
                    commands.none { it.type == "command" && it.command.equals("/plan", ignoreCase = true) }
                ) null else {
                    val plan = projection?.takeIf { it.sessionId == chat?.id }?.plan
                    val pending = if (plan?.pending == true) app.getString(R.string.dsh_plan_pending) else ""
                    AgentControl(
                        id = "plan_mode",
                        label = "Mode",
                        selectedId = plan?.observedChoiceId,
                        transition = plan?.transition,
                        choices = listOf(
                            AgentControlChoice("execute", "Execute", description = if (plan?.target == false) pending else ""),
                            AgentControlChoice("plan", "Plan", description = if (plan?.target == true) pending else ""),
                        ),
                        category = "mode",
                    )
                }
            }
        ) { (catalog, selectedEffort, observedModelMatches), (permPresets, activePerm, draft), presetControl, planControl ->
            val controls = ArrayList<AgentControl>(4)
            val allModels = catalog.providers.asSequence().flatMap { it.models.asSequence() }
            val spec = if (modelId.isBlank()) {
                catalog.defaultSelection?.compositeId?.let { defaultId ->
                    allModels.firstOrNull { it.compositeId.equals(defaultId, ignoreCase = true) }
                }
            } else {
                allModels.firstOrNull { it.compositeId.equals(modelId, ignoreCase = true) }
                    ?: allModels.filter { it.modelId.equals(modelId, ignoreCase = true) }.singleOrNull()
            }
            val efforts = spec?.reasoningEfforts.orEmpty()
            if (efforts.size > 1) {
                val active = if (observedModelMatches != false) {
                    spec?.dshReasoningEffort(selectedEffort, catalog.defaultSelection.takeIf { observedModelMatches == null })
                } else null
                controls += AgentControl(
                    id = "reasoning",
                    label = "推理",
                    selectedId = active,
                    choices = efforts.map { effort ->
                        AgentControlChoice(
                            id = effort,
                            label = when (effort.lowercase()) {
                                "off" -> "关闭"
                                "low" -> "低"
                                "medium" -> "中"
                                "high" -> "高"
                                "xhigh" -> "超高"
                                "max" -> "最大"
                                else -> effort.replaceFirstChar { it.uppercase() }
                            }
                        )
                    },
                    category = "thought_level"
                )
            }
            if (permPresets.isNotEmpty()) {
                val staged = if (draft) service.currentDshDraftPreset(service.stagedPermissionPreset) else null
                val active = activePerm.takeIf { id -> permPresets.any { it.id == id } }
                val label = when {
                    draft -> R.string.dsh_preset_title
                    activePerm.isBlank() -> R.string.dsh_preset_current_unconfirmed
                    else -> R.string.dsh_preset_current
                }
                controls += AgentControl(
                    id = "permission_preset",
                    label = app.getString(label),
                    confirmedWrite = true,
                    selectedId = active,
                    transition = staged?.let { AgentControlTransition(it, AgentControlWriteState.PreparedForNextTurn) },
                    choices = permPresets.map { preset ->
                        AgentControlChoice(
                            id = preset.id,
                            label = permissionPresetLabel(preset),
                            description = preset.description.orEmpty()
                        )
                    },
                    category = "permission"
                )
            }
            planControl?.let { controls += it }
            presetControl?.let { controls += it }
            controls
        }

    private fun permissionPresetLabel(preset: DshPermissionPreset): String = when (preset.id.lowercase()) {
        "read-only" -> "只读"
        "workspace-write" -> "工作区可写"
        "auto" -> "自动审查（实验）"
        "danger-full-access" -> "完全访问"
        else -> preset.label.ifBlank { preset.id }
    }

    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? =
        if (usesNativeChat()) localChat()?.binding(conversationId, modelId)
        else service.dshControlBinding(conversationId, modelId, option.scope)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val binding = (if (usesNativeChat()) localChat()?.binding(conversationId, modelId)
            else service.dshControlBinding(conversationId, modelId, AgentControlScope.SESSION)) ?: return
        selectChatOption(AgentControlRequest(binding, optionId, choiceId))
    }

    override fun selectChatOption(request: AgentControlRequest) {
        localChat()?.let { it.write(request); return }
        val binding = request.binding
        if (binding.scope != AgentControlScope.SESSION) return
        val id = binding.conversationId
        scope.launch {
            when (request.optionId) {
                "plan_mode" -> if (!id.isNullOrBlank()) {
                    when (request.choiceId) {
                        "plan" -> service.changeComposerPlanMode(id, planning = true, binding = binding)
                        "execute" -> service.changeComposerPlanMode(id, planning = false, binding = binding)
                    }
                }
                "reasoning" -> service.setReasoningEffort(request.choiceId, id, expectedModel = binding.modelId, binding = binding)
                "permission_preset" -> {
                    val result = service.setPermissionPreset(request.choiceId, id, binding)
                    if (result is AgentControlWriteState.Rejected) {
                        service._toasts.tryEmit(result.reason ?: app.getString(R.string.dsh_preset_session_failed))
                    }
                }
                "agent_preset" -> service.selectAgentPreset(request.choiceId, id, binding)
            }
        }
    }

    override fun selectConfirmedChatOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        localChat()?.let { it.write(request, onComplete); return }
        val binding = request.binding
        if (request.optionId != "permission_preset" || binding.scope != AgentControlScope.SESSION) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        scope.launch {
            onComplete(service.setPermissionPreset(request.choiceId, binding.conversationId, binding))
        }
    }

    fun respondApproval(eventId: String, allow: Boolean, reason: String? = null) {
        localChat()?.respond(eventId, allow)
    }

    fun approveAndEnableAutoPreset(eventId: String, sessionId: String, preset: String = "auto") {
        localChat()?.let { if (it.current.value?.id == sessionId) it.respond(eventId, true, preset) }
    }

    fun answerQuestion(request: DshUserQuestionRequest, answers: List<DshQuestionAnswer>) {
        localChat()?.answer(request, answers)
    }

    fun rejectQuestion(request: DshUserQuestionRequest) {
        localChat()?.answer(request, null)
    }

    fun sendQueuedNow(id: String) {
        localChat()?.queueAction(id, remove = false)
    }

    fun deleteQueued(id: String) {
        localChat()?.queueAction(id, remove = true)
    }

    fun exitPlanMode() {
        localChat()?.let { native ->
            native.binding(native.current.value?.id, native.backend.selectedModelId.value)?.let {
                native.write(AgentControlRequest(it, "plan_mode", "execute"))
            }
        }
    }

    fun actOnActionCard(cardId: String, verb: String, payload: JsonObject? = null) {
        localChat()?.action("action_card", kotlinx.serialization.json.buildJsonObject {
            put("cardId", kotlinx.serialization.json.JsonPrimitive(cardId))
            put("verb", kotlinx.serialization.json.JsonPrimitive(verb))
            payload?.let { put("payload", it) }
        })
    }

    fun regenerate(messageId: String) {
        localChat()?.regenerate(messageId)
    }

    fun editMessage(sessionId: String, messageId: String, onForked: (DshMessageEditFork) -> Unit) {
        localChat()?.editMessage(sessionId, messageId, onForked)
    }

    fun nativeRuntimeId(conversationId: String): String? = localChat()?.runtimeOf(conversationId)

    fun fileLinkOrigin(conversationId: String, messageId: String): DshFileLinkOrigin? = null

    fun canChangeWorkspace(conversationId: String): Boolean = conversationId.isBlank()

    fun setWorkspaceOfNewChat(path: String) {
        localChat()?.let {
            val id = it.current.value?.id ?: return
            if (it.backend.isDraft(id)) it.backend.selectDraftWorkspace(id, path)
        }
    }

    override fun selectModel(modelId: String) {
        localChat()?.selectModel(modelId)
    }

    override fun startNewChat() {
        localChat()?.backend?.startNewDraft(workspace = ai.antigem.data.agent.nativeDraftWorkspace(app))
    }

    override fun selectConversation(id: String) {
        if (ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).contains(id)) return
        localChat()?.backend?.selectConversation(id)
    }

    override val runtimeFailures get() = service.runtimeFailures

    override fun sendMessageWithReceipt(
        content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit,
    ): Boolean = localChat()?.backend?.sendMessageWithReceipt(content, onNotSent, onAccepted) ?: false

    override fun sendWithDiagnostics(
        content: String, recoverDraft: (String) -> Unit, onAccepted: (String) -> Unit,
    ): Boolean = localChat()?.backend?.sendMessageWithReceipt(content, recoverDraft, onAccepted) ?: false

    override fun checkpointKey(message: ChatMessage): String? =
        message.id.takeIf { it.startsWith("dsh-u-") }

    override fun stopStreaming() {
        currentConversation.value?.let(::stopStreaming)
    }

    override fun stopStreaming(conversation: Conversation) {
        val current = currentConversation.value ?: return
        if (current.id != conversation.id || current.agent != kind || current.acpProvider != null ||
            current.paseo || current.cloudProjectId != conversation.cloudProjectId
        ) return
        localChat()?.backend?.stopStreaming(conversation)
    }

    override fun detach() {
        attached = false
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> =
        localChat()?.loadMessages(conversationId).orEmpty()

    override fun deleteConversation(id: String) = setArchived(id, archived = true)
    override fun forkConversation(id: String) { localChat()?.backend?.forkConversation(id) }
    override fun renameConversation(id: String, title: String) { localChat()?.backend?.renameConversation(id, title) }
    override fun setArchived(id: String, archived: Boolean) { localChat()?.backend?.setArchived(id, archived) }
    override fun retryConnections() { localChat()?.retry() }
    override fun onAppForegrounded() { localChat()?.refresh() }

    companion object {
        @Volatile internal var activeInstance: DshChatBackend? = null
    }
}
