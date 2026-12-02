package ai.antigem.data.local

import android.content.Context
import android.util.Log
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
    private val agyHubLock = Mutex()
    @Volatile private var rustHost: RustLocalBridge.Session? = null
    private var rustHostPaused = false
    private val legacyCleanupDispatched = java.util.concurrent.atomic.AtomicBoolean(false)
    // Guarded by agyHubLock.
    @Volatile private var agyHubPreviewPort: Int? = null
    private var agyHubContext: Context? = null
    @Volatile private var agyHubPreviewBinding: RustAgyHubRuntime.Binding? = null
    private var agyHubPreviewObserver: Job? = null
    @Volatile private var agyHubLaunchElapsedMs: Long = 0L
    @Volatile private var agyHubStartupMetrics: AgyHubStartupMetrics? = null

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
    )

    // Secret-bearing class deliberately has no generated toString.
    class AgyHubRpcBinding internal constructor(
        val hostGeneration: String, val generation: Long, val port: Int,
        val framedHeader: String, val csrf: String, val loggedIn: Boolean?,
        internal val accountIdentity: String?,
        val runtimeId: String,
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
        val context = agyHubContext ?: return null
        if (!current.selectionMatches(context)) return null
        return rpc.takeIf { ownsAgyHub() && ownsRustHostProcess(current.session) &&
            rpc.hostGeneration == current.session.generation && rpc.generation == current.generation &&
            rpc.port == current.plan.port &&
            rpc.framedHeader == AuthPreferences.currentFramedHeader }
    }

    fun isCurrentAgyHubRpcBinding(value: AgyHubRpcBinding): Boolean {
        val current = currentAgyHubRpcBinding() ?: return false
        return current.hostGeneration == value.hostGeneration && current.generation == value.generation &&
            current.port == value.port && current.framedHeader == value.framedHeader && current.csrf == value.csrf
    }

    // Durable cascade ownership is discovered from the authenticated native
    // summary stream or reserved before StartCascade. Never infer it from the
    // current settings selection when an existing cascade is opened.
    private const val CLOUD_CASCADE = "cloud"
    private fun cascadeOwners() = checkNotNull(agyHubContext) { "Hub context unavailable" }
        .getSharedPreferences("agy_hub_cascade_owners_v1", Context.MODE_PRIVATE)

    fun agyHubCascadeRuntimeId(cascadeId: String): String? =
        agyHubContext?.getSharedPreferences("agy_hub_cascade_owners_v1", Context.MODE_PRIVATE)
            ?.getString(cascadeId, null)?.takeUnless { it == CLOUD_CASCADE }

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
                if (!createCloud) check(RuntimeEnvironments.current(checkNotNull(agyHubContext)).id == rpc.runtimeId) {
                    "AGY Hub 尚未连接所选运行环境。"
                }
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
    )

    suspend fun beginAgyHubLogin(): AgyHubLoginAttempt = withContext(Dispatchers.IO) {
        agyHubLock.withLock {
            val rpc = checkNotNull(currentAgyHubRpcBinding()) { "Rust Hub RPC not verified" }
            val binding = checkNotNull(agyHubPreviewBinding)
            val attempt = binding.session.agyHubRequest("begin-login", rpc.generation).getLong("attempt")
            check(attempt > 0 && isCurrentAgyHubRpcBinding(rpc))
            AgyHubLoginAttempt(rpc, attempt)
        }
    }

    suspend fun pollAgyHubLogin(attempt: AgyHubLoginAttempt): String? = withContext(Dispatchers.IO) {
        agyHubLock.withLock {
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
            agyHubLock.withLock {
                check(!isBusy()) { "AGY is running a task; stop it before using a native archive" }
                val context = checkNotNull(agyHubContext) { "Rust Hub is not ready" }
                val previous = checkNotNull(agyHubPreviewBinding) { "Rust Hub is not ready" }
                check(ownsAgyHub() && previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                checkNotNull(previous.verifyRpc()) { "Rust Hub RPC is not ready" }
                val runtime = previous.plan.environment
                val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                    LinuxEnvironmentLease.use(context, it.distro)
                }
                try {
                    // .gemini is mounted from the same host HOME in both environments.
                    val home = File(context.filesDir, "home").canonicalFile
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
                        observeAgyHubPreview(resumed)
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
            agyHubLock.withLock {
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
                                    if (observed != null && (if (expected == null) observed.loggedIn == false
                                            else observed.loggedIn == true && observed.accountIdentity == expected)) {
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
                            observeAgyHubPreview(resumed)
                        }
                    } finally {
                        lease?.close()
                    }
                }
            }
        }

    private fun publishAgyHubPreview(phase: AgyHubPreviewPhase, binding: RustAgyHubRuntime.Binding? = null,
                                     rpc: AgyHubRpcBinding? = null, error: String? = null) {
        agyHubRpcBinding = rpc
        // Unknown auth (loggedIn == null) is not evidence of an account switch.
        val identity = when (rpc?.loggedIn) {
            true -> rpc.accountIdentity
            false -> "signed-out"
            null -> null
        }
        if (identity != null && observedAccount != identity) {
            observedAccount = identity
            accountRevision++
        }
        if (agyHubPreviewPort == null) observedAccount = null
        val preservedError = when (phase) {
            AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STOPPED -> null
            AgyHubPreviewPhase.STARTING -> error?.takeIf { it.isNotBlank() }
            else -> error?.takeIf { it.isNotBlank() } ?: _agyHubPreviewStatus.value.error
        }
        val activeBinding = binding ?: agyHubPreviewBinding
        val plan = activeBinding?.plan
        _agyHubPreviewStatus.value = AgyHubPreviewStatus(
            phase = phase,
            generation = activeBinding?.generation,
            loggedIn = rpc?.loggedIn,
            selected = agyHubPreviewPort != null,
            port = agyHubPreviewPort,
            hostGeneration = activeBinding?.session?.generation,
            accountRevision = accountRevision,
            componentVersion = plan?.componentVersion,
            lsVersion = activeBinding?.lsVersion.takeIf { rpc != null },
            error = preservedError,
            runtimeId = plan?.runtime?.id,
            runtimeLabel = plan?.runtimeLabel,
            executor = plan?.executor?.takeIf { it.isNotBlank() },
            cliPath = plan?.cliPath?.takeIf { it.isNotBlank() },
            startupMetrics = agyHubStartupMetrics,
        )
    }
    private val _agyHubPreviewStatus = MutableStateFlow(AgyHubPreviewStatus())
    val agyHubPreviewStatus: StateFlow<AgyHubPreviewStatus> = _agyHubPreviewStatus.asStateFlow()

    // Host ownership is independent of the selected guest and Agent. Existing
    // legacy status remains separate until its remaining callers are migrated.
    private val _rustHostStatus = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Idle)
    val rustHostStatus: StateFlow<LocalServerStatus> = _rustHostStatus.asStateFlow()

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

    /** Query only the existing authenticated host. Do not invoke ensureRustHost,
     * acquire the launch lock, or touch native session streams. */
    suspend fun nativeServiceInventory(): NativeServiceInventory = withContext(Dispatchers.IO) {
        val host = rustHost?.takeIf(::isCurrentRustHost)
            ?: return@withContext NativeServiceInventory(null, emptyList())
        val rows = coroutineScope {
            val codex = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.CODEX) {
                    val path = "/api/local/codex/inventory"
                    NativeServiceInventoryReader.codex(host.readInventory(path))
                }
            }
            val claude = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.CLAUDE) {
                    NativeServiceInventoryReader.claude(host.readInventory("/api/local/claude/inventory"))
                }
            }
            val hub = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.AGY) {
                    NativeServiceInventoryReader.hub(host.readInventory("/api/local/agy/hub/status"))
                }
            }
            val openCode = async {
                NativeServiceInventoryReader.query(RuntimeExecutionAgent.OPENCODE) {
                    NativeServiceInventoryReader.openCode(host.readInventory("/api/local/opencode/inventory"))
                }
            }
            codex.await() + claude.await() + hub.await() + openCode.await()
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
                    val retireHub = agyHubPreviewPort != null &&
                        (restart || rustHost?.isAlive != true)
                    val recoveryRuntime = if (retireHub) {
                        agyHubLock.withLock {
                            val previous = agyHubPreviewBinding?.plan?.environment
                            runCatching { stopLocalAgyHubLocked() }
                                .onFailure { Log.w(TAG, "AGY Hub stop before host restart failed; continuing host restart", it) }
                            previous
                        }
                    } else null
                    rustHostLock.withLock {
                        if (restart || rustHost?.let { !it.isAlive && !it.processExited } == true) {
                            rustHostPaused = true
                            stopRustHostLocked()
                        }
                        rustHostPaused = false
                        startRustHostLocked(app)
                    }
                    if (recoveryRuntime != null) {
                        agyHubLock.withLock {
                            if (agyHubPreviewBinding == null && localAgyEnabled(app) &&
                                supportsAgyHub(app, recoveryRuntime)) {
                                try {
                                    restartStandaloneHubLocked(app, recoveryRuntime)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    Log.w(TAG, "AGY Hub recovery failed; Rust host remains online", failure)
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e(TAG, "Rust host could not start", failure)
                    if (_rustHostStatus.value !is LocalServerStatus.Running) {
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
                    agyHubLock.withLock {
                        runCatching { stopLocalAgyHubLocked() }
                            .onFailure { Log.w(TAG, "AGY Hub stop before host shutdown failed; continuing host shutdown", it) }
                    }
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
        rustHost?.takeIf { it.isAlive }?.let {
            _rustHostStatus.value = LocalServerStatus.Running()
            return it
        }
        _rustHostStatus.value = LocalServerStatus.Starting
        try {
            rustHost?.close()
            val session = RustLocalBridge.startHost(context.applicationContext)
            rustHost = session
            _rustHostStatus.value = LocalServerStatus.Running()
            managerScope.launch {
                session.awaitExit()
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

    /**
     * Standalone Termux admission. Do not infer legacy retirement from an HTTP
     * timeout, a 404 or merely a missing executable. Confirm the old port and
     * process identities. Native Hub startup/failure is not a legacy owner.
     * This is a snapshot; the native HOME owner lock remains the write authority.
     * Do not acquire operationLock here: callers hold the native service lock.
     */
    internal fun standaloneTermuxWithoutLegacy(context: Context, port: Int): Boolean {
        if (port !in 1..65535 || AuthPreferences.isRemoteEndpoint() ||
            RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux ||
            !TermuxBridgeAssets.definitelyAbsent(context)) return false
        val identity = RuntimeEnvironments.current(context).identity
        fun ready(): Boolean =
            !AuthPreferences.isRemoteEndpoint() &&
                RuntimeEnvironments.current(context).identity == identity &&
                TermuxBridgeAssets.definitelyAbsent(context)
        return runCatching {
            ready() && compatibilityPortFree(port) && LegacyBridgeRetirement.processesAbsent(context) && ready()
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
                context.assets.list("bin")?.let { "agy_ide_bridge_linux.xz" !in it } == true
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
            // Start the public Android Rust host independently of any guest or Agent.
            rustHostLock.withLock {
                rustHostPaused = false
                startRustHostLocked(context.applicationContext)
            }
            val runtime = RuntimeEnvironments.current(context)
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
            // AGY Hub is lazy-started on demand (when entering AGY or explicitly restarting),
            // keeping cold app startup fast when using Terminal, Codex, Claude, or OpenCode.
            agyHubLock.withLock {
                if (localAgyEnabled(context)) {
                    if (forceRestart) {
                        if (supportsAgyHub(context, runtime)) {
                            try {
                                restartStandaloneHubLocked(context, runtime)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (hubFailure: Exception) {
                                Log.w(TAG, "[ServerManager] AGY Hub startup failed (Rust host remains online)", hubFailure)
                            }
                        }
                    }
                } else if (agyHubPreviewPort != null) {
                    runCatching { stopLocalAgyHubLocked() }
                }
            }
            // Keep legacy status aligned with Rust host so status badges never report Stopped while online.
            _status.value = _rustHostStatus.value
            LocalAuthSummary.refreshAsync(context)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Log.e(TAG, "[ServerManager] Could not start the bridge", failure)
            _status.value = LocalServerStatus.Error(failure.message ?: "桥接服务启动失败")
        }
    }

    /** On-demand lazy startup for AGY Hub when the user enters AGY chat or AGY settings. */
    fun ensureAgyHubStarted(context: Context) {
        if (!localAgyEnabled(context) || !rustHostAvailable(context)) return
        val app = context.applicationContext
        managerScope.launch {
            runCatching {
                agyHubLock.withLock {
                    if (!localAgyEnabled(app)) return@withLock
                    val phase = agyHubPreviewStatus.value.phase
                    if (agyHubPreviewBinding != null &&
                        phase in setOf(AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING)) {
                        return@withLock
                    }
                    val runtime = RuntimeEnvironments.current(app)
                    if (supportsAgyHub(app, runtime)) {
                        restartStandaloneHubLocked(app, runtime)
                    }
                }
            }.onFailure { failure ->
                if (failure !is CancellationException) {
                    Log.w(TAG, "[ServerManager] On-demand AGY Hub startup failed", failure)
                }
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
        runCatching { stopServerInternal() }
            .onFailure { Log.w(TAG, "AGY Hub stop during native shutdown failed; continuing host shutdown", it) }
        rustHostLock.withLock {
            rustHostPaused = true
            stopRustHostLocked()
        }
    }

    private suspend fun stopServerInternal() {
        _status.value = LocalServerStatus.Stopping
        try {
            agyHubLock.withLock { stopLocalAgyHubLocked() }
            _status.value = LocalServerStatus.Stopped(exitCode = 0)
        } catch (failure: Exception) {
            _status.value = LocalServerStatus.Error(failure.message ?: "Local Hub shutdown failed")
            throw failure
        }
    }

    /** Select the default for future executions; existing handles keep their runtime. */
    suspend fun applyLocalRuntimeSelection(apply: suspend () -> Unit) {
        check(!AuthPreferences.currentRemoteMode)
        apply()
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
            agyHubLock.withLock {
                val stale = agyHubPreviewBinding
                if (AuthPreferences.currentRemoteMode && stale?.plan?.runtime == previousRuntime) {
                    runCatching { stopLocalAgyHubLocked() }
                        .onFailure { Log.w(TAG, "AGY Hub cleanup for previous runtime failed", it) }
                }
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
        agyHubLock.withLock { restartStandaloneHubLocked(context, runtime) }
    }

    suspend fun stopSelectedAgyHub() = withContext(Dispatchers.IO) {
        agyHubLock.withLock { stopLocalAgyHubLocked() }
    }

    /** No compatibility bridge is started or required to bind a local Hub. */
    private suspend fun beginAgyHubLocked(context: Context, runtime: RuntimeEnvironment): RustAgyHubRuntime.Binding {
        check(localAgyEnabled(context)) { "Local AGY is not enabled" }
        check(agyHubPreviewPort == null)
        val uri = java.net.URI(AuthPreferences.currentHubUrl)
        check(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") && uri.port in 1..65535)
        val port = RustAgyHubRuntime.selectPort(uri.port)
        val launchStart = android.os.SystemClock.elapsedRealtime()
        agyHubLaunchElapsedMs = launchStart
        agyHubStartupMetrics = null
        agyHubContext = context.applicationContext
        agyHubPreviewPort = port
        publishAgyHubPreview(AgyHubPreviewPhase.STARTING)
        var bindAttempted = false
        try {
            return withContext(NonCancellable) {
                val cliName = RustAgyHubRuntime.cliName(context, runtime)
                val host = ensureRustHost(context)
                val plan = RustAgyHubRuntime.plan(context, runtime, cliName, port)
                val bindStart = android.os.SystemClock.elapsedRealtime()
                RustAgyHubRuntime.bind(host, plan) { bindAttempted = true }.also { binding ->
                    val bindTotalMs = android.os.SystemClock.elapsedRealtime() - bindStart
                    agyHubStartupMetrics = AgyHubStartupMetrics(
                        cliResolveMs = plan.cliResolveMs,
                        imagePrepareMs = binding.bindMetrics.imagePrepareMs,
                        imageCacheHit = binding.bindMetrics.imageCacheHit,
                        coreHandshakeMs = binding.bindMetrics.coreHandshakeMs,
                        bindTotalMs = bindTotalMs,
                    )
                    agyHubPreviewBinding = binding
                    agyHubPreferences(context).edit().putString("runtime_id", runtime.id).apply()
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
        } catch (failure: Exception) {
            // Release port reservation whenever no bound instance owns the port.
            if (!bindAttempted || RustAgyHubRuntime.portAvailable(port)) {
                agyHubPreviewPort = null
            }
            Log.w(TAG, "Rust Hub startup failed", failure)
            publishAgyHubPreview(AgyHubPreviewPhase.FAILED, error = failure.message ?: failure.javaClass.simpleName)
            throw failure
        }
    }

    /** Observe the actual native Hub process and RPC; explicit restart handles failures. */
    private fun observeAgyHubPreview(initial: RustAgyHubRuntime.Binding) {
        agyHubPreviewObserver?.cancel()
        agyHubPreviewObserver = managerScope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + 45_000L
            var ready = false
            while (isActive && agyHubPreviewBinding === initial) {
                var probeFailure: String? = null
                val status = try {
                    initial.probe()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    probeFailure = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    null
                }
                if (probeFailure == null && status != null) {
                    probeFailure = status.optString("probeError").takeIf { !status.isNull("probeError") && it.isNotBlank() }
                        ?: status.optString("error").takeIf { !status.isNull("error") && it.isNotBlank() }
                }
                val terminal = when {
                    !initial.session.isAlive || status?.optString("phase") == "failed" -> AgyHubPreviewPhase.FAILED
                    status?.optString("phase") in setOf("stopped", "exited") -> AgyHubPreviewPhase.EXITED
                    else -> null
                }
                val wasReady = ready
                var rpcFailure: String? = null
                val rpc = if (terminal == null && status != null) try {
                    initial.verifyRpc(includeAccountIdentity = wasReady, observation = status)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    rpcFailure = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    null
                } else null
                val observedError = rpcFailure ?: probeFailure
                agyHubLock.withLock {
                    if (agyHubPreviewBinding !== initial) return@launch
                    if (terminal != null) {
                        if (terminal == AgyHubPreviewPhase.FAILED) initial.plan.abandon()
                        publishAgyHubPreview(terminal, initial, error = observedError)
                    } else if (rpc != null) {
                        if (!ready) {
                            val totalMs = (android.os.SystemClock.elapsedRealtime() - agyHubLaunchElapsedMs).coerceAtLeast(0L)
                            agyHubStartupMetrics = agyHubStartupMetrics?.let { m ->
                                m.copy(readyMs = (totalMs - m.cliResolveMs - m.digestMs - m.bindTotalMs).coerceAtLeast(0L), totalMs = totalMs)
                            }
                            ready = true
                        }
                        publishAgyHubPreview(AgyHubPreviewPhase.READY, initial, rpc)
                    } else if (!ready) {
                        val phase = if (android.os.SystemClock.elapsedRealtime() >= deadline)
                            AgyHubPreviewPhase.UNREACHABLE else AgyHubPreviewPhase.STARTING
                        publishAgyHubPreview(phase, initial, error = observedError)
                    }
                }
                if (terminal != null) break
                if (!wasReady && ready && rpc?.loggedIn == true) continue
                delay(if (ready) 30_000L else 250L)
            }
        }
    }

    /** Requires the previous generation to have completed Runtime cleanup.
     * Rust compares the source digest during image preparation when recovering
     * the same binary. */
    private fun recoverAgyHubPreviewLocked(
        context: Context, previous: RustAgyHubRuntime.Binding, unchangedBinary: Boolean
    ): RustAgyHubRuntime.Binding {
        check(agyHubPreviewPort == previous.plan.port &&
            previous.selectionMatches(context) && isCurrentRustHost(previous.session))
        val status = previous.status()
        check(status.optString("phase") in setOf("stopped", "exited"))
        check(RustAgyHubRuntime.portAvailable(previous.plan.port))
        val runtime = previous.plan.environment
        val plan = RustAgyHubRuntime.plan(context, runtime,
            RustAgyHubRuntime.cliName(context, runtime), previous.plan.port)
        val expectedDigest = if (unchangedBinary) previous.bindMetrics.sourceSha256 else ""
        return RustAgyHubRuntime.bind(previous.session, plan, expectedDigest).also {
            agyHubPreviewBinding = it
            publishAgyHubPreview(AgyHubPreviewPhase.STARTING, it)
        }
    }

    /** Retry after confirmed cleanup; never fall back to the local Go owner. */
    private suspend fun restartStandaloneHubLocked(context: Context, runtime: RuntimeEnvironment) {
        withContext(NonCancellable) {
            try {
                stopLocalAgyHubLocked()
                beginAgyHubLocked(context, runtime)
            } catch (failure: Exception) {
                publishAgyHubPreview(AgyHubPreviewPhase.FAILED, error = failure.message ?: failure.javaClass.simpleName)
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
        var stopError: Exception? = null
        var ownerStopConfirmed = false
        try {
            if (binding != null && binding.session.isAlive) {
                binding.stop()
                ownerStopConfirmed = true
            } else {
                binding?.plan?.abandon()
                val host = rustHost
                if (host?.isAlive == true) {
                    val status = host.agyHubStatus()
                    if (status.optBoolean("bound")) {
                        val stopped = host.agyHubRequest("stop", status.getLong("generation"))
                        check(stopped.optString("phase") in setOf("stopped", "exited")) {
                            "AGY Hub 未确认退出 (${stopped.optString("phase")})"
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            stopError = failure
            Log.w(TAG, "AGY Hub stop request failed", failure)
        }
        // A generation-scoped stop also attests guest cleanup. A different
        // process may acquire the released port immediately; it is not our owner.
        // The next startup selects an available port independently.
        val portFree = ownerStopConfirmed || withTimeoutOrNull(5_000L) {
            while (!RustAgyHubRuntime.portAvailable(port)) delay(250)
            true
        } == true
        if (portFree) {
            agyHubPreviewBinding = null
            publishAgyHubPreview(AgyHubPreviewPhase.STOPPED)
            return
        }
        throw IllegalStateException(
            stopError?.message ?: "AGY Hub 端口 $port 仍被占用，停止尚未确认",
            stopError
        )
    }

    private suspend fun stopLocalAgyHubLocked() {
        if (agyHubPreviewPort == null) return
        try {
            stopAgyHubPreviewLocked()
            agyHubPreviewPort = null
            publishAgyHubPreview(AgyHubPreviewPhase.STOPPED)
        } catch (failure: Exception) {
            publishAgyHubPreview(
                AgyHubPreviewPhase.FAILED,
                agyHubPreviewBinding,
                error = failure.message ?: failure.javaClass.simpleName
            )
            throw failure
        }
    }

    /** Caller owns the AGY idle-session gate. An explicit install may activate
     * AGY when the current environment supports it and the user enabled AGY. */
    suspend fun applySelectedAgyRelease(context: Context, origin: RuntimeEnvironmentIdentity,
        startIfStopped: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            agyHubLock.withLock {
                check(!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin) {
                    "运行环境已切换，请重新检查"
                }
                val selected = agyHubPreviewBinding
                if (selected != null && selected.plan.runtime != origin) return@withLock false
                if (!localAgyEnabled(context) || (selected == null && !startIfStopped &&
                    agyHubPreviewStatus.value.phase != AgyHubPreviewPhase.FAILED)) return@withLock false
                val runtime = RuntimeEnvironments.current(context)
                if (runtime is RuntimeEnvironment.Termux) {
                    val configured = AuthPreferences.getInstance(context).getAgyBinaryPathSync().trim()
                    if (configured.isNotEmpty() && configured != AuthPreferences.DEFAULT_AGY_BINARY_PATH && configured != "agy")
                        return@withLock false
                }
                val envAgy = SharedTools.inspectCurrentEnvironmentCli(context, "agy")
                check(envAgy?.installed == true && envAgy.compatible) { "当前环境未安装兼容的 AGY CLI，请先从软件仓库导入" }
                val version = envAgy.version
                if (version != null && selected?.plan?.componentVersion == version &&
                    agyHubPreviewStatus.value.phase in setOf(AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING))
                    return@withLock false
                check(!RuntimeBridgeHooks.agyTasksRunning()) { "请先结束正在运行的 AGY 任务" }
                restartStandaloneHubLocked(context, runtime)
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
                agyHubPreviewBinding?.plan?.runtime == origin && agyHubPreviewStatus.value.phase in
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
        runCatching { stopServerInternal() }
            .onFailure { Log.w(TAG, "Previous Hub stop before restart failed", it) }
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
            restartLocalLocked(context)
        }
    }
}
