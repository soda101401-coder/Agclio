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

/**
 * Android-side launcher and lease coordinator for the Rust-hosted DeepSeek Harness (`dsh web`) daemon.
 *
 * Follows the unified Rust host architecture (`RustPaseoRuntime` / `RustOpenCodeRuntime`):
 * Android resolves the CLI and builds the runtime-adapted launch plan, acquires a supervised
 * environment ticket, and delegates process supervision to the Rust local bridge via
 * `/api/local/dsh/bind`, `/api/local/dsh/status`, and `/api/local/dsh/stop`.
 */
object RustDshRuntime {
    private const val TAG = "RustDshRuntime"
    const val DEFAULT_PORT = 3080
    const val NPM_PACKAGE = "@deepseek-ai/dsh"

    private const val BIND_TIMEOUT_SECONDS = 90L
    private const val STATUS_TIMEOUT_SECONDS = 15L
    private const val STOP_TIMEOUT_SECONDS = 60L
    private const val MAX_RECENT_LOG_LINES = 80
    private const val DEEPSEEK_API_KEY_ENV = "DEEPSEEK_API_KEY"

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
    )

    data class BindResult(
        val host: RustLocalBridge.Session,
        val session: NativeSession,
        val reused: Boolean,
        val logFile: File,
    )

    data class NativeStatus(
        val running: Boolean,
        val runtimeId: String,
        val host: RustLocalBridge.Session? = null,
        val session: NativeSession? = null,
    )

    fun managesLocal(context: Context): Boolean {
        if (!LocalServerManager.rustHostAvailable(context)) return false
        return currentSupportedRuntime(context) != null
    }

    fun currentSupportedRuntime(context: Context): RuntimeEnvironment? {
        val current = RuntimeEnvironments.current(context)
        return current.takeIf {
            it.isInstalled && it.supportsStdio &&
                (it is RuntimeEnvironment.IndependentLinux || it is RuntimeEnvironment.Termux)
        }
    }

    fun resolveBinary(runtime: RuntimeEnvironment): String? {
        RuntimeEnvironments.resolveManagedCli(runtime, "dsh")?.let { return it }
        return try {
            runtime.resolveExecutable("dsh", runtime.homePath, sanitizedBaseEnv(runtime))
        } catch (_: RuntimeExecutableNotFound) {
            null
        }
    }

    fun resolveVersion(runtime: RuntimeEnvironment, binary: String): String? =
        SharedTools.versionForResolvedCli(runtime, "dsh", binary)

    /**
     * Installs or updates `@deepseek-ai/dsh` inside the specified runtime using the existing
     * `RuntimeEnvironment.executeArgvLive` mechanism (no standalone daemon process).
     */
    suspend fun installInRuntime(
        runtime: RuntimeEnvironment,
        onProgressLine: suspend (String) -> Unit = {},
    ): Result<String> = withContext(Dispatchers.IO) {
        RuntimeEnvironments.withUse(runtime) {
            try {
                val env = sanitizedBaseEnv(runtime)
                val npm = runCatching {
                    runtime.resolveExecutable("npm", runtime.homePath, env)
                }.getOrNull() ?: return@withUse Result.failure(
                    IOException("未在运行环境中找到 npm，请先安装 Node.js 20+")
                )

                val result = runtime.executeArgvLive(
                    argv = listOf(npm, "install", "-g", NPM_PACKAGE),
                    workingDir = runtime.homePath,
                    environment = env,
                ) { line ->
                    onProgressLine(redactSensitive(line))
                }
                if (result.exitCode != 0) {
                    return@withUse Result.failure(
                        IOException("安装 $NPM_PACKAGE 失败 (exit=${result.exitCode}): ${redactSensitive(result.output).takeLast(300)}")
                    )
                }
                val binary = resolveBinary(runtime)
                    ?: return@withUse Result.failure(
                        IOException("安装完成但未找到 dsh 可执行文件，请检查 npm 全局 bin 路径")
                    )
                Result.success(binary)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    /**
     * Binds or reuses a Rust-hosted `dsh web` daemon in the given [runtime].
     * Ensures `DEEPSEEK_API_KEY` is stripped from the launch environment so official
     * DeepSeek Account OAuth and credential store remain writable.
     */
    suspend fun bind(
        context: Context,
        runtime: RuntimeEnvironment,
        binary: String,
        preferredPort: Int = DEFAULT_PORT,
        onTerminal: (() -> Unit)? = null,
    ): BindResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        check(LocalServerManager.rustHostAvailable(app)) {
            "Rust Local Bridge 不可用，无法托管启动 DSH"
        }
        RuntimeEnvironments.withUse(runtime) {
            val startMs = SystemClock.elapsedRealtime()
            val port = selectLoopbackPort(preferredPort)
            val logFile = startupLogFile(app, runtime.id)
            runCatching { logFile.parentFile?.mkdirs() }

            val argv = listOf(binary, "web", "--host", "127.0.0.1", "--port", port.toString(), "--no-open")
            val requestEnv = sanitizedBaseEnv(runtime)

            val (host, plan, ticket) = coroutineScope {
                val pendingHost = async { LocalServerManager.ensureRustHost(app) }
                val builtPlan = runtime.buildLaunchPlan(
                    RuntimeLaunchRequest(
                        argv = argv,
                        workingDirectory = runtime.homePath,
                        environment = requestEnv,
                    )
                )
                val acquiredTicket = RuntimeEnvironments.acquireTicket(app, runtime)
                Triple(pendingHost.await(), builtPlan, acquiredTicket)
            }
            val prepMs = SystemClock.elapsedRealtime() - startMs

            // Explicitly strip DEEPSEEK_API_KEY after launch-plan expansion as well.
            val sanitizedPlanEnv = plan.envMap.filterKeys { it != DEEPSEEK_API_KEY_ENV }
            val key = JSONObject()
                .put("runtime_id", runtime.id)
                .put("execution_id", ticket.executionId)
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
                ticket.arm()
                val bindStartMs = SystemClock.elapsedRealtime()
                val response = try {
                    host.call("/api/local/dsh/bind", launch, timeoutSeconds = BIND_TIMEOUT_SECONDS)
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (!host.isAlive) throw failure
                    // Replay the original execution rather than stopping a daemon
                    // whose successful bind response was lost in transit.
                    host.call("/api/local/dsh/bind", launch, timeoutSeconds = BIND_TIMEOUT_SECONDS)
                }
                val bindMs = SystemClock.elapsedRealtime() - bindStartMs
                val session = parseNativeSession(
                    json = response,
                    fallbackRuntimeId = runtime.id,
                    fallbackExecutionId = ticket.executionId,
                    fallbackPort = port,
                ) ?: throw IOException("Rust host 返回的 DSH 绑定信息不完整")

                reused = session.executionId != ticket.executionId
                if (reused) {
                    ticket.finishSealedUnused()
                }
                Log.i(
                    TAG,
                    "[DshTiming] runtime=${runtime.id} prepMs=$prepMs bindMs=$bindMs reused=$reused totalMs=${SystemClock.elapsedRealtime() - startMs}"
                )
                BindResult(
                    host = host,
                    session = session,
                    reused = reused,
                    logFile = logFile,
                )
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    runCatching {
                        host.call("/api/local/dsh/stop", key, timeoutSeconds = STOP_TIMEOUT_SECONDS)
                    }.onFailure(failure::addSuppressed)
                }
                if (failure is CancellationException) throw failure
                throw enrichStartupFailure(failure, logFile)
            } finally {
                if (!reused) {
                    ticket.watchUntilReaped(
                        host = host,
                        threadName = "dsh-stdio-lease",
                        onTerminal = onTerminal,
                    )
                }
            }
        }
    }

    /** Queries the Rust host for the current DSH daemon state for [runtimeId]. */
    suspend fun status(
        context: Context,
        runtimeId: String? = null,
        ensureHost: Boolean = false,
    ): NativeStatus = withContext(Dispatchers.IO) {
        val resolvedRuntimeId = runtimeId
            ?: currentSupportedRuntime(context)?.id
            ?: RuntimeEnvironments.current(context).id
        val host = if (ensureHost) {
            LocalServerManager.ensureRustHost(context.applicationContext)
        } else {
            LocalServerManager.activeRustHost()
        } ?: return@withContext NativeStatus(running = false, runtimeId = resolvedRuntimeId)

        val response = host.call(
            "/api/local/dsh/status",
            JSONObject().put("runtime_id", resolvedRuntimeId),
            timeoutSeconds = STATUS_TIMEOUT_SECONDS,
        )
        val running = response.optBoolean("running", false)
        val session = if (running) {
            parseNativeSession(
                json = response,
                fallbackRuntimeId = resolvedRuntimeId,
                fallbackExecutionId = "",
                fallbackPort = DEFAULT_PORT,
            )
        } else {
            null
        }
        NativeStatus(
            running = running && session != null,
            runtimeId = session?.runtimeId ?: response.optNonBlankString("runtime_id") ?: resolvedRuntimeId,
            host = host,
            session = session,
        )
    }

    /** Stops the Rust-hosted DSH daemon for [runtimeId] (optionally scoped to [executionId]). */
    suspend fun stop(
        runtimeId: String,
        executionId: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val host = LocalServerManager.localHostForCleanup() ?: return@withContext false
        val body = JSONObject().put("runtime_id", runtimeId).apply {
            if (!executionId.isNullOrBlank()) {
                put("execution_id", executionId)
            }
        }
        val response = host.call(
            "/api/local/dsh/stop",
            body,
            timeoutSeconds = STOP_TIMEOUT_SECONDS,
        )
        response.optBoolean("stopped", true)
    }

    fun startupLogFile(context: Context, runtimeId: String): File {
        val safeId = runtimeId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(context.applicationContext.cacheDir, "dsh-startup-$safeId.log")
    }

    fun readRecentLogs(log: File, maxLines: Int = MAX_RECENT_LOG_LINES): List<String> = runCatching {
        if (!log.isFile || log.length() <= 0L) return@runCatching emptyList()
        val text = RandomAccessFile(log, "r").use { file ->
            val maxRead = 16L * 1024L
            val start = (file.length() - maxRead).coerceAtLeast(0L)
            file.seek(start)
            val bytes = ByteArray((file.length() - start).toInt())
            file.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
        text.lineSequence()
            .map { redactSensitive(it).trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .takeLast(maxLines)
    }.getOrDefault(emptyList())

    internal fun redactSensitive(line: String): String = line
        .replace(Regex("""(\?token=)[^\s&]+"""), "$1[REDACTED]")
        .replace(Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*"""), "$1[REDACTED]")
        .replace(Regex("""(?i)((?:token|secret|password|credential|api[_-]?key)\s*[:=]\s*)\S+"""), "$1[REDACTED]")

    private fun sanitizedBaseEnv(runtime: RuntimeEnvironment): Map<String, String> =
        runtime.processEnvironmentDefaults().toMutableMap().apply {
            remove(DEEPSEEK_API_KEY_ENV)
            putIfAbsent("DSH_HOME", "${runtime.homePath}/.dsh")
        }

    private fun selectLoopbackPort(preferredPort: Int): Int {
        if (preferredPort in 1..65535 && isPortAvailable(preferredPort)) return preferredPort
        return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }

    private fun isPortAvailable(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
    } catch (_: IOException) {
        false
    }

    private fun parseNativeSession(
        json: JSONObject,
        fallbackRuntimeId: String,
        fallbackExecutionId: String,
        fallbackPort: Int,
    ): NativeSession? {
        val runtimeId = json.optNonBlankString("runtime_id") ?: fallbackRuntimeId
        val executionId = json.optNonBlankString("execution_id") ?: fallbackExecutionId
        val generation = json.opt("generation")
            ?.takeIf { it != JSONObject.NULL }
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: ""

        val launchUrl = json.optNonBlankString("launch_url")
        val rawBaseUrl = json.optNonBlankString("base_url")
        val parsedUri = (launchUrl ?: rawBaseUrl)?.let { runCatching { URI(it) }.getOrNull() }

        val jsonPort = json.optInt("port", -1).takeIf { it > 0 }
        val uriPort = parsedUri?.port?.takeIf { it > 0 }
        val port = jsonPort ?: uriPort ?: fallbackPort

        val host = parsedUri?.host?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        val scheme = parsedUri?.scheme?.takeIf { it.isNotBlank() } ?: "http"
        val authority = "$host:$port"
        val baseUrl = rawBaseUrl?.trimEnd('/') ?: "$scheme://$authority"
        val launchToken = launchUrl?.let(::extractLaunchToken).orEmpty()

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
            launchToken = launchToken,
        )
    }

    private fun extractLaunchToken(rawUrl: String): String? {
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

    private suspend fun enrichStartupFailure(failure: Throwable, log: File): Throwable {
        val raw = failure.message.orEmpty()
        if (raw.isBlank()) return failure
        if (!log.isFile || log.length() == 0L) {
            runCatching { delay(120L) }
        }
        val base = raw.replace(Regex("""\.?\s*Startup log:\s*\S+"""), "").trim().trimEnd('.')
        val excerpt = readStartupLogTail(log)
        val enriched = when {
            excerpt != null -> "$base\n$excerpt"
            raw.contains("Startup log:") -> "$base（启动日志为空，可能是残留进程冲突或进程提前退出）"
            else -> return failure
        }
        return IOException(enriched, failure)
    }

    private fun readStartupLogTail(log: File): String? {
        val lines = readRecentLogs(log, maxLines = 6)
        return if (lines.isEmpty()) null else lines.joinToString("\n").takeLast(500)
    }

    private fun JSONObject.optNonBlankString(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }
}
