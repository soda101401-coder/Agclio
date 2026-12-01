package ai.antigem.data.local

import java.net.InetSocketAddress
import java.net.ServerSocket
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RustAgyHubRuntimeTest {
    @Test
    fun occupiedPreferredPortUsesAnotherLoopbackPort() {
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress("127.0.0.1", 0))
            val selected = RustAgyHubRuntime.selectPort(listener.localPort)
            assertTrue(selected in 1..65535)
            assertNotEquals(listener.localPort, selected)
            assertTrue(RustAgyHubRuntime.portAvailable(selected))
        }
    }
}
