package com.agclio.data.local

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reusable Android-side lifecycle coordinator for Rust-hosted HTTP daemons
 * (`/api/local/<id>/{bind,status,stop}`).
 *
 * Directly reuses [RuntimeBindingInventory], [RuntimeEnvironments.SupervisedTicket],
 * [LocalServerManager.ensureRustHost], and [RustLocalBridge.Session.call] so individual
 * daemon facades only declare their [Spec] and expose typed public APIs.
 */
internal class RustManagedDaemon(
    val spec: Spec,
    private val onStateChanged: (State) -> Unit = {},
) {
    data class Spec(
        val id: String,
        val displayName: String,
        val cliName: String,
        val processLabel: String = cliName,
        val npmPackage: String,
        val apiPrefix: String,
        val defaultPort: Int,
        val logPrefix: String = "$id-startup",
        val leaseThreadName: String = "$id-stdio-lease",
        val bindTimeoutSeconds: Long = 90L,
        val statusTimeoutSeconds: Long = 15L,
        val stopTimeoutSeconds: Long = 60L,
        val maxRecentLogLines: Int = 80,
        val strippedEnvKeys: Set<String> = emptySet(),
        val defaultEnv: (RuntimeEnvironment) -> Map<String, String> = { emptyMap() },
        val defaultEnvForRuntime: ((Context, RuntimeEnvironment, String) -> Map<String, String>)? = null,
        val buildArgv: (binary: String, port: Int) -> List<String>,
        val buildArgvForRuntime: ((Context, RuntimeEnvironment, String, Int) -> List<String>)? = null,
        val customInstall: (suspend (
            context: Context,
            runtime: RuntimeEnvironment,
            forceUpdate: Boolean,
            baseEnv: Map<String, String>,
            onProgressLine: suspend (String) -> Unit,
        ) -> Result<String>?)? = null,
    )

    enum class Phase { STOPPED, INSTALLING, STARTING, RUNNING, ERROR }

    data class State(
        val phase: Phase = Phase.STOPPED,
        val installed: Boolean = false,
        val binaryPath: String? = null,
        val runtimeId: String? = null,
        val baseUrl: String? = null,
        val authority: String? = null,
        val callbackOrigin: String? = null,
        val port: Int? = null,
        val error: String? = null,
        val recentLogs: List<String> = emptyList(),
        // A fresh or failed probe is not evidence that the CLI is absent.
        val missingExecutable: Boolean = false,
    )

    data class NativeSession(
        val runtimeId: String,
        val executionId: String,
        val generation: String,
        val port: Int,
        val baseUrl: String,
        val authority: String,
        val callbackOrigin: String,
        val launchUrl: String?,
        val launchToken: String,
        val profile: String?,
    )

    private data class BindResult(
        val host: RustLocalBridge.Session,
        val session: NativeSession,
        val reused: Boolean,
        val logFile: File,
    )

    private data class NativeStatus(
        val running: Boolean,
        val runtimeId: String,
        val host: RustLocalBridge.Session? = null,
        val session: NativeSession? = null,
    )

    private class Binding(
        val session: NativeSession,
        val host: RustLocalBridge.Session,
        val exited: AtomicBoolean,
        val logFile: File,
    ) {
        val executionId: String get() = session.executionId
        val live: Boolean get() = !exited.get() && host.isAlive && LocalServerManager.isCurrentRustHost(host)
    }

    private class Slot : RuntimeBindingSlot<Binding>()

    private val tag = "RustManagedDaemon[${spec.id}]"
    private val lifecycleMutex = Mutex()
    private val logRing = RustHostProcessLease.RedactedLogRing(spec.maxRecentLogLines)
    private val binaryCache = ConcurrentHashMap<String, String>()
    @Volatile
    private var lastInstallLogPublishMs = 0L

    private val inventory = RuntimeBindingInventory<Binding, Slot, RustLocalBridge.Session>(
        create = ::Slot,
        ownerOf = Binding::host,
        ownerExited = { it.processExited },
        runtimeIdOf = { it.session.runtimeId },
        terminated = { it.exited.get() },
    )

    private val statePublicationLock = Any()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    val bindingRevision = inventory.bindingRevision

    fun currentSession(runtimeId: String? = null): NativeSession? = currentBinding(runtimeId)?.session

    fun currentSupportedRuntime(context: Context, runtimeId: String? = null): RuntimeEnvironment? {
        val current = if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return null
        return current.takeIf {
            it.isInstalled && it.supportsStdio &&
                (it is RuntimeEnvironment.IndependentLinux || it is RuntimeEnvironment.Termux)
        }
    }

    fun resolveBinary(context: Context, runtime: RuntimeEnvironment): String? =
        resolveManagedDaemonBinary(context, runtime, spec.cliName, binaryCache) { sanitizedBaseEnv(runtime) }

    /** Probes CLI installation and syncs running state for the active runtime from the Rust host. */
    suspend fun probe(context: Context): State = withContext(Dispatchers.IO) {
        val runtime = currentSupportedRuntime(context)
        val before = _state.value

        val installation = runtime?.let { SharedTools.inspectSelectedCli(context, it, spec.cliName) }
        val binary = installation?.takeIf { it.installed }?.path
        val nativeStatus = runtime?.let {
            runCatching { queryStatus(context, it.id, ensureHost = false) }.getOrNull()
        }
        val nativeSession = nativeStatus?.takeIf { it.running }?.session
        val nativeHost = nativeStatus?.host
        if (currentSupportedRuntime(context)?.identity != runtime?.identity) return@withContext _state.value

        // A passive read started before an install/stop/start transition
        // cannot replace the newer explicit outcome with stale inventory.
        if (_state.value !== before) return@withContext _state.value
        val current = before
        val sameRuntime = current.runtimeId == runtime?.id
        val updated = if (runtime != null && nativeSession != null && nativeHost != null) {
            val binding = syncBinding(context, nativeHost, nativeSession)
            runningState(
                session = nativeSession,
                installed = binary != null || (sameRuntime && current.installed),
                binaryPath = binary ?: current.binaryPath.takeIf { sameRuntime },
                recentLogs = readRecentLogs(binding.logFile).ifEmpty { snapshotLogs() },
            )
        } else {
            if (runtime != null && nativeStatus != null && !nativeStatus.running) {
                clearBinding(runtime.id)?.exited?.set(true)
            }
            val active = runtime?.let { currentBinding(it.id) }
            val nextPhase = when {
                active != null -> Phase.RUNNING
                sameRuntime && (current.phase == Phase.INSTALLING || current.phase == Phase.STARTING) -> current.phase
                else -> Phase.STOPPED
            }
            current.copy(
                phase = nextPhase,
                installed = installation?.installed ?: (sameRuntime && current.installed),
                missingExecutable = installation?.installed == false && nextPhase == Phase.STOPPED,
                binaryPath = if (installation == null && sameRuntime) current.binaryPath else binary,
                runtimeId = runtime?.id,
                baseUrl = active?.session?.baseUrl,
                authority = active?.session?.authority,
                callbackOrigin = active?.session?.callbackOrigin,
                port = active?.session?.port,
                error = if (sameRuntime) current.error else null,
            )
        }
        publishState(updated, expected = before)
    }

    /** Installs or updates [Spec.npmPackage] inside the active supported runtime. */
    suspend fun install(
        context: Context,
        forceUpdate: Boolean = false,
        onProgressLine: suspend (String) -> Unit = {},
        targetRuntime: RuntimeEnvironment? = null,
    ): Result<String> = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val runtime = targetRuntime ?: currentSupportedRuntime(context)
                ?: return@withContext Result.failure(IOException(UNSUPPORTED_RUNTIME_MSG))

            clearLogs()
            lastInstallLogPublishMs = 0L
            appendLog("准备在 ${runtime.id} 中安装 ${spec.npmPackage}...")
            publishState(_state.value.copy(phase = Phase.INSTALLING, missingExecutable = false, runtimeId = runtime.id, error = null, recentLogs = snapshotLogs()))
            binaryCache.remove(runtime.id)
            val progress: suspend (String) -> Unit = { line ->
                publishInstallLogLine(line)
                onProgressLine(line)
            }
            val outcome = try {
                spec.customInstall?.invoke(context, runtime, forceUpdate, sanitizedBaseEnv(runtime), progress)
                    ?: installInRuntime(context, runtime, progress)
            } catch (cancelled: CancellationException) {
                publishState(_state.value.copy(
                    phase = if (currentBinding(runtime.id) != null) Phase.RUNNING else Phase.STOPPED,
                    runtimeId = runtime.id,
                ))
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            outcome.fold(
                onSuccess = { binary ->
                    publishState(
                        _state.value.copy(
                            phase = if (currentBinding(runtime.id) != null) Phase.RUNNING else Phase.STOPPED,
                            installed = true,
                            binaryPath = binary,
                            runtimeId = runtime.id,
                            error = null,
                            recentLogs = snapshotLogs(),
                        )
                    )
                    Result.success(binary)
                },
                onFailure = { failure ->
                    if (failure is CancellationException) {
                        publishState(_state.value.copy(
                            phase = if (currentBinding(runtime.id) != null) Phase.RUNNING else Phase.STOPPED,
                            runtimeId = runtime.id,
                        ))
                        throw failure
                    }
                    failInstall(failure.message ?: "安装 ${spec.npmPackage} 异常")
                },
            )
        }
    }

    /**
     * Ensures the Rust-hosted daemon is running for the current supported runtime.
     * Always resolves the active runtime first and isolates bindings per runtimeId without stopping other environments.
     */
    /**
     * Pre-warms the daemon during app launch if and only if the CLI is already installed
     * in the active supported runtime. Never downloads/installs packages and never flips
     * UI state into [Phase.ERROR] when the CLI is absent.
     */
    suspend fun prewarmIfInstalled(
        context: Context,
        preferredPort: Int = spec.defaultPort,
        restart: Boolean = false,
        hostProvider: (suspend () -> RustLocalBridge.Session)? = null,
        runtimeId: String = RuntimeEnvironments.current(context).id,
        storageProfile: String? = null,
        stillRequested: () -> Boolean = { true },
    ): NativeSession? = withContext(Dispatchers.IO) {
        val runtime = currentSupportedRuntime(context, runtimeId) ?: return@withContext null
        if (!stillRequested() || resolveBinary(context, runtime) == null) return@withContext null
        val existing = currentSession(runtimeId)
        if (restart && (storageProfile == null || existing != null)) {
            restart(context, preferredPort = preferredPort, hostProvider = hostProvider, runtimeId = runtimeId,
                storageProfile = storageProfile, expected = existing, stillRequested = stillRequested)
        } else {
            ensureStarted(
                context = context,
                preferredPort = preferredPort,
                autoInstallIfMissing = false,
                hostProvider = hostProvider,
                runtimeId = runtimeId,
                storageProfile = storageProfile,
                stillRequested = stillRequested,
            )
        }
    }

    suspend fun ensureStarted(
        context: Context,
        preferredPort: Int = spec.defaultPort,
        autoInstallIfMissing: Boolean = false,
        hostProvider: (suspend () -> RustLocalBridge.Session)? = null,
        runtimeId: String? = null,
        storageProfile: String? = null,
        stillRequested: () -> Boolean = { true },
    ): NativeSession = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            check(stillRequested()) { "Daemon owner changed" }
            val runtime = currentSupportedRuntime(context, runtimeId)
            if (runtime == null) {
                publishState(disconnectedCopy(Phase.ERROR, error = UNSUPPORTED_RUNTIME_MSG, runtimeId = null, port = null))
                throw IOException(UNSUPPORTED_RUNTIME_MSG)
            }

            currentBinding(runtime.id)?.let {
                check(storageProfile == null || it.session.profile == storageProfile) { "Daemon belongs to another storage profile" }
                return@withContext it.session
            }

            // Reuse an already-live Rust-hosted daemon in this runtime without re-spawning.
            val existingStatus = runCatching { queryStatus(context, runtime.id, ensureHost = false) }.getOrNull()
            val existingSession = existingStatus?.takeIf { it.running }?.session
            val existingHost = existingStatus?.host
            check(stillRequested()) { "Daemon owner changed" }
            if (existingSession != null && existingHost != null) {
                check(storageProfile == null || existingSession.profile == storageProfile) { "Daemon belongs to another storage profile" }
                val binary = resolveBinary(context, runtime)
                val binding = syncBinding(context, existingHost, existingSession)
                publishState(
                    runningState(
                        session = existingSession,
                        installed = binary != null,
                        binaryPath = binary,
                        recentLogs = readRecentLogs(binding.logFile).ifEmpty { snapshotLogs() },
                    )
                )
                return@withContext existingSession
            }

            var binary = if (autoInstallIfMissing) resolveBinary(context, runtime)
                else RuntimeEnvironments.resolveManagedCli(runtime, spec.cliName)
            if (binary == null && autoInstallIfMissing) {
                clearLogs()
                lastInstallLogPublishMs = 0L
                appendLog("准备在 ${runtime.id} 中安装 ${spec.npmPackage}...")
                publishState(_state.value.copy(phase = Phase.INSTALLING, missingExecutable = false, runtimeId = runtime.id, error = null, recentLogs = snapshotLogs()))
                val progress: suspend (String) -> Unit = { publishInstallLogLine(it) }
                val customResult = spec.customInstall?.invoke(
                    context, runtime, false, sanitizedBaseEnv(runtime), progress
                )
                binary = (customResult ?: installInRuntime(context, runtime, progress)).getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    val msg = failure.message ?: "安装 ${spec.npmPackage} 失败"
                    failInstall(msg)
                    throw IOException(msg, failure)
                }
            }
            val launchBinary = binary ?: spec.cliName

            clearLogs()
            appendLog("Binding Rust-hosted ${spec.processLabel} (${runtime.id})")
            publishState(State(phase = Phase.STARTING, installed = true, binaryPath = launchBinary, runtimeId = runtime.id, port = preferredPort, recentLogs = snapshotLogs()))

            val exitedFlag = AtomicBoolean(false)
            try {
                val bound = bind(context, runtime, launchBinary, preferredPort, hostProvider, storageProfile, stillRequested) {
                    if (exitedFlag.compareAndSet(false, true)) handleBindingExited(runtime.id, exitedFlag)
                }
                inventory.setBinding(inventory.instance(runtime.id), Binding(bound.session, bound.host, exitedFlag, bound.logFile))
                if (exitedFlag.get()) {
                    handleBindingExited(runtime.id, exitedFlag)
                    throw IOException("${spec.processLabel} 进程启动后立即退出")
                }

                val session = bound.session
                publishState(runningState(session, installed = true, binaryPath = launchBinary, recentLogs = readRecentLogs(bound.logFile).ifEmpty { snapshotLogs() }))
                Log.d(tag, "${spec.processLabel} ready at ${session.baseUrl} (runtime=${session.runtimeId}, reused=${bound.reused})")
                session
            } catch (failure: CancellationException) {
                publishState(disconnectedCopy(Phase.STOPPED, error = null, recentLogs = snapshotLogs()))
                throw failure
            } catch (failure: Throwable) {
                val msg = failure.message ?: "${spec.processLabel} 启动失败"
                val recentLogs = readRecentLogs(startupLogFile(context, runtime.id)).ifEmpty { snapshotLogs() }
                publishState(disconnectedCopy(Phase.ERROR, error = msg, recentLogs = recentLogs))
                throw if (failure is IOException) failure else IOException(msg, failure)
            }
        }
    }

    /**
     * Stops the daemon binding for [runtimeId], or all tracked daemon bindings when [runtimeId] is null.
     * Stopping a specific runtime leaves instances running in other environments untouched.
     */
    suspend fun stop(
        runtimeId: String? = null,
        expected: NativeSession? = null,
        stillRequested: () -> Boolean = { true },
        expectedHost: RustLocalBridge.Session? = null,
        nativeExecutionId: String? = null,
    ) = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            check(stillRequested()) { "Daemon owner changed" }
            if (expected != null) check(runtimeId == expected.runtimeId && currentSession(runtimeId) == expected) { "Daemon generation changed" }
            if (expectedHost != null) {
                val target = checkNotNull(runtimeId)
                check(LocalServerManager.isCurrentRustHost(expectedHost)) { "Daemon owner changed" }
                // Use the captured native owner, not a lookup on whichever host is active later.
                if (!stopRemote(target, nativeExecutionId, expectedHost)) {
                    val status = expectedHost.call("${spec.apiPrefix}/status", JSONObject().put("runtime_id", target),
                        timeoutSeconds = spec.stopTimeoutSeconds)
                    check(status.getBoolean("ok") && status.getString("runtime_id") == target && !status.getBoolean("running")) {
                        "Native daemon stop was not confirmed"
                    }
                }
                check(stillRequested() && LocalServerManager.isCurrentRustHost(expectedHost)) { "Daemon owner changed" }
            }
            val targets = mutableListOf<Pair<String, String?>>()
            if (runtimeId != null) {
                val slot = inventory[runtimeId]
                val binding = slot?.binding
                if (binding != null) {
                    binding.exited.set(true)
                    if (slot.binding === binding) inventory.setBinding(slot, null)
                    targets.add(runtimeId to binding.executionId)
                } else {
                    targets.add(runtimeId to null)
                }
                if (_state.value.runtimeId == runtimeId) {
                    publishState(disconnectedCopy(Phase.STOPPED, error = null))
                }
            } else {
                val fallbackRuntimeId = _state.value.runtimeId
                publishState(disconnectedCopy(Phase.STOPPED, error = null))
                val seenRuntimes = mutableSetOf<String>()
                for (slot in inventory.values.toList()) {
                    val binding = slot.binding ?: continue
                    binding.exited.set(true)
                    if (slot.binding === binding) inventory.setBinding(slot, null)
                    seenRuntimes.add(binding.session.runtimeId)
                    targets.add(binding.session.runtimeId to binding.executionId)
                }
                if (!fallbackRuntimeId.isNullOrBlank() && fallbackRuntimeId !in seenRuntimes) {
                    targets.add(fallbackRuntimeId to null)
                }
            }
            if (expectedHost != null) return@withContext
            for ((targetRuntimeId, executionId) in targets) {
                if (expected != null) {
                    check(stopRemote(targetRuntimeId, executionId)) { "Daemon was not stopped" }
                } else runCatching { stopRemote(targetRuntimeId, executionId) }
                    .onFailure { Log.w(tag, "Failed to stop Rust-hosted ${spec.id} ($targetRuntimeId): ${it.message}") }
            }
        }
    }

    /** Restarts only the daemon in the currently active runtime environment, leaving other environments running. */
    suspend fun restart(
        context: Context,
        preferredPort: Int = spec.defaultPort,
        hostProvider: (suspend () -> RustLocalBridge.Session)? = null,
        runtimeId: String = RuntimeEnvironments.current(context).id,
        storageProfile: String? = null,
        expected: NativeSession? = null,
        stillRequested: () -> Boolean = { true },
    ): NativeSession {
        check(stillRequested()) { "Daemon owner changed" }
        check(storageProfile == null || expected == null || expected.profile == storageProfile) { "Daemon belongs to another storage profile" }
        if (expected != null) {
            stop(runtimeId, expected = expected, stillRequested = stillRequested)
        } else if (storageProfile == null) {
            stop(runtimeId, stillRequested = stillRequested)
        }
        // A scoped restart must never stop an unverified or another profile's daemon.
        check(stillRequested()) { "Daemon owner changed" }
        return ensureStarted(context, preferredPort = preferredPort, hostProvider = hostProvider,
            runtimeId = runtimeId, storageProfile = storageProfile, stillRequested = stillRequested)
    }

    private suspend fun installInRuntime(
        context: Context,
        runtime: RuntimeEnvironment,
        onProgressLine: suspend (String) -> Unit,
    ): Result<String> = installManagedDaemonNpmPackage(
        context = context,
        runtime = runtime,
        spec = spec,
        baseEnv = sanitizedBaseEnv(runtime),
        resolveBinary = ::resolveBinary,
        onProgressLine = onProgressLine,
    )

    private suspend fun bind(
        context: Context,
        runtime: RuntimeEnvironment,
        binary: String,
        preferredPort: Int,
        hostProvider: (suspend () -> RustLocalBridge.Session)? = null,
        storageProfile: String? = null,
        stillRequested: () -> Boolean = { true },
        onTerminal: (() -> Unit)?,
    ): BindResult {
        val app = context.applicationContext
        check(LocalServerManager.rustHostAvailable(app)) { "Rust Local Bridge 不可用，无法托管启动 ${spec.displayName}" }
        return RuntimeEnvironments.withUse(runtime) {
            val startMs = SystemClock.elapsedRealtime()
            val port = selectLoopbackPort(preferredPort)
            val logFile = startupLogFile(app, runtime.id)
            runCatching { logFile.parentFile?.mkdirs() }

            val (host, plan) = coroutineScope {
                val pendingHost = async { hostProvider?.invoke() ?: LocalServerManager.ensureRustHost(app) }
                val builtPlan = runtime.buildLaunchPlan(
                    RuntimeLaunchRequest(
                        argv = spec.buildArgvForRuntime?.invoke(app, runtime, binary, port)
                            ?: spec.buildArgv(binary, port),
                        workingDirectory = runtime.homePath,
                        environment = sanitizedBaseEnv(runtime, context, storageProfile),
                        storageProfile = storageProfile,
                    )
                )
                pendingHost.await() to builtPlan
            }
            val prepMs = SystemClock.elapsedRealtime() - startMs

            val sanitizedPlanEnv = if (spec.strippedEnvKeys.isEmpty()) plan.envMap
            else plan.envMap.filterKeys { it !in spec.strippedEnvKeys }

            try {
                val bindStartMs = SystemClock.elapsedRealtime()
                val lease = RustHostProcessLease.bindWithLease(
                    context = app,
                    runtime = runtime,
                    host = host,
                    leaseThreadName = spec.leaseThreadName,
                    checkActive = { check(stillRequested()) { "Daemon owner changed" } },
                    onTerminal = onTerminal,
                    onFailureCleanup = { executionId, _ ->
                        host.call(
                            "${spec.apiPrefix}/stop",
                            JSONObject().put("runtime_id", runtime.id).put("execution_id", executionId),
                            timeoutSeconds = spec.stopTimeoutSeconds,
                        )
                    },
                    executionIdOf = { it.executionId },
                ) { executionId ->
                    val launch = JSONObject()
                        .put("runtime_id", runtime.id)
                        .put("execution_id", executionId)
                        .put("argv", JSONArray(plan.execArgv))
                        .put("cwd", plan.cwd)
                        .put("env", JSONObject(sanitizedPlanEnv))
                        .put("log", logFile.absolutePath)
                        .put("port", port)
                    val response = host.call("${spec.apiPrefix}/bind", launch, timeoutSeconds = spec.bindTimeoutSeconds)
                    parseNativeSession(response, runtime.id, executionId, port)
                        ?: throw IOException("Rust host 返回的 ${spec.displayName} 绑定信息不完整")
                }
                val bindMs = SystemClock.elapsedRealtime() - bindStartMs
                val session = lease.result
                try {
                    check(storageProfile == null || session.profile == storageProfile) {
                        "Daemon belongs to another storage profile"
                    }
                    check(stillRequested()) { "Daemon owner changed" }
                } catch (failure: Throwable) {
                    if (!lease.reused) {
                        withContext(NonCancellable) {
                            runCatching {
                                host.call(
                                    "${spec.apiPrefix}/stop",
                                    JSONObject().put("runtime_id", runtime.id).put("execution_id", lease.executionId),
                                    timeoutSeconds = spec.stopTimeoutSeconds,
                                )
                            }.onFailure(failure::addSuppressed)
                        }
                    }
                    throw failure
                }
                Log.d(tag, "[Timing] runtime=${runtime.id} prepMs=$prepMs bindMs=$bindMs reused=${lease.reused} totalMs=${SystemClock.elapsedRealtime() - startMs}")
                BindResult(host, session, lease.reused, logFile)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                throw RustHostProcessLease.enrichStartupFailure(failure, logFile)
            }
        }
    }

    private suspend fun queryStatus(context: Context, runtimeId: String, ensureHost: Boolean): NativeStatus {
        val host = (if (ensureHost) LocalServerManager.ensureRustHost(context.applicationContext)
        else LocalServerManager.activeRustHost())
            ?: return NativeStatus(running = false, runtimeId = runtimeId)
        val response = host.call("${spec.apiPrefix}/status", JSONObject().put("runtime_id", runtimeId), timeoutSeconds = spec.statusTimeoutSeconds)
        val running = response.optBoolean("running", false)
        val session = if (running) parseNativeSession(response, runtimeId, "", spec.defaultPort) else null
        return NativeStatus(
            running = running && session != null,
            runtimeId = session?.runtimeId ?: response.optNonBlankString("runtime_id") ?: runtimeId,
            host = host,
            session = session,
        )
    }

    private fun stopRemote(
        runtimeId: String, executionId: String?, expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = expectedHost ?: LocalServerManager.localHostForCleanup() ?: return false
        val body = JSONObject().put("runtime_id", runtimeId).apply {
            if (!executionId.isNullOrBlank()) put("execution_id", executionId)
        }
        val receipt = host.call("${spec.apiPrefix}/stop", body, timeoutSeconds = spec.stopTimeoutSeconds)
        return if (expectedHost != null) receipt.getBoolean("stopped") else receipt.optBoolean("stopped", true)
    }

    private fun currentBinding(runtimeId: String?): Binding? =
        if (runtimeId != null) {
            inventory[runtimeId]?.binding?.takeIf { it.live }
        } else {
            _state.value.runtimeId?.let { inventory[it]?.binding?.takeIf { b -> b.live } }
                ?: inventory.values.firstNotNullOfOrNull { it.binding?.takeIf { b -> b.live } }
        }

    private fun syncBinding(context: Context, host: RustLocalBridge.Session, session: NativeSession): Binding {
        val slot = inventory.instance(session.runtimeId)
        val existing = slot.binding
        if (existing != null && existing.live && existing.host === host && existing.executionId == session.executionId) {
            return existing
        }
        return Binding(session, host, AtomicBoolean(false), startupLogFile(context, session.runtimeId))
            .also { inventory.setBinding(slot, it) }
    }

    internal fun recoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> =
        inventory.values.mapNotNullTo(mutableSetOf()) { slot ->
            val binding = slot.binding ?: return@mapNotNullTo null
            if (binding.host === host && binding.live) binding.session.runtimeId else null
        }

    internal fun retireHostBindings(host: RustLocalBridge.Session?) {
        if (host == null) return
        var affectedCurrent = false
        val currentRuntimeId = _state.value.runtimeId
        for (slot in inventory.values.toList()) {
            val binding = slot.binding ?: continue
            if (binding.host !== host) continue
            binding.exited.set(true)
            if (slot.binding === binding) inventory.setBinding(slot, null)
            if (currentRuntimeId == binding.session.runtimeId) affectedCurrent = true
        }
        if (affectedCurrent && _state.value.phase != Phase.STOPPED) {
            publishState(disconnectedCopy(Phase.STOPPED, error = null))
        }
    }

    private fun clearBinding(runtimeId: String, expectedExitedFlag: AtomicBoolean? = null): Binding? {
        val slot = inventory[runtimeId] ?: return null
        val current = slot.binding ?: return null
        if (expectedExitedFlag != null && current.exited !== expectedExitedFlag) return null
        inventory.setBinding(slot, null)
        return current
    }

    private fun handleBindingExited(runtimeId: String, exitedFlag: AtomicBoolean) {
        val cleared = clearBinding(runtimeId, expectedExitedFlag = exitedFlag) ?: return
        val previous = _state.value
        if (previous.runtimeId != runtimeId) return
        val recentLogs = readRecentLogs(cleared.logFile).takeIf { it.isNotEmpty() } ?: previous.recentLogs
        val stopped = previous.phase == Phase.STOPPED
        publishState(
            disconnectedCopy(
                phase = if (stopped) Phase.STOPPED else Phase.ERROR,
                error = if (stopped) null else "${spec.processLabel} 进程已退出",
                recentLogs = recentLogs,
            )
        )
    }

    private fun failInstall(message: String): Result<String> {
        appendLog("Install failed: $message")
        publishState(_state.value.copy(phase = Phase.ERROR, error = message, recentLogs = snapshotLogs()))
        return Result.failure(IOException(message))
    }

    private fun runningState(
        session: NativeSession,
        installed: Boolean,
        binaryPath: String?,
        recentLogs: List<String>,
    ): State = State(
        phase = Phase.RUNNING,
        installed = installed,
        binaryPath = binaryPath,
        runtimeId = session.runtimeId,
        baseUrl = session.baseUrl,
        authority = session.authority,
        callbackOrigin = session.callbackOrigin,
        port = session.port,
        error = null,
        recentLogs = recentLogs,
    )

    private fun disconnectedCopy(
        phase: Phase,
        error: String?,
        runtimeId: String? = _state.value.runtimeId,
        port: Int? = _state.value.port,
        recentLogs: List<String> = _state.value.recentLogs,
    ): State = _state.value.copy(
        phase = phase,
        runtimeId = runtimeId,
        missingExecutable = false,
        baseUrl = null,
        authority = null,
        callbackOrigin = null,
        port = port,
        error = error,
        recentLogs = recentLogs,
    )

    private fun publishState(next: State, expected: State? = null): State = synchronized(statePublicationLock) {
        if (expected != null && _state.value !== expected) return@synchronized _state.value
        _state.value = next
        onStateChanged(_state.value)
        _state.value
    }

    private fun sanitizedBaseEnv(runtime: RuntimeEnvironment, context: Context? = null, storageProfile: String? = null): Map<String, String> =
        runtime.processEnvironmentDefaults().toMutableMap().apply {
            spec.strippedEnvKeys.forEach(::remove)
            spec.defaultEnv(runtime).forEach { (k, v) -> putIfAbsent(k, v) }
            if (context != null) {
                spec.defaultEnvForRuntime?.invoke(context, runtime, storageProfile ?: AgentPersistentStorage.activeProfile(context))?.forEach { (k, v) ->
                    if (storageProfile != null && k == "DSH_HOME") put(k, v) else putIfAbsent(k, v)
                }
            }
        }

    private fun startupLogFile(context: Context, runtimeId: String): File {
        val safeId = runtimeId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(context.applicationContext.cacheDir, "${spec.logPrefix}-$safeId.log")
    }

    private fun readRecentLogs(log: File, maxLines: Int = spec.maxRecentLogLines): List<String> =
        RustHostProcessLease.readRecentLogLines(log, maxLines = maxLines)

    private fun parseNativeSession(
        json: JSONObject,
        fallbackRuntimeId: String,
        fallbackExecutionId: String,
        fallbackPort: Int,
    ): NativeSession? {
        val runtimeId = json.optNonBlankString("runtime_id") ?: fallbackRuntimeId
        val executionId = json.optNonBlankString("execution_id") ?: fallbackExecutionId
        val generation = json.opt("generation")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() } ?: ""
        val launchUrl = json.optNonBlankString("launch_url")
        val rawBaseUrl = json.optNonBlankString("base_url")
        val parsedUri = (launchUrl ?: rawBaseUrl)?.let { runCatching { URI(it) }.getOrNull() }
        val port = json.optInt("port", -1).takeIf { it > 0 } ?: parsedUri?.port?.takeIf { it > 0 } ?: fallbackPort
        val authority = "${parsedUri?.host?.takeIf { it.isNotBlank() } ?: "127.0.0.1"}:$port"
        val baseUrl = rawBaseUrl?.trimEnd('/') ?: "${parsedUri?.scheme?.takeIf { it.isNotBlank() } ?: "http"}://$authority"
        if (baseUrl.isBlank()) return null
        return NativeSession(
            runtimeId = runtimeId,
            executionId = executionId,
            generation = generation,
            port = port,
            baseUrl = baseUrl,
            authority = authority,
            callbackOrigin = baseUrl,
            launchUrl = launchUrl,
            launchToken = launchUrl?.let(::extractLaunchToken).orEmpty(),
            profile = json.optNonBlankString("profile"),
        )
    }

    private fun appendLog(line: String) = logRing.append(line)

    private fun publishInstallLogLine(line: String) {
        logRing.append(line)
        val now = SystemClock.elapsedRealtime()
        if (now - lastInstallLogPublishMs >= 250L || _state.value.recentLogs.isEmpty()) {
            lastInstallLogPublishMs = now
            val current = _state.value
            if (current.phase == Phase.INSTALLING) {
                publishState(current.copy(recentLogs = logRing.snapshot()))
            }
        }
    }

    private fun clearLogs() = logRing.clear()

    private fun snapshotLogs(): List<String> = logRing.snapshot()

    companion object {
        const val UNSUPPORTED_RUNTIME_MSG = "本地 Linux / Termux 运行环境未安装或不支持 stdio"

        fun redactSensitive(line: String): String = RustHostProcessLease.redactSensitive(line)

        fun selectLoopbackPort(preferredPort: Int): Int = RustHostProcessLease.selectLoopbackPort(preferredPort)

        fun extractLaunchToken(rawUrl: String): String? = RustHostProcessLease.extractLaunchToken(rawUrl)

        private fun JSONObject.optNonBlankString(name: String): String? =
            if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }
    }
}
