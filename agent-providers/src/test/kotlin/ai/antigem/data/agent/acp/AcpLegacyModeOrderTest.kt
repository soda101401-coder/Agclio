package ai.antigem.data.agent.acp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpLegacyModeOrderTest {
    @Test fun silentLegacyAgentUsesItsSuccessfulModeAck() {
        val order = AcpLegacyModeOrder()
        order.onNativeUpdate()
        assertTrue(order.canApplyAck(order.beforeWrite()))
    }

    @Test fun emptyAckCannotOverwriteAnExplicitUpdateAfterDispatch() {
        val order = AcpLegacyModeOrder()
        val pending = order.beforeWrite()
        order.onNativeUpdate()
        assertFalse(order.canApplyAck(pending))
        // A subsequent explicitly setting request starts from the new native mode.
        assertTrue(order.canApplyAck(order.beforeWrite()))
    }
}
