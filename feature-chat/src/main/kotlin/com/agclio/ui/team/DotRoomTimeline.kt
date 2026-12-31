package com.agclio.ui.team

/** Room identity travels with its locally cached transcript, including across async updates. */
internal data class DotRoomTimeline(val roomId: String, val messages: List<TeamDotThreadItem>) {
    fun messagesFor(expectedRoomId: String): List<TeamDotThreadItem>? =
        messages.takeIf { roomId == expectedRoomId }
}

/** A reply is tied to a real public bubble in the requested room, never an old menu or a synthetic id. */
internal fun DotRoomTimeline.replySource(expectedRoomId: String, messageId: String): TeamDotThreadItem? =
    messagesFor(expectedRoomId)?.firstOrNull { item ->
        item.id == messageId && (item is TeamDotThreadItem.UserBubble || item is TeamDotThreadItem.DotBubble)
    }
