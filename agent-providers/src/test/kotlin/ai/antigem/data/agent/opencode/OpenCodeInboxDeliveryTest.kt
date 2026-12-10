package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.QueuedMessageDelivery
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeInboxDeliveryTest {
    @Test fun distinguishesNativeDeliveryModes() {
        assertEquals(QueuedMessageDelivery.AFTER_TURN, openCodeInboxDelivery(true, "queue", false))
        assertEquals(QueuedMessageDelivery.NEXT_MODEL_CALL, openCodeInboxDelivery(true, "steer", false))
    }

    @Test fun doesNotClaimDeliveryForStaleUnknownOrBackgroundItems() {
        assertEquals(QueuedMessageDelivery.SYNC_PENDING, openCodeInboxDelivery(true, "steer", true))
        assertEquals(QueuedMessageDelivery.WAITING, openCodeInboxDelivery(true, null, false))
        assertEquals(QueuedMessageDelivery.WAITING, openCodeInboxDelivery(false, "queue", false))
    }
}
