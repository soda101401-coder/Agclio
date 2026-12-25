package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

sealed class LocalServerStatus {
    object Idle : LocalServerStatus()
    object Starting : LocalServerStatus()
    data class Running(val startTimeMs: Long = System.currentTimeMillis()) : LocalServerStatus()
    object Stopping : LocalServerStatus()
    data class Stopped(val exitCode: Int? = null, val stopTimeMs: Long = System.currentTimeMillis()) :
        LocalServerStatus()

    data class Error(val message: String) : LocalServerStatus()
}

object LocalServerManager {

    internal const val TAG = "LocalServerManager"

    internal val _status = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val status: StateFlow<LocalServerStatus> = _status.asStateFlow()

    /** The SSH-managed remote server reports through the same status flow, so the existing UI needs no change. */
    fun publishRemoteStatus(status: LocalServerStatus) {
        _status.value = status
    }

    internal val managerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "Unhandled error in LocalServerManager scope", throwable)
        }
    )
    @Volatile internal var activeJob: Job? = null
    internal val operationLock = Mutex()
    internal val rustHostLock = Mutex()
    internal val hubProjectionLock = Any()
    @Volatile internal var rustHost: RustLocalBridge.Session? = null
    internal val teamHost = MutableStateFlow<RustLocalBridge.Session?>(null)
    @Volatile internal var rustHostPaused = false
    @Volatile internal var appExitInProgress = false
    @Volatile internal var rustHostRestarting = false
    @Volatile internal var rustHostRestartDeferred: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    // The UI projects one foreground Hub; native execution belongs to its runtime.
    internal class PendingHubBind(val session: RustLocalBridge.Session, val plan: RustAgyHubRuntime.Plan)

    internal class HubInstance(val runtimeId: String) {
        val operation = Mutex()
        @Volatile var port: Int? = null
        @Volatile var binding: RustAgyHubRuntime.Binding? = null
        @Volatile var pending: PendingHubBind? = null
        var observer: Job? = null
        var launchElapsedMs: Long = 0L
        var boundElapsedMs: Long = 0L
        var startupMetrics: AgyHubStartupMetrics? = null
        @Volatile var rpc: AgyHubRpcBinding? = null
        var observedAccount: String? = null
        val status: AgyHubPreviewStatus
            get() = LocalServerManager._agyHubStatuses.value[runtimeId] ?: AgyHubPreviewStatus(runtimeId = runtimeId)
    }

    internal val hubInstances = java.util.concurrent.ConcurrentHashMap<String, HubInstance>()
    @Volatile internal var foregroundHub = hubInstances.getOrPut("app:termux") { HubInstance("app:termux") }
    @Volatile internal var agyHubContext: Context? = null

    internal fun hubInstance(runtimeId: String): HubInstance =
        hubInstances.getOrPut(runtimeId) { HubInstance(runtimeId) }

    internal fun selectHub(context: Context, runtimeId: String) {
        val updatedStatus = synchronized(hubProjectionLock) {
            if (RuntimeEnvironments.current(context).id == runtimeId) {
                val instance = hubInstance(runtimeId)
                foregroundHub = instance
                instance.status
            } else {
                null
            }
        }
        if (updatedStatus != null) {
            _agyHubPreviewStatus.value = updatedStatus
        }
    }

    data class AgyHubStartupMetrics(
        val cliResolveMs: Long = 0L,
        val digestMs: Long = 0L,
        val digestCacheHit: Boolean = false,
        val imagePrepareMs: Long = 0L,
        val imageCacheHit: Boolean = false,
        val coreHandshakeMs: Long = 0L,
        val bindTotalMs: Long = 0L,
        val readyMs: Long? = null,
        val totalMs: Long? = null,
        val hostWaitMs: Long = 0L,
    )

    enum class AgyHubPreviewPhase { STOPPED, STARTING, READY, UNREACHABLE, EXITED, FAILED }
    data class AgyHubPreviewStatus(
        val phase: AgyHubPreviewPhase = AgyHubPreviewPhase.STOPPED,
        val generation: Long? = null,
        val loggedIn: Boolean? = null,
        val selected: Boolean = false,
        val port: Int? = null,
        val hostGeneration: String? = null,
        val accountRevision: Long = 0,
        val componentVersion: String? = null,
        val lsVersion: String? = null,
        val error: String? = null,
        val runtimeId: String? = null,
        val runtimeLabel: String? = null,
        val executor: String? = null,
        val cliPath: String? = null,
        val startupMetrics: AgyHubStartupMetrics? = null,
        val startedAtMs: Long? = null,
        val exitedAtMs: Long? = null,
        val exitCode: Int? = null,
    )

    // Secret-bearing class deliberately has no generated toString.
    class AgyHubRpcBinding internal constructor(
        val hostGeneration: String, val generation: Long, val port: Int,
        val framedHeader: String, val csrf: String, val loggedIn: Boolean?,
        internal val accountIdentity: String?,
        val runtimeId: String,
        val grantedScopes: List<String> = emptyList(),
    )

    /** Public host state is independent of any Agent or legacy Go/SSH connection.
     * Generation changes only on a new authenticated host launch. */
    data class RustHostConnection(
        val generation: String?,
        val status: LocalServerStatus,
        val capabilities: List<String>,
        val baseUrl: String? = null,
    )

    internal data class RetiredLocalServices(
        val hubs: Set<String> = emptySet(),
        val codex: Set<String> = emptySet(),
        val openCode: Set<String> = emptySet(),
        val dsh: Set<String> = emptySet()
    )

    internal val _agyHubStatuses = MutableStateFlow<Map<String, AgyHubPreviewStatus>>(emptyMap())
    val agyHubStatuses: StateFlow<Map<String, AgyHubPreviewStatus>> = _agyHubStatuses.asStateFlow()
    internal val _agyHubPreviewStatus = MutableStateFlow(AgyHubPreviewStatus())
    val agyHubPreviewStatus: StateFlow<AgyHubPreviewStatus> = _agyHubPreviewStatus.asStateFlow()

    // Host ownership is independent of the selected guest and Agent. The
    // existing connection flow also projects SSH-managed remote status.
    internal val _rustHostStatus = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val rustHostStatus: StateFlow<LocalServerStatus> = _rustHostStatus.asStateFlow()

    // Track whether auto-start has already run during the lifetime of this app process
    internal val hasInitialAutoStarted = AtomicBoolean(false)

    internal val networkObserverLock = Any()
    internal var networkObserverManager: ConnectivityManager? = null
    internal var networkObserverCallback: ConnectivityManager.NetworkCallback? = null
    internal var networkRefreshJob: Job? = null
    @Volatile
    internal var lastNetworkSignature: LocalNetworkSignature? = null
    internal const val NETWORK_REFRESH_DEBOUNCE_MS = 1_500L

    internal fun publishRustHostStatus(value: LocalServerStatus) {
        _rustHostStatus.value = value
        if (!AuthPreferences.isRemoteEndpoint()) _status.value = value
    }

    fun ownsAgyHub(): Boolean = !AuthPreferences.isRemoteEndpoint()

    internal fun localAgyEnabled(context: Context): Boolean = ownsAgyHub() &&
        ai.antigem.domain.model.AgentKind.AGY in ai.antigem.data.agent.AgentPreferences.enabledSync(context)

    fun currentAgyHubRpcBinding(runtimeId: String? = null): AgyHubRpcBinding? =
        currentAgyHubRpcBindingImpl(runtimeId)

    fun isCurrentAgyHubRpcBinding(value: AgyHubRpcBinding): Boolean =
        isCurrentAgyHubRpcBindingImpl(value)

    fun agyHubAccountRevision(runtimeId: String): Long = hubInstances[runtimeId]?.status?.accountRevision ?: -1L

    fun agyHubStatusForRuntime(runtimeId: String): AgyHubPreviewStatus =
        hubInstances[runtimeId]?.status ?: AgyHubPreviewStatus(runtimeId = runtimeId)

    fun agyHubRpcBindingForCascade(cascadeId: String): AgyHubRpcBinding? {
        val owner = agyHubContext?.let { agyHubCascadeRuntimeId(it, cascadeId) }
        return currentAgyHubRpcBinding(owner)
    }

    fun agyHubCascadeRuntimeId(context: Context, cascadeId: String): String? =
        agyHubCascadeRuntimeIdImpl(context, cascadeId)

    @Synchronized
    fun observeAgyHubCascade(rpc: AgyHubRpcBinding, cascadeId: String, cloud: Boolean): Boolean =
        observeAgyHubCascadeImpl(rpc, cascadeId, cloud)

    @Synchronized
    fun requireAgyHubCascade(rpc: AgyHubRpcBinding, cascadeId: String, createCloud: Boolean? = null) =
        requireAgyHubCascadeImpl(rpc, cascadeId, createCloud)

    @Synchronized
    fun inheritAgyHubCascade(rpc: AgyHubRpcBinding, sourceId: String, newId: String) =
        inheritAgyHubCascadeImpl(rpc, sourceId, newId)

    fun agyHubAuthRequest(expected: AgyHubRpcBinding, login: Boolean): okhttp3.Request =
        agyHubAuthRequestImpl(expected, login)

    /**
     * Native archive compatibility uses the same stopped owner, generation and
     * Linux lease as account replacement. Never read a live SQLite/WAL snapshot
     * or modify the native store while the managed Hub is running.
     */
    suspend fun <T> withStoppedAgyHubStore(isBusy: () -> Boolean, runtimeId: String? = null, operation: (File) -> T): T =
        withStoppedAgyHubStoreImpl(isBusy, runtimeId, operation)

    /**
     * Local file-store compatibility only. No credentials cross the bridge.
     * Switch/clear are one serialized stop -> change -> rebind transaction.
     * An uncertain failure is never retried as a Go account operation.
     */
    suspend fun agyHubAccounts(action: String, body: JSONObject = JSONObject(), runtimeId: String? = null): JSONObject =
        agyHubAccountsImpl(action, body, runtimeId)

    // A successful request from a retired host is not proof of the current connection.
    internal fun ownsRustHostProcess(session: RustLocalBridge.Session): Boolean =
        rustHost === session && session.isAlive && !AuthPreferences.isRemoteEndpoint()

    internal fun isCurrentRustHost(session: RustLocalBridge.Session): Boolean =
        ownsRustHostProcess(session) && _rustHostStatus.value is LocalServerStatus.Running

    fun rustHostConnection(): RustHostConnection = rustHostConnectionImpl()

    /** Authenticate the active instance and discard a reply that crossed a restart. */
    suspend fun rustHostVersion(expectedGeneration: String? = rustHostConnection().generation): String? =
        rustHostVersionImpl(expectedGeneration)

    internal fun activeRustHost(): RustLocalBridge.Session? = rustHost?.takeIf { isCurrentRustHost(it) }
    suspend fun projectProviderSelection(context:Context,enabled:org.json.JSONArray)=applyProviderSelectionReceipt(context,enabled)
    suspend fun commitProviderSelection(context:Context,agents:Set<ai.antigem.domain.model.AgentKind>):Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
        val scope=AgentPersistentStorage.activeProfile(context);val runtime=RuntimeEnvironments.current(context).identity;val host=activeRustHost()?:ensureRustHost(context)
        fun current()=activeRustHost()===host&&!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()&&scope==AgentPersistentStorage.activeProfile(context)&&runtime==RuntimeEnvironments.current(context).identity
        check(current()){"Provider selection scope changed"}
        val before=host.call("/api/v2/providers/selection").getJSONObject("selection");check(current()){"Provider selection scope changed"}
        val all=before.getJSONArray("enabled");val known=ai.antigem.domain.model.AgentKind.entries.map{it.name.lowercase(java.util.Locale.ROOT)}.toSet()
        val requested=agents.map{it.name.lowercase(java.util.Locale.ROOT)}.toSet()+(0 until all.length()).map{all.getString(it)}.filter{it !in known}
        val receipt=host.call("/api/v2/providers/selection",org.json.JSONObject().put("expectedRevision",before.getLong("revision")).put("enabled",org.json.JSONArray(requested.toList())).put("profile",scope).put("runtimeId",runtime.id),timeoutSeconds=160)
        check(current()){"Provider selection scope changed"}
        val applied=receipt.optBoolean("hostApplied")
        if(applied&&host.serviceOwned){
            val confirmed=host.call("/api/v2/providers/selection").getJSONObject("selection").getJSONArray("enabled")
            check(current()){"Provider selection scope changed"}
            applyProviderSelectionProjection(context,confirmed)
        }
        applied
    }

    /** Pinned, local-only host command. Never consult a chat ViewModel or a remote URL. */
    suspend fun externalMcp(context: Context, payload: org.json.JSONObject, authorized: () -> Boolean): org.json.JSONObject =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            check(authorized() && !AuthPreferences.isRemoteEndpoint()) { "Local MCP scope unavailable" }
            val profile = AgentPersistentStorage.configuredProfile(context)
            val environment = RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux
                ?: error("Local MCP requires a Linux environment")
            val revision = LinuxEnvironmentManager.executorChanges.value
            val installation = LinuxMaintenanceTransaction.environmentIdentity(context, environment.distro)
            check(environment.isInstalled && !installation.isNullOrBlank()) { "Install the runtime environment first" }
            val host = activeRustHost() ?: ensureRustHostImpl(context)
            fun current() = authorized() && !AuthPreferences.isRemoteEndpoint() &&
                isCurrentRustHost(host) && AgentPersistentStorage.configuredProfile(context) == profile &&
                RuntimeEnvironments.current(context).identity == environment.identity &&
                LinuxEnvironmentManager.executorChanges.value == revision &&
                LinuxMaintenanceTransaction.environmentIdentity(context, environment.distro) == installation
            check(current()) { "Local MCP scope changed" }
            val body = payload.put("profile", profile).put("runtimeId", environment.id).put("cwd", environment.projectsPath)
                .put("executorRevision", revision).put("installIdentity", installation)
            val result = host.externalMcp(profile, body)
            check(current()) { "Local MCP scope changed before receipt" }
            result.getJSONObject("result")
        }

    /** True when local CLI host or local terminal sessions are actively running. */
    fun hasActiveLocalRuntime(): Boolean =
        activeRustHost() != null || LocalTerminalManager.sessions.value.isNotEmpty()

    // Explicit local retirement also works after the UI selects remote mode.
    internal fun localHostForCleanup(): RustLocalBridge.Session? = rustHost?.takeIf { it.isAlive }

    internal fun isActiveRustHost(session: RustLocalBridge.Session): Boolean = isCurrentRustHost(session)

    /** Query only the existing authenticated host. Do not invoke ensureRustHost,
     * acquire the launch lock, or touch native session streams. */
    suspend fun nativeServiceInventory(): NativeServiceInventory = nativeServiceInventoryImpl()

    fun rustHostAvailable(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && RustLocalBridge.packaged(context)

    fun initializeRustHost(context: Context) = initializeRustHostImpl(context)

    internal suspend fun ensureRustHost(context: Context): RustLocalBridge.Session =
        ensureRustHostImpl(context)

    suspend fun prepareLocalChatHost(context: Context) {
        if (ownsAgyHub()) ensureRustHostImpl(context, userInitiated = true)
    }

    suspend fun prepareAgyChat(context: Context, runtimeId: String): String? {
        if (!ownsAgyHub()) return null
        if (currentAgyHubRpcBinding(runtimeId) == null) {
            val runtime = RuntimeEnvironments.byId(context, runtimeId) ?: RuntimeEnvironments.current(context)
            check(runtime.isInstalled && runtime.supportsStdio && RuntimeEnvironments.hasCli(runtime, "agy")) {
                "Antigravity CLI 尚未安装，请先在设置中安装后再启动。"
            }
            LocalAgentLifecycleSignal.userStart(context, ai.antigem.domain.model.AgentKind.AGY, runtimeId)
            withTimeout(45_000L) {
                ensureAgyHubStarted(context, runtimeId)?.join()
                agyHubStatuses.first { it[runtimeId]?.phase != AgyHubPreviewPhase.STARTING }
            }
        }
        check(currentAgyHubRpcBinding(runtimeId) != null) {
            agyHubStatuses.value[runtimeId]?.error?.takeIf { it.isNotBlank() } ?: "AGY Hub 未就绪。"
        }
        return runtimeId
    }

    fun startRustHost(context: Context, restart: Boolean = false) =
        startRustHostImpl(context, restart)

    fun stopRustHost() = stopRustHostImpl()

    /** Explicit application Exit, distinct from releasing the UI connection. */
    suspend fun stopForAppExit(context: Context) = stopForAppExitImpl(context)

    @Synchronized
    fun autoStartOnAppLaunch(context: Context) = autoStartOnAppLaunchImpl(context)

    fun onAppForegrounded(context: Context) = onAppForegroundedImpl(context)

    /** Environment installation does not own the public Rust host lifecycle. */
    fun onLocalEnvironmentReady(context: Context) = onLocalEnvironmentReadyImpl(context)

    fun startServer(context: Context, forceRestart: Boolean = false) =
        startServerImpl(context, forceRestart)

    /** Reuse a prewarmed Hub or start it on demand when needed. */
    fun ensureAgyHubStarted(context: Context, runtimeId: String = RuntimeEnvironments.current(context).id,
        restart: Boolean = false): Job? = ensureAgyHubStartedImpl(context, runtimeId, restart)

    fun stopServer() = stopServerImpl()

    /** Select the default for future executions; existing handles keep their runtime. */
    suspend fun applyLocalRuntimeSelection(context: Context, apply: suspend () -> Unit) =
        applyLocalRuntimeSelectionImpl(context, apply)

    suspend fun leaveLocalRuntime(context: Context, apply: suspend () -> Unit) =
        leaveLocalRuntimeImpl(context, apply)

    /** Local Hub always uses the Rust owner; only remote endpoints use legacy RPC. */
    fun agyHubSelectionAvailable(context: Context): Boolean =
        agyHubSelectionAvailable(context, RuntimeEnvironments.current(context))

    fun agyHubSelectionAvailable(context: Context, runtime: RuntimeEnvironment): Boolean =
        supportsAgyHub(context, runtime)

    /** The shared host owns daemon lifecycles, not the environment settings.
     * Retire existing bindings for one environment without stopping the host. */
    internal suspend fun releaseEnvironment(runtimeId: String) = releaseEnvironmentImpl(runtimeId)

    suspend fun restartSelectedAgyHub(context: Context, targetRuntime: RuntimeEnvironment? = null) =
        restartSelectedAgyHubImpl(context, targetRuntime)

    suspend fun stopSelectedAgyHub(runtimeId: String? = null) =
        stopSelectedAgyHubImpl(runtimeId)

    /**
     * Stops the server and ends its terminal session for good (the app restarts next, e.g. after the agent
     * selection changed): nothing of the old server may keep running.
     */
    suspend fun stopServerCompletely() = stopServerCompletelyImpl()

    fun restartServer(context: Context) = restartServerImpl(context)
}
