package ai.antigem.data.local

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.ArrayDeque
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
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(spec.maxRecentLogLines)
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

    fun resolveBinary(context: Context, runtime: RuntimeEnvironment): String? {
        binaryCache[runtime.id]?.let { cached ->
            val host = RuntimeEnvironments.guestHostFile(context, runtime, cached)
            if (host != null && host.isFile && host.canExecute()) return cached
            binaryCache.remove(runtime.id, cached)
        }
        RuntimeEnvironments.resolveManagedCli(runtime, spec.cliName)?.let {
            binaryCache[runtime.id] = it
            return it
        }
        // Fast host-side check for standard global npm/pnpm/system bin locations to avoid
        // spawning a PRoot subprocess just to run PATH lookup on every prewarm/probe.
        if (runtime is RuntimeEnvironment.IndependentLinux) {
            val candidates = listOf(
                "${runtime.homePath}/.local/bin/${spec.cliName}",
                "${runtime.homePath}/.npm-global/bin/${spec.cliName}",
                "/usr/local/bin/${spec.cliName}",
                "/usr/bin/${spec.cliName}",
            )
            for (guestPath in candidates) {
                val host = RuntimeEnvironments.guestHostFile(context, runtime, guestPath)
                if (host != null && host.isFile && host.canExecute()) {
                    binaryCache[runtime.id] = guestPath
                    return guestPath
                }
            }
        }
        return try {
            runtime.resolveExecutable(spec.cliName, runtime.homePath, sanitizedBaseEnv(runtime))
                .also { binaryCache[runtime.id] = it }
        } catch (_: RuntimeExecutableNotFound) {
            null
        }
    }

    /** Probes CLI installation and syncs running state for the active runtime from the Rust host. */
    suspend fun probe(context: Context): State = withContext(Dispatchers.IO) {
        val runtime = currentSupportedRuntime(context)

        val installation = runtime?.let { SharedTools.inspectSelectedCli(context, it, spec.cliName) }
        val binary = installation?.takeIf { it.installed }?.path
        val nativeStatus = runtime?.let {
            runCatching { queryStatus(context, it.id, ensureHost = false) }.getOrNull()
        }
        val nativeSession = nativeStatus?.takeIf { it.running }?.session
        val nativeHost = nativeStatus?.host
        if (currentSupportedRuntime(context)?.identity != runtime?.identity) return@withContext _state.value

        val current = _state.value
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
        publishState(updated)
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
            val customResult = spec.customInstall?.invoke(
                context, runtime, forceUpdate, sanitizedBaseEnv(runtime), progress
            )
            (customResult ?: installInRuntime(context, runtime, progress)).fold(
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
                    if (failure is CancellationException) throw failure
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

            var binary = resolveBinary(context, runtime)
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
            if (binary == null) {
                val msg = "未安装 ${spec.displayName}，请先安装 ${spec.npmPackage}"
                publishState(_state.value.copy(phase = Phase.ERROR, installed = false, missingExecutable = true, runtimeId = runtime.id, error = msg, recentLogs = snapshotLogs()))
                throw IOException(msg)
            }

            clearLogs()
            appendLog("Binding Rust-hosted ${spec.processLabel} (${runtime.id})")
            publishState(State(phase = Phase.STARTING, installed = true, binaryPath = binary, runtimeId = runtime.id, port = preferredPort, recentLogs = snapshotLogs()))

            val exitedFlag = AtomicBoolean(false)
            try {
                val bound = bind(context, runtime, binary, preferredPort, hostProvider, storageProfile, stillRequested) {
                    if (exitedFlag.compareAndSet(false, true)) handleBindingExited(runtime.id, exitedFlag)
                }
                inventory.setBinding(inventory.instance(runtime.id), Binding(bound.session, bound.host, exitedFlag, bound.logFile))
                if (exitedFlag.get()) {
                    handleBindingExited(runtime.id, exitedFlag)
                    throw IOException("${spec.processLabel} 进程启动后立即退出")
                }

                val session = bound.session
                publishState(runningState(session, installed = true, binaryPath = binary, recentLogs = readRecentLogs(bound.logFile).ifEmpty { snapshotLogs() }))
                Log.i(tag, "${spec.processLabel} ready at ${session.baseUrl} (runtime=${session.runtimeId}, reused=${bound.reused})")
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
    ): Result<String> = RuntimeEnvironments.withUse(runtime) {
        try {
            val baseEnv = sanitizedBaseEnv(runtime)
            val installEnv = baseEnv.toMutableMap().apply {
                if (get("NODE_OPTIONS").isNullOrBlank()) {
                    put("NODE_OPTIONS", "--max-old-space-size=2048")
                }
            }
            val pnpm = runCatching { runtime.resolveExecutable("pnpm", runtime.homePath, installEnv) }.getOrNull()
            val sh = if (pnpm != null) {
                runCatching { runtime.resolveExecutable("sh", runtime.homePath, installEnv) }.getOrNull()
            } else null

            val hasExplicitRegistry = installEnv.keys.any { it.equals("npm_config_registry", ignoreCase = true) }
            val registries: List<String?> = if (hasExplicitRegistry) listOf(null) else LinuxImageSources.npmRegistries()

            if (pnpm != null && sh != null) {
                val globalBinDir = "${runtime.homePath}/.local/bin"
                val globalDir = "${runtime.homePath}/.local/share/pnpm/global"
                for ((idx, registry) in registries.withIndex()) {
                    val pnpmEnv = installEnv + buildMap {
                        put("PNPM_HOME", globalBinDir)
                        if (registry != null) put("npm_config_registry", registry)
                    }
                    val sourceLabel = registry ?: "自定义 npm registry"
                    onProgressLine("检测到 pnpm，优先从 $sourceLabel 并发安装 ${spec.npmPackage}…")
                    val pnpmResult = runtime.executeArgvLive(
                        argv = listOf(
                            sh, "-c",
                            "mkdir -p \"\$1\" \"\$2\" && exec \"\$3\" add -g --global-bin-dir \"\$1\" --global-dir \"\$2\" --reporter=append-only \"\$4\"",
                            "sh", globalBinDir, globalDir, pnpm, spec.npmPackage
                        ),
                        workingDir = runtime.homePath,
                        environment = pnpmEnv,
                    ) { line -> onProgressLine(redactSensitive(line)) }
                    if (pnpmResult.exitCode == 0) {
                        val binary = resolveBinary(context, runtime)
                        if (binary != null) {
                            ProviderInventoryReceipt.sharedActivation(context, spec.id, runtime)
                            return@withUse Result.success(binary)
                        }
                        onProgressLine("pnpm 安装完成但未在 PATH 中找到 ${spec.cliName}，改用 npm 重试…")
                        break
                    }
                    if (idx + 1 < registries.size) {
                        onProgressLine("pnpm 从 $sourceLabel 安装失败 (exit=${pnpmResult.exitCode})，切换下一个镜像源重试…")
                    } else {
                        onProgressLine("pnpm 安装退出 (exit=${pnpmResult.exitCode})，自动回退到 npm…")
                    }
                }
            }

            val node = runCatching { runtime.resolveExecutable("node", runtime.homePath, installEnv) }.getOrNull()
            val npm = runCatching { runtime.resolveExecutable("npm", runtime.homePath, installEnv) }.getOrNull()
            if (node.isNullOrBlank() || npm.isNullOrBlank()) {
                return@withUse Result.failure(IOException("未在运行环境中找到 Node.js 或 npm，请先在组件与工具中安装 Node.js（含 npm）后重试"))
            }
            var lastNpmFailure: String? = null
            var npmInstalled = false
            for ((idx, registry) in registries.withIndex()) {
                val sourceLabel = registry ?: "自定义 npm registry"
                onProgressLine("使用 npm 从 $sourceLabel 安装 ${spec.npmPackage}（首次需下载完整依赖树，已开启实时下载日志）…")
                val argv = buildList {
                    add(npm)
                    add("install")
                    add("-g")
                    if (registry != null) {
                        add("--registry")
                        add(registry)
                    }
                    add("--no-audit")
                    add("--no-fund")
                    add("--no-update-notifier")
                    add("--prefer-offline")
                    add("--progress=false")
                    add("--loglevel=http")
                    add("--fetch-retries=3")
                    add("--fetch-retry-mintimeout=2000")
                    add("--fetch-retry-maxtimeout=10000")
                    add(spec.npmPackage)
                }
                val result = runtime.executeArgvLive(
                    argv = argv,
                    workingDir = runtime.homePath,
                    environment = installEnv,
                ) { line -> onProgressLine(redactSensitive(line)) }
                if (result.exitCode == 0) {
                    npmInstalled = true
                    break
                }
                lastNpmFailure = "安装 ${spec.npmPackage} 失败 (exit=${result.exitCode}): ${redactSensitive(result.output).takeLast(300)}"
                if (idx + 1 < registries.size) {
                    onProgressLine("npm 从 $sourceLabel 安装失败 (exit=${result.exitCode})，自动切换下一个镜像源重试…")
                }
            }
            if (!npmInstalled) {
                return@withUse Result.failure(IOException(lastNpmFailure ?: "安装 ${spec.npmPackage} 失败"))
            }
            val binary = resolveBinary(context, runtime) ?: return@withUse Result.failure(
                IOException("安装完成但未找到 ${spec.cliName} 可执行文件，请检查 npm 全局 bin 路径")
            )
            ProviderInventoryReceipt.sharedActivation(context, spec.id, runtime)
            Result.success(binary)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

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

            val (host, plan, ticket) = coroutineScope {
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
                Triple(pendingHost.await(), builtPlan, RuntimeEnvironments.acquireTicket(app, runtime))
            }
            val prepMs = SystemClock.elapsedRealtime() - startMs

            val sanitizedPlanEnv = if (spec.strippedEnvKeys.isEmpty()) plan.envMap
            else plan.envMap.filterKeys { it !in spec.strippedEnvKeys }
            val key = JSONObject().put("runtime_id", runtime.id).put("execution_id", ticket.executionId)
            val launch = JSONObject()
                .put("runtime_id", runtime.id)
                .put("execution_id", ticket.executionId)
                .put("argv", JSONArray(plan.execArgv))
                .put("cwd", plan.cwd)
                .put("env", JSONObject(sanitizedPlanEnv))
                .put("log", logFile.absolutePath)
                .put("port", port)

            var reused = false
            try {
                check(stillRequested()) { "Daemon owner changed" }
                ticket.arm()
                val bindStartMs = SystemClock.elapsedRealtime()
                val response = host.replayBind({ currentCoroutineContext().ensureActive(); check(stillRequested()) { "Daemon owner changed" } }) {
                    host.call("${spec.apiPrefix}/bind", launch, timeoutSeconds = spec.bindTimeoutSeconds)
                }
                val bindMs = SystemClock.elapsedRealtime() - bindStartMs
                val session = parseNativeSession(response, runtime.id, ticket.executionId, port)
                    ?: throw IOException("Rust host 返回的 ${spec.displayName} 绑定信息不完整")

                reused = session.executionId != ticket.executionId
                if (reused) ticket.finishSealedUnused()
                check(storageProfile == null || session.profile == storageProfile) { "Daemon belongs to another storage profile" }
                check(stillRequested()) { "Daemon owner changed" }
                Log.i(tag, "[Timing] runtime=${runtime.id} prepMs=$prepMs bindMs=$bindMs reused=$reused totalMs=${SystemClock.elapsedRealtime() - startMs}")
                BindResult(host, session, reused, logFile)
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    runCatching { host.call("${spec.apiPrefix}/stop", key, timeoutSeconds = spec.stopTimeoutSeconds) }
                        .onFailure(failure::addSuppressed)
                }
                if (failure is CancellationException) throw failure
                throw enrichStartupFailure(failure, logFile)
            } finally {
                if (!reused) ticket.watchUntilReaped(host = host, threadName = spec.leaseThreadName, onTerminal = onTerminal)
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

    private fun publishState(next: State): State {
        _state.value = next
        onStateChanged(next)
        return next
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

    private fun readRecentLogs(log: File, maxLines: Int = spec.maxRecentLogLines): List<String> = runCatching {
        if (!log.isFile || log.length() <= 0L) return@runCatching emptyList()
        val text = RandomAccessFile(log, "r").use { file ->
            val start = (file.length() - 16L * 1024L).coerceAtLeast(0L)
            file.seek(start)
            val bytes = ByteArray((file.length() - start).toInt())
            file.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
        text.lines().asReversed().asSequence()
            .map { redactSensitive(it).trim() }
            .filter { it.isNotEmpty() }
            .take(maxLines)
            .toList().asReversed()
    }.getOrDefault(emptyList())

    private suspend fun enrichStartupFailure(failure: Throwable, log: File): Throwable {
        val raw = failure.message.orEmpty()
        if (raw.isBlank()) return failure
        if (!log.isFile || log.length() == 0L) runCatching { delay(120L) }
        val base = raw.replace(Regex("""\.?\s*Startup log:\s*\S+"""), "").trim().trimEnd('.')
        val excerpt = readRecentLogs(log, maxLines = 6).takeIf { it.isNotEmpty() }?.joinToString("\n")?.takeLast(500)
        val enriched = when {
            excerpt != null -> "$base\n$excerpt"
            raw.contains("Startup log:") -> "$base（启动日志为空，可能是残留进程冲突或进程提前退出）"
            else -> return failure
        }
        return IOException(enriched, failure)
    }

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
        val host = parsedUri?.host?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        val scheme = parsedUri?.scheme?.takeIf { it.isNotBlank() } ?: "http"
        val authority = "$host:$port"
        val baseUrl = rawBaseUrl?.trimEnd('/') ?: "$scheme://$authority"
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

    private fun appendLog(line: String) {
        val trimmed = redactSensitive(line).trim()
        if (trimmed.isEmpty()) return
        synchronized(logLock) {
            if (logRing.size >= spec.maxRecentLogLines) logRing.removeFirst()
            logRing.addLast(trimmed)
        }
    }

    private fun publishInstallLogLine(line: String) {
        appendLog(line)
        val now = SystemClock.elapsedRealtime()
        if (now - lastInstallLogPublishMs >= 250L || _state.value.recentLogs.isEmpty()) {
            lastInstallLogPublishMs = now
            val current = _state.value
            if (current.phase == Phase.INSTALLING) {
                publishState(current.copy(recentLogs = snapshotLogs()))
            }
        }
    }

    private fun clearLogs() {
        synchronized(logLock) { logRing.clear() }
    }

    private fun snapshotLogs(): List<String> = synchronized(logLock) { logRing.toList() }

    companion object {
        const val UNSUPPORTED_RUNTIME_MSG = "本地 Linux / Termux 运行环境未安装或不支持 stdio"
        private val TOKEN_QUERY_REGEX = Regex("""(\?token=)[^\s&]+""")
        private val BEARER_REGEX = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*""")
        private val SECRET_KV_REGEX = Regex("""(?i)((?:token|secret|password|credential|api[_-]?key)\s*[:=]\s*)\S+""")

        fun redactSensitive(line: String): String = line
            .replace(TOKEN_QUERY_REGEX, "$1[REDACTED]")
            .replace(BEARER_REGEX, "$1[REDACTED]")
            .replace(SECRET_KV_REGEX, "$1[REDACTED]")

        fun selectLoopbackPort(preferredPort: Int): Int {
            if (preferredPort in 1..65535 && isPortAvailable(preferredPort)) return preferredPort
            return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }

        private fun isPortAvailable(port: Int): Boolean = try {
            ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
        } catch (_: IOException) {
            false
        }

        fun extractLaunchToken(rawUrl: String): String? {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
            val query = uri.rawQuery ?: return null
            return query.split('&')
                .mapNotNull { pair ->
                    val idx = pair.indexOf('=')
                    if (idx <= 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
                }
                .firstOrNull { it.first == "token" }
                ?.second
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
        }

        private fun JSONObject.optNonBlankString(name: String): String? =
            if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }
    }
}
