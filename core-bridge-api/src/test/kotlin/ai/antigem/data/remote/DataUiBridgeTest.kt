package ai.antigem.data.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class DataUiBridgeTest {
    @Test
    fun extensionHostPort_usesRegisteredProvider() {
        val prev = DataUiBridge.extensionHostPortProvider
        try {
            DataUiBridge.extensionHostPortProvider = null
            assertEquals(0, DataUiBridge.extensionHostPort())
            DataUiBridge.extensionHostPortProvider = { 9876 }
            assertEquals(9876, DataUiBridge.extensionHostPort())
        } finally {
            DataUiBridge.extensionHostPortProvider = prev
        }
    }
}
