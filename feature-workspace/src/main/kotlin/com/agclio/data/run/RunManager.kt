package com.agclio.data.run

import android.content.Context
import android.util.Log
import com.termux.terminal.TerminalBuffer
import com.agclio.data.ide.shellQuote
import com.agclio.data.local.LocalPtySession
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RunProcessHost
import com.agclio.data.local.RuntimeHostSnapshot
import com.agclio.data.local.RuntimeHostPhase
import com.agclio.data.local.AgentPersistentStorage
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.preferences.SshConnectionSettings
import com.agclio.data.webpreview.DesignTarget
import com.agclio.data.webpreview.WebPreviewBinding
import com.agclio.data.webpreview.WebPreviewSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class RunStatus { RUNNING, SUCCEEDED, FAILED, STOPPED, UNKNOWN }

/** One command started from the Run panel or the IDE's Run button. Restarting keeps the id, with a new session. */
data class RunEntry(
    val id: String,
    val name: String,
    val command: String,
    val folder: String,
    val session: LocalPtySession?,
    val status: RunStatus = RunStatus.RUNNING,
    val exitCode: Int? = null,
    val startedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null,
    /** "panel" or "ide": the IDE closes its own runs when its runner sheet closes. */
    val origin: String = "panel",
    /** Remote runs: the tmux session on the server the command runs in. */
    val tmuxName: String? = null,
    val previewBinding: WebPreviewBinding? = null,
    val attemptId: String = UUID.randomUUID().toString(),
    val owner: String = "",
    val hostTicket: RunProcessHost.Ticket? = null,
    val executionId: String? = session?.executionId,
    val editorWorkspaceKey: String? = null,
    val resultSeen: Boolean = false,
) {
    fun previewSource(url: String): WebPreviewSource? {
        val binding = previewBinding ?: return null
        val initialSession = session ?: return null
        if (initialSession.runtime?.id != binding.target.runtimeId || initialSession.workingDirectory != binding.target.cwd || !binding.isCurrent()) return null
        return WebPreviewSource(binding, id, url) {
            RunManager.find(id)?.let { live ->
                live.session === initialSession && live.status == RunStatus.RUNNING &&
                    !initialSession.isExited.value
            } == true
        }.takeIf { it.matchesOrigin(url) }
    }
}

/**
 * Owns every run, independent of any screen: the Run panel, its minimized bubble and the IDE only show these. A run
 * keeps going while the panel is hidden; the app's foreground service (AgclioService) keeps the process alive.
 *
 * Local runs execute `bash -c` in the command's folder and end with the command, so the session's exit status is
 * the command's. Remote runs (server mode / a PC that allows a shell) type the command into their own tmux session
 * over SSH, print a marker with the exit code and exit.
 */
object RunManager {
    private const val TAG = "RunManager"
    private val EXIT_MARKER = Regex("""\[agclio-run exit (\d+)\]""")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _runs = MutableStateFlow<List<RunEntry>>(emptyList())
    val runs: StateFlow<List<RunEntry>> = _runs.asStateFlow()

    private val all = MutableStateFlow<List<RunEntry>>(emptyList())
    private val storeLock = Mutex()
    private var store: RunRecords? = null
    private var initialized: CompletableDeferred<Unit>? = null
    private var selectedOwner: String? = null
    private val changing = mutableSetOf<String>()

    private val watchers = ConcurrentHashMap<String, Job>()
    private val stopRequested = ConcurrentHashMap.newKeySet<String>()

    // A build keeps the CPU awake while it runs (the Run screen also keeps the screen on while it is in front)
    private var appContext: Context? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    init {
        scope.launch {
            all.collect { list -> syncWakeLock(list.any { it.hostTicket == null && it.status == RunStatus.RUNNING }) }
        }
    }

    private fun syncWakeLock(running: Boolean) {
        if (running && wakeLock?.isHeld != true) {
            val ctx = appContext ?: return
            runCatching {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
                wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Agclio:run").apply {
                    setReferenceCounted(false)
                    acquire(3 * 60 * 60 * 1000L)
                }
            }.onFailure { Log.w(TAG, "wake lock: ${it.message}") }
        } else if (!running) {
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            wakeLock = null
        }
    }

    /** Start loading host-owned records off Main; no command is replayed. */
    fun initialize(context: Context) {
        if (initialized != null) return
        val app = context.applicationContext
        appContext = app
        val ready = CompletableDeferred<Unit>()
        initialized = ready
        scope.launch {
            try {
                val records = RunRecords(app)
                all.value = withContext(Dispatchers.IO) { records.read() }
                RunPanel.restoreSeen(all.value)
                store = records
                selectedOwner = runOwner(app)
                publish()
                ready.complete(Unit)
                // Earlier direct supervised runs can contribute a true exit, not a live attach.
                for (row in all.value.filter { it.hostTicket == null && it.status == RunStatus.UNKNOWN && it.executionId != null }) {
                    val exit = RunProcessHost.previousDirectExit(app, checkNotNull(row.executionId)) ?: continue
                    val status = when (exit.phase) {
                        com.agclio.data.local.RuntimeExecutionPhase.CANCELLED -> RunStatus.STOPPED
                        com.agclio.data.local.RuntimeExecutionPhase.EXITED -> if (exit.exitCode == 0) RunStatus.SUCCEEDED else RunStatus.FAILED
                        com.agclio.data.local.RuntimeExecutionPhase.FAILED -> RunStatus.FAILED
                        else -> continue
                    }
                    replace(all.value.map { if (it.id == row.id && it.attemptId == row.attemptId && it.status == RunStatus.UNKNOWN)
                        it.copy(status = status, exitCode = exit.exitCode, resultSeen = false) else it })
                    persistLater()
                }
                val auth = AuthPreferences.getInstance(app)
                launch {
                    combine(AgentPersistentStorage.observeActiveProfile(app), auth.observeRemoteMode(),
                        auth.observeBridgeEndpoints(), auth.observeRemoteRequestHeaders(), auth.sshSettings) { _, _, _, _, _ -> runOwner(app) }
                        .collect { owner ->
                            selectedOwner = owner
                            publish()
                            reconcile(app, RunProcessHost.snapshots.value)
                        }
                }
                launch {
                    RunProcessHost.snapshots.collect { observed -> reconcile(app, observed) }
                }
                if (all.value.any { it.hostTicket != null && it.status == RunStatus.UNKNOWN }) {
                    runCatching { RunProcessHost.connect(app) }
                }
            } catch (cancelled: CancellationException) { ready.cancel(); throw cancelled }
            catch (failure: Exception) {
                Log.w(TAG, "Run records could not be restored", failure)
                ready.completeExceptionally(failure)
            }
        }
    }

    suspend fun refresh(context: Context) {
        initialize(context)
        try { checkNotNull(initialized).await() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return }
        if (_runs.value.any { it.hostTicket != null && it.status == RunStatus.UNKNOWN })
            runCatching { RunProcessHost.connect(context.applicationContext) }
        reconcile(context.applicationContext, RunProcessHost.snapshots.value)
    }

    private fun publish() { _runs.value = all.value.filter { selectedOwner != null && it.owner == selectedOwner } }
    private fun replace(rows: List<RunEntry>) { all.value = rows; publish() }

    private suspend fun persist() = withContext(Dispatchers.IO) {
        storeLock.withLock { store?.write(all.value) }
    }
    private fun persistLater() {
        scope.launch { runCatching { persist() }.onFailure { Log.w(TAG, "Run record write failed", it) } }
    }

    private suspend fun reconcile(app: Context, snapshot: RuntimeHostSnapshot?) {
        for (old in all.value.filter { it.hostTicket != null && it.status in setOf(RunStatus.RUNNING, RunStatus.UNKNOWN) }) {
            val receipt = RunProcessHost.receipt(app, checkNotNull(old.hostTicket), snapshot)
            val current = all.value.firstOrNull { it.id == old.id && it.attemptId == old.attemptId &&
                it.status in setOf(RunStatus.RUNNING, RunStatus.UNKNOWN) } ?: continue
            if (snapshot != RunProcessHost.snapshots.value) continue
            var next = current.projectReceipt(receipt, snapshot?.generation)
            // The UI must not attach to a stale generation or another user's scope.
            if (next.status != RunStatus.UNKNOWN && next.session == null && next.owner == selectedOwner &&
                next.owner == runOwner(app) && receipt != null && snapshot?.generation == next.hostTicket?.generation) {
                next = next.copy(session = runCatching { RunProcessHost.attach(app, checkNotNull(next.hostTicket),
                    receipt, next.folder, next.name) }.getOrNull())
            }
            if (next != current) {
                replace(all.value.map { if (it.id == next.id && it.attemptId == next.attemptId) next else it })
                persistLater()
            }
        }
    }

    fun find(id: String): RunEntry? = _runs.value.find { it.id == id && appContext?.let(::runOwner) == it.owner }

    suspend fun start(
        context: Context, name: String, command: String, folder: String, origin: String = "panel",
        designTarget: DesignTarget? = null,
        editorWorkspaceKey: String? = null,
    ): RunEntry {
        initialize(context)
        checkNotNull(initialized).await()
        val app = context.applicationContext
        val id = UUID.randomUUID().toString()
        changing.add(id)
        try { return launchAttempt(app, id, name, command, folder, origin, designTarget?.let(WebPreviewBinding::capture), editorWorkspaceKey) }
        finally { changing.remove(id) }
    }

    private suspend fun launchAttempt(
        app: Context, id: String, name: String, command: String, folder: String, origin: String,
        binding: WebPreviewBinding?, editorWorkspaceKey: String?,
    ): RunEntry {
        val owner = checkNotNull(runOwner(app)) { "Run profile unavailable" }
        val attempt = UUID.randomUUID().toString()
        val sshSettings = readRunSshSettings(app)
        val profile = checkNotNull(AgentPersistentStorage.activeProfileOrNull(app)) { "Run profile unavailable" }
        val ticket = if (sshSettings == null && RunProcessHost.supported(app)) RunProcessHost.prepare(app, attempt, profile) else null
        check(owner == runOwner(app)) { "Run owner changed before launch" }
        selectedOwner = owner
        val previous = all.value.firstOrNull { it.id == id }
        check(previous?.hostTicket == null || previous.hostTicket.runtimeId == ticket?.runtimeId) { "Run runtime changed" }
        val entry = RunEntry(id, name, command, folder, null, RunStatus.UNKNOWN,
            origin = origin, previewBinding = binding, attemptId = attempt, owner = owner, hostTicket = ticket, editorWorkspaceKey = editorWorkspaceKey)
        replace(all.value.filterNot { it.id == id } + entry)
        try {
            // Persist exact attempt before admission. A crash never submits the command again.
            persist()
        } catch (failure: Exception) {
            replace(all.value.filterNot { it.id == id && it.attemptId == attempt } + listOfNotNull(previous))
            throw failure
        }
        check(owner == runOwner(app)) { "Run owner changed before launch" }
        val result = if (ticket != null) {
            val header = "printf '\\033[1;32m▶ %s\\033[0m\\n' ${shellQuote(command)}"
            val receipt = RunProcessHost.launch(app, ticket, folder.takeIf(String::isNotBlank), "$header\n$command")
            val observed = entry.projectReceipt(receipt, RunProcessHost.snapshots.value?.generation)
            observed.copy(session = all.value.firstOrNull { it.id == id && it.attemptId == attempt }?.session
                ?: receipt?.takeIf { owner == runOwner(app) }?.let { RunProcessHost.attach(app, ticket, it, folder, name) })
        } else {
            val (session, tmux) = createSession(app, attempt, name, command, folder, sshSettings)
            entry.copy(session = session, tmuxName = tmux, status = RunStatus.RUNNING, executionId = session.executionId)
        }
        val live = all.value.firstOrNull { it.id == id && it.attemptId == attempt }
        if (live == null) {
            result.session?.close()
            return result.copy(status = RunStatus.UNKNOWN)
        }
        // A very fast native exit or earlier subscription can already have projected a later receipt.
        val projected = if (live.status != RunStatus.UNKNOWN && ticket != null) live.copy(session = live.session ?: result.session)
            else result
        if (result.session != null && projected.session !== result.session) result.session.close()
        replace(all.value.map { if (it.id == id && it.attemptId == attempt) projected else it })
        if (ticket == null && projected.session != null) watch(projected)
        persistLater()
        return projected
    }

    /** Explicit restart; unknown/live old attempts are never silently duplicated. */
    suspend fun restart(context: Context, id: String) {
        val old = find(id) ?: return
        if (!changing.add(id)) return
        try {
            if (old.status == RunStatus.RUNNING || old.status == RunStatus.UNKNOWN && old.hostTicket?.generation == RunProcessHost.snapshots.value?.generation && old.hostTicket != null) {
                if (old.hostTicket != null) {
                    check(RunProcessHost.stop(context, old.hostTicket)) { "Previous run stop not confirmed" }
                    reconcile(context, RunProcessHost.snapshots.value)
                } else {
                    if (old.status == RunStatus.UNKNOWN) return
                    kill(old)
                    val session = old.session ?: return
                    if (kotlinx.coroutines.withTimeoutOrNull(15_000) { session.isExited.first { it } } != true) return
                }
            }
            if (find(id)?.attemptId != old.attemptId) return
            watchers.remove(id)?.cancel()
            old.session?.close()
            stopRequested.remove(old.attemptId)
            launchAttempt(context.applicationContext, id, old.name, old.command, old.folder, old.origin, old.previewBinding, old.editorWorkspaceKey)
        } finally { changing.remove(id) }
    }

    /** Ctrl+C first; the host's actual terminal receipt decides final status. */
    fun stop(id: String) {
        val entry = find(id) ?: return
        if (entry.status != RunStatus.RUNNING) return
        stopRequested.add(entry.attemptId)
        runCatching { entry.session?.write("\u0003") }
        scope.launch {
            delay(2500)
            val now = all.value.firstOrNull { it.id == id && it.attemptId == entry.attemptId && it.status == RunStatus.RUNNING } ?: return@launch
            if (now.hostTicket != null) {
                appContext?.let { app ->
                    runCatching { RunProcessHost.stop(app, now.hostTicket) }
                    reconcile(app, RunProcessHost.snapshots.value)
                }
            } else if (find(id)?.attemptId == now.attemptId) kill(now)
        }
    }

    /** Forget only this tab; a hosted live run must confirm stop before being forgotten. */
    fun remove(id: String) {
        val entry = find(id) ?: return
        if (!changing.add(id)) return
        scope.launch {
            try {
                if (entry.hostTicket != null && entry.status in setOf(RunStatus.RUNNING, RunStatus.UNKNOWN)) {
                    val app = appContext ?: return@launch
                    if (entry.status == RunStatus.RUNNING && !runCatching { RunProcessHost.stop(app, entry.hostTicket) }.getOrDefault(false))
                        return@launch
                    if (entry.status == RunStatus.UNKNOWN && RunProcessHost.snapshots.value?.generation == entry.hostTicket.generation &&
                        !runCatching { RunProcessHost.stop(app, entry.hostTicket) }.getOrDefault(false)) return@launch
                } else if (entry.status == RunStatus.RUNNING) {
                    kill(entry)
                    if (entry.tmuxName != null) return@launch // remote exit remains unknown until independently observed
                    val session = entry.session ?: return@launch
                    if (kotlinx.coroutines.withTimeoutOrNull(15_000) { session.isExited.first { it } } != true) return@launch
                }
                if (find(id)?.attemptId != entry.attemptId) return@launch
                watchers.remove(id)?.cancel()
                entry.session?.close()
                stopRequested.remove(entry.attemptId)
                replace(all.value.filterNot { it.id == id && it.attemptId == entry.attemptId })
                persistLater()
            } finally { changing.remove(id) }
        }
    }

    internal fun markResultsSeen(ids: Set<String>) {
        val next = all.value.map { row ->
            if (!row.resultSeen && RunPanel.key(row) in ids && row.status != RunStatus.RUNNING) row.copy(resultSeen = true)
            else row
        }
        if (next != all.value) { replace(next); persistLater() }
    }

    /** The last [maxLines] lines the run printed, for handing a failure to the chat. Call on the main thread. */
    fun recentOutput(id: String, maxLines: Int = 80): String {
        val entry = find(id) ?: return ""
        val lines = runCatching {
            val emulator = entry.session?.terminalSession?.emulator ?: return@runCatching emptyList()
            recentRunOutputLines(emulator.screen, emulator.mColumns, emulator.mRows, maxLines)
        }.getOrDefault(emptyList())
        return lines.takeLast(maxLines).joinToString("\n")
    }

    private fun watch(entry: RunEntry) {
        val session = entry.session ?: return
        watchers[entry.id] = scope.launch {
            if (entry.tmuxName != null) {
                // The SSH side may not report the tmux session ending: also look for the exit marker on screen
                while (!session.isExited.value) {
                    val code = markerOnScreen(session)
                    if (code != null) {
                        finish(entry, code)
                        runCatching { session.close() }
                        if (find(entry.id)?.attemptId == entry.attemptId) com.agclio.data.remote.RemoteServerManager.killTmuxSession(entry.tmuxName)
                        return@launch
                    }
                    delay(1500)
                }
                finish(entry, markerOnScreen(session))
                if (find(entry.id)?.attemptId == entry.attemptId) com.agclio.data.remote.RemoteServerManager.killTmuxSession(entry.tmuxName)
            } else {
                session.isExited.first { it }
                val code = runCatching { session.terminalSession.let { if (!it.isRunning) it.exitStatus else null } }.getOrNull()
                finish(entry, code)
            }
        }
    }

    private fun finish(entry: RunEntry, code: Int?) {
        val status = when {
            entry.attemptId in stopRequested && code != null -> RunStatus.STOPPED
            code == 0 -> RunStatus.SUCCEEDED
            code != null -> RunStatus.FAILED
            else -> RunStatus.UNKNOWN
        }
        replace(all.value.map {
                if (it.id == entry.id && it.attemptId == entry.attemptId && it.status == RunStatus.RUNNING) {
                    it.copy(status = status, exitCode = code, resultSeen = false, finishedAt = System.currentTimeMillis().takeIf { code != null })
                } else it
            })
        persistLater()
    }

    private fun markerOnScreen(session: LocalPtySession): Int? = runCatching {
        val emulator = session.terminalSession.emulator ?: return null
        val screen = emulator.screen
        val top = -minOf(20, screen.activeTranscriptRows)
        val text = screen.getSelectedText(0, top, emulator.mColumns, emulator.mRows - 1)
        EXIT_MARKER.findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
    }.getOrNull()

    private fun kill(entry: RunEntry, markStopped: Boolean = true) {
        if (entry.tmuxName != null) {
            runCatching { entry.session?.close() }
            if (find(entry.id)?.attemptId == entry.attemptId) com.agclio.data.remote.RemoteServerManager.killTmuxSession(entry.tmuxName)
        } else {
            entry.session?.let(::killTree)
        }
        if (markStopped) {
            stopRequested.add(entry.attemptId)
            if (entry.tmuxName != null) finish(entry, null)
        }
    }

    /**
     * LocalPtySession.close() only kills the shell, so anything the command started (Gradle, Metro, servers) would keep
     * running. The process tree is read from /proc before the shell dies, since its children are re-parented after.
     */
    fun killTree(session: LocalPtySession) {
        val rootPid = runCatching { session.terminalSession.pid }.getOrDefault(0)
        if (rootPid > 0) {
            val children = mutableMapOf<Int, MutableList<Int>>()
            java.io.File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                val stat = runCatching { java.io.File(dir, "stat").readText() }.getOrNull() ?: return@forEach
                val ppid = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull() ?: return@forEach
                children.getOrPut(ppid) { mutableListOf() }.add(pid)
            }
            val queue = ArrayDeque(listOf(rootPid))
            while (queue.isNotEmpty()) {
                children[queue.removeFirst()]?.forEach { pid ->
                    runCatching { android.os.Process.sendSignal(pid, 9) }
                    queue.addLast(pid)
                }
            }
        }
        session.close()
    }

    // UI may use a synchronous projection, but dispatch must use the selected persisted SSH target.
    private suspend fun readRunSshSettings(context: Context): SshConnectionSettings? {
        if (!AuthPreferences.remoteShell) return null
        val connection = RustPublicServices.editorConnectionScope()
        val settings = AuthPreferences.getInstance(context).sshSettings.first()
        check(AuthPreferences.remoteShell && RustPublicServices.editorConnectionScope() == connection) {
            "Run connection changed before launch"
        }
        return settings
    }

    private fun createSession(
        context: Context, id: String, name: String, command: String, folder: String,
        sshSettings: SshConnectionSettings?,
    ): Pair<LocalPtySession, String?> {
        val dir = folder.takeIf { it.isNotBlank() }
        val header = "printf '\\033[1;32m▶ %s\\033[0m\\n' ${shellQuote(command)}"
        if (sshSettings != null) {
            val (host, port, user, pass) = sshSettings
            val tmux = "agclio-run-" + id.take(8)
            val cd = if (dir != null) "cd ${shellQuote(dir)} || exit 1; " else ""
            // Typed into the session's shell: the exit marker carries the code, then the shell (and the tmux session) ends
            val typed = "$cd$header; $command\n__rc=\$?; printf '\\n[agclio-run exit %d]\\n' \$__rc; exit \$__rc"
            Log.d(TAG, "remote run $name in $dir (tmux $tmux)")
            val session = LocalPtySession(
                id = "run_$id",
                initialTitle = name,
                context = context,
                isSsh = true,
                sshHost = host,
                sshPort = port,
                sshUser = user,
                sshPass = pass,
                tmuxSessionName = tmux,
                initialCommand = typed,
                showExitNotice = false
            )
            return session to tmux
        }
        val cd = if (dir != null) "cd ${shellQuote(dir)} || exit 1\n" else ""
        Log.d(TAG, "run $name in $dir")
        val session = LocalPtySession(
            id = "run_$id",
            initialTitle = name,
            context = context,
            forceShell = "bash",
            initialWorkingDir = dir,
            initialCommand = "$header\n$command",
            execShellAfterCommand = false,
            showExitNotice = false
        )
        return session to null
    }
}

/** The Run screen's state: whether it is in front, which run it shows, and text handed to the chat. */
object RunPanel {
    /** True while the Run screen is the one on display (MainActivity sets it). */
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** Asks MainActivity to switch to the Run screen (chat header, IDE menu, the bubble). */
    private val _openRequests = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val openRequests: kotlinx.coroutines.flow.SharedFlow<Unit> = _openRequests

    /** The run whose terminal the screen shows. */
    val selectedRunId = MutableStateFlow<String?>(null)

    /** A folder the screen should switch to when it opens (the IDE opens it on its project). */
    val requestedFolder = MutableStateFlow<String?>(null)

    /** Text for the chat's message box ("Send to chat"); the chat takes it and sets this back to null. */
    val chatHandoff = MutableStateFlow<String?>(null)
    val designHandoff = MutableStateFlow<com.agclio.data.webpreview.DesignHandoff?>(null)

    /** Finished runs whose result the user has seen (the bubble stops showing them). */
    private val _seen = MutableStateFlow<Set<String>>(emptySet())
    val seen: StateFlow<Set<String>> = _seen.asStateFlow()

    fun show(runId: String? = null, folder: String? = null) {
        if (runId != null) selectedRunId.value = runId
        if (!folder.isNullOrBlank()) requestedFolder.value = folder
        _openRequests.tryEmit(Unit)
    }

    fun setVisible(visible: Boolean) {
        _visible.value = visible
        if (visible) markSeen()
    }

    fun markSeen() {
        val shown = RunManager.runs.value.filter { it.status != RunStatus.RUNNING }.map(::key).toSet()
        _seen.value = _seen.value + shown
        RunManager.markResultsSeen(shown)
    }

    internal fun restoreSeen(rows: List<RunEntry>) {
        _seen.value += rows.filter { it.resultSeen }.map(::key)
    }

    /** One run attempt (a restart is a new attempt with a new result). */
    fun key(run: RunEntry) = run.id + "@" + run.attemptId + "@" + run.status.name
}


internal fun recentRunOutputLines(screen: TerminalBuffer, columns: Int, rows: Int, maxLines: Int): List<String> {
    fun lines(text: String) = text.lines().map { it.trimEnd() }.dropLastWhile { it.isBlank() }
    val first = -screen.activeTranscriptRows
    // Include the visible screen in case its bottom rows are blank. One extra
    // output line proves the returned tail is unaffected by the leading trim.
    val start = (-maxLines.toLong() - 1).coerceAtLeast(first.toLong()).toInt()
    if (maxLines > 0 && columns > 0 && rows > 0 && start > first) {
        // Match Termux getTranscriptTextWithoutJoinedLines(): no join, full
        // width, Java String.trim() at both ends before per-line trimming.
        val tail = lines(screen.getSelectedText(0, start, columns, rows - 1, false).trim { it <= ' ' })
        if (tail.size > maxLines) return tail
    }
    return lines(screen.transcriptTextWithoutJoinedLines)
}
