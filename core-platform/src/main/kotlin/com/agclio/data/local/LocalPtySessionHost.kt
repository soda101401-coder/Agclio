package com.agclio.data.local

import com.agclio.data.local.LocalPtySession.HostAction
import android.util.Log
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal fun LocalPtySession.createTerminalSessionImpl(
    initialWorkingDir: String?,
    initialPaneId: String?,
    restoringTerminal: Boolean,
    initialEnvironment: Map<String, String>,
    preparedLinux: PreparedLinuxPty?,
): TerminalSession {
    require(initialEnvironment.isEmpty() || (!isSsh && (this.runtime is RuntimeEnvironment.Owned ||
        (this.runtime is RuntimeEnvironment.Termux && executionId != null && persistentTerminalId == null)))) {
        "Dedicated environment overrides require a supervised local runtime"
    }
    require(initialEnvironment.all { (name, value) ->
        name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '\u0000' !in value
    }) { "Invalid dedicated terminal environment" }
    Log.d(
        TAG,
        "[$id] Initializing session: name=$name, isSsh=$isSsh, winIdx=$tmuxWindowIndex, paneId=$initialPaneId, dir=$workingDirectory"
    )
    if (externalEmulator) {
        require(!isSsh)
        return com.termux.terminal.ExternalTerminalSession.create(
            context.filesDir.absolutePath, ptyCols, ptyRows, ptyWidthPx / ptyCols,
            ptyHeightPx / ptyRows, LocalTerminalManager.currentBufferSize, this,
            object : com.termux.terminal.TerminalOutput() {
                override fun write(data: ByteArray, offset: Int, count: Int) {
                    if (!suppressHostReplies) writeBytes(data, offset, count)
                }
                override fun titleChanged(oldTitle: String?, newTitle: String?) {
                    if (!newTitle.isNullOrBlank()) _title.value = newTitle
                }
                override fun onCopyTextToClipboard(text: String?) {
                    if (!suppressHostReplies && text != null) copyHostedText(text)
                }
                override fun onPasteTextFromClipboard() {
                    if (!suppressHostReplies) pasteHostedText()
                }
                override fun onBell() {}
                override fun onColorsChanged() { notifyTextChanged() }
            })
    } else if (isSsh) {
        val safeCwd = context.filesDir.absolutePath
        val dummyBinary = when {
            File("/system/bin/cat").exists() -> "/system/bin/cat"
            File("/system/bin/sh").exists() -> "/system/bin/sh"
            else -> "/system/bin/sh"
        }
        val dummyArgs = emptyArray<String>()

        val session = TerminalSession(
            dummyBinary,
            safeCwd,
            dummyArgs,
            arrayOf("TERM=xterm-256color"),
            LocalTerminalManager.currentBufferSize,
            this
        )

        hookEmulatorForSsh(session)
        // connectSsh() is started by the init block at the end of the class, once every property is set
        return session
    } else {
        val safeCols = if (ptyCols > 0) ptyCols else if (LocalTerminalManager.lastKnownCols > 0) LocalTerminalManager.lastKnownCols else 80
        val safeRows = if (ptyRows > 0) ptyRows else if (LocalTerminalManager.lastKnownRows > 0) LocalTerminalManager.lastKnownRows else 24

        val activeRuntime = checkNotNull(this.runtime)
        val linux = activeRuntime as? RuntimeEnvironment.IndependentLinux
        if (linux != null) {
            require(executionId != null) { "Independent Linux PTY requires Rust supervision" }
            environmentLease = preparedLinux?.claim(activeRuntime, workingDirectory)
                ?: LinuxEnvironmentLease.use(context, linux.distro)
        } else if (executionId != null &&
            (activeRuntime is RuntimeEnvironment.Native || activeRuntime is RuntimeEnvironment.Termux)) {
            // Admission is shared even for the tmux client. Its detached
            // server is NOT covered by the client's cleanup receipt.
            environmentLease = LinuxEnvironmentLease.useTermux(context)
        }
        try {
            val baseLaunch = preparedLinux?.launch ?: when (activeRuntime) {
                is RuntimeEnvironment.Native -> activeRuntime.plan(RuntimeLaunchRequest(
                    initialCommand?.let { listOf("/system/bin/sh", "-c", it) } ?: listOf("/system/bin/sh", "-i"),
                    workingDirectory, initialEnvironment))
                is RuntimeEnvironment.IndependentLinux -> activeRuntime.plan(
                    initialCommand?.let { RuntimeLaunchRequest(listOf("/bin/sh", "-c", it), workingDirectory, initialEnvironment) }
                        ?: activeRuntime.terminalRequest(workingDirectory, initialEnvironment))
                else -> activeRuntime.ptyLaunch(
                    workingDirectory.takeIf { initialWorkingDir != null }, initialCommand, execShellAfterCommand, forceShell, safeCols, safeRows,
                    environmentOverrides = initialEnvironment, usePreferredShell = !restoringTerminal
                )
            }
            val launch = executionId?.let {
                if (activeRuntime is RuntimeEnvironment.Owned) RustTerminalRuntime.launchOwned(context, baseLaunch, it, environmentLease?.supervisorUseLock())
                else RustTerminalRuntime.launch(activeRuntime as RuntimeEnvironment.Termux, baseLaunch, it,
                    persistentTerminalId, restoringTerminal,
                    environmentLease?.takeIf { persistentTerminalId == null }?.supervisorUseLock())
            } ?: baseLaunch
            if (persistentTerminalId == null) environmentLease?.arm("pty", checkNotNull(executionId),
                if (activeRuntime is RuntimeEnvironment.Native) "android" else if (linux == null) "termux"
                else preparedLinux?.executor ?: linux.executorSelection().executor?.id ?: "unknown")
            val session = TerminalSession(
                launch.executable,
                launch.cwd,
                launch.args,
                launch.environment,
                LocalTerminalManager.currentBufferSize,
                this
            )
            try {
                session.updateSize(safeCols, safeRows, 0, 0)
            } catch (_: Exception) {
                // A failed native startup has uncertain ownership; keep ticket.
            }
            return session
        } catch (failure: Exception) {
            environmentLease?.close()
            environmentLease = null
            throw failure
        }
    }
}

private fun LocalPtySession.copyHostedText(text: String) = onCopyTextToClipboard(terminalSession, text)
private fun LocalPtySession.pasteHostedText() = onPasteTextFromClipboard(terminalSession)

internal fun LocalPtySession.queueHost(action: HostAction): Boolean {
    val accepted = hostAttached && hostActions.trySend(action).isSuccess
    if (!accepted) _hostStatus.value = "终端输入未发送：连接未确认或队列已满"
    return accepted
}

/** Coalesce adjacent input without changing byte order or crossing resize operations.
 * A failed or unconfirmed write is never automatically replayed. */
private suspend fun LocalPtySession.drainHostActions(send: suspend (HostAction) -> Unit) {
    var pending: HostAction? = null
    while (true) {
        val first = pending ?: hostActions.receiveCatching().getOrNull() ?: break
        pending = null
        val action = if (first is HostAction.Input && first.receipt == null) {
            var size = first.bytes.size
            var bytes: java.io.ByteArrayOutputStream? = null
            while (size < RuntimeHostProtocol.MAX_PTY_INPUT) {
                val next = hostActions.tryReceive().getOrNull() ?: break
                if (next !is HostAction.Input || next.receipt != null || size + next.bytes.size > RuntimeHostProtocol.MAX_PTY_INPUT) {
                    pending = next
                    break
                }
                val batch = bytes ?: java.io.ByteArrayOutputStream(RuntimeHostProtocol.MAX_PTY_INPUT).also {
                    it.write(first.bytes)
                    bytes = it
                }
                batch.write(next.bytes)
                size += next.bytes.size
            }
            bytes?.let { HostAction.Input(it.toByteArray()) } ?: first
        } else first
        if ((action as? HostAction.Input)?.receipt?.isCancelled == true) continue
        if (!hostAttached) {
            (action as? HostAction.Input)?.receipt?.complete(false)
            _hostStatus.value = "连接断开，未发送的终端输入已丢弃"
            continue
        }
        try {
            send(action)
            (action as? HostAction.Input)?.receipt?.complete(true)
        } catch (cancelled: CancellationException) {
            (action as? HostAction.Input)?.receipt?.complete(false)
            throw cancelled
        } catch (_: Exception) {
            (action as? HostAction.Input)?.receipt?.complete(false)
            // Do not submit the trailing bytes of a command after an
            // unconfirmed write; require a fresh user input instead.
            (pending as? HostAction.Input)?.receipt?.complete(false)
            pending = null
            while (true) {
                val dropped = hostActions.tryReceive().getOrNull() ?: break
                (dropped as? HostAction.Input)?.receipt?.complete(false)
            }
            _hostStatus.value = "终端操作未确认，剩余输入已丢弃，请检查当前命令"
        }
    }
}

/** The read cursor is acknowledged only after the main-thread emulator consumes the bytes.
 * Reads may reconnect; writes are never resent after an uncertain result. */
internal fun LocalPtySession.attachHosted(session: RuntimeHostSession) {
    _hostStatus.value = "正在连接原生终端"
    sessionScope.launch {
        drainHostActions { action ->
            when (action) {
                is HostAction.Input -> RuntimeHostClient.writePty(context, session, action.bytes)
                is HostAction.Resize -> RuntimeHostClient.resizePty(context, session, action.rows, action.cols)
            }
        }
    }
    sessionScope.launch {
        var offset = 0L
        var replayUntil: Long? = if (restoredHosted) null else 0L
        while (isActive) {
            try {
                val result = RuntimeHostClient.readPty(context, session, offset)
                val phaseName = result.getString("sessionPhase")
                val obsGeneration: String
                val obsRequestId: String
                val obsPhase: RuntimeHostPhase
                val obsExecutionId: String?
                val obsExitCode: Int?
                val obsDetail: String?
                val obsRows: Int
                val obsCols: Int
                if (phaseName != null) {
                    obsGeneration = checkNotNull(result.getString("sessionGeneration"))
                    obsRequestId = checkNotNull(result.getString("sessionRequestId"))
                    obsPhase = RuntimeHostPhase.valueOf(phaseName)
                    obsExecutionId = result.getString("sessionExecutionId")
                    obsExitCode = if (result.containsKey("sessionExitCode")) result.getInt("sessionExitCode") else null
                    obsDetail = result.getString("sessionDetail")
                    obsRows = result.getInt("sessionRows", ptyRows)
                    obsCols = result.getInt("sessionCols", ptyCols)
                } else {
                    val observed = checkNotNull(result.getSerializable("session", RuntimeHostSession::class.java))
                    obsGeneration = observed.generation
                    obsRequestId = observed.requestId
                    obsPhase = observed.phase
                    obsExecutionId = observed.executionId
                    obsExitCode = observed.exitCode
                    obsDetail = observed.detail
                    obsRows = observed.rows
                    obsCols = observed.cols
                }
                check(obsGeneration == session.generation && obsRequestId == session.requestId)
                val bytes = checkNotNull(result.getByteArray("bytes"))
                val next = result.getLong("next")
                val end = result.getLong("end")
                val gap = result.getBoolean("gap")
                if (replayUntil == null) replayUntil = end
                val wasAttached = hostAttached
                executionId = obsExecutionId ?: executionId
                hostAttached = obsPhase == RuntimeHostPhase.RUNNING
                if (gap || bytes.isNotEmpty() || wasAttached != hostAttached ||
                    suppressHostReplies && next >= checkNotNull(replayUntil) || !obsPhase.active) withContext(Dispatchers.Main.immediate) {
                    if (gap) {
                        terminalSession.emulator?.reset()
                        historyMissing = true
                        suppressHostReplies = true
                        _hostStatus.value = "部分历史已截断，终端画面未完整恢复；请在程序中重绘"
                    }
                    if (bytes.isNotEmpty()) {
                        observeOutputBytes(bytes, 0, bytes.size)
                        terminalSession.emulator?.append(bytes, bytes.size)
                        if (!gap && (obsPhase.active || next != end)) {
                            scheduleTextChanged()
                        }
                    }
                    if (gap) {
                        flushPendingTextChanged()
                    }
                    if (next >= checkNotNull(replayUntil)) suppressHostReplies = false
                    if (!wasAttached && hostAttached && !historyMissing) _hostStatus.value = null
                    if (!obsPhase.active && next == end) {
                        flushPendingTextChanged()
                        hostAttached = false
                        _exitCode.value = obsExitCode
                        _hostStatus.value = obsDetail ?: obsPhase.name
                        notifySessionClosed(if (obsPhase == RuntimeHostPhase.EXITED) null
                            else obsDetail ?: "终端状态：${obsPhase.name}")
                    }
                }
                offset = next
                if (!wasAttached && hostAttached &&
                    (obsRows != ptyRows || obsCols != ptyCols))
                    queueHost(HostAction.Resize(ptyRows, ptyCols))
                if (!obsPhase.active && next == end) break
                // Server-side PTY_READ long-polls up to 1.5s and wakes immediately on output.
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                hostAttached = false
                _hostStatus.value = "终端连接中断，正在重新连接"
                val current = runCatching { RuntimeHostClient.connect(context) }.getOrNull()
                if (current != null && current.generation != session.generation) {
                    withContext(Dispatchers.Main.immediate) {
                        _hostStatus.value = "运行服务已更换，原终端状态无法继续恢复"
                        notifySessionClosed("原运行服务已停止或重启；不会自动创建新进程")
                    }
                    break
                }
                if (current != null) {
                    val observed = runCatching { RuntimeHostClient.inspect(context, session.requestId) }.getOrNull()
                    if (observed != null && !observed.phase.active) {
                        withContext(Dispatchers.Main.immediate) {
                            _exitCode.value = observed.exitCode
                            _hostStatus.value = "终端已结束，历史不可用"
                            notifySessionClosed(observed.detail)
                        }
                        break
                    }
                }
                delay(500)
            }
        }
        hostActions.close()
    }
}

/** Attach an already owned protocol terminal without a JNI process.
 * The provider owns its lifecycle; closing the renderer detaches only. */
internal fun LocalPtySession.attachExternal(transport: ExternalPtyTransport) {
    sessionScope.launch {
        drainHostActions { action ->
            when (action) {
                is HostAction.Input -> transport.write(action.bytes)
                is HostAction.Resize -> transport.resize(action.rows, action.cols)
            }
        }
    }
    sessionScope.launch {
        _hostStatus.value = "正在连接原生终端"
        try {
            transport.attach { event ->
                withContext(Dispatchers.Main.immediate) {
                    when (event) {
                        is ExternalPtyEvent.Output -> {
                            observeOutputBytes(event.bytes, 0, event.bytes.size)
                            terminalSession.emulator?.append(event.bytes, event.bytes.size)
                            scheduleTextChanged()
                        }
                        is ExternalPtyEvent.Ready -> {
                            suppressHostReplies = false
                            hostAttached = true
                            _hostStatus.value = if (event.historyTruncated) "历史仅保留服务端可用部分" else null
                            queueHost(HostAction.Resize(ptyRows, ptyCols))
                        }
                        is ExternalPtyEvent.Exited -> {
                            flushPendingTextChanged()
                            hostAttached = false
                            suppressHostReplies = true
                            _exitCode.value = event.code
                            _hostStatus.value = "原生终端已退出"
                            notifySessionClosed()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            _hostStatus.value = "终端连接或状态未确认"
        } finally {
            hostAttached = false
            suppressHostReplies = true
            hostActions.close()
            if (!_isExited.value) _hostStatus.value = "连接已断开 · 重新打开终端以连接"
        }
    }
}

internal suspend fun LocalPtySession.stopHostedImpl(): Boolean {
    val session = hostedSession ?: return false
    return withContext(Dispatchers.IO) {
        try {
            RuntimeHostClient.stopPty(context, session)
            val terminal = RuntimeHostClient.awaitPtySession(context, session.generation, session.requestId, 15_000) { !it.phase.active }
            val confirmed = terminal.confirmedTerminalStop()
            if (!confirmed) _hostStatus.value = "停止结果未确认，请重新连接后核对状态"
            confirmed
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            _hostStatus.value = "停止请求未确认，请重新连接后核对状态"
            false
        }
    }
}
