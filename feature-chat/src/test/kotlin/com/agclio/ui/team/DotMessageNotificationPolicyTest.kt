package com.agclio.ui.team

import org.junit.Assert.*
import org.junit.Test

class DotMessageNotificationPolicyTest {
    private val reply = TeamDotThreadItem.DotBubble("message", "Public reply", 1)

    @Test fun suppressOnlyTheActuallyVisibleForegroundRoom() {
        assertTrue(isViewingDotRoom("room-a", "room-a", true))
        assertFalse(isViewingDotRoom("room-a", "room-b", true))
        assertFalse(isViewingDotRoom("room-a", null, true))
        assertFalse(isViewingDotRoom("room-a", "room-a", false))
    }

    @Test fun noToolOnlyPartialFailureAckOrCallSummaryNotifications() {
        assertEquals("Public reply", dotMessageNotificationText(reply))
        for (candidate in listOf(
            reply.copy(text = " "),
            reply.copy(groupStatus = GroupBubbleStatus.STREAMING),
            reply.copy(groupStatus = GroupBubbleStatus.QUEUED),
            reply.copy(groupStatus = GroupBubbleStatus.ABORTED),
            reply.copy(groupStatus = GroupBubbleStatus.FAILED),
            reply.copy(failed = true),
            reply.copy(isAck = true),
            reply.copy(isCallSummary = true),
        )) assertNull(dotMessageNotificationText(candidate))
        assertEquals(360, dotMessageNotificationText(reply.copy(text = "x".repeat(500)))?.length)
    }

    @Test fun independentRoomAndMessageNotificationIdentities() {
        assertEquals(dotMessageNotificationTag("room", "message"), dotMessageNotificationTag("room", "message"))
        assertNotEquals(dotMessageNotificationTag("room", "message"), dotMessageNotificationTag("room-b", "message"))
        assertNotEquals(dotMessageNotificationTag("room", "message"), dotMessageNotificationTag("room", "other"))
        assertNotEquals(dotMessageNotificationTag("x:y", "z"), dotMessageNotificationTag("x", "y:z"))
        assertTrue(dotMessageNotificationTag("room", "message").startsWith(dotRoomNotificationPrefix("room")))
        assertFalse(dotMessageNotificationTag("room-b", "message").startsWith(dotRoomNotificationPrefix("room")))
    }
    @Test fun aLateOpenCannotConsumeANewRoomTap() {
        DotMessageNotifications.requestOpen("room-a")
        DotMessageNotifications.requestOpen("room-b")
        assertFalse(DotMessageNotifications.consumeOpen("room-a"))
        assertEquals("room-b", DotMessageNotifications.pendingRoom.value)
        assertTrue(DotMessageNotifications.consumeOpen("room-b"))
        assertNull(DotMessageNotifications.pendingRoom.value)
    }

    @Test fun previouslyLoadedCompletedRowsCannotBecomeNewNotificationsOnReopen() {
        assertEquals(setOf("message"), completedDotMessageIds(listOf(
            reply,
            reply.copy(id = "stream", groupStatus = GroupBubbleStatus.STREAMING),
            reply.copy(id = "failed", failed = true),
            TeamDotThreadItem.UserBubble("user", "user input", 2),
        )))
    }

}
