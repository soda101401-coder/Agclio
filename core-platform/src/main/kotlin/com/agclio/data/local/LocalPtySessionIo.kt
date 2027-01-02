package com.agclio.data.local

import com.agclio.core.platform.R
import com.agclio.data.local.LocalPtySession.HostAction
import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun LocalPtySession.sendRawToSshImpl(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
    if (count <= 0 || _isExited.value) return
    val copy = bytes.copyOfRange(offset, offset + count)
    sessionScope.launch(Dispatchers.IO) {
        try { writeSshBytes(copy, exact = false) }
        catch (e: Exception) { Log.e(TAG, "[$id] SSH write error", e) }
    }
    scheduleDebouncedInfoUpdate(if (copy.any { it == 0x0A.toByte() || it == 0x0D.toByte() }) 200 else 800)
}

/** A transport write receipt is not a shell command completion receipt. */
internal fun LocalPtySession.writeSshBytes(bytes: ByteArray, exact: Boolean): Boolean =
    synchronized(sshWriteLock) {
        val stream = sshOut ?: return@synchronized false
        if (_isExited.value || sshChannel?.isConnected != true) return@synchronized false
        if (tmuxParser.isControlModeActive) {
            val target = if (exact) {
                if (confirmedTmuxServer == null) return@synchronized false
                assignedPaneId?.takeIf { it.matches(Regex("%[0-9]+")) } ?: return@synchronized false
            } else assignedPaneId ?: (tmuxWindowIndex?.let { "$tmuxSessionName:$it" } ?: "")
            val hex = TmuxControlParser.encodeToHex(bytes)
            val cmd = if (target.isNotEmpty()) "send-keys -t $target -H $hex\n" else "send-keys -H $hex\n"
            stream.write(cmd.toByteArray(Charsets.UTF_8))
        } else {
            if (exact && initialServerIdentity != null) return@synchronized false
            stream.write(bytes)
        }
        stream.flush()
        true
    }

internal suspend fun LocalPtySession.writeToolInput(bytes: ByteArray): Boolean {
    if (isExited.value || bytes.isEmpty()) return false
    if (externalEmulator) {
        if (bytes.size > RuntimeHostProtocol.MAX_PTY_INPUT) return false
        val receipt = kotlinx.coroutines.CompletableDeferred<Boolean>()
        if (!queueHost(HostAction.Input(bytes, receipt))) return false
        return try { kotlinx.coroutines.withTimeoutOrNull(20_000) { receipt.await() } == true }
        finally { if (!receipt.isCompleted) receipt.cancel() }
    }
    if (isSsh) return withContext(Dispatchers.IO) { writeSshBytes(bytes, exact = true) }
    if (!terminalSession.isRunning || terminalSession.pid <= 0) return false
    terminalSession.write(bytes, 0, bytes.size)
    return true // accepted by the local PTY input API, not proof command completed
}

internal fun LocalPtySession.hookEmulatorForSsh(session: TerminalSession) {
    try {
        if (session.emulator == null) {
            session.initializeEmulator(ptyCols, ptyRows, 0, 0)
        }
        val emulator = session.emulator ?: return
        try {
            emulator.screen?.clearTranscript()
            emulator.reset()
        } catch (_: Exception) {
        }

        try {
            val handlerField = session.javaClass.getDeclaredField("mMainThreadHandler")
            handlerField.isAccessible = true
            val handler = handlerField.get(session) as? android.os.Handler
            if (handler != null) {
                handler.removeCallbacksAndMessages(null)
                val callbackField = android.os.Handler::class.java.getDeclaredField("mCallback")
                callbackField.isAccessible = true
                callbackField.set(handler, android.os.Handler.Callback { true })
            }
        } catch (e: Exception) {
            Log.w(TAG, "[$id] Failed to hook mMainThreadHandler", e)
        }

        val sessionField = emulator.javaClass.getDeclaredField("mSession")
        sessionField.isAccessible = true
        val sshOutput = object : com.termux.terminal.TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                if (!tmuxParser.isControlModeActive) {
                    sendRawToSsh(data, offset, count)
                } else {
                    val preview =
                        String(data.copyOfRange(offset, offset + count), Charsets.ISO_8859_1).replace("\n", "\\n")
                            .replace("\r", "\\r")
                    val isMouseSequence = count >= 3 && data[offset] == 0x1B.toByte() && data[offset + 1] == '['.code.toByte() &&
                            (data[offset + 2] == '<'.code.toByte() || data[offset + 2] == 'M'.code.toByte())
                    val isDaReply = (data.any { it == 'c'.code.toByte() } && preview.contains("64;1;2")) ||
                            (preview.startsWith("\u001b[?") || preview.startsWith("\u001b[>"))
                    if (isMouseSequence || (!isDaReply && !preview.endsWith("c") && !preview.endsWith("R"))) {
                        sendRawToSsh(data, offset, count)
                    }
                }
            }

            override fun titleChanged(p0: String?, p1: String?) {
                session.titleChanged(p0, p1)
            }

            override fun onCopyTextToClipboard(p0: String?) {
                session.onCopyTextToClipboard(p0)
            }

            override fun onPasteTextFromClipboard() {
                session.onPasteTextFromClipboard()
            }

            override fun onBell() {
                session.onBell()
            }

            override fun onColorsChanged() {
                session.onColorsChanged()
            }
        }
        sessionField.set(emulator, sshOutput)
        Log.d(TAG, "[$id] Successfully hooked emulator mSession for SSH output redirection")
    } catch (e: Exception) {
        Log.e(TAG, "[$id] Failed to hook emulator for SSH output redirection", e)
    }
}

internal suspend fun LocalPtySession.connectSsh() = withContext(Dispatchers.IO) {
    try {
        val winIdx = tmuxWindowIndex ?: 1
        val exactTarget = terminalTmuxTarget(assignedWindowId, assignedPaneId)?.id
        val targetArgument = exactTarget ?: "$tmuxSessionName:\$targetWin"
        Log.d(TAG, "[$id] Starting SSH connection to $sshUser@$sshHost:$sshPort (winIdx=$winIdx)...")
        if (sshHost.isBlank() || sshUser.isBlank()) {
            notifySessionClosed(
                if (AuthPreferences.currentRemoteMode) "SSH 未配置。打开「设置 → 服务器」，填写 SSH 主机、用户和密码或密钥。"
                else "SSH 未配置。打开「设置 → 终端」，填写 SSH 主机和用户。"
            )
            return@withContext
        }
        val session = com.agclio.data.ssh.SshSessionFactory.open(sshHost, sshPort, sshUser, sshPass, connectTimeoutMs = 10000, keepAliveMs = 20000)
        jschSession = session
        Log.d(TAG, "[$id] SSH transport connected successfully")

        val tmuxCmd = if (rawSsh) SshPtyEnvironment.SHELL_PATH + "exec \${SHELL:-sh}" else SshPtyEnvironment.SHELL_PATH +
                "stty -echo 2>/dev/null; " +
                "if command -v tmux >/dev/null 2>&1; then " +
                "tmux start-server 2>/dev/null; " +
                "tmux set-option -g base-index 1 2>/dev/null; " +
                "tmux set-window-option -g pane-base-index 1 2>/dev/null; " +
                "tmux set-option -g renumber-windows off 2>/dev/null; " +
                "tmux set-option -g allow-rename on 2>/dev/null; " +
                "tmux set-option -g set-titles off 2>/dev/null; " +
                "tmux set-option -g window-size latest 2>/dev/null; " +
                "tmux set-window-option -g window-size latest 2>/dev/null; " +
                "tmux set-option -g mouse on 2>/dev/null; " +
                "if ! tmux has-session -t $tmuxSessionName 2>/dev/null; then " +
                "tmux new-session -d -s $tmuxSessionName 2>/dev/null; " +
                "tmux set-option -t $tmuxSessionName base-index 1 2>/dev/null; " +
                "tmux set-option -t $tmuxSessionName renumber-windows off 2>/dev/null; " +
                "tmux set-option -t $tmuxSessionName window-size latest 2>/dev/null; " +
                "tmux set-window-option -t $tmuxSessionName window-size latest 2>/dev/null; " +
                "tmux set-option -t $tmuxSessionName mouse on 2>/dev/null; " +
                "fi; " +
                (if (exactTarget != null) "targetWin='$exactTarget'; " else "targetWin=\$(if [ -n \"$winIdx\" ] && tmux list-windows -t $tmuxSessionName -F \"#{window_index}\" 2>/dev/null | grep -qx \"$winIdx\"; then echo \"$winIdx\"; else tmux list-windows -t $tmuxSessionName -F \"#{window_index}\" 2>/dev/null | head -n 1; fi); ") +
                "tmux -CC new-session -A -t $tmuxSessionName -s ${tmuxSessionName}_$winIdx \\; select-window -t $targetArgument \\; display-message -p -t $targetArgument \"AGCLIO_INFO:#{window_index}|#{window_name}|#{pane_current_path}|#{pane_id}|#{alternate_on}|#{mouse_any_flag}|#{mouse_sgr_flag}|#{window_id}|#{pid}|#{start_time}\"; " +
                "else \${SHELL:-sh}; fi"

        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(tmuxCmd)
        channel.setPty(true)
        channel.setPtyType("xterm-256color", ptyCols, ptyRows, ptyWidthPx, ptyHeightPx)
        channel.connect(10000)
        sshChannel = channel
        Log.d(TAG, "[$id] SSH ChannelExec connected, initial PTY size: ${ptyCols}x${ptyRows}")

        try {
            channel.setPtySize(ptyCols, ptyRows, ptyWidthPx, ptyHeightPx)
        } catch (_: Exception) {
        }

        sshIn = channel.inputStream
        sshOut = channel.outputStream

        // A one-off command (Run configurations, chat commands) runs in its own tmux session on the server
        if (!initialCommand.isNullOrBlank()) {
            sessionScope.launch(Dispatchers.IO) {
                var waited = 0
                while (!tmuxParser.isControlModeActive && waited < 10_000) {
                    delay(100)
                    waited += 100
                }
                delay(400)
                write(initialCommand + "\n")
            }
        }

        val buffer = ByteArray(4096)
        val inputStream = channel.inputStream
        while (channel.isConnected && isActive) {
            val count = inputStream.read(buffer)
            if (count == -1) {
                Log.d(TAG, "[$id] SSH stream reached EOF (-1)")
                break
            }
            if (count > 0) {
                tmuxParser.feedData(buffer, 0, count)
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "[$id] SSH session error", e)
        notifySessionClosed(
            "未能连接到 $sshUser@$sshHost:$sshPort。\n" +
                RuntimeBridgeHooks.friendlyError(e)
        )
    } finally {
        Log.d(TAG, "[$id] SSH loop terminated")
        notifySessionClosed(if (tmuxParser.isControlModeActive) null else "终端启动前，与 $sshHost:$sshPort 的 SSH 连接已断开。")
    }
}

internal fun LocalPtySession.notifySessionClosedImpl(reason: String? = null) {
    if (_isExited.value) return
    _isExited.value = true
    osc133Parser.reset()
    Log.d(TAG, "[$id] notifySessionClosed: reason=$reason")
    val why = if (reason.isNullOrBlank()) "" else "\r\n\r\n\u001b[1;31m$reason\u001b[0m"
    if (!showExitNotice) {
        if (why.isNotEmpty()) writeToEmulator("$why\r\n")
        else if (isSsh) sessionScope.launch(Dispatchers.Main) {
            if (pendingTextNotify) flushPendingTextChanged()
        }
        return
    }
    val msg = "$why\r\n\r\n\u001b[1;33m[进程已结束 - 按回车关闭标签页]\u001b[0m\r\n"
    writeToEmulator(msg)
}

private fun LocalPtySession.writeToEmulator(text: String) {
    try {
        val bytes = text.toByteArray(Charsets.UTF_8)
        sessionScope.launch(Dispatchers.Main) {
            terminalSession.emulator?.append(bytes, bytes.size)
            if (isSsh) flushPendingTextChanged() else notifyTextChanged()
        }
    } catch (_: Exception) {
    }
}

internal fun LocalPtySession.scheduleTextChanged() {
    val now = System.nanoTime()
    val elapsedNanos = now - lastTextNotifyNanos
    if (elapsedNanos >= 16_000_000L) {
        if (pendingTextNotify) {
            mainHandler.removeCallbacks(flushTextNotifyRunnable)
            pendingTextNotify = false
        }
        lastTextNotifyNanos = now
        notifyTextChanged()
    } else if (!pendingTextNotify) {
        pendingTextNotify = true
        val remainingMs = ((16_000_000L - elapsedNanos) / 1_000_000L).coerceIn(1L, 16L)
        mainHandler.postDelayed(flushTextNotifyRunnable, remainingMs)
    }
}

internal fun LocalPtySession.flushPendingTextChanged() {
    if (pendingTextNotify) {
        mainHandler.removeCallbacks(flushTextNotifyRunnable)
        pendingTextNotify = false
    }
    lastTextNotifyNanos = System.nanoTime()
    notifyTextChanged()
}

internal fun LocalPtySession.notifyTextChangedImpl() {
    for (listener in textChangedListeners) {
        try {
            listener.invoke()
        } catch (_: Exception) {}
    }
}

internal fun LocalPtySession.onSessionFinishedImpl(finishedSession: TerminalSession) {
    if (!isSsh) {
        val lease = environmentLease
        environmentLease = null
        if (lease != null) {
            val code = finishedSession.exitStatus
            Thread({
                if (persistentTerminalId != null) lease.close()
                else lease.complete(LinuxEnvironmentLease.confirmed(context, checkNotNull(executionId), code, false))
            }, "local-pty-lease").apply { isDaemon = true; start() }
        }
        _exitCode.value = finishedSession.exitStatus
        notifySessionClosed(if (finishedSession.exitStatus != 0)
            "进程退出码：${finishedSession.exitStatus}" else null)
    }
}

internal fun LocalPtySession.onCopyTextToClipboardImpl(session: TerminalSession, text: String) {
    if (text.isEmpty()) return
    try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText(context.getString(R.string.notification_terminal_text_clip), text)
        clipboard?.setPrimaryClip(clip)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, R.string.notification_terminal_text_copied, android.widget.Toast.LENGTH_SHORT).show()
        }
        Log.d(TAG, "Copied ${text.length} chars to clipboard")
    } catch (e: Exception) {
        Log.e(TAG, "Failed to copy text to clipboard", e)
    }
}

internal fun LocalPtySession.onPasteTextFromClipboardImpl(session: TerminalSession) {
    try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        val clip = clipboard?.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val text = clip.getItemAt(0).coerceToText(context)?.toString()
            if (!text.isNullOrEmpty()) {
                write(text)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(context, R.string.notification_terminal_text_pasted, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to paste text from clipboard", e)
    }
}

internal fun LocalPtySession.writeImpl(text: String) {
    if (_isExited.value) return
    if (externalEmulator) {
        writeBytes(text.toByteArray(Charsets.UTF_8))
        return
    }
    if (isSsh) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        sendRawToSsh(bytes, 0, bytes.size)
    } else {
        terminalSession.write(text)
    }
}

internal fun LocalPtySession.writeCodePointImpl(prependEscape: Boolean, codePoint: Int) {
    if (_isExited.value) return
    val str = if (prependEscape) {
        "\u001B" + String(Character.toChars(codePoint))
    } else {
        String(Character.toChars(codePoint))
    }
    write(str)
}

internal fun LocalPtySession.writeBytesImpl(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
    if (_isExited.value || count <= 0) return
    if (externalEmulator) {
        // Preserve byte order, including split UTF-8 and control sequences. Reject
        // an oversized paste instead of partially and silently enqueueing it.
        if (count > RuntimeHostProtocol.MAX_PTY_INPUT) {
            _hostStatus.value = "终端输入过长，请分段发送"
            return
        }
        queueHost(HostAction.Input(bytes.copyOfRange(offset, offset + count)))
        return
    }
    if (isSsh) {
        sendRawToSsh(bytes, offset, count)
    } else {
        terminalSession.write(bytes, offset, count)
    }
}

internal fun LocalPtySession.updateSizeImpl(cols: Int, rows: Int, widthPx: Int = 0, heightPx: Int = 0) {
    if (cols <= 0 || rows <= 0) return
    if (cols == ptyCols && rows == ptyRows && widthPx == ptyWidthPx && heightPx == ptyHeightPx) return
    Log.d(
        TAG,
        "[$id] updateSize: cols=$cols, rows=$rows (prev: ${ptyCols}x${ptyRows}), widthPx=$widthPx, heightPx=$heightPx"
    )
    ptyCols = cols
    ptyRows = rows
    ptyWidthPx = widthPx
    ptyHeightPx = heightPx
    LocalTerminalManager.lastKnownCols = cols
    LocalTerminalManager.lastKnownRows = rows
    LocalTerminalManager.lastKnownWidthPx = widthPx
    LocalTerminalManager.lastKnownHeightPx = heightPx
    if (externalEmulator) {
        terminalSession.emulator?.resize(cols, rows, (widthPx / cols).coerceAtLeast(1), (heightPx / rows).coerceAtLeast(1))
        queueHost(HostAction.Resize(rows, cols))
        return
    }
    try {
        terminalSession.updateSize(cols, rows, widthPx / cols, heightPx / rows)
    } catch (_: Exception) {
    }
    if (isSsh) {
        resizeJob?.cancel()
        resizeJob = sessionScope.launch(Dispatchers.IO) {
            delay(30) // Swift resize dispatch
            try {
                synchronized(sshWriteLock) {
                    if (tmuxParser.isControlModeActive) {
                        val target = tmuxWindowIndex?.let { "$tmuxSessionName:$it" } ?: ""
                        val targetArg = if (target.isNotEmpty()) "-t $target " else ""
                        val cmd = "refresh-client -C ${cols},${rows}\nresize-window ${targetArg}-x ${cols} -y ${rows}\n"
                        Log.d(TAG, "[$id] Sending debounced resize: $cmd")
                        sshOut?.write(cmd.toByteArray(Charsets.UTF_8))
                        sshOut?.flush()
                    }
                }
                sshChannel?.setPtySize(cols, rows, widthPx, heightPx)
            } catch (e: Exception) {
                Log.w(TAG, "[$id] Failed to update SSH PTY size", e)
            }
        }
    }
}

internal fun LocalPtySession.closeImpl() {
    Log.d(TAG, "[$id] Closing session...")
    mainHandler.removeCallbacks(flushTextNotifyRunnable)
    pendingTextNotify = false
    textChangedListeners.clear()
    sessionScope.cancel()
    hostActions.close()
    if (externalEmulator) return // Detach only; explicit stop is a distinct owner operation.
    try {
        sshChannel?.disconnect()
        jschSession?.disconnect()
        if (_isExited.value) return
        val pid = terminalSession.pid
        if (executionId != null) {
            if (pid > 0 && terminalSession.isRunning) android.os.Process.sendSignal(pid, 15)
            else if (pid <= 0) {
                // No reliable native exit callback after an incomplete startup.
                // Release only the in-process reference, retain uncertainty ticket.
                environmentLease?.close()
                environmentLease = null
            }
            return
        }
        if (pid > 0) {
            try {
                android.os.Process.sendSignal(pid, 9)
            } catch (_: Exception) {
            }
        }
        terminalSession.finishIfRunning()
    } catch (_: Exception) {
    }
}
