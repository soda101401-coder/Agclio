package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.acp.AcpDraftModelsPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpModelPickerActionTest {
    @Test
    fun eligibleDraftLoadsNativeOptionsWithoutReconnecting() {
        assertEquals(AcpModelPickerAction.LOAD_DRAFT, acpModelPickerAction("", null, null, true))
        assertEquals(AcpModelPickerAction.LOAD_DRAFT, acpModelPickerAction("", AgentConnection.READY, null, true))
    }

    @Test
    fun unsupportedDraftNeverOffersReconnectWithoutNativeSession() {
        assertEquals(AcpModelPickerAction.NONE, acpModelPickerAction("", null, AcpDraftModelsPhase.UNSUPPORTED, true))
        assertEquals(AcpModelPickerAction.NONE, acpModelPickerAction("", null, null, false))
    }

    @Test
    fun knownSessionRetainsItsReconnectAndReadyListUsesNeitherAction() {
        assertEquals(AcpModelPickerAction.RECONNECT, acpModelPickerAction("existing", null, null, false))
        assertEquals(AcpModelPickerAction.NONE, acpModelPickerAction("existing", AgentConnection.CONNECTING, null, false))
        assertEquals(AcpModelPickerAction.NONE, acpModelPickerAction("existing", AgentConnection.READY, null, false))
    }
}
