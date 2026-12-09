package ai.antigem.data.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.ArrayDeque

/**
 * Manages the on-device official DeepSeek Harness (`@deepseek-ai/dsh`, `dsh web`)
 * daemon inside Agclio's active Linux/Termux runtime environment.
 *
 * Lifecycle:
 * 1. Resolves or installs `@deepseek-ai/dsh` inside the active guest environment.
 * 2. Picks an available loopback port (preferring 3080) and launches
 *    `dsh web --host 127.0.0.1 --port <port> --no-open` without leaking `DEEPSEEK_API_KEY`
 *    (so `credentials/set` and official `account/*` OAuth sign-in stay writable).
 * 3. Parses the one-time launch URL (`dsh web: http://127.0.0.1:<port>/?token=...`)
 *    from stdout and exposes [status] for [ai.antigem.data.agent.dsh.DshConnection]
 *    and [ai.antigem.data.agent.dsh.DshAccountManager].
 */
object DshLocalRuntime {
    private const val TAG = "DshLocalRuntime"
    private const val DEFAULT_PORT = 3080
    private const val STARTUP_TIMEOUT_MS = 45_000L
    private const val MAX_LOG_LINES = 80
    const val NPM_PACKAGE = "@deepseek-ai/dsh"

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(MAX_LOG_LINES)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile
    private var activeHandle: RuntimeExecutionHandle? = null

    @Volatile
    private var activeSession: RunningSession? = null

    fun currentSession(): RunningSession? {
        val handle = activeHandle
        val session = activeSession
        if (handle == null || session == null) return null
        return if (!handle.status().phase.terminal) session else null
    }

    /** Probes whether `dsh` is installed in the currently selected local runtime. */
    suspend fun probe(context: Context): Status = withContext(Dispatchers.IO) {
        val runtime = currentSupportedRuntime(context)
        val binary = runtime?.let { resolveBinary(it) }
        val current = _status.value
        val updated = current.copy(
            installed = binary != null,
            binaryPath = binary,
            runtimeId = runtime?.id
        )
        _status.value = updated
        updated
    }

    /** Installs or updates `@deepseek-ai/dsh` inside the active Linux/Termux environment. */
    suspend fun install(
        context: Context,
        onProgressLine: suspend (String) -> Unit = {}
    ): Result<String> = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val runtime = currentSupportedRuntime(context)
                ?: return@withContext Result.failure(IOException("本地 Linux / Termux 运行环境未安装或不支持 stdio"))

            _status.value = _status.value.copy(
                phase = Phase.INSTALLING,
                runtimeId = runtime.id,
                error = null
            )
            appendLog("Installing $NPM_PACKAGE in ${runtime.id}...")
            try {
                val npm = runCatching {
                    runtime.resolveExecutable("npm", runtime.homePath, runtime.processEnvironmentDefaults())
                }.getOrNull() ?: return@withContext failInstall("未在运行环境中找到 npm，请先安装 Node.js 20+")

                val result = runtime.executeArgvLive(
                    argv = listOf(npm, "install", "-g", NPM_PACKAGE),
                    workingDir = runtime.homePath,
                    environment = runtime.processEnvironmentDefaults()
                ) { line ->
                    val clean = redactSensitive(line)
                    appendLog(clean)
                    onProgressLine(clean)
                }
                if (result.exitCode != 0) {
                    return@withContext failInstall("安装 $NPM_PACKAGE 失败 (exit=${result.exitCode}): ${result.output.takeLast(300)}")
                }
                val binary = resolveBinary(runtime)
                    ?: return@withContext failInstall("安装完成但未找到 dsh 可执行文件，请检查 npm 全局 bin 路径")
                _status.value = _status.value.copy(
                    phase = if (currentSession() != null) Phase.RUNNING else Phase.STOPPED,
                    installed = true,
                    binaryPath = binary,
                    runtimeId = runtime.id,
                    error = null,
                    recentLogs = snapshotLogs()
                )
                Result.success(binary)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failInstall(e.message ?: "安装 $NPM_PACKAGE 异常")
            }
        }
    }

    /**
     * Ensures `dsh web` is running on loopback and returns its active [RunningSession]
     * (including the one-time launch token for initial cookie exchange).
     */
    suspend fun ensureStarted(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false
    ): RunningSession = lifecycleMutex.withLock {
        currentSession()?.let { return@withLock it }

        withContext(Dispatchers.IO) {
            val runtime = currentSupportedRuntime(context)
                ?: throw IOException("本地 Linux / Termux 运行环境未安装或不支持 stdio")

            var binary = resolveBinary(runtime)
            if (binary == null && autoInstallIfMissing) {
                val installed = installUnlocked(runtime)
                binary = installed.getOrThrow()
            }
            if (binary == null) {
                val msg = "未安装 DeepSeek Harness (dsh)，请先安装 $NPM_PACKAGE"
                _status.value = _status.value.copy(
                    phase = Phase.ERROR,
                    installed = false,
                    runtimeId = runtime.id,
                    error = msg
                )
                throw IOException(msg)
            }

            val port = selectLoopbackPort(preferredPort)
            clearLogs()
            appendLog("Starting dsh web on 127.0.0.1:$port (${runtime.id})")
            _status.value = Status(
                phase = Phase.STARTING,
                installed = true,
                binaryPath = binary,
                runtimeId = runtime.id,
                port = port,
                recentLogs = snapshotLogs()
            )

            // Do NOT inject DEEPSEEK_API_KEY so official DeepSeek Account OAuth and
            // host credential store remain writable.
            val env = runtime.processEnvironmentDefaults().toMutableMap().apply {
                remove("DEEPSEEK_API_KEY")
                putIfAbsent("DSH_HOME", "${runtime.homePath}/.dsh")
            }

            val handle = runtime.start(
                RuntimeLaunchRequest(
                    argv = listOf(binary, "web", "--host", "127.0.0.1", "--port", port.toString(), "--no-open"),
                    workingDirectory = runtime.homePath,
                    environment = env,
                    redirectErrorStream = true,
                    owner = RuntimeExecutionOwner(
                        role = RuntimeExecutionRole.SHARED_BRIDGE,
                        agent = RuntimeExecutionAgent.OTHER
                    )
                )
            )
            activeHandle = handle

            val launchReady = CompletableDeferred<RunningSession>()
            val readerJob = scope.launch {
                try {
                    BufferedReader(InputStreamReader(handle.process.inputStream, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val redacted = redactSensitive(line)
                            appendLog(redacted)
                            if (!launchReady.isCompleted) {
                                parseLaunchLine(line, port, runtime.id)?.let { session ->
                                    launchReady.complete(session)
                                }
                            }
                            if (_status.value.phase == Phase.STARTING) {
                                _status.value = _status.value.copy(recentLogs = snapshotLogs())
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!launchReady.isCompleted) {
                        launchReady.completeExceptionally(e)
                    }
                } finally {
                    val code = runCatching { handle.process.waitFor() }.getOrNull()
                    appendLog("dsh web exited (code=${code ?: "?"})")
                    if (!launchReady.isCompleted) {
                        val tail = snapshotLogs().takeLast(6).joinToString("\n")
                        launchReady.completeExceptionally(
                            IOException("dsh web 启动前提前退出 (code=${code ?: "?"})\n$tail")
                        )
                    }
                    if (activeHandle === handle) {
                        activeHandle = null
                        activeSession = null
                        _status.value = _status.value.copy(
                            phase = if (_status.value.phase == Phase.STOPPED) Phase.STOPPED else Phase.ERROR,
                            error = if (_status.value.phase == Phase.STOPPED) null else "dsh web 进程已退出 (code=${code ?: "?"})",
                            recentLogs = snapshotLogs()
                        )
                    }
                }
            }

            try {
                val session = withTimeout(STARTUP_TIMEOUT_MS) { launchReady.await() }
                activeSession = session
                _status.value = Status(
                    phase = Phase.RUNNING,
                    installed = true,
                    binaryPath = binary,
                    runtimeId = runtime.id,
                    baseUrl = session.baseUrl,
                    authority = session.authority,
                    callbackOrigin = session.callbackOrigin,
                    port = session.port,
                    error = null,
                    recentLogs = snapshotLogs()
                )
                Log.i(TAG, "dsh web ready at ${session.baseUrl} (runtime=${runtime.id})")
                session
            } catch (failure: Throwable) {
                readerJob.cancel()
                runCatching { handle.terminateTree() }
                if (activeHandle === handle) {
                    activeHandle = null
                    activeSession = null
                }
                val msg = failure.message ?: "dsh web 启动超时"
                _status.value = _status.value.copy(
                    phase = Phase.ERROR,
                    error = msg,
                    recentLogs = snapshotLogs()
                )
                if (failure is CancellationException) throw failure
                throw IOException(msg, failure)
            }
        }
    }

    /** Stops the managed local `dsh web` process if running. */
    suspend fun stop() = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val handle = activeHandle
            activeHandle = null
            activeSession = null
            _status.value = _status.value.copy(
                phase = Phase.STOPPED,
                baseUrl = null,
                authority = null,
                callbackOrigin = null,
                error = null
            )
            if (handle != null) {
                runCatching { handle.terminateTree() }
            }
        }
    }

    suspend fun restart(context: Context, preferredPort: Int = DEFAULT_PORT): RunningSession {
        stop()
        return ensureStarted(context, preferredPort = preferredPort)
    }

    private suspend fun installUnlocked(runtime: RuntimeEnvironment): Result<String> {
        val npm = runCatching {
            runtime.resolveExecutable("npm", runtime.homePath, runtime.processEnvironmentDefaults())
        }.getOrNull() ?: return Result.failure(IOException("未找到 npm，请先在环境中安装 Node.js 20+"))
        val res = runtime.executeArgv(
            argv = listOf(npm, "install", "-g", NPM_PACKAGE),
            timeoutSeconds = 300,
            workingDir = runtime.homePath,
            environment = runtime.processEnvironmentDefaults()
        )
        if (res.exitCode != 0) {
            return Result.failure(IOException("安装 $NPM_PACKAGE 失败 (exit=${res.exitCode}): ${res.output.takeLast(300)}"))
        }
        val bin = resolveBinary(runtime)
            ?: return Result.failure(IOException("安装完成但未找到 dsh 可执行文件"))
        return Result.success(bin)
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

    private fun currentSupportedRuntime(context: Context): RuntimeEnvironment? {
        val current = RuntimeEnvironments.current(context)
        return current.takeIf {
            it.isInstalled && it.supportsStdio &&
                (it is RuntimeEnvironment.IndependentLinux || it is RuntimeEnvironment.Termux)
        }
    }

    private fun resolveBinary(runtime: RuntimeEnvironment): String? {
        RuntimeEnvironments.resolveManagedCli(runtime, "dsh")?.let { return it }
        return try {
            runtime.resolveExecutable("dsh", runtime.homePath, runtime.processEnvironmentDefaults())
        } catch (_: RuntimeExecutableNotFound) {
            null
        }
    }

    private fun selectLoopbackPort(preferredPort: Int): Int {
        if (isPortAvailable(preferredPort)) return preferredPort
        return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }

    private fun isPortAvailable(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
    } catch (_: IOException) {
        false
    }

    private fun parseLaunchLine(line: String, expectedPort: Int, runtimeId: String): RunningSession? {
        val urlMatch = Regex("""https?://\S+""").find(line) ?: return null
        val raw = urlMatch.value.trimEnd('.', ',', ';', ')', ']')
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
        val query = uri.rawQuery ?: return null
        val token = query.split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            .firstOrNull { it.first == "token" }
            ?.second
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val host = uri.host ?: "127.0.0.1"
        val port = if (uri.port > 0) uri.port else expectedPort
        val authority = "$host:$port"
        val baseUrl = "http://$authority"
        return RunningSession(
            baseUrl = baseUrl,
            authority = authority,
            callbackOrigin = baseUrl,
            launchToken = token,
            port = port,
            runtimeId = runtimeId
        )
    }

    private fun redactSensitive(line: String): String = line
        .replace(Regex("""(\?token=)[^\s&]+"""), "$1[REDACTED]")
        .replace(Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*"""), "$1[REDACTED]")
        .replace(Regex("""(?i)((?:token|secret|password|api[_-]?key)\s*[:=]\s*)\S+"""), "$1[REDACTED]")

    private fun appendLog(line: String) {
        val trimmed = line.trim()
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
