package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentConnection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpModelPickerActionTest {
    @Test
    fun draftsDoNotOfferReconnect() {
        assertFalse(canReconnectAcpModelPicker("", null))
        assertFalse(canReconnectAcpModelPicker("", AgentConnection.DISCONNECTED))
    }

    @Test
    fun existingSessionsOfferReconnectWhenNotReadyOrConnecting() {
        assertTrue(canReconnectAcpModelPicker("existing", null))
        assertTrue(canReconnectAcpModelPicker("existing", AgentConnection.DISCONNECTED))
        assertFalse(canReconnectAcpModelPicker("existing", AgentConnection.CONNECTING))
        assertFalse(canReconnectAcpModelPicker("existing", AgentConnection.READY))
    }
}
