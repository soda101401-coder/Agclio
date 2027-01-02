package com.agclio.ui.chat

import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot

/**
 * The group stays above narration for the entire turn. A later tool can therefore
 * belong to the group even when the last visible row is an earlier paragraph.
 */
internal fun activeTailTraceKey(
    feedItems: List<ChatFeedItem>,
    workingSnapshot: AgentRunSnapshot?
): String? {
    if (workingSnapshot == null) return null
    val writing = workingSnapshot.phase == AgentRunPhase.GENERATING && !workingSnapshot.isCanceling
    for (i in feedItems.indices.reversed()) {
        val item = feedItems[i]
        if (item.isTurnBoundary()) return null
        when (item) {
            is ChatFeedItem.CompletedTools -> return item.key
            is ChatFeedItem.AssistantBlock -> if (writing && !item.isIntermediate) return null
            is ChatFeedItem.StreamingMessage -> if (writing && item.message.content.isNotBlank()) return null
            else -> Unit
        }
    }
    return null
}

/** Only fall back to the tail when no visible component already reports the current phase. */
internal fun needsTailWorkingRow(
    feedItems: List<ChatFeedItem>,
    snapshot: AgentRunSnapshot?,
    traceKey: String?
): Boolean {
    if (snapshot == null || traceKey != null || isStreamingProseAtTail(feedItems, snapshot)) return false
    if (snapshot.isCanceling || snapshot.phase != AgentRunPhase.THINKING) return true
    for (i in feedItems.indices.reversed()) {
        val item = feedItems[i]
        if (item.isTurnBoundary()) break
        if (item is ChatFeedItem.AssistantThinking) return !item.isStreaming
    }
    return true
}

/**
 * True when the active turn is already streaming prose at the timeline tail, so a separate
 * bottom "Generating" spinner is unnecessary while tokens are visibly arriving.
 */
internal fun isStreamingProseAtTail(
    feedItems: List<ChatFeedItem>,
    workingSnapshot: AgentRunSnapshot?
): Boolean {
    if (workingSnapshot == null || workingSnapshot.isCanceling || workingSnapshot.phase != AgentRunPhase.GENERATING) {
        return false
    }
    for (i in feedItems.lastIndex downTo 0) {
        when (val item = feedItems[i]) {
            is ChatFeedItem.User -> if (!item.message.isSupplement) return false
            is ChatFeedItem.StreamingMessage -> return item.message.content.isNotBlank()
            is ChatFeedItem.AssistantBlock -> return true
            is ChatFeedItem.Summary, is ChatFeedItem.Divider, is ChatFeedItem.CompletedTools -> return false
            else -> Unit
        }
    }
    return false
}

/** Share the active turn's execution slot key while waiting for the first native thought/tool
 * so LazyColumn updates the same row in place on handoff instead of unmounting and remounting. */
internal fun tailWorkingRowKey(feedItems: List<ChatFeedItem>): String {
    val anchor = feedItems.lastOrNull { it is ChatFeedItem.User && !it.message.isSupplement }?.key
        ?: return "working_spinner"
    val candidate = turnExecutionFeedKey(anchor)
    return if (feedItems.none { it.key == candidate }) candidate else "working_spinner"
}

/**
 * Explicit disclosure belongs to the stable turn anchor, not to the current
 * presentation phase. Streaming prose may hide the default live preview, but
 * must never collapse a record list the user opened (or reopen a closed one).
 */
internal fun resolveTraceExpanded(
    hasRecords: Boolean,
    feedExpanded: Boolean,
    firstBlockKey: String,
    expandedToolRuns: Set<String>,
): Boolean = hasRecords && (feedExpanded || firstBlockKey in expandedToolRuns)
