package com.agclio.data.local

import android.content.Context
import android.os.Build
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                    val confirmed = if (execution.persistedId == recordId) {
                        execution.confirmedStdioCompletion(code) { RustTerminalRuntime.inspectStdio(context, it) } != null
                    } else LinuxEnvironmentLease.confirmed(context, recordId, code, true)
                    lease.complete(confirmed)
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
            return TerminalShellIntegration.prepareIndependentLinuxRequest(
                context = context,
                distro = distro,
                preferredShell = preferred,
                defaultArgv = terminalArgv(),
                cwd = cwd,
                environment = environment
            )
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
