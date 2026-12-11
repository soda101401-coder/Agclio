package ai.antigem.ui.chat

import androidx.compose.ui.unit.Dp

/** Deduplicates layout-time tail requests without observing scroll position or triggering recomposition. */
internal class ChatTailAnchorRequests {
    private var lastFeed: List<ChatFeedItem>? = null
    private var lastViewport: Viewport? = null

    private data class Viewport(
        val index: Int,
        val top: Dp,
        val bottom: Dp,
        val fontScale: Float
    )

    fun shouldRequest(
        feed: List<ChatFeedItem>,
        index: Int,
        top: Dp,
        bottom: Dp,
        fontScale: Float,
        following: Boolean
    ): Boolean {
        if (!following || feed.isEmpty()) {
            lastFeed = null
            lastViewport = null
            return false
        }
        val viewport = Viewport(index, top, bottom, fontScale)
        if (lastFeed === feed && lastViewport == viewport) return false
        lastFeed = feed
        lastViewport = viewport
        return true
    }
}
