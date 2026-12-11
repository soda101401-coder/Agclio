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
    @Test fun crestHintRetainsObservedCapabilitiesAndRejectsShellOnlySuccess() {
        val output = listOf("true", "identity=available", "permissions=available",
            "hardlink=unavailable", "flock=available", "package-prerequisites=available",
            "agclio-filesystem=ready").joinToString("\n")
        val observation = checkNotNull(LinuxCompatibility.decodeCrestResult(output))
        assertEquals(LinuxExecutorMode.CREST_FILE_BACKED, observation.mode)
        assertEquals("UNAVAILABLE", observation.capabilities["hardlinks"])
        assertEquals("AVAILABLE", observation.capabilities["identity"])
        assertEquals("AVAILABLE", observation.capabilities["packagePrerequisites"])
        assertNull(LinuxCompatibility.decodeCrestResult("true"))
        assertNull(LinuxCompatibility.decodeCrestResult("true\nagclio-crest=ready"))
        assertNull(LinuxCompatibility.decodeCrestResult(output.replace("identity=available", "identity=unavailable")))
        assertNull(LinuxCompatibility.decodeCrestResult(output.replace("agclio-filesystem=ready", "")))
    }

    @Test fun burrowHintRetainsObservedCapabilitiesAndRejectsShellOnlySuccess() {
        val output = listOf("identity=available", "permissions=available",
            "hardlink=available", "flock=available", "package-prerequisites=available",
            "agclio-filesystem=ready").joinToString("\n")
        val observation = checkNotNull(LinuxCompatibility.decodeBurrowResult(output))
        assertEquals(LinuxExecutorMode.BURROW_NORMAL, observation.mode)
        assertEquals("AVAILABLE", observation.capabilities["hardlinks"])
        assertEquals("AVAILABLE", observation.capabilities["identity"])
        assertEquals("AVAILABLE", observation.capabilities["permissions"])
        assertEquals("AVAILABLE", observation.capabilities["fileLocks"])
        assertEquals("AVAILABLE", observation.capabilities["packagePrerequisites"])
        assertEquals("UNSUPPORTED", observation.capabilities["readOnlyMappings"])
        assertNull(LinuxCompatibility.decodeBurrowResult(""))
        assertNull(LinuxCompatibility.decodeBurrowResult("agclio-burrow=ready"))
        assertNull(LinuxCompatibility.decodeBurrowResult(output.replace("identity=available", "identity=unavailable")))
        assertNull(LinuxCompatibility.decodeBurrowResult(output.replace("agclio-filesystem=ready", "")))
    }
}
