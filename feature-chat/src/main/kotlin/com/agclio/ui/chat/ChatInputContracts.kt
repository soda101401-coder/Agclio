package com.agclio.ui.chat

import androidx.compose.ui.text.input.TextFieldValue
import com.agclio.domain.model.ChatAttachment
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Explicit outcome of [ChatViewModel.sendMessage].
 *
 * An editor can clear after durable handoff of its original input. These local results do not
 * confirm native delivery; [REJECTED] and [CANCELLED_ORIGIN_CHANGED] leave the input recoverable.
 */
enum class SendMessageResult {
    /** Backend took ownership of the submission, not necessarily native acceptance. */
    SUBMITTED,
    /** Message is waiting for in-flight attachment uploads; final outcome will be reported asynchronously. */
    QUEUED_FOR_UPLOAD,
    /** Waiting for connection, preparation, or a durable offline handoff. */
    QUEUED_FOR_CONNECTION,
    /** Native delivery is uncertain; the intent is retained independently, not restored as a new send. */
    UNCONFIRMED,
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
    // One existing persisted intent, with a versioned dispatch state only once a native send is ready.
    internal data class PendingInput(
        val id: String,
        val scope: String,
        val text: String,
        val attachments: List<ChatAttachment> = emptyList(),
        val unconfirmed: Boolean = false,
    )
    private fun decode(id: String, raw: String): PendingInput? = runCatching {
        if (!raw.startsWith("agclio-pending-v2\n")) {
            PendingInput(id, raw.substringBefore('\n'), raw.substringAfter('\n'))
        } else {
            val fields = raw.split('\n', limit = 5)
            PendingInput(id, fields[1], fields[4], Json.decodeFromString<List<ChatAttachment>>(fields[3]), fields[2] == "unknown")
        }
    }.getOrNull()

    private fun encode(row: PendingInput): String =
        if (!row.unconfirmed && row.attachments.isEmpty()) "${row.scope}\n${row.text}"
        else "agclio-pending-v2\n${row.scope}\n${if (row.unconfirmed) "unknown" else "unsent"}\n${Json.encodeToString(row.attachments)}\n${row.text}"

    private val pending = readPending().mapNotNull { (id, raw) -> decode(id, raw)?.let { id to it } }.toMap().toMutableMap()
    private val inFlight = mutableSetOf<String>()
    private val presented = mutableSetOf<String>()
    private val attachmentClaims = mutableSetOf<String>()

    private fun storePending(row: PendingInput): Boolean {
        if (!persistPending(row.id, encode(row))) return false
        pending[row.id] = row
        return true
    }

    @Synchronized fun stagePending(scope: String, text: String, attachments: List<ChatAttachment> = emptyList()): String {
        val metadata = attachments.map { it.copy(base64 = null) }
        val attachmentIds = metadata.map { it.id }.toSet()
        val superseded = pending.values.filter { it.id in presented && it.id !in inFlight && it.scope == scope && !it.unconfirmed }
        val existing = superseded.singleOrNull { it.text == text && it.attachments.map { file -> file.id }.toSet() == attachmentIds }
        if (existing != null) { inFlight.add(existing.id); return existing.id }
        val id = "${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}"
        check(storePending(PendingInput(id, scope, text, metadata))) { "Pending input could not be saved" }
        inFlight.add(id)
        superseded.forEach { old -> if (persistPending(old.id, null)) { pending.remove(old.id); presented.remove(old.id); attachmentClaims.remove(old.id) } }
        return id
    }

    @Synchronized fun bindPending(id: String?, scope: String) {
        val row = pending[id] ?: return
        storePending(row.copy(scope = scope))
    }

    /** Called only after physical attachment staging, before the first native request can dispatch. */
    @Synchronized fun markDispatching(id: String?, attachments: List<ChatAttachment>): Boolean {
        if (id == null) return true
        val row = pending[id] ?: return false
        return storePending(row.copy(attachments = attachments.map { it.copy(base64 = null) }, unconfirmed = true))
    }

    @Synchronized fun pendingOriginal(id: String?): String? = pending[id]?.text
    @Synchronized fun isUnconfirmed(id: String?): Boolean = pending[id]?.unconfirmed == true
    @Synchronized fun unconfirmedPending(scope: String): List<PendingInput> =
        pending.values.filter { it.scope == scope && it.unconfirmed && it.id !in inFlight }.sortedBy { it.id }

    /** Silent restore of retained intents; only an already confirmed native echo may settle one. */
    fun restoreUnconfirmedDeliveries(scope: String, restore: (PendingInput) -> Boolean, settleEchoed: (String) -> Unit) {
        unconfirmedPending(scope).forEach { pending ->
            if (restore(pending)) settleEchoed(pending.id)
        }
    }

    /** A known-unsent intent recovers real copies once; never turn Unknown into editable chips. */
    @Synchronized fun claimRestorableAttachments(scope: String): List<PendingInput> =
        pending.values.filter { it.scope == scope && !it.unconfirmed && it.id !in inFlight &&
            it.attachments.isNotEmpty() && attachmentClaims.add(it.id) }.sortedBy { it.id }

    @Synchronized fun releaseAttachmentClaims(ids: List<String>) { attachmentClaims.removeAll(ids.toSet()) }

    @Synchronized fun markPendingPresented(id: String?) {
        if (id != null && pending[id]?.unconfirmed == false) {
            presented.add(id)
            attachmentClaims.add(id) // live failure recovery already owns the actual chips
        }
    }

    @Synchronized fun echoedPending(id: String, scope: String): PendingInput? =
        pending[id]?.takeIf { it.scope == scope && it.unconfirmed }

    @Synchronized fun confirmEchoed(id: String, scope: String): Boolean {
        if (echoedPending(id, scope) == null || !persistPending(id, null)) return false
        pending.remove(id); presented.remove(id); attachmentClaims.remove(id); inFlight.remove(id)
        return true
    }

    @Synchronized fun hasRestorablePending(scope: String): Boolean =
        pending.values.any { it.id !in inFlight && it.scope == scope }

    /** A positively known rejection is recoverable; interruption alone is not evidence of rejection. */
    @Synchronized fun releasePending(id: String?) {
        if (id == null) return
        pending[id]?.takeIf { it.unconfirmed }?.let { storePending(it.copy(unconfirmed = false)) }
        inFlight.remove(id)
    }

    @Synchronized fun unsettlePending(id: String?) { if (id != null) inFlight.remove(id) }

    @Synchronized fun confirmPending(id: String?) {
        if (id == null || !pending.containsKey(id)) return
        if (persistPending(id, null)) { pending.remove(id); presented.remove(id); attachmentClaims.remove(id) }
        inFlight.remove(id)
    }

    /** Commit only the exact editor-intent transfer. A missing record means a prior process committed it. */
    @Synchronized fun transferPendingToOutbox(id: String, scope: String): Boolean {
        val row = pending[id] ?: return true
        if (row.scope != scope || row.unconfirmed) return false
        if (!persistPending(id, null)) return false
        pending.remove(id); presented.remove(id); attachmentClaims.remove(id); inFlight.remove(id)
        return true
    }

    @Synchronized fun restoredPendingText(id: String, scope: String): String? =
        pending[id]?.takeIf { it.id in presented && it.scope == scope && !it.unconfirmed }?.text

    @Synchronized fun recoverPending(scope: String, draft: TextFieldValue): TextFieldValue {
        val candidates = pending.values.sortedBy { it.id }
            .filter { it.id !in inFlight && it.scope == scope && !it.unconfirmed }
        presented.addAll(candidates.map { it.id })
        val text = candidates.map { it.text }.filter { it.isNotBlank() }.distinct().joinToString("\n\n")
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
     * Moves a draft from a temporary [fromId] to a promoted [toId].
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
