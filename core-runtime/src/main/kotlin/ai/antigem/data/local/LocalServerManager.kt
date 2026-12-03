package ai.antigem.data.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.channels.Channel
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
    private val legacyCleanupDispatched = java.util.concurrent.atomic.AtomicBoolean(false)
    // The UI projects one foreground Hub; native execution belongs to its runtime.
    private class PendingHubBind(val session: RustLocalBridge.Session, val plan: RustAgyHubRuntime.Plan)

    private class HubInstance(val runtimeId: String) {
        val operation = Mutex()
        @Volatile var port: Int? = null
        @Volatile var binding: RustAgyHubRuntime.Binding? = null
        @Volatile var pending: PendingHubBind? = null
        var observer: Job? = null
        var launchElapsedMs: Long = 0L
        var startupMetrics: AgyHubStartupMetrics? = null
        @Volatile var rpc: AgyHubRpcBinding? = null
        var observedAccount: String? = null
        @Volatile var accountRevision = 0L
        @Volatile var status = AgyHubPreviewStatus(runtimeId = runtimeId)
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
        return rpc.takeIf { ownsAgyHub() && ownsRustHostProcess(current.session) &&
            rpc.hostGeneration == current.session.generation && rpc.generation == current.generation &&
            rpc.port == current.port &&
            rpc.framedHeader == AuthPreferences.currentFramedHeader }
    }

    fun isCurrentAgyHubRpcBinding(value: AgyHubRpcBinding): Boolean {
        val current = currentAgyHubRpcBinding(value.runtimeId) ?: return false
        return current.hostGeneration == value.hostGeneration && current.generation == value.generation &&
            current.port == value.port && current.framedHeader == value.framedHeader && current.csrf == value.csrf
    }

    fun agyHubAccountRevision(runtimeId: String): Long = hubInstances[runtimeId]?.accountRevision ?: -1L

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
        if (prior != null) return prior == owner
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
            check(prior == rpc.runtimeId || prior == CLOUD_CASCADE) {
                "AGY 会话所属运行环境无法确认或未连接，请切回原环境并刷新会话。"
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

    class AgyHubLoginAttempt internal constructor(
        internal val rpc: AgyHubRpcBinding, internal val attempt: Long,
    ) {
        val runtimeId: String get() = rpc.runtimeId
    }

    suspend fun beginAgyHubLogin(expected: AgyHubRpcBinding? = null): AgyHubLoginAttempt = withContext(Dispatchers.IO) {
        val instance = if (expected == null) foregroundHub else checkNotNull(hubInstances[expected.runtimeId])
        instance.operation.withLock {
            val rpc = checkNotNull(currentAgyHubRpcBinding(instance.runtimeId)) { "Rust Hub RPC not verified" }
            check(expected == null || isCurrentAgyHubRpcBinding(expected)) { "Hub login binding changed" }
            val binding = checkNotNull(instance.binding)
            val attempt = binding.session.agyHubRequest(rpc.runtimeId, "begin-login", rpc.generation).getLong("attempt")
            check(attempt > 0 && isCurrentAgyHubRpcBinding(rpc))
            AgyHubLoginAttempt(rpc, attempt)
        }
    }

    suspend fun pollAgyHubLogin(attempt: AgyHubLoginAttempt): String? = withContext(Dispatchers.IO) {
        // The native request waits for output; never hold the shared Hub lock while waiting.
        check(isCurrentAgyHubRpcBinding(attempt.rpc)) { "Hub login binding changed" }
        val binding = checkNotNull(hubInstances[attempt.runtimeId]?.binding)
        binding.session.agyHubLoginUrl(attempt.runtimeId, attempt.rpc.generation, attempt.attempt).also {
            check(isCurrentAgyHubRpcBinding(attempt.rpc))
        }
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
                check(ownsAgyHub() && previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                checkNotNull(previous.verifyRpc()) { "Rust Hub RPC is not ready" }
                val runtime = previous.plan.environment
                val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                    LinuxEnvironmentLease.use(context, it.distro)
                }
                try {
                    val home = when (runtime) {
                        is RuntimeEnvironment.IndependentLinux -> File(
                            LinuxEnvironmentManager.rootfs(context, runtime.distro), runtime.homePath.removePrefix("/"))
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
                check(ownsAgyHub() && previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                val rpc = checkNotNull(previous.verifyRpc()) { "AGY 原生登录状态尚未确认" }
                publishAgyHubPreview(AgyHubPreviewPhase.READY, previous, rpc, instance = instance)
                fun request(prepare: Boolean = false) =
                    previous.session.agyHubAccounts(previous.generation, action, body, rpc, prepare)
                if (action !in setOf("switch", "clear")) {
                    return@withLock request().also {
                        check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
                        if (action == "state" && it.optBoolean("success")) {
                            val current = it.optJSONObject("current") ?: JSONObject()
                            val email = current.optString("email").trim().lowercase(java.util.Locale.ROOT)
                            val digest = sha256Email(email)
                            // A local file does not establish that AGY actually uses it.
                            val nativeLoggedIn = rpc.loggedIn
                            if (nativeLoggedIn != null && (nativeLoggedIn != current.optBoolean("signedIn") ||
                                (nativeLoggedIn && (email.isEmpty() || rpc.accountIdentity != digest)))) {
                                it.put("supported", false)
                                current.put("signedIn", nativeLoggedIn).put("saved", false)
                                current.remove("email")
                                current.put("error", "原生认证与本地账户文件不一致")
                            }
                        }
                    }
                }
                val preflight = request(prepare = true)
                if (!preflight.optBoolean("success")) return@withLock preflight
                val current = preflight.optJSONObject("current")
                if (action == "switch" && current?.optBoolean("signedIn") == true &&
                    current.optString("email").equals(body.optString("email"), ignoreCase = true)) {
                    val accounts = preflight.optJSONArray("accounts")
                    if (accounts != null && (0 until accounts.length()).any { index ->
                            accounts.optJSONObject(index)?.let {
                                it.optBoolean("active") && it.optString("email").equals(body.optString("email"), true)
                            } == true
                        }) return@withLock preflight
                }
                if (action == "clear" && rpc.loggedIn == false && current?.optBoolean("signedIn") != true)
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
                                while (true) {
                                    val observed = runCatching { resumed.verifyRpc() }.getOrNull()
                                    if (observed != null && (if (expected == null) observed.loggedIn == false
                                            else observed.loggedIn == true && observed.accountIdentity == expected)) {
                                        publishAgyHubPreview(AgyHubPreviewPhase.READY, resumed, observed, instance = instance)
                                        return@withTimeoutOrNull observed
                                    }
                                    delay(500L)
                                }
                                @Suppress("UNREACHABLE_CODE")
                                null
                            }
                            if (verified == null) {
                                return@withContext JSONObject().put("success", false)
                                    .put("error", "账户文件已更新，但原生登录尚未确认；请检查登录状态")
                            }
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
        instance.rpc = rpc
        // Unknown auth (loggedIn == null) is not evidence of an account switch.
        val identity = when (rpc?.loggedIn) {
            true -> rpc.accountIdentity
            false -> "signed-out"
            null -> null
        }
        if (identity != null && instance.observedAccount != identity) {
            instance.observedAccount = identity
            instance.accountRevision++
        }
        if (instance.port == null) instance.observedAccount = null
        val preservedError = when (phase) {
            AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STOPPED -> null
            AgyHubPreviewPhase.STARTING -> error?.takeIf { it.isNotBlank() }
            else -> error?.takeIf { it.isNotBlank() } ?: instance.status.error
        }
        val activeBinding = binding ?: instance.binding
        val plan = activeBinding?.plan
        instance.status = AgyHubPreviewStatus(
            phase = phase,
            generation = activeBinding?.generation,
            loggedIn = rpc?.loggedIn,
            selected = instance.port != null || instance.pending != null || phase == AgyHubPreviewPhase.STARTING,
            port = instance.port,
            hostGeneration = activeBinding?.session?.generation,
            accountRevision = instance.accountRevision,
            componentVersion = plan?.componentVersion,
            lsVersion = activeBinding?.lsVersion.takeIf { rpc != null },
            error = preservedError,
            runtimeId = instance.runtimeId,
            runtimeLabel = plan?.runtimeLabel,
            executor = plan?.executor?.takeIf { it.isNotBlank() },
            cliPath = plan?.cliPath?.takeIf { it.isNotBlank() },
            startupMetrics = instance.startupMetrics,
            startedAtMs = observation?.optLong("startedAtMs")?.takeIf { it > 0 }
                ?: instance.status.startedAtMs.takeIf { (activeBinding != null && instance.status.generation == activeBinding.generation) || phase == AgyHubPreviewPhase.STOPPED },
            exitedAtMs = observation?.optLong("exitedAtMs")?.takeIf { it > 0 }
                ?: instance.status.exitedAtMs.takeIf { (activeBinding != null && instance.status.generation == activeBinding.generation) || phase == AgyHubPreviewPhase.STOPPED },
            exitCode = observation?.takeUnless { it.isNull("exitCode") }?.optInt("exitCode")
                ?: instance.status.exitCode.takeIf { (activeBinding != null && instance.status.generation == activeBinding.generation) || phase == AgyHubPreviewPhase.STOPPED },
        )
        synchronized(hubProjectionLock) {
            _agyHubStatuses.value = _agyHubStatuses.value + (instance.runtimeId to instance.status)
            if (foregroundHub === instance) _agyHubPreviewStatus.value = instance.status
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
        return if (session == null || session !== rustHost || !session.isAlive || AuthPreferences.isRemoteEndpoint())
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

    // Explicit local retirement also works after the UI selects remote mode.
    internal fun localHostForCleanup(): RustLocalBridge.Session? = rustHost?.takeIf { it.isAlive }

    internal fun isActiveRustHost(session: RustLocalBridge.Session): Boolean = isCurrentRustHost(session)

    /** Query only the existing authenticated host. Do not invoke ensureRustHost,
     * acquire the launch lock, or touch native session streams. */
    suspend fun nativeServiceInventory(): NativeServiceInventory = withContext(Dispatchers.IO) {
        val host = rustHost?.takeIf(::isCurrentRustHost)
            ?: return@withContext NativeServiceInventory(null, emptyList())
        val rows = try {
            NativeServiceInventoryReader.aggregated(host.readInventory("/api/local/services/inventory"))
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
        managerScope.launch {
            operationLock.withLock {
                try {
                    val previousHost = rustHost
                    val recovering = restart || (previousHost?.isAlive != true && !rustHostPaused)
                    val retired = if (recovering || rustHost?.let { !it.isAlive && !it.processExited } == true) {
                        shutdownSharedHost(captureRecoveryTargets = recovering)
                    } else RetiredLocalServices()
                    rustHostLock.withLock {
                        rustHostPaused = false
                        startRustHostLocked(app)
                    }
                    val selected = RuntimeEnvironments.current(app)
                    startEnabledLocalServices(app, selected)
                    restoreLocalServices(app, retired.hubs, retired.codex, retired.openCode, selected.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Rust host could not start", failure)
                    if (_rustHostStatus.value !is LocalServerStatus.Running) {
                        publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host startup failed"))
                    }
                }
            }
        }
    }

    fun stopRustHost() {
        managerScope.launch {
            operationLock.withLock {
                try {
                    shutdownSharedHost()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Rust host could not stop", failure)
                    publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host shutdown failed"))
                }
            }
        }
    }

    private data class RetiredLocalServices(
        val hubs: Set<String> = emptySet(),
        val codex: Set<String> = emptySet(),
        val openCode: Set<String> = emptySet()
    )

    private suspend fun shutdownSharedHost(captureRecoveryTargets: Boolean = false): RetiredLocalServices = withContext(NonCancellable) {
        // Block new launches before asking the native owners to stop.
        val (stoppedHost, inventory) = rustHostLock.withLock {
            rustHostPaused = true
            val session = rustHost
            val inventory = if (captureRecoveryTargets && session?.isAlive == true) {
                runCatching {
                    NativeServiceInventoryReader.aggregated(session.readInventory("/api/local/services/inventory"))
                }.onFailure { Log.w(TAG, "Native recovery inventory unavailable", it) }.getOrNull()
            } else null
            stopRustHostLocked()
            session to inventory
        }
        // These are Android projections, not additional native stop requests.
        // Do not hold the Host lock while acquiring an instance operation lock.
        val clean = _rustHostStatus.value is LocalServerStatus.Stopped
        coroutineScope {
            val codex = async { RustCodexRuntime.retireHostBindings(stoppedHost) }
            val openCode = async { RustOpenCodeRuntime.retireHostBindings(stoppedHost) }
            val hubs = hubInstances.values.toList().map { instance ->
                async {
                    instance.operation.withLock {
                        val binding = instance.binding
                        if (binding != null && binding.session !== stoppedHost && binding.session.isAlive) return@withLock null
                        val wasBound = instance.port != null || binding != null || instance.pending != null
                        clearHubProjection(instance, releasePort = true,
                            phase = if (clean || !wasBound) AgyHubPreviewPhase.STOPPED else AgyHubPreviewPhase.FAILED,
                            error = if (!clean && wasBound) "Rust Host 退出时未确认清理结果" else null)
                        instance.runtimeId.takeIf { wasBound }
                    }
                }
            }.awaitAll().filterNotNull().toSet()
            val codexIds = codex.await()
            val openCodeIds = openCode.await()
            if (!captureRecoveryTargets) RetiredLocalServices()
            else if (inventory == null) RetiredLocalServices(hubs, codexIds, openCodeIds)
            else RetiredLocalServices(
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, RuntimeExecutionAgent.AGY, hubs),
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, RuntimeExecutionAgent.CODEX, codexIds),
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, RuntimeExecutionAgent.OPENCODE, openCodeIds)
            )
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
        val hubRuntimes = if (retired != null) hubInstances.values
            .filter { (it.port != null || it.pending != null) &&
                (it.pending?.session ?: it.binding?.session ?: retired) === retired }
            .mapTo(mutableSetOf()) { it.runtimeId } else emptySet()
        val codexRuntimes = retired?.let { RustCodexRuntime.recoveryRuntimeIds(it) }.orEmpty()
        val openCodeRuntimes = retired?.let { RustOpenCodeRuntime.recoveryRuntimeIds(it) }.orEmpty()
        publishRustHostStatus(LocalServerStatus.Starting)
        try {
            retired?.close()
            val session = RustLocalBridge.startHost(context.applicationContext)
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
                restoreLocalServices(context.applicationContext, hubRuntimes, codexRuntimes, openCodeRuntimes,
                    skipRecoveryRuntimeId)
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
                    _status.value = LocalServerStatus.Error(failure.message ?: "本地服务操作失败")
                }
            }
        }
    }

    // Track whether auto-start has already run during the lifetime of this app process
    private var hasInitialAutoStarted = false

    private fun compatibilityPortFree(port: Int): Boolean {
        // Bind, rather than infer absence from a failed HTTP request.
        return try {
            java.net.ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(java.net.InetSocketAddress("127.0.0.1", port))
            }
            // IPv6 loopback may be unavailable on a device. If available,
            // an occupied IPv6 endpoint must also reject standalone admission.
            val loopback6 = java.net.InetAddress.getByName("::1")
            val ipv6 = java.net.NetworkInterface.getByInetAddress(loopback6)
            if (ipv6 != null) java.net.ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(java.net.InetSocketAddress(loopback6, port))
            }
            true
        } catch (_: Exception) { false }
    }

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
        if (hasInitialAutoStarted) {
            Log.d(
                TAG,
                "[ServerManager] Initial auto-start already executed for this process, skipping autoStartOnAppLaunch"
            )
            return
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
            startServerSafely(context, forceRestart)
        }
    }

    private suspend fun startServerSafely(context: Context, forceRestart: Boolean) {
        try {
            check(rustHostAvailable(context)) { "Rust local bridge is unavailable in this APK" }
            val runtime = RuntimeEnvironments.current(context)
            // Use the same selected environment for recovery exclusion and warmup.
            rustHostLock.withLock {
                rustHostPaused = false
                startRustHostLocked(context.applicationContext, runtime.id)
            }
            // One-shot async cleanup of retired legacy Go binaries so startup never blocks.
            if (legacyCleanupDispatched.compareAndSet(false, true)) {
                val app = context.applicationContext
                managerScope.launch {
                    if (runtime is RuntimeEnvironment.Termux && TermuxBridgeAssets.packagedBridgeAbsent(app)) {
                        runCatching {
                            val port = java.net.URI(AuthPreferences.currentBridgeHttpUrl).port
                            if (port in 1..65535 && !compatibilityPortFree(port)) {
                                LegacyBridgeRetirement.stopUntrackedTermux(
                                    app, runtime, AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                                )
                            }
                            TermuxBridgeAssets.retireVerifiedUnpackedBridge(app)
                        }.onFailure { Log.w(TAG, "Legacy Termux Bridge retirement deferred", it) }
                    } else if (runtime is RuntimeEnvironment.Ubuntu && runtime.install != null) {
                        runCatching { ai.antigem.data.local.chroot.ChrootManager.stopBridge(app, runtime.install) }
                    }
                }
            }
            try {
                // Only disabling AGY releases all of its environment instances.
                if (!localAgyEnabled(context)) {
                    stopAllAgyHubs { !localAgyEnabled(context) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (hubFailure: Exception) {
                Log.w(TAG, "[ServerManager] AGY Hub operation failed (Rust host remains online)", hubFailure)
            }
            startEnabledLocalServices(context.applicationContext, runtime, forceRestart)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Log.e(TAG, "[ServerManager] Could not start the bridge", failure)
            _status.value = LocalServerStatus.Error(failure.message ?: "桥接服务启动失败")
        }
    }

    /** Restore only persistent services previously bound in each runtime. */
    private fun restoreLocalServices(app: Context, hubRuntimes: Set<String>,
        codexRuntimes: Set<String>, openCodeRuntimes: Set<String>, skipRuntimeId: String? = null) {
        for (id in hubRuntimes + codexRuntimes + openCodeRuntimes) {
            if (id == skipRuntimeId) continue
            val runtime = RuntimeEnvironments.byId(app, id) ?: continue
            val services = buildSet {
                if (id in hubRuntimes) add(RuntimeExecutionAgent.AGY)
                if (id in codexRuntimes) add(RuntimeExecutionAgent.CODEX)
                if (id in openCodeRuntimes) add(RuntimeExecutionAgent.OPENCODE)
            }
            startEnabledLocalServices(app, runtime, services = services, selectedOnly = false)
        }
    }

    /** Warm the selected environment's persistent services independently. Each
     * native runtime keeps its existing per-environment startup gate and binding.
     * Session-scoped CLIs (e.g. Claude) remain on demand. No downloads here. */
    private fun startEnabledLocalServices(app: Context, runtime: RuntimeEnvironment, restart: Boolean = false,
        services: Set<RuntimeExecutionAgent> = setOf(RuntimeExecutionAgent.AGY, RuntimeExecutionAgent.CODEX, RuntimeExecutionAgent.OPENCODE),
        selectedOnly: Boolean = true) {
        if (!runtime.isInstalled || AuthPreferences.isRemoteEndpoint() ||
            !ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) return
        val host = activeRustHost() ?: return
        // Recheck after waiting for the instance lock and preparing the native launch.
        val warmupHost = {
            if (rustHostPaused || !isCurrentRustHost(host) ||
                (selectedOnly && RuntimeEnvironments.current(app).id != runtime.id)) {
                throw CancellationException("CLI warmup scope changed")
            }
            host
        }
        if (RuntimeExecutionAgent.AGY in services && supportsAgyHub(app, runtime)) {
            launchAgyHubStart(app, runtime.id, restart, warmupHost)
        }
        if (!runtime.supportsStdio) return
        if (RuntimeExecutionAgent.CODEX in services && RustCodexRuntime.managesLocal(app) && RustCodexRuntime.isAgentEnabled(app)) {
            managerScope.launch {
                try {
                    RustCodexRuntime.bind(app, restart, runtime.id, warmupHost)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (missing: RustCodexRuntime.CliNotInstalled) {
                    Log.d(TAG, "Codex is not installed in ${runtime.id}")
                } catch (failure: Exception) {
                    Log.w(TAG, "Codex startup failed in ${runtime.id}", failure)
                }
            }
        }
        if (RuntimeExecutionAgent.OPENCODE in services &&
            (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux) &&
            RustOpenCodeRuntime.isAgentEnabled(app)) {
            managerScope.launch {
                try {
                    RustOpenCodeRuntime.bind(app, restart, runtime.id, warmupHost)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "OpenCode startup failed in ${runtime.id}", failure)
                }
            }
        }
    }

    /** Reuse a prewarmed Hub or start it on demand when needed. */
    fun ensureAgyHubStarted(context: Context, runtimeId: String = RuntimeEnvironments.current(context).id,
        restart: Boolean = false): Job? = launchAgyHubStart(context, runtimeId, restart)

    private fun launchAgyHubStart(context: Context, runtimeId: String, restart: Boolean,
        warmupHost: (() -> RustLocalBridge.Session)? = null): Job? {
        if (!localAgyEnabled(context) || !rustHostAvailable(context)) return null
        val app = context.applicationContext
        return managerScope.launch {
            try {
                val instance = hubInstance(runtimeId)
                instance.operation.withLock {
                    warmupHost?.invoke()
                    if (!localAgyEnabled(app) || rustHostPaused) return@withLock
                    val runtime = RuntimeEnvironments.byId(app, runtimeId) ?: return@withLock
                    selectHub(app, runtimeId)
                    if (!restart && recoverPendingHub(instance)) return@withLock
                    val current = instance.binding
                    if (!restart && current?.session?.isAlive == true) {
                        if (instance.observer?.isActive == true && instance.status.phase in setOf(
                                AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING, AgyHubPreviewPhase.UNREACHABLE
                            )) return@withLock
                        // An ended observer does not imply that the CLI exited.
                        // Reattach only to the original generation; an explicit
                        // restart is still required if its state cannot be read.
                        val native = current.status()
                        if (native.optString("phase") == "starting") {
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
        scheduleLocalOperation {
            try {
                stopNativeServicesLocked()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Local native services could not stop", failure)
                _status.value = LocalServerStatus.Error(failure.message ?: "Native service shutdown failed")
            }
        }
    }

    /** Explicit full stop, not a Hub-only selection update. */
    private suspend fun stopNativeServicesLocked() {
        shutdownSharedHost()
    }

    /** Select the default for future executions; existing handles keep their runtime. */
    suspend fun applyLocalRuntimeSelection(context: Context, apply: suspend () -> Unit) {
        check(!AuthPreferences.currentRemoteMode)
        apply()
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app)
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

    private fun agyHubPreferences(context: Context) =
        context.getSharedPreferences("agy_hub_runtime", Context.MODE_PRIVATE)

    suspend fun restartSelectedAgyHub(context: Context, targetRuntime: RuntimeEnvironment? = null) = withContext(Dispatchers.IO) {
        val runtime = targetRuntime ?: RuntimeEnvironments.current(context)
        val instance = hubInstance(runtime.id)
        instance.operation.withLock { restartStandaloneHubLocked(context, runtime) }
    }

    suspend fun stopSelectedAgyHub(runtimeId: String? = null) = withContext(Dispatchers.IO) {
        val instance = if (runtimeId == null) foregroundHub else hubInstance(runtimeId)
        instance.operation.withLock { stopLocalAgyHubLocked(instance) }
    }

    /** No compatibility bridge is started or required to bind a local Hub. */
    /** Reattach a lost bind response without submitting a new execution. */
    private fun recoverPendingHub(instance: HubInstance): Boolean {
        val pending = instance.pending ?: return false
        if (pending.session.isAlive) {
            val binding = RustAgyHubRuntime.recoverBinding(pending.session, pending.plan)
            if (binding != null) {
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
            val status = pending.session.agyHubStatus(instance.runtimeId)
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
        restart: Boolean = true, warmupHost: (() -> RustLocalBridge.Session)? = null) {
        val instance = hubInstance(runtime.id)
        check(!rustHostPaused) { "Rust host is stopped" }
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
                val host = try {
                    warmupHost?.invoke() ?: checkNotNull(pendingHost).await().getOrThrow()
                } catch (failure: Throwable) {
                    plan.abandon()
                    throw failure
                }
                val bindStart = android.os.SystemClock.elapsedRealtime()
                RustAgyHubRuntime.bind(host, plan, restart = restart) {
                    if (warmupHost != null) projectStarting()
                    instance.pending = PendingHubBind(host, plan)
                }.also { binding ->
                    // Native admission has retired any replaced process. Consume
                    // its original execution receipt before replacing the projection.
                    previousPlans.forEach { old ->
                        runCatching { old.finishFromRecord() }
                            .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                    }
                    instance.pending = null
                    instance.port = binding.port
                    val bindTotalMs = android.os.SystemClock.elapsedRealtime() - bindStart
                    instance.startupMetrics = AgyHubStartupMetrics(
                        cliResolveMs = plan.cliResolveMs,
                        imagePrepareMs = binding.bindMetrics.imagePrepareMs,
                        imageCacheHit = binding.bindMetrics.imageCacheHit,
                        coreHandshakeMs = binding.bindMetrics.coreHandshakeMs,
                        bindTotalMs = bindTotalMs,
                    )
                    instance.binding = binding
                    if (RuntimeEnvironments.current(context).id == runtime.id) {
                        agyHubPreferences(context).edit().putString("runtime_id", runtime.id).apply()
                    }
                    Log.i(
                        TAG,
                        "[AgyHubTiming] bound runtime=${plan.runtimeLabel} exec=${plan.executor} " +
                            "cli=${plan.cliPath} cliResolveMs=${plan.cliResolveMs} " +
                            "imagePrepMs=${binding.bindMetrics.imagePrepareMs}(cache=${binding.bindMetrics.imageCacheHit}) " +
                            "handshakeMs=${binding.bindMetrics.coreHandshakeMs} bindMs=$bindTotalMs"
                    )
                    observeAgyHubPreview(binding)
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
            val deadline = android.os.SystemClock.elapsedRealtime() + 45_000L
            var ready = false
            var failedProbes = 0
            while (isActive && instance.binding === initial) {
                val updates = Channel<JSONObject>(Channel.CONFLATED)
                var closeReason: String? = null
                val socket = initial.watch(
                    onObservation = { updates.trySend(it) },
                    onClosed = { reason ->
                        closeReason = reason
                        // Closing the channel retains the final native observation.
                        updates.close()
                    }
                )
                var terminated = false
                try {
                    for (status in updates) {
                        if (!isActive || instance.binding !== initial) {
                            terminated = true
                            break
                        }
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
                            if (instance.binding !== initial) return@launch
                            if (terminal != null) {
                                // The UI must receive the native exit even when
                                // reading its durable cleanup receipt fails.
                                runCatching { initial.plan.finishFromRecord() }
                                    .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                                publishAgyHubPreview(terminal, initial, error = observedError, instance = instance, observation = status)
                            } else if (rpc != null) {
                                failedProbes = 0
                                if (!ready) {
                                    val totalMs = (android.os.SystemClock.elapsedRealtime() - instance.launchElapsedMs).coerceAtLeast(0L)
                                    instance.startupMetrics = instance.startupMetrics?.let { m ->
                                        m.copy(readyMs = (totalMs - m.cliResolveMs - m.digestMs - m.bindTotalMs).coerceAtLeast(0L), totalMs = totalMs)
                                    }
                                    ready = true
                                }
                                publishAgyHubPreview(AgyHubPreviewPhase.READY, initial, rpc, instance = instance, observation = status)
                            } else {
                                failedProbes++
                                val previous = instance.rpc
                                val sameNative = previous != null &&
                                    status.optString("csrfCandidate") == previous.csrf &&
                                    initial.selectionMatches(checkNotNull(agyHubContext))
                                if (!ready || !sameNative || failedProbes >= 3) {
                                    val phase = if (ready || android.os.SystemClock.elapsedRealtime() >= deadline)
                                        AgyHubPreviewPhase.UNREACHABLE else AgyHubPreviewPhase.STARTING
                                    publishAgyHubPreview(phase, initial, error = observedError, instance = instance)
                                }
                            }
                        }
                        if (terminal != null) {
                            terminated = true
                            break
                        }
                    }
                } finally {
                    socket.close(1000, null)
                    updates.close()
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
                    val phase = if (ready || android.os.SystemClock.elapsedRealtime() >= deadline)
                        AgyHubPreviewPhase.UNREACHABLE else AgyHubPreviewPhase.STARTING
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
        activeJob?.cancelAndJoin()
        operationLock.withLock {
            stopNativeServicesLocked()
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
            startServerSafely(context, forceRestart = true)
        }
    }
}
