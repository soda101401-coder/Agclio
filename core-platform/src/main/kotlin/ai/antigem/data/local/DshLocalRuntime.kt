package ai.antigem.data.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin facade over [RustDshRuntime] managing the on-device DeepSeek Harness
 * (`@deepseek-ai/dsh`, `dsh web`) lifecycle and reactive UI/service [status].
 *
 * Process supervision, launch-plan adaptation, stdio leases, and teardown are
 * owned by Agclio's unified Rust local bridge (`/api/local/dsh/{bind,status,stop}`).
 */
object DshLocalRuntime {
    private const val TAG = "DshLocalRuntime"
    private const val DEFAULT_PORT = RustDshRuntime.DEFAULT_PORT
    private const val MAX_LOG_LINES = 80
    const val NPM_PACKAGE = RustDshRuntime.NPM_PACKAGE

    enum class Phase {
        STOPPED,
        INSTALLING,
        STARTING,
        RUNNING,
        ERROR
    }

    data class Status(
        val phase: Phase = Phase.STOPPED,
        val installed: Boolean = false,
        val binaryPath: String? = null,
        val runtimeId: String? = null,
        val baseUrl: String? = null,
        val authority: String? = null,
        val callbackOrigin: String? = null,
        val port: Int? = null,
        val error: String? = null,
        val recentLogs: List<String> = emptyList()
    ) {
        val isRunning: Boolean get() = phase == Phase.RUNNING && !baseUrl.isNullOrBlank()
    }

    data class RunningSession(
        val baseUrl: String,
        val authority: String,
        val callbackOrigin: String,
        val launchToken: String,
        val port: Int,
        val runtimeId: String
    )

    private class ActiveBinding(
        val session: RunningSession,
        val executionId: String,
        val generation: String,
        val host: RustLocalBridge.Session,
        val exited: AtomicBoolean,
        val logFile: File?,
    ) {
        val live: Boolean
            get() = !exited.get() && host.isAlive && LocalServerManager.isCurrentRustHost(host)
    }

    private val lifecycleMutex = Mutex()
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(MAX_LOG_LINES)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile
    private var activeBinding: ActiveBinding? = null

    fun currentSession(): RunningSession? {
        val binding = activeBinding ?: return null
        return if (binding.live) binding.session else null
    }

    /** Probes whether `dsh` is installed and syncs running state from the Rust host. */
    suspend fun probe(context: Context): Status = withContext(Dispatchers.IO) {
        val runtime = RustDshRuntime.currentSupportedRuntime(context)
        val binary = runtime?.let { RustDshRuntime.resolveBinary(it) }
        val nativeStatus = runtime?.let {
            runCatching { RustDshRuntime.status(context, it.id, ensureHost = false) }.getOrNull()
        }
        val nativeSession = nativeStatus?.takeIf { it.running }?.session
        val nativeHost = nativeStatus?.host

        val current = _status.value
        val updated = if (nativeSession != null && nativeHost != null) {
            val running = nativeSession.toRunningSession()
            val logFile = RustDshRuntime.startupLogFile(context, nativeSession.runtimeId)
            val existing = activeBinding
            if (existing == null || !existing.live || existing.executionId != nativeSession.executionId) {
                activeBinding = ActiveBinding(
                    session = running,
                    executionId = nativeSession.executionId,
                    generation = nativeSession.generation,
                    host = nativeHost,
                    exited = AtomicBoolean(false),
                    logFile = logFile,
                )
            }
            current.copy(
                phase = Phase.RUNNING,
                installed = binary != null || current.installed,
                binaryPath = binary ?: current.binaryPath,
                runtimeId = nativeSession.runtimeId,
                baseUrl = running.baseUrl,
                authority = running.authority,
                callbackOrigin = running.callbackOrigin,
                port = running.port,
                error = null,
                recentLogs = RustDshRuntime.readRecentLogs(logFile).ifEmpty { snapshotLogs() },
            )
        } else {
            val stillRunning = currentSession() != null
            if (!stillRunning) {
                activeBinding = null
            }
            current.copy(
                phase = when {
                    stillRunning -> Phase.RUNNING
                    current.phase == Phase.INSTALLING || current.phase == Phase.STARTING -> current.phase
                    else -> Phase.STOPPED
                },
                installed = binary != null,
                binaryPath = binary,
                runtimeId = runtime?.id,
                baseUrl = if (stillRunning) current.baseUrl else null,
                authority = if (stillRunning) current.authority else null,
                callbackOrigin = if (stillRunning) current.callbackOrigin else null,
                port = if (stillRunning) current.port else null,
            )
        }
        _status.value = updated
        updated
    }

    /** Alias for [probe] to keep callers using `refreshInstalled` compatible. */
    suspend fun refreshInstalled(context: Context): Status = probe(context)

    /** Installs or updates `@deepseek-ai/dsh` inside the active Linux/Termux environment. */
    suspend fun install(
        context: Context,
        onProgressLine: suspend (String) -> Unit = {}
    ): Result<String> = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val runtime = RustDshRuntime.currentSupportedRuntime(context)
                ?: return@withContext Result.failure(IOException("本地 Linux / Termux 运行环境未安装或不支持 stdio"))

            _status.value = _status.value.copy(
                phase = Phase.INSTALLING,
                runtimeId = runtime.id,
                error = null
            )
            appendLog("Installing $NPM_PACKAGE in ${runtime.id}...")
            val result = RustDshRuntime.installInRuntime(runtime) { line ->
                appendLog(line)
                onProgressLine(line)
            }
            result.fold(
                onSuccess = { binary ->
                    _status.value = _status.value.copy(
                        phase = if (currentSession() != null) Phase.RUNNING else Phase.STOPPED,
                        installed = true,
                        binaryPath = binary,
                        runtimeId = runtime.id,
                        error = null,
                        recentLogs = snapshotLogs()
                    )
                    Result.success(binary)
                },
                onFailure = { failure ->
                    if (failure is CancellationException) throw failure
                    failInstall(failure.message ?: "安装 $NPM_PACKAGE 异常")
                }
            )
        }
    }

    /**
     * Ensures the Rust-hosted `dsh web` daemon is running on loopback and returns its active
     * [RunningSession] (including the one-time launch token for initial cookie exchange).
     */
    suspend fun ensureStarted(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false
    ): RunningSession = lifecycleMutex.withLock {
        currentSession()?.let { return@withLock it }

        withContext(Dispatchers.IO) {
            val runtime = RustDshRuntime.currentSupportedRuntime(context)
                ?: throw IOException("本地 Linux / Termux 运行环境未安装或不支持 stdio")

            // Reuse an already-live Rust-hosted DSH daemon without re-spawning.
            val existingStatus = runCatching {
                RustDshRuntime.status(context, runtime.id, ensureHost = false)
            }.getOrNull()
            val existingNative = existingStatus?.takeIf { it.running }?.session
            val existingHost = existingStatus?.host
            if (existingNative != null && existingHost != null) {
                val binary = RustDshRuntime.resolveBinary(runtime)
                val running = existingNative.toRunningSession()
                val logFile = RustDshRuntime.startupLogFile(context, existingNative.runtimeId)
                activeBinding = ActiveBinding(
                    session = running,
                    executionId = existingNative.executionId,
                    generation = existingNative.generation,
                    host = existingHost,
                    exited = AtomicBoolean(false),
                    logFile = logFile,
                )
                _status.value = Status(
                    phase = Phase.RUNNING,
                    installed = binary != null,
                    binaryPath = binary,
                    runtimeId = existingNative.runtimeId,
                    baseUrl = running.baseUrl,
                    authority = running.authority,
                    callbackOrigin = running.callbackOrigin,
                    port = running.port,
                    error = null,
                    recentLogs = RustDshRuntime.readRecentLogs(logFile).ifEmpty { snapshotLogs() },
                )
                return@withContext running
            }

            var binary = RustDshRuntime.resolveBinary(runtime)
            if (binary == null && autoInstallIfMissing) {
                _status.value = _status.value.copy(
                    phase = Phase.INSTALLING,
                    runtimeId = runtime.id,
                    error = null,
                )
                appendLog("Installing $NPM_PACKAGE in ${runtime.id}...")
                val installed = RustDshRuntime.installInRuntime(runtime) { line ->
                    appendLog(line)
                }
                binary = installed.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    val msg = failure.message ?: "安装 $NPM_PACKAGE 失败"
                    failInstall(msg)
                    throw IOException(msg, failure)
                }
            }
            if (binary == null) {
                val msg = "未安装 DeepSeek Harness (dsh)，请先安装 $NPM_PACKAGE"
                _status.value = _status.value.copy(
                    phase = Phase.ERROR,
                    installed = false,
                    runtimeId = runtime.id,
                    error = msg,
                    recentLogs = snapshotLogs(),
                )
                throw IOException(msg)
            }

            clearLogs()
            appendLog("Binding Rust-hosted dsh web (${runtime.id})")
            _status.value = Status(
                phase = Phase.STARTING,
                installed = true,
                binaryPath = binary,
                runtimeId = runtime.id,
                port = preferredPort,
                recentLogs = snapshotLogs(),
            )

            val exitedFlag = AtomicBoolean(false)
            try {
                val bound = RustDshRuntime.bind(
                    context = context,
                    runtime = runtime,
                    binary = binary,
                    preferredPort = preferredPort,
                    onTerminal = {
                        if (exitedFlag.compareAndSet(false, true)) {
                            handleBindingExited(exitedFlag)
                        }
                    },
                )
                val running = bound.session.toRunningSession()
                val binding = ActiveBinding(
                    session = running,
                    executionId = bound.session.executionId,
                    generation = bound.session.generation,
                    host = bound.host,
                    exited = exitedFlag,
                    logFile = bound.logFile,
                )
                activeBinding = binding
                if (exitedFlag.get()) {
                    handleBindingExited(exitedFlag)
                    throw IOException("dsh web 进程启动后立即退出")
                }

                val recentLogs = RustDshRuntime.readRecentLogs(bound.logFile).ifEmpty { snapshotLogs() }
                _status.value = Status(
                    phase = Phase.RUNNING,
                    installed = true,
                    binaryPath = binary,
                    runtimeId = running.runtimeId,
                    baseUrl = running.baseUrl,
                    authority = running.authority,
                    callbackOrigin = running.callbackOrigin,
                    port = running.port,
                    error = null,
                    recentLogs = recentLogs,
                )
                Log.i(TAG, "dsh web ready at ${running.baseUrl} (runtime=${running.runtimeId}, reused=${bound.reused})")
                running
            } catch (failure: CancellationException) {
                _status.value = _status.value.copy(
                    phase = Phase.STOPPED,
                    baseUrl = null,
                    authority = null,
                    callbackOrigin = null,
                    error = null,
                    recentLogs = snapshotLogs(),
                )
                throw failure
            } catch (failure: Throwable) {
                val msg = failure.message ?: "dsh web 启动失败"
                val logFile = RustDshRuntime.startupLogFile(context, runtime.id)
                val recentLogs = RustDshRuntime.readRecentLogs(logFile).ifEmpty { snapshotLogs() }
                _status.value = _status.value.copy(
                    phase = Phase.ERROR,
                    baseUrl = null,
                    authority = null,
                    callbackOrigin = null,
                    error = msg,
                    recentLogs = recentLogs,
                )
                throw if (failure is IOException) failure else IOException(msg, failure)
            }
        }
    }

    /** Alias for [ensureStarted] to keep callers using `ensureRunning` compatible. */
    suspend fun ensureRunning(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false
    ): RunningSession = ensureStarted(
        context = context,
        preferredPort = preferredPort,
        autoInstallIfMissing = autoInstallIfMissing,
    )

    /** Stops the Rust-hosted local `dsh web` daemon if running. */
    suspend fun stop() = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val binding = activeBinding
            val runtimeId = binding?.session?.runtimeId ?: _status.value.runtimeId
            activeBinding = null
            binding?.exited?.set(true)
            _status.value = _status.value.copy(
                phase = Phase.STOPPED,
                baseUrl = null,
                authority = null,
                callbackOrigin = null,
                error = null,
            )
            if (!runtimeId.isNullOrBlank()) {
                runCatching { RustDshRuntime.stop(runtimeId, binding?.executionId) }
                    .onFailure { Log.w(TAG, "Failed to stop Rust-hosted dsh ($runtimeId): ${it.message}") }
            }
        }
    }

    suspend fun restart(context: Context, preferredPort: Int = DEFAULT_PORT): RunningSession {
        stop()
        return ensureStarted(context, preferredPort = preferredPort)
    }

    private fun handleBindingExited(exitedFlag: AtomicBoolean) {
        val current = activeBinding
        if (current != null && current.exited === exitedFlag) {
            activeBinding = null
            val previous = _status.value
            val recentLogs = current.logFile?.let { RustDshRuntime.readRecentLogs(it) }
                ?.takeIf { it.isNotEmpty() }
                ?: previous.recentLogs
            _status.value = previous.copy(
                phase = if (previous.phase == Phase.STOPPED) Phase.STOPPED else Phase.ERROR,
                baseUrl = null,
                authority = null,
                callbackOrigin = null,
                error = if (previous.phase == Phase.STOPPED) null else "dsh web 进程已退出",
                recentLogs = recentLogs,
            )
        }
    }

    private fun failInstall(message: String): Result<String> {
        appendLog("Install failed: $message")
        _status.value = _status.value.copy(
            phase = Phase.ERROR,
            error = message,
            recentLogs = snapshotLogs()
        )
        return Result.failure(IOException(message))
    }

    private fun RustDshRuntime.NativeSession.toRunningSession(): RunningSession = RunningSession(
        baseUrl = baseUrl,
        authority = authority,
        callbackOrigin = callbackOrigin,
        launchToken = launchToken,
        port = port,
        runtimeId = runtimeId,
    )

    private fun appendLog(line: String) {
        val trimmed = RustDshRuntime.redactSensitive(line).trim()
        if (trimmed.isEmpty()) return
        synchronized(logLock) {
            if (logRing.size >= MAX_LOG_LINES) logRing.removeFirst()
            logRing.addLast(trimmed)
        }
    }

    private fun clearLogs() {
        synchronized(logLock) { logRing.clear() }
    }

    private fun snapshotLogs(): List<String> = synchronized(logLock) { logRing.toList() }
}
