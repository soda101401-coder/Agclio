package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DotRoomTimelineTest {
    @Test fun roomSwitchNeverProjectsThePreviousRoomTranscript() {
        val old = TeamDotThreadItem.TopicDivider("old", 1L)
        val fresh = TeamDotThreadItem.TopicDivider("new", 2L)
        val a = DotRoomTimeline("a", listOf(old))
        val b = DotRoomTimeline("b", listOf(fresh))
        assertEquals(listOf(old), a.messagesFor("a"))
        assertNull(a.messagesFor("b"))
        assertNull(b.messagesFor("a"))
        assertEquals(listOf(fresh), b.messagesFor("b"))
        assertEquals(emptyList<TeamDotThreadItem>(), b.copy(messages = emptyList()).messagesFor("b"))
    }
}
