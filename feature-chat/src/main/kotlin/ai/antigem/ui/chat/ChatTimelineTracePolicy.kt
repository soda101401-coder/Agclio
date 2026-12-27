@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat



import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.theme.*

/**
 * Returns the key of the trailing CompletedTools group in the active turn if no prose
 * has started after it yet. Once prose (AssistantBlock) or AssistantFooter appears after
 * a tool group, or the turn settles, that group folds in place instead of staying live.
 */
internal fun activeTailTraceKey(
    feedItems: List<ChatFeedItem>,
    workingSnapshot: ai.antigem.domain.model.AgentRunSnapshot?
): String? {
    if (workingSnapshot == null) return null
    for (i in feedItems.lastIndex downTo 0) {
        when (val item = feedItems[i]) {
            is ChatFeedItem.User -> if (!item.message.isSupplement) return null
            is ChatFeedItem.CompletedTools -> return item.key
            is ChatFeedItem.AssistantBlock,
            is ChatFeedItem.AssistantFooter -> return null
            else -> Unit
        }
    }
    return null
}

/**
 * True when the active turn is already streaming prose at the timeline tail, so a separate
 * bottom "Generating" spinner is unnecessary while tokens are visibly arriving.
 */
internal fun isStreamingProseAtTail(
    feedItems: List<ChatFeedItem>,
    workingSnapshot: ai.antigem.domain.model.AgentRunSnapshot?
): Boolean {
    if (workingSnapshot == null || workingSnapshot.phase != ai.antigem.domain.model.AgentRunPhase.GENERATING) {
        return false
    }
    for (i in feedItems.lastIndex downTo 0) {
        when (val item = feedItems[i]) {
            is ChatFeedItem.User -> if (!item.message.isSupplement) return false
            is ChatFeedItem.AssistantBlock -> return true
            is ChatFeedItem.CompletedTools,
            is ChatFeedItem.AssistantFooter -> return false
            else -> Unit
        }
    }
    return false
}

/**
 * Determines whether a unified Trace block should display its vertical-rail step list:
 * - While actively running at the turn tail, it stays collapsed by default (showing only
 *   the crisp live action) and expands on tap to switch to counts + step/diff details.
 * - The instant prose begins after the block or the turn settles, it folds shut in place
 *   unless explicitly expanded in settled history.
 */
internal fun resolveTraceExpanded(
    isLiveTrace: Boolean,
    hasRecords: Boolean,
    feedExpanded: Boolean,
    firstBlockKey: String,
    expandedToolRuns: Set<String>,
    expandedLiveTraceKeys: Set<String>
): Boolean {
    if (isLiveTrace && hasRecords) {
        return firstBlockKey in expandedLiveTraceKeys
    }
    return feedExpanded || firstBlockKey in expandedToolRuns
}
