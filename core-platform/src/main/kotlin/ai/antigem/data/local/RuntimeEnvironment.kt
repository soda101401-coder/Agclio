package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import java.io.File
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

interface RuntimeStdioProcess {
    /** Native registration identity, when this transport is supervised. */
    val persistedId: String? get() = null
    val process: Process
    fun terminateTree()
}

enum class RuntimeEnvironmentType { TERMUX, ANDROID_NATIVE, INDEPENDENT_LINUX }

data class RuntimeEnvironmentIdentity(val id: String, val type: RuntimeEnvironmentType)

internal class RuntimeExecutableNotFound(name: String) : java.io.IOException("Executable not found: $name")

enum class RuntimeLibc { BIONIC, GLIBC, MUSL }

data class RuntimeCapabilities(
    val abi: String?,
    val libc: RuntimeLibc,
    val packageManager: String?,
    val requiresRootForLaunch: Boolean,
    val canOpenHostFiles: Boolean,
    val supportsPty: Boolean,
    val supportsStdio: Boolean
)

/** A resolved phone environment. A caller can retain this binding for the life of a session. */
sealed class RuntimeEnvironment {
    abstract val identity: RuntimeEnvironmentIdentity
    val id: String get() = identity.id
    abstract val isInstalled: Boolean
    abstract val homePath: String
    abstract val temporaryPath: String
    abstract val projectsPath: String
    abstract val capabilities: RuntimeCapabilities
    val supportsStdio: Boolean get() = capabilities.supportsStdio
    internal open fun onAppExit() = Unit

    /** Returns a host-accessible File when the app itself can open paths in this environment. */
    open fun hostFile(path: String): File? = null

    fun isRegularFile(path: String): Boolean = hostFile(path)?.isFile == true

    /** Compatibility defaults for process launchers that persist environment overrides. */
    open fun processEnvironmentDefaults(): Map<String, String> = emptyMap()

    open fun resolveExecutable(
        name: String,
        workingDir: String,
        overrides: Map<String, String> = emptyMap()
    ): String = unsupported()

    /** Batch-resolves executable names; runtimes with container startup overhead override this. */
    open fun resolveExecutables(
        names: Collection<String>,
        workingDir: String,
        overrides: Map<String, String> = emptyMap(),
    ): Map<String, String> = buildMap {
        for (name in names.distinct()) {
            if (name.isBlank() || name.startsWith("-")) continue
            runCatching { resolveExecutable(name, workingDir, overrides) }
                .getOrNull()
                ?.let { put(name, it) }
        }
    }

    open fun startStdioProcess(
        argv: List<String>,
        workingDir: String,
        overrides: Map<String, String> = emptyMap(),
        redirectErrorStream: Boolean = false
    ): RuntimeExecutionHandle = unsupported()

    /** Unified launch-plan entry point consumed by Rust Core and Agents.
     * Inherits each environment's validated executor, glibc/Crest/Burrow adaptation,
     * and compatibility parameters without duplicating logic in Agent runtimes. */
    internal open fun buildLaunchPlan(request: RuntimeLaunchRequest): LocalPtyLaunch = unsupported()

    /** The returned handle owns the background process and its output streams. */
    open fun start(request: RuntimeLaunchRequest): RuntimeExecutionHandle {
        require(request.workspace == null) { "This runtime does not accept a host workspace mapping" }
        return startStdioProcess(request.argv, request.workingDirectory ?: homePath,
            request.environment, request.redirectErrorStream)
    }

    /** One-shot argv execution through the same supervised stdio entry as protocol processes. */
    suspend fun executeArgv(argv: List<String>, timeoutSeconds: Long = 60,
        workingDir: String = homePath, environment: Map<String, String> = emptyMap(),
        storageProfile: String? = null, maxOutputBytes: Int? = null): LocalCommandResult =
        withContext(Dispatchers.IO) {
            require(timeoutSeconds > 0)
            val started = System.nanoTime()
            val execution = start(RuntimeLaunchRequest(argv, workingDir, environment, redirectErrorStream = true,
                storageProfile = storageProfile))
            collectRuntimeCommand(execution, started, timeoutSeconds, trimOutput = true,
                maxOutputBytes = maxOutputBytes) {}
        }

    /** A short sensitive input is sent over the supervised stdin pipe, not argv,
     * an environment variable or a guest-visible temporary file. */
    suspend fun executeArgvWithInput(argv: List<String>, stdin: ByteArray, timeoutSeconds: Long = 60,
        workingDir: String = homePath, environment: Map<String, String> = emptyMap()): LocalCommandResult =
        withContext(Dispatchers.IO) {
            require(stdin.size <= 16 * 1024 && timeoutSeconds > 0)
            val started = System.nanoTime()
            val execution = start(RuntimeLaunchRequest(argv, workingDir, environment, redirectErrorStream = true))
            collectRuntimeCommand(execution, started, timeoutSeconds, trimOutput = true, stdin = stdin) {}
        }

    /** Native argv execution with carriage-return progress and coroutine cancellation. */
    suspend fun executeArgvLive(argv: List<String>, workingDir: String = homePath,
        environment: Map<String, String> = emptyMap(), onLine: suspend (String) -> Unit): LocalCommandResult =
        executeArgvLive(argv, workingDir, environment, captureOutput = true, onLine = onLine)

    /** Set [captureOutput] to false when [onLine] already owns the output. */
    suspend fun executeArgvLive(argv: List<String>, workingDir: String = homePath,
        environment: Map<String, String> = emptyMap(), captureOutput: Boolean,
        onLine: suspend (String) -> Unit): LocalCommandResult =
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val execution = start(RuntimeLaunchRequest(argv, workingDir, environment, redirectErrorStream = true))
            collectRuntimeCommand(execution, started, null, trimOutput = false,
                outputTailChars = if (captureOutput) null else 0, onLine = onLine)
        }

    open suspend fun executeCommand(
        command: String,
        timeoutSeconds: Long = 60,
        workingDir: String? = null,
        customEnv: Map<String, String>? = null,
        onOutputLine: ((String) -> Unit)? = null
    ): LocalCommandResult = unsupported()

    open suspend fun executeCommandLive(
        command: String,
        onOutput: (String) -> Unit = {}
    ): LocalCommandResult = unsupported()

    open suspend fun executeScriptLive(
        scriptName: String,
        args: List<String> = emptyList(),
        onLogLine: (String) -> Unit
    ): LocalCommandResult = unsupported()

    open suspend fun health(): RuntimeEnvironmentHealth =
        if (isInstalled) RuntimeEnvironmentHealth.Available else RuntimeEnvironmentHealth.Missing

    private fun unsupported(): Nothing =
        throw UnsupportedOperationException("Operation is unavailable in runtime $id")

    /** One native supervision path for Android, Termux and independent Linux.
     * A host-side worker may use a different launch plan while holding the
     * target environment's original use lease and execution identity. */
    internal fun startOwned(context: Context, request: RuntimeLaunchRequest,
        launchPlan: LocalPtyLaunch? = null, executor: String? = null,
        executionId: String? = null, beforeLaunch: () -> Unit = {}): RuntimeExecutionHandle {
        val recordId = executionId ?: RustTerminalRuntime.newId()
        val lease = when (this) {
            is IndependentLinux -> LinuxEnvironmentLease.use(context, distro)
            is Native, is Termux -> LinuxEnvironmentLease.useTermux(context)
            else -> error("Runtime does not support supervised stdio: $id")
        }
        try {
            val launch = launchPlan ?: buildLaunchPlan(request)
            val actualExecutor = executor ?: when (this) {
                is IndependentLinux -> checkNotNull(executorSelection().executor).id
                is Termux -> "termux"
                else -> "android"
            }
            val execution = AndroidHostRuntime.startStdio(context, launch, request.redirectErrorStream,
                recordId, id, request.owner, environmentLock = lease.supervisorUseLock(), beforeLaunch = {
                    beforeLaunch()
                    lease.arm("stdio", recordId, actualExecutor)
                })
            // The native supervisor's exit receipt, not the collector's
            // coroutine, determines when the environment lease is released.
            Thread({
                try {
                    val code = execution.process.waitFor()
                    lease.complete(LinuxEnvironmentLease.confirmed(context, recordId, code, true))
                } catch (_: Exception) { lease.close() }
            }, "owned-stdio-lease").apply { isDaemon = true; start() }
            return execution
        } catch (failure: Throwable) {
            try { lease.finishFromRecord(context, recordId, true) }
            catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            finally {
                try { lease.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    }

    // These environments share the Android-owned supervisor and raw stdio contract.
    internal sealed class Owned(val context: Context) : RuntimeEnvironment() {
        abstract fun plan(request: RuntimeLaunchRequest): LocalPtyLaunch

        final override fun buildLaunchPlan(request: RuntimeLaunchRequest): LocalPtyLaunch = plan(request)

        final override fun start(request: RuntimeLaunchRequest): RuntimeExecutionHandle =
            startOwned(context, request)

        final override fun startStdioProcess(
            argv: List<String>, workingDir: String, overrides: Map<String, String>, redirectErrorStream: Boolean
        ): RuntimeExecutionHandle = start(RuntimeLaunchRequest(argv, workingDir, overrides,
            redirectErrorStream = redirectErrorStream))

        protected abstract val shell: String

        final override suspend fun executeCommand(
            command: String, timeoutSeconds: Long, workingDir: String?, customEnv: Map<String, String>?,
            onOutputLine: ((String) -> Unit)?
        ): LocalCommandResult = withContext(Dispatchers.IO) {
            runCommand(command, timeoutSeconds, workingDir, customEnv.orEmpty()) { onOutputLine?.invoke(it) }
        }

        final override suspend fun executeCommandLive(command: String, onOutput: (String) -> Unit): LocalCommandResult =
            withContext(Dispatchers.IO) { runCommand(command, null, null, emptyMap(), onOutput) }

        private suspend fun runCommand(
            command: String, timeoutSeconds: Long?, workingDir: String?, env: Map<String, String>,
            onOutput: (String) -> Unit
        ): LocalCommandResult {
            val started = System.nanoTime()
            val handle = start(RuntimeLaunchRequest(listOf(shell, "-c", command), workingDir, env,
                redirectErrorStream = true))
            return collectRuntimeCommand(handle, started, timeoutSeconds, timeoutSeconds != null) { onOutput(it) }
        }
    }

    internal class Native(context: Context) : Owned(context) {
        override val identity = RuntimeEnvironmentIdentity("app:android", RuntimeEnvironmentType.ANDROID_NATIVE)
        override val isInstalled get() = AndroidHostRuntime.available()
        override val homePath get() = context.filesDir.absolutePath
        override val temporaryPath get() = context.cacheDir.absolutePath
        override val projectsPath get() = homePath
        override val shell = "/system/bin/sh"
        override val capabilities get() = RuntimeCapabilities(Build.SUPPORTED_ABIS.firstOrNull(), RuntimeLibc.BIONIC,
            null, false, true, isInstalled && RustProcessRuntime.packaged(context), isInstalled && RustProcessRuntime.packaged(context))

        override fun hostFile(path: String) = File(path)
        override fun processEnvironmentDefaults() = AndroidHostRuntime.environment(context)
        override fun resolveExecutable(name: String, workingDir: String, overrides: Map<String, String>): String =
            AndroidHostRuntime.resolveExecutable(name, File(workingDir), processEnvironmentDefaults() + overrides)
        override fun plan(request: RuntimeLaunchRequest): LocalPtyLaunch = AndroidHostRuntime.plan(context, request)
    }

    internal class IndependentLinux(
        context: Context, val distro: LinuxTerminalRuntime, internal val policy: LinuxExecPolicy,
        private val workspace: File? = null,
        tools: SharedTools.Binding? = null,
        private val preference: LinuxExecutorPreference = LinuxExecutorSelector.preference(policy),
        private val requirements: LinuxExecutorRequirements = LinuxExecutorRequirements(),
        selection: LinuxExecutorSelection? = null,
        selectionIdentity: String? = null
    ) : Owned(context) {
        // Bind the environment only when first used, not when rendering settings.
        private val pinnedChoice = lazy {
            LinuxEnvironmentLease.use(context, distro).use {
                val identity = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(context, distro)) {
                    "Independent Linux environment is missing"
                }
                require(selection == null || selectionIdentity == identity) {
                    "Independent Linux environment changed; create a new runtime binding"
                }
                identity to (selection ?: LinuxEnvironmentManager.selectExecutor(context, distro, preference,
                    requirements))
                    .also { checkNotNull(it.selected) { it.reason } }
            }
        }
        private val choice: LinuxExecutorSelection get() {
            val (identity, selected) = pinnedChoice.value
            check(LinuxMaintenanceTransaction.environmentIdentity(context, distro) == identity) {
                "Independent Linux environment changed; create a new runtime binding"
            }
            return selected
        }
        internal val isRootExecutor: Boolean get() =
            policy == LinuxExecPolicy.ROOT || preference == LinuxExecutorPreference.ROOT
        internal fun executorSelection(): LinuxExecutorSelection = choice
        private val actualPolicy: LinuxExecPolicy get() =
            LinuxExecutorSelector.policy(checkNotNull(choice.executor) { choice.reason })
        internal val sharedToolView:SharedEnvironmentView by lazy { SharedTools.environmentView(context,distro) }
        private val tools: SharedTools.Binding by lazy {
            val chosen = actualPolicy
            (tools ?: sharedToolView.binding).also {
                it.requireComponents(requirements)
            }
        }

        internal fun withWorkspace(directory: File): IndependentLinux {
            if (workspace == directory) return this
            // Workspace changes do not change the executor. Reuse a resolved
            // choice, but never force environment setup while creating a view.
            val resolved = if (pinnedChoice.isInitialized()) pinnedChoice.value else null
            return IndependentLinux(context, distro, policy, directory, preference = preference,
                requirements = requirements, selection = resolved?.second,
                selectionIdentity = resolved?.first)
        }
        override val identity = RuntimeEnvironmentIdentity("app:linux:${distro.container}", RuntimeEnvironmentType.INDEPENDENT_LINUX)
        override val isInstalled get() = LinuxEnvironmentManager.installed(context, distro)
        override val homePath = "/root"
        override val temporaryPath = "/tmp"
        internal val workspaceDirectory: File? get() = workspace
        override val projectsPath = if (workspace != null) "/workspace" else LinuxEnvironmentManager.GUEST_PROJECTS
        override val shell = "/bin/sh"
        // The runtime already supplies PATH, HOME and browser/proxy settings.
        // Login profiles may replace PATH and lose managed CLI and browser entries.
        internal fun terminalArgv(): List<String> = listOf(shell, "-i")

        internal fun terminalRequest(cwd: String, environment: Map<String, String> = emptyMap()): RuntimeLaunchRequest {
            val preferred = TerminalShells.selectedPath(context, this)
            val defaults = terminalArgv()
            val argv = if (preferred == null) defaults else listOf(preferred, defaults.last())
            return RuntimeLaunchRequest(argv, cwd,
                if (preferred == null) environment else environment + ("SHELL" to preferred))
        }
        override val capabilities get(): RuntimeCapabilities {
            val available = isInstalled && LinuxEnvironmentManager.canLaunchExecutor(context, distro, preference)
            val packageManager = when (distro) {
                LinuxTerminalRuntime.ALPINE -> "apk"
                LinuxTerminalRuntime.FEDORA, LinuxTerminalRuntime.ROCKY -> "dnf"
                else -> "apt"
            }
            return RuntimeCapabilities("arm64-v8a", distro.libc, packageManager, false, false, available, available)
        }

        override suspend fun health(): RuntimeEnvironmentHealth {
            if (!isInstalled) return RuntimeEnvironmentHealth.Missing
            if (!supportsStdio) return RuntimeEnvironmentHealth.Unavailable("Linux executor unavailable")
            return try {
                // A real child process checks shell execution, guest cwd, writable temp
                // and HOME. No network probes or package installation.
                val result = executeCommand(
                    "set -e; test -d /root; test -w /root; test -d /tmp; test -w /tmp; /bin/sh -c ':'",
                    timeoutSeconds = 20, workingDir = homePath)
                if (result.exitCode == 0) RuntimeEnvironmentHealth.Available
                else RuntimeEnvironmentHealth.Unavailable(result.output.takeLast(512).ifBlank { "Linux runtime probe failed" })
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                RuntimeEnvironmentHealth.Unavailable(failure.message ?: "Linux runtime probe failed")
            }
        }

        override fun processEnvironmentDefaults(): Map<String, String> {
            executorSelection()
            return mapOf("PATH" to tools.path(LinuxEnvironmentManager.GUEST_PATH))
        }
        override fun resolveExecutable(name: String, workingDir: String, overrides: Map<String, String>): String =
            LinuxEnvironmentManager.resolveGuestExecutable(this, name, workingDir, overrides)
        override fun resolveExecutables(
            names: Collection<String>,
            workingDir: String,
            overrides: Map<String, String>,
        ): Map<String, String> = LinuxEnvironmentManager.resolveGuestExecutables(this, names, workingDir, overrides)
        override fun plan(request: RuntimeLaunchRequest): LocalPtyLaunch {
            require(request.workspace == null || workspace == null || request.workspace == workspace) {
                "This runtime is bound to another workspace"
            }
            val selected = checkNotNull(choice.selected)
            return LinuxEnvironmentManager.launchPlan(context, distro,
                request.copy(workspace = request.workspace ?: workspace), checkNotNull(selected.mode), tools)
        }
    }

    internal class Termux(
        val context: Context,
        private val explicitTerminal: Boolean = false,
    ) : RuntimeEnvironment() {
        override val identity = RuntimeEnvironmentIdentity("app:termux", RuntimeEnvironmentType.TERMUX)
        // Old Agent history retains this ID without regaining launch access.
        override val isInstalled get() = explicitTerminal && LocalEnvironmentManager.isTermuxInstalled(context)
        override val homePath get() = LocalEnvironmentManager.getHomeDir(context).absolutePath
        override val temporaryPath get() = LocalEnvironmentManager.getTmpDir(context).absolutePath
        override val projectsPath get() = LocalEnvironmentManager.getProjectsDir(context).absolutePath
        override val capabilities: RuntimeCapabilities
            get() {
                val bin = LocalEnvironmentManager.getBinDir(context)
                val installed = isInstalled
                return RuntimeCapabilities(
                    abi = Build.SUPPORTED_ABIS.firstOrNull(),
                    libc = RuntimeLibc.BIONIC,
                    packageManager = "pkg".takeIf { File(bin, it).canExecute() },
                    requiresRootForLaunch = false,
                    canOpenHostFiles = true,
                    supportsPty = installed,
                    supportsStdio = false // Optional terminal only; not an Agent runtime.
                )
            }

        override fun hostFile(path: String): File = File(path)

        private fun termuxLoaderEnvironment(): Map<String, String> {
            val loader = File(LocalEnvironmentManager.getLibDir(context), "libtermux-exec.so")
            return if (loader.isFile) mapOf("LD_PRELOAD" to loader.absolutePath) else emptyMap()
        }

        override fun processEnvironmentDefaults(): Map<String, String> =
            termuxLoaderEnvironment() + ("PATH" to TermuxProcessEnvironment.variables(context).getValue("PATH"))

        internal fun hubEnvironmentDefaults(): Map<String, String> =
            TermuxProcessEnvironment.variables(context) + termuxLoaderEnvironment()

        override fun resolveExecutable(
            name: String, workingDir: String, overrides: Map<String, String>
        ): String = TermuxProcessEnvironment.resolveStdioExecutable(
            context, name, File(workingDir), overrides
        ).absolutePath

        override fun startStdioProcess(
            argv: List<String>, workingDir: String, overrides: Map<String, String>, redirectErrorStream: Boolean
        ): RuntimeExecutionHandle = start(RuntimeLaunchRequest(argv, workingDir, overrides,
            redirectErrorStream = redirectErrorStream))

        override fun buildLaunchPlan(request: RuntimeLaunchRequest): LocalPtyLaunch =
            TermuxProcessEnvironment.launchPlan(context, request)

        override fun start(request: RuntimeLaunchRequest): RuntimeExecutionHandle {
            require(request.workspace == null) { "Termux uses host paths directly" }
            check(isInstalled) { "Open Termux from its explicit terminal entry." }
            return startOwned(context, request)
        }

        override suspend fun executeCommand(
            command: String, timeoutSeconds: Long, workingDir: String?, customEnv: Map<String, String>?,
            onOutputLine: ((String) -> Unit)?
        ): LocalCommandResult = TermuxProcessEnvironment.executeCommand(
            command, context, workingDir, customEnv, timeoutSeconds, onOutputLine
        )

        override suspend fun executeScriptLive(
            scriptName: String, args: List<String>, onLogLine: (String) -> Unit
        ): LocalCommandResult = TermuxProcessEnvironment.executeScriptLive(context, scriptName, args, onLogLine)

        override suspend fun executeCommandLive(
            command: String, onOutput: (String) -> Unit
        ): LocalCommandResult = TermuxProcessEnvironment.executeCommandLive(context, command, onOutput)
    }

}

sealed interface RuntimeEnvironmentHealth {
    data object Missing : RuntimeEnvironmentHealth
    data object Available : RuntimeEnvironmentHealth
    data class Unavailable(val reason: String) : RuntimeEnvironmentHealth
}

object RuntimeEnvironments {
    const val LEGACY_TERMUX_RUNTIME_ID = "app:termux"
    private val receiptObserverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun initialize(context: Context) {
        val app = context.applicationContext
        ensureInitialEnvironmentSelection(app)
        LinuxEnvironmentManager.observeSelectedNetwork(app)
    }

    private fun ensureInitialEnvironmentSelection(app: Context) {
        val prefs = AuthPreferences.getInstance(app)
        if (prefs.hasSavedEnvironmentTypeSync()) return
        val initial = LinuxTerminalRuntime.entries
            .firstOrNull { LinuxEnvironmentManager.installed(app, it) }
            ?.let(::independentSelection)
            ?: independentSelection(LinuxTerminalRuntime.DEBIAN)
        prefs.saveEnvironmentTypeSync(initial)
    }

    fun onAppExit(context: Context) {
        // UI exit releases only this process's connection and legacy executions.
        // The private runtime service has its own registry and observer.
        try {
            RuntimeExecutions.onAppExit()
            current(context).onAppExit()
        } finally {
            if (RuntimeHostService.isRuntimeProcess(context)) {
                LinuxGuestDns.stop()
                LinuxHttpsProxy.closeProcessEndpoint()
            } else RuntimeHostClient.disconnect()
        }
    }

    /** Phone runtime for local Bridge and terminal sessions. Remote connections are independent. */
    fun current(context: Context): RuntimeEnvironment {
        val app = context.applicationContext
        RuntimeSharedBridgeScope.selected.value?.let { return it.runtime(app) }
        val type = AuthPreferences.getInstance(app).getEnvironmentTypeSync()
        return selected(app, type)
    }

    fun independentSelection(distro: LinuxTerminalRuntime): String = "linux:${distro.container}"

    fun independentDistro(selection: String): LinuxTerminalRuntime? =
        LinuxTerminalRuntime.entries.firstOrNull { independentSelection(it) == selection }

    fun independentDistro(runtime: RuntimeEnvironment): LinuxTerminalRuntime? =
        (runtime as? RuntimeEnvironment.IndependentLinux)?.distro

    fun guestHostFile(context: Context, runtime: RuntimeEnvironment, guestPath: String): File? {
        if (guestPath.isBlank()) return null
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> {
                val normalized = java.nio.file.Paths.get(guestPath).normalize().toString()
                val bindMounts = buildList<Pair<String, () -> File>> {
                    add(LinuxEnvironmentManager.GUEST_PROJECTS to { LocalEnvironmentManager.getProjectsDir(context) })
                    runtime.workspaceDirectory?.let { ws -> add("/workspace" to { ws }) }
                    add(AgentPersistentStorage.GUEST_AGENT_DATA to { AgentPersistentStorage.hostRoot(context) })
                    add(AgentPersistentStorage.GUEST_AGENT_CACHE to { AgentPersistentStorage.hostCacheRoot(context) })
                    add("/root/.gemini" to { AgentPersistentStorage.hostAgyGeminiDir(context) })
                    add("/root/.qwen" to { AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.QWEN) })
                    add("/root/.kimi" to { AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.KIMI) })
                    add("/root/.agclio/memory" to { AgentPersistentStorage.hostMemoryRoot(context) })
                }
                for ((mountPoint, hostProvider) in bindMounts) {
                    if (normalized == mountPoint || normalized.startsWith("$mountPoint/")) {
                        val hostBase = hostProvider().canonicalFile
                        val rel = normalized.removePrefix(mountPoint).removePrefix("/")
                        val target = (if (rel.isEmpty()) hostBase else File(hostBase, rel)).canonicalFile
                        return if (target.path == hostBase.path || target.path.startsWith(hostBase.path + File.separator)) target else null
                    }
                }
                val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
                val target = File(root, normalized.removePrefix("/")).canonicalFile
                if (target.path == root.path || target.path.startsWith(root.path + File.separator)) target else null
            }
            else -> runtime.hostFile(guestPath)
        }
    }

    fun isGuestDirectoryAccessible(
        context: Context,
        runtime: RuntimeEnvironment,
        guestPath: String,
    ): Boolean {
        if (runtime !is RuntimeEnvironment.IndependentLinux) return true
        if (!guestPath.startsWith("/") || '\u0000' in guestPath) return false
        val normalized = java.nio.file.Paths.get(guestPath).normalize().toString()
        val projectsMount = LinuxEnvironmentManager.GUEST_PROJECTS
        if (normalized == projectsMount) {
            val projectsDir = LocalEnvironmentManager.getProjectsDir(context)
            return (projectsDir.isDirectory || projectsDir.mkdirs()) && projectsDir.canExecute()
        }
        if (normalized.startsWith("$projectsMount/") || normalized == "/workspace" || normalized.startsWith("/workspace/")) {
            val host = guestHostFile(context, runtime, normalized) ?: return false
            return host.isDirectory && host.canExecute()
        }
        val host = guestHostFile(context, runtime, normalized)
        if (host != null && host.isDirectory && host.canExecute()) return true
        val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
        val rawTarget = File(root, normalized.removePrefix("/"))
        return java.nio.file.Files.isSymbolicLink(rawTarget.toPath())
    }

    fun byId(context: Context, id: String): RuntimeEnvironment? {
        val current = current(context)
        if (current.id == id) return current
        return when (id) {
            "app:android" -> native(context)
            "app:termux" -> appRuntime(context)
            else -> LinuxTerminalRuntime.entries.firstOrNull { id == "app:linux:${it.container}" }
                ?.let { independentLinux(context, it) }
        }
    }

    private fun selected(app: Context, type: String): RuntimeEnvironment =
        independentDistro(type)?.let { independentLinux(app, it) } ?: independentLinux(app, LinuxTerminalRuntime.DEBIAN)

    /** Explicit Rust-only stdio binding for a caller; preserves the selected environment and HOME.
     * No change to the global engine preference and no fallback to the legacy Termux launcher.
     */
    /** Unified supervised execution ticket shared across Agent runtimes
     * (Codex, Claude, AGY, etc.) so environment leases, stdio cleanup receipts,
     * and background exit observation are not duplicated per Agent. */
    internal class SupervisedTicket(
        private val context: Context,
        val executionId: String,
        val executor: String,
        private val lease: LinuxEnvironmentLease.Use,
    ) : AutoCloseable {
        @Volatile private var armed = false
        @Volatile private var released = false

        internal fun onExecutorSwitch(stop: () -> Unit) = lease.onExecutorSwitch(stop)

        fun arm() {
            if (armed) return
            check(!released) { "Execution ticket already released" }
            try {
                RustTerminalRuntime.createStdioRecord(context, executionId, lease.supervisorUseLock())
                lease.arm("stdio", executionId, executor)
                armed = true
            } catch (failure: Throwable) {
                // No caller can hand off a supervisor until arm returns.
                // The underlying lease preserves any uncertain published ticket.
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        /** Finish an execution whose supervisor has reported a terminal exit. */
        fun finish(exitCode: Int) {
            if (released) return
            val confirmed = armed && LinuxEnvironmentLease.confirmed(context, executionId, exitCode, true)
            try { lease.complete(confirmed) } finally { close() }
            check(confirmed) { "Runtime cleanup not confirmed" }
        }

        /** A successful native bind reused another execution and atomically
         * sealed this unused ticket. The native response is the completion. */
        internal fun finishSealedUnused() {
            if (released) return
            check(armed)
            try { lease.complete(true) } finally { close() }
        }

        /** The native owner has exited; consume the durable receipt even
         * when its transport closed before delivering the terminal event. */
        internal fun finishFromRecord() {
            if (released) return
            try {
                if (armed) lease.finishFromRecord(context, executionId, true)
            } finally { close() }
        }

        fun watchUntilReaped(
            host: RustLocalBridge.Session,
            threadName: String,
            pollMs: Long = 1000L,
            tryAbandonUnstarted: (() -> Boolean)? = null,
            onTerminal: (() -> Unit)? = null,
            onObservationEnded: (() -> Unit)? = null,
        ) {
            if (!armed) {
                close()
                return
            }
            val app = context.applicationContext
            try {
                receiptObserverScope.launch(CoroutineName(threadName)) {
                    try {
                        RustTerminalRuntime.withReceiptChanges(app, executionId, stdio = true) { awaitChange ->
                            var uncertain = 0
                            var terminalNotified = false
                            while (true) {
                                val status = runCatching { RustTerminalRuntime.inspectStdio(app, executionId) }.getOrNull()
                                if (status?.phase?.terminal == true && !terminalNotified) {
                                    terminalNotified = true
                                    onTerminal?.invoke()
                                }
                                // inspectStdio already reads the native lease and
                                // cleanup attestation. Do not spawn a second query.
                                if (status?.confirmsCleanup(executionId, status.exitCode, true) == true) {
                                    try { lease.complete(true) } finally { close() }
                                    break
                                }
                                if (status == null && host.isAlive && tryAbandonUnstarted != null &&
                                    runCatching { tryAbandonUnstarted() }.getOrDefault(false)) {
                                    try { lease.abandonClaudeBeforeLaunch(executionId) } finally { close() }
                                    break
                                }
                                val settling = !host.isAlive || status == null || status.phase.terminal
                                if (settling) {
                                    if (++uncertain >= 15) { close(); break }
                                } else {
                                    uncertain = 0
                                }
                                // A supervisor can die without publishing a file.
                                // Retain a low-frequency native check for that case,
                                // and the original short retry while cleanup settles.
                                awaitChange(if (settling) pollMs else 15_000L)
                            }
                        }
                    } catch (_: Exception) {
                        close()
                    } finally {
                        onObservationEnded?.invoke()
                    }
                }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        override fun close() {
            if (released) return
            released = true
            lease.close()
        }
    }

    internal fun acquireTicket(context: Context, runtime: RuntimeEnvironment): SupervisedTicket {
        val app = context.applicationContext
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        val lease = when {
            linux != null -> LinuxEnvironmentLease.use(app, linux.distro)
            runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.Native ->
                LinuxEnvironmentLease.useTermux(app)
            else -> error("Runtime does not support supervised execution tickets: ${runtime.id}")
        }
        try {
            val executor = when {
                linux != null -> checkNotNull(linux.executorSelection().executor).id
                runtime is RuntimeEnvironment.Native -> "android"
                else -> "termux"
            }
            return SupervisedTicket(app, RustTerminalRuntime.newId(), executor, lease)
        } catch (failure: Throwable) {
            try { lease.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    /** Hold the existing environment lifetime lease across preparation and
     * supervised commands. Prevents reset/restore between individual launches.
     * This is shared use, not exclusive maintenance or package-manager locking. */
    suspend fun <T> withUse(runtime: RuntimeEnvironment, operation: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            val lease = when (runtime) {
                is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentLease.use(runtime.context, runtime.distro)
                is RuntimeEnvironment.Termux -> LinuxEnvironmentLease.useTermux(runtime.context)
                is RuntimeEnvironment.Native -> LinuxEnvironmentLease.useTermux(runtime.context)
                else -> error("Runtime does not support supervised preparation")
            }
            lease.use { operation() }
        }

    /** Canonical executable name for a native CLI agent. */
    fun cliBinaryId(agent: ai.antigem.domain.model.AgentKind): String = when (agent) {
        ai.antigem.domain.model.AgentKind.AGY -> "agy"
        ai.antigem.domain.model.AgentKind.CLAUDE -> "claude"
        ai.antigem.domain.model.AgentKind.CODEX -> "codex"
        ai.antigem.domain.model.AgentKind.OPENCODE -> "opencode"
        ai.antigem.domain.model.AgentKind.DSH -> "dsh"
    }

    /** Fast non-throwing check for whether a native agent CLI binary is installed in [runtime]. */
    fun isAgentCliInstalledSync(runtime: RuntimeEnvironment, agent: ai.antigem.domain.model.AgentKind): Boolean {
        if (!runtime.isInstalled || !runtime.supportsStdio) return false
        val id = cliBinaryId(agent)
        if (resolveManagedCli(runtime, id) != null) return true
        return try {
            runtime.resolveExecutable(id, runtime.homePath)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** False only for a confirmed missing binary, never an inaccessible environment. */
    suspend fun hasCli(runtime: RuntimeEnvironment, id: String): Boolean = withContext(Dispatchers.IO) {
        try {
            resolveManagedCli(runtime, id) ?: runtime.resolveExecutable(id, runtime.homePath)
            true
        } catch (_: RuntimeExecutableNotFound) {
            false
        }
    }

    /** Resolve a CLI actually installed in the bound environment (no runtime store
     * mounting, copying, or projection). Returns null when the environment does not
     * have the CLI installed yet so callers can fall back to PATH or prompt import. */
    fun resolveManagedCli(runtime: RuntimeEnvironment, id: String): String? {
        if (id !in SharedTools.cliToolIds) return null
        val context = when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> runtime.context
            is RuntimeEnvironment.Termux -> runtime.context
            else -> return null
        }
        val target = SharedTools.installedEnvironment(context, runtime.id) ?: return null
        val view=if(runtime is RuntimeEnvironment.IndependentLinux)runtime.sharedToolView.tools.firstOrNull{it.toolId==id}
            else SharedTools.inspectEnvironmentCli(context,target,id)
        return view?.takeIf { it.installed && it.compatible }?.path?.takeIf { it.isNotBlank() }
    }

    /** Shell launch for an already resolved native CLI in a PTY.
     * Termux uses the same verified glibc loader and environment sanitation as stdio.
     * The guest's native loader remains responsible in independent Linux.
     */
    suspend fun nativeCliPtyCommand(runtime: RuntimeEnvironment, executable: String,
        arguments: List<String> = emptyList()): String = withContext(Dispatchers.IO) {
        fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
        val plan = (runtime as? RuntimeEnvironment.Termux)?.let {
            TermuxProcessEnvironment.glibcStdioPlan(it.context, File(executable), arguments)
        }
        plan?.shellExec() ?: ("exec " + (listOf(executable) + arguments).joinToString(" ", transform = ::quote))
    }

    fun supportsManagedAgy(context: Context, runtime: RuntimeEnvironment): Boolean =
        LocalCliJobs.available(context) && runtime.isInstalled && runtime.supportsStdio &&
            (runtime is RuntimeEnvironment.Termux ||
                independentDistro(runtime)?.libc == RuntimeLibc.GLIBC)

    /** Translate only the app-owned project tree; remote and guest-private paths stay unchanged. */
    fun projectPathForCurrent(context: Context, path: String): String {
        if (AuthPreferences.currentRemoteMode) return path
        return projectPathForRuntime(context, current(context), path)
    }

    /** Resolve relative to an explicit local consumer, not a mutable global selection. */
    fun projectPathForRuntime(context: Context, runtime: RuntimeEnvironment, path: String): String {
        val type = runtime.identity.type
        if (type != RuntimeEnvironmentType.INDEPENDENT_LINUX && type != RuntimeEnvironmentType.TERMUX) return path

        val root = LocalEnvironmentManager.getProjectsDir(context).absolutePath
        if (type == RuntimeEnvironmentType.TERMUX) {
            return RuntimeProjectPaths.translate(path, root, toGuest = false)
        }
        val canonical = runCatching { File(context.filesDir.canonicalFile, "home/projects").absolutePath }
            .getOrDefault(root)
        return RuntimeProjectPaths.translate(path, root, toGuest = true, canonicalHostRoot = canonical)
    }

    /** Maps a shared-project path (guest or host) to the app-owned host `files/home/projects` path. */
    fun hostProjectPath(context: Context, path: String): String {
        val root = LocalEnvironmentManager.getProjectsDir(context).absolutePath
        val canonical = runCatching { File(context.filesDir.canonicalFile, "home/projects").absolutePath }
            .getOrDefault(root)
        return RuntimeProjectPaths.translate(path, root, toGuest = false, canonicalHostRoot = canonical)
    }

    /**
     * Canonical APP-level workspace path: strips `file://` and trailing `/`, keeps remote paths
     * verbatim, and normalizes local shared-project guest paths (`/opt/agclio/projects/...`)
     * back to the app-owned host path (`files/home/projects/...`).
     */
    fun appWorkspacePath(context: Context, raw: String?): String {
        val clean = raw?.removePrefix("file://")?.trim()?.trimEnd('/').orEmpty()
        if (clean.isBlank()) return ""
        if (AuthPreferences.currentRemoteMode) return clean
        return hostProjectPath(context, clean)
    }

    /** App-owned legacy Termux environment for compatibility paths (legacy backups, unattributed ACP sessions). */
    fun appRuntime(context: Context): RuntimeEnvironment = RuntimeEnvironment.Termux(context.applicationContext)

    internal fun termuxTerminalRuntime(context: Context): RuntimeEnvironment.Termux =
        RuntimeEnvironment.Termux(context.applicationContext, explicitTerminal = true)

    fun native(context: Context): RuntimeEnvironment = RuntimeEnvironment.Native(context.applicationContext)

    fun independentLinux(
        context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy? = null,
        workspace: File? = null
    ): RuntimeEnvironment = RuntimeEnvironment.IndependentLinux(context.applicationContext, distro,
        policy ?: LinuxExecPolicy.DEFAULT, workspace,
        preference = policy?.let(LinuxExecutorSelector::preference) ?:
            LinuxEnvironmentManager.executorPreference(context, distro))

    fun withWorkspace(runtime: RuntimeEnvironment, workspace: File?): RuntimeEnvironment =
        if (runtime is RuntimeEnvironment.IndependentLinux && workspace != null) runtime.withWorkspace(workspace)
        else runtime

    /** Explicit backend choice without changing global DEFAULT. */
    fun independentLinux(
        context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference,
        requirements: LinuxExecutorRequirements = LinuxExecutorRequirements(), workspace: File? = null
    ): RuntimeEnvironment = RuntimeEnvironment.IndependentLinux(context.applicationContext, distro,
        LinuxExecPolicy.DEFAULT, workspace, preference = preference, requirements = requirements)

    fun observeCurrent(context: Context): Flow<RuntimeEnvironment> {
        val app = context.applicationContext
        return combine(
            AuthPreferences.getInstance(app).observeEnvironmentType(),
            LinuxEnvironmentManager.states,
            LinuxEnvironmentManager.executorChanges
        ) { type, _, _ ->
            selected(app, type)
        }.flowOn(Dispatchers.IO)
    }

    fun observeInstalled(context: Context): Flow<Boolean> =
        observeCurrent(context).map { it.isInstalled }.distinctUntilChanged().flowOn(Dispatchers.IO)
}
