package com.agclio.data.local

import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream

data class TmuxWindowInfo(
    val index: Int,
    val name: String,
    val path: String? = null,
    val paneId: String? = null,
    val windowId: String? = null,
    val serverIdentity: String? = null,
    val rawShell: Boolean = false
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
    internal val hostedSession: RuntimeHostSession? = null,
    internal val restoredHosted: Boolean = false,
    private val externalTransport: ExternalPtyTransport? = null,
    preparedLinux: PreparedLinuxPty? = null,
    internal val initialServerIdentity: String? = null,
    internal val rawSsh: Boolean = false,
) : TerminalSessionClient {
    internal val TAG = "AgclioTerminal"

    var assignedPaneId: String? = initialPaneId
    var assignedWindowId: String? = initialWindowId
    @Volatile internal var confirmedTmuxServer: String? = null
    internal val tmuxClose = TerminalTmuxClose()

    val runtime: RuntimeEnvironment? =
        if (isSsh || externalTransport != null) null else runtime ?: when (hostTarget) {
            HostTerminalTarget.Android -> RuntimeEnvironments.native(context)
            HostTerminalTarget.Termux -> RuntimeEnvironments.termuxTerminalRuntime(context)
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
        internal set

    val serviceOwned: Boolean get() = hostedSession != null
    val externalEmulator: Boolean get() = serviceOwned || externalTransport != null
    @Volatile var executionId: String? = if (externalTransport != null) null else if (hostedSession != null) hostedSession.executionId else if (RustProcessRuntime.packaged(context) && (this.runtime is RuntimeEnvironment.Owned ||
        this.runtime is RuntimeEnvironment.Termux)
    ) RustTerminalRuntime.newId() else null
        internal set

    val terminalSession: TerminalSession

    internal val _isExited = MutableStateFlow(false)
    val isExited: StateFlow<Boolean> = _isExited.asStateFlow()
    internal val _exitCode = MutableStateFlow<Int?>(null)
    val exitCode: StateFlow<Int?> = _exitCode.asStateFlow()
    internal val _commandState = MutableStateFlow(TerminalCommandState())
    val commandState: StateFlow<TerminalCommandState> = _commandState.asStateFlow()
    internal val osc133Parser = Osc133StateParser { _commandState.value = it }

    internal fun observeOutputBytes(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        if (count > 0) osc133Parser.feed(bytes, offset, count)
    }
    internal val textChangedListeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    internal val _title = MutableStateFlow(initialTitle)
    val title: StateFlow<String> = _title.asStateFlow()

    var name: String
        get() = _title.value
        set(value) {
            _title.value = value
        }

    internal val sessionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    internal val _hostStatus = MutableStateFlow<String?>(null)
    val hostStatus: StateFlow<String?> = _hostStatus.asStateFlow()
    internal sealed interface HostAction {
        data class Input(val bytes: ByteArray, val receipt: kotlinx.coroutines.CompletableDeferred<Boolean>? = null) : HostAction
        data class Resize(val rows: Int, val cols: Int) : HostAction
    }
    internal val hostActions = Channel<HostAction>(128)
    internal var suppressHostReplies = restoredHosted || externalTransport != null
    @Volatile internal var hostAttached = false
    internal var historyMissing = false
    @Volatile internal var environmentLease: LinuxEnvironmentLease.Use? = null

    internal var jschSession: Session? = null
    internal var sshChannel: ChannelExec? = null
    internal var sshIn: InputStream? = null
    internal var sshOut: OutputStream? = null

    var ptyCols: Int = initialCols
        internal set
    var ptyRows: Int = initialRows
        internal set
    var ptyWidthPx: Int = initialWidthPx
        internal set
    var ptyHeightPx: Int = initialHeightPx
        internal set

    internal val sshWriteLock = Any()
    internal var lastInfoRequestTime = 0L
    internal var debouncedInfoJob: Job? = null
    internal val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile internal var pendingTextNotify = false
    internal var lastTextNotifyNanos = 0L
    internal val flushTextNotifyRunnable = Runnable {
        pendingTextNotify = false
        lastTextNotifyNanos = System.nanoTime()
        notifyTextChanged()
    }

    init {
        terminalSession = createTerminalSessionImpl(
            initialWorkingDir = initialWorkingDir,
            initialPaneId = initialPaneId,
            restoringTerminal = restoringTerminal,
            initialEnvironment = initialEnvironment,
            preparedLinux = preparedLinux
        )
    }

    internal suspend fun stopHosted(): Boolean = stopHostedImpl()

    internal var isInitialHistoryRestored = false
    internal var isHistoryRequested = false
    internal val earlyOutputBuffer = java.io.ByteArrayOutputStream()

    internal val tmuxParser: TmuxControlParser = createTmuxParser()

    internal var isAlternateScreenActive: Boolean = false

    fun requestInfoUpdate() = requestInfoUpdateImpl()

    fun sendRawToSsh(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) =
        sendRawToSshImpl(bytes, offset, count)

    fun notifySessionClosed(reason: String? = null) = notifySessionClosedImpl(reason)

    fun addTextChangedListener(listener: () -> Unit) {
        textChangedListeners.add(listener)
    }

    fun removeTextChangedListener(listener: () -> Unit) {
        textChangedListeners.remove(listener)
    }

    fun notifyTextChanged() = notifyTextChangedImpl()

    override fun onTextChanged(changedSession: TerminalSession) {
        notifyTextChanged()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {
        if (!isSsh) {
            _title.value = changedSession.title ?: "gemini"
        }
    }

    override fun onSessionFinished(finishedSession: TerminalSession) =
        onSessionFinishedImpl(finishedSession)

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) =
        onCopyTextToClipboardImpl(session, text)

    override fun onPasteTextFromClipboard(session: TerminalSession) =
        onPasteTextFromClipboardImpl(session)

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
        Log.d(TAG, "[$id][TermuxInfo] $message")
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

    fun write(text: String) = writeImpl(text)

    fun writeCodePoint(prependEscape: Boolean, codePoint: Int) =
        writeCodePointImpl(prependEscape, codePoint)

    fun writeBytes(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) =
        writeBytesImpl(bytes, offset, count)

    internal var resizeJob: kotlinx.coroutines.Job? = null

    fun updateSize(cols: Int, rows: Int, widthPx: Int = 0, heightPx: Int = 0) =
        updateSizeImpl(cols, rows, widthPx, heightPx)

    fun close() = closeImpl()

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
