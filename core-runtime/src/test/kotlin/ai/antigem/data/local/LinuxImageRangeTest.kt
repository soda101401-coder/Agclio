package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxImageRangeTest {
    @Test fun onlyExactRemainingRangeAccepted() {
        assertTrue(LinuxEnvironmentManager.validRange("bytes 5-9/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 0-9/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 5-8/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 5-9/11", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange(null, 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 0-9/10", 0, 10))
    }
}
