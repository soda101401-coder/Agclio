package com.agclio.data.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

object LocalTerminalManager {
    internal const val TAG = "AgclioTerminal"
    internal const val TMUX_SESSION_NAME = "antigem"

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

    internal val _sessions = MutableStateFlow<List<LocalPtySession>>(emptyList())
    val sessions: StateFlow<List<LocalPtySession>> = _sessions.asStateFlow()

    internal val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    internal val _isSyncingTmux = MutableStateFlow(false)
    val isSyncingTmux: StateFlow<Boolean> = _isSyncingTmux.asStateFlow()

    internal val managerScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    internal val hostedCreation = Mutex()
    internal val localCreation = Mutex()
    internal val terminalClose = Mutex()

    internal val _restoreStatus = MutableStateFlow<String?>(null)
    val restoreStatus: StateFlow<String?> = _restoreStatus.asStateFlow()

    internal val hostedPtyKinds = setOf(
        RuntimeHostKind.ANDROID_PTY,
        RuntimeHostKind.LINUX_PTY,
        RuntimeHostKind.TERMUX_PTY
    )

    private const val PREFS_NAME = "anti_gem_terminal_prefs"
    private const val KEY_LAST_ACTIVE_TMUX_INDEX = "last_active_tmux_window_index"

    internal fun saveLastActiveTmuxIndex(context: Context, winIndex: Int) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putInt(KEY_LAST_ACTIVE_TMUX_INDEX, winIndex).apply()
            Log.d(TAG, "[Manager] Persisted last active tmux index: $winIndex")
        } catch (e: Exception) {
            Log.w(TAG, "[Manager] Failed to persist last active tmux index", e)
        }
    }

    internal fun getLastActiveTmuxIndex(context: Context): Int? {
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
    ): LocalPtySession = openDedicatedSessionImpl(
        context,
        id,
        title,
        tmuxSessionName,
        workingDirectory,
        command,
        localRuntime,
        environment
    )

    suspend fun getOrCreateOrRestoreSessions(context: Context): List<LocalPtySession> =
        getOrCreateOrRestoreSessionsImpl(context)

    fun openAndroidTerminal(context: Context) = openAndroidTerminalImpl(context)

    /** Explicit Termux entry, independent of the selected Agent environment. */
    fun openTermuxTerminal(context: Context) = openTermuxTerminalImpl(context)

    /** Default entry: choose a compatible executor within the requested distro.
     * Pin the actual choice before launching; never switch to another environment. */
    fun openDefaultLinuxTerminal(context: Context, distro: LinuxTerminalRuntime) =
        openDefaultLinuxTerminalImpl(context, distro)

    /** Independent Linux terminal; no Termux executable or PRoot-Distro state. */
    fun openStandaloneLinuxTerminal(
        context: Context,
        distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy? = null
    ) = openStandaloneLinuxTerminalImpl(context, distro, policy)

    /** Explicit guest directory entry. The existing service-owned PTY interprets
     * cwd in the selected guest; never resolve an absolute link as a host path. */
    fun openLinuxSystemDirectory(
        context: Context,
        distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy,
        path: String
    ) = openLinuxSystemDirectoryImpl(context, distro, policy, path)

    /** Explicit persistent session; shares the same environment use lease as Agent stdio. */
    fun openPersistentLinuxTerminal(
        context: Context,
        distro: LinuxTerminalRuntime,
        policy: LinuxExecPolicy? = null
    ) = openPersistentLinuxTerminalImpl(context, distro, policy)

    /** Open an explicit local Linux tab without switching the global Agent environment. */
    fun openLinuxTerminal(
        context: Context,
        distro: LinuxTerminalRuntime,
        executor: LinuxExecutor = LinuxExecutor.CREST
    ) = openLinuxTerminalImpl(context, distro, executor)

    fun createNewSession(
        context: Context,
        workingDir: String? = null,
        forceShell: String? = null,
        initialCommand: String? = null,
        sessionTitle: String? = null
    ) {
        managerScope.launch {
            try { createNewSessionNow(context, workingDir, forceShell, initialCommand, sessionTitle) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (_sessions.value.isEmpty()) _restoreStatus.value = failure.message ?: "终端启动未确认"
                android.widget.Toast.makeText(context.applicationContext, failure.message ?: "终端启动未确认", android.widget.Toast.LENGTH_LONG).show()
            }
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
        managerScope.launch {
            try { closeSessionNow(id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                com.agclio.data.remote.DataUiBridge.showToast(failure.message ?: "终端关闭未确认", true, false)
            }
        }
    }

    internal suspend fun closeSessionNow(id: String) = terminalClose.withLock { closeSessionImpl(id) }

    fun closeAll() = closeAllImpl()

    /** Application exit detaches SSH terminals, without killing remote tmux tasks. */
    fun detachForAppExit() = detachForAppExitImpl()
}
