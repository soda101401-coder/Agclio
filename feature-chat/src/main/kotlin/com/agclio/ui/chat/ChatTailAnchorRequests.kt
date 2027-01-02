package com.agclio.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import kotlin.math.abs

/** Content changes are committed before measure. IME movement is handled separately below. */
internal class ChatTailAnchorRequests {
    private var lastFeed: List<ChatFeedItem>? = null
    private var lastIndex = -1
    private var lastFontScale = 0f

    fun shouldRequest(
        feed: List<ChatFeedItem>,
        index: Int,
        fontScale: Float,
        following: Boolean,
        isAtBottom: Boolean = false,
    ): Boolean {
        if (!following || feed.isEmpty()) {
            lastFeed = null
            return false
        }
        val request = lastFeed !== feed || abs(fontScale - lastFontScale) >= 0.0001f ||
            index > lastIndex || (index < lastIndex && !isAtBottom)
        lastFeed = feed
        lastIndex = index
        lastFontScale = fontScale
        return request
    }
}

/** All three positions are in LazyListItemInfo coordinates, relative to the start padding. */
internal fun shouldAnchorForResize(previousEnd: Int, nextEnd: Int, tailEnd: Int): Boolean =
    nextEnd < previousEnd && tailEnd > nextEnd

/**
 * Request the bottom anchor before LazyColumn consumes the new padding. A request made
 * from a collector of the completed measure can only correct the following frame.
 */
internal fun chatTailResize(
    list: LazyListState,
    padding: PaddingValues,
    bottomIndex: Int,
    following: Boolean,
    shouldFollow: () -> Boolean = { following },
): Modifier {
    if (!following) return Modifier
    return Modifier.layout { measurable, constraints ->
        val nextEnd = constraints.maxHeight - padding.calculateTopPadding().roundToPx() -
            padding.calculateBottomPadding().roundToPx()
        // Only the live padding and parent constraints drive this modifier. Observing
        // layoutInfo here would schedule another measure every time the list scrolls.
        Snapshot.withoutReadObservation {
            val previous = list.layoutInfo
            val previousEnd = previous.viewportEndOffset - previous.afterContentPadding
            if (shouldFollow() && !list.isScrollInProgress && nextEnd < previousEnd &&
                previous.totalItemsCount == bottomIndex + 1 && list.firstVisibleItemIndex != bottomIndex
            ) {
                val tail = previous.visibleItemsInfo.lastOrNull()
                if (tail?.index == bottomIndex &&
                    shouldAnchorForResize(previousEnd, nextEnd, tail.offset + tail.size)
                ) {
                    list.requestScrollToItem(bottomIndex)
                }
            }
        }
        val child = measurable.measure(constraints)
        layout(child.width, child.height) { child.place(0, 0) }
    }
}
