package ai.antigem.data.agent.opencode

import org.junit.Assert.*
import org.junit.Test
import okio.ByteString.Companion.toByteString

class OpenCodeNativePtyProbeTest {
    @Test fun nativeCursorMustBeTypedAndNonNegative() {
        fun frame(json: String) = (byteArrayOf(0) + json.toByteArray()).toByteString()
        assertEquals(42L, OpenCodeNativePtyTransport.cursor(frame("""{"cursor":42}""")))
        assertNull(OpenCodeNativePtyTransport.cursor(frame("""{"cursor":"42"}""")))
        assertNull(OpenCodeNativePtyTransport.cursor(frame("""{"cursor":-1}""")))
    }
}
