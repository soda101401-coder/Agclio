package ai.antigem.data.local

import ai.antigem.core.platform.R
import android.content.Context
import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties

data class TmuxWindowInfo(
    val index: Int,
    val name: String,
    val path: String? = null,
    val paneId: String? = null,
    val windowId: String? = null
)

fun formatTmuxTitle(winIndex: Int, winName: String): String {
    val displayIndex = winIndex + 1
    val cleanName = winName.trim()
    val isGeneric = cleanName.isBlank() ||
            cleanName.toIntOrNull() != null ||
            cleanName == winIndex.toString() ||
            cleanName == displayIndex.toString() ||
            cleanName.lowercase() in listOf("bash", "zsh", "sh", "dash", "tmux", "screen")

    return if (!isGeneric) {
        "T $displayIndex: $cleanName"
    } else {
        "T $displayIndex"
    }
}

/** A one-shot handoff of the already planned Linux launch and its use lease.
 * The renderer still constructs Termux's Handler on Main. The lease stays held
 * from planning through native startup; abandoned plans never arm a ticket. */
class PreparedLinuxPty internal constructor(
    internal val runtime: RuntimeEnvironment,
    internal val cwd: String,
    internal val launch: LocalPtyLaunch,
    internal val executor: String,
    private val lease: LinuxEnvironmentLease.Use
) {
    private var claimed = false

    internal fun claim(runtime: RuntimeEnvironment, cwd: String): LinuxEnvironmentLease.Use {
        check(!claimed && this.runtime === runtime && this.cwd == cwd) { "Linux terminal preparation changed" }
        claimed = true
        return lease
    }

    internal fun discard() {
        if (!claimed) { claimed = true; lease.close() }
    }
}

class LocalPtySession(
    val id: String,
    initialTitle: String,
    val context: Context,
    val isSsh: Boolean = false,
    val sshHost: String = "127.0.0.1",
    val sshPort: Int = 8022,
    val sshUser: String = "root",
    val sshPass: String = "root",
    var tmuxWindowIndex: Int? = null,
    val tmuxSessionName: String = "antigem",
    initialWorkingDir: String? = null,
    initialPaneId: String? = null,
    initialWindowId: String? = null,
    val initialCommand: String? = null,
    val execShellAfterCommand: Boolean = true,
    val forceShell: String? = null,
    initialCols: Int = 80,
    initialRows: Int = 24,
    initialWidthPx: Int = 800,
    initialHeightPx: Int = 480,
    /** False for one-off runs (the Run panel): they show their own status, so no "Press Enter to close tab" line. */
    val showExitNotice: Boolean = true,
    runtime: RuntimeEnvironment? = null,
    runtimeTerminal: Boolean = false,
    internal val persistentTerminalId: String? = null,
    restoringTerminal: Boolean = false,
    val hostTarget: HostTerminalTarget? = null,
    initialEnvironment: Map<String, String> = emptyMap(),
    private val hostedSession: RuntimeHostSession? = null,
    private val restoredHosted: Boolean = false,
    private val externalTransport: ExternalPtyTransport? = null,
    preparedLinux: PreparedLinuxPty? = null,
) : TerminalSessionClient {
    private val TAG = "AntiGemTerminal"

    var assignedPaneId: String? = initialPaneId
    var assignedWindowId: String? = initialWindowId

    val runtime: RuntimeEnvironment? =
        if (isSsh || externalTransport != null) null else runtime ?: when (hostTarget) {
            HostTerminalTarget.Android -> RuntimeEnvironments.native(context)
            HostTerminalTarget.Termux -> RuntimeEnvironments.appRuntime(context)
            is HostTerminalTarget.Linux -> RuntimeEnvironments.independentLinux(context, hostTarget.distro,
                policy = hostTarget.policy, workspace = hostTarget.workspace)
            null -> RuntimeEnvironments.current(context)
        }

    var workingDirectory: String = when (hostTarget) {
        HostTerminalTarget.Android -> AndroidHostRuntime.terminalLaunch(context, initialWorkingDir).cwd
        is HostTerminalTarget.Linux -> if (hostTarget.workspace != null) "/workspace"
            else initialWorkingDir?.let { RuntimeEnvironments.projectPathForRuntime(context, checkNotNull(this.runtime), it) }
                ?: "/root"
        null, HostTerminalTarget.Termux -> initialWorkingDir?.let { directory ->
            this.runtime?.let { RuntimeEnvironments.projectPathForRuntime(context, it, directory) } ?: directory
        } ?: this.runtime?.homePath.orEmpty()
    }
        private set

    val serviceOwned: Boolean get() = hostedSession != null
    val externalEmulator: Boolean get() = serviceOwned || externalTransport != null
    @Volatile var executionId: String? = if (externalTransport != null) null else if (hostedSession != null) hostedSession.executionId else if (RustProcessRuntime.packaged(context) && (this.runtime is RuntimeEnvironment.Owned ||
        this.runtime is RuntimeEnvironment.Termux)
    ) RustTerminalRuntime.newId() else null
        private set

    val terminalSession: TerminalSession

    private val _isExited = MutableStateFlow(false)
    val isExited: StateFlow<Boolean> = _isExited.asStateFlow()
    private val _exitCode = MutableStateFlow<Int?>(null)
    val exitCode: StateFlow<Int?> = _exitCode.asStateFlow()
    private val textChangedListeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    private val _title = MutableStateFlow(initialTitle)
    val title: StateFlow<String> = _title.asStateFlow()

    var name: String
        get() = _title.value
        set(value) {
            _title.value = value
        }

    private val sessionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _hostStatus = MutableStateFlow<String?>(null)
    val hostStatus: StateFlow<String?> = _hostStatus.asStateFlow()
    private sealed interface HostAction {
        data class Input(val bytes: ByteArray) : HostAction
        data class Resize(val rows: Int, val cols: Int) : HostAction
    }
    private val hostActions = Channel<HostAction>(128)
    private var suppressHostReplies = restoredHosted || externalTransport != null
    @Volatile private var hostAttached = false
    private var historyMissing = false
    @Volatile private var environmentLease: LinuxEnvironmentLease.Use? = null

    private var jschSession: Session? = null
    private var sshChannel: ChannelExec? = null
    private var sshIn: InputStream? = null
    private var sshOut: OutputStream? = null

    var ptyCols: Int = initialCols
        private set
    var ptyRows: Int = initialRows
        private set
    var ptyWidthPx: Int = initialWidthPx
        private set
    var ptyHeightPx: Int = initialHeightPx
        private set

    private val sshWriteLock = Any()
    private var lastInfoRequestTime = 0L
    private var debouncedInfoJob: Job? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var pendingTextNotify = false
    private var lastTextNotifyNanos = 0L
    private val flushTextNotifyRunnable = Runnable {
        pendingTextNotify = false
        lastTextNotifyNanos = System.nanoTime()
        notifyTextChanged()
    }

    init {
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
            terminalSession = com.termux.terminal.ExternalTerminalSession.create(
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

            terminalSession = TerminalSession(
                dummyBinary,
                safeCwd,
                dummyArgs,
                arrayOf("TERM=xterm-256color"),
                LocalTerminalManager.currentBufferSize,
                this
            )

            hookEmulatorForSsh(terminalSession)
            // connectSsh() is started by the init block at the end of the class, once every property is set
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
            terminalSession = TerminalSession(
                launch.executable,
                launch.cwd,
                launch.args,
                launch.environment,
                LocalTerminalManager.currentBufferSize,
                this
            )
            try {
                terminalSession.updateSize(safeCols, safeRows, 0, 0)
            } catch (_: Exception) {
                // A failed native startup has uncertain ownership; keep ticket.
            }
            } catch (failure: Exception) {
                environmentLease?.close()
                environmentLease = null
                throw failure
            }
        }
    }

    private fun copyHostedText(text: String) = onCopyTextToClipboard(terminalSession, text)
    private fun pasteHostedText() = onPasteTextFromClipboard(terminalSession)

    private fun queueHost(action: HostAction) {
        if (!hostAttached || hostActions.trySend(action).isFailure)
            _hostStatus.value = "终端输入未发送：连接未确认或队列已满"
    }

    /** Coalesce adjacent input without changing byte order or crossing resize operations.
     * A failed or unconfirmed write is never automatically replayed. */
    private suspend fun drainHostActions(send: suspend (HostAction) -> Unit) {
        var pending: HostAction? = null
        while (true) {
            val first = pending ?: hostActions.receiveCatching().getOrNull() ?: break
            pending = null
            val action = if (first is HostAction.Input) {
                val bytes = java.io.ByteArrayOutputStream(RuntimeHostProtocol.MAX_PTY_INPUT)
                bytes.write(first.bytes)
                while (bytes.size() < RuntimeHostProtocol.MAX_PTY_INPUT) {
                    val next = hostActions.tryReceive().getOrNull() ?: break
                    if (next !is HostAction.Input || bytes.size() + next.bytes.size > RuntimeHostProtocol.MAX_PTY_INPUT) {
                        pending = next
                        break
                    }
                    bytes.write(next.bytes)
                }
                HostAction.Input(bytes.toByteArray())
            } else first
            if (!hostAttached) {
                _hostStatus.value = "连接断开，未发送的终端输入已丢弃"
                continue
            }
            try {
                send(action)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Do not submit the trailing bytes of a command after an
                // unconfirmed write; require a fresh user input instead.
                pending = null
                while (hostActions.tryReceive().isSuccess) { }
                _hostStatus.value = "终端操作未确认，剩余输入已丢弃，请检查当前命令"
            }
        }
    }

    /** The read cursor is acknowledged only after the main-thread emulator consumes the bytes.
     * Reads may reconnect; writes are never resent after an uncertain result. */
    private fun attachHosted(session: RuntimeHostSession) {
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
    private fun attachExternal(transport: ExternalPtyTransport) {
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

    internal suspend fun stopHosted(): Boolean {
        val session = hostedSession ?: return false
        return withContext(Dispatchers.IO) {
            try {
                RuntimeHostClient.stopPty(context, session)
                true
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                _hostStatus.value = "停止请求未确认，请重新连接后核对状态"
                false
            }
        }
    }

    private var isInitialHistoryRestored = false
    private var isHistoryRequested = false
    private val earlyOutputBuffer = java.io.ByteArrayOutputStream()

    private fun requestInitialHistory() {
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

    private val ANSI_ESCAPE_REGEX =
        Regex("\u001B\\[[0-9;]*[a-zA-Z]|\u001B\\([a-zA-Z]|\u001BP[0-9]*[a-zA-Z]?|\u001B\\\\")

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

    private val tmuxParser: TmuxControlParser = TmuxControlParser(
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

    private var isAlternateScreenActive: Boolean = false

    private fun handleAntigemInfo(infoStr: String) {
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

    fun requestInfoUpdate() {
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

    private fun scheduleDebouncedInfoUpdate(delayMs: Long = 400) {
        if (!isSsh || _isExited.value) return
        debouncedInfoJob?.cancel()
        debouncedInfoJob = sessionScope.launch(Dispatchers.IO) {
            delay(delayMs)
            requestInfoUpdate()
        }
    }

    fun sendRawToSsh(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        if (count <= 0 || _isExited.value) return
        val copy = bytes.copyOfRange(offset, offset + count)
        val repr = String(copy, Charsets.UTF_8).replace("\n", "\\n").replace("\r", "\\r")
        val hex = TmuxControlParser.encodeToHex(copy)
        Log.d(TAG, "[$id] APP -> SSH: \"$repr\" (hex=$hex)")
        sessionScope.launch(Dispatchers.IO) {
            synchronized(sshWriteLock) {
                try {
                    if (tmuxParser.isControlModeActive) {
                        val target = assignedPaneId ?: (tmuxWindowIndex?.let { "$tmuxSessionName:$it" } ?: "")
                        val cmd = if (target.isNotEmpty()) "send-keys -t $target -H $hex\n" else "send-keys -H $hex\n"
                        Log.d(TAG, "[$id] SSH write (control): $cmd")
                        sshOut?.write(cmd.toByteArray(Charsets.UTF_8))
                    } else {
                        Log.d(TAG, "[$id] SSH write (raw): $count bytes")
                        sshOut?.write(copy)
                    }
                    sshOut?.flush()
                } catch (e: Exception) {
                    Log.e(TAG, "[$id] SSH write error", e)
                }
            }
        }
        scheduleDebouncedInfoUpdate(if (copy.any { it == 0x0A.toByte() || it == 0x0D.toByte() }) 200 else 800)
    }

    private fun hookEmulatorForSsh(session: TerminalSession) {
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

    private suspend fun connectSsh() = withContext(Dispatchers.IO) {
        try {
            val winIdx = tmuxWindowIndex ?: 1
            Log.d(TAG, "[$id] Starting SSH connection to $sshUser@$sshHost:$sshPort (winIdx=$winIdx)...")
            if (sshHost.isBlank() || sshUser.isBlank()) {
                notifySessionClosed(
                    if (AuthPreferences.currentRemoteMode) "SSH 未配置。打开「设置 → 服务器」，填写 SSH 主机、用户和密码或密钥。"
                    else "SSH 未配置。打开「设置 → 终端」，填写 SSH 主机和用户。"
                )
                return@withContext
            }
            val session = ai.antigem.data.ssh.SshSessionFactory.open(sshHost, sshPort, sshUser, sshPass, connectTimeoutMs = 10000, keepAliveMs = 20000)
            jschSession = session
            Log.d(TAG, "[$id] SSH transport connected successfully")

            val tmuxCmd = SshPtyEnvironment.SHELL_PATH +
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
                    "targetWin=\$(if [ -n \"$winIdx\" ] && tmux list-windows -t $tmuxSessionName -F \"#{window_index}\" 2>/dev/null | grep -qx \"$winIdx\"; then echo \"$winIdx\"; else tmux list-windows -t $tmuxSessionName -F \"#{window_index}\" 2>/dev/null | head -n 1; fi); " +
                    "tmux -CC new-session -A -t $tmuxSessionName -s ${tmuxSessionName}_\${targetWin} \\; select-window -t $tmuxSessionName:\$targetWin \\; display-message -p -t $tmuxSessionName:\$targetWin \"ANTIGEM_INFO:#{window_index}|#{window_name}|#{pane_current_path}|#{pane_id}|#{alternate_on}|#{mouse_any_flag}|#{mouse_sgr_flag}|#{window_id}\"; " +
                    "else \${SHELL:-sh}; fi"

            Log.d(TAG, "[$id] Executing SSH command: $tmuxCmd")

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

    fun notifySessionClosed(reason: String? = null) {
        if (_isExited.value) return
        _isExited.value = true
        Log.d(TAG, "[$id] notifySessionClosed: reason=$reason")
        val why = if (reason.isNullOrBlank()) "" else "\r\n\r\n\u001b[1;31m$reason\u001b[0m"
        if (!showExitNotice) {
            if (why.isNotEmpty()) writeToEmulator("$why\r\n")
            return
        }
        val msg = "$why\r\n\r\n\u001b[1;33m[进程已结束 - 按回车关闭标签页]\u001b[0m\r\n"
        writeToEmulator(msg)
    }

    private fun writeToEmulator(text: String) {
        try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            sessionScope.launch(Dispatchers.Main) {
                terminalSession.emulator?.append(bytes, bytes.size)
                notifyTextChanged()
            }
        } catch (_: Exception) {
        }
    }

    fun addTextChangedListener(listener: () -> Unit) {
        textChangedListeners.add(listener)
    }

    fun removeTextChangedListener(listener: () -> Unit) {
        textChangedListeners.remove(listener)
    }

    private fun scheduleTextChanged() {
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

    private fun flushPendingTextChanged() {
        if (pendingTextNotify) {
            mainHandler.removeCallbacks(flushTextNotifyRunnable)
            pendingTextNotify = false
        }
        lastTextNotifyNanos = System.nanoTime()
        notifyTextChanged()
    }

    fun notifyTextChanged() {
        for (listener in textChangedListeners) {
            try {
                listener.invoke()
            } catch (_: Exception) {}
        }
    }

    override fun onTextChanged(changedSession: TerminalSession) {
        notifyTextChanged()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {
        if (!isSsh) {
            _title.value = changedSession.title ?: "gemini"
        }
    }

    override fun onSessionFinished(finishedSession: TerminalSession) {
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

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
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

    override fun onPasteTextFromClipboard(session: TerminalSession) {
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

    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int = LocalTerminalManager.currentCursorStyleInt

    override fun logError(tag: String, message: String) {
        Log.e(TAG, "[$id][TermuxError] $message")
    }

    override fun logWarn(tag: String, message: String) {
        Log.w(TAG, "[$id][TermuxWarn] $message")
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(TAG, "[$id][TermuxInfo] $message")
    }

    override fun logDebug(tag: String, message: String) {
        Log.d(TAG, "[$id][TermuxDebug] $message")
    }

    override fun logVerbose(tag: String, message: String) {
        Log.v(TAG, "[$id][TermuxVerbose] $message")
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(TAG, "[$id][TermuxStack] $message", e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Log.e(TAG, "[$id][TermuxStack]", e)
    }

    fun write(text: String) {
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

    fun writeCodePoint(prependEscape: Boolean, codePoint: Int) {
        if (_isExited.value) return
        if (!externalEmulator) Log.d(TAG, "[$id] writeCodePoint: prependEscape=$prependEscape, codePoint=$codePoint")
        val str = if (prependEscape) {
            "\u001B" + String(Character.toChars(codePoint))
        } else {
            String(Character.toChars(codePoint))
        }
        write(str)
    }

    fun writeBytes(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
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

    private var resizeJob: kotlinx.coroutines.Job? = null

    fun updateSize(cols: Int, rows: Int, widthPx: Int = 0, heightPx: Int = 0) {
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

    /** A PTY exit notification alone does not prove its supervised process tree was reaped. */
    suspend fun dedicatedExitConfirmed(): Boolean = withContext(Dispatchers.IO) {
        val record = executionId ?: return@withContext false
        val code = _exitCode.value ?: return@withContext false
        persistentTerminalId == null && !isSsh && _isExited.value &&
            LinuxEnvironmentLease.confirmed(context, record, code, false)
    }

    fun close() {
        Log.d(TAG, "[$id] Closing session...")
        mainHandler.removeCallbacks(flushTextNotifyRunnable)
        pendingTextNotify = false
        sessionScope.cancel()
        hostActions.close()
        if (externalEmulator) return // Detach only; explicit stop is a distinct owner operation.
        try {
            sshChannel?.disconnect()
            jschSession?.disconnect()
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

    // Kept last: Kotlin runs property initializers and init blocks in file order, and connectSsh() runs on an IO thread
    // and reads tmuxParser (declared after the first init block). Started from the first init block, a connection that
    // failed at once (SSH host or user blank, connection refused) reached `finally` before the constructor had set
    // tmuxParser, and the NullPointerException there crashed the app.
    init {
        if (hostedSession != null) {
            attachHosted(hostedSession)
        } else if (externalTransport != null) {
            attachExternal(externalTransport)
        } else if (isSsh) {
            sessionScope.launch {
                connectSsh()
            }
        }
    }
}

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
