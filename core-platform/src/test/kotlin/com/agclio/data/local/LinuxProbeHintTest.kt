package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxProbeHintTest {
    private fun decode(output: String) = LinuxCompatibility.decodeGuestResult(output, LinuxExecutorMode.AGCLIO_RT_NORMAL)

    @Test fun onlyRetainedExecutorHasLaunchMode() {
        assertEquals(LinuxExecutorMode.AGCLIO_RT_NORMAL, LinuxCompatibility.launchMode(LinuxExecutor.AGCLIO_RT))
        assertEquals(LinuxExecutorMode.ROOT_NORMAL, LinuxCompatibility.launchMode(LinuxExecutor.ROOT))
        for (retired in listOf(LinuxExecutor.CREST, LinuxExecutor.BURROW)) {
            assertTrue(runCatching { LinuxCompatibility.launchMode(retired) }.isFailure)
        }
    }

    @Test fun retainedGuestHintRetainsObservedCapabilitiesAndReadOnlyMappings() {
        val output = listOf("identity=available", "permissions=available",
            "hardlink=available", "flock=available", "package-prerequisites=available",
            "agclio-filesystem=ready").joinToString("\n")
        val observation = checkNotNull(decode(output))
        assertEquals(LinuxExecutorMode.AGCLIO_RT_NORMAL, observation.mode)
        assertEquals("AVAILABLE", observation.capabilities["hardlinks"])
        assertEquals("AVAILABLE", observation.capabilities["identity"])
        assertEquals("AVAILABLE", observation.capabilities["permissions"])
        assertEquals("AVAILABLE", observation.capabilities["fileLocks"])
        assertEquals("AVAILABLE", observation.capabilities["packagePrerequisites"])
        assertEquals("AVAILABLE", observation.capabilities["readOnlyMappings"])
        val root = checkNotNull(LinuxCompatibility.decodeGuestResult(output, LinuxExecutorMode.ROOT_NORMAL))
        assertEquals(LinuxExecutorMode.ROOT_NORMAL, root.mode)
        assertEquals(observation.capabilities, root.capabilities)

        val explicitAvailable = checkNotNull(decode("read-only-mappings=available\n$output"))
        assertEquals("AVAILABLE", explicitAvailable.capabilities["readOnlyMappings"])

        val explicitUnavailable = checkNotNull(decode("read-only-mappings=unavailable\n$output"))
        assertEquals("UNAVAILABLE", explicitUnavailable.capabilities["readOnlyMappings"])

        val explicitUnsupported = checkNotNull(decode("read-only-mappings=unsupported\n$output"))
        assertEquals("UNSUPPORTED", explicitUnsupported.capabilities["readOnlyMappings"])

        assertNull(decode(""))
        assertNull(decode("agclio-filesystem=ready"))
        assertNull(decode(output.replace("identity=available", "identity=unavailable")))
        assertNull(decode(output.replace("agclio-filesystem=ready", "")))
    }

    @Test fun hostVersionUsesRetainedEngineHeaders() {
        assertEquals("agclio-rt version 0.2.0", LinuxCompatibility.parseHostVersion("agclio-rt version 0.2.0\npagesz=4096"))
        assertEquals("agclio-root-chroot 0.2.0", LinuxCompatibility.parseHostVersion("agclio-root-chroot 0.2.0"))
        assertEquals("version=0.1", LinuxCompatibility.parseHostVersion("version=0.1\npagesz=16384"))
    }

    @Test fun hostProbeUsesVersionOnlyWhenNeeded() {
        val probeWithoutVersion = listOf(
            "pagesz=16384",
            "memfd_create=ok",
            "no_new_privs=ok",
            "seccomp_filter=ok"
        ).joinToString("\n")

        assertNull(LinuxCompatibility.parseHostVersion(probeWithoutVersion))

        var fallbackCalls = 0
        val merged = LinuxCompatibility.mergeHostVersion(probeWithoutVersion) {
            fallbackCalls++
            "agclio-rt version 0.2.0\n"
        }
        assertEquals(1, fallbackCalls)
        assertEquals("agclio-rt version 0.2.0", LinuxCompatibility.parseHostVersion(merged))
        assertTrue(merged.contains("pagesz=16384"))

        val unchanged = LinuxCompatibility.mergeHostVersion(merged) {
            fail("Fallback -V must not run when --probe already emitted a version line")
            null
        }
        assertEquals(merged, unchanged)

        val noVersionAvailable = LinuxCompatibility.mergeHostVersion(probeWithoutVersion) { null }
        assertEquals(probeWithoutVersion, noVersionAvailable)
    }
}
