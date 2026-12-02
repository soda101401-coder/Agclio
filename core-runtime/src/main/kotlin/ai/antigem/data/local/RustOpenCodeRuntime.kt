package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONException
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Independent OpenCode process, supervised by the selected Rust runtime.
 * The shared host forwards the native HTTP/SSE protocol to a private endpoint.
 * The Rust host owns the local overlay and model discovery; the legacy bridge
 * remains a remote and legacy-environment compatibility path.
 */
object RustOpenCodeRuntime {
    private val startups = java.util.concurrent.ConcurrentHashMap<String, RuntimeStartupGate>()
    private fun startupFor(runtimeId: String) = startups.computeIfAbsent(runtimeId) { RuntimeStartupGate() }
    private fun lockFor(runtimeId: String): Mutex = startupFor(runtimeId).lock
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            android.util.Log.w("RustOpenCodeRuntime", "Unhandled OpenCode runtime error", throwable)
        }
    )
    private val healthClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(2, TimeUnit.SECONDS).build()

    data class Status(val installed: Boolean, val running: Boolean, val binary: String? = null,
        val version: String? = null, val error: String? = null, val starting: Boolean = false)

    data class Connection(val host: RustLocalBridge.Session, val generation: String,
        val runtimeId: String)

    // This is not a data class: the short-lived server secret must never
    // appear in a generated toString() or ordinary diagnostic log.
    class TerminalTarget internal constructor(
        val runtime: RuntimeEnvironment, val executable: String, val serverUrl: String,
        val environment: Map<String, String>
    )

    private class Binding(val runtime: RuntimeEnvironmentIdentity, val componentVersion: String?,
        val executable: String, val connection: Connection, val handle: RuntimeExecutionHandle,
        val terminal: TerminalTarget, val serverVersion: String, val ownerRecord: String? = null) {
        val host get() = connection.host
        @Volatile var retiring = false
        @Volatile var lastHealthCheck = SystemClock.elapsedRealtime()
        @Volatile var reportedVersion: String? = serverVersion
    }
    private val bindings = java.util.concurrent.ConcurrentHashMap<String, Binding>()
    private val _bindingRevision = MutableStateFlow(0L)
    val bindingRevision = _bindingRevision.asStateFlow()
    private val starting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val startupErrors = java.util.concurrent.ConcurrentHashMap<String, String>()
    // Retain identity if startup fails after admission; never silently retry through Go.
    private class PendingOwner(val runtime: RuntimeEnvironment.Termux, val host: RustLocalBridge.Session, val record: String)
    private var pendingOwner: PendingOwner? = null

    /** Validate the authenticated v2 identity, not just an arbitrary HTTP 200.
     * Do not log response bodies, headers or the private endpoint credential. */
    private fun probeVersion(url: String, password: String, onRejected: (String) -> Unit = {}): String? {
        val request = Request.Builder().url("$url/api/info")
            .header("Authorization", Credentials.basic("opencode", password)).build()
        return try {
            healthClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    onRejected("原生 /api/info 返回 HTTP ${response.code}")
                    return null
                }
                val info = JSONObject(response.peekBody(64 * 1024L).string())
                val version = info.opt("version") as? String
                version?.takeIf { it.isNotBlank() }
            }
        } catch (failure: IOException) {
            onRejected("原生 /api/info 连接失败：${failure.javaClass.simpleName}")
            null
        } catch (_: JSONException) {
            onRejected("原生 /api/info 返回非预期 JSON")
            null
        }
    }

    fun managesLocal(context: Context): Boolean {
        if (!LocalServerManager.rustHostAvailable(context)) return false
        if (bindings.values.any { LocalServerManager.ownsRustHostProcess(it.host) && it.handle.process.isAlive }) return true
        val runtime = RuntimeEnvironments.current(context)
        return (runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled && runtime.supportsStdio) ||
            (runtime is RuntimeEnvironment.Termux && RustProcessRuntime.packaged(context))
    }

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.OPENCODE in AgentPreferences.enabledSync(context)

    private fun selected(context: Context, runtimeId: String? = null): RuntimeEnvironment {
        check(LocalServerManager.rustHostAvailable(context)) { "Independent OpenCode is unavailable for this connection" }
        check(isAgentEnabled(context)) { "OpenCode is disabled in Agent settings" }
        val selected = if (runtimeId == null) RuntimeEnvironments.current(context)
            else checkNotNull(RuntimeEnvironments.byId(context, runtimeId)) { "OpenCode 会话所属的环境不可用：$runtimeId" }
        val runtime = selected
        check(runtime.isInstalled && runtime.supportsStdio) {
            "OpenCode 需要兼容的运行环境及 Rust 执行器。"
        }
        check(runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux)
        return runtime
    }

    private fun environment(runtime: RuntimeEnvironment): Map<String, String> = runtime.processEnvironmentDefaults()

    private fun componentVersion(context: Context, runtime: RuntimeEnvironment): String? = when (runtime) {
        is RuntimeEnvironment.Termux -> SharedTools.readInstalledCliVersion(java.io.File(runtime.homePath), "opencode")
        is RuntimeEnvironment.IndependentLinux -> SharedTools.readInstalledCliVersion(
            java.io.File(LinuxEnvironmentManager.rootfs(context, runtime.distro), "root"), "opencode"
        )
        else -> null
    }

    /** Resolve the OpenCode CLI actually installed in Termux without runtime store overrides. */
    private fun resolveTermux(runtime: RuntimeEnvironment.Termux): String? {
        val prefs = ai.antigem.data.preferences.AuthPreferences.getInstance(runtime.context)
        val custom = prefs.getOpenCodeBinaryPathSync().trim()
        val explicit = custom.isNotEmpty() && custom != prefs.getDefaultOpenCodeBinaryPath()
        if (!explicit) RuntimeEnvironments.resolveManagedCli(runtime, "opencode")?.let { return it }
        val candidate = if (explicit) custom.replaceFirst(Regex("^~/"), "${runtime.homePath}/") else "opencode"
        return try {
            runtime.resolveExecutable(candidate, runtime.homePath, environment(runtime))
        } catch (_: RuntimeExecutableNotFound) { null }
    }

    private fun resolve(runtime: RuntimeEnvironment): String? {
        if (runtime is RuntimeEnvironment.Termux) return resolveTermux(runtime)
        check(runtime is RuntimeEnvironment.IndependentLinux)
        return try {
            RuntimeEnvironments.resolveManagedCli(runtime, "opencode") ?:
                runtime.resolveExecutable("opencode", runtime.homePath, environment(runtime))
        } catch (_: RuntimeExecutableNotFound) { null }
    }

    /** Same per-guest Go-format files, now owned by the authenticated Rust host.
     * Hold the runtime selection lock and guest lease across persistence and reload. */
    private fun configLocked(context: Context, runtime: RuntimeEnvironment,
        host: RustLocalBridge.Session, action: String, id: String = "", value: JSONObject? = null,
        ownerRecord: String? = null): JSONObject {
        val body = JSONObject().put("action", action).put("id", id).put("value", value ?: JSONObject.NULL)
        fun request(): JSONObject =
            if (action != "models.fetch") host.call("/api/local/opencode/config", body)
            else {
                val request = Request.Builder().url(host.baseUrl + "/api/local/opencode/config")
                    .header(host.authHeaderName, "1")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                healthClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS)
                    .build().newCall(request).execute().use { response ->
                        val result = JSONObject(response.body?.string().orEmpty())
                        check(response.isSuccessful && result.optBoolean("success")) {
                            result.optString("error").ifBlank { "OpenCode 模型探测失败" }
                        }
                        result
                    }
            }
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentLease.use(context, runtime.distro).use {
                body.put("distro", runtime.distro.container)
                request()
            }
            is RuntimeEnvironment.Termux -> {
                val home = java.io.File(runtime.homePath).canonicalFile
                check(home == java.io.File(context.filesDir.canonicalFile, "home") && home.isDirectory)
                val stat = android.system.Os.stat(home.absolutePath)
                val identity = java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
                body.put("runtime", "termux").put("home_identity", identity)
                ownerRecord?.let {
                    require(it.matches(Regex("[0-9a-f]{32}")))
                    body.put("owner_record", it)
                }
                request()
            }
            else -> error("Unsupported OpenCode configuration runtime")
        }
    }

    suspend fun config(context: Context, action: String, id: String = "", value: JSONObject? = null,
        runtimeId: String? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val runtime = selected(context, runtimeId)
            lockFor(runtime.id).withLock {
                val host = LocalServerManager.ensureRustHost(context)
                if (runtime is RuntimeEnvironment.Termux) {
                    // A configuration request may be the first caller after
                    // host retirement; retire the old service before touching HOME.
                    bindings[runtime.id]?.takeIf {
                        it.runtime == runtime.identity &&
                            (it.host != host || !it.handle.process.isAlive)
                    }?.let { stopLocked(runtime.id) }
                    recoverPendingOwner(context, host)
                }
                val record = bindings[runtime.id]?.takeIf { it.host == host }?.ownerRecord
                val result = configLocked(context, runtime, host, action, id, value, record)
                if (action !in setOf("providers.list", "mcp.list", "models.fetch")) {
                    val binding = bindings[runtime.id]?.takeIf { it.host == host &&
                        it.host.isAlive && it.handle.process.isAlive }
                    if (binding != null) {
                        try {
                            val request = Request.Builder()
                                .url(host.baseUrl + "/api/opencode/x/location/reload")
                                .header(host.authHeaderName, "1")
                                .header("X-Agclio-OpenCode-Generation", binding.connection.generation)
                                .post("{}".toRequestBody("application/json".toMediaType())).build()
                            healthClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
                                .newCall(request).execute().use { check(it.isSuccessful) }
                        } catch (failure: Exception) {
                            throw IOException("配置已保存，但 OpenCode 尚未重新加载；请重启 OpenCode 后检查。", failure)
                        }
                    }
                }
                result
            }
        }

    /** Inspect the current binding without starting or replacing a process. */
    suspend fun activeConnection(context: Context, runtimeId: String? = null): Connection? = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        bindings[id]?.takeIf { !it.retiring && isAgentEnabled(context) && LocalServerManager.ownsRustHostProcess(it.host) &&
            it.handle.process.isAlive }?.connection
    }

    fun activeConnections(context: Context): List<Connection> =
        if (!isAgentEnabled(context)) emptyList() else bindings.values.mapNotNull {
            it.takeIf { binding -> !binding.retiring && LocalServerManager.ownsRustHostProcess(binding.host) &&
                binding.handle.process.isAlive }?.connection
        }

    /** Native PTY socket tickets are single-use and scoped to the current process/location.
     * HTTP remains on the authenticated Rust relay; WebSocket uses its exact private loopback
     * endpoint because the HTTP relay deliberately strips Upgrade headers. No password export. */
    suspend fun nativePtySocketRequest(context: Context, connection: Connection, id: String,
        directory: String, ticket: String): Request = withContext(Dispatchers.IO) {
        require(id.matches(Regex("pty_[A-Za-z0-9_-]{1,124}")))
        require(directory.startsWith("/") && '\u0000' !in directory)
        require(ticket.isNotBlank() && ticket.length <= 4096 && ticket.none(Char::isISOControl))
        lockFor(connection.runtimeId).withLock {
            val binding = bindings[connection.runtimeId] ?: error("OpenCode server stopped")
            check(binding.connection == connection && binding.host.isAlive && binding.handle.process.isAlive &&
                managesLocal(context) && isAgentEnabled(context) &&
                LocalServerManager.ownsRustHostProcess(binding.host)) { "OpenCode runtime changed" }
            val endpoint = binding.terminal.serverUrl.toHttpUrl()
            check(endpoint.host == "127.0.0.1" && endpoint.scheme == "http")
            val url = endpoint.newBuilder().addPathSegments("api/pty").addPathSegment(id)
                .addPathSegment("connect").addQueryParameter("location[directory]", directory)
                .addQueryParameter("ticket", ticket).build()
            Request.Builder().url(url).build()
        }
    }

    private fun recoverPendingOwner(context: Context, currentHost: RustLocalBridge.Session? = null) {
        val pending = pendingOwner ?: return
        val receipt = RustTerminalRuntime.inspectStdio(context, pending.record)
        check(receipt != null && receipt.confirmsCleanup(pending.record, receipt.exitCode, stdio = true)) {
            "OpenCode 上一次执行的清理尚未确认；请勿切换到旧服务。"
        }
        val host = currentHost ?: pending.host
        check(LocalServerManager.isCurrentRustHost(host)) {
            "OpenCode 所有权恢复需要重启 Rust Host 后重新进入。"
        }
        configLocked(context, pending.runtime, host, "owner.release", ownerRecord = pending.record)
        pendingOwner = null
    }

    private fun stopLocked(runtimeId: String) {
        val binding = bindings[runtimeId] ?: return
        binding.retiring = true
        _bindingRevision.update { it + 1 }
        val termux = binding.terminal.runtime as? RuntimeEnvironment.Termux
        if (termux != null && binding.ownerRecord != null) {
            pendingOwner = PendingOwner(termux, binding.host, binding.ownerRecord)
        }
        runCatching { binding.host.clearOpenCodeEndpoint(binding.connection.generation) }
        binding.handle.terminateTree()
        check(binding.handle.process.waitFor(6, TimeUnit.SECONDS)) { "OpenCode process exit was not confirmed" }
        bindings.remove(runtimeId, binding)
        _bindingRevision.update { it + 1 }
        if (termux != null && binding.ownerRecord != null && LocalServerManager.ownsRustHostProcess(binding.host)) {
            runCatching { recoverPendingOwner(termux.context) }
                .onFailure { android.util.Log.w("RustOpenCodeRuntime", "Termux OpenCode owner cleanup deferred", it) }
        }
    }

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        bindings.keys.toList().forEach { id ->
            lockFor(id).withLock { if (!isAgentEnabled(context)) stopLocked(id) }
        }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            val ids = previousRuntime?.id?.let(::listOf) ?: bindings.keys.toList()
            ids.forEach { id ->
                lockFor(id).withLock {
                    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) stopLocked(id)
                }
            }
        }.onFailure {
            android.util.Log.w("RustOpenCodeRuntime", "OpenCode cleanup after runtime switch failed", it)
        }
    }

    private fun checkedVersion(binding: Binding): String? = synchronized(binding) {
        if (SystemClock.elapsedRealtime() - binding.lastHealthCheck >= 3_000) {
            binding.reportedVersion = probeVersion(binding.terminal.serverUrl,
                checkNotNull(binding.terminal.environment["OPENCODE_PASSWORD"]))
            binding.lastHealthCheck = SystemClock.elapsedRealtime()
        }
        binding.reportedVersion
    }

    fun isStarting(runtimeId: String): Boolean = runtimeId in starting

    suspend fun connectionHealthy(context: Context, runtimeId: String): Boolean = withContext(Dispatchers.IO) {
        val connection = activeConnection(context, runtimeId) ?: return@withContext false
        val binding = bindings[runtimeId]?.takeIf { it.connection == connection } ?: return@withContext false
        checkedVersion(binding) == binding.serverVersion && activeConnection(context, runtimeId) == connection
    }

    suspend fun status(context: Context): Status = withContext(Dispatchers.IO) {
        val id = RuntimeEnvironments.current(context).id
        if (id in starting) return@withContext Status(installed = true, running = false, starting = true)
        run {
            val binding = bindings[id]?.takeIf {
                !it.retiring && LocalServerManager.ownsRustHostProcess(it.host) && it.handle.process.isAlive && isAgentEnabled(context)
            }
            val runtime = binding?.terminal?.runtime ?: selected(context)
            val version = if (binding != null) binding.componentVersion else componentVersion(context, runtime)
            val binary = binding?.executable ?: resolve(runtime)
            val running = binding != null
            val reported = binding?.let(::checkedVersion)
            val healthy = running && reported != null && reported == binding?.serverVersion
            Status(binary != null, healthy, binary,
                reported ?: version.takeIf {
                    binary != null && (binding != null ||
                        RuntimeEnvironments.resolveManagedCli(runtime, "opencode") == binary)
                },
                when {
                    binary == null -> if (version != null) "已选 OpenCode 版本与当前运行环境不兼容。" else "请先安装 OpenCode CLI。"
                    running && !healthy -> "OpenCode 进程仍在运行，但原生 v2 服务未通过认证健康检查。"
                    else -> startupErrors[id]
                })
        }
    }

    /** The TUI must join the same server, not discover or spawn a second one. */
    suspend fun terminalTarget(context: Context, runtimeId: String? = null, expectedGeneration: String? = null): TerminalTarget =
        withContext(Dispatchers.IO) {
        val connection = if (expectedGeneration != null) {
            checkNotNull(activeConnection(context, runtimeId)) { "OpenCode 服务已停止，请重试。" }
        } else bind(context, restart = false, runtimeId = runtimeId)
        check(expectedGeneration == null || connection.generation == expectedGeneration) { "OpenCode 服务已重启，请重新确认交接。" }
        lockFor(connection.runtimeId).withLock {
            val binding = bindings[connection.runtimeId] ?: error("OpenCode 服务已停止，请重试。")
            check(binding.connection == connection && binding.handle.process.isAlive &&
                LocalServerManager.isCurrentRustHost(binding.host)) {
                "OpenCode 服务实例已切换，请重试。"
            }
            binding.terminal
        }
    }

    suspend fun session(context: Context, restart: Boolean = false): Connection =
        bind(context, restart, runtimeId = null)

    suspend fun bindForNewSession(context: Context): Connection =
        bind(context, restart = false, runtimeId = null)

    suspend fun bindForRuntime(context: Context, runtimeId: String): Connection =
        bind(context, restart = false, runtimeId = runtimeId)

    private suspend fun bind(context: Context, restart: Boolean, runtimeId: String?): Connection = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        startupFor(id).start(restart) {
            val app = context.applicationContext
            check(isAgentEnabled(app) && LocalServerManager.rustHostAvailable(app))
            bindings[id]?.let {
                if (!restart && !it.retiring && it.handle.process.isAlive &&
                    LocalServerManager.ownsRustHostProcess(it.host)) {
                    return@start it.connection
                }
            }
            starting.add(id)
            startupErrors.remove(id)
            _bindingRevision.update { it + 1 }
            try {
                val runtime = selected(app, id)
                RuntimeEnvironments.withUse(runtime) {
                val executable = resolve(runtime) ?: error("当前运行环境未找到 OpenCode CLI。")
                val version = SharedTools.versionForResolvedCli(runtime, "opencode", executable)
                stopLocked(id)
                val host = LocalServerManager.ensureRustHost(app)
                if (runtime is RuntimeEnvironment.Termux) {
                    recoverPendingOwner(app, host)
                }
                // Prepare the overlay before the native supervisor's admission
                // deadline begins, rather than doing filesystem work in its callback.
                configLocked(app, runtime, host, "prepare")
                val configPath = "${runtime.homePath}/.antigem_bridge/opencode/opencode.json"
                val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val password = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
                val env = environment(runtime) + mapOf(
                    // OpenCode v2's official variable; retain the documented old alias
                    // for already installed v2 builds.
                    "OPENCODE_PASSWORD" to password,
                    "OPENCODE_SERVER_PASSWORD" to password,
                    "OPENCODE_DISABLE_AUTOUPDATE" to "1",
                    "OPENCODE_CONFIG" to configPath
                )
                val argv = listOf(executable, "serve", "--hostname", "127.0.0.1", "--port", port.toString())
                val owner = RuntimeExecutionOwner(RuntimeExecutionRole.OPENCODE_SERVER, RuntimeExecutionAgent.OPENCODE)
                val record = if (runtime is RuntimeEnvironment.Termux) RustTerminalRuntime.newId() else null
                val handle = if (runtime is RuntimeEnvironment.Termux && record != null) {
                    val launch = runtime.buildLaunchPlan(RuntimeLaunchRequest(argv, runtime.homePath, env))
                    val launchArgs = listOf(launch.executable) + launch.args.drop(1)
                    val launchEnv = launch.environment.associate { it.substringBefore('=') to it.substringAfter('=') }
                    try {
                        RuntimeExecutions.start(recordId = record, runtimeId = runtime.id, owner = owner) {
                            RustProcessRuntime.startTermuxOwned(app, launchArgs, java.io.File(launch.cwd), launchEnv,
                                redirectErrorStream = true, recordId = record, beforeLaunch = {
                                    configLocked(app, runtime, host, "owner.acquire", ownerRecord = record)
                                    pendingOwner = PendingOwner(runtime, host, record)
                                })
                        }
                    } catch (failure: Exception) {
                        // start() can fail before returning a handle. Its supervisor
                        // already closed the startup stream; release only on receipt.
                        if (pendingOwner?.record == record) runCatching { recoverPendingOwner(app, host) }
                        throw failure
                    }
                } else runtime.start(RuntimeLaunchRequest(argv, runtime.homePath, env,
                    redirectErrorStream = true, owner = owner))
                val generation = java.util.UUID.randomUUID().toString()
                try {
                    handle.process.outputStream.close()
                    val feedback = CliStartupFeedback()
                    val outputReader = Thread({
                        runCatching { handle.process.inputStream.use(feedback::drain) }
                    }, "opencode-stdio-drain").apply { isDaemon = true; start() }
                    val deadline = SystemClock.elapsedRealtime() + 45_000
                    var serverVersion: String? = null
                    var readinessFailure = "尚未收到原生服务响应"
                    while (SystemClock.elapsedRealtime() < deadline && handle.process.isAlive && host.isAlive &&
                        LocalServerManager.isCurrentRustHost(host) && isAgentEnabled(app)) {
                        serverVersion = probeVersion("http://127.0.0.1:$port", password) { readinessFailure = it }
                        if (serverVersion != null) break
                        delay(300)
                    }
                    check(serverVersion != null && handle.process.isAlive && host.isAlive && isAgentEnabled(app) &&
                        LocalServerManager.isCurrentRustHost(host)) {
                        val reason = when {
                            !handle.process.isAlive -> "CLI 已退出（exit=${runCatching { handle.process.exitValue() }.getOrNull() ?: "unknown"}）"
                            !host.isAlive || !LocalServerManager.isCurrentRustHost(host) -> "Rust Host 已退出或切换"
                            !isAgentEnabled(app) -> "OpenCode 已停用"
                            else -> "等待原生服务超时"
                        }
                        if (!handle.process.isAlive) outputReader.join(100)
                        val detail = feedback.summary()?.let { "；CLI：$it" }.orEmpty()
                        "OpenCode 启动失败：$reason；$readinessFailure$detail。"
                    }
                    val connection = Connection(host, generation, runtime.id)
                    host.publishOpenCodeEndpoint(port, password, connection.generation)
                    val terminal = TerminalTarget(runtime, executable, "http://127.0.0.1:$port",
                        mapOf("OPENCODE_PASSWORD" to password, "OPENCODE_SERVER_PASSWORD" to password))
                    val binding = Binding(runtime.identity, version, executable, connection, handle, terminal, checkNotNull(serverVersion), record)
                    bindings[id] = binding
                    _bindingRevision.update { it + 1 }
                    if (runtime is RuntimeEnvironment.Termux) pendingOwner = null
                    scope.launch {
                        val hostWatcher = scope.launch {
                            host.awaitExit()
                            lockFor(id).withLock {
                                if (bindings[id] === binding) runCatching { stopLocked(id) }
                            }
                        }
                        try {
                            runCatching { handle.process.waitFor() }
                        } finally {
                            hostWatcher.cancel()
                            lockFor(id).withLock {
                                if (bindings[id] === binding) runCatching { stopLocked(id) }
                            }
                        }
                    }
                    connection
                } catch (failure: Exception) {
                    runCatching { host.clearOpenCodeEndpoint(generation) }
                    runCatching { handle.terminateTree() }
                    if (record != null && runtime is RuntimeEnvironment.Termux) {
                        runCatching {
                            if (handle.process.waitFor(6, TimeUnit.SECONDS)) recoverPendingOwner(app)
                        }.onFailure { android.util.Log.w("RustOpenCodeRuntime", "OpenCode cleanup not confirmed") }
                    }
                    throw failure
                }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                startupErrors[id] = failure.message ?: failure.javaClass.simpleName
                throw failure
            } finally {
                starting.remove(id)
                _bindingRevision.update { it + 1 }
            }
        }
    }
}
