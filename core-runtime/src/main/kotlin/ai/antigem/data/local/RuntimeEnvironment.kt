package ai.antigem.data.local

import ai.antigem.data.local.chroot.ChrootExitBehavior
import ai.antigem.data.local.chroot.ChrootInstall
import ai.antigem.data.local.chroot.ChrootManager
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import android.os.FileObserver
import java.io.File
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

enum class RuntimeEnvironmentType { TERMUX, UBUNTU_CHROOT, ANDROID_NATIVE, INDEPENDENT_LINUX }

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
    open val offersExitPolicy: Boolean get() = false
    open val stopsOnAppExit: Boolean get() = false
    open fun setStopOnNextExit(stop: Boolean) = Unit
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

    open fun startStdioProcess(
        argv: List<String>,
        workingDir: String,
        overrides: Map<String, String> = emptyMap(),
        redirectErrorStream: Boolean = false
    ): RuntimeExecutionHandle = unsupported()

    /** Unified launch-plan entry point consumed by Rust Core and Agents.
     * Inherits each environment's validated executor, glibc/Crest/PRoot adaptation,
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
        workingDir: String = homePath, environment: Map<String, String> = emptyMap()): LocalCommandResult =
        withContext(Dispatchers.IO) {
            require(timeoutSeconds > 0)
            val started = System.nanoTime()
            val execution = start(RuntimeLaunchRequest(argv, workingDir, environment, redirectErrorStream = true))
            collectRuntimeCommand(execution, started, timeoutSeconds, trimOutput = true) {}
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
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val execution = start(RuntimeLaunchRequest(argv, workingDir, environment, redirectErrorStream = true))
            collectRuntimeCommand(execution, started, null, trimOutput = false, onLine = onLine)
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

    // These environments share the Android-owned supervisor and raw stdio contract.
    internal sealed class Owned(val context: Context) : RuntimeEnvironment() {
        abstract fun plan(request: RuntimeLaunchRequest): LocalPtyLaunch

        final override fun buildLaunchPlan(request: RuntimeLaunchRequest): LocalPtyLaunch = plan(request)

        final override fun start(request: RuntimeLaunchRequest): RuntimeExecutionHandle =
            startOwned(request)

        internal fun startOwned(request: RuntimeLaunchRequest, recordNative: Boolean = false,
            beforeLaunch: () -> Unit = {}): RuntimeExecutionHandle {
            val linux = this as? IndependentLinux
            val lease = if (linux != null) LinuxEnvironmentLease.use(context, linux.distro)
                else LinuxEnvironmentLease.useTermux(context)
            val recordId = try {
                RustTerminalRuntime.newId()
            } catch (failure: Throwable) {
                try { lease.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
            try {
                val launch = plan(request)
                val executor = if (linux != null) checkNotNull(linux.executorSelection().executor).id else "android"
                val execution = AndroidHostRuntime.startStdio(context, launch, request.redirectErrorStream, recordId, id, request.owner,
                    environmentLock = lease.supervisorUseLock(), beforeLaunch = {
                        beforeLaunch()
                        lease.arm("stdio", recordId, executor)
                    })
                // A reader/collector can disconnect or cancel. Ownership is
                // tied to the actual supervisor wait, not that caller.
                run {
                    Thread({
                        try {
                            val code = execution.process.waitFor()
                            lease.complete(LinuxEnvironmentLease.confirmed(context, recordId, code, true))
                        } catch (_: Exception) { lease.close() }
                    }, "owned-stdio-lease").apply { isDaemon = true; start() }
                }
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
        internal fun executorSelection(): LinuxExecutorSelection = choice
        private val actualPolicy: LinuxExecPolicy get() =
            LinuxExecutorSelector.policy(checkNotNull(choice.executor) { choice.reason })
        private val tools: SharedTools.Binding by lazy {
            val chosen = actualPolicy
            (tools ?: SharedTools.binding(context, distro, chosen, requirements.sharedTools)).also {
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
        override val projectsPath = if (workspace != null) "/workspace" else LinuxEnvironmentManager.GUEST_PROJECTS
        override val shell = "/bin/sh"
        internal fun resolveManagedCli(id: String): String? {
            if (id !in setOf("agy", "claude", "opencode", "codex")) return null
            // Software installation is decoupled from execution: resolve the CLI
            // actually installed in this environment's own rootfs first.
            val target = SharedTools.installedEnvironment(context, this.id)
            val installed = target?.let { SharedTools.inspectEnvironmentCli(context, it, id) }
            if (installed?.installed == true && installed.compatible && !installed.path.isNullOrBlank()) {
                return installed.path
            }
            return null
        }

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
            val available = isInstalled && LinuxSystemBindings.hardlinkMetadata(
                LinuxEnvironmentManager.rootfs(context, distro)) == LinuxSystemBindings.HardlinkMetadata.CLEAR && when (preference) {
                LinuxExecutorPreference.AUTO -> LinuxEnvironmentManager.supported(context)
                LinuxExecutorPreference.CREST -> LinuxEnvironmentManager.canExecute(context, LinuxExecPolicy.DEFAULT)
                LinuxExecutorPreference.PROOT -> LinuxEnvironmentManager.canExecute(context, LinuxExecPolicy.KERNEL_EXEC)
            }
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
        val context: Context
    ) : RuntimeEnvironment() {
        override val identity = RuntimeEnvironmentIdentity("app:termux", RuntimeEnvironmentType.TERMUX)
        override val isInstalled get() = LocalEnvironmentManager.isTermuxInstalled(context)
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
                    supportsStdio = installed && RustProcessRuntime.packaged(context)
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
            return RuntimeExecutions.start(runtimeId = id, owner = request.owner) {
                TermuxProcessEnvironment.startSupervised(context, request.argv, File(request.workingDirectory ?: homePath),
                    request.environment, request.redirectErrorStream)
            }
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

    internal class Ubuntu(val context: Context, val install: ChrootInstall?) : RuntimeEnvironment() {
        override val identity = RuntimeEnvironmentIdentity(
            "app:chroot:${install?.path.orEmpty()}", RuntimeEnvironmentType.UBUNTU_CHROOT
        )
        override val isInstalled get() = install != null
        override val homePath get() = "/home/${install?.user ?: AuthPreferences.getInstance(context).getChrootUsernameSync()}"
        override val temporaryPath = "/tmp"
        override val projectsPath get() = "$homePath/projects"
        override val capabilities = RuntimeCapabilities(
            abi = install?.arch,
            libc = RuntimeLibc.GLIBC,
            packageManager = "apt".takeIf { install != null },
            requiresRootForLaunch = true,
            canOpenHostFiles = false,
            supportsPty = install != null,
            // The controller cannot yet clean up a per-launch stdio process tree.
            supportsStdio = false
        )

        override val offersExitPolicy get() = install != null
        override val stopsOnAppExit get() = ChrootManager.exitBehavior(context) != ChrootExitBehavior.KEEP_RUNNING

        override fun setStopOnNextExit(stop: Boolean) {
            val configured = ChrootManager.exitBehavior(context)
            ChrootManager.exitOverride = when {
                !stop -> ChrootExitBehavior.KEEP_RUNNING
                configured != ChrootExitBehavior.KEEP_RUNNING -> configured
                else -> ChrootExitBehavior.STOP_ALL
            }
        }

        override fun onAppExit() = ChrootManager.onAppExit(context)

        override suspend fun health(): RuntimeEnvironmentHealth {
            val selected = install ?: return RuntimeEnvironmentHealth.Missing
            val status = ChrootManager.refreshStatus(context, selected)
            return status?.error?.let { RuntimeEnvironmentHealth.Unavailable(it) } ?: RuntimeEnvironmentHealth.Available
        }
    }
}

sealed interface RuntimeEnvironmentHealth {
    data object Missing : RuntimeEnvironmentHealth
    data object Available : RuntimeEnvironmentHealth
    data class Unavailable(val reason: String) : RuntimeEnvironmentHealth
}

object RuntimeEnvironments {
    private val receiptObserverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun initialize(context: Context) {
        ChrootManager.init(context.applicationContext)
        LinuxEnvironmentManager.observeSelectedNetwork(context)
    }

    fun onAppExit(context: Context) {
        // UI exit releases only this process's connection and legacy executions.
        // The private runtime service has its own registry and observer.
        try {
            RuntimeExecutions.onAppExit()
            current(context).onAppExit()
        } finally {
            if (RuntimeHostService.isRuntimeProcess(context)) LinuxGuestDns.stop()
            else RuntimeHostClient.disconnect()
        }
    }

    /** Phone runtime for local Bridge and terminal sessions. Remote connections are independent. */
    fun current(context: Context): RuntimeEnvironment {
        val app = context.applicationContext
        val type = AuthPreferences.getInstance(app).getEnvironmentTypeSync()
        return selected(app, type) { ChrootManager.activeInstall(app) }
    }

    fun independentSelection(distro: LinuxTerminalRuntime): String = "linux:${distro.container}"

    fun independentDistro(selection: String): LinuxTerminalRuntime? =
        LinuxTerminalRuntime.entries.firstOrNull { independentSelection(it) == selection }

    fun independentDistro(runtime: RuntimeEnvironment): LinuxTerminalRuntime? =
        (runtime as? RuntimeEnvironment.IndependentLinux)?.distro

    fun byId(context: Context, id: String): RuntimeEnvironment? {
        val current = current(context)
        if (current.id == id) return current
        return when (id) {
            "app:android" -> native(context)
            "app:termux" -> appRuntime(context)
            else -> if (id.startsWith("app:chroot:")) {
                ChrootManager.init(context)
                ChrootManager.installs.value.firstOrNull { "app:chroot:${it.path}" == id }
                    ?.let { RuntimeEnvironment.Ubuntu(context.applicationContext, it) }
            } else LinuxTerminalRuntime.entries.firstOrNull { id == "app:linux:${it.container}" }
                ?.let { independentLinux(context, it) }
        }
    }

    private fun selected(app: Context, type: String, chroot: () -> ChrootInstall?): RuntimeEnvironment =
        if (type == "UBUNTU_CHROOT") RuntimeEnvironment.Ubuntu(app, chroot())
        else independentDistro(type)?.let { independentLinux(app, it) } ?: appRuntime(app)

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
                    val changes = Channel<Unit>(Channel.CONFLATED)
                    var observer: FileObserver? = null
                    try {
                        // Runtime Core publishes status.json by atomic rename.
                        // Watch the directory, not the replaced file's inode.
                        observer = object : FileObserver(
                            File(app.filesDir, "runtime-stdio/$executionId"),
                            MOVED_TO or CLOSE_WRITE or DELETE or DELETE_SELF or MOVE_SELF
                        ) {
                            override fun onEvent(event: Int, path: String?) {
                                if (path == "status.json" || path == null) changes.trySend(Unit)
                            }
                        }
                        observer.startWatching()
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
                            withTimeoutOrNull(if (settling) pollMs else 15_000L) {
                                changes.receive()
                            }
                        }
                    } catch (_: Exception) {
                        close()
                    } finally {
                        observer?.stopWatching()
                        changes.close()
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

    /** Resolve a CLI actually installed in the bound environment (no runtime store
     * mounting, copying, or projection). Returns null when the environment does not
     * have the CLI installed yet so callers can fall back to PATH or prompt import. */
    fun resolveManagedCli(runtime: RuntimeEnvironment, id: String): String? = when {
        id !in setOf("agy", "claude", "opencode", "codex") -> null
        runtime is RuntimeEnvironment.IndependentLinux -> runtime.resolveManagedCli(id)
        runtime is RuntimeEnvironment.Termux -> {
            val target = SharedTools.installedEnvironment(runtime.context, runtime.id)
            target?.let { SharedTools.inspectEnvironmentCli(runtime.context, it, id) }
                ?.takeIf { it.installed && it.compatible }
                ?.path
        }
        else -> null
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
        val root = LocalEnvironmentManager.getProjectsDir(context)
        val canonical = runCatching { File(context.filesDir.canonicalFile, "home/projects").absolutePath }
            .getOrDefault(root.absolutePath)
        return when (runtime.identity.type) {
            RuntimeEnvironmentType.INDEPENDENT_LINUX ->
                RuntimeProjectPaths.translate(path, root.absolutePath, toGuest = true, canonicalHostRoot = canonical)
            RuntimeEnvironmentType.TERMUX ->
                RuntimeProjectPaths.translate(path, root.absolutePath, toGuest = false)
            else -> path
        }
    }

    /** App-owned environment for sidecars and persisted files that remain associated with the app UID. */
    fun appRuntime(context: Context): RuntimeEnvironment = RuntimeEnvironment.Termux(context.applicationContext)

    fun native(context: Context): RuntimeEnvironment = RuntimeEnvironment.Native(context.applicationContext)

    fun independentLinux(
        context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy? = null,
        workspace: File? = null
    ): RuntimeEnvironment = RuntimeEnvironment.IndependentLinux(context.applicationContext, distro,
        policy ?: LinuxExecPolicy.DEFAULT, workspace,
        preference = policy?.let(LinuxExecutorSelector::preference) ?: LinuxExecutorPreference.AUTO)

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
        ChrootManager.init(app)
        return combine(
            AuthPreferences.getInstance(app).observeEnvironmentType(),
            ChrootManager.installs,
            ChrootManager.activePath,
            LocalEnvironmentManager.installerState,
            LinuxEnvironmentManager.states
        ) { type, installs, activePath, _, _ ->
            selected(app, type) { installs.firstOrNull { it.path == activePath } }
        }.flowOn(Dispatchers.IO)
    }

    fun observeInstalled(context: Context): Flow<Boolean> =
        observeCurrent(context).map { it.isInstalled }.distinctUntilChanged().flowOn(Dispatchers.IO)
}
