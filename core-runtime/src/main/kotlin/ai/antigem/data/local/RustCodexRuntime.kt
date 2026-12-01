package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Codex owns a runtime binding inside the shared Android Rust host, not the host process. */
object RustCodexRuntime {
    class CliNotInstalled : java.io.IOException("当前环境未安装可用的 Codex CLI。")
    private class Instance {
        val lock = Mutex()
        @Volatile var binding: Binding? = null
    }
    private val instances = java.util.concurrent.ConcurrentHashMap<String, Instance>()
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
        val runtime = RuntimeEnvironments.requireRustStdio(selection)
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
            ?.parentFile?.let { if (it.name == "bin") it.parentFile?.name else it.name }
        else -> null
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

    fun isActiveBinding(context: Context, binding: Binding): Boolean =
        managesLocal(context) && isAgentEnabled(context) &&
            instances[binding.runtime.identity.id]?.binding === binding &&
            LocalServerManager.ownsRustHostProcess(binding.session)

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
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        instances.values.forEach { instance -> instance.lock.withLock { stopLocked(instance) } }
    }

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.CODEX in AgentPreferences.enabledSync(context)

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        instances.values.forEach { instance ->
            instance.lock.withLock { if (!isAgentEnabled(context)) stopLocked(instance) }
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

    /** A read-only operation can pin the current host without starting or rebinding it.
     * Callers must use this binding directly, not call session()/binding() inside the lease. */
    suspend fun <T> withExistingBinding(context: Context, runtimeId: String? = null, action: suspend (Binding) -> T): T =
        withContext(Dispatchers.IO) {
            val id = runtimeId ?: RuntimeEnvironments.current(context).id
            val instance = instances[id] ?: error("Codex is not running. Open Codex first.")
            instance.lock.withLock {
                val current = existingBinding(context, id) ?: error("Codex is not running. Open Codex first.")
                check(current.session.codexRunning(current.generation) && isActiveBinding(context, current)) {
                    "Codex runtime binding changed. Reopen Codex and refresh."
                }
                action(current)
            }
        }

    suspend fun session(context: Context, restart: Boolean = false): RustLocalBridge.Session? =
        binding(context, restart)?.session

    suspend fun binding(context: Context, restart: Boolean = false): Binding? =
        bind(context, restart, runtimeId = null)

    suspend fun bindForNewSession(context: Context): Binding? =
        bind(context, restart = false, runtimeId = null)

    suspend fun bindForRuntime(context: Context, runtimeId: String): Binding? =
        bind(context, restart = false, runtimeId = runtimeId)

    private suspend fun bind(context: Context, restart: Boolean, runtimeId: String?): Binding? =
        withContext(Dispatchers.IO) {
            val id = runtimeId ?: RuntimeEnvironments.current(context).identity.id
            val instance = instances.computeIfAbsent(id) { Instance() }
            instance.lock.withLock {
                if (!managesLocal(context)) return@withLock null
                check(isAgentEnabled(context)) { "Codex is disabled in Agent settings." }
                instance.binding?.let { binding ->
                    if (!restart && LocalServerManager.ownsRustHostProcess(binding.session) &&
                        binding.session.codexRunning(binding.generation)) {
                        return@withLock binding
                    }
                    stopLocked(instance)
                }
                val runtime = selectedRuntime(context, id)
                    ?: throw java.io.IOException("Codex 原运行环境不可用或不支持受监管 stdio：$id")
                val componentVersion = componentVersion(context, runtime)
                if (runtime is RuntimeEnvironment.IndependentLinux) {
                    LinuxEnvironmentLease.use(context, runtime.distro).use {
                        SharedCliReuse.prepare(context, runtime.distro, only = "codex")
                    }
                }
                val defaults = runtime.processEnvironmentDefaults()
                val path = defaults["PATH"].orEmpty()
                val home = runtime.homePath
                val environment = mapOf("PATH" to "$path:$home/.local/bin:$home/.npm-global/bin:$home/.codex/packages/standalone/current/bin")
                val managed = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux -> runtime.resolveManagedCli("codex")
                    is RuntimeEnvironment.Termux, is RuntimeEnvironment.Native -> {
                        val release = SharedTools.portableCodexBinary(context, RuntimeLibc.BIONIC)
                            ?: if (runtime is RuntimeEnvironment.Termux)
                                SharedTools.portableCodexBinary(context, RuntimeLibc.GLIBC) else null
                        if (release == null && componentVersion != null) {
                            SharedTools.requireCompatibleCodex(context,
                                if (runtime is RuntimeEnvironment.Termux) RuntimeLibc.GLIBC else RuntimeLibc.BIONIC)
                            throw java.io.IOException("Codex $componentVersion 的本地发行包不完整或无法解析。")
                        }
                        release?.absolutePath
                    }
                    else -> null
                }
                val executable = managed ?: try {
                    runtime.resolveExecutable("codex", home, environment)
                } catch (_: RuntimeExecutableNotFound) {
                    throw CliNotInstalled()
                }
                val guestExecutable = if (runtime is RuntimeEnvironment.IndependentLinux && managed == null) {
                    val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
                    File(root, executable.removePrefix("/")).canonicalFile.takeIf {
                        it.toPath().startsWith(root.toPath()) && it.isFile
                    }
                } else null
                (runtime.hostFile(executable) ?: guestExecutable)?.let { binary ->
                    val elf = try { RuntimeElf.read(binary) } catch (error: IllegalArgumentException) {
                        throw java.io.IOException("Codex ELF 格式或 ABI 不受支持。", error)
                    }
                    elf?.let {
                        val loaderCompatible = elf.interpreter == null || elf.libc == runtime.capabilities.libc ||
                            runtime is RuntimeEnvironment.Termux && elf.libc == RuntimeLibc.GLIBC
                        if (elf.abi !in android.os.Build.SUPPORTED_ABIS ||
                            !loaderCompatible) {
                            throw java.io.IOException("Codex ABI 或动态加载器与当前环境不兼容。")
                        }
                    }
                }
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
                    val instanceId = java.util.UUID.nameUUIDFromBytes(id.toByteArray(Charsets.UTF_8)).toString()
                    session.bindCodex(plan, executable, codexHome, hostCodexHome, instanceId, executionId)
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
                    sharedSocket?.let { "unix://$it" }, generation).also { instance.binding = it }
            }
        }
}
