package ai.antigem.data.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class DataUiBridgeTest {
    @Test
    fun localBridgePort_usesRegisteredProvider() {
        val prev = DataUiBridge.localBridgeBoundPortProvider
        try {
            DataUiBridge.localBridgeBoundPortProvider = { 9876 }
            assertEquals(9876, DataUiBridge.localBridgeBoundPort())
        } finally {
            DataUiBridge.localBridgeBoundPortProvider = prev
        }
    }
}
