package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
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
                if (RuntimePrimaryStorage.isGuestPath(normalized)) {
                    RuntimePrimaryStorage.authorized(context)?.hostPath(normalized)?.let { return it }
                    if (!runtime.isRootExecutor) return null
                }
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
        if ((!runtime.isRootExecutor && RuntimePrimaryStorage.isGuestPath(normalized)) || normalized.startsWith("$projectsMount/") ||
            normalized == "/workspace" || normalized.startsWith("/workspace/")) {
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
    fun cliBinaryId(agent: com.agclio.domain.model.AgentKind): String = when (agent) {
        com.agclio.domain.model.AgentKind.AGY -> "agy"
        com.agclio.domain.model.AgentKind.CLAUDE -> "claude"
        com.agclio.domain.model.AgentKind.CODEX -> "codex"
        com.agclio.domain.model.AgentKind.OPENCODE -> "opencode"
        com.agclio.domain.model.AgentKind.DSH -> "dsh"
    }

    /** Fast non-throwing check for whether a native agent CLI binary is installed in [runtime]. */
    fun isAgentCliInstalledSync(runtime: RuntimeEnvironment, agent: com.agclio.domain.model.AgentKind): Boolean {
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
                independentDistro(runtime) != null)

    /** Default cwd for new local user work. Independent of the IDE's selected folder. */
    fun defaultUserWorkDirectory(context: Context, runtimeId: String? = null): String? {
        if (AuthPreferences.currentRemoteMode) return null
        val runtime = if (runtimeId == null) current(context) else byId(context, runtimeId) ?: return null
        return userWorkDirectory(context, runtime)
    }

    /** Same default for a caller already bound to a concrete local runtime. */
    fun userWorkDirectory(context: Context, runtime: RuntimeEnvironment): String =
        if (runtime is RuntimeEnvironment.IndependentLinux) LinuxEnvironmentManager.GUEST_PROJECTS
        else LocalEnvironmentManager.getProjectsDir(context).absolutePath

    /** Translate only the app-owned project tree; remote and guest-private paths stay unchanged. */
    fun projectPathForCurrent(context: Context, path: String): String {
        if (AuthPreferences.currentRemoteMode) return path
        return projectPathForRuntime(context, current(context), path)
    }

    /** Resolve relative to an explicit local consumer, not a mutable global selection. */
    fun projectPathForRuntime(context: Context, runtime: RuntimeEnvironment, path: String): String {
        val type = runtime.identity.type
        if (path.startsWith("/@agclio-guest/")) {
            if (runtime !is RuntimeEnvironment.IndependentLinux) return path
            val owner = runCatching { RustPublicServices.persistenceHomeIdentity(context, runtime) }.getOrNull() ?: return path
            val prefix = "/@agclio-guest/${runtime.distro.container}/$owner/root"
            return RuntimeProjectPaths.guestPrivateCwd(path, prefix) ?: path
        }
        if (type != RuntimeEnvironmentType.INDEPENDENT_LINUX && type != RuntimeEnvironmentType.TERMUX) return path
        if (runtime is RuntimeEnvironment.IndependentLinux) {
            if (RuntimePrimaryStorage.isGuestPath(path)) return path
            RuntimePrimaryStorage.authorized(context)?.guestPath(path)?.let { return it }
        }

        val root = LocalEnvironmentManager.getProjectsDir(context).absolutePath
        if (type == RuntimeEnvironmentType.TERMUX) {
            return RuntimeProjectPaths.translate(path, root, toGuest = false)
        }
        val canonical = runCatching { File(context.filesDir.canonicalFile, "home/projects").absolutePath }
            .getOrDefault(root)
        return RuntimeProjectPaths.translate(path, root, toGuest = true, canonicalHostRoot = canonical)
    }

    /** Stable logical shared workspace identity, never a host file-service path. */
    fun workspaceIdentityPath(context: Context, raw: String?): String {
        val clean = raw?.removePrefix("file://")?.trim()?.let { if (it == "/") it else it.trimEnd('/') }.orEmpty()
        if (clean.isBlank() || AuthPreferences.isRemoteEndpoint()) return clean
        val root = LocalEnvironmentManager.getProjectsDir(context).absolutePath
        val canonical = File(context.filesDir.canonicalFile, "home/projects").absolutePath
        return RuntimeProjectPaths.identity(clean, root, canonical)
    }

    /** Only the actual local shared mount is canonicalized; foreign/private URI semantics stay intact. */
    fun workspaceIdentityUri(context: Context, raw: String): String {
        val identity = workspaceIdentityPath(context, raw)
        val guest = LinuxEnvironmentManager.GUEST_PROJECTS
        return if (!AuthPreferences.isRemoteEndpoint() && (identity == guest || identity.startsWith("$guest/")) &&
            !identity.split('/').contains("..")) "file://$identity" else raw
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
        val clean = raw?.removePrefix("file://")?.trim()?.let { if (it == "/") it else it.trimEnd('/') }.orEmpty()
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
        policy ?: LinuxExecPolicy.AGCLIO_RT, workspace,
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
        LinuxExecPolicy.AGCLIO_RT, workspace, preference = preference, requirements = requirements)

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
