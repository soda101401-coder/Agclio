package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxImageSourcesTest {
    @Test fun cellularNetworkOverridesLocale() {
        assertTrue(LinuxImageSources.preferDomestic("cn", "US"))
        assertFalse(LinuxImageSources.preferDomestic("us", "CN"))
        assertTrue(LinuxImageSources.preferDomestic("", "CN"))
        assertFalse(LinuxImageSources.preferDomestic(null, ""))
    }

    @Test fun domesticOfficialArchiveCoverage() {
        for (distro in LinuxTerminalRuntime.entries) {
            val sources = LinuxImageSources.domestic(distro)
            when (distro) {
                LinuxTerminalRuntime.DEBIAN -> assertTrue(sources.isEmpty())
                LinuxTerminalRuntime.ROCKY ->
                    assertEquals(listOf("Aliyun", "Huawei Cloud"), sources.map { it.label })
                else ->
                    assertEquals(listOf("Aliyun", "Huawei Cloud", "Tsinghua", "USTC"), sources.map { it.label })
            }
            // All mirrors of this release must point to the same official artifact/checksum name.
            assertTrue(sources.map { it.directory to it.filename }.distinct().size <= 1)
            assertTrue(sources.map { it.checksum }.distinct().size <= 1)
        }
    }

    @Test fun sourceMetadataDoesNotRequireKnownMirrorNames() {
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("https-archive:Huawei Cloud"))
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("https-archive:USTC"))
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("https-archive:New mirror"))
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("local-zip"))
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("backup-unverified"))
        assertFalse(LinuxInstalledImageReceipt.validSourceMetadata("bad\nrecord"))
        assertFalse(LinuxInstalledImageReceipt.validSourceMetadata(""))
        assertFalse(LinuxInstalledImageReceipt.validSourceMetadata("x".repeat(257)))
    }

    @Test fun checksumRequiresExactFilenameAndRejectsConflict() {
        val digest = "a".repeat(64)
        val other = "b".repeat(64)
        assertEquals("sha256:$digest", LinuxImageSources.checksum("$digest  *rootfs.tar.xz", "rootfs.tar.xz"))
        assertEquals("sha256:$digest", LinuxImageSources.checksum("SHA256 (rootfs.tar.xz) = $digest", "rootfs.tar.xz"))
        assertNull(LinuxImageSources.checksum("$digest  other-rootfs.tar.xz", "rootfs.tar.xz"))
        assertNull(LinuxImageSources.checksum("$digest  rootfs.tar.xz\n$other  rootfs.tar.xz", "rootfs.tar.xz"))
    }

    @Test fun releaseMustMatchRequestedDistroAndMajorVersion() {
        assertTrue(LinuxImageSources.releaseMatches(LinuxTerminalRuntime.UBUNTU, "ID=ubuntu\nVERSION_ID=\"24.04\""))
        assertTrue(LinuxImageSources.releaseMatches(LinuxTerminalRuntime.ROCKY, "ID=\"rocky\"\nVERSION_ID=\"10.3\""))
        assertFalse(LinuxImageSources.releaseMatches(LinuxTerminalRuntime.ALPINE, "ID=alpine\nVERSION_ID=3.25.0"))
        assertFalse(LinuxImageSources.releaseMatches(LinuxTerminalRuntime.DEBIAN, "ID=ubuntu\nVERSION_ID=13"))
        assertFalse(LinuxImageSources.releaseMatches(LinuxTerminalRuntime.FEDORA, "ID=fedora\nVERSION_ID=45"))
    }
}
