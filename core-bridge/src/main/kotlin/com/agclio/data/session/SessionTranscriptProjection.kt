package com.agclio.data.session

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.CanonicalTurnFeedSummary
import com.agclio.domain.model.CanonicalToolFileChange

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
    private val mapMessage: (SessionMessage, String, Map<String, ApprovalItem>?, ProviderId, Boolean, List<CanonicalToolFileChange>?, Boolean, Boolean) -> ChatMessage =
        { message, id, approvals, provider, cloud, fileChanges, plans, subagents -> message.toChatMessage(id, approvals, provider, cloud, fileChanges, plans, subagents) },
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
    private var turnSummaries: List<CanonicalTurnFeedSummary>? = null
    private var turnFeedAuthority = false
    private var canonicalPlans = false
    private var canonicalSubagents = false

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
        val nextTurnSummaries = snapshot.canonicalMeta.turnSummaries
        // A text-append delta retains the native summary list instance. Do not rebuild
        // the turn index or invalidate unaffected message mappings on that hot path.
        val sameSummaries = turnSummaries === nextTurnSummaries || turnSummaries == nextTurnSummaries
        val nextTurnFeedAuthority = if (sameSummaries) turnFeedAuthority else nextTurnSummaries.hasCompleteTurnFeedProjection()
        val nextCanonicalPlans = snapshot.canonicalMeta.planProjectionComplete
        val nextCanonicalSubagents = snapshot.canonicalMeta.subagentProjectionComplete
        val sameTaskAuthority = canonicalPlans == nextCanonicalPlans && canonicalSubagents == nextCanonicalSubagents
        val priorRows = rows
        val patch = snapshot.messages as? SingleMessageDeltaList
        val changedIndex = patch?.changedIndex
        // Only one reducer-proven change from the exact previously rendered
        // list. Unknown lists, conflated updates, owner changes, history pages,
        // and approval updates fall through to the authoritative full path.
        if (sameOwner && sameSummaries && sameTaskAuthority && changedApprovals.isEmpty() && historyWindow == snapshot.historyWindow &&
            patch != null && patch.follows(sourceMessages) && changedIndex != null &&
            rendered.size == priorRows.size && changedIndex in 0..priorRows.size &&
            (patch.size == priorRows.size && changedIndex < priorRows.size ||
                patch.size == priorRows.size + 1 && changedIndex == priorRows.size)) {
            val raw = patch[changedIndex]
            val prior = priorRows.getOrNull(changedIndex)
            val provider = snapshot.key.provider
            if (provider != ProviderId.CLAUDE || !raw.isRustFoldedClaudeChild()) {
                val summary = if (prior != null && prior.raw.id == raw.id) prior.mapped.turnFeedSummary else
                    nextTurnSummaries?.firstOrNull { it.turnAnchorMessageId == raw.id ||
                        it.firstAssistantMessageId == raw.id || it.lastAssistantMessageId == raw.id }
                val nativeToolChanges = if (prior != null && prior.raw.id == raw.id) prior.mapped.nativeToolFileChanges else
                    if (nextTurnSummaries?.all { it.toolFileChanges != null } == true) {
                        if (raw.toolCalls.isEmpty()) emptyList() else nextTurnSummaries.indexNativeToolFileChanges()?.get(raw.id).orEmpty()
                    } else null
                val mapped = if (prior != null && prior.raw == raw) prior.mapped else
                    mapMessage(raw, snapshot.key.conversationId, nextApprovals, provider, cloudPresentation, nativeToolChanges, nextCanonicalPlans, nextCanonicalSubagents)
                        .withTurnFeedSummary(summary, nextTurnFeedAuthority)
                // Exact reducer evidence already identified the only row. Reuse
                // the immutable backing list across consecutive changes instead
                // of copying both full transcripts on every streamed fragment.
                rows = SingleRowOverlay(priorRows, changedIndex, Row(raw, mapped))
                if (changedIndex == rendered.size || rendered[changedIndex] != mapped) {
                    rendered = RenderedTranscriptDeltaList(rendered, changedIndex, mapped)
                }
                approvals = nextApprovals
                sourceMessages = snapshot.messages
                historyWindow = snapshot.historyWindow
                turnSummaries = nextTurnSummaries
                turnFeedAuthority = nextTurnFeedAuthority
                canonicalPlans = nextCanonicalPlans
                canonicalSubagents = nextCanonicalSubagents
                return rendered
            }
        }
        val summariesByMessageId = nextTurnSummaries.indexTurnFeedSummaries()
        val nativeToolChangesByMessage = nextTurnSummaries.indexNativeToolFileChanges()
        val nextRows = snapshot.messages.mapIndexed { index, raw ->
            val prior = priorRows.getOrNull(index)
            val summary = summariesByMessageId[raw.id]
            val nativeToolChanges = nativeToolChangesByMessage?.let { it[raw.id].orEmpty() }
            if (sameTaskAuthority && prior?.raw == raw && prior.mapped.nativeToolFileChanges == nativeToolChanges && (changedApprovals.isEmpty() ||
                    raw.toolCalls.none { it.id in changedApprovals })) {
                val mapped = prior.mapped.withTurnFeedSummary(summary, nextTurnFeedAuthority)
                if (mapped === prior.mapped) prior else Row(raw, mapped)
            } else Row(raw, mapMessage(raw, snapshot.key.conversationId, nextApprovals, snapshot.key.provider, cloudPresentation, nativeToolChanges, nextCanonicalPlans, nextCanonicalSubagents)
                .withTurnFeedSummary(summary, nextTurnFeedAuthority))
        }
        val nextRendered = finalizeRows(snapshot, nextRows.map { it.mapped })
        key = snapshot.key
        epoch = snapshot.bridgeEpoch
        runtimeId = snapshot.canonicalMeta.runtimeId
        cloud = cloudPresentation
        approvals = nextApprovals
        rows = nextRows
        rendered = nextRendered
        sourceMessages = snapshot.messages
        historyWindow = snapshot.historyWindow
        turnSummaries = nextTurnSummaries
        turnFeedAuthority = nextTurnFeedAuthority
        canonicalPlans = nextCanonicalPlans
        canonicalSubagents = nextCanonicalSubagents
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
        it.turnSummaries = turnSummaries
        it.turnFeedAuthority = turnFeedAuthority
        it.canonicalPlans = canonicalPlans
        it.canonicalSubagents = canonicalSubagents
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
        turnSummaries = null
        turnFeedAuthority = false
        canonicalPlans = false
        canonicalSubagents = false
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
    key.provider == ProviderId.AGY && canonicalMeta.providerPresentation?.let { it.cloud == true || it.cloudProjectId != null } == true
