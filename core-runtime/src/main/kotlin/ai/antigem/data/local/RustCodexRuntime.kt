package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Codex owns a runtime binding inside the shared Android Rust host, not the host process. */
object RustCodexRuntime {
    class CliNotInstalled : java.io.IOException("当前环境未安装可用的 Codex CLI，请在「设置 → 公共组件」中从软件仓库导入。")
    private class Instance {
        val startup = RuntimeStartupGate()
        val lock get() = startup.lock
        @Volatile var binding: Binding? = null
    }
    private val instances = java.util.concurrent.ConcurrentHashMap<String, Instance>()
    private val _bindingRevision = MutableStateFlow(0L)
    val bindingRevision = _bindingRevision.asStateFlow()
    class Binding internal constructor(
        val session: RustLocalBridge.Session,
        val runtime: RuntimeEnvironment,
        val executable: String,
        val environment: Map<String, String>,
        internal val componentVersion: String?,
        val sharedServerUrl: String? = null,
        val generation: Long,
        val bindingId: String = java.util.UUID.randomUUID().toString(),
        internal val terminal: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(),
        internal val observationEnded: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(),
    )

    @Volatile private var enabled = false

    /** Opt-in until Android/PRoot socket interoperability is verified on real devices.
     *  Changes apply on the next explicit restart or fresh binding, never mid-turn. */
    fun sharedTuiRequested(context: Context): Boolean =
        context.applicationContext.getSharedPreferences("codex_runtime", Context.MODE_PRIVATE)
            .getBoolean("shared_tui", false)

    fun setSharedTuiRequested(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences("codex_runtime", Context.MODE_PRIVATE)
            .edit().putBoolean("shared_tui", enabled).apply()
    }

    fun configure(enabled: Boolean) {
        this.enabled = enabled
    }

    fun managesLocal(context: Context): Boolean =
        enabled && !AuthPreferences.isRemoteEndpoint() && RustLocalBridge.packaged(context)

    private fun selectedRuntime(context: Context, runtimeId: String? = null): RuntimeEnvironment? {
        if (!managesLocal(context)) return null
        val selection = if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return null
        val runtime = selection
        if (runtime !is RuntimeEnvironment.Owned && runtime !is RuntimeEnvironment.Termux) return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }


    fun canRun(context: Context): Boolean = activeGeneration(context) != null || selectedRuntime(context) != null

    /** Non-starting snapshot for operation/permission scope checks. The Rust
     * generation header remains authoritative if a replacement races this read. */
    fun activeGeneration(context: Context, runtimeId: String? = null): Long? =
        existingBinding(context, runtimeId)?.generation

    fun existingBinding(context: Context, runtimeId: String? = null): Binding? {
        val id = runtimeId ?: RuntimeEnvironments.current(context).identity.id
        return instances[id]?.binding?.takeIf { isActiveBinding(context, it) }
    }

    fun activeBindings(context: Context): List<Binding> =
        instances.values.mapNotNull { it.binding?.takeIf { binding -> isActiveBinding(context, binding) } }

    // Existing bindings survive host exit until replaced or explicitly stopped.
    internal fun recoveryRuntimeIds(host: RustLocalBridge.Session?): Set<String> =
        instances.values.mapNotNull { it.binding }
            .filter { host == null || it.session === host }
            .mapTo(mutableSetOf()) { it.runtime.id }

    /** Remove projections of a retired owner, retaining only its recovery targets. */
    internal suspend fun retireHostBindings(host: RustLocalBridge.Session?): Set<String> =
        coroutineScope {
            instances.values.toList().map { instance ->
                async {
                    instance.lock.withLock {
                        val binding = instance.binding ?: return@withLock null
                        if (binding.session !== host && !binding.session.processExited) return@withLock null
                        instance.binding = null
                        _bindingRevision.update { it + 1 }
                        binding.runtime.id
                    }
                }
            }.awaitAll().filterNotNull().toSet()
        }

    fun isActiveBinding(context: Context, binding: Binding): Boolean =
        managesLocal(context) && isAgentEnabled(context) &&
            instances[binding.runtime.identity.id]?.binding === binding &&
            !binding.terminal.get() && LocalServerManager.ownsRustHostProcess(binding.session)

    fun runtimeForPaths(context: Context, runtimeId: String? = null): RuntimeEnvironment? {
        if (!enabled || AuthPreferences.currentRemoteMode) return null
        return existingBinding(context, runtimeId)?.runtime ?: selectedRuntime(context, runtimeId)
    }

    fun workingDirectory(context: Context, runtime: RuntimeEnvironment, requested: String?): String {
        if (requested.isNullOrBlank()) return runtime.homePath
        val path = java.io.File(requested)
        require(path.isAbsolute) { "Absolute Codex working directory required" }
        if (runtime !is RuntimeEnvironment.IndependentLinux) {
            require(path.isDirectory && path.canExecute()) { "Codex directory is unavailable: $requested" }
            return path.canonicalPath
        }
        val guestPath = RuntimeEnvironments.projectPathForRuntime(context, runtime, requested)
        val projectsMount = LinuxEnvironmentManager.GUEST_PROJECTS
        if (guestPath == projectsMount || guestPath.startsWith("$projectsMount/")) {
            val hostPath = RuntimeEnvironments.projectPathForRuntime(
                context, RuntimeEnvironments.appRuntime(context), guestPath
            )
            val hostProjects = LocalEnvironmentManager.getProjectsDir(context).canonicalFile
            val host = java.io.File(hostPath).canonicalFile
            require(host.toPath().startsWith(hostProjects.toPath()) && host.isDirectory && host.canExecute()) {
                "Codex project directory is unavailable: $requested"
            }
            return guestPath
        }
        val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
        val hostSelection = path.canonicalFile
        val host = if (hostSelection.toPath().startsWith(root.toPath())) hostSelection
            else java.io.File(root, requested.removePrefix("/")).canonicalFile
        require(host.toPath().startsWith(root.toPath()) && host.isDirectory && host.canExecute()) {
            "Directory is not visible inside the selected Codex Linux environment: $requested"
        }
        return "/" + root.toPath().relativize(host.toPath()).toString()
    }

    private fun stopLocked(instance: Instance) {
        val binding = instance.binding
        if (binding?.session?.isAlive == true) binding.session.stopCodex(binding.generation)
        instance.binding = null
        if (binding != null) _bindingRevision.update { it + 1 }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        instances.values.forEach { instance -> instance.lock.withLock { stopLocked(instance) } }
    }

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.CODEX in AgentPreferences.enabledSync(context)

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        if (isAgentEnabled(context)) return@withContext
        // Drain admitted startup requests, then let the native owner stop every
        // instance, including a launch whose HTTP response was never delivered.
        instances.values.toList().forEach { it.lock.withLock {} }
        if (isAgentEnabled(context)) return@withContext
        val host = LocalServerManager.activeRustHost() ?: return@withContext
        val previous = instances.values.mapNotNull { instance ->
            instance.binding?.takeIf { it.session === host }?.let { instance to it }
        }
        host.call("/api/local/codex/stop-all", org.json.JSONObject(), timeoutSeconds = 65)
        previous.forEach { (instance, binding) ->
            instance.lock.withLock {
                if (instance.binding === binding) {
                    instance.binding = null
                    _bindingRevision.update { it + 1 }
                }
            }
        }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = if (previousRuntime == null) instances.values else listOfNotNull(instances[previousRuntime.id])
            candidates.forEach { instance ->
                instance.lock.withLock {
                    if (AuthPreferences.currentRemoteMode) stopLocked(instance)
                }
            }
        }.onFailure {
            android.util.Log.w("RustCodexRuntime", "Codex cleanup after runtime switch failed", it)
        }
    }

    private fun nativeInstanceId(runtimeId: String): String =
        java.util.UUID.nameUUIDFromBytes(runtimeId.toByteArray(Charsets.UTF_8)).toString()

    private fun nativeBinding(instance: Instance, runtime: RuntimeEnvironment,
        session: RustLocalBridge.Session): Binding? {
        val native = session.codexBinding(nativeInstanceId(runtime.id))
        if (native == null) {
            if (instance.binding?.session === session) {
                instance.binding = null
                _bindingRevision.update { it + 1 }
            }
            return null
        }
        instance.binding?.takeIf {
            it.session === session && it.generation == native.generation && !it.terminal.get()
        }?.let { return it }
        return Binding(session, runtime, native.executable, runtime.processEnvironmentDefaults(),
            native.componentVersion, native.sharedServerUrl, native.generation,
            observationEnded = java.util.concurrent.atomic.AtomicBoolean(true)).also {
            instance.binding = it
            _bindingRevision.update { revision -> revision + 1 }
        }
    }

    /** A read-only operation can pin the current host without starting or rebinding it.
     * Callers must use this binding directly, not call session()/binding() inside the lease. */
    suspend fun <T> withExistingBinding(context: Context, runtimeId: String? = null, action: suspend (Binding) -> T): T =
        withContext(Dispatchers.IO) {
            val id = runtimeId ?: RuntimeEnvironments.current(context).id
            check(managesLocal(context) && isAgentEnabled(context)) { "Codex is unavailable." }
            val instance = instances.computeIfAbsent(id) { Instance() }
            instance.lock.withLock {
                val host = LocalServerManager.activeRustHost()
                    ?: error("Codex is not running. Open Codex first.")
                val cached = existingBinding(context, id)
                val current = cached?.takeIf { !it.observationEnded.get() }
                    ?: selectedRuntime(context, id)?.let { nativeBinding(instance, it, host) }
                    ?: error("Codex is not running. Open Codex first.")
                check(isActiveBinding(context, current)) { "Codex runtime binding changed. Reopen Codex and refresh." }
                action(current)
            }
        }

    suspend fun session(context: Context, restart: Boolean = false): RustLocalBridge.Session? =
        binding(context, restart)?.session

    suspend fun binding(context: Context, restart: Boolean = false): Binding? =
        bind(context, restart, runtimeId = null)

    suspend fun bindForNewSession(context: Context): Binding? =
        bind(context, restart = false, runtimeId = null)

    suspend fun bindForRuntime(context: Context, runtimeId: String, restart: Boolean = false): Binding? =
        bind(context, restart = restart, runtimeId = runtimeId)

    private suspend fun bind(context: Context, restart: Boolean, runtimeId: String?): Binding? =
        withContext(Dispatchers.IO) {
            val id = runtimeId ?: RuntimeEnvironments.current(context).identity.id
            val instance = instances.computeIfAbsent(id) { Instance() }
            instance.startup.start(restart) {
                if (!managesLocal(context)) return@start null
                check(isAgentEnabled(context)) { "Codex is disabled in Agent settings." }
                instance.binding?.let { binding ->
                    if (!restart && isActiveBinding(context, binding) &&
                        (!binding.observationEnded.get() ||
                            runCatching { binding.session.codexRunning(binding.generation) }.getOrDefault(false))) {
                        return@start binding
                    }
                    // Binding replacement is decided by the Rust Host. A lost
                    // status connection is not a request to stop the old CLI.
                }
                val runtime = selectedRuntime(context, id)
                    ?: throw java.io.IOException("Codex 原运行环境不可用或不支持受监管 stdio：$id")
                val instanceId = nativeInstanceId(id)
                val session = LocalServerManager.ensureRustHost(context)
                if (!restart) nativeBinding(instance, runtime, session)?.let { return@start it }
                val environment = runtime.processEnvironmentDefaults()
                RuntimeEnvironments.withUse(runtime) {
                    val home = runtime.homePath
                    val executable = try {
                        RuntimeEnvironments.resolveManagedCli(runtime, "codex") ?: runtime.resolveExecutable("codex", home, environment)
                    } catch (_: RuntimeExecutableNotFound) {
                        throw CliNotInstalled()
                    }
                    val componentVersion = SharedTools.versionForResolvedCli(runtime, "codex", executable)
                    val shared = sharedTuiRequested(context)
                    val sharedSocket = if (shared) {
                        // The shared proxy script invokes the CLI directly; a glibc
                        // loader is not inherited by its child commands.
                        check(runtime !is RuntimeEnvironment.Termux ||
                            !TermuxProcessEnvironment.isGlibcExecutable(java.io.File(executable))) {
                            "Termux glibc Codex 暂不支持共享 TUI，请关闭共享模式后重启。"
                        }
                        val socket = CodexSharedTransport.socketPath(runtime.temporaryPath, java.util.UUID.randomUUID().toString())
                        // Check the path seen by the kernel as well as the guest path.
                        // A PRoot-private shortened socket cannot be shared between independent executors.
                        val hostSocket = when (runtime) {
                            is RuntimeEnvironment.IndependentLinux -> {
                                val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
                                val tmp = java.io.File(root, runtime.temporaryPath.removePrefix("/"))
                                check(tmp.canonicalFile == tmp.absoluteFile) { "Codex shared socket directory is not a direct guest path." }
                                java.io.File(root, socket.removePrefix("/")).absolutePath
                            }
                            is RuntimeEnvironment.Native, is RuntimeEnvironment.Termux -> java.io.File(socket).canonicalPath
                            else -> error("Unsupported Codex runtime")
                        }
                        CodexSharedTransport.requireSocketPath(hostSocket)
                        socket
                    } else null
                    val argv = if (sharedSocket == null) listOf(executable, "app-server")
                        else CodexSharedTransport.argv(
                            if (runtime is RuntimeEnvironment.IndependentLinux) "/bin/sh" else "/system/bin/sh",
                            executable, sharedSocket
                        )
                    val plan = runtime.buildLaunchPlan(RuntimeLaunchRequest(
                        argv = argv, workingDirectory = home, environment = environment
                    ))
                    val codexHome = "$home/.codex"
                    val hostCodexHome = when (runtime) {
                        is RuntimeEnvironment.IndependentLinux ->
                            java.io.File(LinuxEnvironmentManager.rootfs(context, runtime.distro), codexHome.removePrefix("/"))
                        is RuntimeEnvironment.Native, is RuntimeEnvironment.Termux -> java.io.File(codexHome)
                        else -> error("Unsupported Codex runtime")
                    }
                    val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
                    val terminal = java.util.concurrent.atomic.AtomicBoolean()
                    val observationEnded = java.util.concurrent.atomic.AtomicBoolean()
                    var reused = false
                    val native = try {
                        ticket.arm()
                        val result = try {
                            session.bindCodex(plan, executable, codexHome, hostCodexHome,
                                instanceId, ticket.executionId, restart,
                                sharedSocket?.let { "unix://$it" }, componentVersion)
                        } catch (failure: IOException) {
                            currentCoroutineContext().ensureActive()
                            if (!session.isAlive) throw failure
                            // Replay the same plan and execution ID, even for an
                            // explicit restart whose response was lost.
                            session.bindCodex(plan, executable, codexHome, hostCodexHome,
                                instanceId, ticket.executionId, restart,
                                sharedSocket?.let { "unix://$it" }, componentVersion)
                        }
                        reused = result.executionId != ticket.executionId
                        if (reused) {
                            // Rust sealed the unused ticket. The existing process
                            // retains its original execution receipt and observer.
                            ticket.finish(143)
                            observationEnded.set(true)
                        }
                        result
                    } finally {
                        // Reuse the existing execution-receipt observer. The
                        // Rust generation remains authoritative on each real call.
                        if (!reused) ticket.watchUntilReaped(session, "codex-stdio-lease", onTerminal = {
                            if (terminal.compareAndSet(false, true)) _bindingRevision.update { it + 1 }
                        }, onObservationEnded = {
                            // An uncertain/missing receipt is not proof of exit.
                            // Only this exceptional case falls back to real status.
                            observationEnded.set(true)
                        })
                    }
                    Binding(session, runtime, native.executable, environment, native.componentVersion,
                        native.sharedServerUrl, native.generation, terminal = terminal,
                        observationEnded = observationEnded).also {
                        instance.binding = it
                        _bindingRevision.update { revision -> revision + 1 }
                    }
                }
            }
        }
}
