package com.agclio.data.session

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.StructuredBlock

/**
 * Incremental, view-local projection of the immutable native transcript. The Rust
 * snapshot remains authoritative; there is no additional message store. Delta reduction
 * retains every unchanged SessionMessage, so mapping tool JSON, blocks and attachments
 * needs to run only for changed rows. Exact reducer-proven text/think changes
 * can also skip whole-transcript finalization where it is provably independent.
 */
internal class SessionTranscriptProjection(
    private val finalizeRows: (SessionSnapshot, List<ChatMessage>) -> List<ChatMessage> =
        { snapshot, projected -> snapshot.finalizeChatMessageRows(projected) },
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
    private var sourceMessages: List<SessionMessage>? = null
    private var historyWindow: HistoryWindow? = null
    private var activeTurn: String? = null
    private var claudeHasParentCards = false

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
        val patch = snapshot.messages as? SingleMessageDeltaList
        val changedIndex = patch?.changedIndex
        // Only one reducer-proven change from the exact previously rendered
        // list. Unknown lists, conflated updates, owner changes, history pages,
        // and approval updates fall through to the authoritative full path.
        if (sameOwner && changedApprovals.isEmpty() && historyWindow == snapshot.historyWindow &&
            patch != null && patch.follows(sourceMessages) && changedIndex != null &&
            rendered.size == priorRows.size && changedIndex in 0..priorRows.size &&
            (patch.size == priorRows.size && changedIndex < priorRows.size ||
                patch.size == priorRows.size + 1 && changedIndex == priorRows.size)) {
            val raw = patch[changedIndex]
            val prior = priorRows.getOrNull(changedIndex)
            val provider = snapshot.key.provider
            val currentTurn = snapshot.runState.activeTurnId
            // For Codex, active-turn rows never modify the reverse scan's
            // 'seen' set. Updating one cannot change any other footer, as long
            // as neither its old nor new row belongs to another turn.
            val codexLocal = provider == ProviderId.CODEX && currentTurn != null &&
                currentTurn == activeTurn && raw.turnId == currentTurn &&
                (prior == null || prior.raw.turnId == currentTurn)
            if ((provider != ProviderId.CLAUDE || !claudeHasParentCards) &&
                (provider != ProviderId.CODEX || codexLocal)) {
                val mapped = if (prior != null && prior.raw == raw) prior.mapped else
                    mapMessage(raw, snapshot.key.conversationId, nextApprovals, provider, cloudPresentation)
                // In Claude, no parent activity card means child folding is
                // the identity function. New or existing parent cards use the
                // full cross-row algorithm, including orphan reconciliation.
                if (provider != ProviderId.CLAUDE || mapped.structuredBlocks.none { it is StructuredBlock.SubagentActivity }) {
                    val finalRow = if (codexLocal) snapshot.codexReplyFooters(listOf(mapped)).single() else mapped
                    // Exact reducer evidence already identified the only row. Reuse
                    // the immutable backing list across consecutive changes instead
                    // of copying both full transcripts on every streamed fragment.
                    rows = SingleRowOverlay(priorRows, changedIndex, Row(raw, mapped))
                    if (changedIndex == rendered.size || rendered[changedIndex] != finalRow) {
                        rendered = RenderedTranscriptDeltaList(rendered, changedIndex, finalRow)
                    }
                    approvals = nextApprovals
                    sourceMessages = snapshot.messages
                    historyWindow = snapshot.historyWindow
                    activeTurn = currentTurn
                    return rendered
                }
            }
        }
        val nextRows = snapshot.messages.mapIndexed { index, raw ->
            val prior = priorRows.getOrNull(index)
            if (prior?.raw == raw && (changedApprovals.isEmpty() ||
                    raw.toolCalls.none { it.id in changedApprovals })) prior
            else Row(raw, mapMessage(raw, snapshot.key.conversationId, nextApprovals, snapshot.key.provider, cloudPresentation))
        }
        val finalized = finalizeRows(snapshot, nextRows.map { it.mapped })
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
        sourceMessages = snapshot.messages
        historyWindow = snapshot.historyWindow
        activeTurn = snapshot.runState.activeTurnId
        claudeHasParentCards = snapshot.key.provider == ProviderId.CLAUDE &&
            nextRows.any { row -> row.mapped.structuredBlocks.any { it is StructuredBlock.SubagentActivity } }
        return nextRendered
    }

    /** Immutable row lists are shared, never edited in place. A cancelled calculation
     * cannot mutate the projector owned by the current focus. */
    fun fork(): SessionTranscriptProjection = SessionTranscriptProjection(finalizeRows, mapMessage).also {
        it.key = key
        it.epoch = epoch
        it.runtimeId = runtimeId
        it.cloud = cloud
        it.approvals = approvals
        it.rows = rows
        it.rendered = rendered
        it.sourceMessages = sourceMessages
        it.historyWindow = historyWindow
        it.activeTurn = activeTurn
        it.claudeHasParentCards = claudeHasParentCards
    }

    fun clear() {
        key = null
        epoch = null
        runtimeId = null
        cloud = false
        approvals = null
        rows = emptyList()
        rendered = emptyList()
        sourceMessages = null
        historyWindow = null
        activeTurn = null
        claudeHasParentCards = false
    }
}

/**
 * The finalized row overlay exists only after the projector proves that the native
 * reducer changed this exact row for the same owner, epoch and history window.
 * A copied list, a skipped/conflated revision or an owner reset has no such proof.
 */
internal class RenderedTranscriptDeltaList(
    previous: List<ChatMessage>,
    changedIndex: Int,
    message: ChatMessage,
) : SingleRowOverlay<ChatMessage>(previous, changedIndex, message) {
    private val predecessor = java.lang.ref.WeakReference(previous)
    fun follows(previous: List<ChatMessage>?): Boolean =
        previous != null && predecessor.get() === previous
}

/** Local immutable projection evidence, never an inferred native message/block ID. */
fun exactTranscriptChangedIndex(
    messages: List<ChatMessage>,
    previous: List<ChatMessage>?,
): Int? = (messages as? RenderedTranscriptDeltaList)
    ?.takeIf { it.follows(previous) }
    ?.changedIndex

internal fun SessionSnapshot.hasAgyCloudPresentation(): Boolean =
    key.provider == ProviderId.AGY &&
        (canonicalMeta.providerPresentation?.let { it.cloudProjectId != null } ?: (nativeExt.agyCloudProjectId() != null))
