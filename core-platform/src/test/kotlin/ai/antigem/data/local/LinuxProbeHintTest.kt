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
    @Test fun crestPrefersNormalWithoutRewriteBeforeFileBacked() {
        assertEquals(LinuxExecutorMode.CREST_NORMAL, LinuxCompatibility.CREST_DEFAULT_MODE)
        assertFalse(LinuxCompatibility.CREST_REWRITE_DEFAULT_ENABLED)
        assertEquals(
            listOf(false to false, true to false),
            LinuxCompatibility.CREST_PROBE_CANDIDATES
        )
    }

    @Test fun crestHintRetainsObservedCapabilitiesAndRewriteCapability() {
        val probeBody = listOf("identity=available", "permissions=available",
            "hardlink=unavailable", "flock=available", "package-prerequisites=available",
            "agclio-filesystem=ready").joinToString("\n")

        val normalRewrite = checkNotNull(LinuxCompatibility.decodeCrestResult("false,true\n$probeBody"))
        assertEquals(LinuxExecutorMode.CREST_NORMAL, normalRewrite.mode)
        assertEquals("AVAILABLE", normalRewrite.capabilities["rewrite"])
        assertEquals("UNAVAILABLE", normalRewrite.capabilities["hardlinks"])
        assertEquals("AVAILABLE", normalRewrite.capabilities["identity"])
        assertEquals("AVAILABLE", normalRewrite.capabilities["packagePrerequisites"])

        val normalNoRewrite = checkNotNull(LinuxCompatibility.decodeCrestResult("false,false\n$probeBody"))
        assertEquals(LinuxExecutorMode.CREST_NORMAL, normalNoRewrite.mode)
        assertEquals("UNAVAILABLE", normalNoRewrite.capabilities["rewrite"])

        val legacyNormal = checkNotNull(LinuxCompatibility.decodeCrestResult("false\n$probeBody"))
        assertEquals(LinuxExecutorMode.CREST_NORMAL, legacyNormal.mode)
        assertEquals("UNKNOWN", legacyNormal.capabilities["rewrite"])

        val legacyFileBacked = checkNotNull(LinuxCompatibility.decodeCrestResult("true\n$probeBody"))
        assertEquals(LinuxExecutorMode.CREST_FILE_BACKED, legacyFileBacked.mode)
        assertEquals("UNAVAILABLE", legacyFileBacked.capabilities["rewrite"])

        assertNull(LinuxCompatibility.decodeCrestResult("true,true\n$probeBody"))
        assertNull(LinuxCompatibility.decodeCrestResult("false,invalid\n$probeBody"))
        assertNull(LinuxCompatibility.decodeCrestResult("true"))
        assertNull(LinuxCompatibility.decodeCrestResult("true\nagclio-crest=ready"))
        assertNull(LinuxCompatibility.decodeCrestResult("true\n" + probeBody.replace("identity=available", "identity=unavailable")))
        assertNull(LinuxCompatibility.decodeCrestResult("true\n" + probeBody.replace("agclio-filesystem=ready", "")))
    }

    @Test fun burrowHintRetainsObservedCapabilitiesAndReadOnlyMappings() {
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
        assertEquals("AVAILABLE", observation.capabilities["readOnlyMappings"])

        val explicitAvailable = checkNotNull(LinuxCompatibility.decodeBurrowResult("read-only-mappings=available\n$output"))
        assertEquals("AVAILABLE", explicitAvailable.capabilities["readOnlyMappings"])

        val explicitUnavailable = checkNotNull(LinuxCompatibility.decodeBurrowResult("read-only-mappings=unavailable\n$output"))
        assertEquals("UNAVAILABLE", explicitUnavailable.capabilities["readOnlyMappings"])

        val explicitUnsupported = checkNotNull(LinuxCompatibility.decodeBurrowResult("read-only-mappings=unsupported\n$output"))
        assertEquals("UNSUPPORTED", explicitUnsupported.capabilities["readOnlyMappings"])

        assertNull(LinuxCompatibility.decodeBurrowResult(""))
        assertNull(LinuxCompatibility.decodeBurrowResult("agclio-burrow=ready"))
        assertNull(LinuxCompatibility.decodeBurrowResult(output.replace("identity=available", "identity=unavailable")))
        assertNull(LinuxCompatibility.decodeBurrowResult(output.replace("agclio-filesystem=ready", "")))
    }

    @Test fun burrowHostProbeParsesVersionAndCapabilitiesFromProbeOutput() {
        val probeOutput = listOf(
            "burrow 0.1 (agclio-patched)",
            "pagesz=16384",
            "memfd_create=ok",
            "no_new_privs=ok",
            "seccomp_filter=ok"
        ).joinToString("\n")

        val parsed = LinuxCompatibility.parseBurrowHostProbe(probeOutput)
        assertEquals("burrow 0.1 (agclio-patched)", parsed.version)
        assertEquals("16384", parsed.capabilities["pagesz"])
        assertEquals("ok", parsed.capabilities["memfd_create"])
        assertEquals("ok", parsed.capabilities["no_new_privs"])
        assertEquals("ok", parsed.capabilities["seccomp_filter"])

        assertEquals("burrow 0.1 (agclio-patched)", LinuxCompatibility.parseHostVersion(probeOutput))
        assertEquals("crest-chroot 0.2.0", LinuxCompatibility.parseHostVersion("crest-chroot 0.2.0\n  filter RET_ERRNO    WORKS"))
        assertEquals("PRoot 5.4.0", LinuxCompatibility.parseHostVersion("PRoot 5.4.0"))
        assertEquals("version=0.1", LinuxCompatibility.parseHostVersion("version=0.1\npagesz=16384"))
    }

    @Test fun burrowHostProbeFallsBackToVersionFlagWhenProbeOmitsVersion() {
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
            "burrow 0.1 (agclio-patched)\n"
        }
        assertEquals(1, fallbackCalls)
        val parsed = LinuxCompatibility.parseBurrowHostProbe(merged)
        assertEquals("burrow 0.1 (agclio-patched)", parsed.version)
        assertEquals("16384", parsed.capabilities["pagesz"])
        assertEquals("ok", parsed.capabilities["seccomp_filter"])

        val unchanged = LinuxCompatibility.mergeHostVersion(merged) {
            fail("Fallback -V must not run when --probe already emitted a version line")
            null
        }
        assertEquals(merged, unchanged)

        val noVersionAvailable = LinuxCompatibility.mergeHostVersion(probeWithoutVersion) { null }
        assertEquals(probeWithoutVersion, noVersionAvailable)
    }
}
