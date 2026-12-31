package com.agclio.ui.chat

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTailAnchorRequestsTest {
    private val first = listOf(ChatFeedItem.Divider("day", "Today"))
    private val revised = listOf(ChatFeedItem.Divider("day", "Today (updated)"))

    @Test
    fun waitsForRenderableFeedAndDeduplicatesUnrelatedRecompositions() {
        val requests = ChatTailAnchorRequests()
        assertFalse(requests.shouldRequest(emptyList(), 0, 80.dp, 96.dp, 1f, true))
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true))
        assertFalse(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true))
    }

    @Test
    fun keyboardFramesDoNotRequestScrollWhenShortChatAlreadyFits() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true, isAtBottom = true))
        for (bottom in listOf(120, 160, 280, 330, 240, 140, 96)) {
            assertFalse("short chat is already anchored at $bottom dp",
                requests.shouldRequest(first, 1, 80.dp, bottom.dp, 1f, true, isAtBottom = true))
        }
    }

    @Test
    fun displacedLongChatRequestsOnceForEachActualLayoutChange() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true, isAtBottom = true))
        for (bottom in listOf(120, 200, 320, 200, 96)) {
            assertTrue(requests.shouldRequest(first, 1, 80.dp, bottom.dp, 1f, true, isAtBottom = false))
            assertFalse(requests.shouldRequest(first, 1, 80.dp, bottom.dp, 1f, true, isAtBottom = true))
        }
        assertFalse(requests.shouldRequest(first, 1, 80.dp, 200.dp, 1f, false, isAtBottom = false))
    }

    @Test
    fun followsStreamingRevisionEvenWhenItemCountIsUnchanged() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true))
        assertTrue(requests.shouldRequest(revised, 1, 80.dp, 96.dp, 1f, true))
        assertFalse(requests.shouldRequest(revised, 1, 80.dp, 96.dp, 1f, true))
    }

    @Test
    fun followsActualBottomAnchorAndComposerInsets() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true))
        assertTrue(requests.shouldRequest(first, 2, 80.dp, 96.dp, 1f, true))
        assertTrue(requests.shouldRequest(first, 3, 80.dp, 96.dp, 1f, true))
        assertTrue(requests.shouldRequest(first, 3, 80.dp, 320.dp, 1f, true))
        assertTrue(requests.shouldRequest(first, 3, 80.dp, 320.dp, 1.2f, true))
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 320.dp, 1.2f, true))
        assertFalse(requests.shouldRequest(first, 1, 80.dp, 320.dp, 1.2f, true))
    }

    @Test
    fun pausedHistoryNeverMovesAndExplicitResumeRequestsOnce() {
        val requests = ChatTailAnchorRequests()
        assertFalse(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, false))
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 96.dp, 1f, true))
        assertFalse(requests.shouldRequest(revised, 2, 80.dp, 320.dp, 1f, false))
        assertTrue(requests.shouldRequest(revised, 2, 80.dp, 320.dp, 1f, true))
        assertFalse(requests.shouldRequest(revised, 2, 80.dp, 320.dp, 1f, true))
    }

    @Test
    fun suppressesSmallInsetJitterAndTailRelayoutOnlyWhileAtBottom() {
        val requests = ChatTailAnchorRequests()
        assertTrue(requests.shouldRequest(first, 3, 80.dp, 96.dp, 1f, true, isAtBottom = true))
        assertFalse(requests.shouldRequest(first, 3, 80.dp, 97.dp, 1f, true, isAtBottom = true))
        assertFalse(requests.shouldRequest(first, 2, 80.dp, 97.dp, 1f, true, isAtBottom = true))
        assertTrue(requests.shouldRequest(first, 1, 80.dp, 97.dp, 1f, true, isAtBottom = false))
        assertTrue(requests.shouldRequest(revised, 1, 80.dp, 97.dp, 1f, true, isAtBottom = true))
    }
}
