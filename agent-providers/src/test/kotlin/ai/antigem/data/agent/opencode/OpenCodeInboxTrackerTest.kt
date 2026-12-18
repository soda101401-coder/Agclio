package ai.antigem.data.agent.opencode

import org.junit.Assert.*
import org.junit.Test

class OpenCodeInboxTrackerTest {
    @Test fun defaultSteerIsNotAUserSupplement() {
        val tracker = OpenCodeInboxTracker()
        tracker.observe("normal", "steer")
        tracker.delivered("normal")
        assertFalse(tracker.isSupplement("normal"))
    }

    @Test fun explicitPromotionAndReceiptAreIdempotentAndSessionBound() {
        val tracker = OpenCodeInboxTracker()
        tracker.observe("a", "queue")
        tracker.observe("b", "queue")
        tracker.observe("a", "steer", explicitChange = true)
        tracker.delivered("a")
        tracker.delivered("a")
        assertTrue(tracker.isSupplement("a"))
        assertFalse(tracker.isSupplement("b"))
        assertFalse(tracker.cancel("a"))
        tracker.reset()
        assertFalse(tracker.isSupplement("a"))
        assertFalse(tracker.isDelivered("a"))
    }

    @Test fun confirmedPromotionCanBeRequeuedOrCancelledButIsNotDelivery() {
        val tracker = OpenCodeInboxTracker()
        tracker.observe("item", "queue")
        tracker.observe("item", "steer")
        assertTrue(tracker.isSupplement("item"))
        assertFalse(tracker.isDelivered("item"))
        tracker.observe("item", "queue", explicitChange = true)
        assertFalse(tracker.isSupplement("item"))
        tracker.observe("item", "steer")
        assertTrue(tracker.cancel("item"))
        assertFalse(tracker.isSupplement("item"))
    }

    @Test fun pendingSupplementsExcludeDeliveredAndNormalSteers() {
        val tracker = OpenCodeInboxTracker()
        tracker.observe("normal", "steer")
        tracker.observe("item", "queue")
        tracker.observe("item", "steer", explicitChange = true)
        assertEquals(setOf("item"), tracker.pendingSupplements())
        tracker.delivered("item")
        assertTrue(tracker.pendingSupplements().isEmpty())
    }
}
