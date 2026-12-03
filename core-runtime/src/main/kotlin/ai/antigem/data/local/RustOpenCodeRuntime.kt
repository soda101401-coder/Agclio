package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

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

    private class Binding(val componentVersion: String?, val connection: Connection, val terminal: TerminalTarget,
        val ownerRecord: String?, val exited: AtomicBoolean,
        val observationEnded: AtomicBoolean) {
        val host get() = connection.host
        val executable get() = terminal.executable
        val live get() = host.isAlive && !exited.get()
    }
    private val bindings = java.util.concurrent.ConcurrentHashMap<String, Binding>()
    private val _bindingRevision = MutableStateFlow(0L)
    val bindingRevision = _bindingRevision.asStateFlow()
    private val starting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val startupErrors = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun projectBinding(runtime: RuntimeEnvironment, host: RustLocalBridge.Session,
        native: JSONObject, exited: AtomicBoolean = AtomicBoolean(),
        observationEnded: AtomicBoolean = AtomicBoolean(true)): Binding {
        val generation = native.getString("generation")
        bindings[runtime.id]?.takeIf {
            it.host === host && it.connection.generation == generation && it.live
        }?.let { return it }
        val password = native.getString("password")
        val terminal = TerminalTarget(runtime, native.getString("executable"),
            "http://127.0.0.1:${native.getInt("port")}",
            mapOf("OPENCODE_PASSWORD" to password, "OPENCODE_SERVER_PASSWORD" to password))
        return Binding(native.getString("version"),
            Connection(host, generation, runtime.id), terminal,
            native.getString("execution_id").takeIf { runtime is RuntimeEnvironment.Termux },
            exited, observationEnded).also {
            bindings[runtime.id] = it
            _bindingRevision.update { revision -> revision + 1 }
        }
    }

    /** Read the existing native owner without allocating a launch plan or ticket. */
    private fun nativeBinding(host: RustLocalBridge.Session, runtime: RuntimeEnvironment,
        timeoutSeconds: Long = 2): Binding? {
        val result = host.call("/api/local/opencode/binding",
            JSONObject().put("runtime_id", runtime.id), timeoutSeconds = timeoutSeconds)
        if (result.optBoolean("bound")) return projectBinding(runtime, host, result)
        bindings[runtime.id]?.takeIf { it.host === host }?.let {
            if (bindings.remove(runtime.id, it)) _bindingRevision.update { revision -> revision + 1 }
        }
        return null
    }

    private fun probeVersion(connection: Connection): String? {
        return try {
            val status = connection.host.call(
                "/api/opencode/status",
                timeoutSeconds = 2,
                headers = mapOf("X-Agclio-OpenCode-Generation" to connection.generation)
            )
            status.optString("version").takeIf { status.optBoolean("running") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    fun managesLocal(context: Context): Boolean {
        if (!LocalServerManager.rustHostAvailable(context)) return false
        if (bindings.values.any { it.live }) return true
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

    private fun termuxHomeIdentity(context: Context, runtime: RuntimeEnvironment.Termux): String {
        val home = java.io.File(runtime.homePath).canonicalFile
        check(home == java.io.File(context.filesDir.canonicalFile, "home") && home.isDirectory)
        val stat = android.system.Os.stat(home.absolutePath)
        return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
    }

    /** Same per-guest Go-format files, now owned by the authenticated Rust host.
     * Hold the runtime selection lock and guest lease across persistence and reload. */
    private fun configLocked(context: Context, runtime: RuntimeEnvironment,
        host: RustLocalBridge.Session, action: String, id: String = "", value: JSONObject? = null,
        ownerRecord: String? = null, generation: String? = null): JSONObject {
        val body = JSONObject().put("action", action).put("id", id).put("value", value ?: JSONObject.NULL)
        fun request(): JSONObject =
            host.call("/api/local/opencode/config", body,
                timeoutSeconds = 60L.takeIf { action == "models.fetch" },
                headers = generation?.let { mapOf("X-Agclio-OpenCode-Generation" to it) }.orEmpty())
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentLease.use(context, runtime.distro).use {
                body.put("distro", runtime.distro.container)
                request()
            }
            is RuntimeEnvironment.Termux -> {
                body.put("runtime", "termux").put("home_identity", termuxHomeIdentity(context, runtime))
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
                val binding = bindings[runtime.id]?.takeIf { it.host === host && it.live && !it.observationEnded.get() }
                    ?: nativeBinding(host, runtime)
                configLocked(context, runtime, host, action, id, value, binding?.ownerRecord, binding?.connection?.generation)
            }
        }

    /** Inspect the current binding without starting or replacing a process. */
    suspend fun activeConnection(context: Context, runtimeId: String? = null): Connection? = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        if (!isAgentEnabled(context)) return@withContext null
        val host = LocalServerManager.activeRustHost() ?: return@withContext null
        bindings[id]?.takeIf { it.host === host && it.live && !it.observationEnded.get() }?.let {
            return@withContext it.connection
        }
        val runtime = RuntimeEnvironments.byId(context, id) ?: return@withContext null
        lockFor(id).withLock {
            if (!LocalServerManager.isCurrentRustHost(host)) return@withLock null
            try {
                nativeBinding(host, runtime)?.connection
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed query does not retire a live native instance.
                null
            }
        }
    }

    fun activeConnections(context: Context): List<Connection> =
        if (!isAgentEnabled(context)) emptyList() else bindings.values.mapNotNull {
            it.takeIf { binding -> LocalServerManager.ownsRustHostProcess(binding.host) &&
                binding.live }?.connection
        }

    internal fun recoveryRuntimeIds(host: RustLocalBridge.Session?): Set<String> =
        bindings.values.filter { host == null || it.host === host }
            .mapTo(mutableSetOf()) { it.connection.runtimeId }

    internal suspend fun retireHostBindings(host: RustLocalBridge.Session?): Set<String> =
        coroutineScope {
            startups.keys.toList().map { id ->
                async {
                    lockFor(id).withLock {
                        val binding = bindings[id] ?: return@withLock null
                        if (binding.host !== host && !binding.host.processExited) return@withLock null
                        bindings.remove(id, binding)
                        _bindingRevision.update { it + 1 }
                        id
                    }
                }
            }.awaitAll().filterNotNull().toSet()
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
            check(binding.connection == connection && binding.host.isAlive && binding.live &&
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

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        stopNativeInstances { !isAgentEnabled(context) }
    }

    private suspend fun stopNativeInstances(shouldStop: () -> Boolean) {
        if (!shouldStop()) return
        startups.values.toList().forEach { it.lock.withLock {} }
        if (!shouldStop()) return
        val host = LocalServerManager.localHostForCleanup() ?: return
        val previous = bindings.toMap()
        host.call("/api/local/opencode/stop-all", JSONObject(), timeoutSeconds = 65)
        previous.forEach { (id, binding) ->
            lockFor(id).withLock {
                if (binding.host === host && bindings.remove(id, binding)) {
                    _bindingRevision.update { it + 1 }
                }
            }
        }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            if (previousRuntime == null) {
                stopNativeInstances { ai.antigem.data.preferences.AuthPreferences.currentRemoteMode }
            } else {
                val id = previousRuntime.id
                lockFor(id).withLock {
                    if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return@withLock
                    val host = LocalServerManager.localHostForCleanup() ?: return@withLock
                    host.call("/api/local/opencode/stop", JSONObject().put("runtime_id", id), timeoutSeconds = 65)
                    bindings[id]?.takeIf { it.host === host }?.let {
                        if (bindings.remove(id, it)) _bindingRevision.update { revision -> revision + 1 }
                    }
                }
            }
        }.onFailure {
            android.util.Log.w("RustOpenCodeRuntime", "OpenCode cleanup after runtime switch failed", it)
        }
    }

    fun isStarting(runtimeId: String): Boolean = runtimeId in starting

    suspend fun connectionHealthy(context: Context, runtimeId: String): Boolean = withContext(Dispatchers.IO) {
        val connection = activeConnection(context, runtimeId) ?: return@withContext false
        val binding = bindings[runtimeId]?.takeIf { it.connection == connection } ?: return@withContext false
        probeVersion(binding.connection) != null && bindings[runtimeId] === binding &&
            binding.live && LocalServerManager.isCurrentRustHost(binding.host)
    }

    suspend fun status(context: Context): Status = withContext(Dispatchers.IO) {
        val id = RuntimeEnvironments.current(context).id
        if (id in starting) return@withContext Status(installed = true, running = false, starting = true)
        run {
            val connection = activeConnection(context, id)
            val binding = bindings[id]?.takeIf { it.connection == connection }
            val runtime = binding?.terminal?.runtime ?: selected(context)
            val version = if (binding != null) binding.componentVersion else componentVersion(context, runtime)
            val binary = binding?.executable ?: resolve(runtime)
            val running = binding != null
            val reported = binding?.let { probeVersion(it.connection) }
            Status(binary != null, reported != null, binary,
                reported ?: version.takeIf {
                    binary != null && (binding != null ||
                        RuntimeEnvironments.resolveManagedCli(runtime, "opencode") == binary)
                },
                when {
                    binary == null -> if (version != null) "已选 OpenCode 版本与当前运行环境不兼容。" else "请先安装 OpenCode CLI。"
                    running && reported == null -> "OpenCode 进程仍在运行，但 Rust Host 未收到原生服务状态。"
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
            check(binding.connection == connection && binding.live &&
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

    suspend fun bindForRuntime(context: Context, runtimeId: String, restart: Boolean = false): Connection =
        bind(context, restart = restart, runtimeId = runtimeId)

    internal suspend fun bind(context: Context, restart: Boolean, runtimeId: String?,
        warmupHost: (() -> RustLocalBridge.Session)? = null): Connection = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        startupFor(id).start(restart) {
            val capturedHost = warmupHost?.invoke()
            val app = context.applicationContext
            check(isAgentEnabled(app) && LocalServerManager.rustHostAvailable(app))
            bindings[id]?.let {
                if (!restart && it.live && !it.observationEnded.get() && LocalServerManager.ownsRustHostProcess(it.host)) {
                    return@start it.connection
                }
            }
            starting.add(id)
            startupErrors.remove(id)
            _bindingRevision.update { it + 1 }
            try {
                val runtime = selected(app, id)
                val host = capturedHost ?: LocalServerManager.ensureRustHost(app)
                if (!restart) {
                    nativeBinding(host, runtime, timeoutSeconds = 65)?.let {
                        return@start it.connection
                    }
                }
                RuntimeEnvironments.withUse(runtime) {
                    val executable = resolve(runtime) ?: error("当前运行环境未找到 OpenCode CLI。")
                    val configPath = "${runtime.homePath}/.antigem_bridge/opencode/opencode.json"
                    // The runtime adapts the argv/env to Android or the guest;
                    // Rust materializes its own private endpoint at admission.
                    val password = "__AGCLIO_OPENCODE_PASSWORD__"
                    val credentials = mapOf("OPENCODE_PASSWORD" to password, "OPENCODE_SERVER_PASSWORD" to password)
                    val env = environment(runtime) + credentials + mapOf(
                        "OPENCODE_DISABLE_AUTOUPDATE" to "1", "OPENCODE_CONFIG" to configPath
                    )
                    val argv = listOf(executable, "serve", "--hostname", "127.0.0.1", "--port", "__AGCLIO_OPENCODE_PORT__")
                    val launch = runtime.buildLaunchPlan(RuntimeLaunchRequest(argv, runtime.homePath, env))
                    val ticket = RuntimeEnvironments.acquireTicket(app, runtime)
                    val exited = AtomicBoolean()
                    val observationEnded = AtomicBoolean()
                    val native = try {
                        val body = JSONObject().put("runtime_id", runtime.id)
                            .put("restart", restart).put("execution_id", ticket.executionId)
                            .put("executable", executable)
                            .put("argv", JSONArray(listOf(launch.executable) + launch.args.drop(1)))
                            .put("cwd", launch.cwd).put("env", JSONObject(launch.environment.associate {
                                it.substringBefore('=') to it.substringAfter('=')
                            }))
                        if (runtime is RuntimeEnvironment.Termux) {
                            body.put("termux_home_identity", termuxHomeIdentity(app, runtime))
                        }
                        warmupHost?.invoke()
                        ticket.arm()
                        try {
                            host.call("/api/local/opencode/bind", body, timeoutSeconds = 65)
                        } catch (failure: IOException) {
                            currentCoroutineContext().ensureActive()
                            if (!host.isAlive) throw failure
                            // The native host replays this exact execution record.
                            // A lost response is not a new launch or restart.
                            host.call("/api/local/opencode/bind", body, timeoutSeconds = 65)
                        }
                    } finally {
                        ticket.watchUntilReaped(host, "opencode-stdio-lease", onTerminal = {
                            if (exited.compareAndSet(false, true)) _bindingRevision.update { it + 1 }
                        }, onObservationEnded = { observationEnded.set(true) })
                    }
                    projectBinding(runtime, host, native, exited, observationEnded).connection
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
