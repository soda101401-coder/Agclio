package com.agclio.data.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Metadata info about a running terminal session.
 */
data class TerminalSessionInfo(
    val id: String,
    val title: String,
    val workingDirectory: String,
    val isSsh: Boolean,
    val tmuxWindowIndex: Int?,
    val assignedPaneId: String?,
    val isExited: Boolean,
    val ptyCols: Int,
    val ptyRows: Int,
    val lastCommand: String? = null,
    val isCommandRunning: Boolean? = null
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("workingDirectory", workingDirectory)
        put("isSsh", isSsh)
        put("tmuxWindowIndex", tmuxWindowIndex ?: JSONObject.NULL)
        put("assignedPaneId", assignedPaneId ?: JSONObject.NULL)
        put("isExited", isExited)
        put("cols", ptyCols)
        put("rows", ptyRows)
        put("lastCommand", lastCommand ?: JSONObject.NULL)
        put("isCommandRunning", isCommandRunning ?: JSONObject.NULL)
    }
}

data class TerminalExecutionRecord(
    val command: String,
    val startedAtMs: Long = System.currentTimeMillis(),
    val startLineOffset: Int = 0,
    var isRunning: Boolean? = null,
    var exitCode: Int? = null,
    var finishedAtMs: Long? = null
)

/**
 * High-level bridge to inspect and interact with live terminal sessions.
 */
class LocalTerminalBridge private constructor() {

    companion object {
        private const val TAG = "LocalTerminalBridge"
        private const val MAX_EXECUTIONS_PER_SESSION = 50
        val instance: LocalTerminalBridge by lazy { LocalTerminalBridge() }

        private val ANSI_REGEX = Regex("\u001B\\[[;?0-9]*[a-zA-Z]|\u001B\\][^\u0007]*\u0007|\u001B[()][A-Z0-9]")
    }

    private var appContext: Context? = null
    private val sessionExecutions = java.util.concurrent.ConcurrentHashMap<String, MutableList<TerminalExecutionRecord>>()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Lists all active terminal sessions with live command state.
     */
    private fun pruneClosedSessions(activeSessions: List<LocalPtySession>) {
        if (sessionExecutions.isEmpty()) return
        val liveIds = activeSessions.mapTo(HashSet(activeSessions.size)) { it.id }
        sessionExecutions.keys.retainAll(liveIds)
    }

    fun listSessions(): List<TerminalSessionInfo> {
        val sessions = LocalTerminalManager.sessions.value
        pruneClosedSessions(sessions)
        return sessions.map { s ->
            val lastExec = sessionExecutions[s.id]?.lastOrNull()
            TerminalSessionInfo(
                id = s.id,
                title = s.name,
                workingDirectory = s.workingDirectory,
                isSsh = s.isSsh,
                tmuxWindowIndex = s.tmuxWindowIndex,
                assignedPaneId = s.assignedPaneId,
                isExited = s.isExited.value,
                ptyCols = s.ptyCols,
                ptyRows = s.ptyRows,
                lastCommand = lastExec?.command,
                isCommandRunning = if (s.exitCode.value != null) false else lastExec?.isRunning
            )
        }
    }

    fun listSessionsJson(): JSONArray {
        val array = JSONArray()
        listSessions().forEach { array.put(it.toJsonObject()) }
        return array
    }

    /**
     * Finds a session by id or returns the active/first session.
     */
    fun getSession(sessionId: String? = null): LocalPtySession? {
        val sessions = LocalTerminalManager.sessions.value
        if (sessionId.isNullOrBlank()) {
            val activeId = LocalTerminalManager.activeSessionId.value
            return sessions.find { it.id == activeId } ?: sessions.firstOrNull()
        }
        return sessions.find { it.id == sessionId } ?: sessions.find { it.name.equals(sessionId, ignoreCase = true) }
    }

    // A supplied mutation target is always the actual session ID. An omitted target
    // retains the established active-terminal behavior; no title fallback for writes/signals.
    private fun getMutationSession(sessionId: String?): LocalPtySession? =
        if (sessionId == null) getSession() else LocalTerminalManager.sessions.value.firstOrNull {
            sessionId.isNotBlank() && it.id == sessionId
        }

    /**
     * Sends a command or keystrokes to a session.
     */
    suspend fun sendCommand(
        sessionId: String? = null,
        command: String,
        appendEnter: Boolean = true
    ): Result<Boolean> = withContext(Dispatchers.Main) {
        val session = getMutationSession(sessionId)
            ?: return@withContext Result.failure(Exception("Terminal session not found: $sessionId"))

        try {
            val transcriptLines = session.terminalSession.emulator?.screen?.getTranscriptText()?.lines()?.size ?: 0
            val record = TerminalExecutionRecord(
                command = command.trim(),
                startedAtMs = System.currentTimeMillis(),
                startLineOffset = transcriptLines,
                isRunning = null
            )

            val payload = if (appendEnter && !command.endsWith("\n") && !command.endsWith("\r")) {
                "$command\n"
            } else {
                command
            }
            check(session.writeToolInput(payload.toByteArray(Charsets.UTF_8))) { "Terminal input delivery unconfirmed" }
            pruneClosedSessions(LocalTerminalManager.sessions.value)
            val history = sessionExecutions.computeIfAbsent(session.id) { mutableListOf() }
            history.add(record)
            if (history.size > MAX_EXECUTIONS_PER_SESSION) {
                history.subList(0, history.size - MAX_EXECUTIONS_PER_SESSION).clear()
            }
            Result.success(true)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send command to terminal", e)
            Result.failure(e)
        }
    }

    /**
     * Sends raw control bytes (e.g. 0x03 for Ctrl+C, 0x04 for Ctrl+D, 0x1A for Ctrl+Z)
     */
    suspend fun sendControlKey(
        sessionId: String? = null,
        key: String // "SIGINT" (Ctrl+C), "EOF" (Ctrl+D), "SIGTSTP" (Ctrl+Z), etc.
    ): Result<Boolean> = withContext(Dispatchers.Main) {
        val session = getMutationSession(sessionId)
            ?: return@withContext Result.failure(Exception("Terminal session not found: $sessionId"))

        try {
            val bytes = when (key.uppercase()) {
                "CTRL+C", "SIGINT" -> byteArrayOf(0x03)
                "CTRL+D", "EOF" -> byteArrayOf(0x04)
                "CTRL+Z", "SIGTSTP" -> byteArrayOf(0x1A)
                "CTRL+\\", "SIGQUIT" -> byteArrayOf(0x1C)
                "ENTER" -> byteArrayOf(0x0D)
                "TAB" -> byteArrayOf(0x09)
                "ESCAPE", "ESC" -> byteArrayOf(0x1B)
                else -> error("Unsupported control key: $key")
            }
            check(session.writeToolInput(bytes)) { "Control key delivery unconfirmed" }
            Result.success(true)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reads terminal transcript text buffer.
     */
    suspend fun readTranscript(
        sessionId: String? = null,
        maxLines: Int = 100
    ): Result<String> = withContext(Dispatchers.Main) {
        val session = getSession(sessionId)
            ?: return@withContext Result.failure(Exception("Terminal session not found: $sessionId"))

        try {
            val em = session.terminalSession.emulator
            val transcript = em?.screen?.getTranscriptText() ?: ""
            val clean = ANSI_REGEX.replace(transcript, "")
            val lines = clean.lines()
            val limited = if (lines.size > maxLines) {
                lines.takeLast(maxLines).joinToString("\n")
            } else {
                clean
            }
            Result.success(limited)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read terminal transcript", e)
            Result.failure(e)
        }
    }

    /**
     * Reads structured execution data (last command and its direct output only).
     */
    suspend fun getLastExecution(
        sessionId: String? = null,
        maxLines: Int = 100
    ): Result<JSONObject> = withContext(Dispatchers.Main) {
        val session = getSession(sessionId)
            ?: return@withContext Result.failure(Exception("Terminal session not found: $sessionId"))

        try {
            val em = session.terminalSession.emulator
            val fullTranscript = em?.screen?.getTranscriptText() ?: ""
            val lastExec = sessionExecutions[session.id]?.lastOrNull()
            val outputText = terminalExecutionTail(fullTranscript, maxLines, lastExec?.startLineOffset ?: 0)

            val cleanOutput = ANSI_REGEX.replace(outputText, "").trim()

            val json = JSONObject().apply {
                put("session_id", session.id)
                put("session_title", session.name)
                put("working_directory", session.workingDirectory)
                put("last_command", lastExec?.command ?: "")
                put("is_running", if (session.exitCode.value != null) false else lastExec?.isRunning ?: JSONObject.NULL)
                put("execution_state", if (session.exitCode.value != null) "session_ended" else if (lastExec == null) "no_command" else "unknown")
                put("session_closed_or_disconnected", session.isExited.value)
                put("session_exit_code", session.exitCode.value ?: JSONObject.NULL)
                put("started_at_ms", lastExec?.startedAtMs ?: 0L)
                put("exit_code", lastExec?.exitCode ?: JSONObject.NULL)
                put("output", cleanOutput)
            }
            Result.success(json)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get last execution", e)
            Result.failure(e)
        }
    }

    /**
     * Kills a foreground process running in the terminal session (SIGINT/Ctrl+C, SIGTERM, or SIGKILL).
     */
    suspend fun killProcess(
        sessionId: String? = null,
        signal: String = "SIGINT"
    ): Result<Boolean> = withContext(Dispatchers.Main) {
        val session = getMutationSession(sessionId)
            ?: return@withContext Result.failure(Exception("Terminal session not found: $sessionId"))

        try {
            when (signal.uppercase()) {
                "SIGINT", "CTRL+C", "INT" ->
                    check(session.writeToolInput(byteArrayOf(0x03))) { "Interrupt key delivery unconfirmed" }
                "SIGQUIT", "CTRL+\\", "QUIT" ->
                    check(session.writeToolInput(byteArrayOf(0x1C))) { "Quit key delivery unconfirmed" }
                "SIGTSTP", "CTRL+Z", "SUSPEND" ->
                    check(session.writeToolInput(byteArrayOf(0x1A))) { "Suspend key delivery unconfirmed" }
                "SIGKILL", "KILL", "9", "SIGTERM", "TERM", "15" -> {
                    check(!session.isSsh && !session.externalEmulator) { "This terminal does not expose a native signal target; use an interrupt key or close the terminal explicitly" }
                    val pid = session.terminalSession.pid
                    check(!session.isExited.value && session.terminalSession.isRunning && pid > 0) { "Native terminal process not confirmed" }
                    android.os.Process.sendSignal(pid, if (signal.uppercase() in setOf("SIGKILL", "KILL", "9")) 9 else 15)
                }
                else -> error("Unsupported signal: $signal")
            }
            Result.success(true)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to kill process in terminal session", e)
            Result.failure(e)
        }
    }

    /**
     * Closes and removes the terminal session tab.
     */
    suspend fun closeSession(sessionId: String): Result<Boolean> = withContext(Dispatchers.Main) {
        try {
            require(sessionId.isNotBlank()) { "Exact terminal session ID required" }
            LocalTerminalManager.closeSessionNow(sessionId)
            Result.success(true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to close terminal session", e)
            Result.failure(e)
        }
    }

    /**
     * Spawns a new terminal tab/session.
     */
    suspend fun createSession(
        workingDir: String? = null,
        forceShell: String? = null
    ): Result<TerminalSessionInfo> = withContext(Dispatchers.Main) {
        val ctx = appContext ?: return@withContext Result.failure(Exception("Context not initialized"))
        try {
            val created = LocalTerminalManager.createNewSessionNow(ctx, workingDir, forceShell, null, null)
            Result.success(TerminalSessionInfo(
                id = created.id, title = created.name, workingDirectory = created.workingDirectory,
                isSsh = created.isSsh, tmuxWindowIndex = created.tmuxWindowIndex,
                assignedPaneId = created.assignedPaneId, isExited = created.isExited.value,
                ptyCols = created.ptyCols, ptyRows = created.ptyRows
            ))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/** Keep the existing logical-line rules without materializing the entire scrollback. */
internal fun terminalExecutionTail(text: String, maxLines: Int, startLineOffset: Int): String {
    require(maxLines >= 0) { "Requested element count $maxLines is less than zero." }
    if (maxLines == 0) return ""

    // A recorded offset can be invalid after scrollback is cleared/truncated.
    // As before, an invalid offset uses the whole available transcript.
    var from = 0
    var skip = startLineOffset
    if (skip > 0) for (i in text.indices) {
        val c = text[i]
        if (c == '\r' || c == '\n' && (i == 0 || text[i - 1] != '\r')) {
            if (--skip == 0) {
                from = i + if (c == '\r' && i < text.lastIndex && text[i + 1] == '\n') 2 else 1
                break
            }
        }
    }

    var i = text.lastIndex
    var remaining = maxLines
    while (i >= from) {
        val c = text[i]
        if (c == '\r' || c == '\n') {
            if (--remaining == 0) {
                from = i + 1
                break
            }
            if (c == '\n' && i > from && text[i - 1] == '\r') i--
        }
        i--
    }
    return text.substring(from).replace("\r\n", "\n").replace('\r', '\n')
}
