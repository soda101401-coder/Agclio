package com.agclio.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class TerminalTmuxTarget(val id: String, val window: Boolean) {
    fun closeCommand(): String = if (window) "kill-window -t $id\n" else "kill-pane -t $id\n"
}

internal fun terminalTmuxTarget(window: String?, pane: String?): TerminalTmuxTarget? =
    if (window != null) window.takeIf { it.matches(Regex("@[0-9]+")) }?.let { TerminalTmuxTarget(it, true) }
    else pane?.takeIf { it.matches(Regex("%[0-9]+")) }?.let { TerminalTmuxTarget(it, false) }

internal fun terminalServerIdentity(pid: String?, start: String?): String? =
    if (pid?.toLongOrNull()?.let { it > 0 } == true && start?.toLongOrNull()?.let { it > 0 } == true) "$pid:$start" else null

/** The creation command emits a unique native receipt; unrelated hook/list output cannot select a tab. */
internal fun terminalCreationReceipt(output: String, token: String): String? =
    output.lineSequence().filter { it.startsWith("$token|") }.singleOrNull()?.removePrefix("$token|")
        ?.takeIf { it.split('|').size >= 7 }

internal fun terminalShellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

/** Receipt belongs to the same live control stream, never a fresh tmux server. */
internal class TerminalTmuxClose {
    private var pending: Pair<String, CompletableDeferred<Boolean>>? = null

    @Synchronized fun begin(target: TerminalTmuxTarget): CompletableDeferred<Boolean> {
        check(pending == null)
        return CompletableDeferred<Boolean>().also { pending = target.id to it }
    }

    @Synchronized fun complete(id: String) {
        pending?.takeIf { it.first == id }?.second?.complete(true)
    }

    @Synchronized fun clear(receipt: CompletableDeferred<Boolean>) {
        if (pending?.second === receipt) pending = null
    }
}

internal suspend fun LocalPtySession.closeTmuxTarget(): Boolean {
    val target = terminalTmuxTarget(assignedWindowId, assignedPaneId) ?: return false
    val receipt = tmuxClose.begin(target)
    return try {
        val written = withContext(Dispatchers.IO) {
            synchronized(sshWriteLock) {
                val stream = sshOut
                if (isExited.value || confirmedTmuxServer == null || !tmuxParser.isControlModeActive ||
                    sshChannel?.isConnected != true || stream == null ||
                    terminalTmuxTarget(assignedWindowId, assignedPaneId) != target) false
                else {
                    stream.write(target.closeCommand().toByteArray(Charsets.UTF_8))
                    stream.flush()
                    true
                }
            }
        }
        written && withTimeoutOrNull(5_000) { receipt.await() } == true
    } finally { tmuxClose.clear(receipt) }
}
