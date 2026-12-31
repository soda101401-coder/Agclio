package com.agclio.ui.chat

import androidx.compose.ui.unit.Dp
import kotlin.math.abs

/** Deduplicates layout-time tail requests without observing scroll position or triggering recomposition. */
internal class ChatTailAnchorRequests {
    private var lastFeed: List<ChatFeedItem>? = null
    private var lastViewport: Viewport? = null

    private data class Viewport(
        val index: Int,
        val top: Dp,
        val bottom: Dp,
        val fontScale: Float,
        val viewportHeightPx: Int,
    )

    fun shouldRequest(
        feed: List<ChatFeedItem>,
        index: Int,
        top: Dp,
        bottom: Dp,
        fontScale: Float,
        following: Boolean,
        isAtBottom: Boolean = false,
        viewportHeightPx: Int = 0,
    ): Boolean {
        if (!following || feed.isEmpty()) {
            lastFeed = null
            lastViewport = null
            return false
        }
        val prevFeed = lastFeed
        val prevViewport = lastViewport
        val feedUnchanged = prevFeed === feed
        if (feedUnchanged && prevViewport != null) {
            val paddingStable = top == prevViewport.top && bottom == prevViewport.bottom
            val fontStable = abs(fontScale - prevViewport.fontScale) < FONT_SCALE_EPSILON
            if (fontStable && index == prevViewport.index && isAtBottom) {
                // The layout has already kept the last item visible. Re-requesting it on
                // each keyboard frame only schedules another full lazy-list remeasure.
                lastViewport = Viewport(index, top, bottom, fontScale, viewportHeightPx)
                return false
            }
            if (paddingStable && fontStable && viewportHeightPx == prevViewport.viewportHeightPx) {
                if (index == prevViewport.index) {
                    lastFeed = feed
                    return false
                }
                // Avoid hard scroll jitter when bottomIndex transiently shrinks (e.g. tail row hides)
                // while the viewport is already clamped at the bottom.
                if (isAtBottom && index < prevViewport.index) {
                    lastFeed = feed
                    lastViewport = prevViewport.copy(index = index)
                    return false
                }
            }
        }
        lastFeed = feed
        lastViewport = Viewport(index, top, bottom, fontScale, viewportHeightPx)
        return true
    }

    private companion object {
        const val FONT_SCALE_EPSILON = 0.001f
    }
}
