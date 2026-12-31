package com.agclio.ui.team

import com.agclio.data.files.FileKind
import com.agclio.domain.model.AgentKind
import org.junit.Assert.*
import org.junit.Test

class TeamDotReplyTargetTest {
    private val message = TeamDotThreadItem.DotBubble(
        id = "real-message", text = "Output", timestampMs = 123L,
        groupMemberId = "real-member", senderAgent = AgentKind.CODEX,
    )
    private val timeline = DotRoomTimeline("room-a", listOf(message))
    private val menu = TeamDotMessageMenuTarget(
        messageId = message.id, senderName = "Codex", text = message.text,
        isUser = false, groupMemberId = "real-member",
        senderAgent = AgentKind.CODEX, timestampMs = 999L,
    )

    @Test fun replyUsesConfirmedSourceAndCannotSurviveSwitchOrRemoval() {
        val target = checkNotNull(timeline.focusedReplyTarget("room-a", menu))
        assertEquals("room-a", target.roomId)
        assertEquals(message.id, target.replyRef.messageId)
        assertEquals(message.timestampMs, target.timestampMs)
        assertTrue(target.belongsTo("room-a", timeline))
        assertFalse(target.belongsTo("room-b", timeline.copy(roomId = "room-b")))
        assertFalse(target.belongsTo("room-a", timeline.copy(messages = emptyList())))
        assertFalse(target.belongsTo("room-a", timeline.copy(messages = listOf(message.copy(groupMemberId = "other")))))
        assertNull(timeline.focusedReplyTarget("room-b", menu))
        assertNull(timeline.focusedReplyTarget("room-a", menu.copy(messageId = "synthetic")))
        assertNull(timeline.focusedReplyTarget("room-a", menu.copy(isUser = true)))
        assertNull(timeline.focusedReplyTarget("room-a", menu.copy(groupMemberId = "other")))
    }

    @Test fun fileReplyKeepsExactSourceMessageAndActualPathForMatchingFilename() {
        val path = "/opt/agclio/projects/" + "nested/".repeat(12) + "report.pdf"
        val file = TeamDotOutputFile(path, "report.pdf", 200L, "pdf", FileKind.PDF, "application/pdf")
        val target = checkNotNull(timeline.focusedReplyTarget("room-a", menu.copy(text = file.name, outputFile = file)))
        assertEquals(message.id, target.replyRef.messageId)
        assertEquals(file, target.outputFile)
        assertTrue(target.replyRef.snippet.contains(path))
        assertNull(timeline.focusedReplyTarget("room-a", menu.copy(outputFile = file.copy(path = ""))))
    }

    @Test fun topicAndSystemRowsCannotBecomeAReply() {
        val other = DotRoomTimeline("room-a", listOf(
            TeamDotThreadItem.TopicDivider(message.id, 1L),
            TeamDotThreadItem.SystemNotice("notice", 2L, "internal notice"),
        ))
        assertNull(other.focusedReplyTarget("room-a", menu))
        assertNull(other.focusedReplyTarget("room-a", menu.copy(messageId = "notice")))
    }
}
