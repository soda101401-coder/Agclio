package ai.antigem.ui.chat

import androidx.compose.ui.text.input.TextFieldValue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Explicit outcome of [ChatViewModel.sendMessage].
 *
 * Callers must only clear the active input buffer and draft when [SUBMITTED] is delivered;
 * [REJECTED] and [CANCELLED_ORIGIN_CHANGED] preserve the user's draft intact.
 */
enum class SendMessageResult {
    /** Backend took ownership of the submission, not necessarily native acceptance. */
    SUBMITTED,
    /** Message is waiting for in-flight attachment uploads; final outcome will be reported asynchronously. */
    QUEUED_FOR_UPLOAD,
    /** An explicit ACP first send is waiting for its current connection and is not yet on the wire. */
    QUEUED_FOR_CONNECTION,
    /** Message was rejected before dispatch (e.g. blank payload with no attachments or backend failure). */
    REJECTED,
    /** In-flight attachment upload finished, but conversation/agent/host changed so auto-send was cancelled. */
    CANCELLED_ORIGIN_CHANGED
}

/**
 * Snapshot of the destination context when a send was initiated, used to detect conversation,
 * agent, or host switches while waiting for asynchronous attachment uploads.
 */
internal data class SendOriginSnapshot(
    val conversationId: String?,
    val agentName: String?,
    val paseo: Boolean,
    val hostKey: String,
    val workspaceUri: String? = null,
    val acpProvider: String? = null,
    val cloud: Boolean = false,
    val terminalBoundary: Long = 0,
    val attachmentIds: Set<String> = emptySet(),
    val cloudProjectId: String? = null,
    val draftSessionId: String? = null,
) {
    fun matchesDestination(other: SendOriginSnapshot): Boolean = this == other
}

/** Pin the exact active user/host/profile context during a handoff review. */
internal data class HandoffDestinationFence(val historyScope: String, val origin: SendOriginSnapshot, val authFence: String) {
    fun matches(scope: String, current: SendOriginSnapshot, auth: String): Boolean =
        historyScope == scope && origin.matchesDestination(current) && authFence == auth
}

/**
 * Lightweight, **in-memory only** per-conversation draft store scoped to [ChatViewModel].
 *
 * Drafts survive conversation switches and screen transitions within the process lifetime,
 * and are intentionally NOT persisted to disk.
 *
 * Each conversation key carries a monotonic version counter bumped on [clear] and [promote]
 * so a delayed debounced write captured before a send-clear cannot resurrect stale text.
 */
internal class ChatDraftStore(
    readPending: () -> Map<String, String> = { emptyMap() },
    private val persistPending: (String, String?) -> Boolean = { _, _ -> true },
) {
    // Only unconfirmed editor input. The Rust timeline remains authoritative.
    private val pending = readPending().toMutableMap()
    private val inFlight = mutableSetOf<String>()
    private val presented = mutableSetOf<String>()

    @Synchronized fun stagePending(scope: String, text: String): String {
        val superseded = pending.keys.filter { it in presented && it !in inFlight && pending[it]?.startsWith("$scope\n") == true }
        // Re-submitting an unchanged restored editor recovery row is the same
        // logical intent. Reuse its receipt ID rather than create a duplicate.
        val existing=superseded.singleOrNull{pending[it]=="$scope\n$text"}
        if(existing!=null){ inFlight.add(existing); return existing }
        val id = "${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}"
        val row = "$scope\n$text"
        check(persistPending(id, row)) { "Pending input could not be saved" }
        pending[id] = row
        inFlight.add(id)
        // Explicit user submit supersedes recovered inputs only after the new raw input is durable.
        superseded.forEach { old -> if (persistPending(old, null)) { pending.remove(old); presented.remove(old) } }
        return id
    }

    @Synchronized fun bindPending(id: String?, scope: String) {
        if (id == null) return
        val row = pending[id] ?: return
        val next = "$scope\n${row.substringAfter('\n')}"
        if (persistPending(id, next)) pending[id] = next
    }

    @Synchronized fun pendingOriginal(id: String?): String? = id?.let { pending[it]?.substringAfter('\n') }

    @Synchronized fun markPendingPresented(id: String?) { if (id != null && pending.containsKey(id)) presented.add(id) }
    @Synchronized fun hasRestorablePending(scope: String): Boolean = pending.any { (id, raw) -> id !in inFlight && raw.startsWith("$scope\n") }

    @Synchronized fun releasePending(id: String?) { if (id != null) inFlight.remove(id) }

    @Synchronized fun confirmPending(id: String?) {
        if (id == null) return
        if (!pending.containsKey(id)) return
        if (persistPending(id, null)) { pending.remove(id); presented.remove(id) }
        inFlight.remove(id)
    }

    /** Commit only the exact editor-intent transfer. A missing record means a
     * prior process already committed this step. Never clear another scope. */
    @Synchronized fun transferPendingToOutbox(id:String,scope:String):Boolean {
        val raw=pending[id] ?: return true
        if(!raw.startsWith("$scope\n")) return false
        if(!persistPending(id,null)) return false
        pending.remove(id); presented.remove(id); inFlight.remove(id)
        return true
    }
    @Synchronized fun restoredPendingText(id:String,scope:String):String? =
        pending[id]?.takeIf{ id in presented && it.startsWith("$scope\n") }?.substringAfter('\n')

    @Synchronized fun recoverPending(scope: String, draft: TextFieldValue): TextFieldValue {
        val prefix = "$scope\n"
        val candidates = pending.entries.sortedBy { it.key }
            .filter { it.key !in inFlight && it.value.startsWith(prefix) }
        presented.addAll(candidates.map { it.key })
        val text = candidates.map { it.value.removePrefix(prefix) }.filter { it.isNotBlank() }.distinct().joinToString("\n\n")
        if (text.isEmpty() || draft.text == text || draft.text.startsWith(text + "\n\n")) return draft
        val recovered = if (draft.text.isBlank()) text else "$text\n\n${draft.text}"
        return TextFieldValue(recovered, androidx.compose.ui.text.TextRange(recovered.length))
    }

    private val drafts = ConcurrentHashMap<String, TextFieldValue>()
    private val versions = ConcurrentHashMap<String, AtomicLong>()

    private fun versionCounter(conversationId: String): AtomicLong =
        versions.computeIfAbsent(conversationId) { AtomicLong(0L) }

    fun versionOf(conversationId: String): Long = versionCounter(conversationId).get()

    fun get(conversationId: String): TextFieldValue =
        drafts[conversationId] ?: TextFieldValue("")

    /**
     * Saves [value] unconditionally (used for synchronous lifecycle flushes and conversation switches).
     * Empty text removes the draft entry.
     */
    fun save(conversationId: String, value: TextFieldValue) {
        if (value.text.isEmpty()) {
            drafts.remove(conversationId)
        } else {
            drafts[conversationId] = value
        }
    }

    /**
     * Saves [value] only if [conversationId]'s version still equals [expectedVersion].
     * Returns `true` if written, or `false` if a concurrent [clear] or [promote] invalidated the write.
     */
    fun saveIfVersionMatches(
        conversationId: String,
        value: TextFieldValue,
        expectedVersion: Long
    ): Boolean {
        val counter = versionCounter(conversationId)
        synchronized(counter) {
            if (counter.get() != expectedVersion) return false
            save(conversationId, value)
            return true
        }
    }

    /**
     * Clears any draft for [conversationId] and bumps its version so in-flight debounced saves are ignored.
     */
    fun clear(conversationId: String) {
        val counter = versionCounter(conversationId)
        synchronized(counter) {
            counter.incrementAndGet()
            drafts.remove(conversationId)
        }
    }

    /** [submittedText] is the original editor snapshot before trimming the wire payload. */
    fun settleOptimisticClear(storageKey: String, liveDraft: TextFieldValue) {
        val counter = versionCounter(storageKey)
        synchronized(counter) {
            counter.incrementAndGet()
            save(storageKey, liveDraft)
        }
    }

    fun finishSubmission(conversationId: String, submittedText: String, liveDraft: TextFieldValue?): Boolean {
        val counter = versionCounter(conversationId)
        synchronized(counter) {
            val current = liveDraft ?: get(conversationId)
            val clearEditor = liveDraft != null && current.text == submittedText
            counter.incrementAndGet()
            if (current.text == submittedText) drafts.remove(conversationId)
            else save(conversationId, current)
            return clearEditor
        }
    }

    /** Recover a definitely unsent submission without overwriting edits typed since dispatch. */
    fun restoreFailedSubmission(conversationId: String, text: String, liveDraft: TextFieldValue?): TextFieldValue {
        val counter = versionCounter(conversationId)
        synchronized(counter) {
            val current = liveDraft ?: get(conversationId)
            val recovered = if (text.isBlank() || current.text.trim() == text.trim()) current
                else if (current.text.isBlank()) TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length))
                else TextFieldValue(text + "\n\n" + current.text,
                    androidx.compose.ui.text.TextRange(text.length + 2 + current.text.length))
            counter.incrementAndGet()
            save(conversationId, recovered)
            return recovered
        }
    }

    /**
     * Moves a draft from a temporary [fromId] to a promoted [toId] (e.g. Paseo draft promotion).
     */
    fun promote(fromId: String, toId: String) {
        if (fromId == toId) return
        val fromCounter = versionCounter(fromId)
        val moved = synchronized(fromCounter) {
            fromCounter.incrementAndGet()
            drafts.remove(fromId)
        }
        if (moved != null) {
            val toCounter = versionCounter(toId)
            synchronized(toCounter) {
                toCounter.incrementAndGet()
                drafts[toId] = moved
            }
        }
    }
}
