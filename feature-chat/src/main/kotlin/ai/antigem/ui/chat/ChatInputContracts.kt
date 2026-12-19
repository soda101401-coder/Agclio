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

/**
 * Lightweight, **in-memory only** per-conversation draft store scoped to [ChatViewModel].
 *
 * Drafts survive conversation switches and screen transitions within the process lifetime,
 * and are intentionally NOT persisted to disk.
 *
 * Each conversation key carries a monotonic version counter bumped on [clear] and [promote]
 * so a delayed debounced write captured before a send-clear cannot resurrect stale text.
 */
internal class ChatDraftStore {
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
