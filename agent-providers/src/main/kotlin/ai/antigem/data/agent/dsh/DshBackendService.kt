package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.resolveAppTitleLanguage
import ai.antigem.data.agent.workspaceUri
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import java.util.concurrent.ConcurrentHashMap
import ai.antigem.protocol.dsh.DshSkillInfo
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** A verified origin only. Never export launch tokens, RPC cookies or saved credentials to WebView. */
class DshWebConsoleSession internal constructor(
    val baseUrl: String,
    val isRemote: Boolean,
    internal val runtimeId: String?,
    internal val profile: String? = null,
    internal val generation: String? = null,
    val isCurrent: () -> Boolean,
    val awaitReplacement: suspend () -> Unit,
)

/** Provider settings, account display and Android host lifecycle; never a chat owner. */
class DshBackendService(
    internal val context: Context,
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    val preferences: DshPreferences = DshPreferences(context),
    internal val nativeSettingsOwner: DshNativeChat,
) {
    val accountManager = DshAccountManager(
        scope = scope,
        onAuthChanged = {
            val profile = if (AuthPreferences.isRemoteEndpoint()) "default" else AgentPersistentStorage.activeProfile(context)
            ai.antigem.data.session.RustBridgeControlStore.refreshAuthStatuses(profile)
        },
        onSignedIn = {
            _accountAlert.value = null
            scope.launch {
                settingsOwner(false)?.refresh()
                refreshSchedules()
                refreshAccountNotifications()
            }
        }
    )
    val runtimeStatus: StateFlow<DshLocalRuntime.Status> = DshLocalRuntime.status
    val accountState: StateFlow<DshAccountManager.State> = accountManager.state

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val connectionTransitions = DshConnectionTransitions()

    internal val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    internal val _runtimeSkills = MutableStateFlow<List<DshSkillInfo>>(emptyList())
    val runtimeSkills: StateFlow<List<DshSkillInfo>> = _runtimeSkills.asStateFlow()

    @Volatile internal var pluginCancelOwner:Pair<String,DshSettingsCall>?=null
    internal val _pluginInstallRequestId = MutableStateFlow<String?>(null)
    /** In-flight native plugin installation for progress, independent of the settings screen. */
    val pluginInstallRequestId: StateFlow<String?> = _pluginInstallRequestId.asStateFlow()
    internal val _pluginDownloadActive = MutableStateFlow(false)
    val pluginDownloadActive: StateFlow<Boolean> = _pluginDownloadActive.asStateFlow()

    internal val _backgroundJobs = MutableStateFlow<List<DshBackgroundJob>>(emptyList())
    val backgroundJobs: StateFlow<List<DshBackgroundJob>> = _backgroundJobs.asStateFlow()

    internal val _schedules = MutableStateFlow<List<DshScheduleEntry>>(emptyList())
    val schedules: StateFlow<List<DshScheduleEntry>> = _schedules.asStateFlow()

    internal val _accountAlert = MutableStateFlow<DshAccountAlert?>(null)
    val accountAlert: StateFlow<DshAccountAlert?> = _accountAlert.asStateFlow()

    internal val _accountNotifications = MutableStateFlow<List<DshAccountNotification>>(emptyList())
    val accountNotifications: StateFlow<List<DshAccountNotification>> = _accountNotifications.asStateFlow()

    internal val _trajectory = MutableStateFlow(DshTrajectorySnapshot())
    val trajectory: StateFlow<DshTrajectorySnapshot> = _trajectory.asStateFlow()

    internal val dismissedNotificationIds = ConcurrentHashMap.newKeySet<String>()
    internal val runtimeFailures = ai.antigem.data.agent.RuntimeFailureJournal()
    internal val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    // Thin forwarding methods -> extracted same-package implementation files

    // DshBackendConnection.kt
    suspend fun connectRemote(
        baseUrlOrLaunchUrl: String,
        hostHeader: String? = null
    ): Result<Unit> =
        connectRemoteImpl(baseUrlOrLaunchUrl, hostHeader)
    suspend fun installLocalEngine(): Result<String> = installLocalEngineImpl()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun localNativeConsole(): DshWebConsoleSession? {
        if (AuthPreferences.isRemoteEndpoint() || preferences.remoteBaseUrl.value.isNotBlank()) return null
        val session = DshLocalRuntime.selectedSession(context) ?: return null
        val profile = session.profile ?: return null
        val bridgeOwner = LocalServerManager.rustHostConnection().generation ?: return null
        val persistenceScope = RustPublicServices.memoryScope(session.runtimeId)
        if (persistenceScope.endsWith(":unavailable")) return null
        val executorRevision = LinuxEnvironmentManager.executorChanges.value
        if (session.generation.isBlank() || session.port !in 1..65535) return null
        val origin = "http://127.0.0.1:${session.port}"
        if (session.baseUrl != origin || session.authority != "127.0.0.1:${session.port}") return null
        fun stillCurrent(): Boolean = !AuthPreferences.isRemoteEndpoint() &&
            preferences.remoteBaseUrl.value.isBlank() &&
            AgentPersistentStorage.activeProfile(context) == profile &&
            LocalServerManager.rustHostConnection().generation == bridgeOwner &&
            RustPublicServices.memoryScope(session.runtimeId) == persistenceScope &&
            LinuxEnvironmentManager.executorChanges.value == executorRevision &&
            DshLocalRuntime.selectedSession(context) == session
        if (!stillCurrent()) return null
        return DshWebConsoleSession(origin, false, session.runtimeId, profile, session.generation, ::stillCurrent) {
            val auth = AuthPreferences.getInstance(context)
            merge(DshLocalRuntime.bindingRevision.map { Unit },
                RuntimeEnvironments.observeCurrent(context).map { Unit },
                AgentPersistentStorage.observeActiveProfile(context).map { Unit },
                preferences.remoteBaseUrl.map { Unit }, LocalServerManager.rustHostStatus.map { Unit },
                LinuxEnvironmentManager.executorChanges.map { Unit }, LinuxEnvironmentManager.states.map { Unit },
                auth.observeRemoteMode().map { Unit },
                auth.observeBridgeEndpoints().map { Unit }).first { !stillCurrent() }
        }
    }

    fun webConsoleSession(): DshWebConsoleSession? {
        // Hosted DSH has a Rust daemon receipt; do not manufacture a legacy RPC login.
        return localNativeConsole()
    }

    suspend fun probeLocalEngine(): DshLocalRuntime.Status = probeLocalEngineImpl()
    fun clearRemoteEndpoint() = clearRemoteEndpointImpl()
    suspend fun disconnect(stopLocalEngine: Boolean = false) {
        if (!stopLocalEngine) return disconnectImpl(stopLocalEngine = false)
        connectionTransitions.stop { disconnectImpl(stopLocalEngine = true) }
    }

    // DshBackendExtensions.kt
    suspend fun listPluginBundles(): Result<List<DshPluginBundle>> = listPluginBundlesImpl()
    suspend fun listPluginEntries(): Result<List<DshPluginEntry>> = listPluginEntriesImpl()
    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): Result<DshPluginOperationResult> = setPluginEntryEnabledImpl(entryId, enabled)
    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): Result<DshPluginOperationResult> = setPluginBundleEnabledImpl(name, enabled)
    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null
    ): Result<DshPluginOperationResult> =
        installPluginBundleImpl(spec, enabled, registry)
    suspend fun cancelPluginInstall(): Result<Unit> = cancelPluginInstallImpl()
    suspend fun removePluginBundle(name: String): Result<DshPluginOperationResult> = removePluginBundleImpl(name)
    suspend fun updatePluginBundle(name: String, version: String): Result<DshPluginOperationResult> = updatePluginBundleImpl(name, version)
    suspend fun pluginRegistries(): Result<DshPluginRegistries> = pluginRegistriesImpl()
    suspend fun listMarketIndexes(): Result<List<DshMarketIndexSummary>> = listMarketIndexesImpl()
    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): Result<List<DshMarketPlugin>> =
        searchMarketImpl(url, text, offset, limit)
    suspend fun describeSettings(): Result<List<DshSettingsNamespace>> = describeSettingsImpl()
    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): Result<DshSettingsNamespace> =
        mutateSettingsImpl(ns, ops, expectedRevision)
    suspend fun listProviders(): Result<List<DshProviderInfo>> = listProvidersImpl()
    suspend fun listConfigurableProviders(): Result<List<DshConfigurableProvider>> = listConfigurableProvidersImpl()
    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): Result<List<DshDiscoveredModel>> =
        discoverModelsImpl(settingsNs, provider, baseURL, api, apiKey)
    suspend fun describeCredentials(refs: List<String>): Result<Map<String, DshCredentialInfo>> = describeCredentialsImpl(refs)
    suspend fun setCredential(ref: String, value: String): Result<Unit> = setCredentialImpl(ref, value)
    suspend fun unsetCredential(ref: String): Result<Unit> = unsetCredentialImpl(ref)
    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>>? = watchConnectorAccountsImpl()
    suspend fun startConnectorOperation(key: String, operation: String): Result<String> = startConnectorOperationImpl(key, operation)
    suspend fun cancelConnectorOperation(key: String, id: String): Result<Unit> = cancelConnectorOperationImpl(key, id)
    suspend fun configuredMcpServers(): Result<Map<String, JsonObject>> = configuredMcpServersImpl()
    suspend fun upsertMcpServer(name: String, config: JsonObject, replaceExisting: Boolean): Result<Unit> =
        upsertMcpServerImpl(name, config, replaceExisting)
    suspend fun renameMcpServer(previousName: String, name: String, config: JsonObject): Result<Unit> =
        renameMcpServerImpl(previousName, name, config)
    suspend fun removeMcpServer(name: String): Result<Unit> = removeMcpServerImpl(name)
    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Result<Unit> = setMcpServerEnabledImpl(name, enabled)
    suspend fun ensureMemoryMcpAttached(force: Boolean = false): Result<Boolean> = ensureMemoryMcpAttachedImpl(force)
    suspend fun ensureWebPreviewMcpAttached(): Result<Boolean> = ensureWebPreviewMcpAttachedImpl()
    suspend fun probeMcpServer(name: String): Result<DshMcpProbeResult> = probeMcpServerImpl(name)
    suspend fun restartMcpServer(name: String): Result<Unit> = restartMcpServerImpl(name)
    fun dismissAccountAlert() = dismissAccountAlertImpl()
    fun dismissAccountNotification(id: String) = dismissAccountNotificationImpl(id)
    suspend fun refreshAccountNotifications(): Result<List<DshAccountNotification>> = refreshAccountNotificationsImpl()
    suspend fun refreshSchedules(): Result<List<DshScheduleEntry>> = refreshSchedulesImpl()
    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): Result<DshScheduleEntry?> =
        createScheduleImpl(title, prompt, timing, targetSessionId)
    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): Result<DshScheduleEntry?> =
        setScheduleActiveImpl(id, active, expectedUpdatedAt)
    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null): Result<Unit> = deleteScheduleImpl(id, expectedUpdatedAt)
    suspend fun runScheduleNow(id: String): Result<Unit> = runScheduleNowImpl(id)
    suspend fun deleteInactiveSchedules(): Result<Int> = deleteInactiveSchedulesImpl()
    suspend fun scheduleHistory(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> = scheduleHistoryImpl(id, limit)

    companion object {
        internal const val TAG = "DshBackendService"
        internal const val MCP_MANAGER_NAMESPACE = "mcp-manager"
    }
}

data class DshMessageEditFork(val conversationId: String, val text: String)

data class DshFileLinkOrigin(val runtimeId: String, val directory: String?)
