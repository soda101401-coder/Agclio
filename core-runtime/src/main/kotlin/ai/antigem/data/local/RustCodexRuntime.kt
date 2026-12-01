package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Codex owns a runtime binding inside the shared Android Rust host, not the host process. */
object RustCodexRuntime {
    private val lock = Mutex()
    class Binding internal constructor(
        val session: RustLocalBridge.Session,
        val runtime: RuntimeEnvironment,
        val executable: String,
        val environment: Map<String, String>,
        internal val componentVersion: String?,
        val sharedServerUrl: String? = null,
        val generation: Long,
        val bindingId: String = java.util.UUID.randomUUID().toString(),
    )

    @Volatile private var active: Binding? = null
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

    private fun selectedRuntime(context: Context): RuntimeEnvironment? {
        if (!managesLocal(context)) return null
        val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(context))
        if (runtime !is RuntimeEnvironment.Owned && runtime !is RuntimeEnvironment.Termux) return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }

    // Component identity belongs to the selected execution environment, not the
    // glibc store alone. A broken active index must still invalidate a binding.
    private fun componentVersion(context: Context, runtime: RuntimeEnvironment?): String? = when (runtime) {
        is RuntimeEnvironment.Termux -> SharedTools.configuredCliVersion(context, "codex")
        is RuntimeEnvironment.IndependentLinux -> if (runtime.distro.libc == RuntimeLibc.GLIBC)
            SharedTools.configuredCliVersion(context, "codex") else null
        is RuntimeEnvironment.Native -> SharedTools.portableCodexBinary(context, RuntimeLibc.BIONIC)
            ?.parentFile?.parentFile?.name
        else -> null
    }

    fun canRun(context: Context): Boolean = activeGeneration(context) != null || selectedRuntime(context) != null

    /** Non-starting snapshot for operation/permission scope checks. The Rust
     * generation header remains authoritative if a replacement races this read. */
    fun activeGeneration(context: Context): Long? {
        if (!managesLocal(context)) return null
        val binding = active ?: return null
        return binding.generation.takeIf { LocalServerManager.isCurrentRustHost(binding.session) }
    }

    fun isActiveBinding(context: Context, binding: Binding): Boolean =
        managesLocal(context) && isAgentEnabled(context) && active === binding &&
            LocalServerManager.isCurrentRustHost(binding.session)

    fun runtimeForPaths(context: Context): RuntimeEnvironment? {
        if (!enabled || AuthPreferences.currentRemoteMode) return null
        return active?.takeIf { LocalServerManager.isCurrentRustHost(it.session) }?.runtime ?: selectedRuntime(context)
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

    private fun stopLocked() {
        val binding = active
        if (binding?.session?.isAlive == true) binding.session.stopCodex(binding.generation)
        active = null
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock { stopLocked() }
    }

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.CODEX in AgentPreferences.enabledSync(context)

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock { if (!isAgentEnabled(context)) stopLocked() }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            lock.withLock {
                if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return@withLock
                val current = active ?: return@withLock
                if (previousRuntime == null || current.runtime.identity == previousRuntime) {
                    stopLocked()
                }
            }
        }.onFailure {
            android.util.Log.w("RustCodexRuntime", "Codex cleanup after runtime switch failed", it)
        }
    }

    /** A read-only operation can pin the current host without starting or rebinding it.
     * Callers must use this binding directly, not call session()/binding() inside the lease. */
    suspend fun <T> withExistingBinding(context: Context, action: suspend (Binding) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                check(managesLocal(context) && isAgentEnabled(context)) { "Local Codex is unavailable." }
                val current = active ?: error("Codex is not running. Open Codex first.")
                check(LocalServerManager.isCurrentRustHost(current.session) && current.session.codexRunning(current.generation)) {
                    "Codex runtime binding changed. Reopen Codex and refresh."
                }
                action(current)
            }
        }

    suspend fun session(context: Context, restart: Boolean = false): RustLocalBridge.Session? =
        binding(context, restart)?.session

    suspend fun binding(context: Context, restart: Boolean = false): Binding? =
        bind(context, restart, forNewSession = false)

    suspend fun bindForNewSession(context: Context): Binding? =
        bind(context, restart = false, forNewSession = true)

    private suspend fun bind(context: Context, restart: Boolean, forNewSession: Boolean): Binding? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!managesLocal(context)) return@withLock null
                check(isAgentEnabled(context)) { "Codex is disabled in Agent settings." }
                val requestedRuntime = if (forNewSession) {
                    checkNotNull(selectedRuntime(context)) { "默认环境无法启动 Codex。" }
                } else null
                active?.let { binding ->
                    if (!restart && LocalServerManager.isCurrentRustHost(binding.session) &&
                        binding.session.codexRunning(binding.generation)) {
                        check(requestedRuntime == null || requestedRuntime.identity == binding.runtime.identity) {
                            "Codex 仍在原环境运行。要在当前环境新建会话，请先在 Codex 设置中重启该服务。"
                        }
                        return@withLock binding
                    }
                    if (binding.session.isAlive) binding.session.stopCodex(binding.generation)
                    active = null
                }
                val runtime = requestedRuntime ?: selectedRuntime(context)
                val componentVersion = componentVersion(context, runtime)
                if (runtime == null) return@withLock null

                val defaults = runtime.processEnvironmentDefaults()
                val path = defaults["PATH"].orEmpty()
                val home = runtime.homePath
                val environment = mapOf("PATH" to "$path:$home/.local/bin:$home/.npm-global/bin")
                val nativeCodex = when (runtime) {
                    is RuntimeEnvironment.Native -> SharedTools.portableCodexBinary(context, RuntimeLibc.BIONIC)
                        ?: LegacyCodexComponent.activeBinary(context)
                    is RuntimeEnvironment.Termux -> {
                        val release = SharedTools.portableCodexBinary(context, RuntimeLibc.BIONIC)
                            ?: SharedTools.portableCodexBinary(context, RuntimeLibc.GLIBC)
                        if (componentVersion != null && release?.parentFile?.parentFile?.name != componentVersion)
                            throw java.io.IOException("Selected Codex component is unavailable in Termux")
                        release ?: LegacyCodexComponent.activeBinary(context)
                    }
                    else -> null
                }
                val managedExecutable = (runtime as? RuntimeEnvironment.IndependentLinux)?.resolveManagedCli("codex")
                val selectedHostExecutable = if (runtime is RuntimeEnvironment.Termux && componentVersion != null)
                    runtime.resolveExecutable(checkNotNull(nativeCodex).absolutePath, home, environment)
                else if (runtime is RuntimeEnvironment.Native && componentVersion != null)
                    runtime.resolveExecutable(checkNotNull(nativeCodex).absolutePath, home, environment)
                else null
                val executable = managedExecutable ?: selectedHostExecutable
                    ?: sequenceOf(nativeCodex?.absolutePath, "codex", "$home/.codex/packages/standalone/current/bin/codex")
                        .filterNotNull()
                        .firstNotNullOfOrNull { candidate ->
                            try {
                                runtime.resolveExecutable(candidate, home, environment)
                            } catch (_: java.io.IOException) {
                                null
                            } catch (_: IllegalArgumentException) {
                                null
                            }
                        }
                    ?: return@withLock null
                val shared = sharedTuiRequested(context)
                val sharedSocket = if (shared) {
                    // The shared proxy script invokes the CLI directly; a glibc
                    // loader is not inherited by its child commands.
                    check(runtime !is RuntimeEnvironment.Termux ||
                        !TermuxProcessEnvironment.isGlibcExecutable(java.io.File(executable))) {
                        "Termux glibc Codex 暂不支持共享 TUI，请关闭共享模式后重启。"
                    }
                    val serverHelp = runtime.executeArgv(listOf(executable, "app-server", "--help"),
                        timeoutSeconds = 8, environment = environment)
                    val proxyHelp = runtime.executeArgv(listOf(executable, "app-server", "proxy", "--help"),
                        timeoutSeconds = 8, environment = environment)
                    val tuiHelp = runtime.executeArgv(listOf(executable, "--help"),
                        timeoutSeconds = 8, environment = environment)
                    check(CodexSharedTransport.supported(serverHelp, proxyHelp, tuiHelp)) {
                        "此 Codex 版本不支持共享 TUI；请关闭共享模式后重启。"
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
                val plan = when (runtime) {
                    is RuntimeEnvironment.Owned -> runtime.plan(RuntimeLaunchRequest(
                        argv = argv, workingDirectory = home, environment = environment
                    ))
                    is RuntimeEnvironment.Termux -> {
                        val cwd = java.io.File(home)
                        val binary = TermuxProcessEnvironment.resolveStdioExecutable(context, argv.first(), cwd, environment)
                        val glibc = TermuxProcessEnvironment.glibcStdioPlan(context, binary, argv.drop(1))
                        val args = glibc?.argv ?: (listOf(binary.absolutePath) + argv.drop(1))
                        val env = (TermuxProcessEnvironment.variables(context) + defaults + environment).toMutableMap()
                        glibc?.sanitize(env)
                        LocalPtyLaunch(args.first(), cwd.absolutePath, args.toTypedArray(),
                            env.map { "${it.key}=${it.value}" }.toTypedArray())
                    }
                    else -> error("Unsupported Codex runtime")
                }
                val codexHome = "$home/.codex"
                val hostCodexHome = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux ->
                        java.io.File(LinuxEnvironmentManager.rootfs(context, runtime.distro), codexHome.removePrefix("/"))
                    is RuntimeEnvironment.Native, is RuntimeEnvironment.Termux -> java.io.File(codexHome)
                    else -> error("Unsupported Codex runtime")
                }
                val session = LocalServerManager.ensureRustHost(context)
                val lease = when (runtime) {
                    is RuntimeEnvironment.Termux, is RuntimeEnvironment.Native -> LinuxEnvironmentLease.useTermux(context)
                    is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentLease.use(context, runtime.distro)
                    else -> null
                }
                val executionId = lease?.let { RustTerminalRuntime.newId() }
                var armed = false
                val generation = try {
                    if (lease != null && executionId != null) {
                        val executor = if (runtime is RuntimeEnvironment.IndependentLinux)
                            checkNotNull(runtime.executorSelection().executor).id
                        else if (runtime is RuntimeEnvironment.Native) "android" else "termux"
                        RustTerminalRuntime.createStdioRecord(context, executionId, lease.supervisorUseLock())
                        lease.arm("stdio", executionId, executor)
                        armed = true
                    }
                    session.bindCodex(plan, executable, codexHome, hostCodexHome, executionId)
                } finally {
                    if (lease != null && executionId != null && armed) {
                        // The HTTP reply is not process ownership evidence.
                        // Keep the ticket until Runtime Core attests cleanup.
                        Thread({
                            try {
                                var uncertain = 0
                                while (true) {
                                    val state = runCatching { RustTerminalRuntime.inspectStdio(context, executionId) }.getOrNull()
                                    val code = state?.exitCode
                                    if (code != null && LinuxEnvironmentLease.confirmed(context, executionId, code, true)) {
                                        lease.complete(true)
                                        break
                                    }
                                    if (!session.isAlive || state == null || state.phase.terminal) {
                                        if (++uncertain >= 15) { lease.close(); break }
                                    } else uncertain = 0
                                    Thread.sleep(1000)
                                }
                            } catch (_: Exception) { lease.close() }
                        }, "codex-stdio-lease").apply { isDaemon = true; start() }
                    } else lease?.close()
                }
                Binding(session, runtime, executable, environment, componentVersion,
                    sharedSocket?.let { "unix://$it" }, generation).also { active = it }
            }
        }
}
