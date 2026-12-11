package ai.antigem.data.local

import ai.antigem.core.platform.R
import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Properties

object LocalTerminalManager {
    private const val TAG = "AntiGemTerminal"
    private const val TMUX_SESSION_NAME = "antigem"

    var lastKnownCols: Int = 60
    var lastKnownRows: Int = 30
    var lastKnownWidthPx: Int = 1200
    var lastKnownHeightPx: Int = 1500

    var currentCursorStyleInt: Int = 2 // 0 = BLOCK, 1 = UNDERLINE, 2 = BAR
    var currentBufferSize: Int = 5000

    fun updatePreferences(cursorStyle: String, bufferSize: Int) {
        currentCursorStyleInt = when (cursorStyle.uppercase()) {
            "UNDERLINE" -> 1
            "BAR" -> 2
            else -> 0
        }
        currentBufferSize = if (bufferSize <= 0 || bufferSize >= 100000) 100000 else bufferSize
        _sessions.value.forEach { session ->
            try {
                session.terminalSession.emulator?.setCursorStyle()
                session.notifyTextChanged()
            } catch (_: Exception) {}
        }
    }

    private val _sessions = MutableStateFlow<List<LocalPtySession>>(emptyList())
    val sessions: StateFlow<List<LocalPtySession>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private val _isSyncingTmux = MutableStateFlow(false)
    val isSyncingTmux: StateFlow<Boolean> = _isSyncingTmux.asStateFlow()

    private val managerScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val hostedCreation = Mutex()
    private val localCreation = Mutex()

    /** Prepare blocking guest work on IO, then hand it to the Main renderer.
     * Store the token before returning from IO so prompt coroutine cancellation
     * cannot strand the lease between dispatcher hops. */
    private suspend fun <T> withPreparedLinux(
        app: Context, runtime: RuntimeEnvironment?, workingDir: String?, command: String?,
        environment: Map<String, String> = emptyMap(), hostTarget: HostTerminalTarget? = null,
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
                            ?: runtime.terminalRequest(cwd, environment))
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
    private val _restoreStatus = MutableStateFlow<String?>(null)
    val restoreStatus: StateFlow<String?> = _restoreStatus.asStateFlow()

    private val hostedPtyKinds = setOf(RuntimeHostKind.ANDROID_PTY, RuntimeHostKind.LINUX_PTY,
        RuntimeHostKind.TERMUX_PTY)

    private suspend fun hostedTarget(runtime: RuntimeEnvironment): HostTerminalTarget? = when (runtime) {
        is RuntimeEnvironment.Termux -> HostTerminalTarget.Termux
        is RuntimeEnvironment.Native -> HostTerminalTarget.Android
        is RuntimeEnvironment.IndependentLinux -> withContext(Dispatchers.IO) {
            val executor = checkNotNull(runtime.executorSelection().executor)
            HostTerminalTarget.Linux(runtime.distro, policy = LinuxExecutorSelector.policy(executor))
        }
        else -> null
    }

    private fun hostedTab(app: Context, record: RuntimeHostSession, restored: Boolean,
        workingDir: String? = null, titleOverride: String? = null): LocalPtySession {
        val distro = LinuxTerminalRuntime.entries.firstOrNull { it.container == record.environment }
        val (target, title) = when (record.kind) {
            RuntimeHostKind.ANDROID_PTY -> HostTerminalTarget.Android to "Android · Shell"
            RuntimeHostKind.TERMUX_PTY -> HostTerminalTarget.Termux to "Termux"
            RuntimeHostKind.LINUX_PTY -> HostTerminalTarget.Linux(
                checkNotNull(distro), policy = when {
                    record.executor.equals("proot", true) -> LinuxExecPolicy.KERNEL_EXEC
                    record.executor.equals("burrow", true) -> LinuxExecPolicy.BURROW
                    else -> LinuxExecPolicy.DEFAULT
                }) to "${distro.title} · ${record.executor}"
            else -> error("Runtime record is not a terminal")
        }
        return LocalPtySession("hosted-${record.requestId}", titleOverride ?: title, app, hostTarget = target,
            initialWorkingDir = workingDir, hostedSession = record,
            restoredHosted = restored, initialRows = record.rows,
            initialCols = record.cols, initialWidthPx = lastKnownWidthPx, initialHeightPx = lastKnownHeightPx)
    }

    /** Discover records only; attach renderers at publication on Main.
     * Concurrent opening or cancellation must not leave unregistered tabs. */
    private suspend fun restoreHosted(app: Context): List<RuntimeHostSession>? {
        if (!RustProcessRuntime.packaged(app)) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                val snapshot = RuntimeHostClient.connect(app)
                snapshot.sessions.filter { it.generation == snapshot.generation && it.phase.active &&
                    it.kind in hostedPtyKinds }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
    }

    private const val PREFS_NAME = "anti_gem_terminal_prefs"
    private const val KEY_LAST_ACTIVE_TMUX_INDEX = "last_active_tmux_window_index"

    private fun saveLastActiveTmuxIndex(context: Context, winIndex: Int) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putInt(KEY_LAST_ACTIVE_TMUX_INDEX, winIndex).apply()
            Log.d(TAG, "[Manager] Persisted last active tmux index: $winIndex")
        } catch (e: Exception) {
            Log.w(TAG, "[Manager] Failed to persist last active tmux index", e)
        }
    }

    private fun getLastActiveTmuxIndex(context: Context): Int? {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_LAST_ACTIVE_TMUX_INDEX)) {
                val idx = prefs.getInt(KEY_LAST_ACTIVE_TMUX_INDEX, -1)
                if (idx >= 0) return idx
            }
        } catch (_: Exception) {
        }
        return null
    }

    suspend fun openDedicatedSession(
        context: Context,
        id: String,
        title: String,
        tmuxSessionName: String,
        workingDirectory: String?,
        command: String,
        localRuntime: RuntimeEnvironment? = null,
        environment: Map<String, String> = emptyMap(),
    ): LocalPtySession {
        val app = context.applicationContext
        require(environment.isEmpty() || localRuntime is RuntimeEnvironment.Owned ||
            (localRuntime is RuntimeEnvironment.Termux && RustProcessRuntime.packaged(app)))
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

    suspend fun getOrCreateOrRestoreSessions(context: Context): List<LocalPtySession> {
        return try {
            restoreOrCreateSessions(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Terminal restore or creation failed", failure)
            if (_sessions.value.isEmpty()) {
                _restoreStatus.value = failure.message?.takeIf { it.isNotBlank() } ?: "终端恢复失败"
            }
            _sessions.value
        }
    }

    private suspend fun restoreOrCreateSessions(context: Context): List<LocalPtySession> {
        Log.d(TAG, "[Manager] getOrCreateOrRestoreSessions called, existing count=${_sessions.value.size}")
        if (_sessions.value.isNotEmpty()) {
            return _sessions.value
        }

        _restoreStatus.value = null
        val hostedQuery = restoreHosted(context.applicationContext)
        val hostedRecords = hostedQuery.orEmpty()
        fun hostedTabs() = hostedRecords.map { hostedTab(context.applicationContext, it, true) }
        val ssh = SshPtyEnvironment.selected(context)
        if (ssh == null) {
            val app = context.applicationContext
            val runtime = RuntimeEnvironments.current(app)
            if (runtime is RuntimeEnvironment.IndependentLinux && !runtime.isInstalled) {
                return withContext(Dispatchers.Main.immediate) {
                    if (_sessions.value.isNotEmpty()) return@withContext _sessions.value
                    if (hostedRecords.isNotEmpty()) {
                        val hosted = hostedTabs()
                        _sessions.value = hosted
                        _activeSessionId.value = hosted.first().id
                    } else {
                        _restoreStatus.value = "${runtime.distro.title} 尚未安装，请先在「设置 > 服务器与运行环境」中安装独立 Linux 环境"
                    }
                    _sessions.value
                }
            }
            // A clean installation can open a terminal without touching any Termux files.
            if (runtime is RuntimeEnvironment.Termux && !runtime.isInstalled) {
                return withContext(Dispatchers.Main.immediate) {
                    if (_sessions.value.isNotEmpty()) return@withContext _sessions.value
                    if (hostedRecords.isNotEmpty()) {
                        val hosted = hostedTabs()
                        _sessions.value = hosted
                        _activeSessionId.value = hosted.first().id
                    } else if (hostedQuery == null) {
                        _restoreStatus.value = "无法确认原终端会话，请重新连接"
                    } else openHostTerminalNow(app, HostTerminalTarget.Android)
                    _sessions.value
                }
            }
            val recovered = withContext(Dispatchers.IO) {
                if (RustProcessRuntime.packaged(app)) {
                    RustTerminalRuntime.pruneRecords(app)
                }
                try {
                    RustTerminalRuntime.discover(runtime)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not discover local persistent terminals", failure)
                    null
                }
            }
            return localCreation.withLock {
                val target = hostedTarget(runtime)
                if (target != null && RustProcessRuntime.packaged(app) && recovered.orEmpty().isEmpty()) {
                    if (_sessions.value.isNotEmpty()) return@withLock _sessions.value
                    if (hostedRecords.isNotEmpty()) {
                        val hosted = withContext(Dispatchers.Main.immediate) { hostedTabs() }
                        _sessions.value = hosted
                        _activeSessionId.value = hosted.first().id
                    } else if (hostedQuery == null) {
                        _restoreStatus.value = "无法确认原终端会话，请重新连接"
                    } else withContext(Dispatchers.Main.immediate) {
                        openHostTerminalNow(app, target, persistent = true)
                    }
                    return@withLock _sessions.value
                }
                withPreparedLinux(app, runtime.takeIf { hostedRecords.isEmpty() && _sessions.value.isEmpty() },
                    null, null) { prepared ->
                if (_sessions.value.isNotEmpty()) return@withPreparedLinux _sessions.value
                val ids: List<String?> = recovered.orEmpty().ifEmpty {
                    if (hostedRecords.isNotEmpty()) emptyList() else listOf(if (recovered != null && RustTerminalRuntime.persistentAvailable(runtime)) {
                        RustTerminalRuntime.newId()
                    } else null)
                }
                val sessions = ids.mapIndexed { index, id ->
                    LocalPtySession(
                        id = id?.let { "session-$it" } ?: "session-1",
                        initialTitle = (index + 1).toString(),
                        context = app,
                        runtime = runtime,
                        runtimeTerminal = true,
                        persistentTerminalId = id,
                        restoringTerminal = id != null && recovered.orEmpty().contains(id),
                        preparedLinux = prepared,
                        initialCols = lastKnownCols,
                        initialRows = lastKnownRows,
                        initialWidthPx = lastKnownWidthPx,
                        initialHeightPx = lastKnownHeightPx
                    )
                }
                val combined = hostedTabs() + sessions
                _sessions.value = combined
                _activeSessionId.value = combined.first().id
                combined
                }
            }
        }

        val (host, port, user, pass) = ssh
        _isSyncingTmux.value = true
        Log.d(TAG, "[Manager] Probing remote tmux windows...")
        val discoveredWindows = try {
            withContext(Dispatchers.IO) {
                probeRemoteTmuxWindows(host, port, user, pass)
            }
        } finally {
            _isSyncingTmux.value = false
        }
        Log.d(TAG, "[Manager] Probing complete, discovered ${discoveredWindows.size} windows")

        return withContext(Dispatchers.Main) {
            if (_sessions.value.isNotEmpty()) return@withContext _sessions.value
            val hosted = hostedTabs()
            if (discoveredWindows.isNotEmpty()) {
                val sortedWindows = discoveredWindows.sortedBy { it.index }
                val restoredList = sortedWindows.map { win ->
                    val winTitle = formatTmuxTitle(win.index, win.name)
                    Log.d(
                        TAG,
                        "[Manager] Restoring session for window ${win.index} (name=${win.name}, title=$winTitle, paneId=${win.paneId})"
                    )
                    LocalPtySession(
                        id = "session-tmux-${win.index}",
                        initialTitle = winTitle,
                        context = context.applicationContext,
                        isSsh = true,
                        sshHost = host,
                        sshPort = port,
                        sshUser = user,
                        sshPass = pass,
                        tmuxWindowIndex = win.index,
                        tmuxSessionName = TMUX_SESSION_NAME,
                        initialWorkingDir = win.path,
                        initialPaneId = win.paneId,
                        initialWindowId = win.windowId,
                        initialCols = lastKnownCols,
                        initialRows = lastKnownRows,
                        initialWidthPx = lastKnownWidthPx,
                        initialHeightPx = lastKnownHeightPx
                    )
                }
                val savedIndex = getLastActiveTmuxIndex(context)
                val matchingSession = if (savedIndex != null) restoredList.find { it.tmuxWindowIndex == savedIndex } else null
                val targetSession = matchingSession ?: restoredList.firstOrNull()

                _sessions.value = hosted + restoredList
                _activeSessionId.value = targetSession?.id ?: hosted.firstOrNull()?.id
                Log.d(
                    TAG,
                    "[Manager] Restored ${restoredList.size} sessions, active=${_activeSessionId.value} (savedIndex=$savedIndex, matched=${matchingSession != null})"
                )
                _sessions.value
            } else {
                if (hosted.isNotEmpty()) {
                    _sessions.value = hosted
                    _activeSessionId.value = hosted.first().id
                    return@withContext hosted
                }
                Log.d(TAG, "[Manager] No remote windows found, creating initial tmux session & window")
                val createdWin = withContext(Dispatchers.IO) {
                    createRemoteTmuxWindow(host, port, user, pass, null)
                }
                val winIndex = createdWin?.index ?: 0
                val winName = createdWin?.name ?: ""
                val winPath = createdWin?.path
                val paneId = createdWin?.paneId
                val winId = createdWin?.windowId
                val winTitle = formatTmuxTitle(winIndex, winName)

                val initialSsh = LocalPtySession(
                    id = "session-tmux-$winIndex",
                    initialTitle = winTitle,
                    context = context.applicationContext,
                    isSsh = true,
                    sshHost = host,
                    sshPort = port,
                    sshUser = user,
                    sshPass = pass,
                    tmuxWindowIndex = winIndex,
                    tmuxSessionName = TMUX_SESSION_NAME,
                    initialWorkingDir = winPath,
                    initialPaneId = paneId,
                    initialWindowId = winId,
                    initialCols = lastKnownCols,
                    initialRows = lastKnownRows,
                    initialWidthPx = lastKnownWidthPx,
                    initialHeightPx = lastKnownHeightPx
                )
                _sessions.value = listOf(initialSsh)
                _activeSessionId.value = initialSsh.id
                listOf(initialSsh)
            }
        }
    }

    private suspend fun probeRemoteTmuxWindows(
        host: String,
        port: Int,
        user: String,
        pass: String
    ): List<TmuxWindowInfo> = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "[Probe] Connecting SSH to $user@$host:$port for window probe...")
            val session = ai.antigem.data.ssh.SshSessionFactory.open(host, port, user, pass, connectTimeoutMs = 4000)

            try {
                val probeCmd = SshPtyEnvironment.SHELL_PATH +
                        "tmux set-option -g base-index 1 2>/dev/null; " +
                        "tmux set-option -g renumber-windows off 2>/dev/null; " +
                        "tmux set-option -g allow-rename on 2>/dev/null; " +
                        "tmux set-option -g set-titles off 2>/dev/null; " +
                        "tmux set-option -g mouse on 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME base-index 1 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME renumber-windows off 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME allow-rename on 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME set-titles off 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME mouse on 2>/dev/null; " +
                        "tmux list-windows -t $TMUX_SESSION_NAME -F \"#{window_index}|#{window_name}|#{pane_current_path}|#{pane_id}|#{window_id}\" 2>/dev/null || echo \"\""
                val channel = session.openChannel("exec") as ChannelExec
                channel.setCommand(probeCmd)
                val input = channel.inputStream
                channel.connect(4000)
                val output = input.bufferedReader().readText()
                channel.disconnect()

                val list = mutableListOf<TmuxWindowInfo>()
                output.lines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        val parts = trimmed.split("|")
                        val idx = parts.getOrNull(0)?.toIntOrNull()
                        if (idx != null) {
                            val name = parts.getOrNull(1) ?: idx.toString()
                            val path = parts.getOrNull(2)
                            val paneId = parts.getOrNull(3)?.trim()?.takeIf { it.startsWith("%") }
                            val winId = parts.getOrNull(4)?.trim()?.takeIf { it.startsWith("@") }
                            list.add(TmuxWindowInfo(index = idx, name = name, path = path, paneId = paneId, windowId = winId))
                        }
                    }
                }
                list.sortBy { it.index }
                return@withContext list
            } finally {
                session.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "[Probe] Error probing tmux windows (may not exist yet)", e)
            return@withContext emptyList()
        }
    }

    private suspend fun createRemoteTmuxWindow(
        host: String,
        port: Int,
        user: String,
        pass: String,
        workingDir: String?
    ): TmuxWindowInfo? = withContext(Dispatchers.IO) {
        try {
            val jsch = JSch()
            val session = jsch.getSession(user, host, port)
            session.setPassword(pass)
            session.setConfig(Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "password,keyboard-interactive,publickey")
                put("ConnectTimeout", "4000")
            })
            session.connect(4000)
            try {
                val dirArg = if (!workingDir.isNullOrBlank()) "-c \"$workingDir\" " else ""
                val cmd = SshPtyEnvironment.SHELL_PATH +
                        "tmux set-option -g base-index 1 2>/dev/null; " +
                        "tmux set-option -g renumber-windows off 2>/dev/null; " +
                        "tmux set-option -g allow-rename on 2>/dev/null; " +
                        "tmux set-option -g set-titles off 2>/dev/null; " +
                        "tmux set-option -g mouse on 2>/dev/null; " +
                        "if ! tmux has-session -t $TMUX_SESSION_NAME 2>/dev/null; then " +
                        "tmux new-session -d -s $TMUX_SESSION_NAME $dirArg-P -F \"#{window_index}|#{window_name}|#{pane_current_path}|#{pane_id}|#{window_id}\"; " +
                        "tmux set-option -t $TMUX_SESSION_NAME base-index 1 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME renumber-windows off 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME allow-rename on 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME set-titles off 2>/dev/null; " +
                        "tmux set-option -t $TMUX_SESSION_NAME mouse on 2>/dev/null; " +
                        "else " +
                        "tmux new-window -d -t $TMUX_SESSION_NAME $dirArg-P -F \"#{window_index}|#{window_name}|#{pane_current_path}|#{pane_id}|#{window_id}\"; " +
                        "fi"
                val channel = session.openChannel("exec") as ChannelExec
                channel.setCommand(cmd)
                val input = channel.inputStream
                channel.connect(4000)
                val output = input.bufferedReader().readText().trim()
                channel.disconnect()
                val validLine = output.lines().lastOrNull { it.contains("|") }
                if (validLine != null) {
                    val parts = validLine.split("|")
                    val idx = parts.getOrNull(0)?.toIntOrNull()
                    if (idx != null) {
                        val name = parts.getOrNull(1) ?: ""
                        val path = parts.getOrNull(2)
                        val paneId = parts.getOrNull(3)?.trim()?.takeIf { it.startsWith("%") }
                        val winId = parts.getOrNull(4)?.trim()?.takeIf { it.startsWith("@") }
                        return@withContext TmuxWindowInfo(index = idx, name = name, path = path, paneId = paneId, windowId = winId)
                    }
                }
                return@withContext null
            } finally {
                session.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "[Manager] Error pre-creating remote tmux window", e)
            return@withContext null
        }
    }

    fun openAndroidTerminal(context: Context) {
        managerScope.launch { openHostTerminalNow(context.applicationContext, HostTerminalTarget.Android) }
    }

    /** Explicit Termux entry, independent of the selected Agent environment. */
    fun openTermuxTerminal(context: Context) {
        managerScope.launch {
            val app = context.applicationContext
            try {
                check(LocalEnvironmentManager.isTermuxInstalled(app)) { "Termux 未安装" }
                openHostTerminalNow(app, HostTerminalTarget.Termux, persistent = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                android.widget.Toast.makeText(app, failure.message ?: "终端启动未确认",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Default entry: choose a compatible executor within the requested distro.
     * Pin the actual choice before launching; never switch to another environment. */
    fun openDefaultLinuxTerminal(context: Context, distro: LinuxTerminalRuntime) =
        openLinuxHostTerminal(context, distro, policy = null, persistent = true)

    /** Independent Linux terminal; no Termux executable or PRoot-Distro state. */
    fun openStandaloneLinuxTerminal(context: Context, distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy? = null) =
        openLinuxHostTerminal(context, distro, policy, persistent = false)

    /** Explicit guest directory entry. The existing service-owned PTY interprets
     * cwd in the selected guest; never resolve an absolute link as a host path. */
    fun openLinuxSystemDirectory(context: Context, distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy, path: String) {
        require(path in LinuxSystemManagement.systemPaths(distro))
        openLinuxHostTerminal(context, distro, policy, persistent = true, workingDir = path)
    }

    /** Explicit persistent session; shares the same environment use lease as Agent stdio. */
    fun openPersistentLinuxTerminal(context: Context, distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy? = null) {
        openLinuxHostTerminal(context, distro, policy, persistent = true)
    }

    private fun openLinuxHostTerminal(context: Context, distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy?, persistent: Boolean, workingDir: String? = null) {
        managerScope.launch {
            val app = context.applicationContext
            try {
                check(LinuxEnvironmentManager.installed(app, distro)) { "Linux 环境未安装" }
                val selectedPolicy = policy ?: withContext(Dispatchers.IO) {
                    val selection = LinuxEnvironmentManager.selectExecutor(app, distro,
                        LinuxEnvironmentManager.executorPreference(app, distro))
                    LinuxExecutorSelector.policy(checkNotNull(selection.executor) { selection.reason })
                }
                check(LinuxEnvironmentManager.canExecute(app, selectedPolicy)) { "当前 Linux 执行器不可用" }
                check(!persistent || RustProcessRuntime.packaged(app)) { "Rust 持久终端运行组件不可用" }
                openHostTerminalNow(app, HostTerminalTarget.Linux(distro, policy = selectedPolicy),
                    workingDir = workingDir, persistent = persistent)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (_sessions.value.isEmpty()) _restoreStatus.value = failure.message ?: "终端启动未确认"
                android.widget.Toast.makeText(app, failure.message ?: "终端启动未确认",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Main-thread session creation, with one immutable host target per tab. */
    private suspend fun openHostTerminalNow(app: Context, target: HostTerminalTarget, workingDir: String? = null,
        persistent: Boolean = target == HostTerminalTarget.Android, title: String? = null) {
        if (persistent && RustProcessRuntime.packaged(app) && (target !is HostTerminalTarget.Linux || target.workspace == null)) {
            hostedCreation.withLock {
                try {
                    val distro = (target as? HostTerminalTarget.Linux)?.distro
                    val policy = (target as? HostTerminalTarget.Linux)?.policy ?: LinuxExecPolicy.DEFAULT
                    val record = withContext(Dispatchers.IO) {
                        val requestId = RuntimeHostClient.startPty(app, distro, policy, workingDir,
                            lastKnownRows, lastKnownCols, termux = target == HostTerminalTarget.Termux)
                        withTimeoutOrNull(10_000) {
                            var found: RuntimeHostSession? = null
                            while (found == null) {
                                found = RuntimeHostClient.inspect(app, requestId)
                                if (found == null) delay(100)
                            }
                            found
                        } ?: throw java.io.IOException("终端启动结果未确认；请重新打开终端查询，不会自动重试")
                    }
                    require(record.kind in hostedPtyKinds) {
                        record.detail ?: "终端启动被拒绝"
                    }
                    val session = hostedTab(app, record, false, workingDir, title)
                    _restoreStatus.value = null
                    _sessions.value = _sessions.value + session
                    _activeSessionId.value = session.id
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if (_sessions.value.isEmpty()) _restoreStatus.value = failure.message ?: "终端启动未确认"
                    android.widget.Toast.makeText(app, failure.message ?: "终端启动未确认",
                        android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val (id, title) = when (target) {
            HostTerminalTarget.Android -> "android-shell" to "Android · Shell"
            HostTerminalTarget.Termux -> "termux-shell" to "Termux"
            is HostTerminalTarget.Linux -> {
                val suffix = when (target.policy) {
                    LinuxExecPolicy.KERNEL_EXEC -> "-proot"
                    LinuxExecPolicy.BURROW -> "-burrow"
                    LinuxExecPolicy.DEFAULT -> ""
                }
                val title = when (target.policy) {
                    LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                    LinuxExecPolicy.BURROW -> "Burrow"
                    LinuxExecPolicy.DEFAULT -> "Crest"
                }
                "standalone-linux-${target.distro.container}$suffix" to
                    "${target.distro.title} · $title"
            }
        }
        localCreation.withLock {
        if (_sessions.value.any { it.id == id && !it.isExited.value }) {
            _activeSessionId.value = id
            return@withLock
        }
        val runtime = if (target is HostTerminalTarget.Linux)
            RuntimeEnvironment.IndependentLinux(app, target.distro, target.policy, target.workspace) else null
        withPreparedLinux(app, runtime, workingDir, null, hostTarget = target) { prepared ->
        if (_sessions.value.any { it.id == id && !it.isExited.value }) {
            _activeSessionId.value = id
            return@withPreparedLinux
        }
        val existing = _sessions.value.firstOrNull { it.id == id }
        val session = LocalPtySession(
            id = id,
            initialTitle = title,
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
        }
        }
    }

    /** Open an explicit local Linux tab without switching the global Agent environment. */
    fun openLinuxTerminal(
        context: Context,
        distro: LinuxTerminalRuntime,
        executor: LinuxExecutor = LinuxExecutor.PROOT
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

    fun createNewSession(
        context: Context,
        workingDir: String? = null,
        forceShell: String? = null,
        initialCommand: String? = null,
        sessionTitle: String? = null
    ) {
        managerScope.launch {
            val ssh = SshPtyEnvironment.selected(context)
            if (ssh == null) {
                val existingIndices = _sessions.value.mapNotNull {
                    it.id.removePrefix("session-").substringBefore("-").toIntOrNull()
                }
                val nextWinIndex = (existingIndices.maxOrNull() ?: _sessions.value.size) + 1
                val resolvedTitle = sessionTitle ?: if (forceShell == "bash") "Bash $nextWinIndex" else "$nextWinIndex"
                Log.d(TAG, "[Manager] Creating local session $nextWinIndex (forceShell=$forceShell, title=$resolvedTitle)")
                val runtime = RuntimeEnvironments.current(context)
                if (runtime is RuntimeEnvironment.Termux && !runtime.isInstalled && forceShell == null && initialCommand == null) {
                    openHostTerminalNow(context.applicationContext, HostTerminalTarget.Android, workingDir)
                    return@launch
                }
                val target = hostedTarget(runtime)
                if (target != null && forceShell == null && initialCommand == null &&
                    RustProcessRuntime.packaged(context)) {
                    openHostTerminalNow(context.applicationContext, target, workingDir, persistent = true,
                        title = resolvedTitle)
                    return@launch
                }
                try {
                    localCreation.withLock {
                    withPreparedLinux(context.applicationContext, runtime, workingDir, initialCommand) { prepared ->
                    val newSession = LocalPtySession(
                    id = "session-$nextWinIndex-${java.util.UUID.randomUUID()}",
                    runtime = runtime,
                    runtimeTerminal = true,
                    initialTitle = resolvedTitle,
                    context = context.applicationContext,
                    isSsh = false,
                    initialWorkingDir = workingDir,
                    forceShell = forceShell,
                    initialCommand = initialCommand,
                    preparedLinux = prepared,
                    initialCols = lastKnownCols,
                    initialRows = lastKnownRows,
                    initialWidthPx = lastKnownWidthPx,
                    initialHeightPx = lastKnownHeightPx
                )
                _sessions.value = _sessions.value + newSession
                _activeSessionId.value = newSession.id
                    }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if (_sessions.value.isEmpty()) _restoreStatus.value = failure.message ?: "终端启动未确认"
                    android.widget.Toast.makeText(context.applicationContext,
                        failure.message ?: "终端启动未确认", android.widget.Toast.LENGTH_LONG).show()
                }
                return@launch
            }

            val (host, port, user, pass) = ssh
            _isSyncingTmux.value = true
            Log.d(TAG, "[Manager] Creating new tmux window on server...")
            val createdWin = try {
                withContext(Dispatchers.IO) {
                    createRemoteTmuxWindow(host, port, user, pass, workingDir)
                }
            } finally {
                _isSyncingTmux.value = false
            }

            val nextWinIndex: Int
            val initialWinName: String
            val initialWinPath: String?
            val initialPaneId: String?

            if (createdWin != null) {
                nextWinIndex = createdWin.index
                initialWinName = createdWin.name
                initialWinPath = createdWin.path ?: workingDir
                initialPaneId = createdWin.paneId
            } else {
                val localIndices = _sessions.value.mapNotNull { it.tmuxWindowIndex }
                nextWinIndex = if (localIndices.isEmpty()) 1 else (localIndices.maxOrNull() ?: 0) + 1
                initialWinName = ""
                initialWinPath = workingDir
                initialPaneId = null
            }

            val winTitle = formatTmuxTitle(nextWinIndex, initialWinName)
            val sessionId = "session-tmux-$nextWinIndex"

            val existing = _sessions.value.find { it.id == sessionId }
            existing?.close()
            val filtered = _sessions.value.filterNot { it.id == sessionId }

            val newSession = LocalPtySession(
                id = sessionId,
                initialTitle = winTitle,
                context = context.applicationContext,
                isSsh = true,
                sshHost = host,
                sshPort = port,
                sshUser = user,
                sshPass = pass,
                tmuxWindowIndex = nextWinIndex,
                tmuxSessionName = TMUX_SESSION_NAME,
                initialWorkingDir = initialWinPath,
                initialPaneId = initialPaneId,
                initialWindowId = createdWin?.windowId,
                initialCols = lastKnownCols,
                initialRows = lastKnownRows,
                initialWidthPx = lastKnownWidthPx,
                initialHeightPx = lastKnownHeightPx
            )
            _sessions.value = filtered + newSession
            _activeSessionId.value = newSession.id
            saveLastActiveTmuxIndex(context, nextWinIndex)
            Log.d(
                TAG,
                "[Manager] Created and activated new tab session ${newSession.id} (winIdx=$nextWinIndex, paneId=$initialPaneId, title=$winTitle)"
            )
        }
    }

    fun selectSession(id: String, context: Context? = null) {
        Log.d(TAG, "[Manager] Selecting session $id (previous=${_activeSessionId.value})")
        _activeSessionId.value = id
        val session = _sessions.value.find { it.id == id }
        val winIdx = session?.tmuxWindowIndex
        val ctx = context ?: session?.context
        if (winIdx != null && ctx != null) {
            saveLastActiveTmuxIndex(ctx, winIdx)
        }
    }

    fun selectPreviousSession(context: Context? = null) {
        val current = _sessions.value
        if (current.size <= 1) return
        val currentIndex = current.indexOfFirst { it.id == _activeSessionId.value }
        if (currentIndex == -1) return
        val prevIndex = if (currentIndex - 1 >= 0) currentIndex - 1 else current.size - 1
        selectSession(current[prevIndex].id, context)
    }

    fun selectNextSession(context: Context? = null) {
        val current = _sessions.value
        if (current.size <= 1) return
        val currentIndex = current.indexOfFirst { it.id == _activeSessionId.value }
        if (currentIndex == -1) return
        val nextIndex = (currentIndex + 1) % current.size
        selectSession(current[nextIndex].id, context)
    }

    fun closeSession(id: String) {
        Log.d(TAG, "[Manager] closeSession requested for $id")
        val current = _sessions.value
        val toClose = current.find { it.id == id }
        if (toClose?.serviceOwned == true && !toClose.isExited.value) {
            managerScope.launch {
                if (toClose.stopHosted()) {
                    toClose.close()
                    _sessions.value = _sessions.value.filterNot { it.id == id }
                    if (_activeSessionId.value == id) _activeSessionId.value = _sessions.value.firstOrNull()?.id
                }
            }
            return
        }
        val remaining = current.filterNot { it.id == id }

        toClose?.close()
        _sessions.value = remaining

        if (_activeSessionId.value == id) {
            val newActive = remaining.firstOrNull()
            _activeSessionId.value = newActive?.id
            Log.d(TAG, "[Manager] Active session switched to ${_activeSessionId.value}")
            val winIdx = newActive?.tmuxWindowIndex
            val ctx = newActive?.context
            if (winIdx != null && ctx != null) {
                saveLastActiveTmuxIndex(ctx, winIdx)
            }
        }

        val persistentId = toClose?.persistentTerminalId
        val runtime = toClose?.runtime as? RuntimeEnvironment.Termux
        if (persistentId != null && runtime != null) {
            managerScope.launch(Dispatchers.IO) {
                withTimeoutOrNull(1_500) {
                    while (toClose.terminalSession.isRunning) delay(25)
                }
                try {
                    RustTerminalRuntime.remove(runtime, persistentId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not remove persistent terminal $persistentId", failure)
                }
            }
        }

        if (toClose != null && toClose.isSsh) {
            val paneId = toClose.assignedPaneId
            val winIdx = toClose.tmuxWindowIndex
            val host = toClose.sshHost
            val port = toClose.sshPort
            val user = toClose.sshUser
            val pass = toClose.sshPass

            // Asynchronously kill remote tmux window/pane without killing grouped session (which unlinks other windows)
            managerScope.launch(Dispatchers.IO) {
                try {
                    Log.d(TAG, "[Manager] Connecting SSH to kill remote target (pane=$paneId, winIdx=$winIdx)...")
                    val jsch = JSch()
                    val session = jsch.getSession(user, host, port)
                    session.setPassword(pass)
                    session.setConfig(Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", "password,keyboard-interactive,publickey")
                        put("ConnectTimeout", "4000")
                    })
                    session.connect(4000)
                    try {
                        val channel = session.openChannel("exec") as ChannelExec
                        val targetCmd = if (!paneId.isNullOrBlank()) "tmux kill-pane -t $paneId 2>/dev/null; " else ""
                        val winCmd = if (winIdx != null) "tmux kill-window -t $TMUX_SESSION_NAME:$winIdx 2>/dev/null; " else ""
                        val cmd = SshPtyEnvironment.SHELL_PATH + targetCmd + winCmd
                        Log.d(TAG, "[Manager] Executing remote kill: $cmd")
                        channel.setCommand(cmd)
                        val input = channel.inputStream
                        channel.connect(4000)
                        input.bufferedReader().readText() // Wait for command execution to complete on remote server
                        channel.disconnect()
                        Log.d(TAG, "[Manager] Remote target killed successfully")
                    } finally {
                        session.disconnect()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "[Manager] Error killing remote target", e)
                }
            }
        }
    }

    fun closeAll() {
        Log.d(TAG, "[Manager] closeAll requested")
        val current = _sessions.value
        val firstSsh = current.firstOrNull { it.isSsh }
        if (firstSsh != null) {
            val host = firstSsh.sshHost
            val port = firstSsh.sshPort
            val user = firstSsh.sshUser
            val pass = firstSsh.sshPass
            val windowIndices = current.mapNotNull { it.tmuxWindowIndex }
            managerScope.launch(Dispatchers.IO) {
                try {
                    val jsch = JSch()
                    val session = jsch.getSession(user, host, port)
                    session.setPassword(pass)
                    session.setConfig(Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", "password,keyboard-interactive,publickey")
                        put("ConnectTimeout", "4000")
                    })
                    session.connect(4000)
                    try {
                        val channel = session.openChannel("exec") as ChannelExec
                        val clientKills =
                            windowIndices.joinToString("; ") { "tmux kill-session -t ${TMUX_SESSION_NAME}_$it 2>/dev/null" }
                        val cmd = SshPtyEnvironment.SHELL_PATH + clientKills
                        Log.d(TAG, "[Manager] Disconnecting client attachments: $cmd")
                        channel.setCommand(cmd)
                        val input = channel.inputStream
                        channel.connect(4000)
                        input.bufferedReader().readText()
                        channel.disconnect()
                    } finally {
                        session.disconnect()
                    }
                } catch (_: Exception) {
                }
            }
        }

        current.forEach { it.close() }
        _sessions.value = emptyList()
        _activeSessionId.value = null
    }
}
