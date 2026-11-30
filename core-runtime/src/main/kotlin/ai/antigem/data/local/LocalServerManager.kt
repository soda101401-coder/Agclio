package ai.antigem.data.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ai.antigem.data.preferences.AuthPreferences
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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

    private val _serverSession = MutableStateFlow<LocalPtySession?>(null)
    val serverSession: StateFlow<LocalPtySession?> = _serverSession.asStateFlow()

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var exitObserverJob: Job? = null
    @Volatile private var activeJob: Job? = null
    private val operationLock = Mutex()
    private val rustHostLock = Mutex()
    @Volatile private var rustHost: RustLocalBridge.Session? = null
    private var rustHostPaused = false
    // Guarded by operationLock. Uncertain handoff keeps Go Hub suppressed.
    @Volatile private var agyHubPreviewPort: Int? = null
    private var agyHubContext: Context? = null
    @Volatile private var agyHubPreviewBinding: RustAgyHubRuntime.Binding? = null
    private var agyHubPreviewObserver: Job? = null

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
    )

    // Secret-bearing class deliberately has no generated toString.
    class AgyHubRpcBinding internal constructor(
        val hostGeneration: String, val generation: Long, val port: Int,
        val framedHeader: String, val csrf: String, val loggedIn: Boolean,
        internal val accountIdentity: String?,
    )

    @Volatile private var agyHubRpcBinding: AgyHubRpcBinding? = null
    private var observedAccount: String? = null
    private var accountRevision = 0L

    fun ownsAgyHub(): Boolean = !AuthPreferences.isRemoteEndpoint()

    private fun localAgyEnabled(context: Context): Boolean = ownsAgyHub() &&
        ai.antigem.domain.model.AgentKind.AGY in ai.antigem.data.agent.AgentPreferences.enabledSync(context)

    fun currentAgyHubRpcBinding(): AgyHubRpcBinding? {
        val rpc = agyHubRpcBinding ?: return null
        val current = agyHubPreviewBinding ?: return null
        val uri = runCatching { java.net.URI(AuthPreferences.currentHubUrl) }.getOrNull() ?: return null
        return rpc.takeIf { ownsAgyHub() && isCurrentRustHost(current.session) &&
            rpc.hostGeneration == current.session.generation && rpc.generation == current.generation &&
            rpc.port == agyHubPreviewPort && uri.scheme == "http" &&
            uri.host in setOf("127.0.0.1", "localhost") && uri.port == rpc.port &&
            rpc.framedHeader == AuthPreferences.currentFramedHeader }
    }

    fun isCurrentAgyHubRpcBinding(value: AgyHubRpcBinding): Boolean {
        val current = currentAgyHubRpcBinding() ?: return false
        return current.hostGeneration == value.hostGeneration && current.generation == value.generation &&
            current.port == value.port && current.framedHeader == value.framedHeader && current.csrf == value.csrf
    }

    class AgyHubLoginAttempt internal constructor(
        internal val rpc: AgyHubRpcBinding, internal val attempt: Long,
    )

    suspend fun beginAgyHubLogin(): AgyHubLoginAttempt = withContext(Dispatchers.IO) {
        operationLock.withLock {
            val rpc = checkNotNull(currentAgyHubRpcBinding()) { "Rust Hub RPC not verified" }
            val binding = checkNotNull(agyHubPreviewBinding)
            val attempt = binding.session.agyHubRequest("begin-login", rpc.generation).getLong("attempt")
            check(attempt > 0 && isCurrentAgyHubRpcBinding(rpc))
            AgyHubLoginAttempt(rpc, attempt)
        }
    }

    suspend fun pollAgyHubLogin(attempt: AgyHubLoginAttempt): String? = withContext(Dispatchers.IO) {
        operationLock.withLock {
            check(isCurrentAgyHubRpcBinding(attempt.rpc)) { "Hub login binding changed" }
            val binding = checkNotNull(agyHubPreviewBinding)
            binding.session.agyHubLoginUrl(attempt.rpc.generation, attempt.attempt).also {
                check(isCurrentAgyHubRpcBinding(attempt.rpc))
            }
        }
    }

    /**
     * Native archive compatibility uses the same stopped owner, generation and
     * Linux lease as account replacement. Never read a live SQLite/WAL snapshot
     * or modify the native store while the managed Hub is running.
     */
    suspend fun <T> withStoppedAgyHubStore(isBusy: () -> Boolean, operation: (File) -> T): T =
        withContext(Dispatchers.IO) {
            operationLock.withLock {
                check(!isBusy()) { "AGY is running a task; stop it before using a native archive" }
                val context = checkNotNull(agyHubContext) { "Rust Hub is not ready" }
                val previous = checkNotNull(agyHubPreviewBinding) { "Rust Hub is not ready" }
                check(ownsAgyHub() && previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                checkNotNull(previous.verifyRpc()) { "Rust Hub RPC is not ready" }
                val runtime = RuntimeEnvironments.current(context)
                val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                    LinuxEnvironmentLease.use(context, it.distro)
                }
                try {
                    val home = when (runtime) {
                        is RuntimeEnvironment.Termux -> File(runtime.homePath).canonicalFile
                        is RuntimeEnvironment.IndependentLinux -> File(
                            LinuxEnvironmentManager.rootfs(context, runtime.distro), "root")
                        else -> error("Unsupported native AGY storage")
                    }
                    check(!isBusy()) { "AGY is running a task" }
                    withContext(NonCancellable) {
                        stopAgyHubPreviewLocked()
                        val result = runCatching {
                            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                            check(!isBusy()) { "AGY is running a task" }
                            try {
                                previous.session.agyHubRequest("reserve-store", previous.generation)
                                check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                                operation(home)
                            } finally {
                                // Release even after a lost reservation response.
                                // If release cannot be confirmed, the Rust host
                                // refuses another bind while the reservation remains.
                                previous.session.agyHubRequest("release-store", previous.generation)
                            }
                        }
                        // Always attempt to rebind once, never repeat an archive mutation.
                        val resumed = try {
                            recoverAgyHubPreviewLocked(context, previous, unchangedBinary = true)
                        } catch (failure: Exception) {
                            publishAgyHubPreview(AgyHubPreviewPhase.FAILED)
                            if (result.isFailure) failure.addSuppressed(result.exceptionOrNull()!!)
                            throw IllegalStateException(
                                if (result.isSuccess) "Archive operation completed; Rust Hub restart failed"
                                else "Archive operation and Rust Hub restart failed", failure)
                        }
                        observeAgyHubPreview(context, resumed)
                        result.getOrThrow()
                    }
                } finally {
                    lease?.close()
                }
            }
        }

    /**
     * Local file-store compatibility only. No credentials cross the bridge.
     * Switch/clear are one serialized stop -> change -> rebind transaction.
     * An uncertain failure is never retried as a Go account operation.
     */
    suspend fun agyHubAccounts(action: String, body: JSONObject = JSONObject()): JSONObject =
        withContext(Dispatchers.IO) {
            operationLock.withLock {
                require(action in setOf("state", "save", "switch", "clear", "delete"))
                val context = checkNotNull(agyHubContext)
                val previous = checkNotNull(agyHubPreviewBinding)
                check(ownsAgyHub() && previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                val rpc = checkNotNull(previous.verifyRpc()) { "AGY 原生登录状态尚未确认" }
                publishAgyHubPreview(AgyHubPreviewPhase.READY, previous, rpc)
                fun request(prepare: Boolean = false) =
                    previous.session.agyHubAccounts(previous.generation, action, body, rpc, prepare)
                if (action !in setOf("switch", "clear")) {
                    return@withLock request().also {
                        check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
                        if (action == "state" && it.optBoolean("success")) {
                            val current = it.optJSONObject("current") ?: JSONObject()
                            val email = current.optString("email").trim().lowercase(java.util.Locale.ROOT)
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(email.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
                            // A local file does not establish that AGY actually uses it.
                            if (rpc.loggedIn != current.optBoolean("signedIn") ||
                                (rpc.loggedIn && (email.isEmpty() || rpc.accountIdentity != digest))) {
                                it.put("supported", false)
                                current.put("signedIn", rpc.loggedIn).put("saved", false)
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
                if (action == "clear" && !rpc.loggedIn && current?.optBoolean("signedIn") != true)
                    return@withLock preflight

                withContext(NonCancellable) {
                    // Hold the existing guest lease across stop/rebind, so the
                    // environment cannot be removed during account replacement.
                    val runtime = RuntimeEnvironments.current(context)
                    val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                        LinuxEnvironmentLease.use(context, it.distro)
                    }
                    try {
                        stopAgyHubPreviewLocked()
                        val result = runCatching {
                            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                            request()
                        }
                        // Even if preflight changed or a reply was lost, resume
                        // the same Hub once; do not repeat the account mutation.
                        val resumed = try {
                            recoverAgyHubPreviewLocked(context, previous, unchangedBinary = true)
                        } catch (failure: Exception) {
                            publishAgyHubPreview(AgyHubPreviewPhase.FAILED)
                            throw failure
                        }
                        try {
                            val changed = result.getOrThrow()
                            if (!changed.optBoolean("success")) return@withContext changed
                            val expected = if (action == "switch") {
                                java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(body.optString("email").trim().lowercase(java.util.Locale.ROOT).toByteArray())
                                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                            } else null
                            // A successful file update is not successful sign-in.
                            val verified = withTimeoutOrNull(30_000L) {
                                while (true) {
                                    val observed = runCatching { resumed.verifyRpc() }.getOrNull()
                                    if (observed != null && (if (expected == null) !observed.loggedIn
                                            else observed.loggedIn && observed.accountIdentity == expected)) {
                                        publishAgyHubPreview(AgyHubPreviewPhase.READY, resumed, observed)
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
                            observeAgyHubPreview(context, resumed)
                        }
                    } finally {
                        lease?.close()
                    }
                }
            }
        }

    private fun publishAgyHubPreview(phase: AgyHubPreviewPhase, binding: RustAgyHubRuntime.Binding? = null,
                                     rpc: AgyHubRpcBinding? = null) {
        agyHubRpcBinding = rpc
        // Unknown identity is not evidence of an account switch. Logout and
        // positively identified accounts are the only identity observations.
        val identity = rpc?.let { if (it.loggedIn) it.accountIdentity else "signed-out" }
        if (identity != null && observedAccount != identity) {
            observedAccount = identity
            accountRevision++
        }
        if (agyHubPreviewPort == null) observedAccount = null
        _agyHubPreviewStatus.value = AgyHubPreviewStatus(phase, binding?.generation, rpc?.loggedIn,
            agyHubPreviewPort != null, agyHubPreviewPort, binding?.session?.generation, accountRevision,
            binding?.plan?.componentVersion, binding?.lsVersion.takeIf { rpc != null })
    }
    private val _agyHubPreviewStatus = MutableStateFlow(AgyHubPreviewStatus())
    val agyHubPreviewStatus: StateFlow<AgyHubPreviewStatus> = _agyHubPreviewStatus.asStateFlow()

    // Host ownership is independent of the selected guest and Agent. Existing
    // legacy status remains separate until its remaining callers are migrated.
    private val _rustHostStatus = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val rustHostStatus: StateFlow<LocalServerStatus> = _rustHostStatus.asStateFlow()

    // A successful request from a retired host is not proof of the current connection.
    internal fun isCurrentRustHost(session: RustLocalBridge.Session): Boolean =
        rustHost === session && session.isAlive && !AuthPreferences.isRemoteEndpoint() &&
            _rustHostStatus.value is LocalServerStatus.Running

    /** Public host state is independent of any Agent or legacy Go/SSH connection.
     * Generation changes only on a new authenticated host launch. */
    data class RustHostConnection(
        val generation: String?,
        val status: LocalServerStatus,
        val capabilities: List<String>
    )

    fun rustHostConnection(): RustHostConnection {
        val session = rustHost
        val status = _rustHostStatus.value
        return if (session == null || session !== rustHost || !session.isAlive || AuthPreferences.isRemoteEndpoint())
            RustHostConnection(null, if (status is LocalServerStatus.Running) LocalServerStatus.Idle else status, emptyList())
        else RustHostConnection(session.generation, status, session.capabilities.toList())
    }

    /** Query only the existing authenticated host. Do not invoke ensureRustHost,
     * acquire the launch lock, or touch native session streams. */
    suspend fun nativeServiceInventory(): NativeServiceInventory = withContext(Dispatchers.IO) {
        val host = rustHost?.takeIf(::isCurrentRustHost)
            ?: return@withContext NativeServiceInventory(null, emptyList())
        val capabilities = host.capabilities
        val rows = coroutineScope {
            val codex = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.CODEX,
                    "codex-dynamic-binding" in capabilities) {
                    NativeServiceInventoryReader.codex(host.readInventory("/api/codex/status"))
                }
            }
            val claude = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.CLAUDE,
                    "claude-stream-preview" in capabilities) {
                    NativeServiceInventoryReader.claude(host.readInventory("/api/local/claude/inventory"))
                }
            }
            val hub = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.AGY,
                    "agy-hub-preview" in capabilities) {
                    NativeServiceInventoryReader.hub(host.readInventory("/api/local/agy/hub/status"))
                }
            }
            codex.await() + claude.await() + hub.await()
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
                    val rebindHub = agyHubPreviewPort != null &&
                        (restart || rustHost?.isAlive != true)
                    // The Hub owns a child of this host. Confirm its retirement
                    // before closing the host; never clear an uncertain owner.
                    if (rebindHub) stopLocalAgyHubLocked()
                    rustHostLock.withLock {
                        if (restart || rustHost?.let { !it.isAlive && !it.processExited } == true) {
                            rustHostPaused = true
                            stopRustHostLocked()
                        }
                        rustHostPaused = false
                        startRustHostLocked(app)
                    }
                    if (rebindHub && localAgyEnabled(app)) beginAgyHubLocked(app)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Rust host could not start", failure)
                    if (_rustHostStatus.value !is LocalServerStatus.Running || agyHubPreviewPort == null) {
                        _rustHostStatus.value = LocalServerStatus.Error(failure.message ?: "Rust host startup failed")
                    }
                }
            }
        }
    }

    fun stopRustHost() {
        managerScope.launch {
            operationLock.withLock {
                try {
                    stopLocalAgyHubLocked()
                    rustHostLock.withLock {
                        rustHostPaused = true
                        stopRustHostLocked()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Rust host could not stop", failure)
                    _rustHostStatus.value = LocalServerStatus.Error(failure.message ?: "Rust host shutdown failed")
                }
            }
        }
    }

    private fun stopRustHostLocked() {
        val session = rustHost
        if (session == null) {
            _rustHostStatus.value = LocalServerStatus.Stopped()
            return
        }
        _rustHostStatus.value = LocalServerStatus.Stopping
        try {
            runCatching { RustClaudeRuntime.confirmHostRetirement(session) }
                .onFailure { Log.w(TAG, "Claude cleanup receipt unavailable", it) }
            session.close()
            check(session.processExited) { "Rust host process exit is not confirmed" }
            rustHost = null
            _rustHostStatus.value = LocalServerStatus.Stopped()
        } catch (failure: Exception) {
            // Retain the exact session so a retry cannot launch another owner.
            _rustHostStatus.value = LocalServerStatus.Error(failure.message ?: "Rust host shutdown failed")
            throw failure
        }
    }

    private fun startRustHostLocked(context: Context): RustLocalBridge.Session {
        check(rustHostAvailable(context)) { "Rust host is unavailable for this connection" }
        check(rustHost?.let { !it.isAlive && !it.processExited } != true) { "Previous Rust host has not exited; explicitly retry stop" }
        rustHost?.takeIf { it.isAlive }?.let { existing ->
            if (_rustHostStatus.value is LocalServerStatus.Running) return existing
            // A temporarily unresponsive live host may own active Agent trees.
            // Only an explicit restart is allowed to retire it.
            val healthy = runCatching { existing.healthy() }.getOrDefault(false)
            if (healthy) {
                _rustHostStatus.value = LocalServerStatus.Running()
                return existing
            }
            _rustHostStatus.value = LocalServerStatus.Error("Rust host is alive but not responding; retry or explicitly restart")
            error("Rust host is alive but not responding")
        }
        _rustHostStatus.value = LocalServerStatus.Starting
        try {
            rustHost?.close()
            val session = RustLocalBridge.startHost(context.applicationContext)
            rustHost = session
            check(session.healthy()) { "Rust host did not pass its health check" }
            _rustHostStatus.value = LocalServerStatus.Running()
            managerScope.launch {
                var failures = 0
                while (session.isAlive && rustHost === session) {
                    delay(5_000)
                    if (!session.isAlive || rustHost !== session) break
                    val healthy = try {
                        session.healthy()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        false
                    }
                    failures = if (healthy) 0 else failures + 1
                    rustHostLock.withLock {
                        if (rustHost === session && session.isAlive) {
                            if (failures >= 2) {
                                _rustHostStatus.value = LocalServerStatus.Error("Rust host health check failed")
                            } else if (healthy && _rustHostStatus.value is LocalServerStatus.Error) {
                                _rustHostStatus.value = LocalServerStatus.Running()
                            }
                        }
                    }
                }
                rustHostLock.withLock {
                    if (rustHost === session && session.processExited) {
                        rustHost = null
                        _rustHostStatus.value = LocalServerStatus.Error("Rust host exited unexpectedly")
                    }
                }
            }
            return session
        } catch (failure: Exception) {
            runCatching { rustHost?.close() }
                .onFailure { failure.addSuppressed(it) }
            if (rustHost?.processExited != false) rustHost = null
            _rustHostStatus.value = LocalServerStatus.Error(failure.message ?: "Rust host startup failed")
            throw failure
        }
    }
    @Volatile private var activeBridgeUrl: String? = null

    @Synchronized
    private fun scheduleLocalOperation(operation: suspend () -> Unit) {
        val previous = activeJob
        previous?.cancel()
        activeJob = managerScope.launch {
            previous?.join()
            operationLock.withLock { operation() }
        }
    }

    // Track whether auto-start has already run during the lifetime of this app process
    private var hasInitialAutoStarted = false

    private const val PREFS_NAME = "local_server_prefs"
    private const val KEY_DETACHED_BRIDGE_COMMAND = "chroot_bridge_command"

    fun hasServerScript(context: Context): Boolean =
        RuntimeEnvironments.current(context).bridgeRuntime()?.isAvailable() == true

    /** Launch permission is separate from evidence that an old owner may still exist. */
    private fun canStartLegacyBridge(context: Context): Boolean =
        when (RuntimeEnvironments.current(context)) {
            is RuntimeEnvironment.Termux -> TermuxBridgeAssets.hasPackagedBridge(context)
            is RuntimeEnvironment.IndependentLinux, is RuntimeEnvironment.Ubuntu ->
                ai.antigem.data.local.chroot.ChrootManager.hasLinuxBridgeAsset(context)
            else -> false
        } && hasServerScript(context)

    /**
     * Standalone Termux admission. Do not infer legacy retirement from an HTTP
     * timeout, a 404 or merely a missing executable. Also exclude an active
     * managed launch or a listener on the configured compatibility endpoint.
     * This is a snapshot; the native HOME owner lock remains the write authority.
     * Do not acquire operationLock here: callers hold the native service lock.
     */
    internal fun standaloneTermuxWithoutLegacy(context: Context, port: Int): Boolean {
        if (port !in 1..65535 || AuthPreferences.isRemoteEndpoint() ||
            RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
            !TermuxBridgeAssets.definitelyAbsent(context)) return false
        fun noTrackedLegacy(): Boolean =
            activeJob?.isActive != true && activeBridgeUrl == null &&
                detachedRuntime == null && _serverSession.value == null &&
                (_status.value is LocalServerStatus.Idle || _status.value is LocalServerStatus.Stopped)
        if (!noTrackedLegacy()) return false
        return runCatching {
            compatibilityPortFree(port) && LegacyBridgeRetirement.processesAbsent(context) &&
                noTrackedLegacy() && TermuxBridgeAssets.definitelyAbsent(context)
        }.getOrDefault(false)
    }

    /** Runtime-scoped admission for native services after the Linux compatibility
     * owner has stopped. Share the same process check as startup; do not take
     * operationLock while a native service holds its own lock. */
    internal fun standaloneLinuxWithoutLegacy(context: Context, port: Int): Boolean {
        val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux ?: return false
        fun ready(): Boolean =
            !AuthPreferences.isRemoteEndpoint() &&
                RuntimeEnvironments.current(context).identity == runtime.identity &&
                context.assets.list("bin")?.let { "agy_ide_bridge_linux.xz" !in it } == true &&
                activeJob?.isActive != true && activeBridgeUrl == null &&
                detachedRuntime == null && _serverSession.value == null &&
                (_status.value is LocalServerStatus.Idle || _status.value is LocalServerStatus.Stopped)
        return runCatching {
            port in 1..65535 && ready() && compatibilityPortFree(port) &&
                LegacyBridgeRetirement.processesAbsent(context) && ready()
        }.getOrDefault(false)
    }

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

    private fun resolveServerCommand(context: Context, executables: BridgeExecutables, bridgeUrl: String): String {
        val authPrefs = AuthPreferences.getInstance(context)
        val enabledAgents = ai.antigem.data.agent.AgentPreferences.enabledSync(context)

        val token = authPrefs.getSecurityTokenSync()
        val bridgePort = try {
            java.net.URI(bridgeUrl).port.takeIf { it > 0 } ?: ai.antigem.data.preferences.AppBuildConfig.bridgePort
        } catch (_: Exception) {
            ai.antigem.data.preferences.AppBuildConfig.bridgePort
        }
        val hubPort = try {
            java.net.URI(AuthPreferences.currentHubUrl).port.takeIf { it > 0 } ?: ai.antigem.data.preferences.AppBuildConfig.hubPort
        } catch (_: Exception) {
            ai.antigem.data.preferences.AppBuildConfig.hubPort
        }
        val tzOffset = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000

        val claudeBinParam = if (executables.claude.isNotBlank() && ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents) {
            " --claude-bin \"${executables.claude}\""
        } else {
            ""
        }

        val rustOpenCode = RustOpenCodeRuntime.managesLocal(context)
        val openCodeBinParam = if (!rustOpenCode && executables.openCode.isNotBlank() && ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents) {
            " --opencode-bin \"${executables.openCode}\""
        } else {
            ""
        }

        val rustCodex = RustCodexRuntime.managesLocal(context)
        val codexBinParam = if (!rustCodex && executables.codex.isNotBlank() && ai.antigem.domain.model.AgentKind.CODEX in enabledAgents) {
            " --codex-bin \"${executables.codex}\""
        } else {
            ""
        }

        // agents switched off in the app never run (no AGY hub / no Claude Code endpoints)
        val agentFlags = ai.antigem.data.agent.AgentPreferences.bridgeFlags(context) +
            (if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents) " --no-hub" else "") +
            (if (rustCodex && ai.antigem.domain.model.AgentKind.CODEX in enabledAgents) " --no-codex" else "") +
            // The local v2 client owns execution and all settings. Do not instantiate
            // a second OpenCode manager in the compatibility bridge at all.
            (if (rustOpenCode && ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents) " --no-opencode" else "")

        return "${executables.bridge} -f --token $token -p $bridgePort --hub-port $hubPort --tz-offset $tzOffset$claudeBinParam$openCodeBinParam$codexBinParam$agentFlags"
    }

    /**
     * Clear terminal transcript logs upon user request
     */
    fun clearLogs() {
        val session = _serverSession.value ?: return
        try {
            session.terminalSession.emulator?.screen?.clearTranscript()
            session.terminalSession.emulator?.reset()
            session.notifyTextChanged()
        } catch (_: Exception) {
        }
    }

    /**
     * Immediate force kill for service notification exit (closes session and finishes processes)
     */
    fun forceKillAll() {
        if (AuthPreferences.currentRemoteMode) {
            // Leaving the app must not stop the server: only drop the SSH connection and its forwards
            RuntimeBridgeHooks.remoteDisconnect()
            return
        }
        exitObserverJob?.cancel()
        exitObserverJob = null
        activeJob?.cancel()
        activeJob = null

        val session = _serverSession.value
        if (session != null) {
            try {
                // in the chroot this session only follows the bridge's log (the bridge runs detached)
                if (detachedRuntime == null) session.write("\u0003")
                session.terminalSession.finishIfRunning()
                session.close()
            } catch (_: Exception) {
            }
        }

        _serverSession.value = null
        detachedRuntime = null
        activeBridgeUrl = null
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
        initializeRustHost(context)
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
        if (!rustHostAvailable(context) && !hasServerScript(context)) {
            Log.d(TAG, "[ServerManager] No packaged Rust host or compatibility executable available")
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
        initializeRustHost(context)
        // Only the compatibility bridge still requires a guest executable and
        // the first Agent choice. These conditions must not gate the Rust host.
        if ((rustHostAvailable(context) || hasServerScript(context)) &&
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
        if (rustHostAvailable(context) || hasServerScript(context)) {
            hasInitialAutoStarted = true
        }
        scheduleLocalOperation {
            startServerSafely(context, forceRestart)
        }
    }

    private suspend fun startServerSafely(context: Context, forceRestart: Boolean) {
        try {
            // Native-only installations must start without a guest Bridge
            // executable. Existing legacy callers remain on their own path
            // until their retirement is complete.
            val nativeAvailable = rustHostAvailable(context)
            if (nativeAvailable) {
                rustHostLock.withLock {
                    rustHostPaused = false
                    startRustHostLocked(context.applicationContext)
                }
            }
            if (nativeAvailable && RuntimeEnvironments.current(context) is RuntimeEnvironment.Termux &&
                TermuxBridgeAssets.packagedBridgeAbsent(context)) {
                check(activeBridgeUrl == null && detachedRuntime == null &&
                    _serverSession.value?.isExited?.value != false) { "旧 Bridge 仍有受管会话，不能直接退役。" }
                val port = java.net.URI(AuthPreferences.currentBridgeHttpUrl).port
                check(port in 1..65535) { "Invalid legacy Bridge port" }
                if (!compatibilityPortFree(port)) {
                    LegacyBridgeRetirement.stopUntrackedTermux(context, RuntimeEnvironments.current(context),
                        AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
                    check(withTimeoutOrNull(5_000L) {
                        while (!compatibilityPortFree(port)) delay(250)
                        true
                    } == true) { "旧 Bridge 端口仍被占用，不能确认退役。" }
                }
                TermuxBridgeAssets.retireVerifiedUnpackedBridge(context)
            }
            // Independent Linux used a read-only mapping of the app's shared
            // Linux executable. An absent APK asset does not prove that the
            // mapped process exited. Do not signal or delete an unverified owner.
            val runtime = RuntimeEnvironments.current(context)
            if (nativeAvailable && runtime is RuntimeEnvironment.IndependentLinux &&
                context.assets.list("bin")?.let { "agy_ide_bridge_linux.xz" !in it } == true) {
                check(activeBridgeUrl == null && detachedRuntime == null &&
                    _serverSession.value?.isExited?.value != false) { "旧 Linux Bridge 仍有受管会话。" }
                val port = java.net.URI(AuthPreferences.currentBridgeHttpUrl).port
                check(port in 1..65535 && compatibilityPortFree(port)) {
                    "旧 Linux Bridge 端口仍被占用，不能确认退役。"
                }
                check(LegacyBridgeRetirement.processesAbsent(context)) {
                    "旧 Linux Bridge 仍在运行或进程身份无法确认。"
                }
            }
            // The rooted controller still supports terminals, but not the
            // supervised Rust stdio/Agent contract. Retire its managed old
            // Bridge independently; do not advertise an unsupported native Agent.
            if (runtime is RuntimeEnvironment.Ubuntu &&
                context.assets.list("bin")?.let { "agy_ide_bridge_linux.xz" !in it } == true) {
                check(activeBridgeUrl == null && detachedRuntime == null &&
                    _serverSession.value?.isExited?.value != false) { "旧 Ubuntu Bridge 仍有受管会话。" }
                if (runtime.install != null) {
                    val stopped = ai.antigem.data.local.chroot.ChrootManager.stopBridge(context, runtime.install)
                    check(stopped.ok) { stopped.message() }
                }
                val port = java.net.URI(AuthPreferences.currentBridgeHttpUrl).port
                check(port in 1..65535 && compatibilityPortFree(port)) { "旧 Ubuntu Bridge 端口仍被占用。" }
                check(LegacyBridgeRetirement.processesAbsent(context)) { "旧 Bridge 进程尚未确认退出。" }
                throw IllegalStateException("Ubuntu chroot 暂只支持终端和系统管理，请选择 Termux 或独立 Linux 运行本地 Agent。")
            }
            if (localAgyEnabled(context)) {
                if (forceRestart || agyHubPreviewBinding == null || agyHubPreviewStatus.value.phase in
                    setOf(AgyHubPreviewPhase.EXITED, AgyHubPreviewPhase.FAILED, AgyHubPreviewPhase.STOPPED)) {
                    restartStandaloneHubLocked(context)
                }
                // Unrelated compatibility services are optional, never a Hub prerequisite.
                val others = ai.antigem.data.agent.AgentPreferences.enabledSync(context)
                    .any { it != ai.antigem.domain.model.AgentKind.AGY }
                if ((others || activeBridgeUrl != null) && canStartLegacyBridge(context)) {
                    startServerInternal(context, forceRestart)
                } else if (!canStartLegacyBridge(context) && activeBridgeUrl == null &&
                    detachedRuntime == null && _serverSession.value == null) {
                    // The Hub has its own lifecycle. Clear a stale legacy
                    // Starting/Error state after native-only startup succeeds.
                    _status.value = LocalServerStatus.Stopped(exitCode = 0)
                }
                return
            }
            if (agyHubPreviewPort != null) stopLocalAgyHubLocked()
            if (canStartLegacyBridge(context)) {
                startServerInternal(context, forceRestart)
            } else {
                check(nativeAvailable) { "Rust local bridge is unavailable in this APK" }
                // Do not synthesize a legacy HTTP Running state for Rust.
                // Native clients observe rustHostStatus and generation.
                _status.value = LocalServerStatus.Stopped(exitCode = 0)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Log.e(TAG, "[ServerManager] Could not start the bridge", failure)
            _status.value = LocalServerStatus.Error(failure.message ?: "桥接服务启动失败")
        }
    }

    private suspend fun startServerInternal(context: Context, forceRestart: Boolean) {
        if (AuthPreferences.currentRemoteMode) return
        val current = _status.value
        var existingSession = _serverSession.value

        val appContext = context.applicationContext
        val environment = RuntimeEnvironments.current(appContext)
        if (!environment.isInstalled) {
            Log.d(TAG, "[ServerManager] Bootstrap not installed, skipping server start")
            return
        }

        val runtime = environment.bridgeRuntime() ?: return
        check(canStartLegacyBridge(appContext)) { "当前 APK 不包含旧本地 Bridge，禁止启动残留可执行文件。" }
        if (environment.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX && !runtime.isAvailable()) {
            _status.value = LocalServerStatus.Error("独立 Linux 执行器或 Linux Go Bridge 不可用。")
            return
        }
        val previousDetached = detachedRuntime
        val previousEnvironment = previousDetached?.environment ?: existingSession?.runtime
        if (previousEnvironment != null && previousEnvironment.identity != environment.identity) {
            if (previousDetached != null) {
                if (!stopDetachedServer(previousDetached, activeBridgeUrl)) return
                existingSession?.close()
            } else {
                stopForegroundServer(existingSession, activeBridgeUrl)
            }
            existingSession = null
            _serverSession.value = null
            detachedRuntime = null
            activeBridgeUrl = null
        }
        if (runtime is LocalBridgeRuntime.Detached) {
            if (!forceRestart && activeBridgeUrl == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                existingSession != null && !existingSession.isExited.value &&
                (current is LocalServerStatus.Running || current is LocalServerStatus.Starting)
            ) {
                Log.d(TAG, "[ServerManager] Server session already running, skipping start")
                return
            }
            startDetachedServer(appContext, runtime, forceRestart, existingSession)
            return
        }

        val foreground = runtime as LocalBridgeRuntime.Foreground
        val bridgeUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        // Verify an untracked owner before replacing its executable inode.
        val port = java.net.URI(bridgeUrl).port
        check(port in 1..65535) { "Invalid legacy Bridge port" }
        if ((existingSession == null || existingSession.isExited.value) && !compatibilityPortFree(port)) {
            LegacyBridgeRetirement.stopUntrackedTermux(appContext, environment, bridgeUrl)
            check(withTimeoutOrNull(5_000L) {
                while (!compatibilityPortFree(port)) delay(250)
                true
            } == true) { "Old Bridge still listening; refusing duplicate launch" }
        }
        val bridgeUpdated = foreground.syncExecutable()
        if (!forceRestart && !bridgeUpdated && activeBridgeUrl == bridgeUrl &&
            existingSession != null && !existingSession.isExited.value &&
            (current is LocalServerStatus.Running || current is LocalServerStatus.Starting)
        ) {
            Log.d(TAG, "[ServerManager] Server session already running with current bridge binary, skipping start")
            return
        }

        // a restart or bridge binary update always stops the old bridge gracefully and launches a fresh session
        if (existingSession != null && !existingSession.isExited.value) {
            retireServerSession(existingSession, activeBridgeUrl)
        }
        try {
            foreground.prepare()
        } catch (error: java.io.IOException) {
            _status.value = LocalServerStatus.Error(error.message ?: "无法准备本地 Bridge。")
            return
        }
        val command = resolveServerCommand(appContext, runtime.executables, bridgeUrl)
        val sessionRuntime = foreground.environment
        // Only the bundled, managed foreground bridge is eligible for Skills
        // retirement. A legacy binary that ignores this flag is detected by
        // LocalSkillsService's authenticated ownership probe.
        val retireSkills = rustHostAvailable(appContext) &&
            (environment is RuntimeEnvironment.Termux || environment is RuntimeEnvironment.IndependentLinux)
        val bridgeEnvironment = foreground.launchEnvironment +
            (if (retireSkills) mapOf("AGCLIO_DISABLE_AGENT_SKILLS" to "1") else emptyMap()) +
            (if ((environment is RuntimeEnvironment.Termux || environment is RuntimeEnvironment.IndependentLinux) && RustClaudeRuntime.acceptsNewChats(appContext))
                mapOf("AGCLIO_CLAUDE_HANDOFF" to "1", "AGCLIO_CLAUDE_MODE" to "rust") else emptyMap()) +
            (if (environment is RuntimeEnvironment.Termux) mapOf(
                "AGCLIO_AGY_HUB_OWNER_DIR" to RustAgyHubRuntime.ownerDirectory(appContext).absolutePath,
                "AGCLIO_OPENCODE_TERMUX_OWNER" to "1"
            ) else emptyMap())
        val launchEnvironment = bridgeEnvironment.entries.joinToString(" ", prefix = "env ", postfix = " ") {
            "${it.key}='${it.value.replace("'", "'\"'\"'")}'"
        }

        _status.value = LocalServerStatus.Starting

        val session = withContext(Dispatchers.Main) {
                LocalPtySession(
                    id = "server-runner-pty",
                    initialTitle = "服务器运行器",
                    context = appContext,
                    isSsh = false,
                    initialCommand = "exec $launchEnvironment$command",
                    execShellAfterCommand = false,
                    showExitNotice = false,
                    runtime = sessionRuntime,
                    initialCols = 80,
                    initialRows = 24
                )
        }

        activeBridgeUrl = bridgeUrl
        _serverSession.value = session
        observeBridge(session, "$bridgeUrl/api/health")
    }

    /** A detached bridge outlives its terminal log session. */
    @Volatile
    private var detachedRuntime: LocalBridgeRuntime.Detached? = null

    /**
     * The Ubuntu chroot: mounts it, puts this app's Linux bridge into it and starts the bridge there detached, so the
     * exit setting can keep it working while AntiGem is closed. A bridge still running from before (closed with
     * "Keep running") is kept when it is this app's bridge, so agents at work are not interrupted.
     * The Server Runner terminal follows the bridge's log.
     */
    private suspend fun startDetachedServer(
        context: Context,
        runtime: LocalBridgeRuntime.Detached,
        forceRestart: Boolean,
        existingSession: LocalPtySession?
    ) {
        _status.value = LocalServerStatus.Starting
        val preparation = runtime.prepare()
        if (preparation.error != null) {
            _status.value = LocalServerStatus.Error(preparation.error)
            return
        }
        val bridgeUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val healthUrl = "$bridgeUrl/api/health"
        val command = resolveServerCommand(context, runtime.executables, bridgeUrl)
        // the running bridge is kept only when it is this app's binary started with the same command (token, ports,
        // agents): a changed setting must reach the bridge
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val reuse = !forceRestart && !preparation.executableUpdated && preparation.runningPid != null &&
            prefs.getString(KEY_DETACHED_BRIDGE_COMMAND, null) == command && bridgeHealthy(healthUrl)
        if (!reuse) {
            if (preparation.runningPid != null) {
                // let it stop its agents cleanly; bridge-start ends whatever is left
                val previousUrl = activeBridgeUrl ?: bridgeUrl
                requestBridgeShutdown(previousUrl)
                withTimeoutOrNull(5_000L) { while (bridgeStillUp("$previousUrl/api/health")) delay(250) }
            }
            val error = runtime.start(command)
            if (error != null) {
                Log.e(TAG, "[ServerManager] Detached bridge startup failed: $error")
                _status.value = LocalServerStatus.Error(error)
                return
            }
            prefs.edit().putString(KEY_DETACHED_BRIDGE_COMMAND, command).apply()
        } else {
            Log.d(TAG, "[ServerManager] Reusing the detached bridge (pid ${preparation.runningPid})")
        }
        detachedRuntime = runtime
        activeBridgeUrl = bridgeUrl
        existingSession?.let { runCatching { it.close() } }
        val session = withContext(Dispatchers.Main) {
            LocalPtySession(
                id = "server-runner-pty",
                initialTitle = "服务器运行器",
                context = context,
                isSsh = false,
                initialCols = 80,
                initialRows = 24,
                runtime = runtime.environment,
                bridgeLog = true,
                showExitNotice = false
            )
        }
        _serverSession.value = session
        observeBridge(session, healthUrl, detached = true)
    }

    private fun observeBridge(
        session: LocalPtySession, healthUrl: String,
        detached: Boolean = false
    ) {
        exitObserverJob?.cancel()
        exitObserverJob = managerScope.launch {
            val started = withTimeoutOrNull(30_000L) {
                while (true) {
                    if (!detached && session.isExited.value) return@withTimeoutOrNull false
                    if (bridgeHealthy(healthUrl)) return@withTimeoutOrNull true
                    delay(300)
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } == true
            ensureActive()
            if (!started) {
                _status.value = if (!detached && session.isExited.value) {
                    LocalServerStatus.Stopped(exitCode = session.terminalSession.exitStatus)
                } else {
                    LocalServerStatus.Error("桥接服务未能在启动后通过健康检查")
                }
                return@launch
            }
            _status.value = LocalServerStatus.Running()
            if (!detached) {
                session.isExited.first { it }
                _status.value = LocalServerStatus.Stopped(exitCode = session.terminalSession.exitStatus)
                return@launch
            }
            var misses = 0
            while (misses < 3) {
                delay(10_000)
                misses = if (bridgeStillUp(healthUrl)) 0 else misses + 1
            }
            _status.value = LocalServerStatus.Stopped()
        }
    }

    /** The underlying environment stopped and took its detached bridge with it. */
    fun onRuntimeStopped(environmentId: String) {
        if (detachedRuntime?.environment?.id != environmentId) return
        exitObserverJob?.cancel()
        exitObserverJob = null
        RuntimeBridgeHooks.notifyLocalStopped()
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    private suspend fun stopDetachedServer(runtime: LocalBridgeRuntime.Detached, bridgeUrl: String?): Boolean {
        exitObserverJob?.cancel()
        exitObserverJob = null
        val healthUrl = bridgeUrl?.let { "$it/api/health" }
        requestBridgeShutdown(bridgeUrl)
        if (healthUrl != null) {
            withTimeoutOrNull(5_000L) { while (bridgeStillUp(healthUrl)) delay(250) }
        }
        val failure = runtime.stop()
        if (failure != null && (healthUrl == null || bridgeStillUp(healthUrl))) {
            _status.value = LocalServerStatus.Error(failure)
            return false
        }
        RuntimeBridgeHooks.notifyLocalStopped()
        // the log session stays, so its last lines remain readable
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
        return true
    }

    private suspend fun requestBridgeShutdown(bridgeUrl: String?) = withContext(Dispatchers.IO) {
        if (bridgeUrl == null) return@withContext
        try {
            val req = Request.Builder()
                .url("$bridgeUrl/api/shutdown")
                .post("{}".toRequestBody(null))
                .build()
            RuntimeBridgeHooks.fastHttpClient().newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }

    private fun bridgeHealthy(healthUrl: String): Boolean = try {
        RuntimeBridgeHooks.fastHttpClient().newCall(Request.Builder().url(healthUrl).get().build()).execute().use { it.isSuccessful }
    } catch (_: Exception) {
        false
    }

    private suspend fun retireServerSession(session: LocalPtySession, bridgeUrl: String?) {
        _status.value = LocalServerStatus.Starting
        stopForegroundServer(session, bridgeUrl)
    }

    private suspend fun stopForegroundServer(session: LocalPtySession?, bridgeUrl: String?) {
        exitObserverJob?.cancel()
        exitObserverJob = null
        requestBridgeShutdown(bridgeUrl)
        if (session == null || session.isExited.value) return

        // SIGINT reaches the foreground PTY group if the Bridge stopped responding to HTTP.
        val exited = withTimeoutOrNull(5_000L) { session.isExited.first { it } } == true
        if (!exited) {
            session.write("\u0003")
            withTimeoutOrNull(2_000L) { session.isExited.first { it } }
            if (!session.isExited.value) session.close()
        }
    }

    /** False once the bridge's port refuses connections; a slow answer while it stops still counts as up. */
    private fun bridgeStillUp(healthUrl: String): Boolean = try {
        RuntimeBridgeHooks.fastHttpClient().newCall(Request.Builder().url(healthUrl).get().build()).execute().close()
        true
    } catch (_: java.net.ConnectException) {
        false
    } catch (_: Exception) {
        true
    }

    fun stopServer() {
        if (AuthPreferences.currentRemoteMode) {
            RuntimeBridgeHooks.remoteStop()
            return
        }
        scheduleLocalOperation {
            stopServerInternal()
        }
    }

    private suspend fun stopServerInternal(stopHub: Boolean = true) {
        _status.value = LocalServerStatus.Stopping
        if (stopHub) stopLocalAgyHubLocked()
        if (activeBridgeUrl == null && detachedRuntime == null &&
            (_serverSession.value == null || _serverSession.value?.isExited?.value == true)) {
            _status.value = LocalServerStatus.Stopped(exitCode = 0)
            return
        }
        detachedRuntime?.let {
            stopDetachedServer(it, activeBridgeUrl)
            return
        }

        val bridgeUrl = activeBridgeUrl ?: AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        stopForegroundServer(_serverSession.value, bridgeUrl)
        withTimeoutOrNull(2500L) {
            while (!RuntimeBridgeHooks.isBridgeOffline()) {
                delay(150)
            }
        }

        RuntimeBridgeHooks.notifyLocalStopped()
        // Retain _serverSession.value so terminal logs and history remain fully visible in the dialog
        _status.value = LocalServerStatus.Stopped(exitCode = 0)
    }

    /**
     * Change a phone runtime only after its tracked local Bridge has stopped,
     * using the old endpoint/token for shutdown. Serialize the preference
     * commit with server starts. Remote servers are not stopped by this path.
     */
    suspend fun applyLocalRuntimeSelection(apply: suspend () -> Unit) {
        check(!AuthPreferences.currentRemoteMode)
        activeJob?.cancelAndJoin()
        operationLock.withLock {
            check(!AuthPreferences.currentRemoteMode)
            stopLocalAgyHubLocked()
            // Stop the compatibility bridge before changing its endpoint.
            val previousUrl = activeBridgeUrl
            if (previousUrl != null || detachedRuntime != null || _serverSession.value != null) {
                stopServerInternal()
                val stopped = _status.value is LocalServerStatus.Stopped &&
                    (previousUrl == null || withContext(Dispatchers.IO) {
                        withTimeoutOrNull(5_000L) {
                            while (bridgeStillUp("$previousUrl/api/health")) delay(250)
                            true
                        } == true
                    })
                check(stopped) { "旧运行环境的桥接服务尚未停止，未切换运行环境。" }
                forceKillAll()
            }
            // Existing native backends keep their connection/session state until
            // the established app-reopen flow. Do not auto-start another Bridge
            // against those old clients during the preference commit.
            hasInitialAutoStarted = true
            // A concurrent Codex poll must not bind the old runtime again
            // between stopping the process and saving the new selection.
            RustCodexRuntime.applyRuntimeSelection {
                RustOpenCodeRuntime.applyRuntimeSelection {
                    RustClaudeRuntime.applyRuntimeSelection {
                        // Retire the authenticated public host only after all
                        // native Agent gates have stopped their old bindings.
                        // Keeping it paused through preference publication
                        // prevents background polls from reacquiring the old
                        // generation or retaining a guest-scoped writer.
                        rustHostLock.withLock {
                            rustHostPaused = true
                            stopRustHostLocked()
                        }
                        apply()
                    }
                }
            }
        }
    }

    /** Local Hub always uses the Rust owner; only remote endpoints use legacy RPC. */
    fun agyHubSelectionAvailable(context: Context): Boolean =
        localAgyEnabled(context) && rustHostAvailable(context) && RuntimeEnvironments.current(context).let {
            it.isInstalled && (it is RuntimeEnvironment.Termux ||
                (it is RuntimeEnvironment.IndependentLinux && it.supportsStdio && it.distro.libc == RuntimeLibc.GLIBC))
        }

    suspend fun restartSelectedAgyHub(context: Context) = withContext(Dispatchers.IO) {
        operationLock.withLock { restartStandaloneHubLocked(context) }
    }

    suspend fun stopSelectedAgyHub() = withContext(Dispatchers.IO) {
        operationLock.withLock { stopLocalAgyHubLocked() }
    }

    /** No compatibility bridge is started or required to bind a local Hub. */
    private suspend fun beginAgyHubLocked(context: Context): RustAgyHubRuntime.Binding {
        check(localAgyEnabled(context)) { "Local AGY is not enabled" }
        check(agyHubPreviewPort == null)
        val uri = java.net.URI(AuthPreferences.currentHubUrl)
        check(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") && uri.port in 1..65535)
        agyHubContext = context.applicationContext
        agyHubPreviewPort = uri.port
        publishAgyHubPreview(AgyHubPreviewPhase.STARTING)
        var bindAttempted = false
        try {
            return withContext(NonCancellable) {
                check(agyHubSelectionAvailable(context)) { "Rust Hub is unavailable in the selected environment" }
                val runtime = RuntimeEnvironments.current(context)
                val cliName = RustAgyHubRuntime.cliName(context, runtime)
                val host = ensureRustHost(context)
                check("agy-hub-preview" in host.capabilities)
                if (!RustAgyHubRuntime.portAvailable(uri.port)) {
                    // One-way upgrade of an old app-managed Go owner. Do not
                    // terminate a process based solely on its occupied Hub port.
                    val oldUrl = activeBridgeUrl ?: AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                    if (activeBridgeUrl != null || detachedRuntime != null) {
                        stopServerInternal(stopHub = false)
                        check(_status.value is LocalServerStatus.Stopped) { "Old tracked bridge did not stop" }
                    } else {
                        LegacyBridgeRetirement.stopUntrackedTermux(context, runtime, oldUrl, uri.port)
                    }
                    check(withTimeoutOrNull(5_000L) {
                        while (bridgeStillUp("$oldUrl/api/health") ||
                            !RustAgyHubRuntime.portAvailable(uri.port)) delay(250)
                        true
                    } == true) { "Old Go Hub or bridge has not stopped" }
                    _serverSession.value?.close()
                    _serverSession.value = null
                    detachedRuntime = null
                    activeBridgeUrl = null
                }
                check(RuntimeEnvironments.current(context).identity == runtime.identity &&
                    localAgyEnabled(context)) { "Runtime changed during Hub startup" }
                val plan = RustAgyHubRuntime.plan(context, runtime, cliName, uri.port)
                bindAttempted = true
                RustAgyHubRuntime.bind(host, plan).also {
                    agyHubPreviewBinding = it
                    observeAgyHubPreview(context.applicationContext, it)
                }
            }
        } catch (failure: Exception) {
            // Before the first bind request, no new Rust owner can have
            // acquired a process or lease. A failed old-owner check may be retried.
            if (!bindAttempted) agyHubPreviewPort = null
            publishAgyHubPreview(AgyHubPreviewPhase.FAILED)
            throw failure
        }
    }

    /** Retry only a known, reaped, unexpectedly exited instance. No host
     * restart or Go fallback, and no retries on mere RPC unreachability. */
    private fun observeAgyHubPreview(context: Context, initial: RustAgyHubRuntime.Binding) {
        agyHubPreviewObserver?.cancel()
        val confirmed = currentAgyHubRpcBinding()?.takeIf {
            it.hostGeneration == initial.session.generation && it.generation == initial.generation
        }
        if (confirmed == null) publishAgyHubPreview(AgyHubPreviewPhase.STARTING, initial)
        agyHubPreviewObserver = managerScope.launch {
            var binding = initial
            var misses = 0
            var verified = confirmed != null
            var retryUsed = false
            while (isActive) {
                var mayRecover = false
                val phase = operationLock.withLock {
                    if (agyHubPreviewBinding !== binding) return@launch
                    val status = try {
                        binding.status()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    val terminal = when {
                        !binding.session.isAlive || !binding.selectionMatches(context) -> AgyHubPreviewPhase.FAILED
                        status?.optString("phase") == "failed" -> AgyHubPreviewPhase.FAILED
                        status?.optString("phase") in setOf("stopped", "exited") -> AgyHubPreviewPhase.EXITED
                        else -> null
                    }
                    if (terminal != null) {
                        if (terminal == AgyHubPreviewPhase.FAILED) binding.plan.abandon()
                        mayRecover = terminal == AgyHubPreviewPhase.EXITED && verified && !retryUsed &&
                            status?.optString("phase") == "exited" &&
                            status.has("exitCode") && !status.isNull("exitCode") &&
                            status.optInt("exitCode", 0) != 0
                        publishAgyHubPreview(terminal, binding)
                        return@withLock terminal
                    }
                    val rpc = try {
                        if (status == null) null else binding.verifyRpc()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    val next = if (rpc != null) {
                        misses = 0
                        verified = true
                        AgyHubPreviewPhase.READY
                    } else {
                        misses++
                        if (misses >= 3) AgyHubPreviewPhase.UNREACHABLE else AgyHubPreviewPhase.STARTING
                    }
                    publishAgyHubPreview(next, binding, rpc)
                    next
                }
                if (mayRecover) {
                    retryUsed = true
                    delay(2_000)
                    val recovered = operationLock.withLock {
                        if (agyHubPreviewBinding !== binding) return@launch
                        try {
                            val status = binding.status()
                            check(status.optString("phase") == "exited" &&
                                !status.isNull("exitCode") && status.optInt("exitCode") != 0)
                            recoverAgyHubPreviewLocked(context, binding, unchangedBinary = true)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            publishAgyHubPreview(AgyHubPreviewPhase.FAILED)
                            null
                        }
                    } ?: break
                    binding = recovered
                    misses = 0
                    verified = false
                    continue
                }
                if (phase in setOf(AgyHubPreviewPhase.FAILED, AgyHubPreviewPhase.EXITED)) break
                delay(if (verified && phase == AgyHubPreviewPhase.READY) 10_000L else 1_000L)
            }
        }
    }

    /** Requires the previous generation to have completed Runtime cleanup.
     * A fresh component fingerprint and current environment are resolved
     * before each bind; automatic retry never changes CLI version. */
    private fun recoverAgyHubPreviewLocked(
        context: Context, previous: RustAgyHubRuntime.Binding, unchangedBinary: Boolean
    ): RustAgyHubRuntime.Binding {
        check(agyHubPreviewPort == previous.plan.port &&
            previous.selectionMatches(context) && isCurrentRustHost(previous.session))
        val status = previous.status()
        check(status.optString("phase") in setOf("stopped", "exited"))
        check(RustAgyHubRuntime.portAvailable(previous.plan.port))
        val runtime = RuntimeEnvironments.current(context)
        val plan = RustAgyHubRuntime.plan(context, runtime,
            RustAgyHubRuntime.cliName(context, runtime), previous.plan.port)
        if (unchangedBinary && plan.digest != previous.plan.digest) {
            plan.abandon()
            error("AGY CLI changed during recovery")
        }
        return RustAgyHubRuntime.bind(previous.session, plan).also {
            agyHubPreviewBinding = it
            publishAgyHubPreview(AgyHubPreviewPhase.STARTING, it)
        }
    }

    /** Retry after confirmed cleanup; never fall back to the local Go owner. */
    private suspend fun restartStandaloneHubLocked(context: Context) {
        check(localAgyEnabled(context))
        withContext(NonCancellable) {
            try {
                stopLocalAgyHubLocked()
                beginAgyHubLocked(context)
            } catch (failure: Exception) {
                publishAgyHubPreview(AgyHubPreviewPhase.FAILED)
                throw failure
            }
        }
    }

    private suspend fun stopAgyHubPreviewLocked() {
        val port = agyHubPreviewPort ?: return
        agyHubPreviewObserver?.cancel()
        agyHubPreviewObserver = null
        publishAgyHubPreview(AgyHubPreviewPhase.STOPPED)
        val binding = agyHubPreviewBinding
        if (binding != null && binding.session.isAlive) {
            binding.stop()
        } else {
            binding?.plan?.abandon()
            val host = rustHost
            if (host?.isAlive == true && "agy-hub-preview" in host.capabilities) {
                val status = host.agyHubStatus()
                if (status.optBoolean("bound")) {
                    val stopped = host.agyHubRequest("stop", status.getLong("generation"))
                    check(stopped.optString("phase") in setOf("stopped", "exited"))
                }
            }
        }
        check(withTimeoutOrNull(5_000L) {
            while (!RustAgyHubRuntime.portAvailable(port)) delay(250)
            true
        } == true) { "Rust Hub stop not confirmed; Go remains suppressed" }
        // A vacant port is not proof that the runtime process tree was reaped.
        // The shared marker is deliberately preserved on uncertain cleanup.
        val context = checkNotNull(agyHubContext)
        val marker = File(RustAgyHubRuntime.ownerDirectory(context), "agy-hub").toPath()
        check(java.nio.file.Files.notExists(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "Rust Hub cleanup unconfirmed; Go remains suppressed"
        }
        agyHubPreviewBinding = null
        publishAgyHubPreview(AgyHubPreviewPhase.STOPPED)
    }

    private suspend fun stopLocalAgyHubLocked() {
        if (agyHubPreviewPort == null) return
        try {
            stopAgyHubPreviewLocked()
            agyHubPreviewPort = null
            publishAgyHubPreview(AgyHubPreviewPhase.STOPPED)
        } catch (failure: Exception) {
            publishAgyHubPreview(AgyHubPreviewPhase.FAILED, agyHubPreviewBinding)
            throw failure
        }
    }

    /** Caller owns the AGY idle-session gate. Never start a stopped Hub
     * simply because an app component was downloaded or selected. */
    suspend fun applySelectedAgyRelease(context: Context, origin: RuntimeEnvironmentIdentity): Boolean =
        withContext(Dispatchers.IO) {
            operationLock.withLock {
                check(!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin) {
                    "运行环境已切换，请重新检查"
                }
                val selected = agyHubPreviewBinding ?: return@withLock false
                val runtime = RuntimeEnvironments.current(context)
                if (runtime is RuntimeEnvironment.Termux) {
                    val configured = AuthPreferences.getInstance(context).getAgyBinaryPathSync().trim()
                    if (configured.isNotEmpty() && configured != AuthPreferences.DEFAULT_AGY_BINARY_PATH && configured != "agy")
                        return@withLock false
                }
                val version = checkNotNull(SharedTools.portableCliVersion(context, "agy")) { "AGY 组件不可用" }
                if (selected.plan.componentVersion == version &&
                    agyHubPreviewStatus.value.phase in setOf(AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING))
                    return@withLock false
                check(!RuntimeBridgeHooks.agyTasksRunning()) { "请先结束正在运行的 AGY 任务" }
                restartStandaloneHubLocked(context)
                true
            }
        }

    /** A portable CLI job may finish after the user selects another environment. */
    internal suspend fun rebindManagedCli(context: Context, origin: RuntimeEnvironmentIdentity): Boolean {
        return operationLock.withLock {
            if (AuthPreferences.isRemoteEndpoint() || RuntimeEnvironments.current(context).identity != origin) {
                return@withLock false
            }
            // Do not start a previously stopped server merely because a tool was installed.
            val standaloneActive = ownsAgyHub() &&
                agyHubPreviewBinding != null && agyHubPreviewStatus.value.phase in
                    setOf(AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING)
            if (!standaloneActive && _status.value !is LocalServerStatus.Running && _status.value !is LocalServerStatus.Starting) {
                return@withLock false
            }
            restartLocalLocked(context)
            true
        }
    }

    private suspend fun restartLocalLocked(context: Context) {
        _status.value = LocalServerStatus.Starting
        stopServerInternal()
        delay(200)
        startServerSafely(context, forceRestart = true)
    }

    /** Restarts the server and waits until it is starting again (agent selection changed). */
    suspend fun restartServerAndWait(context: Context) {
        if (AuthPreferences.currentRemoteMode) {
            hasInitialAutoStarted = true
            RuntimeBridgeHooks.remoteRestartAndWait(context)
            return
        }
        hasInitialAutoStarted = true
        activeJob?.cancelAndJoin()
        operationLock.withLock { restartLocalLocked(context) }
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
            val previousUrl = activeBridgeUrl
            stopServerInternal()
            check(_status.value is LocalServerStatus.Stopped) { "Compatibility bridge shutdown not confirmed" }
            if (previousUrl != null) {
                check(withTimeoutOrNull(5_000L) {
                    while (bridgeStillUp("$previousUrl/api/health")) delay(250)
                    true
                } == true) { "Compatibility bridge is still listening" }
            }
            forceKillAll()
            rustHostLock.withLock {
                rustHostPaused = true
                stopRustHostLocked()
            }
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
            restartLocalLocked(context)
        }
    }
}
