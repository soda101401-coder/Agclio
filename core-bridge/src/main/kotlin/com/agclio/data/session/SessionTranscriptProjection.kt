package com.agclio.data.session

import com.agclio.domain.model.ChatMessage

/**
 * Incremental, view-local projection of the immutable native transcript. The Rust
 * snapshot remains authoritative; there is no additional message store. Delta reduction
 * retains every unchanged SessionMessage, so mapping tool JSON, blocks and attachments
 * needs to run only for changed rows. Provider-wide folding still runs on the full set.
 */
internal class SessionTranscriptProjection(
    private val mapMessage: (SessionMessage, String, Map<String, ApprovalItem>?, ProviderId, Boolean) -> ChatMessage =
        { message, id, approvals, provider, cloud -> message.toChatMessage(id, approvals, provider, cloud) },
) {
    private data class Row(val raw: SessionMessage, val mapped: ChatMessage)

    private var key: SessionKey? = null
    private var epoch: Long? = null
    private var runtimeId: String? = null
    private var cloud = false
    private var approvals: Map<String, ApprovalItem>? = null
    private var rows: List<Row> = emptyList()
    private var rendered: List<ChatMessage> = emptyList()

    fun project(snapshot: SessionSnapshot): List<ChatMessage> {
        val cloudPresentation = snapshot.hasAgyCloudPresentation()
        val sameOwner = key == snapshot.key && epoch == snapshot.bridgeEpoch &&
            runtimeId == snapshot.canonicalMeta.runtimeId && cloud == cloudPresentation
        if (!sameOwner) clear()
        val nextApprovals = if (snapshot.key.provider == ProviderId.AGY) {
            snapshot.pendingApprovals.associateBy(ApprovalItem::requestId)
        } else null
        // Approval DTOs may be renewed or changed without a message delta. Compare their
        // actual values, not collection/DTO identity; only affected tool rows need remapping.
        val oldApprovals = approvals.orEmpty()
        val changedApprovals = if (approvals == nextApprovals) emptySet() else {
            val next = nextApprovals.orEmpty()
            (oldApprovals.keys + next.keys).filterTo(HashSet()) { oldApprovals[it] != next[it] }
        }
        val priorRows = rows
        val nextRows = snapshot.messages.mapIndexed { index, raw ->
            val prior = priorRows.getOrNull(index)
            if (prior?.raw == raw && (changedApprovals.isEmpty() ||
                    raw.toolCalls.none { it.id in changedApprovals })) prior
            else Row(raw, mapMessage(raw, snapshot.key.conversationId, nextApprovals, snapshot.key.provider, cloudPresentation))
        }
        val finalized = snapshot.finalizeChatMessageRows(nextRows.map { it.mapped })
        // Legacy Codex footer inference / Claude subagent condensation may copy rows on
        // every pass. Reuse equal final rows so the UI parser and lazy-list keep their identity.
        val nextRendered = if (sameOwner &&
            (snapshot.key.provider == ProviderId.CODEX || snapshot.key.provider == ProviderId.CLAUDE)) {
            finalized.mapIndexed { index, row -> rendered.getOrNull(index)?.takeIf { it == row } ?: row }
        } else finalized
        key = snapshot.key
        epoch = snapshot.bridgeEpoch
        runtimeId = snapshot.canonicalMeta.runtimeId
        cloud = cloudPresentation
        approvals = nextApprovals
        rows = nextRows
        rendered = nextRendered
        return nextRendered
    }

    /** Immutable row lists are shared, never edited in place. A cancelled calculation
     * cannot mutate the projector owned by the current focus. */
    fun fork(): SessionTranscriptProjection = SessionTranscriptProjection(mapMessage).also {
        it.key = key
        it.epoch = epoch
        it.runtimeId = runtimeId
        it.cloud = cloud
        it.approvals = approvals
        it.rows = rows
        it.rendered = rendered
    }

    fun clear() {
        key = null
        epoch = null
        runtimeId = null
        cloud = false
        approvals = null
        rows = emptyList()
        rendered = emptyList()
    }
}

internal fun SessionSnapshot.hasAgyCloudPresentation(): Boolean =
    key.provider == ProviderId.AGY && nativeExt.agyCloudProjectId() != null
