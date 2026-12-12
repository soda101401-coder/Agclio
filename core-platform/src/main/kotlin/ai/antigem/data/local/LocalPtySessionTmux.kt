package ai.antigem.data.local

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val ANSI_ESCAPE_REGEX =
    Regex("\u001B\\[[0-9;]*[a-zA-Z]|\u001B\\([a-zA-Z]|\u001BP[0-9]*[a-zA-Z]?|\u001B\\\\")

private fun LocalPtySession.requestInitialHistory() {
    if (isHistoryRequested || !tmuxParser.isControlModeActive) return
    isHistoryRequested = true
    sessionScope.launch(Dispatchers.IO) {
        delay(50)
        synchronized(sshWriteLock) {
            try {
                if (!tmuxParser.isControlModeActive) return@launch
                val target = assignedPaneId ?: (tmuxWindowIndex?.let { "$tmuxSessionName:$it" } ?: "")
                val targetArg = if (target.isNotEmpty()) "-t $target " else ""
                val cmd = "capture-pane ${targetArg}-e -p -J -S -500\n"
                Log.d(TAG, "[$id] Requesting initial history ($target): $cmd")
                sshOut?.write(cmd.toByteArray(Charsets.UTF_8))
                sshOut?.flush()
            } catch (e: Exception) {
                Log.e(TAG, "[$id] Failed to write capture-pane command", e)
            }
        }
        // Fallback: if capture-pane response doesn't arrive within 1.5s, unblock live stream
        delay(1500)
        if (!isInitialHistoryRestored) {
            Log.w(TAG, "[$id] Fallback: capture-pane response timed out, unblocking early buffer")
            isInitialHistoryRestored = true
            val buffered = synchronized(earlyOutputBuffer) {
                val b = earlyOutputBuffer.toByteArray()
                earlyOutputBuffer.reset()
                b
            }
            if (buffered.isNotEmpty()) {
                Log.d(TAG, "[$id] Flushing early buffered output: ${buffered.size} bytes")
                sessionScope.launch(Dispatchers.Main) {
                    terminalSession.emulator?.append(buffered, buffered.size)
                    notifyTextChanged()
                }
            }
        }
    }
}

private fun normalizeHistoryNewlines(data: ByteArray): ByteArray {
    val cleaned = TmuxControlParser.stripScreenTitle(data)
    if (cleaned.isEmpty()) return cleaned

    val text = String(cleaned, Charsets.UTF_8)
    val lines = text.lines()

    // 1. Strip trailing blank lines (lines containing only spaces, tabs, carriage returns, or ANSI escape codes)
    var lastContentIndex = lines.size - 1
    while (lastContentIndex >= 0) {
        val lineWithoutAnsi = ANSI_ESCAPE_REGEX.replace(lines[lastContentIndex], "").trim()
        if (lineWithoutAnsi.isNotEmpty()) {
            break
        }
        lastContentIndex--
    }

    if (lastContentIndex < 0) return ByteArray(0)

    val contentLines = lines.subList(0, lastContentIndex + 1).toMutableList()

    // 2. Deduplicate consecutive trailing identical prompt lines (created by SIGWINCH resize events while idle)
    if (contentLines.isNotEmpty()) {
        val lastLineClean = ANSI_ESCAPE_REGEX.replace(contentLines.last(), "").trim()
        if (lastLineClean.isNotEmpty()) {
            var prevIndex = contentLines.size - 2
            while (prevIndex >= 0) {
                val prevLineClean = ANSI_ESCAPE_REGEX.replace(contentLines[prevIndex], "").trim()
                if (prevLineClean == lastLineClean) {
                    contentLines.removeAt(prevIndex)
                    prevIndex--
                } else {
                    break
                }
            }
        }
    }

    // 3. Format lines with \r\n and ensure no trailing newline after the prompt
    val out = StringBuilder()
    for (i in contentLines.indices) {
        val line = contentLines[i].replace("\r", "")
        out.append(line)
        if (i < contentLines.size - 1) {
            out.append("\r\n")
        }
    }

    return out.toString().toByteArray(Charsets.UTF_8)
}

private fun containsClearScreenSequence(data: ByteArray): Boolean {
    if (data.size < 2) return false
    val n = data.size
    for (i in 0 until n - 1) {
        if (data[i] == 0x1B.toByte()) {
            // \033c (Full Reset)
            if (data[i + 1] == 'c'.code.toByte()) return true
            // \033[...
            if (data[i + 1] == '['.code.toByte() && i + 2 < n) {
                // \033[2J or \033[3J
                if (data[i + 2] == '2'.code.toByte() || data[i + 2] == '3'.code.toByte()) {
                    if (i + 3 < n && (data[i + 3] == 'J'.code.toByte() || data[i + 3] == 'j'.code.toByte())) {
                        return true
                    }
                }
                // \033[H\033[J or \033[H\033[2J
                if (data[i + 2] == 'H'.code.toByte() || data[i + 2] == 'f'.code.toByte()) {
                    if (i + 4 < n && data[i + 3] == 0x1B.toByte() && data[i + 4] == '['.code.toByte()) {
                        return true
                    }
                }
            }
        }
    }
    return false
}

internal fun LocalPtySession.createTmuxParser(): TmuxControlParser = TmuxControlParser(
    onPaneOutput = { paneId, data ->
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "[$id] pane output: pane=$paneId bytes=${data.size}")
        }

        val targetPane = assignedPaneId
        if (targetPane != null && paneId.trim() != targetPane.trim()) {
            // Strict Isolation: Ignore output belonging to other tmux tabs/windows
            return@TmuxControlParser
        }
        if (assignedPaneId == null && (tmuxWindowIndex == null || tmuxWindowIndex == 1)) {
            assignedPaneId = paneId
            Log.d(TAG, "[$id] Auto-assigned initial primary paneId=$assignedPaneId from output")
        }
        if (paneId == assignedPaneId && data.isNotEmpty()) {
            if (!isInitialHistoryRestored) {
                Log.d(TAG, "[$id] Buffering ${data.size} bytes into earlyOutputBuffer")
                synchronized(earlyOutputBuffer) {
                    earlyOutputBuffer.write(data)
                }
                return@TmuxControlParser
            }
            val hasClear = containsClearScreenSequence(data)
            sessionScope.launch(Dispatchers.Main) {
                if (hasClear) {
                    try {
                        Log.d(TAG, "[$id] Clear screen sequence detected, clearing transcript")
                        terminalSession.emulator?.screen?.clearTranscript()
                    } catch (_: Exception) {
                    }
                }
                terminalSession.emulator?.append(data, data.size)
                notifyTextChanged()
            }
            if (hasClear && isSsh) {
                sessionScope.launch(Dispatchers.IO) {
                    synchronized(sshWriteLock) {
                        try {
                            val target = assignedPaneId ?: (tmuxWindowIndex?.let { "$tmuxSessionName:$it" } ?: "")
                            val targetArg = if (target.isNotEmpty()) "-t $target " else ""
                            val cmd = "clear-history ${targetArg}\n"
                            Log.d(TAG, "[$id] Sending clear-history: $cmd")
                            sshOut?.write(cmd.toByteArray(Charsets.UTF_8))
                            sshOut?.flush()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    },
    onRawFallbackOutput = { data, offset, length ->
        if (!tmuxParser.isControlModeActive) {
            val chunk = data.copyOfRange(offset, offset + length)
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "[$id] fallback output: bytes=${chunk.size}")
            sessionScope.launch(Dispatchers.Main) {
                terminalSession.emulator?.append(chunk, chunk.size)
                notifyTextChanged()
            }
        }
    },
    onControlModeStarted = {
        Log.d(TAG, "[$id] Tmux Control Mode (-CC) activated!")
        requestInitialHistory()
        requestInfoUpdate()
        sessionScope.launch(Dispatchers.IO) {
            synchronized(sshWriteLock) {
                try {
                    val cmd = "refresh-client -C ${ptyCols},${ptyRows}\n"
                    Log.d(TAG, "[$id] Sending initial refresh-client: $cmd")
                    sshOut?.write(cmd.toByteArray(Charsets.UTF_8))
                    sshOut?.flush()
                } catch (_: Exception) {
                }
            }
        }
    },
    onWindowClose = { windowId ->
        val closedWinId = windowId.trim().substringBefore(" ")
        Log.d(TAG, "[$id] Tmux window closed event: $closedWinId (assignedWin=$assignedWindowId, assignedPane=$assignedPaneId)")
        if (!assignedWindowId.isNullOrBlank() && (closedWinId == assignedWindowId || closedWinId.removePrefix("@") == assignedWindowId?.removePrefix("@"))) {
            notifySessionClosed("进程已退出")
        } else {
            scheduleDebouncedInfoUpdate(50)
        }
    },
    onWindowRenamed = { event ->
        Log.d(TAG, "[$id] Window renamed event from tmux: $event")
        requestInfoUpdate()
    },
    onPaneExited = { paneId ->
        val cleanPane = paneId.trim().substringBefore(" ")
        val myPane = assignedPaneId?.trim()
        Log.d(TAG, "[$id] Tmux pane exited event: $cleanPane (assigned: $myPane)")
        if (!myPane.isNullOrBlank() && (cleanPane == myPane || cleanPane.removePrefix("%") == myPane.removePrefix("%"))) {
            notifySessionClosed("进程已退出")
        } else {
            scheduleDebouncedInfoUpdate(50)
        }
    },
    onExit = { reason ->
        Log.d(TAG, "[$id] Tmux exited: $reason")
        notifySessionClosed(reason ?: "进程已退出")
    },
    onCommandResponse = { cmdNum, data, isError ->
        val preview =
            String(data.take(80).toByteArray(), Charsets.ISO_8859_1).replace("\n", "\\n").replace("\r", "\\r")
        Log.d(TAG, "[$id] CMD_RESP: num=$cmdNum, err=$isError, len=${data.size} -> \"$preview\"")
        if (isError) {
            val str = String(data, Charsets.UTF_8).trim()
            val target = assignedPaneId ?: assignedWindowId
            if (target != null && (str.contains("can't find") || str.contains("no such")) && str.contains(target)) {
                Log.d(TAG, "[$id] Target $target no longer exists on remote ($str), notifying session closed")
                notifySessionClosed("进程已退出")
            }
        } else if (data.isNotEmpty()) {
            val str = String(data, Charsets.UTF_8)
            if (str.contains("ANTIGEM_INFO:")) {
                val line =
                    str.lines().find { it.contains("ANTIGEM_INFO:") }?.substringAfter("ANTIGEM_INFO:")?.trim()
                if (!line.isNullOrEmpty()) {
                    handleAntigemInfo(line)
                }
            } else if (str.contains("ANTIGEM_PANE_ID:")) {
                val extracted =
                    str.lines().find { it.contains("ANTIGEM_PANE_ID:") }?.substringAfter("ANTIGEM_PANE_ID:")?.trim()
                if (!extracted.isNullOrEmpty()) {
                    assignedPaneId = extracted
                    Log.d(TAG, "[$id] Bound session to pane $assignedPaneId from command response")
                }
            } else if (!isInitialHistoryRestored) {
                isInitialHistoryRestored = true
                val formatted = normalizeHistoryNewlines(data)
                val formattedPreview =
                    String(formatted.take(80).toByteArray(), Charsets.ISO_8859_1).replace("\n", "\\n")
                        .replace("\r", "\\r")
                Log.d(TAG, "[$id] Restoring initial history (${formatted.size} bytes): \"$formattedPreview\"")
                // capture-pane is the authoritative snapshot of the pane; discard earlyOutputBuffer
                synchronized(earlyOutputBuffer) {
                    earlyOutputBuffer.reset()
                }
                sessionScope.launch(Dispatchers.Main) {
                    try {
                        terminalSession.emulator?.screen?.clearTranscript()
                    } catch (_: Exception) {
                    }
                    if (isAlternateScreenActive) {
                        val enableAlt = "\u001b[?1049h".toByteArray(Charsets.UTF_8)
                        terminalSession.emulator?.append(enableAlt, enableAlt.size)
                    }
                    if (formatted.isNotEmpty()) {
                        terminalSession.emulator?.append(formatted, formatted.size)
                    }
                    notifyTextChanged()
                }
            }
        }
    },
    onUnhandledEvent = { event ->
        if (event.contains("ANTIGEM_INFO:")) {
            val line = event.substringAfter("ANTIGEM_INFO:").trim()
            if (line.isNotEmpty()) {
                handleAntigemInfo(line)
            }
        } else if (event.contains("ANTIGEM_PANE_ID:")) {
            val extracted = event.substringAfter("ANTIGEM_PANE_ID:").trim()
            if (extracted.isNotEmpty()) {
                assignedPaneId = extracted
                Log.d(TAG, "[$id] Bound session to pane $assignedPaneId from unhandled event")
            }
        }
        Log.d(TAG, "[$id] Tmux -CC event: $event")
    }
)

private fun LocalPtySession.handleAntigemInfo(infoStr: String) {
    val parts = infoStr.split("|")
    val winIdx = parts.getOrNull(0)?.toIntOrNull() ?: tmuxWindowIndex ?: 1
    val winName = parts.getOrNull(1) ?: ""
    val panePath = parts.getOrNull(2)
    val pId = parts.getOrNull(3)?.trim()
    val altVal = parts.getOrNull(4)?.trim()
    val mouseAny = parts.getOrNull(5)?.trim() == "1"
    val mouseSgr = parts.getOrNull(6)?.trim() == "1"
    val winId = parts.getOrNull(7)?.trim()

    if (assignedPaneId == null && !pId.isNullOrBlank()) {
        assignedPaneId = pId
    } else if (!assignedPaneId.isNullOrBlank() && !pId.isNullOrBlank() && pId != assignedPaneId) {
        Log.d(TAG, "[$id] Current pane $assignedPaneId is dead (fallback to $pId), notifying session closed")
        notifySessionClosed("进程已退出")
        return
    }

    if (assignedWindowId == null && !winId.isNullOrBlank()) {
        assignedWindowId = winId
    }

    val isAlt = altVal == "1"

    sessionScope.launch(Dispatchers.Main) {
        val em = terminalSession.emulator ?: return@launch
        var changed = false

        if (isAlt && !em.isAlternateBufferActive) {
            isAlternateScreenActive = true
            val seq = "\u001b[?1049h".toByteArray(Charsets.UTF_8)
            em.append(seq, seq.size)
            changed = true
        } else if (!isAlt && em.isAlternateBufferActive) {
            isAlternateScreenActive = false
            val seq = "\u001b[?1049l".toByteArray(Charsets.UTF_8)
            em.append(seq, seq.size)
            changed = true
        }

        if (mouseAny && !em.isMouseTrackingActive) {
            val seq = (if (mouseSgr) "\u001b[?1000h\u001b[?1002h\u001b[?1006h" else "\u001b[?1000h").toByteArray(Charsets.UTF_8)
            em.append(seq, seq.size)
            changed = true
            Log.d(TAG, "[$id] Synchronized mouse tracking ON (sgr=$mouseSgr)")
        } else if (!mouseAny && em.isMouseTrackingActive) {
            val seq = "\u001b[?1000l\u001b[?1002l\u001b[?1006l".toByteArray(Charsets.UTF_8)
            em.append(seq, seq.size)
            changed = true
            Log.d(TAG, "[$id] Synchronized mouse tracking OFF")
        }

        if (changed) {
            notifyTextChanged()
        }
    }

    if (tmuxWindowIndex == null || tmuxWindowIndex == winIdx) {
        tmuxWindowIndex = winIdx
    }
    if (!pId.isNullOrBlank() && (assignedPaneId == null || assignedPaneId == pId)) {
        assignedPaneId = pId
    }
    if (!panePath.isNullOrBlank()) {
        workingDirectory = panePath
    }
    val formattedTitle = formatTmuxTitle(winIdx, winName)
    if (_title.value != formattedTitle) {
        _title.value = formattedTitle
        Log.d(
            TAG,
            "[$id] Realtime title updated: $formattedTitle (win=$winIdx, name=$winName, path=$panePath, paneId=$pId, alt=$isAlt, mouse=$mouseAny)"
        )
    }
}

internal fun LocalPtySession.requestInfoUpdateImpl() {
    if (!isSsh || !tmuxParser.isControlModeActive || _isExited.value) return
    val now = System.currentTimeMillis()
    if (now - lastInfoRequestTime < 250) return
    lastInfoRequestTime = now

    sessionScope.launch(Dispatchers.IO) {
        synchronized(sshWriteLock) {
            try {
                val target = assignedPaneId ?: (tmuxWindowIndex?.let { "$tmuxSessionName:$it" } ?: "")
                val targetArg = if (target.isNotEmpty()) "-t $target " else ""
                val cmd =
                    "display-message ${targetArg}-p \"ANTIGEM_INFO:#{window_index}|#{window_name}|#{pane_current_path}|#{pane_id}|#{alternate_on}|#{mouse_any_flag}|#{mouse_sgr_flag}|#{window_id}\"\n"
                sshOut?.write(cmd.toByteArray(Charsets.UTF_8))
                sshOut?.flush()
            } catch (_: Exception) {
            }
        }
    }
}

internal fun LocalPtySession.scheduleDebouncedInfoUpdate(delayMs: Long = 400) {
    if (!isSsh || _isExited.value) return
    debouncedInfoJob?.cancel()
    debouncedInfoJob = sessionScope.launch(Dispatchers.IO) {
        delay(delayMs)
        requestInfoUpdate()
    }
}
