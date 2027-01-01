package com.agclio.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTailAnchorRequestsTest {
    private val first = listOf(ChatFeedItem.Divider("day", "Today"))
    private val revised = listOf(ChatFeedItem.Divider("day", "Today (updated)"))

    @Test
    fun expandingKeyboardReservesSpaceBeforeTheFrameThatWouldCoverTheTail() {
        var end = 2100
        // Successive movements from the screen recording, in pixels.
        for (rise in listOf(48, 58, 64, 66, 68, 66)) {
            val next = end - rise
            assertTrue(shouldAnchorForResize(end, next, end))
            assertFalse(shouldAnchorForResize(next, next, next))
            end = next
        }
    }

    @Test
    fun spareRoomShortChatsAndKeyboardDismissalNeedNoCorrection() {
        assertFalse(shouldAnchorForResize(1200, 800, 760))
        assertFalse(shouldAnchorForResize(1200, 800, 800))
        assertTrue(shouldAnchorForResize(1200, 800, 801))
        assertFalse(shouldAnchorForResize(800, 1200, 800))
        assertFalse(shouldAnchorForResize(800, 800, 900))
    }

    @Test
    fun waitsForRenderableFeedAndDeduplicatesUnrelatedRecompositions() {
        val requests = ChatTailAnchorRequests()
        assertFalse(requests.shouldRequest(emptyList(), 0, 1f, true))
        assertTrue(requests.shouldRequest(first, 1, 1f, true))
        assertFalse(requests.shouldRequest(first, 1, 1f, true))
    }

    @Test
    fun resizingDoesNotResubmitTheSameContentRequest() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 1f, true))
        var previousEnd = 900
        for (end in listOf(860, 780, 620, 570, 660, 760, 900)) {
            assertFalse(requests.shouldRequest(first, 1, 1f, true))
            assertFalse(shouldAnchorForResize(previousEnd, end, 400))
            assertTrue(shouldAnchorForResize(previousEnd, end, previousEnd) == (end < previousEnd))
            previousEnd = end
        }
    }

    @Test
    fun followsStreamingRevisionEvenWhenItemCountIsUnchanged() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 1f, true))
        assertTrue(requests.shouldRequest(revised, 1, 1f, true))
        assertFalse(requests.shouldRequest(revised, 1, 1f, true))
    }

    @Test
    fun followsActualBottomAnchorAndFontScale() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 1f, true))
        assertTrue(requests.shouldRequest(first, 2, 1f, true))
        assertTrue(requests.shouldRequest(first, 3, 1f, true))
        assertTrue(requests.shouldRequest(first, 3, 1.2f, true))
        assertTrue(requests.shouldRequest(first, 1, 1.2f, true))
        assertFalse(requests.shouldRequest(first, 1, 1.2f, true))
    }

    @Test
    fun pausedHistoryNeverMovesAndExplicitResumeRequestsOnce() {
        val requests = ChatTailAnchorRequests()
        assertFalse(requests.shouldRequest(first, 1, 1f, false))
        assertTrue(requests.shouldRequest(first, 1, 1f, true))
        assertFalse(requests.shouldRequest(revised, 2, 1f, false))
        assertTrue(requests.shouldRequest(revised, 2, 1f, true))
        assertFalse(requests.shouldRequest(revised, 2, 1f, true))
    }

    @Test
    fun suppressesShrinkingFooterOnlyWhenAlreadyAtBottom() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 3, 1f, true, isAtBottom = true))
        assertFalse(requests.shouldRequest(first, 3, 1f, true, isAtBottom = true))
        assertFalse(requests.shouldRequest(first, 2, 1f, true, isAtBottom = true))
        assertTrue(requests.shouldRequest(first, 1, 1f, true, isAtBottom = false))
        assertTrue(requests.shouldRequest(revised, 1, 1f, true, isAtBottom = true))
    }
}
