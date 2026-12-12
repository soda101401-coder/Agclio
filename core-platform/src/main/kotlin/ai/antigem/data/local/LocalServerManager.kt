package ai.antigem.data.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ai.antigem.data.preferences.AuthPreferences
import java.io.File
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

    private const val TAG = "LocalServerManager"

    private val _status = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val status: StateFlow<LocalServerStatus> = _status.asStateFlow()

    /** The SSH-managed remote server reports through the same status flow, so the existing UI needs no change. */
    fun publishRemoteStatus(status: LocalServerStatus) {
        _status.value = status
    }

    private val managerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "Unhandled error in LocalServerManager scope", throwable)
        }
    )
    @Volatile private var activeJob: Job? = null
    private val operationLock = Mutex()
    private val rustHostLock = Mutex()
    private val hubProjectionLock = Any()
    @Volatile private var rustHost: RustLocalBridge.Session? = null
    @Volatile private var rustHostPaused = false
    // The UI projects one foreground Hub; native execution belongs to its runtime.
    private class PendingHubBind(val session: RustLocalBridge.Session, val plan: RustAgyHubRuntime.Plan)

    private class HubInstance(val runtimeId: String) {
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

    private val hubInstances = java.util.concurrent.ConcurrentHashMap<String, HubInstance>()
    @Volatile private var foregroundHub = hubInstances.getOrPut("app:termux") { HubInstance("app:termux") }
    @Volatile private var agyHubContext: Context? = null

    private fun hubInstance(runtimeId: String): HubInstance =
        hubInstances.getOrPut(runtimeId) { HubInstance(runtimeId) }

    private fun selectHub(context: Context, runtimeId: String): Unit = synchronized(hubProjectionLock) {
        if (RuntimeEnvironments.current(context).id == runtimeId) {
            val instance = hubInstance(runtimeId)
            foregroundHub = instance
            _agyHubPreviewStatus.value = instance.status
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

    fun ownsAgyHub(): Boolean = !AuthPreferences.isRemoteEndpoint()

    private fun localAgyEnabled(context: Context): Boolean = ownsAgyHub() &&
        ai.antigem.domain.model.AgentKind.AGY in ai.antigem.data.agent.AgentPreferences.enabledSync(context)

    fun currentAgyHubRpcBinding(runtimeId: String? = null): AgyHubRpcBinding? {
        val instance = if (runtimeId == null) foregroundHub else hubInstances[runtimeId] ?: return null
        val rpc = instance.rpc ?: return null
        val current = instance.binding ?: return null
        val context = agyHubContext ?: return null
        if (!current.selectionMatches(context)) return null
        return rpc.takeIf { ownsRustHostProcess(current.session) &&
            rpc.hostGeneration == current.session.generation && rpc.generation == current.generation &&
            rpc.port == current.port &&
            rpc.framedHeader == AuthPreferences.currentFramedHeader }
    }

    fun isCurrentAgyHubRpcBinding(value: AgyHubRpcBinding): Boolean {
        val current = currentAgyHubRpcBinding(value.runtimeId) ?: return false
        return current.hostGeneration == value.hostGeneration && current.generation == value.generation &&
            current.port == value.port && current.framedHeader == value.framedHeader && current.csrf == value.csrf
    }

    fun agyHubAccountRevision(runtimeId: String): Long = hubInstances[runtimeId]?.status?.accountRevision ?: -1L

    fun agyHubStatusForRuntime(runtimeId: String): AgyHubPreviewStatus =
        hubInstances[runtimeId]?.status ?: AgyHubPreviewStatus(runtimeId = runtimeId)

    fun agyHubRpcBindingForCascade(cascadeId: String): AgyHubRpcBinding? {
        val owner = agyHubContext?.let { agyHubCascadeRuntimeId(it, cascadeId) }
        return currentAgyHubRpcBinding(owner)
    }

    // Durable cascade ownership is discovered from the authenticated native
    // summary stream or reserved before StartCascade. Never infer it from the
    // current settings selection when an existing cascade is opened.
    private const val CLOUD_CASCADE = "cloud"
    private fun cascadeOwners() = checkNotNull(agyHubContext) { "Hub context unavailable" }
        .getSharedPreferences("agy_hub_cascade_owners_v1", Context.MODE_PRIVATE)

    fun agyHubCascadeRuntimeId(context: Context, cascadeId: String): String? =
        context.applicationContext.getSharedPreferences("agy_hub_cascade_owners_v1", Context.MODE_PRIVATE)
            .getString(cascadeId, null)?.takeUnless { it == CLOUD_CASCADE }

    @Synchronized
    fun observeAgyHubCascade(rpc: AgyHubRpcBinding, cascadeId: String, cloud: Boolean): Boolean {
        check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
        require(cascadeId.isNotBlank())
        val owner = if (cloud) CLOUD_CASCADE else rpc.runtimeId
        val prefs = cascadeOwners()
        val prior = prefs.getString(cascadeId, null)
        if (prior != null) {
            if (prior == owner) return true
            if (!cloud && prior != CLOUD_CASCADE &&
                AgentPersistentStorage.canAdoptHistoricalSession(prior, owner)) {
                prefs.edit().putString(cascadeId, owner).apply()
                return true
            }
            return false
        }
        prefs.edit().putString(cascadeId, owner).apply()
        return true
    }

    @Synchronized
    fun requireAgyHubCascade(rpc: AgyHubRpcBinding, cascadeId: String, createCloud: Boolean? = null) {
        check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
        require(cascadeId.isNotBlank())
        val prefs = cascadeOwners()
        val prior = prefs.getString(cascadeId, null)
        if (createCloud == null) {
            if (prior != null && prior != CLOUD_CASCADE && prior != rpc.runtimeId &&
                AgentPersistentStorage.canAdoptHistoricalSession(prior, rpc.runtimeId)) {
                prefs.edit().putString(cascadeId, rpc.runtimeId).apply()
            } else {
                check(prior == rpc.runtimeId || prior == CLOUD_CASCADE) {
                    "AGY 会话所属运行环境无法确认或未连接，请切回原环境并刷新会话。"
                }
            }
        } else {
            val owner = if (createCloud) CLOUD_CASCADE else rpc.runtimeId
            check(prior == null || prior == owner) { "AGY 会话属于其他运行环境。" }
            if (prior == null) {
                check(prefs.edit().putString(cascadeId, owner).commit()) { "无法保存 AGY 会话运行环境。" }
            }
        }
    }

    @Synchronized
    fun inheritAgyHubCascade(rpc: AgyHubRpcBinding, sourceId: String, newId: String) {
        requireAgyHubCascade(rpc, sourceId)
        require(newId.isNotBlank())
        val prefs = cascadeOwners()
        val owner = checkNotNull(prefs.getString(sourceId, null))
        check(prefs.getString(newId, owner) == owner && prefs.edit().putString(newId, owner).commit()) {
            "无法确认分叉会话所属运行环境。"
        }
    }

    fun agyHubAuthRequest(expected: AgyHubRpcBinding, login: Boolean): okhttp3.Request {
        check(isCurrentAgyHubRpcBinding(expected)) { "Hub authentication binding changed" }
        val binding = checkNotNull(hubInstances[expected.runtimeId]?.binding)
        check(binding.session.generation == expected.hostGeneration && binding.generation == expected.generation) {
            "Hub authentication binding changed"
        }
        return binding.session.agyHubAuthRequest(expected.runtimeId, expected.generation, login)
    }

    /**
     * Native archive compatibility uses the same stopped owner, generation and
     * Linux lease as account replacement. Never read a live SQLite/WAL snapshot
     * or modify the native store while the managed Hub is running.
     */
    suspend fun <T> withStoppedAgyHubStore(isBusy: () -> Boolean, runtimeId: String? = null, operation: (File) -> T): T =
        withContext(Dispatchers.IO) {
            val instance = if (runtimeId == null) foregroundHub else checkNotNull(hubInstances[runtimeId])
            instance.operation.withLock {
                check(!isBusy()) { "AGY is running a task; stop it before using a native archive" }
                val context = checkNotNull(agyHubContext) { "Rust Hub is not ready" }
                val previous = checkNotNull(instance.binding) { "Rust Hub is not ready" }
                check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                val runtime = previous.plan.environment
                val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                    LinuxEnvironmentLease.use(context, it.distro)
                }
                try {
                    val home = when (runtime) {
                        is RuntimeEnvironment.IndependentLinux -> AgentPersistentStorage.hostAgyHome(context)
                        else -> File(runtime.homePath)
                    }.canonicalFile
                    check(home.isDirectory) { "AGY environment HOME unavailable" }
                    check(!isBusy()) { "AGY is running a task" }
                    withContext(NonCancellable) {
                        stopAgyHubPreviewLocked(instance)
                        val result = runCatching {
                            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                            check(!isBusy()) { "AGY is running a task" }
                            try {
                                previous.session.agyHubRequest(previous.plan.runtime.id, "reserve-store", previous.generation)
                                check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                                operation(home)
                            } finally {
                                // Release even after a lost reservation response.
                                // If release cannot be confirmed, the Rust host
                                // refuses another bind while the reservation remains.
                                previous.session.agyHubRequest(previous.plan.runtime.id, "release-store", previous.generation)
                            }
                        }
                        // Always attempt to rebind once, never repeat an archive mutation.
                        val resumed = try {
                            recoverAgyHubPreviewLocked(context, previous, unchangedBinary = true, instance = instance)
                        } catch (failure: Exception) {
                            publishAgyHubPreview(AgyHubPreviewPhase.FAILED, instance = instance)
                            if (result.isFailure) failure.addSuppressed(result.exceptionOrNull()!!)
                            throw IllegalStateException(
                                if (result.isSuccess) "Archive operation completed; Rust Hub restart failed"
                                else "Archive operation and Rust Hub restart failed", failure)
                        }
                        observeAgyHubPreview(resumed)
                        result.getOrThrow()
                    }
                } finally {
                    lease?.close()
                }
            }
        }

    private fun sha256Email(email: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(email.trim().lowercase(java.util.Locale.ROOT).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    /**
     * Local file-store compatibility only. No credentials cross the bridge.
     * Switch/clear are one serialized stop -> change -> rebind transaction.
     * An uncertain failure is never retried as a Go account operation.
     */
    suspend fun agyHubAccounts(action: String, body: JSONObject = JSONObject(), runtimeId: String? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val instance = if (runtimeId == null) foregroundHub else checkNotNull(hubInstances[runtimeId])
            instance.operation.withLock {
                require(action in setOf("state", "save", "switch", "clear", "delete"))
                val context = checkNotNull(agyHubContext)
                val previous = checkNotNull(instance.binding)
                check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                val observed = if (action == "state" && instance.status.phase == AgyHubPreviewPhase.READY)
                    currentAgyHubRpcBinding(instance.runtimeId)?.takeIf {
                        it.loggedIn == false || (it.loggedIn == true && it.accountIdentity != null)
                    } else null
                val rpc = observed ?: checkNotNull(previous.verifyRpc()) { "AGY 原生登录状态尚未确认" }.also {
                    publishAgyHubPreview(AgyHubPreviewPhase.READY, previous, it, instance = instance)
                }
                fun request(prepare: Boolean = false) =
                    previous.session.agyHubAccounts(previous.generation, action, body, rpc, prepare)
                if (action !in setOf("switch", "clear")) {
                    return@withLock request().also {
                        check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
                    }
                }
                val preflight = request(prepare = true)
                if (!preflight.optBoolean("success") || !preflight.optBoolean("requiresRestart", true))
                    return@withLock preflight

                withContext(NonCancellable) {
                    // Hold the existing guest lease across stop/rebind, so the
                    // environment cannot be removed during account replacement.
                    val runtime = previous.plan.environment
                    val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                        LinuxEnvironmentLease.use(context, it.distro)
                    }
                    try {
                        stopAgyHubPreviewLocked(instance)
                        val result = runCatching {
                            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                            request()
                        }
                        // Even if preflight changed or a reply was lost, resume
                        // the same Hub once; do not repeat the account mutation.
                        val resumed = try {
                            recoverAgyHubPreviewLocked(context, previous, unchangedBinary = true, instance = instance)
                        } catch (failure: Exception) {
                            publishAgyHubPreview(AgyHubPreviewPhase.FAILED, instance = instance)
                            throw failure
                        }
                        try {
                            val changed = result.getOrThrow()
                            if (!changed.optBoolean("success")) return@withContext changed
                            val expected = if (action == "switch") sha256Email(body.optString("email")) else null
                            // A successful file update is not successful sign-in.
                            val verified = withTimeoutOrNull(30_000L) {
                                try {
                                    resumed.observations().firstOrNull { status ->
                                        status.optBoolean("rpcReady") &&
                                            (if (expected == null) status.opt("loggedIn") == false
                                            else status.opt("loggedIn") == true && status.optString("accountIdentity") == expected)
                                    }?.let { resumed.verifyRpc(observation = it) }
                                } catch (_: java.io.IOException) { null }
                            }
                            if (verified == null) {
                                return@withContext JSONObject().put("success", false)
                                    .put("error", "账户文件已更新，但原生登录尚未确认；请检查登录状态")
                            }
                            publishAgyHubPreview(AgyHubPreviewPhase.READY, resumed, verified, instance = instance)
                            resumed.session.agyHubAccounts(resumed.generation, "state", JSONObject(), verified)
                        } finally {
                            observeAgyHubPreview(resumed)
                        }
                    } finally {
                        lease?.close()
                    }
                }
            }
        }

    private fun publishAgyHubPreview(phase: AgyHubPreviewPhase, binding: RustAgyHubRuntime.Binding? = null,
                                     rpc: AgyHubRpcBinding? = null, error: String? = null,
                                      instance: HubInstance = foregroundHub, observation: JSONObject? = null) {
        val previous = instance.status
        val previousRpc = instance.rpc
        val effectiveRpc = if (rpc != null && rpc.loggedIn == null &&
            previousRpc != null && previousRpc.loggedIn != null &&
            previousRpc.hostGeneration == rpc.hostGeneration &&
            previousRpc.generation == rpc.generation &&
            previousRpc.csrf == rpc.csrf) {
            AgyHubRpcBinding(
                hostGeneration = rpc.hostGeneration,
                generation = rpc.generation,
                port = rpc.port,
                framedHeader = rpc.framedHeader,
                csrf = rpc.csrf,
                loggedIn = previousRpc.loggedIn,
                accountIdentity = rpc.accountIdentity ?: previousRpc.accountIdentity,
                runtimeId = rpc.runtimeId,
                grantedScopes = rpc.grantedScopes.ifEmpty { previousRpc.grantedScopes },
            )
        } else rpc
        instance.rpc = effectiveRpc
        // Unknown auth (loggedIn == null) is not evidence of an account switch.
        val identity = when (effectiveRpc?.loggedIn) {
            true -> effectiveRpc.accountIdentity
            false -> "signed-out"
            null -> null
        }
        val accountChanged = identity != null && instance.observedAccount != identity
        if (accountChanged) instance.observedAccount = identity
        if (instance.port == null) instance.observedAccount = null
        val preservedError = when (phase) {
            AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STOPPED -> null
            AgyHubPreviewPhase.STARTING -> error?.takeIf { it.isNotBlank() }
            else -> error?.takeIf { it.isNotBlank() } ?: previous.error
        }
        val activeBinding = binding ?: instance.binding
        val plan = activeBinding?.plan
        val retainTiming = (activeBinding != null && previous.generation == activeBinding.generation) || phase == AgyHubPreviewPhase.STOPPED
        val status = AgyHubPreviewStatus(
            phase = phase,
            generation = activeBinding?.generation,
            loggedIn = effectiveRpc?.loggedIn,
            selected = instance.port != null || instance.pending != null || phase == AgyHubPreviewPhase.STARTING,
            port = instance.port,
            hostGeneration = activeBinding?.session?.generation,
            accountRevision = previous.accountRevision + if (accountChanged) 1L else 0L,
            componentVersion = plan?.componentVersion,
            lsVersion = activeBinding?.lsVersion.takeIf { effectiveRpc != null },
            error = preservedError,
            runtimeId = instance.runtimeId,
            runtimeLabel = plan?.runtimeLabel,
            executor = plan?.executor?.takeIf { it.isNotBlank() },
            cliPath = plan?.cliPath?.takeIf { it.isNotBlank() },
            startupMetrics = instance.startupMetrics,
            startedAtMs = observation?.optLong("startedAtMs")?.takeIf { it > 0 }
                ?: previous.startedAtMs.takeIf { retainTiming },
            exitedAtMs = observation?.optLong("exitedAtMs")?.takeIf { it > 0 }
                ?: previous.exitedAtMs.takeIf { retainTiming },
            exitCode = observation?.takeUnless { it.isNull("exitCode") }?.optInt("exitCode")
                ?: previous.exitCode.takeIf { retainTiming },
        )
        synchronized(hubProjectionLock) {
            if (_agyHubStatuses.value[instance.runtimeId] != status)
                _agyHubStatuses.value = _agyHubStatuses.value + (instance.runtimeId to status)
            if (foregroundHub === instance) _agyHubPreviewStatus.value = status
        }
    }
    private val _agyHubStatuses = MutableStateFlow<Map<String, AgyHubPreviewStatus>>(emptyMap())
    val agyHubStatuses: StateFlow<Map<String, AgyHubPreviewStatus>> = _agyHubStatuses.asStateFlow()
    private val _agyHubPreviewStatus = MutableStateFlow(AgyHubPreviewStatus())
    val agyHubPreviewStatus: StateFlow<AgyHubPreviewStatus> = _agyHubPreviewStatus.asStateFlow()

    // Host ownership is independent of the selected guest and Agent. The
    // existing connection flow also projects SSH-managed remote status.
    private val _rustHostStatus = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val rustHostStatus: StateFlow<LocalServerStatus> = _rustHostStatus.asStateFlow()

    private fun publishRustHostStatus(value: LocalServerStatus) {
        _rustHostStatus.value = value
        if (!AuthPreferences.isRemoteEndpoint()) _status.value = value
    }

    // A successful request from a retired host is not proof of the current connection.
    internal fun ownsRustHostProcess(session: RustLocalBridge.Session): Boolean =
        rustHost === session && session.isAlive && !AuthPreferences.isRemoteEndpoint()

    internal fun isCurrentRustHost(session: RustLocalBridge.Session): Boolean =
        ownsRustHostProcess(session) && _rustHostStatus.value is LocalServerStatus.Running

    /** Public host state is independent of any Agent or legacy Go/SSH connection.
     * Generation changes only on a new authenticated host launch. */
    data class RustHostConnection(
        val generation: String?,
        val status: LocalServerStatus,
        val capabilities: List<String>,
        val baseUrl: String? = null,
    )

    fun rustHostConnection(): RustHostConnection {
        val session = rustHost
        val status = _rustHostStatus.value
        return if (session == null || !ownsRustHostProcess(session))
            RustHostConnection(null, if (status is LocalServerStatus.Running) LocalServerStatus.Idle else status, emptyList())
        else RustHostConnection(session.generation, status, session.capabilities.toList(), session.baseUrl)
    }

    /** Authenticate the active instance and discard a reply that crossed a restart. */
    suspend fun rustHostVersion(expectedGeneration: String? = rustHostConnection().generation): String? =
        withContext(Dispatchers.IO) {
            val session = rustHost?.takeIf { it.generation == expectedGeneration && isCurrentRustHost(it) }
                ?: return@withContext null
            val version = runCatching { session.healthyVersion() }.getOrNull()
            version?.takeIf { isCurrentRustHost(session) }
        }

    internal fun activeRustHost(): RustLocalBridge.Session? = rustHost?.takeIf(::isCurrentRustHost)

    /** True when local CLI host or local terminal sessions are actively running. */
    fun hasActiveLocalRuntime(): Boolean =
        activeRustHost() != null || LocalTerminalManager.sessions.value.isNotEmpty()

    // Explicit local retirement also works after the UI selects remote mode.
    internal fun localHostForCleanup(): RustLocalBridge.Session? = rustHost?.takeIf { it.isAlive }

    internal fun isActiveRustHost(session: RustLocalBridge.Session): Boolean = isCurrentRustHost(session)

    /** Query only the existing authenticated host. Do not invoke ensureRustHost,
     * acquire the launch lock, or touch native session streams. */
    suspend fun nativeServiceInventory(): NativeServiceInventory = withContext(Dispatchers.IO) {
        val host = activeRustHost()
            ?: return@withContext NativeServiceInventory(null, emptyList())
        val rows = try {
            NativeServiceInventoryReader.aggregated(host.serviceInventory())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            listOf(
                NativeServiceEntry(RuntimeExecutionAgent.CODEX, NativeServicePhase.UNKNOWN),
                NativeServiceEntry(RuntimeExecutionAgent.CLAUDE, NativeServicePhase.UNKNOWN),
                NativeServiceEntry(RuntimeExecutionAgent.AGY, NativeServicePhase.UNKNOWN),
                NativeServiceEntry(RuntimeExecutionAgent.OPENCODE, NativeServicePhase.UNKNOWN),
            )
        }
        if (isCurrentRustHost(host)) NativeServiceInventory(host.generation, rows)
        else NativeServiceInventory(null, emptyList())
    }

    fun rustHostAvailable(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && RustLocalBridge.packaged(context)

    fun initializeRustHost(context: Context) {
        RustClaudeRuntime.initialize(context)
        if (!rustHostAvailable(context)) return
        val app = context.applicationContext
        managerScope.launch {
            try {
                ensureRustHost(app)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Rust host startup failed", failure)
            }
        }
    }

    internal suspend fun ensureRustHost(context: Context): RustLocalBridge.Session = withContext(Dispatchers.IO) {
        rustHostLock.withLock {
            check(!rustHostPaused) { "Rust host was stopped. Start it from the connection settings." }
            startRustHostLocked(context)
        }
    }

    fun startRustHost(context: Context, restart: Boolean = false) {
        val app = context.applicationContext
        if (!rustHostAvailable(app)) return
        scheduleLocalOperation {
            val previousHost = rustHost
            val recovering = previousHost != null && (restart || (!previousHost.isAlive && !rustHostPaused))
            val retired = if (recovering || previousHost?.let { !it.isAlive && !it.processExited } == true) {
                shutdownSharedHost(captureRecoveryTargets = recovering)
            } else RetiredLocalServices()
            // The explicit public-host control is not an Agent startup command.
            // On restart, recover only the native services that belonged to the retired host.
            rustHostLock.withLock {
                rustHostPaused = false
                startRustHostLocked(app)
            }
            restoreLocalServices(app, retired)
        }
    }

    fun stopRustHost() {
        scheduleLocalOperation { shutdownSharedHost() }
    }

    private data class RetiredLocalServices(
        val hubs: Set<String> = emptySet(),
        val codex: Set<String> = emptySet(),
        val openCode: Set<String> = emptySet(),
        val dsh: Set<String> = emptySet()
    )

    /** Only used when the native owner can no longer supply its recovery set. */
    private fun projectedRecoveryTargets(host: RustLocalBridge.Session): RetiredLocalServices =
        RetiredLocalServices(
            hubInstances.values.filter {
                it.pending?.session === host ||
                    (it.binding?.session === host && it.status.phase in setOf(
                        AgyHubPreviewPhase.STARTING, AgyHubPreviewPhase.READY, AgyHubPreviewPhase.UNREACHABLE))
            }.mapTo(mutableSetOf()) { it.runtimeId },
            RustCodexRuntime.recoveryRuntimeIds(host),
            RustOpenCodeRuntime.recoveryRuntimeIds(host),
            DshLocalRuntime.recoveryRuntimeIds(host)
        )

    private suspend fun shutdownSharedHost(captureRecoveryTargets: Boolean = false): RetiredLocalServices = withContext(NonCancellable) {
        // Block new launches before asking the native owners to stop.
        val (stoppedHost, recovery) = rustHostLock.withLock {
            rustHostPaused = true
            val session = rustHost
            val recovery = if (captureRecoveryTargets && session != null) {
                val inventory = if (session.isAlive) runCatching {
                    session.serviceInventory().optJSONObject("recovery")
                }.onFailure { Log.w(TAG, "Native recovery inventory unavailable", it) }.getOrNull() else null
                // Read Android projections only when native recovery data is missing.
                val fallback by lazy(LazyThreadSafetyMode.NONE) { projectedRecoveryTargets(session) }
                if (inventory == null) fallback else RetiredLocalServices(
                    NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "agy") ?: fallback.hubs,
                    NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "codex") ?: fallback.codex,
                    NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "opencode") ?: fallback.openCode,
                    NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "dsh") ?: fallback.dsh
                )
            } else RetiredLocalServices()
            stopRustHostLocked()
            session to recovery
        }
        // These are Android projections, not additional native stop requests.
        // Do not hold the Host lock while acquiring an instance operation lock.
        val clean = _rustHostStatus.value is LocalServerStatus.Stopped
        coroutineScope {
            val codex = async { RustCodexRuntime.retireHostBindings(stoppedHost) }
            val openCode = async { RustOpenCodeRuntime.retireHostBindings(stoppedHost) }
            val dsh = async { DshLocalRuntime.retireHostBindings(stoppedHost) }
            hubInstances.values.toList().map { instance ->
                async {
                    instance.operation.withLock {
                        val binding = instance.binding
                        if (binding != null && binding.session !== stoppedHost && binding.session.isAlive) return@withLock
                        val wasBound = instance.port != null || binding != null || instance.pending != null
                        clearHubProjection(instance, releasePort = true,
                            phase = if (clean || !wasBound) AgyHubPreviewPhase.STOPPED else AgyHubPreviewPhase.FAILED,
                            error = if (!clean && wasBound) "Rust Host 退出时未确认清理结果" else null)
                    }
                }
            }.awaitAll()
            codex.await()
            openCode.await()
            dsh.await()
            recovery
        }
    }

    private fun stopRustHostLocked() {
        val session = rustHost
        if (session == null) {
            publishRustHostStatus(LocalServerStatus.Stopped())
            return
        }
        publishRustHostStatus(LocalServerStatus.Stopping)
        try {
            val clean = session.shutdown()
            check(session.processExited) { "Rust host process exit is not confirmed" }
            rustHost = null
            if (clean) {
                runCatching { RustClaudeRuntime.recordHostRetirement(session) }
                    .onFailure { Log.w(TAG, "Claude cleanup receipt unavailable", it) }
                publishRustHostStatus(LocalServerStatus.Stopped())
            } else {
                publishRustHostStatus(LocalServerStatus.Error("Rust host exited without a successful native cleanup result"))
            }
        } catch (failure: Exception) {
            // Retain the exact session so a retry cannot launch another owner.
            publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host shutdown failed"))
            throw failure
        }
    }

    private fun startRustHostLocked(context: Context, skipRecoveryRuntimeId: String? = null): RustLocalBridge.Session {
        check(rustHostAvailable(context)) { "Rust host is unavailable for this connection" }
        check(rustHost?.let { !it.isAlive && !it.processExited } != true) { "Previous Rust host has not exited; explicitly retry stop" }
        rustHost?.takeIf { it.isAlive }?.let {
            publishRustHostStatus(_rustHostStatus.value as? LocalServerStatus.Running ?: LocalServerStatus.Running())
            return it
        }
        // Keep the dead Host identity until its replacement exists. Recovery
        // also runs when an ordinary CLI request recreates the shared Host.
        val retired = rustHost?.takeIf { it.processExited }
        val recovery = retired?.let(::projectedRecoveryTargets) ?: RetiredLocalServices()
        publishRustHostStatus(LocalServerStatus.Starting)
        try {
            retired?.close()
            val session = RustLocalBridge.start(context.applicationContext)
            rustHost = session
            publishRustHostStatus(LocalServerStatus.Running())
            managerScope.launch {
                session.awaitExit()
                rustHostLock.withLock {
                    if (rustHost === session && session.processExited) {
                        publishRustHostStatus(LocalServerStatus.Error("Rust host exited unexpectedly"))
                    }
                }
            }
            if (retired != null) {
                restoreLocalServices(context.applicationContext, recovery, skipRecoveryRuntimeId)
            }
            return session
        } catch (failure: Exception) {
            runCatching { rustHost?.close() }
                .onFailure { failure.addSuppressed(it) }
            if (rustHost?.processExited != false) rustHost = retired
            publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host startup failed"))
            throw failure
        }
    }

    @Synchronized
    private fun scheduleLocalOperation(operation: suspend () -> Unit) {
        val previous = activeJob
        previous?.cancel()
        activeJob = managerScope.launch {
            previous?.join()
            operationLock.withLock {
                try {
                    operation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Local server operation failed", failure)
                    val error = LocalServerStatus.Error(failure.message ?: "本地服务操作失败")
                    if (_rustHostStatus.value !is LocalServerStatus.Running) publishRustHostStatus(error)
                    else if (!AuthPreferences.isRemoteEndpoint()) _status.value = error
                }
            }
        }
    }

    // Track whether auto-start has already run during the lifetime of this app process
    @Volatile private var hasInitialAutoStarted = false

    /**
     * Cancel UI-owned local startup work; service-owned native commands have explicit stop actions.
     */
    fun forceKillAll() {
        if (AuthPreferences.currentRemoteMode) {
            // Leaving the app must not stop the server: only drop the SSH connection and its forwards
            RuntimeBridgeHooks.remoteDisconnect()
            return
        }
        activeJob?.cancel()
        activeJob = null
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    @Synchronized
    fun resetAutoStartFlag() {
        hasInitialAutoStarted = false
    }

    @Synchronized
    fun autoStartOnAppLaunch(context: Context) {
        if (AuthPreferences.currentRemoteMode) {
            // The server is another machine managed over SSH: no local bootstrap needed
            if (hasInitialAutoStarted) return
            if (!ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) return
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteAutoStart(context)
            return
        }
        // Recover a failed/exited host on the next visible activity entry,
        // without restarting a deliberately stopped host or duplicating startup.
        if (hasInitialAutoStarted) {
            if (rustHostPaused || activeJob?.isActive == true) return
            if (activeRustHost() != null) {
                reconcileDeadLocalDaemons(context.applicationContext)
                return
            }
        }
        if (!RuntimeEnvironments.current(context).isInstalled) {
            Log.d(TAG, "[ServerManager] Bootstrap not installed yet, deferring auto-start until installation completes")
            return
        }
        if (!rustHostAvailable(context)) {
            Log.d(TAG, "[ServerManager] No packaged Rust host available")
            return
        }
        if (!ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) {
            // the server starts with the agent flags: wait for the first-launch agent choice
            Log.d(TAG, "[ServerManager] Agents not chosen yet, deferring auto-start until the choice is made")
            return
        }
        hasInitialAutoStarted = true
        startServer(context, forceRestart = false)
    }

    /** Environment installation does not own the public Rust host lifecycle. */
    fun onLocalEnvironmentReady(context: Context) {
        if (AuthPreferences.currentRemoteMode) return
        // Wait for the first Agent choice before starting the selected local services.
        if (rustHostAvailable(context) &&
            ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) {
            startServer(context, forceRestart = false)
        }
    }

    fun startServer(context: Context, forceRestart: Boolean = false) {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteStart(context, forceRestart)
            return
        }
        if (rustHostAvailable(context)) {
            hasInitialAutoStarted = true
        }
        scheduleLocalOperation {
            startLocalServices(context, forceRestart)
        }
    }

    private suspend fun startLocalServices(context: Context, forceRestart: Boolean) {
        check(rustHostAvailable(context)) { "Rust local bridge is unavailable in this APK" }
        val runtime = RuntimeEnvironments.current(context)
        startHostAndEnabledLocalServices(context.applicationContext, runtime, forceRestart)
        if (!localAgyEnabled(context)) managerScope.launch {
            // A disabled Agent must not delay another Agent's startup.
            stopAllAgyHubs { !localAgyEnabled(context) }
        }
    }

    private val networkObserverLock = Any()
    private var networkObserverManager: ConnectivityManager? = null
    private var networkObserverCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRefreshJob: Job? = null
    @Volatile
    private var lastNetworkSignature: LocalNetworkSignature? = null
    private const val NETWORK_REFRESH_DEBOUNCE_MS = 1_500L

    private fun ensureNetworkObserver(context: Context) {
        val app = context.applicationContext
        synchronized(networkObserverLock) {
            if (networkObserverCallback != null) return
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
            lastNetworkSignature = LocalNetworkSignature.capture(app)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleNetworkRefresh(app)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleNetworkRefresh(app)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleNetworkRefresh(app)
                override fun onLost(network: Network) = scheduleNetworkRefresh(app)
            }
            try {
                cm.registerDefaultNetworkCallback(callback)
                networkObserverManager = cm
                networkObserverCallback = callback
            } catch (failure: Exception) {
                Log.w(TAG, "[ServerManager] Default network observation unavailable", failure)
            }
        }
    }

    private fun stopNetworkObserver() {
        synchronized(networkObserverLock) {
            networkRefreshJob?.cancel()
            networkRefreshJob = null
            val callback = networkObserverCallback
            networkObserverCallback = null
            if (callback != null) {
                runCatching { networkObserverManager?.unregisterNetworkCallback(callback) }
            }
            networkObserverManager = null
            lastNetworkSignature = null
        }
    }

    private fun scheduleNetworkRefresh(app: Context) {
        synchronized(networkObserverLock) {
            networkRefreshJob?.cancel()
            networkRefreshJob = managerScope.launch {
                delay(NETWORK_REFRESH_DEBOUNCE_MS)
                val current = LocalNetworkSignature.capture(app) ?: return@launch
                val previous = lastNetworkSignature
                if (previous == null) {
                    lastNetworkSignature = current
                    return@launch
                }
                if (!LocalNetworkSignature.requiresDaemonRefresh(previous, current)) return@launch
                lastNetworkSignature = current
                refreshLocalServicesForNetworkChange(app)
            }
        }
    }

    /**
     * Restarts currently active local model daemons (AGY, Codex, OpenCode, DSH) when the
     * Android host switches network/proxy/VPN environments so child processes pick up fresh
     * proxy and DNS settings instead of hanging on stale launch-time environment variables.
     */
    private fun refreshLocalServicesForNetworkChange(app: Context) {
        if (AuthPreferences.isRemoteEndpoint() || rustHostPaused || activeJob?.isActive == true) return
        val host = activeRustHost() ?: return
        val targets = projectedRecoveryTargets(host)
        val dshRuntimes = targets.dsh.toMutableSet()
        val selectedRuntime = RuntimeEnvironments.current(app)
        if (selectedRuntime.isInstalled && selectedRuntime.supportsStdio &&
            (selectedRuntime is RuntimeEnvironment.Termux || selectedRuntime is RuntimeEnvironment.IndependentLinux) &&
            DshLocalRuntime.isAgentEnabled(app) && !DshLocalRuntime.usesRemoteEndpoint(app) &&
            !DshLocalRuntime.wasExplicitlyStopped()
        ) {
            val phase = DshLocalRuntime.status.value.phase
            if (phase == DshLocalRuntime.Phase.ERROR || phase == DshLocalRuntime.Phase.STOPPED) {
                dshRuntimes.add(selectedRuntime.id)
            }
        }
        val runtimeIds = targets.hubs + targets.codex + targets.openCode + dshRuntimes
        if (runtimeIds.isEmpty()) return
        for (id in runtimeIds) {
            val runtime = RuntimeEnvironments.byId(app, id) ?: continue
            val services = buildSet {
                if (id in targets.hubs) add(RuntimeExecutionAgent.AGY)
                if (id in targets.codex) add(RuntimeExecutionAgent.CODEX)
                if (id in targets.openCode) add(RuntimeExecutionAgent.OPENCODE)
                if (id in dshRuntimes) add(RuntimeExecutionAgent.DSH)
            }
            if (services.isEmpty()) continue
            Log.i(TAG, "[ServerManager] Network environment changed; restarting active local services in $id: $services")
            startEnabledLocalServices(app, runtime, restart = true, services = services, selectedOnly = false)
        }
    }

    /** Start the shared host and prepare enabled CLI launches concurrently.
     * Native admission still waits for the same authenticated host generation. */
    private suspend fun startHostAndEnabledLocalServices(
        app: Context, runtime: RuntimeEnvironment, restart: Boolean = false
    ) {
        ensureNetworkObserver(app)
        // Host startup runs on managerScope so a subsequent scheduleLocalOperation()
        // cancellation does not abort in-flight concurrent Agent warmups awaiting it.
        val host = managerScope.async(Dispatchers.IO) {
            rustHostLock.withLock {
                rustHostPaused = false
                startRustHostLocked(app, runtime.id)
            }
        }
        startEnabledLocalServices(app, runtime, restart, pendingHost = host)
        host.await()
    }

    /**
     * Re-warms enabled local daemons (currently DSH) that exited unexpectedly while the
     * shared Rust host remained alive (e.g. Android LMK or background process sweeps).
     */
    private fun reconcileDeadLocalDaemons(app: Context) {
        if (AuthPreferences.isRemoteEndpoint() || !ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) return
        val runtime = RuntimeEnvironments.current(app)
        if (!runtime.isInstalled || !runtime.supportsStdio) return
        if (runtime !is RuntimeEnvironment.Termux && runtime !is RuntimeEnvironment.IndependentLinux) return
        if (!DshLocalRuntime.isAgentEnabled(app) || DshLocalRuntime.usesRemoteEndpoint(app)) return
        if (DshLocalRuntime.wasExplicitlyStopped()) return
        val phase = DshLocalRuntime.status.value.phase
        if (DshLocalRuntime.currentSession() != null ||
            phase == DshLocalRuntime.Phase.STARTING ||
            phase == DshLocalRuntime.Phase.INSTALLING ||
            phase == DshLocalRuntime.Phase.RUNNING
        ) return
        managerScope.launch {
            try {
                DshLocalRuntime.prewarmIfInstalled(app, restart = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "DSH background recovery failed in ${runtime.id}", failure)
            }
        }
    }

    /** Restore only persistent services previously bound in each runtime. */
    private fun restoreLocalServices(app: Context, targets: RetiredLocalServices, skipRuntimeId: String? = null) {
        for (id in targets.hubs + targets.codex + targets.openCode + targets.dsh) {
            if (id == skipRuntimeId) continue
            val runtime = RuntimeEnvironments.byId(app, id) ?: continue
            val services = buildSet {
                if (id in targets.hubs) add(RuntimeExecutionAgent.AGY)
                if (id in targets.codex) add(RuntimeExecutionAgent.CODEX)
                if (id in targets.openCode) add(RuntimeExecutionAgent.OPENCODE)
                if (id in targets.dsh) add(RuntimeExecutionAgent.DSH)
            }
            startEnabledLocalServices(app, runtime, services = services, selectedOnly = false)
        }
    }

    /** Warm the selected environment's persistent services independently. Each
     * native runtime keeps its existing per-environment startup gate and binding.
     * Session-scoped CLIs (e.g. Claude) remain on demand. No downloads here. */
    private fun startEnabledLocalServices(app: Context, runtime: RuntimeEnvironment, restart: Boolean = false,
        services: Set<RuntimeExecutionAgent> = setOf(RuntimeExecutionAgent.AGY, RuntimeExecutionAgent.CODEX, RuntimeExecutionAgent.OPENCODE, RuntimeExecutionAgent.DSH),
        selectedOnly: Boolean = true, pendingHost: Deferred<RustLocalBridge.Session>? = null) {
        if (!runtime.isInstalled || AuthPreferences.isRemoteEndpoint() ||
            !ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) return
        val existingHost = activeRustHost()
        if (pendingHost == null && existingHost == null) return
        // Await the shared host only when admitting a prepared CLI launch.
        val warmupHost: suspend () -> RustLocalBridge.Session = {
            val host = pendingHost?.await() ?: checkNotNull(existingHost)
            if (rustHostPaused || !isCurrentRustHost(host) ||
                (selectedOnly && RuntimeEnvironments.current(app).id != runtime.id)) {
                throw CancellationException("CLI warmup scope changed")
            }
            host
        }
        val startingAgyHub = RuntimeExecutionAgent.AGY in services && supportsAgyHub(app, runtime)
        val supportsStdio = runtime.supportsStdio
        val startingCodex = supportsStdio && RuntimeExecutionAgent.CODEX in services &&
            RustCodexRuntime.managesLocal(app) && RustCodexRuntime.isAgentEnabled(app)
        val startingOpenCode = supportsStdio && RuntimeExecutionAgent.OPENCODE in services &&
            (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux) &&
            RustOpenCodeRuntime.isAgentEnabled(app)
        val startingDsh = supportsStdio && RuntimeExecutionAgent.DSH in services &&
            (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux) &&
            DshLocalRuntime.isAgentEnabled(app) &&
            !DshLocalRuntime.usesRemoteEndpoint(app)

        val focusedExec = when (ai.antigem.data.agent.AgentPreferences.lastFocusedAgentSync(app)) {
            ai.antigem.domain.model.AgentKind.AGY -> RuntimeExecutionAgent.AGY
            ai.antigem.domain.model.AgentKind.CODEX -> RuntimeExecutionAgent.CODEX
            ai.antigem.domain.model.AgentKind.OPENCODE -> RuntimeExecutionAgent.OPENCODE
            ai.antigem.domain.model.AgentKind.DSH -> RuntimeExecutionAgent.DSH
            else -> null
        }
        val defaultOrder = buildList {
            if (startingAgyHub) add(RuntimeExecutionAgent.AGY)
            if (startingDsh) add(RuntimeExecutionAgent.DSH)
            if (startingCodex) add(RuntimeExecutionAgent.CODEX)
            if (startingOpenCode) add(RuntimeExecutionAgent.OPENCODE)
        }
        // Start the last focused Agent immediately (0ms) so it gets clean CPU/IO on launch,
        // and stagger remaining enabled daemons by 1.5s each so switching Agents stays warm without reconnects.
        val ordered = if (focusedExec != null && focusedExec in defaultOrder) {
            listOf(focusedExec) + defaultOrder.filterNot { it == focusedExec }
        } else {
            defaultOrder
        }
        ordered.forEachIndexed { index, agent ->
            val delayMs = index * 1_500L
            when (agent) {
                RuntimeExecutionAgent.AGY -> {
                    if (delayMs == 0L) {
                        launchAgyHubStart(app, runtime.id, restart, warmupHost, runtime)
                    } else {
                        managerScope.launch {
                            delay(delayMs)
                            launchAgyHubStart(app, runtime.id, restart, warmupHost, runtime)
                        }
                    }
                }
                RuntimeExecutionAgent.CODEX -> {
                    managerScope.launch {
                        try {
                            if (delayMs > 0L) delay(delayMs)
                            RustCodexRuntime.bind(app, restart, runtime.id, warmupHost, runtime)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (missing: RustCodexRuntime.CliNotInstalled) {
                            Log.d(TAG, "Codex is not installed in ${runtime.id}")
                        } catch (failure: Exception) {
                            Log.w(TAG, "Codex startup failed in ${runtime.id}", failure)
                        }
                    }
                }
                RuntimeExecutionAgent.OPENCODE -> {
                    managerScope.launch {
                        try {
                            if (delayMs > 0L) delay(delayMs)
                            RustOpenCodeRuntime.bind(app, restart, runtime.id, warmupHost, runtime)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Log.w(TAG, "OpenCode startup failed in ${runtime.id}", failure)
                        }
                    }
                }
                RuntimeExecutionAgent.DSH -> {
                    managerScope.launch {
                        try {
                            if (delayMs > 0L) delay(delayMs)
                            DshLocalRuntime.prewarmIfInstalled(app, restart = restart, hostProvider = warmupHost)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Log.w(TAG, "DSH prewarm failed in ${runtime.id}", failure)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    /** Reuse a prewarmed Hub or start it on demand when needed. */
    fun ensureAgyHubStarted(context: Context, runtimeId: String = RuntimeEnvironments.current(context).id,
        restart: Boolean = false): Job? = launchAgyHubStart(context, runtimeId, restart)

    private fun launchAgyHubStart(context: Context, runtimeId: String, restart: Boolean,
        warmupHost: (suspend () -> RustLocalBridge.Session)? = null,
        preparedRuntime: RuntimeEnvironment? = null): Job? {
        if (!localAgyEnabled(context) || !rustHostAvailable(context)) return null
        val app = context.applicationContext
        return managerScope.launch {
            try {
                val instance = hubInstance(runtimeId)
                instance.operation.withLock {
                    if (activeRustHost() != null) warmupHost?.invoke()
                    if (!localAgyEnabled(app) || (warmupHost == null && rustHostPaused)) return@withLock
                    val runtime = preparedRuntime ?: RuntimeEnvironments.byId(app, runtimeId) ?: return@withLock
                    selectHub(app, runtimeId)
                    if (!restart && recoverPendingHub(instance)) {
                        warmupHost?.invoke()
                        return@withLock
                    }
                    val current = instance.binding
                    if (!restart && current?.session?.isAlive == true) {
                        if (instance.observer?.isActive == true && instance.status.phase in setOf(
                                AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING, AgyHubPreviewPhase.UNREACHABLE
                            )) {
                            warmupHost?.invoke()
                            return@withLock
                        }
                        // An ended observer does not imply that the CLI exited.
                        // Reattach only to the original generation; an explicit
                        // restart is still required if its state cannot be read.
                        val native = current.status()
                        if (native.optString("phase") == "starting") {
                            warmupHost?.invoke()
                            publishAgyHubPreview(AgyHubPreviewPhase.STARTING, current, instance = instance,
                                observation = native)
                            observeAgyHubPreview(current)
                            return@withLock
                        }
                    }
                    if (supportsAgyHub(app, runtime)) restartStandaloneHubLocked(app, runtime, restart, warmupHost)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "[ServerManager] On-demand AGY Hub startup failed", failure)
            }
        }
    }

    fun stopServer() {
        if (AuthPreferences.currentRemoteMode) {
            RuntimeBridgeHooks.remoteStop()
            return
        }
        scheduleLocalOperation { shutdownSharedHost() }
    }

    /** Select the default for future executions; existing handles keep their runtime. */
    suspend fun applyLocalRuntimeSelection(context: Context, apply: suspend () -> Unit) {
        check(!AuthPreferences.currentRemoteMode)
        val app = context.applicationContext
        val previousRuntimeId = runCatching { RuntimeEnvironments.current(app).id }.getOrNull()
        apply()
        val runtime = RuntimeEnvironments.current(app)
        if (previousRuntimeId != null && previousRuntimeId != runtime.id) {
            releaseEnvironment(previousRuntimeId)
        }
        selectHub(app, runtime.id)
        if (runtime.isInstalled && rustHostAvailable(app)) startServer(app)
    }

    suspend fun leaveLocalRuntime(context: Context, apply: suspend () -> Unit) {
        check(!AuthPreferences.currentRemoteMode)
        activeJob?.cancelAndJoin()
        val app = context.applicationContext
        val previousRuntime = RuntimeEnvironments.current(app).identity
        operationLock.withLock {
            check(!AuthPreferences.currentRemoteMode)
            hasInitialAutoStarted = true
            apply()
        }
        // Remote mode releases the former local Agent bindings asynchronously.
        managerScope.launch {
            if (AuthPreferences.currentRemoteMode) {
                runCatching { stopAllAgyHubs { AuthPreferences.currentRemoteMode } }
                    .onFailure { Log.w(TAG, "AGY Hub cleanup for previous runtime failed", it) }
            }
        }
        managerScope.launch { RustCodexRuntime.onRuntimeChanged(previousRuntime) }
        managerScope.launch { RustOpenCodeRuntime.onRuntimeChanged(previousRuntime) }
        managerScope.launch { RustClaudeRuntime.onRuntimeChanged(previousRuntime) }
    }

    /** Local Hub always uses the Rust owner; only remote endpoints use legacy RPC. */
    fun agyHubSelectionAvailable(context: Context): Boolean =
        supportsAgyHub(context, RuntimeEnvironments.current(context))

    private fun supportsAgyHub(context: Context, runtime: RuntimeEnvironment): Boolean =
        localAgyEnabled(context) && rustHostAvailable(context) && runtime.isInstalled &&
            (runtime is RuntimeEnvironment.Termux ||
                runtime is RuntimeEnvironment.IndependentLinux && runtime.supportsStdio && runtime.distro.libc == RuntimeLibc.GLIBC)

    /** The shared host owns daemon lifecycles, not the environment settings.
     * Retire existing bindings for one environment without stopping the host. */
    internal suspend fun releaseEnvironment(runtimeId: String) = supervisorScope {
        if (localHostForCleanup() == null) return@supervisorScope
        listOf<suspend () -> Unit>(
            { RustOpenCodeRuntime.stopForRuntime(runtimeId) },
            { RustCodexRuntime.stopForRuntime(runtimeId) },
            { RustClaudeRuntime.stopForRuntime(runtimeId) },
            { stopSelectedAgyHub(runtimeId) },
            { DshLocalRuntime.stop(runtimeId) },
            { RustPaseoRuntime.stopForRuntime(runtimeId) },
        ).forEach { release ->
            launch {
                try { release() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { Log.w(TAG, "Environment daemon release failed: $runtimeId", failure) }
            }
        }
    }

    suspend fun restartSelectedAgyHub(context: Context, targetRuntime: RuntimeEnvironment? = null) = withContext(Dispatchers.IO) {
        val runtime = targetRuntime ?: RuntimeEnvironments.current(context)
        val instance = hubInstance(runtime.id)
        instance.operation.withLock { restartStandaloneHubLocked(context, runtime) }
    }

    suspend fun stopSelectedAgyHub(runtimeId: String? = null) = withContext(Dispatchers.IO) {
        val instance = if (runtimeId == null) foregroundHub else hubInstance(runtimeId)
        instance.operation.withLock { stopLocalAgyHubLocked(instance) }
    }

    /** Reattach a lost bind response without submitting a new execution. */
    private fun recoverPendingHub(instance: HubInstance): Boolean {
        val pending = instance.pending ?: return false
        if (pending.session.isAlive) {
            val status = pending.session.agyHubBinding(pending.plan)
            if (status.optBoolean("bound")) {
                val native = pending.session.agyHubBindResult(status)
                val binding = RustAgyHubRuntime.Binding(pending.session, native.generation, pending.plan, native)
                instance.binding?.plan?.takeIf { it !== binding.plan }?.let { previous ->
                    runCatching { previous.finishFromRecord() }
                        .onFailure { Log.w(TAG, "Previous Hub receipt unavailable", it) }
                }
                instance.pending = null
                instance.binding = binding
                instance.port = binding.port
                publishAgyHubPreview(AgyHubPreviewPhase.STARTING, binding, instance = instance)
                observeAgyHubPreview(binding)
                return true
            }
            // A failed restart may have left the previous generation intact.
            // Let the ordinary binding path reuse it instead of blocking on
            // an unused pending execution record.
            val previous = instance.binding
            check(status.optString("phase") != "starting" ||
                (previous?.session === pending.session && previous.generation == status.optLong("generation"))) {
                "AGY Hub 已有其他运行实例，请显式重启"
            }
        } else if (!pending.session.processExited) {
            error("AGY Hub 所属 Rust Host 正在退出")
        }
        runCatching { pending.plan.finishFromRecord() }
            .onFailure { Log.w(TAG, "Pending Hub receipt unavailable", it) }
        instance.pending = null
        return false
    }

    private suspend fun restartStandaloneHubLocked(context: Context, runtime: RuntimeEnvironment,
        restart: Boolean = true, warmupHost: (suspend () -> RustLocalBridge.Session)? = null) {
        val instance = hubInstance(runtime.id)
        check(warmupHost != null || !rustHostPaused) { "Rust host is stopped" }
        selectHub(context, runtime.id)
        try {
            withContext(NonCancellable) {
                check(localAgyEnabled(context)) { "Local AGY is not enabled" }
                val previousPlans = listOfNotNull(instance.binding?.plan, instance.pending?.plan).distinct()
                val uri = java.net.URI(AuthPreferences.currentHubUrl)
                check(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") && uri.port in 1..65535)
                val launchStart = android.os.SystemClock.elapsedRealtime()
                agyHubContext = context.applicationContext
                fun projectStarting() {
                    instance.launchElapsedMs = launchStart
                    instance.boundElapsedMs = 0L
                    instance.startupMetrics = null
                    publishAgyHubPreview(AgyHubPreviewPhase.STARTING, instance = instance)
                }
                if (warmupHost == null) projectStarting()
                // Public host startup is independent of resolving the target
                // CLI and preparing its environment (including the DNS service).
                // Overlap the two cold paths without admitting a CLI before both finish.
                val pendingHost = if (warmupHost != null) null else async(Dispatchers.IO) {
                    runCatching { ensureRustHost(context) }
                }
                val cliName = RustAgyHubRuntime.cliName(context, runtime)
                val plan = RustAgyHubRuntime.plan(context, runtime, cliName, uri.port)
                val hostWaitStart = android.os.SystemClock.elapsedRealtime()
                val prepareMs = hostWaitStart - launchStart
                val host = try {
                    warmupHost?.invoke() ?: checkNotNull(pendingHost).await().getOrThrow()
                } catch (failure: Throwable) {
                    plan.abandon()
                    throw failure
                }
                val bindStart = android.os.SystemClock.elapsedRealtime()
                val hostWaitMs = bindStart - hostWaitStart
                RustAgyHubRuntime.bind(host, plan, restart = restart) {
                    if (warmupHost != null) projectStarting()
                    instance.pending = PendingHubBind(host, plan)
                }.also { binding ->
                    // Native admission already reaped the replaced process. The old
                    // receipt can be consumed independently of the new RPC connection.
                    instance.boundElapsedMs = android.os.SystemClock.elapsedRealtime()
                    instance.pending = null
                    instance.port = binding.port
                    val bindTotalMs = instance.boundElapsedMs - bindStart
                    instance.startupMetrics = AgyHubStartupMetrics(
                        cliResolveMs = prepareMs,
                        imagePrepareMs = binding.bindMetrics.imagePrepareMs,
                        imageCacheHit = binding.bindMetrics.imageCacheHit,
                        coreHandshakeMs = binding.bindMetrics.coreHandshakeMs,
                        bindTotalMs = bindTotalMs,
                        hostWaitMs = hostWaitMs,
                    )
                    instance.binding = binding
                    Log.i(
                        TAG,
                        "[AgyHubTiming] bound runtime=${plan.runtimeLabel} exec=${plan.executor} " +
                            "cli=${plan.cliPath} cliResolveMs=$prepareMs " +
                            "imagePrepMs=${binding.bindMetrics.imagePrepareMs}(cache=${binding.bindMetrics.imageCacheHit}) " +
                            "hostWaitMs=$hostWaitMs handshakeMs=${binding.bindMetrics.coreHandshakeMs} bindMs=$bindTotalMs"
                    )
                    observeAgyHubPreview(binding)
                    if (previousPlans.isNotEmpty()) managerScope.launch {
                        previousPlans.forEach { old ->
                            runCatching { old.finishFromRecord() }
                                .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A lost bind response can leave a Rust-owned instance. Keep the
            // projection until its owner reports the result.
            Log.w(TAG, "Rust Hub startup failed", failure)
            publishAgyHubPreview(AgyHubPreviewPhase.FAILED, error = failure.message ?: failure.javaClass.simpleName, instance = instance)
            throw failure
        }
    }

    /** Subscribe to the Rust-owned AGY Hub watch WebSocket stream; explicit restart handles failures. */
    private fun observeAgyHubPreview(initial: RustAgyHubRuntime.Binding) {
        val instance = checkNotNull(hubInstances[initial.plan.runtime.id])
        instance.observer?.cancel()
        instance.observer = managerScope.launch {
            while (isActive && instance.binding === initial) {
                var closeReason: String? = null
                val terminated = try {
                    initial.observations().firstOrNull { status ->
                        if (!isActive || instance.binding !== initial) return@firstOrNull true
                        val probeFailure = status.optString("probeError").takeIf { !status.isNull("probeError") && it.isNotBlank() }
                            ?: status.optString("error").takeIf { !status.isNull("error") && it.isNotBlank() }
                        val terminal = when (status.optString("phase")) {
                            "failed" -> AgyHubPreviewPhase.FAILED
                            "stopped", "exited" -> AgyHubPreviewPhase.EXITED
                            else -> null
                        }
                        var rpcFailure: String? = null
                        val rpc = if (terminal == null) try {
                            initial.verifyRpc(observation = status)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            rpcFailure = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                            null
                        } else null
                        val cliFailure = if (terminal != null) when (status.optString("diagnostic")) {
                            "Loader" -> "动态加载器或共享库不可用"
                            "ExecutableFormat" -> "可执行文件格式或 ABI 不兼容"
                            "PermissionDenied" -> "文件或进程访问被拒绝"
                            "PortOccupied" -> "监听端口已被占用"
                            "Dns" -> "DNS 域名解析失败"
                            "Tls" -> "TLS 证书验证失败"
                            "NetworkUnreachable" -> "网络不可达"
                            "MissingFile" -> "运行所需文件不存在"
                            "StorageFull" -> "存储空间不足"
                            "ReadOnly" -> "文件系统只读"
                            "Panic", "Fatal", "Signal" -> "CLI 发生致命错误"
                            else -> null
                        } else null
                        val observedError = (cliFailure ?: rpcFailure ?: probeFailure)?.let { reason ->
                            if (terminal == null) reason else {
                                val recent = status.optJSONArray("recentDiagnostics")
                                val codes = if (recent == null) emptyList() else
                                    (0 until recent.length()).map { recent.optString(it) }.filter { it.isNotBlank() }
                                if (codes.isEmpty()) reason else
                                    "$reason · CLI 诊断：${codes.joinToString(" → ")}（输出 ${status.optLong("outputLines")} 行）"
                            }
                        }
                        instance.operation.withLock {
                            if (instance.binding !== initial) return@firstOrNull true
                            if (terminal != null) {
                                // The UI must receive the native exit even when
                                // reading its durable cleanup receipt fails.
                                runCatching { initial.plan.finishFromRecord() }
                                    .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                                publishAgyHubPreview(terminal, initial, error = observedError, instance = instance, observation = status)
                            } else if (rpc != null) {
                                if (instance.startupMetrics?.totalMs == null) {
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    val totalMs = (now - instance.launchElapsedMs).coerceAtLeast(0L)
                                    instance.startupMetrics = instance.startupMetrics?.let { m ->
                                        m.copy(readyMs = (now - instance.boundElapsedMs).coerceAtLeast(0L), totalMs = totalMs)
                                    }?.also { m ->
                                        Log.i(TAG, "[AgyHubTiming] ready runtime=${initial.plan.runtimeLabel} totalMs=${m.totalMs} readyMs=${m.readyMs}")
                                    }
                                }
                                publishAgyHubPreview(AgyHubPreviewPhase.READY, initial, rpc, instance = instance, observation = status)
                            } else if (status.optString("healthPhase") != "recovering" || instance.rpc == null) {
                                // The native owner determines startup and RPC recovery phases.
                                val phase = if (status.optString("healthPhase") == "starting")
                                    AgyHubPreviewPhase.STARTING else AgyHubPreviewPhase.UNREACHABLE
                                publishAgyHubPreview(phase, initial, error = observedError, instance = instance, observation = status)
                            }
                        }
                        terminal != null
                    } != null
                } catch (failure: java.io.IOException) {
                    closeReason = failure.message
                    false
                }
                if (terminated) break
                instance.operation.withLock {
                    if (instance.binding !== initial) return@launch
                    if (!initial.session.isAlive) {
                        // During explicit shutdown the supervisor may still be
                        // publishing its receipt. Host retirement consumes it.
                        if (initial.session.processExited) {
                            runCatching { initial.plan.finishFromRecord() }
                                .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                        }
                        publishAgyHubPreview(AgyHubPreviewPhase.FAILED, initial,
                            error = closeReason, instance = instance)
                        return@launch
                    }
                    // Losing the observer is not proof of CLI exit. Keep the last
                    // native binding for active tasks while reconnecting the watch.
                    val phase = if (instance.status.phase == AgyHubPreviewPhase.STARTING)
                        AgyHubPreviewPhase.STARTING else AgyHubPreviewPhase.UNREACHABLE
                    publishAgyHubPreview(phase, initial, instance.rpc,
                        error = closeReason ?: "AGY 状态连接已断开，正在重新连接", instance = instance)
                }
                delay(1_000L)
            }
        }
    }

    /** Requires the previous generation to have completed Runtime cleanup.
     * Rust compares the source digest during image preparation when recovering
     * the same binary. */
    private fun recoverAgyHubPreviewLocked(
        context: Context, previous: RustAgyHubRuntime.Binding, unchangedBinary: Boolean,
        instance: HubInstance = foregroundHub
    ): RustAgyHubRuntime.Binding {
        check(instance.port == previous.port &&
            previous.selectionMatches(context) && isCurrentRustHost(previous.session))
        val runtime = previous.plan.environment
        val plan = RustAgyHubRuntime.plan(context, runtime,
            RustAgyHubRuntime.cliName(context, runtime), previous.port)
        val expectedDigest = if (unchangedBinary) previous.bindMetrics.sourceSha256 else ""
        return RustAgyHubRuntime.bind(previous.session, plan, expectedDigest) {
            instance.pending = PendingHubBind(previous.session, plan)
        }.also {
            instance.pending = null
            instance.binding = it
            instance.port = it.port
            publishAgyHubPreview(AgyHubPreviewPhase.STARTING, it, instance = instance)
        }
    }

    private suspend fun stopAgyHubPreviewLocked(instance: HubInstance = foregroundHub, releasePort: Boolean = false) {
        val binding = instance.binding
        val pending = instance.pending
        val host = pending?.session ?: binding?.session ?: rustHost
        val finalObservation = when {
            pending == null && binding != null && binding.session.isAlive -> binding.stop()
            host?.isAlive == true -> host.stopAgyHub(instance.runtimeId)
            else -> {
                // Retire the projection of a dead host, not a live CLI.
                // Runtime Core retains responsibility for its execution lease.
                check(host?.processExited != false) {
                    "AGY Hub 所属 Rust Host 尚未退出"
                }
                null
            }
        }
        clearHubProjection(instance, releasePort = releasePort, observation = finalObservation)
    }

    private fun clearHubProjection(instance: HubInstance, releasePort: Boolean,
        phase: AgyHubPreviewPhase = AgyHubPreviewPhase.STOPPED, error: String? = null,
        observation: JSONObject? = null) {
        instance.observer?.cancel()
        instance.observer = null
        listOfNotNull(instance.binding?.plan, instance.pending?.plan).distinct().forEach { plan ->
            runCatching { plan.finishFromRecord() }
                .onFailure { failure -> Log.w(TAG, "Hub execution receipt unavailable", failure) }
        }
        instance.pending = null
        instance.binding = null
        if (releasePort) instance.port = null
        publishAgyHubPreview(phase, instance = instance, error = error, observation = observation)
    }

    private suspend fun stopLocalAgyHubLocked(instance: HubInstance = foregroundHub) {
        try {
            stopAgyHubPreviewLocked(instance, releasePort = true)
        } catch (failure: Exception) {
            publishAgyHubPreview(
                AgyHubPreviewPhase.FAILED,
                instance.binding,
                error = failure.message ?: failure.javaClass.simpleName, instance = instance
            )
            throw failure
        }
    }

    private suspend fun stopAllAgyHubs(shouldStop: () -> Boolean = { true }) = coroutineScope {
        if (!shouldStop()) return@coroutineScope
        // Drain admitted Android launch work, then stop the entire native owner
        // set, including a Hub for which Android never received a binding.
        val previous = hubInstances.values.toList().map { instance ->
            async {
                instance.operation.withLock {
                    instance to Triple(instance.binding, instance.pending, instance.port)
                }
            }
        }.awaitAll()
        if (!shouldStop()) return@coroutineScope
        val host = rustHost
        if (host?.isAlive == true) {
            host.call("/api/local/agy/hub/stop-all", JSONObject(), timeoutSeconds = 90)
        } else {
            check(host?.processExited != false) { "AGY Hub 所属 Rust Host 尚未退出" }
        }
        previous.map { (instance, projection) ->
            async {
                instance.operation.withLock {
                    if (Triple(instance.binding, instance.pending, instance.port) == projection) {
                        clearHubProjection(instance, releasePort = true)
                    }
                }
            }
        }.awaitAll()
        Unit
    }

    /** Caller owns the AGY idle-session gate. An explicit install may activate
     * AGY when the current environment supports it and the user enabled AGY. */
    suspend fun applySelectedAgyRelease(context: Context, origin: RuntimeEnvironmentIdentity,
        startIfStopped: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val instance = hubInstance(origin.id)
            instance.operation.withLock {
                val runtime = RuntimeEnvironments.current(context)
                check(!AuthPreferences.isRemoteEndpoint() && runtime.identity == origin) {
                    "运行环境已切换，请重新检查"
                }
                selectHub(context, origin.id)
                val selected = instance.binding
                if (selected != null && selected.plan.runtime != origin) return@withLock false
                if (!localAgyEnabled(context) || (selected == null && !startIfStopped &&
                    instance.status.phase != AgyHubPreviewPhase.FAILED)) return@withLock false
                if (runtime is RuntimeEnvironment.Termux) {
                    val configured = AuthPreferences.getInstance(context).getAgyBinaryPathSync().trim()
                    if (configured.isNotEmpty() && configured != AuthPreferences.DEFAULT_AGY_BINARY_PATH && configured != "agy")
                        return@withLock false
                }
                val envAgy = SharedTools.installedEnvironment(context, origin.id)?.let {
                    SharedTools.inspectEnvironmentCli(context, it, "agy")
                }
                check(envAgy?.installed == true && envAgy.compatible) { "当前环境未安装兼容的 AGY CLI，请先从软件仓库导入" }
                val version = envAgy.version
                if (version != null && selected?.plan?.componentVersion == version &&
                    instance.status.phase in setOf(AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING))
                    return@withLock false
                check(!RuntimeBridgeHooks.agyTasksRunning(origin.id)) { "请先结束正在运行的 AGY 任务" }
                restartStandaloneHubLocked(context, runtime)
                true
            }
        }

    /**
     * Stops the server and ends its terminal session for good (the app restarts next, e.g. after the agent
     * selection changed): nothing of the old server may keep running.
     */
    suspend fun stopServerCompletely() {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteStopCompletely()
            return
        }
        hasInitialAutoStarted = true
        stopNetworkObserver()
        activeJob?.cancelAndJoin()
        operationLock.withLock {
            shutdownSharedHost()
        }
    }

    fun restartServer(context: Context) {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteRestart(context)
            return
        }
        hasInitialAutoStarted = true
        scheduleLocalOperation {
            startLocalServices(context, forceRestart = true)
        }
    }
}
