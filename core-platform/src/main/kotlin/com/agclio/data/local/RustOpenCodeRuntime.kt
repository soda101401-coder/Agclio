package com.agclio.data.local

import com.agclio.data.agent.AgentPreferences
import com.agclio.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Independent OpenCode process, supervised by the selected Rust runtime.
 * The shared host forwards the native HTTP/SSE protocol to a private endpoint.
 * The Rust host owns the local overlay and model discovery; the legacy bridge
 * remains a remote and legacy-environment compatibility path.
 */
object RustOpenCodeRuntime {
    data class Status(val installed: Boolean, val running: Boolean, val binary: String? = null,
        val version: String? = null, val error: String? = null, val starting: Boolean = false,
        val nativeGeneration: String? = null, val nativeProfile: String? = null)

    data class Connection(val host: RustLocalBridge.Session, val generation: String,
        val runtimeId: String, val profile: String? = null)

    // This is not a data class: the short-lived server secret must never
    // appear in a generated toString() or ordinary diagnostic log.
    class TerminalTarget internal constructor(
        val runtime: RuntimeEnvironment, val executable: String, val serverUrl: String,
        val environment: Map<String, String>
    )

    private class Binding(val componentVersion: String?, val connection: Connection, val terminal: TerminalTarget,
        val exited: AtomicBoolean,
        val observationEnded: AtomicBoolean) {
        val policyProtected = AtomicBoolean()
        val observedByChat = AtomicBoolean()
        val host get() = connection.host
        val executable get() = terminal.executable
        val live get() = host.isAlive && !exited.get()
    }
    // Android retains only the runtime-local projection of the native owner.
    private class Instance : RuntimeBindingSlot<Binding>() {
        @Volatile var starting = false
        @Volatile var error: String? = null
    }
    private val instances = RuntimeBindingInventory<Binding, Instance, RustLocalBridge.Session>(
        ::Instance, Binding::host, { it.processExited }, { it.connection.runtimeId }, { it.exited.get() },
    )
    val bindingRevision = instances.bindingRevision
    private fun projectBinding(runtime: RuntimeEnvironment, host: RustLocalBridge.Session,
        native: JSONObject, exited: AtomicBoolean = AtomicBoolean(),
        observationEnded: AtomicBoolean = AtomicBoolean(true)): Binding {
        val generation = native.getString("generation")
        val profile = native.optString("profile").takeIf { it.isNotBlank() && it != "null" }
        val instance = instances.instance(runtime.id)
        instance.binding?.takeIf {
            it.host === host && it.connection.generation == generation && it.connection.profile == profile && it.live
        }?.let { return it }
        val password = native.getString("password")
        val terminal = TerminalTarget(runtime, native.getString("executable"),
            "http://127.0.0.1:${native.getInt("port")}",
            mapOf("OPENCODE_PASSWORD" to password, "OPENCODE_SERVER_PASSWORD" to password))
        return Binding(native.getString("version"),
            Connection(host, generation, runtime.id, profile), terminal,
            exited, observationEnded).also {
            instances.setBinding(instance, it)
        }
    }

    /** Read the existing native owner without allocating a launch plan or ticket. */
    private fun nativeBinding(host: RustLocalBridge.Session, runtime: RuntimeEnvironment,
        timeoutSeconds: Long = 10): Binding? {
        val result = host.call("/api/local/opencode/binding",
            JSONObject().put("runtime_id", runtime.id), timeoutSeconds = timeoutSeconds)
        if (result.optBoolean("bound")) return projectBinding(runtime, host, result)
        val instance = instances.instance(runtime.id)
        instances.invalidateOwner(instance, host)
        return null
    }

    private fun probeVersion(connection: Connection): String? {
        return try {
            val status = connection.host.call(
                "/api/opencode/status",
                timeoutSeconds = 6,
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
        if (instances.values.any { it.binding?.live == true }) return true
        val runtime = RuntimeEnvironments.current(context)
        return (runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled && runtime.supportsStdio) ||
            (runtime is RuntimeEnvironment.Termux && RustProcessRuntime.packaged(context))
    }

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.OPENCODE in AgentPreferences.enabledSync(context)

    private fun selected(context: Context, runtimeId: String? = null,
        preparedRuntime: RuntimeEnvironment? = null): RuntimeEnvironment {
        check(LocalServerManager.rustHostAvailable(context)) { "Independent OpenCode is unavailable for this connection" }
        check(isAgentEnabled(context)) { "OpenCode is disabled in Agent settings" }
        val runtime = preparedRuntime ?: if (runtimeId == null) RuntimeEnvironments.current(context)
            else checkNotNull(RuntimeEnvironments.byId(context, runtimeId)) { "OpenCode 会话所属的环境不可用：$runtimeId" }
        check(runtime.isInstalled && runtime.supportsStdio) {
            "OpenCode 需要兼容的运行环境及 Rust 执行器。"
        }
        check(runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux)
        return runtime
    }

    private fun configuredCustomPath(runtime: RuntimeEnvironment): String? =
        (runtime as? RuntimeEnvironment.Termux)?.let {
            val prefs = com.agclio.data.preferences.AuthPreferences.getInstance(it.context)
            prefs.getOpenCodeBinaryPathSync().trim()
                .takeIf { path -> path.isNotEmpty() && path != prefs.getDefaultOpenCodeBinaryPath() }
                ?.replaceFirst(Regex("^~/"), "${runtime.homePath}/")
        }

    /** Resolve the actual CLI in its bound environment, respecting an explicit Termux path. */
    private fun resolve(runtime: RuntimeEnvironment): String? {
        val custom = configuredCustomPath(runtime)
        return try {
            if (custom == null) RuntimeEnvironments.resolveManagedCli(runtime, "opencode")?.let { return it }
            runtime.resolveExecutable(custom ?: "opencode",
                runtime.homePath, runtime.processEnvironmentDefaults())
        } catch (_: RuntimeExecutableNotFound) { null }
    }

    private fun configDirectory(context: Context, runtime: RuntimeEnvironment,
        profile:String=AgentPersistentStorage.activeProfile(context)):String {
        AgentPersistentStorage.ensureMigrated(context,runtime,AgentPersistentStorage.AgentScope.OPENCODE,profile)
        return AgentPersistentStorage.hostOpenCodeConfigDir(context,profile).absolutePath
    }

    /** Resolve the real APP-owned path and perform existing migration under its environment lease. */
    suspend fun sharedMcpConfigScope(context: Context, runtime: RuntimeEnvironment, profile: String): JSONObject =
        RuntimeEnvironments.withUse(runtime) {
            check(AgentPersistentStorage.activeProfile(context) == profile)
            JSONObject().put("directory", configDirectory(context, runtime, profile))
                .put("selectedRuntimeId", RuntimeEnvironments.current(context).id)
        }

    /** The same native environment used by the admitted OpenCode server,
     * minus its private transport credentials. */
    fun nativePluginEnvironment(context:Context,runtime:RuntimeEnvironment,profile:String):Map<String,String> =
        runtime.processEnvironmentDefaults()+AgentPersistentStorage.guestXdgEnvironment(context,runtime,profile)+
            openCodeStandaloneEnvironment("opencode",runtime.identity.type)+mapOf(
                "OPENCODE_DISABLE_AUTOUPDATE" to "1",
                "OPENCODE_CONFIG" to AgentPersistentStorage.guestOpenCodeConfigFile(context,runtime,profile),
            )

    suspend fun config(context: Context, action: String, id: String = "", value: JSONObject? = null,
        runtimeId: String? = null, validateBinding: ((Connection?) -> Unit)? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val runtime = selected(context, runtimeId)
            suspend fun request(host: RustLocalBridge.Session, binding: Binding? = null): JSONObject =
                RuntimeEnvironments.withUse(runtime) {
                    val body = JSONObject().put("action", action).put("id", id)
                        .put("value", value ?: JSONObject.NULL).put("directory", configDirectory(context, runtime))
                    host.call("/api/local/opencode/config", body,
                        timeoutSeconds = 60L.takeIf { action == "models.fetch" },
                        headers = binding?.let { mapOf("X-Agclio-OpenCode-Generation" to it.connection.generation) }.orEmpty())
                }
            // Config reads and provider discovery do not depend on a running CLI.
            if (action in setOf("providers.list", "mcp.list", "models.fetch")) {
                return@withContext request(LocalServerManager.ensureRustHost(context))
            }
            val instance = instances.instance(runtime.id)
            instance.lock.withLock {
                val host = LocalServerManager.ensureRustHost(context)
                val binding = instance.binding?.takeIf { it.host === host && it.live && !it.observationEnded.get() }
                    ?: nativeBinding(host, runtime)
                validateBinding?.invoke(binding?.connection)
                request(host, binding)
            }
        }

    /** Pass the observed owner and Android paths to the existing Rust config service. */
    suspend fun <T> withMcpInventoryRequest(
        context: Context, runtimeId: String, profile: String, directory: String?, observed: Connection?,
        read: suspend (Request) -> T,
    ): T = withContext(Dispatchers.IO) {
        val runtime = selected(context, runtimeId)
        val host = observed?.host ?: LocalServerManager.ensureRustHost(context)
        RuntimeEnvironments.withUse(runtime) {
            val target = JSONObject().put("runtimeId", runtimeId).put("directory", directory ?: JSONObject.NULL)
            val body = JSONObject().put("action", "mcp.inventory").put("value", target)
                .put("directory", configDirectory(context, runtime, profile))
            val request = Request.Builder().url("${host.baseUrl}/api/local/opencode/config")
                .header(host.authHeaderName, "1").apply {
                    observed?.let { header("X-Agclio-OpenCode-Generation", it.generation) }
                }.post(body.toString().toRequestBody("application/json".toMediaType())).build()
            read(request)
        }
    }

    /** Inspect the current binding without starting or replacing a process. */
    suspend fun activeConnection(context: Context, runtimeId: String? = null): Connection? = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        if (!isAgentEnabled(context)) return@withContext null
        val host = LocalServerManager.activeRustHost() ?: return@withContext null
        instances[id]?.binding?.takeIf { it.host === host && it.live && !it.observationEnded.get() }?.let {
            return@withContext it.connection
        }
        val instance = instances.instance(id)
        instance.lock.withLock {
            if (!LocalServerManager.isCurrentRustHost(host)) return@withLock null
            instance.binding?.takeIf { it.host === host && it.live && !it.observationEnded.get() }?.let {
                return@withLock it.connection
            }
            val runtime = RuntimeEnvironments.byId(context, id) ?: return@withLock null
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
        if (!isAgentEnabled(context)) emptyList() else instances.values.mapNotNull {
            it.binding?.takeIf { binding -> LocalServerManager.ownsRustHostProcess(binding.host) &&
                binding.live }?.connection
        }

    fun activeChatConnections(context: Context): List<Connection> = activeConnections(context)

    private suspend fun Connection.admitChatUse(): Connection = withContext(Dispatchers.IO) {
        val connection = this@admitChatUse
        val instance = instances.instance(connection.runtimeId)
        instance.lock.withLock {
            val binding = instance.binding ?: error("OpenCode runtime changed")
            check(binding.connection == connection && binding.live &&
                LocalServerManager.ownsRustHostProcess(binding.host)) { "OpenCode runtime changed" }
            if (!binding.observedByChat.get()) {
                pinDirectAccess(connection)
                binding.observedByChat.set(true)
                instances.changed()
            }
        }
        connection
    }

    internal fun recoveryRuntimeIds(host: RustLocalBridge.Session?): Set<String> = instances.recoveryRuntimeIds(host)

    internal suspend fun retireHostBindings(host: RustLocalBridge.Session?) = instances.retireHostBindings(host)

    private fun ownerRequest(connection: Connection) = JSONObject()
        .put("runtime_id", connection.runtimeId).put("generation", connection.generation)

    private fun pinDirectAccess(connection: Connection) {
        check(connection.host.call("/api/local/opencode/pin", ownerRequest(connection))
            .optBoolean("pinned")) { "OpenCode runtime changed" }
        instances[connection.runtimeId]?.binding?.takeIf { it.connection == connection }?.policyProtected?.set(true)
    }

    /** Native PTY socket tickets are single-use and scoped to the current process/location.
     * HTTP remains on the authenticated Rust relay; WebSocket uses its exact private loopback
     * endpoint because the HTTP relay deliberately strips Upgrade headers. No password export. */
    suspend fun nativePtySocketRequest(context: Context, connection: Connection, id: String,
        directory: String, ticket: String): Request = withContext(Dispatchers.IO) {
        require(id.matches(Regex("pty_[A-Za-z0-9_-]{1,124}")))
        require(directory.startsWith("/") && '\u0000' !in directory)
        require(ticket.isNotBlank() && ticket.length <= 4096 && ticket.none(Char::isISOControl))
        val instance = instances.instance(connection.runtimeId)
        instance.lock.withLock {
            val binding = instance.binding ?: error("OpenCode server stopped")
            check(binding.connection == connection && binding.host.isAlive && binding.live &&
                managesLocal(context) && isAgentEnabled(context) &&
                LocalServerManager.ownsRustHostProcess(binding.host)) { "OpenCode runtime changed" }
            pinDirectAccess(connection)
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

    private suspend fun stopNativeInstances(shouldStop: () -> Boolean) =
        instances.stopAll(shouldStop, LocalServerManager::localHostForCleanup) { host ->
            host.call("/api/local/opencode/stop-all", JSONObject(), timeoutSeconds = 65)
        }

    /** Retire only this environment's daemon, without disabling the Agent. */
    internal suspend fun stopForRuntime(runtimeId: String) =
        instances.stopRustRuntimeInstance(runtimeId, "/api/local/opencode/stop", "runtime_id")

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) =
        instances.cleanupRustRuntimeOnChange(
            previousRuntime = previousRuntime,
            stopAllPath = "/api/local/opencode/stop-all",
            stopOnePath = "/api/local/opencode/stop",
            idField = "runtime_id",
            logTag = "RustOpenCodeRuntime",
            failureMessage = "OpenCode cleanup after runtime switch failed",
        )

    fun isStarting(runtimeId: String): Boolean = instances[runtimeId]?.starting == true

    suspend fun status(context: Context): Status = withContext(Dispatchers.IO) {
        val id = RuntimeEnvironments.current(context).id
        if (isStarting(id)) {
            val runtime = selected(context, id)
            val binary = resolve(runtime)
            return@withContext Status(installed = binary != null, running = false,
                binary = binary, version = binary?.let { SharedTools.versionForResolvedCli(runtime, "opencode", it) },
                starting = true)
        }
        val connection = activeConnection(context, id)
        val binding = instances[id]?.binding?.takeIf { it.connection == connection }
        val runtime = binding?.terminal?.runtime ?: selected(context, id)
        val binary = binding?.executable ?: resolve(runtime)
        val reported = binding?.let { probeVersion(it.connection) }
        // A version belongs to the actual executable, not another active alias.
        val version = reported ?: binding?.componentVersion
            ?: binary?.let { SharedTools.versionForResolvedCli(runtime, "opencode", it) }
        Status(binary != null, reported != null, binary, version,
            when {
                binary == null -> "当前环境未找到可用的 OpenCode CLI。"
                binding != null && reported == null -> "Rust Host 未收到 OpenCode 原生服务状态。"
                else -> instances[id]?.error
            }, nativeGeneration = binding?.connection?.generation, nativeProfile = binding?.connection?.profile)
    }

    /** The TUI must join the same server, not discover or spawn a second one. */
    suspend fun terminalTarget(context: Context, runtimeId: String? = null, expectedGeneration: String? = null): TerminalTarget =
        withContext(Dispatchers.IO) {
        val connection = if (expectedGeneration != null) {
            checkNotNull(activeConnection(context, runtimeId)) { "OpenCode 服务已停止，请重试。" }
        } else bind(context, restart = false, runtimeId = runtimeId)
        check(expectedGeneration == null || connection.generation == expectedGeneration) { "OpenCode 服务已重启，请重新确认交接。" }
        val instance = instances.instance(connection.runtimeId)
        instance.lock.withLock {
            val binding = instance.binding ?: error("OpenCode 服务已停止，请重试。")
            check(binding.connection == connection && binding.live &&
                LocalServerManager.isCurrentRustHost(binding.host)) {
                "OpenCode 服务实例已切换，请重试。"
            }
            pinDirectAccess(connection)
            binding.terminal
        }
    }

    // Code only. Neither a host token nor an actor token is stored in a config file.
    private fun installScopedTeamPlugin(context:Context,configDir:String):Boolean=runCatching {
        val profile=java.io.File(configDir).parentFile?.parentFile?.parentFile?.name ?: error("Missing profile root")
        AgentPersistentStorage.withAgentLock(context, AgentPersistentStorage.AgentScope.OPENCODE,profile) {
            val root=java.io.File(java.io.File(configDir).parentFile ?: error("Missing XDG config root"),"opencode/plugins/agclio-native-team-v2")
            check(root.isDirectory||root.mkdirs())
            check(root.canonicalFile==root.absoluteFile)
            val target = java.io.File(root, "index.js")
            materializeAssetAtomically(context, "linux/agclio-opencode-team.js", target, ".agclio-team-")
            true
        }
    }.getOrDefault(false)

    suspend fun session(context: Context, restart: Boolean = false): Connection =
        bind(context, restart, runtimeId = null).admitChatUse()

    suspend fun bindForNewSession(context: Context): Connection =
        bind(context, restart = false, runtimeId = null).admitChatUse()

    suspend fun bindForRuntime(context: Context, runtimeId: String, restart: Boolean = false): Connection =
        bind(context, restart = restart, runtimeId = runtimeId).admitChatUse()

    internal suspend fun bind(context: Context, restart: Boolean, runtimeId: String?,
        warmupHost: (suspend () -> RustLocalBridge.Session)? = null,
        preparedRuntime: RuntimeEnvironment? = null): Connection = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        val instance = instances.instance(id)
        if (!restart && warmupHost == null && !instance.lock.isLocked &&
            managesLocal(context) && isAgentEnabled(context)) {
            instance.binding?.takeIf {
                it.live && !it.observationEnded.get() && LocalServerManager.ownsRustHostProcess(it.host)
            }?.let { return@withContext it.connection }
        }
        instance.startup.start(restart) {
            val capturedHost = LocalServerManager.activeRustHost()?.let { warmupHost?.invoke() ?: it }
            val app = context.applicationContext
            check(isAgentEnabled(app) && LocalServerManager.rustHostAvailable(app))
            instance.binding?.let {
                if (!restart && it.live && !it.observationEnded.get() && LocalServerManager.ownsRustHostProcess(it.host)) {
                    warmupHost?.invoke()
                    return@start it.connection
                }
            }
            val runtime = selected(app, id, preparedRuntime)
            if (!restart && capturedHost != null) {
                nativeBinding(capturedHost, runtime, timeoutSeconds = 65)?.let {
                    warmupHost?.invoke()
                    return@start it.connection
                }
            }
            val startMs = android.os.SystemClock.elapsedRealtime()
            val executable = configuredCustomPath(runtime) ?: RuntimeEnvironments.resolveManagedCli(runtime, "opencode") ?: "opencode"
            instance.starting = true
            instance.error = null
            instances.changed()
            try {
                RuntimeEnvironments.withUse(runtime) {
                    val resolveMs = android.os.SystemClock.elapsedRealtime() - startMs
                    val profile=AgentPersistentStorage.configuredProfile(app)
                    val configDir=configDirectory(app,runtime,profile)
                    // The runtime adapts the argv/env to Android or the guest;
                    // Rust materializes its own private endpoint at admission.
                    val password = "__AGCLIO_OPENCODE_PASSWORD__"
                    val credentials = mapOf("OPENCODE_PASSWORD" to password, "OPENCODE_SERVER_PASSWORD" to password) + if(installScopedTeamPlugin(app,configDir)) mapOf("AGCLIO_OC_TEAM_STDIN" to "1") else emptyMap()
                    val env=nativePluginEnvironment(app,runtime,profile)+credentials
                    val argv = listOf(executable, "serve", "--hostname", "127.0.0.1", "--port", "__AGCLIO_OPENCODE_PORT__")
                    val planStartMs = android.os.SystemClock.elapsedRealtime()
                    val launch = runtime.buildLaunchPlan(RuntimeLaunchRequest(argv, runtime.homePath, env))
                    val planMs = android.os.SystemClock.elapsedRealtime() - planStartMs
                    val hostWaitStartMs = android.os.SystemClock.elapsedRealtime()
                    val host = warmupHost?.invoke() ?: capturedHost ?: LocalServerManager.ensureRustHost(app)
                    val hostWaitMs = android.os.SystemClock.elapsedRealtime() - hostWaitStartMs
                    val exited = AtomicBoolean()
                    val observationEnded = AtomicBoolean()
                    val bindStartMs = android.os.SystemClock.elapsedRealtime()
                    val lease = RustHostProcessLease.bindWithLease(
                        context = app,
                        runtime = runtime,
                        host = host,
                        leaseThreadName = "opencode-stdio-lease",
                        beforeArm = {
                            check(AgentPersistentStorage.configuredProfile(app) == profile) { "OpenCode 启动配置已切换" }
                            warmupHost?.invoke()
                        },
                        onTerminal = {
                            if (exited.compareAndSet(false, true)) instances.changed()
                        },
                        onObservationEnded = { observationEnded.set(true) },
                        executionIdOf = { it.getString("execution_id") },
                    ) { executionId ->
                        val body = JSONObject().put("runtime_id", runtime.id)
                            .put("restart", restart).put("execution_id", executionId)
                            .put("executable", executable)
                            .put("argv", JSONArray(launch.execArgv))
                            .put("cwd", launch.cwd).put("env", JSONObject(launch.envMap))
                            .put("config_directory", configDir)
                        host.call("/api/local/opencode/bind", body, timeoutSeconds = 65)
                    }
                    val bindMs = android.os.SystemClock.elapsedRealtime() - bindStartMs
                    android.util.Log.d("RustOpenCodeRuntime",
                        "[OpenCodeTiming] runtime=${runtime.id} resolveMs=$resolveMs planMs=$planMs hostWaitMs=$hostWaitMs bindMs=$bindMs reused=${lease.reused} totalMs=${android.os.SystemClock.elapsedRealtime() - startMs}")
                    projectBinding(runtime, host, lease.result, exited, observationEnded).connection
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                instance.error = failure.message ?: failure.javaClass.simpleName
                throw failure
            } finally {
                instance.starting = false
                instances.changed()
            }
        }
    }
}
