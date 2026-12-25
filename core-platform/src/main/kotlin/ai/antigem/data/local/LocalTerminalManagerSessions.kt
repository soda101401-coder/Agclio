package ai.antigem.data.local

import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import java.util.Properties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun LocalTerminalManager.getOrCreateOrRestoreSessionsImpl(context: Context): List<LocalPtySession> {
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

private suspend fun LocalTerminalManager.restoreOrCreateSessions(context: Context): List<LocalPtySession> {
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
            withPreparedLinux(
                app, runtime.takeIf { hostedRecords.isEmpty() && _sessions.value.isEmpty() },
                null, null
            ) { prepared ->
                if (_sessions.value.isNotEmpty()) return@withPreparedLinux _sessions.value
                val ids: List<String?> = recovered.orEmpty().ifEmpty {
                    if (hostedRecords.isNotEmpty()) emptyList() else listOf(
                        if (recovered != null && RustTerminalRuntime.persistentAvailable(runtime)) {
                            RustTerminalRuntime.newId()
                        } else null
                    )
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

private suspend fun LocalTerminalManager.probeRemoteTmuxWindows(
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

private suspend fun LocalTerminalManager.createRemoteTmuxWindow(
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

internal fun LocalTerminalManager.createNewSessionImpl(
    context: Context,
    workingDir: String?,
    forceShell: String?,
    initialCommand: String?,
    sessionTitle: String?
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
                RustProcessRuntime.packaged(context)
            ) {
                openHostTerminalNow(
                    context.applicationContext, target, workingDir, persistent = true,
                    title = resolvedTitle
                )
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (_sessions.value.isEmpty()) _restoreStatus.value = failure.message ?: "终端启动未确认"
                android.widget.Toast.makeText(
                    context.applicationContext,
                    failure.message ?: "终端启动未确认", android.widget.Toast.LENGTH_LONG
                ).show()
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

internal fun LocalTerminalManager.closeSessionImpl(id: String) {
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

internal fun LocalTerminalManager.detachForAppExitImpl() {
    _sessions.value.forEach { it.close() }
    _sessions.value = emptyList()
    _activeSessionId.value = null
}

internal fun LocalTerminalManager.closeAllImpl() {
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
