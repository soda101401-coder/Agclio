package ai.antigem.data.memory

import org.junit.Assert.*
import org.junit.Test

class NativeMemoryOriginTest {
    @Test fun provenanceRoundTripAndEditDetection() {
        val origin = NativeMemoryOrigin.capture("agy", "rule", "/private/path", "a\r\nb", "a")
        assertEquals(origin, NativeMemoryOrigin.parse(origin.encoded))
        assertFalse(origin.encoded.contains("/private/path"))
        assertFalse(origin.isEdited("a\n"))
        assertTrue(origin.isEdited("b"))
        assertNull(NativeMemoryOrigin.parse("old-source"))
        assertNull(NativeMemoryOrigin.parse(origin.encoded.replace("agy:rule", "agy:summary")))
    }
}
