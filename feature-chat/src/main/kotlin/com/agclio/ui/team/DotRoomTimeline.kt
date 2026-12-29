package com.agclio.ui.team

/** Room identity travels with its locally cached transcript, including across async updates. */
internal data class DotRoomTimeline(val roomId: String, val messages: List<TeamDotThreadItem>) {
    fun messagesFor(expectedRoomId: String): List<TeamDotThreadItem>? =
        messages.takeIf { roomId == expectedRoomId }
}
