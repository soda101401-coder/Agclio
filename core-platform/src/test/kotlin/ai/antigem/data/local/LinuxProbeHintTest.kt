package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxProbeHintTest {
    @Test fun verifiedProotResultRetainsEveryObservedCapability() {
        val observed = LinuxCompatibility.ProotCapabilities(
            compatibilityMode = true,
            hardLinks = LinuxCompatibility.HardLinks.UNAVAILABLE,
            simulatedHardLinks = LinuxCompatibility.HardLinks.UNKNOWN,
            identity = LinuxCompatibility.Capability.AVAILABLE,
            permissions = LinuxCompatibility.Capability.AVAILABLE,
            fileLocks = LinuxCompatibility.Capability.UNAVAILABLE,
            packagePrerequisites = LinuxCompatibility.Capability.UNKNOWN
        )
        assertEquals(observed, LinuxCompatibility.decodeProotResult(LinuxCompatibility.encodeProotResult(observed)))
    }

    @Test fun legacyHintsAndMalformedResultsAreNotTreatedAsVerified() {
        for (value in listOf("", "true", "false", "true,AVAILABLE", "yes,AVAILABLE,UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN",
            "true,INVALID,UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN")) {
            assertNull(LinuxCompatibility.decodeProotResult(value))
        }
    }
}
