package com.agclio.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Prepare blocking guest work on IO, then hand it to the Main renderer.
 * Store the token before returning from IO so prompt coroutine cancellation
 * cannot strand the lease between dispatcher hops. */
internal suspend fun <T> LocalTerminalManager.withPreparedLinux(
    app: Context,
    runtime: RuntimeEnvironment?,
    workingDir: String?,
    command: String?,
    environment: Map<String, String> = emptyMap(),
    hostTarget: HostTerminalTarget? = null,
    create: (PreparedLinuxPty?) -> T
): T {
    var prepared: PreparedLinuxPty? = null
    try {
        if (runtime is RuntimeEnvironment.IndependentLinux) withContext(Dispatchers.IO) {
            check(RustProcessRuntime.packaged(app)) { "Independent Linux PTY requires Rust supervision" }
            val cwd = if (hostTarget is HostTerminalTarget.Linux) {
                if (hostTarget.workspace == null) "/root" else "/workspace"
            } else workingDir?.let { RuntimeEnvironments.projectPathForRuntime(app, runtime, it) } ?: runtime.homePath
            val lease = LinuxEnvironmentLease.use(app, runtime.distro)
            try {
                val launch = runtime.plan(
                    command?.let { RuntimeLaunchRequest(listOf("/bin/sh", "-c", it), cwd, environment) }
                        ?: runtime.terminalRequest(cwd, environment)
                )
                val executor = checkNotNull(runtime.executorSelection().executor).id
                prepared = PreparedLinuxPty(runtime, cwd, launch, executor, lease)
            } catch (failure: Throwable) {
                lease.close()
                throw failure
            }
        }
        return withContext(Dispatchers.Main.immediate) { create(prepared) }
    } finally {
        prepared?.discard()
    }
}

internal suspend fun LocalTerminalManager.hostedTarget(runtime: RuntimeEnvironment): HostTerminalTarget? = when (runtime) {
    is RuntimeEnvironment.Termux -> HostTerminalTarget.Termux
    is RuntimeEnvironment.Native -> HostTerminalTarget.Android
    is RuntimeEnvironment.IndependentLinux -> withContext(Dispatchers.IO) {
        val executor = checkNotNull(runtime.executorSelection().executor)
        HostTerminalTarget.Linux(runtime.distro, policy = LinuxExecutorSelector.policy(executor))
    }
    else -> null
}

internal fun LocalTerminalManager.hostedTab(
    app: Context,
    record: RuntimeHostSession,
    restored: Boolean,
    workingDir: String? = null,
    titleOverride: String? = null,
    showExitNotice: Boolean = true
): LocalPtySession {
    val distro = LinuxTerminalRuntime.entries.firstOrNull { it.container == record.environment }
    val (target, title) = when (record.kind) {
        RuntimeHostKind.ANDROID_PTY -> HostTerminalTarget.Android to "Android · Shell"
        RuntimeHostKind.TERMUX_PTY -> HostTerminalTarget.Termux to "Termux"
        RuntimeHostKind.LINUX_PTY -> HostTerminalTarget.Linux(
            checkNotNull(distro), policy = when {
                record.executor.equals("agclio_rt", true) || record.executor.equals("agclio-rt", true) -> LinuxExecPolicy.AGCLIO_RT
                record.executor.equals("burrow", true) -> LinuxExecPolicy.BURROW
                record.executor.equals("root", true) -> LinuxExecPolicy.ROOT
                else -> LinuxExecPolicy.DEFAULT
            }
        ) to "${distro.title} · ${record.executor}"
        else -> error("Runtime record is not a terminal")
    }
    return LocalPtySession(
        "hosted-${record.requestId}",
        titleOverride ?: title,
        app,
        hostTarget = target,
        initialWorkingDir = workingDir,
        hostedSession = record,
        restoredHosted = restored,
        showExitNotice = showExitNotice,
        initialRows = record.rows,
        initialCols = record.cols,
        initialWidthPx = lastKnownWidthPx,
        initialHeightPx = lastKnownHeightPx
    )
}

/** Discover records only; attach renderers at publication on Main.
 * Concurrent opening or cancellation must not leave unregistered tabs. */
internal suspend fun LocalTerminalManager.restoreHosted(app: Context): List<RuntimeHostSession>? {
    if (!RustProcessRuntime.packaged(app)) return emptyList()
    return withContext(Dispatchers.IO) {
        try {
            val snapshot = RuntimeHostClient.connect(app)
            snapshot.sessions.filter {
                !it.runOwned && it.generation == snapshot.generation && it.phase.active &&
                    it.kind in hostedPtyKinds && !it.executor.equals("proot", true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

internal suspend fun LocalTerminalManager.openDedicatedSessionImpl(
    context: Context,
    id: String,
    title: String,
    tmuxSessionName: String,
    workingDirectory: String?,
    command: String,
    localRuntime: RuntimeEnvironment?,
    environment: Map<String, String>,
): LocalPtySession {
    val app = context.applicationContext
    require(
        environment.isEmpty() || localRuntime is RuntimeEnvironment.Owned ||
            (localRuntime is RuntimeEnvironment.Termux && RustProcessRuntime.packaged(app))
    )
    val ssh = if (localRuntime == null) SshPtyEnvironment.selected(app) else null
    val runtime = localRuntime ?: if (ssh == null) withContext(Dispatchers.IO) {
        RuntimeEnvironments.current(app)
    } else null
    var created: LocalPtySession? = null
    try {
        return withPreparedLinux(app, runtime, workingDirectory, command, environment) { prepared ->
            LocalPtySession(
                id = id,
                initialTitle = title,
                context = app,
                isSsh = ssh != null,
                sshHost = ssh?.host.orEmpty(),
                sshPort = ssh?.port ?: 22,
                sshUser = ssh?.user.orEmpty(),
                sshPass = ssh?.password.orEmpty(),
                tmuxSessionName = tmuxSessionName,
                initialWorkingDir = workingDirectory,
                initialCommand = command,
                execShellAfterCommand = false,
                runtime = runtime,
                initialEnvironment = environment,
                preparedLinux = prepared,
                initialCols = lastKnownCols,
                initialRows = lastKnownRows,
                initialWidthPx = lastKnownWidthPx,
                initialHeightPx = lastKnownHeightPx
            ).also { created = it }
        }
    } catch (failure: Throwable) {
        // A cancelled caller may never receive a session constructed on Main.
        withContext(NonCancellable + Dispatchers.Main.immediate) { created?.close() }
        throw failure
    }
}

internal fun LocalTerminalManager.openAndroidTerminalImpl(context: Context) {
    managerScope.launch { openHostTerminalNow(context.applicationContext, HostTerminalTarget.Android) }
}

internal fun LocalTerminalManager.openTermuxTerminalImpl(context: Context) {
    managerScope.launch {
        val app = context.applicationContext
        try {
            check(LocalEnvironmentManager.isTermuxInstalled(app)) { "Termux 未安装" }
            openHostTerminalNow(app, HostTerminalTarget.Termux, persistent = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.widget.Toast.makeText(
                app, failure.message ?: "终端启动未确认",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }
}

internal fun LocalTerminalManager.openDefaultLinuxTerminalImpl(
    context: Context,
    distro: LinuxTerminalRuntime
) = openLinuxHostTerminal(context, distro, policy = null, persistent = true)

internal fun LocalTerminalManager.openStandaloneLinuxTerminalImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    policy: LinuxExecPolicy?
) = openLinuxHostTerminal(context, distro, policy, persistent = false)

internal fun LocalTerminalManager.openLinuxSystemDirectoryImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    policy: LinuxExecPolicy,
    path: String
) {
    require(path in LinuxSystemManagement.systemPaths(distro))
    openLinuxHostTerminal(context, distro, policy, persistent = true, workingDir = path)
}

internal fun LocalTerminalManager.openPersistentLinuxTerminalImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    policy: LinuxExecPolicy?
) {
    openLinuxHostTerminal(context, distro, policy, persistent = true)
}

private fun LocalTerminalManager.openLinuxHostTerminal(
    context: Context,
    distro: LinuxTerminalRuntime,
    policy: LinuxExecPolicy?,
    persistent: Boolean,
    workingDir: String? = null
) {
    managerScope.launch {
        val app = context.applicationContext
        try {
            check(LinuxEnvironmentManager.installed(app, distro)) { "Linux 环境未安装" }
            val selectedPolicy = policy ?: withContext(Dispatchers.IO) {
                val selection = LinuxEnvironmentManager.selectExecutor(
                    app, distro,
                    LinuxEnvironmentManager.executorPreference(app, distro)
                )
                LinuxExecutorSelector.policy(checkNotNull(selection.executor) { selection.reason })
            }
            if (policy != null) {
                check(LinuxEnvironmentManager.canExecute(app, policy)) { "当前 Linux 执行器不可用" }
            }
            check(!persistent || RustProcessRuntime.packaged(app)) { "Rust 持久终端运行组件不可用" }
            openHostTerminalNow(
                app, HostTerminalTarget.Linux(distro, policy = selectedPolicy),
                workingDir = workingDir, persistent = persistent
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val msg = failure.message ?: "终端启动未确认"
            if (_sessions.value.isEmpty()) _restoreStatus.value = msg
            else com.agclio.data.remote.DataUiBridge.showToast(msg, true, false)
        }
    }
}

/** Main-thread session creation, with one immutable host target per tab. */
internal suspend fun LocalTerminalManager.openHostTerminalNow(
    app: Context,
    target: HostTerminalTarget,
    workingDir: String? = null,
    persistent: Boolean = target == HostTerminalTarget.Android,
    title: String? = null,
    newTab: Boolean = false
): LocalPtySession? {
    if (persistent && RustProcessRuntime.packaged(app) && (target !is HostTerminalTarget.Linux || target.workspace == null)) {
        return hostedCreation.withLock {
            try {
                val distro = (target as? HostTerminalTarget.Linux)?.distro
                val policy = (target as? HostTerminalTarget.Linux)?.policy ?: LinuxExecPolicy.DEFAULT
                val record = withContext(Dispatchers.IO) {
                    val (generation, requestId) = RuntimeHostClient.startPty(
                        app, distro, policy, workingDir,
                        lastKnownRows, lastKnownCols, termux = target == HostTerminalTarget.Termux
                    )
                    RuntimeHostClient.awaitPtySession(app, generation, requestId, 10_000) {
                        it.phase == RuntimeHostPhase.RUNNING || !it.phase.active
                    } ?: throw java.io.IOException("终端启动结果未确认；请重新打开终端查询，不会自动重试")
                }
                require(record.kind in hostedPtyKinds && record.phase == RuntimeHostPhase.RUNNING) {
                    record.detail ?: "终端启动被拒绝"
                }
                val session = hostedTab(app, record, false, workingDir, title)
                _restoreStatus.value = null
                _sessions.value = _sessions.value + session
                _activeSessionId.value = session.id
                session
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (newTab) throw failure
                val msg = failure.message ?: "终端启动未确认"
                if (_sessions.value.isEmpty()) _restoreStatus.value = msg
                else com.agclio.data.remote.DataUiBridge.showToast(msg, true, false)
                null
            }
        }
    }
    val (baseId, defaultTitle) = when (target) {
        HostTerminalTarget.Android -> "android-shell" to "Android · Shell"
        HostTerminalTarget.Termux -> "termux-shell" to "Termux"
        is HostTerminalTarget.Linux -> {
            val suffix = when (target.policy) {
                LinuxExecPolicy.AGCLIO_RT -> "-agclio-rt"
                LinuxExecPolicy.BURROW -> "-burrow"
                LinuxExecPolicy.ROOT -> "-root"
                LinuxExecPolicy.DEFAULT -> ""
            }
            val title = when (target.policy) {
                LinuxExecPolicy.AGCLIO_RT -> "Agclio-RT"
                LinuxExecPolicy.BURROW -> "Burrow"
                LinuxExecPolicy.ROOT -> "Root"
                LinuxExecPolicy.DEFAULT -> "Crest"
            }
            "standalone-linux-${target.distro.container}$suffix" to
                "${target.distro.title} · $title"
        }
    }
    val id = if (newTab) "$baseId-${java.util.UUID.randomUUID()}" else baseId
    return localCreation.withLock {
        val live = _sessions.value.firstOrNull { it.id == id && !it.isExited.value }
        if (live != null) {
            _activeSessionId.value = id
            return@withLock live
        }
        val runtime = if (target is HostTerminalTarget.Linux)
            RuntimeEnvironment.IndependentLinux(app, target.distro, target.policy, target.workspace) else null
        withPreparedLinux(app, runtime, workingDir, null, hostTarget = target) { prepared ->
            val already = _sessions.value.firstOrNull { it.id == id && !it.isExited.value }
            if (already != null) {
                _activeSessionId.value = id
                return@withPreparedLinux already
            }
            val existing = _sessions.value.firstOrNull { it.id == id }
            val session = LocalPtySession(
                id = id,
                initialTitle = title ?: defaultTitle,
                context = app,
                runtime = runtime,
                hostTarget = target,
                initialWorkingDir = workingDir,
                preparedLinux = prepared,
                initialCols = lastKnownCols,
                initialRows = lastKnownRows,
                initialWidthPx = lastKnownWidthPx,
                initialHeightPx = lastKnownHeightPx
            )
            existing?.close()
            _sessions.value = _sessions.value.filterNot { it.id == id } + session
            _activeSessionId.value = id
            session
        }
    }
}

internal fun LocalTerminalManager.openLinuxTerminalImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    executor: LinuxExecutor
) {
    managerScope.launch {
        val app = context.applicationContext
        if (SshPtyEnvironment.selected(app) != null || !LocalEnvironmentManager.isTermuxInstalled(app)) return@launch
        if (!android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a")) return@launch
        if (!distro.legacyInstalled(app) || !LinuxTerminalRuntime.isLegacyExecutorAvailable(app, executor)) return@launch
        val id = "linux-terminal-${distro.container}-${executor.id}"
        val crest = distro.crestExecutable(app)
        val existing = _sessions.value.firstOrNull { it.id == id }
        if (existing != null && !existing.isExited.value) {
            _activeSessionId.value = id
            return@launch
        }
        existing?.close()
        val session = LocalPtySession(
            id = id,
            initialTitle = "${distro.title} · ${executor.title} (旧环境)",
            context = app,
            runtime = RuntimeEnvironments.appRuntime(app),
            initialCommand = distro.launchCommand(executor, crest.absolutePath),
            execShellAfterCommand = false,
            forceShell = "bash",
            initialCols = lastKnownCols,
            initialRows = lastKnownRows,
            initialWidthPx = lastKnownWidthPx,
            initialHeightPx = lastKnownHeightPx
        )
        _sessions.value = _sessions.value.filterNot { it.id == id } + session
        _activeSessionId.value = id
    }
}
