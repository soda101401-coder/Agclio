package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Codex owns a runtime binding inside the shared Android Rust host, not the host process. */
object RustCodexRuntime {
    class CliNotInstalled : java.io.IOException("当前环境未安装可用的 Codex CLI，请在「设置 → 公共组件」中从软件仓库导入。")
    private class Instance : RuntimeBindingSlot<Binding>()
    private val instances = RuntimeBindingInventory<Binding, Instance, RustLocalBridge.Session>(
        ::Instance, Binding::session, { it.processExited }, { it.runtime.id }, { it.terminal.get() },
    )
    val bindingRevision = instances.bindingRevision
    class Binding internal constructor(
        val session: RustLocalBridge.Session,
        val runtime: RuntimeEnvironment,
        val executable: String,
        val environment: Map<String, String>,
        val componentVersion: String?,
        val sharedServerUrl: String? = null,
        val generation: Long,
        val profile: String,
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

    private fun selectedRuntime(context: Context, runtimeId: String? = null,
        preparedRuntime: RuntimeEnvironment? = null): RuntimeEnvironment? {
        if (!managesLocal(context)) return null
        val runtime = preparedRuntime ?: if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return null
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

    /** Marks a cached binding as dead after a 409 / `codex_unavailable` response so the next call rebinds cleanly. */
    fun invalidateBinding(binding: Binding) {
        binding.terminal.set(true)
        val slot = instances[binding.runtime.identity.id]
        if (slot != null && slot.binding === binding) {
            slot.binding = null
            instances.changed()
        }
    }

    fun activeBindings(context: Context): List<Binding> =
        instances.values.mapNotNull { it.binding?.takeIf { binding -> isActiveBinding(context, binding) } }

    // Existing bindings survive host exit until replaced or explicitly stopped.
    internal fun recoveryRuntimeIds(host: RustLocalBridge.Session?): Set<String> = instances.recoveryRuntimeIds(host)

    internal suspend fun retireHostBindings(host: RustLocalBridge.Session?) = instances.retireHostBindings(host)

    fun isActiveBinding(context: Context, binding: Binding): Boolean =
        managesLocal(context) && isAgentEnabled(context) &&
            runCatching { AgentPersistentStorage.configuredProfile(context) }.getOrNull() == binding.profile &&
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
            val hostPath = RuntimeEnvironments.hostProjectPath(context, guestPath)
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

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.CODEX in AgentPreferences.enabledSync(context)

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        stopNativeInstances { !isAgentEnabled(context) }
    }

    /** Revalidate the specific projection that the runtime policy evaluated, not its successor. */
    suspend fun stopIdleGeneration(
        runtimeId: String,
        generation: Long,
        shouldStop: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val target = instances[runtimeId]?.binding?.takeIf {
            it.generation == generation && it.sharedServerUrl == null
        } ?: return@withContext false
        var stopped = false
        instances.stopIdle({
            shouldStop() && !RuntimeBindingInventory.isEvictionProtected() &&
                instances[runtimeId]?.binding === target
        }, LocalServerManager::localHostForCleanup) { host, binding ->
            if (binding !== target) return@stopIdle false
            stopIdleBinding(host, binding).also { stopped = it }
        }
        stopped
    }

    private fun stopIdleBinding(host: RustLocalBridge.Session, binding: Binding): Boolean = try {
        host.call(
            "/api/local/codex/stop-idle", org.json.JSONObject().put("generation", binding.generation),
            timeoutSeconds = 65,
        ).optBoolean("stopped")
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("RustCodexRuntime", "Idle Codex cleanup failed", failure)
        false
    }


    private suspend fun stopNativeInstances(shouldStop: () -> Boolean) =
        instances.stopAll(shouldStop, LocalServerManager::localHostForCleanup) { host ->
            host.call("/api/local/codex/stop-all", org.json.JSONObject(), timeoutSeconds = 65)
        }

    /** Retire only this environment's daemon, without disabling the Agent. */
    internal suspend fun stopForRuntime(runtimeId: String) = withContext(Dispatchers.IO) {
        instances.stopOne(runtimeId, { true }, LocalServerManager::localHostForCleanup) { host ->
            host.call("/api/local/codex/stop", org.json.JSONObject().put("instance_id", runtimeId), timeoutSeconds = 65)
        }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            if (previousRuntime == null) {
                stopNativeInstances { AuthPreferences.currentRemoteMode }
            } else {
                val id = previousRuntime.id
                instances.stopOne(id, { AuthPreferences.currentRemoteMode }, LocalServerManager::localHostForCleanup) { host ->
                    host.call("/api/local/codex/stop", org.json.JSONObject().put("instance_id", id), timeoutSeconds = 65)
                }
            }
        }.onFailure {
            android.util.Log.w("RustCodexRuntime", "Codex cleanup after runtime switch failed", it)
        }
    }

    private fun nativeBinding(instance: Instance, runtime: RuntimeEnvironment,
        session: RustLocalBridge.Session, profile: String): Binding? {
        val native = session.codexBinding(runtime.id)
        if (native == null) {
            instances.invalidateOwner(instance, session)
            return null
        }
        if (native.profile != profile) return null
        instance.binding?.takeIf {
            it.session === session && it.generation == native.generation && it.profile == profile &&
                !it.terminal.get()
        }?.let { return it }
        return Binding(session, runtime, native.executable, runtime.processEnvironmentDefaults(),
            native.componentVersion, native.sharedServerUrl, native.generation, profile,
            observationEnded = java.util.concurrent.atomic.AtomicBoolean(true)).also {
            instances.setBinding(instance, it)
        }
    }

    /** A read-only operation can pin the current host without starting or rebinding it.
     * Callers must use this binding directly, not call session()/binding() inside the lease. */
    suspend fun <T> withExistingBinding(context: Context, runtimeId: String? = null, action: suspend (Binding) -> T): T =
        withContext(Dispatchers.IO) {
            val id = runtimeId ?: RuntimeEnvironments.current(context).id
            check(managesLocal(context) && isAgentEnabled(context)) { "Codex is unavailable." }
            val instance = instances.instance(id)
            instance.lock.withLock {
                val host = LocalServerManager.activeRustHost()
                    ?: error("Codex is not running. Open Codex first.")
                val cached = existingBinding(context, id)
                val current = cached?.takeIf { !it.observationEnded.get() }
                    ?: selectedRuntime(context, id)?.let {
                        nativeBinding(instance, it, host, AgentPersistentStorage.configuredProfile(context))
                    }
                    ?: error("Codex is not running. Open Codex first.")
                check(isActiveBinding(context, current)) { "Codex runtime binding changed. Reopen Codex and refresh." }
                action(current)
            }
        }

    suspend fun binding(context: Context, restart: Boolean = false): Binding? =
        bind(context, restart, runtimeId = null)

    suspend fun bindForNewSession(context: Context): Binding? =
        bind(context, restart = false, runtimeId = null)

    suspend fun bindForRuntime(context: Context, runtimeId: String, restart: Boolean = false): Binding? =
        bind(context, restart = restart, runtimeId = runtimeId)

    internal suspend fun bind(context: Context, restart: Boolean, runtimeId: String?,
        warmupHost: (suspend () -> RustLocalBridge.Session)? = null,
        preparedRuntime: RuntimeEnvironment? = null): Binding? =
        withContext(Dispatchers.IO) {
            val id = runtimeId ?: RuntimeEnvironments.current(context).identity.id
            val instance = instances.instance(id)
            if (!restart && warmupHost == null && !instance.startup.lock.isLocked) {
                instance.binding?.takeIf { isActiveBinding(context, it) && !it.observationEnded.get() }
                    ?.let { return@withContext it }
            }
            instance.startup.start(restart) {
                val capturedHost = LocalServerManager.activeRustHost()?.let { warmupHost?.invoke() ?: it }
                if (!managesLocal(context)) return@start null
                check(isAgentEnabled(context)) { "Codex is disabled in Agent settings." }
                instance.binding?.let { binding ->
                    if (!restart && isActiveBinding(context, binding) && !binding.observationEnded.get()) {
                        warmupHost?.invoke()
                        return@start binding
                    }
                }
                val runtime = selectedRuntime(context, id, preparedRuntime)
                    ?: throw java.io.IOException("Codex 原运行环境不可用或不支持受监管 stdio：$id")
                val profile = AgentPersistentStorage.configuredProfile(context)
                if (!restart && capturedHost != null) {
                    nativeBinding(instance, runtime, capturedHost, profile)?.let { return@start it }
                }
                val environment = runtime.processEnvironmentDefaults()
                RuntimeEnvironments.withUse(runtime) {
                    val startMs = android.os.SystemClock.elapsedRealtime()
                    val home = runtime.homePath
                    val executable = try {
                        RuntimeEnvironments.resolveManagedCli(runtime, "codex") ?: runtime.resolveExecutable("codex", home, environment)
                    } catch (_: RuntimeExecutableNotFound) {
                        throw CliNotInstalled()
                    }
                    val resolveMs = android.os.SystemClock.elapsedRealtime() - startMs
                    val componentVersion = SharedTools.versionForResolvedCli(runtime, "codex", executable)
                    val shared = sharedTuiRequested(context)
                    val sharedSocket = if (shared) {
                        // The shared proxy script invokes the CLI directly; a glibc
                        // loader is not inherited by its child commands.
                        check(runtime !is RuntimeEnvironment.Termux ||
                            !TermuxProcessEnvironment.isGlibcExecutable(java.io.File(executable))) {
                            "Termux glibc Codex 暂不支持共享 TUI，请关闭共享模式后重启。"
                        }
                        val socket = CodexSharedTransport.socketTemplate(runtime.temporaryPath)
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
                    val sandboxEnabled = LocalCliSandboxPrefs.isEnabled(context, LocalCliSandboxAgent.CODEX)
                    val argv = if (sharedSocket == null) CodexSharedTransport.localAppServerArgv(executable, disableSandbox = !sandboxEnabled)
                        else CodexSharedTransport.argv(
                            if (runtime is RuntimeEnvironment.IndependentLinux) "/bin/sh" else "/system/bin/sh",
                            executable, sharedSocket, disableSandbox = !sandboxEnabled
                        )
                    val storage = AgentPersistentStorage.AgentScope.CODEX
                    AgentPersistentStorage.ensureMigrated(context, runtime, storage, profile)
                    val codexHome = AgentPersistentStorage.guestAgentDir(context, runtime, storage, profile)
                    val hostCodexHome = AgentPersistentStorage.hostAgentDir(context, storage, profile)
                    val planStartMs = android.os.SystemClock.elapsedRealtime()
                    val plan = runtime.buildLaunchPlan(RuntimeLaunchRequest(
                        argv = argv, workingDirectory = home,
                        environment = environment + mapOf(
                            "CODEX_HOME" to codexHome,
                            "AGCLIO_LOCAL_CLI_SANDBOX" to if (sandboxEnabled) "1" else "0",
                        )
                    ))
                    val planMs = android.os.SystemClock.elapsedRealtime() - planStartMs
                    val hostWaitStartMs = android.os.SystemClock.elapsedRealtime()
                    val session = warmupHost?.invoke() ?: capturedHost ?: LocalServerManager.ensureRustHost(context)
                    val hostWaitMs = android.os.SystemClock.elapsedRealtime() - hostWaitStartMs
                    check(profile == AgentPersistentStorage.configuredProfile(context)) {
                        "Codex 所属配置已切换，请重新打开。"
                    }
                    val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
                    val terminal = java.util.concurrent.atomic.AtomicBoolean()
                    val observationEnded = java.util.concurrent.atomic.AtomicBoolean()
                    var reused = false
                    val native = try {
                        warmupHost?.invoke()
                        ticket.arm()
                        val bindStartMs = android.os.SystemClock.elapsedRealtime()
                        val result = session.replayBind({ currentCoroutineContext().ensureActive() }) {
                            session.bindCodex(plan, executable, codexHome, hostCodexHome,
                                id, profile, ticket.executionId, restart,
                                sharedSocket?.let { "unix://$it" }, componentVersion).also {
                                check(it.profile == profile) { "Codex 所属配置不匹配。" }
                            }
                        }
                        val bindMs = android.os.SystemClock.elapsedRealtime() - bindStartMs
                        reused = result.executionId != ticket.executionId
                        android.util.Log.i("RustCodexRuntime",
                            "[CodexTiming] runtime=$id resolveMs=$resolveMs planMs=$planMs hostWaitMs=$hostWaitMs bindMs=$bindMs reused=$reused totalMs=${android.os.SystemClock.elapsedRealtime() - startMs}")
                        if (reused) {
                            // Rust sealed the unused ticket. The existing process
                            // retains its original execution receipt and observer.
                            ticket.finishSealedUnused()
                            observationEnded.set(true)
                        }
                        result
                    } finally {
                        // Reuse the existing execution-receipt observer. The
                        // Rust generation remains authoritative on each real call.
                        if (!reused) ticket.watchUntilReaped(session, "codex-stdio-lease", onTerminal = {
                            if (terminal.compareAndSet(false, true)) instances.changed()
                        }, onObservationEnded = {
                            // An uncertain/missing receipt is not proof of exit.
                            // Only this exceptional case falls back to real status.
                            observationEnded.set(true)
                        })
                    }
                    Binding(session, runtime, native.executable, environment, native.componentVersion,
                        native.sharedServerUrl, native.generation, profile, terminal = terminal,
                        observationEnded = observationEnded).also {
                        instances.setBinding(instance, it)
                    }
                }
            }
        }
}
