package com.agclio.ui.team

import androidx.compose.runtime.Immutable

@Immutable
internal data class TeamDotFocusedReplyTarget(
    val roomId: String,
    val replyRef: TeamDotReplyRef,
    val fullText: String,
    val isUser: Boolean,
    val timestampMs: Long = 0L,
    val outputFile: TeamDotOutputFile? = null,
)

internal fun DotRoomTimeline.focusedReplyTarget(
    expectedRoomId: String, target: TeamDotMessageMenuTarget,
): TeamDotFocusedReplyTarget? {
    val source = replySource(expectedRoomId, target.messageId) ?: return null
    if ((source is TeamDotThreadItem.UserBubble) != target.isUser) return null
    val sourceMemberId = (source as? TeamDotThreadItem.DotBubble)?.groupMemberId
    if (sourceMemberId != target.groupMemberId) return null
    // File actions are supplied only by the readable-file strip of this message.
    // Keep the exact quoted file path, not a guessed location or truncated filename.
    val file = target.outputFile
    if (file != null && (file.path.isBlank() || file.name.isBlank())) return null
    val snippet = file?.let { "${target.text} (${it.path})" } ?: buildReplySnippet(target.text)
    return TeamDotFocusedReplyTarget(
        roomId = expectedRoomId,
        replyRef = TeamDotReplyRef(
            messageId = source.id,
            senderName = target.senderName,
            snippet = snippet,
            groupMemberId = sourceMemberId,
            senderAgent = (source as? TeamDotThreadItem.DotBubble)?.senderAgent ?: target.senderAgent,
        ),
        fullText = target.text,
        isUser = target.isUser,
        timestampMs = source.timestampMs,
        outputFile = file,
    )
}

internal fun TeamDotFocusedReplyTarget.belongsTo(expectedRoomId: String, timeline: DotRoomTimeline): Boolean {
    if (roomId != expectedRoomId) return false
    val source = timeline.replySource(expectedRoomId, replyRef.messageId) ?: return false
    return (source is TeamDotThreadItem.UserBubble) == isUser &&
        (source as? TeamDotThreadItem.DotBubble)?.groupMemberId == replyRef.groupMemberId
}
