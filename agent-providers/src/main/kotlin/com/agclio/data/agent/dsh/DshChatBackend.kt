package com.agclio.data.agent.dsh

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentChatBackend
import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.AgentMessageActionsBackend
import com.agclio.data.agent.MessageEditOutcome
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlBinding
import com.agclio.data.agent.AgentControlRequest
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.agent.withDraftWorkspace
import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.QueuedMessage
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.protocol.dsh.DshAccountAlert
import com.agclio.protocol.dsh.DshAccountNotification
import com.agclio.protocol.dsh.DshActionCard
import com.agclio.protocol.dsh.DshScheduleDelivery
import com.agclio.protocol.dsh.DshScheduleEntry
import com.agclio.protocol.dsh.DshTrajectorySnapshot
import com.agclio.protocol.dsh.DshAgentPreset
import com.agclio.protocol.dsh.DshPermissionPreset
import com.agclio.protocol.dsh.DshQuestionAnswer
import com.agclio.protocol.dsh.DshModelCatalog
import com.agclio.data.remote.SlashCommandItem
import com.agclio.protocol.dsh.DshMarketIndexSummary
import com.agclio.protocol.dsh.DshMarketPlugin
import com.agclio.protocol.dsh.DshMcpProbeResult
import com.agclio.protocol.dsh.DshMcpServerView
import com.agclio.protocol.dsh.DshPluginBundle
import com.agclio.protocol.dsh.DshPluginEntry
import com.agclio.protocol.dsh.DshPluginOperationResult
import com.agclio.protocol.dsh.DshPluginRegistries
import com.agclio.protocol.dsh.DshConfigurableProvider
import com.agclio.protocol.dsh.DshCredentialInfo
import com.agclio.protocol.dsh.DshDiscoveredModel
import com.agclio.protocol.dsh.DshAgentTeamState
import com.agclio.protocol.dsh.DshBackgroundJob
import com.agclio.protocol.dsh.DshConnectorAccount
import com.agclio.protocol.dsh.DshGoalState
import com.agclio.protocol.dsh.DshProviderInfo
import com.agclio.protocol.dsh.DshSessionRefCandidate
import com.agclio.protocol.dsh.DshSettingsNamespace
import com.agclio.protocol.dsh.DshSettingsOp
import com.agclio.protocol.dsh.DshSkillInfo
import com.agclio.protocol.dsh.DshUserQuestionRequest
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
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** Android settings and host bindings around the Rust DSH session runtime. */
class DshChatBackend(
    context: Context,
    parentScope: CoroutineScope,
    private val nativeChat: DshNativeChat,
) : AgentChatBackend, AgentChatOptionsBackend, AgentMessageActionsBackend, com.agclio.data.agent.AgentRuntimeFailureBackend {

    private val scope: CoroutineScope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[kotlinx.coroutines.Job]) + Dispatchers.IO
    )

    private val app = context.applicationContext
    val service = DshBackendService(app, scope,
        preferences = nativeChat.remoteRoute?.preferences ?: DshPreferences(app), nativeSettingsOwner = nativeChat)
    val localTeam = DshLocalTeam(this)

    init { activeInstance = this }

    fun usesNativeChat(): Boolean = service.preferences.remoteBaseUrl.value.isBlank() ||
        nativeChat.remoteRoute?.configured() == true
    private fun localChat(): DshNativeChat? = nativeChat.takeIf { usesNativeChat() }

    private val routeAvailable = combine(
        service.preferences.remoteBaseUrl,
        AuthPreferences.getInstance(app).observeRemoteMode(),
    ) { _, _ -> usesNativeChat() }.distinctUntilChanged()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> project(native: Flow<T>, disconnected: T): StateFlow<T> = routeAvailable
        .flatMapLatest { available -> if (available) native else flowOf(disconnected) }
        .stateIn(scope, SharingStarted.Eagerly,
            if (usesNativeChat()) (native as? StateFlow<T>)?.value ?: disconnected else disconnected)

    val accountManager: DshAccountManager get() = service.accountManager
    val runtimeStatus: StateFlow<DshLocalRuntime.Status> get() = service.runtimeStatus
    // Local install/start errors are not conversation errors from the selected native route.
    val localEngineError: StateFlow<String?> get() = service.error
    val accountState: StateFlow<DshAccountManager.State> get()=service.accountState
    val pendingInteractions: StateFlow<DshPendingInteractions> = project(nativeChat.pending, DshPendingInteractions())
    val connected: StateFlow<Boolean> = project(service.accountState.map { it.connected }, false)
    val chatConnected: StateFlow<Boolean> = project(combine(DshLocalRuntime.status, service.preferences.remoteBaseUrl,
        nativeChat.remoteRoute?.connected ?: flowOf(false)) { status, base, remote ->
        if (base.isBlank()) status.isRunning else remote
    }, false)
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
    suspend fun warmChat() { localChat()?.let { it.warmChat(); bindNativeAccount(false) } }
    val modelCatalog: StateFlow<DshModelCatalog> = project(nativeChat.modelCatalog, DshModelCatalog())
    val reasoningEffort: StateFlow<String> = project(nativeChat.reasoning, "")
    val remoteBaseUrl: StateFlow<String> get() = service.preferences.remoteBaseUrl
    val remoteHostHeader: StateFlow<String> get() = service.preferences.remoteHostHeader
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val mcpServers: StateFlow<List<DshMcpServerView>> = connected.flatMapLatest { ready ->
        if (!ready) flowOf(emptyList()) else nativeChat.mcpEvents().catch {
            if (it is CancellationException) throw it
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val runtimeSkills: StateFlow<List<DshSkillInfo>> get() = service.runtimeSkills
    val pluginInstallRequestId: StateFlow<String?> get() = service.pluginInstallRequestId
    val pluginDownloadActive: StateFlow<Boolean> get() = service.pluginDownloadActive
    val slashCommands: StateFlow<List<SlashCommandItem>> = project(nativeChat.commands, emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = project(nativeChat.queue, emptyList())
    val permissionPresets: StateFlow<List<DshPermissionPreset>> = project(nativeChat.permissionPresets, emptyList())
    val activePermissionPreset: StateFlow<String> = project(nativeChat.activePermission, "")
    val defaultPermissionPreset: StateFlow<String> = project(nativeChat.defaultPermissionPreset, "")

    suspend fun setDefaultPermissionPreset(preset: String): Result<Unit> =
        nativeOperation { setDefaultPermissionPreset(preset) }
    val agentPresets: StateFlow<List<DshAgentPreset>> = project(nativeChat.agentPresets, emptyList())
    val planModeActive: StateFlow<Boolean> = project(nativeChat.plan, false)
    val actionCards: StateFlow<List<DshActionCard>> = project(nativeChat.actionCards, emptyList())
    val goalState: StateFlow<DshGoalState?> = project(nativeChat.goalState, null)
    val agentTeamState: StateFlow<DshAgentTeamState?> = project(nativeChat.agentTeamState, null)
    val backgroundJobs: StateFlow<List<DshBackgroundJob>> get() = service.backgroundJobs
    val schedules: StateFlow<List<DshScheduleEntry>> get() = service.schedules
    val accountAlert: StateFlow<DshAccountAlert?> get() = service.accountAlert
    val accountNotifications: StateFlow<List<DshAccountNotification>> get() = service.accountNotifications
    val trajectory: StateFlow<DshTrajectorySnapshot> get() = service.trajectory

    fun close() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    override val kind: AgentKind = AgentKind.DSH
    override val conversations: StateFlow<List<Conversation>> = project(nativeChat.backend.conversations, emptyList())
    override val currentConversation: StateFlow<Conversation?> = project(nativeChat.current, null)
    override val messages: StateFlow<List<ChatMessage>> = project(nativeChat.backend.messages, emptyList())
    override val isStreaming: StateFlow<Boolean> = project(nativeChat.backend.isStreaming, false)

    override val isLoadingConversation: StateFlow<Boolean> = project(nativeChat.backend.isLoadingConversation, false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override val conversationError: StateFlow<String?> = routeAvailable
        .flatMapLatest { available -> if (available) nativeChat.backend.conversationError else service.error }
        .stateIn(scope, SharingStarted.Eagerly, if (usesNativeChat()) nativeChat.backend.conversationError.value else service.error.value)
    override val availableModels: StateFlow<List<AiModel>> = project(nativeChat.models, emptyList())
    override val selectedModelId: StateFlow<String> = project(nativeChat.backend.selectedModelId, "")
    override val isRefreshingModels: StateFlow<Boolean> = project(nativeChat.refreshing, false)

    override val runState: StateFlow<AgentRunSnapshot> = project(nativeChat.backend.runState, AgentRunSnapshot.IDLE)
    override val contextState: StateFlow<ContextWindowState> = project(nativeChat.backend.contextState, ContextWindowState.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = project(nativeChat.backend.sessionUsage, SessionUsageSummary.EMPTY)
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
        if (userInitiated) service._error.value = "DSH 尚未连接"
    }

    /** Provider selection owns local process retirement; this only detaches the view. */
    fun detachDisabledProvider() {
        scope.launch {
            service.connectionTransitions.stop {
                nativeChat.remoteRoute?.disconnect()
                service.disconnect()
            }
        }
    }

    /** Starts official DeepSeek OAuth login (WeChat / Phone / Password, no external API key). */
    private suspend fun <T> accountResult(block:suspend ()->T):Result<T> = try {Result.success(block())}catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){Result.failure(failure)}
    fun startOfficialSignIn() {
        scope.launch {
            accountResult {
                check(bindNativeAccount(true)) { "DSH native account unavailable" }
                accountManager.startSignIn().getOrThrow()
            }.onFailure { service._error.value = it.message }
        }
    }

    fun cancelOfficialSignIn() {
        scope.launch { accountResult {
            check(bindNativeAccount(false)){"DSH native account unavailable"}
            accountManager.cancelSignIn().getOrThrow()
        }.onFailure{service._error.value=it.message} }
    }

    fun signOutOfficialAccount() {
        scope.launch { accountResult {
            check(bindNativeAccount(false)){"DSH native account unavailable"}
            accountManager.signOut().getOrThrow()
        }.onFailure{service._error.value=it.message} }
    }

    /** Settings account values belong only to the selected native owner, including direct DSH. */
    fun currentAccountMatches(boundRuntime: String?, isDraft: Boolean, directGeneration: String?): Boolean {
        if (!accountManager.hasCurrentNativeAccess()) return false
        if (nativeChat.remoteRoute?.configured() == true) {
            val selected = nativeChat.remoteRoute.instance() ?: return false
            return if (isDraft) boundRuntime == null else directGeneration == selected
        }
        val selected = if (AuthPreferences.isRemoteEndpoint()) null else RuntimeEnvironments.current(app).id
        return boundRuntime == selected || (boundRuntime == null && isDraft)
    }

    fun refreshAccountInfo() {
        scope.launch {
            accountResult { if (bindNativeAccount(false)) accountManager.refreshState() }
                .onFailure { service._error.value = it.message }
        }
    }

    suspend fun refreshBalance() {
        accountResult { if(bindNativeAccount(false))service.accountManager.refreshBalanceOnly() }.onFailure{service._error.value=it.message}
    }

    fun setManualApiKey(apiKey: String, onDone: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = accountResult {
                check(bindNativeAccount(true)){"DSH native account unavailable"}
                accountManager.setApiKey(apiKey).getOrThrow()
            }
            if (result.isSuccess) localChat()?.refresh()
            onDone(result)
        }
    }

    fun clearManualApiKey(onDone: (Result<Unit>) -> Unit = {}) {
        scope.launch {
            val result = accountResult {
                check(bindNativeAccount(true)){"DSH native account unavailable"}
                accountManager.clearApiKey().getOrThrow()
            }
            if (result.isSuccess) localChat()?.refresh()
            onDone(result)
        }
    }

    fun installLocalEngine() {
        val origin = RuntimeEnvironments.current(app).identity
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            service.installLocalEngine(origin)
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
                val origin = checkNotNull(RuntimeEnvironments.byId(app, target.runtimeId)).identity
                service.installLocalEngine(origin).getOrThrow()
            }
            if (!current()) return@accountResult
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
            if (chat == null || previous.runtimeId != target.runtimeId || previous.generation != target.generation ||
                previous.profile != target.profile || !restartNativeLocal(chat, target, transition)) return@async null
            if (previous.isCurrent()) return@async null
            webConsoleSession()?.takeIf {
                !it.isRemote && it.runtimeId == previous.runtimeId &&
                    it.profile == target.profile && it.generation != previous.generation
            }
        }.await()
    }

    fun probeLocalEngine() {
        scope.launch {
            service.probeLocalEngine()
        }
    }

    fun refreshSlashCommands() { localChat()?.refreshCommands() }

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

    private suspend fun <T> nativeOperation(action: suspend DshNativeChat.() -> Result<T>): Result<T> =
        localChat()?.action() ?: Result.failure(IllegalStateException("DSH 尚未连接"))

    suspend fun refreshGoal(): Result<DshGoalState?> = nativeOperation { refreshGoal() }
    suspend fun editGoal(objective: String): Result<DshGoalState?> = nativeOperation { goalAction("goal_edit", objective) }
    suspend fun pauseGoal(): Result<DshGoalState?> = nativeOperation { goalAction("goal_pause") }
    suspend fun resumeGoal(): Result<DshGoalState?> = nativeOperation { goalAction("goal_resume") }
    suspend fun clearGoal(): Result<Unit> = nativeOperation { goalAction("goal_clear").map { Unit } }
    suspend fun setAgentTeamEnabled(enabled: Boolean): Result<Unit> = nativeOperation { setAgentTeamEnabled(enabled) }
    suspend fun killJob(jobId: String): Result<String> = nativeOperation { killJob(jobId) }
    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>>? = service.watchConnectorAccounts()
    suspend fun startConnectorOperation(key: String, operation: String): Result<String> =
        service.startConnectorOperation(key, operation)
    suspend fun cancelConnectorOperation(key: String, id: String): Result<Unit> =
        service.cancelConnectorOperation(key, id)
    suspend fun sessionRefCandidates(query: String): Result<List<DshSessionRefCandidate>> =
        nativeOperation { sessionRefCandidates(query) }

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

    suspend fun markSessionUnread(sessionId: String): Result<Unit> = nativeOperation { markSessionUnread(sessionId) }

    suspend fun refreshModelCatalog(): Result<DshModelCatalog> = nativeOperation { refreshModelCatalog() }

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

    suspend fun ensureWebPreviewMcpAttached(): Result<Boolean> =
        service.ensureWebPreviewMcpAttached()

    suspend fun ensureNovelMemoryMcpAttached(): Result<Boolean> =
        service.ensureNovelMemoryMcpAttached()

    suspend fun ensureVideoMcpAttached(): Result<Boolean> =
        service.ensureVideoMcpAttached()

    suspend fun probeMcpServer(name: String): Result<DshMcpProbeResult> = service.probeMcpServer(name)

    suspend fun restartMcpServer(name: String): Result<Unit> = service.restartMcpServer(name)

    fun connectRemote(baseUrlOrLaunchUrl: String, hostHeader: String? = null) {
        scope.launch {
            nativeChat.remoteRoute?.disconnect()
            service.connectRemote(baseUrlOrLaunchUrl, hostHeader)
        }
    }

    fun disconnectRemoteAndUseLocal() {
        scope.launch {
            nativeChat.remoteRoute?.disconnect()
            service.connectionTransitions.stop {
                service.clearRemoteEndpoint()
                service.disconnect(stopLocalEngine = false)
            }
            val chat = localChat()
            if (chat != null) {
                if (AuthPreferences.isRemoteEndpoint()) chat.refresh(userInitiated = true)
                else startNativeLocal(chat, localTarget(), autoInstall = false, userInitiated = true)
            }
        }
    }

    fun refreshModels() { localChat()?.refresh() }

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        localChat()?.options(modelId, ::permissionPresetLabel) { unknown ->
            app.getString(if (unknown) R.string.dsh_preset_current_unconfirmed else R.string.dsh_preset_current)
        } ?: kotlinx.coroutines.flow.flowOf(emptyList())

    private fun permissionPresetLabel(preset: DshPermissionPreset): String = when (preset.id.lowercase()) {
        "read-only" -> "只读"
        "workspace-write" -> "工作区可写"
        "auto" -> "自动审查（实验）"
        "danger-full-access" -> "完全访问"
        else -> preset.label.ifBlank { preset.id }
    }

    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? =
        localChat()?.binding(conversationId, modelId)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val binding = localChat()?.binding(conversationId, modelId) ?: return
        selectChatOption(AgentControlRequest(binding, optionId, choiceId))
    }

    override fun selectChatOption(request: AgentControlRequest) {
        localChat()?.write(request)
    }

    override fun selectConfirmedChatOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        val owner = localChat()
        if (owner == null) onComplete(AgentControlWriteState.Rejected())
        else owner.write(request, onComplete)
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
    ) = editMessage(conversation.id, target.id) { fork ->
        onOutcome(MessageEditOutcome.ForkedToConversation(fork.conversationId, fork.text))
    }

    fun resumeQueue(conversationId: String) {
        localChat()?.resumeQueue(conversationId)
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

    suspend fun actOnActionCard(cardId: String, verb: String, payload: JsonObject? = null): Result<Unit> =
        localChat()?.actOnCard(cardId, verb, payload) ?: Result.failure(IllegalStateException("DSH session unavailable"))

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
        nativeChat.backend.selectModel(modelId)
    }

    override fun startNewChat() {
        localChat()?.backend?.startNewDraft()
    }

    override fun selectConversation(id: String) {
        if (com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(app).contains(id)) return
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
            current.cloudProjectId != conversation.cloudProjectId
        ) return
        localChat()?.backend?.stopStreaming(conversation)
    }

    override fun detach() = Unit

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
