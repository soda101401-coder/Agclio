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

    @Test fun domesticCoverageAndInternationalFallback() {
        for (distro in LinuxTerminalRuntime.entries) {
            val sources = LinuxImageSources.domestic(distro)
            assertTrue(sources.none { it.rolling })
            when (distro) {
                LinuxTerminalRuntime.DEBIAN -> assertTrue(sources.isEmpty())
                LinuxTerminalRuntime.ROCKY ->
                    assertEquals(listOf("Aliyun", "Huawei Cloud"), sources.map { it.label })
                else ->
                    assertEquals(listOf("Aliyun", "Huawei Cloud", "Tsinghua", "USTC"), sources.map { it.label })
            }
            val fallback = LinuxImageSources.domesticLxcFallback(distro).single()
            assertEquals("Tsinghua", fallback.label)
            assertTrue(fallback.rolling)
            assertTrue(fallback.directory.endsWith("/arm64/default/"))
            assertEquals("Linux Containers", LinuxImageSources.international(distro).single().label)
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

    @Test fun snapshotsAreBoundedAndCannotRedirect() {
        assertEquals(listOf("20261209_13:01", "20261208_00:01"), LinuxImageSources.snapshots(
            """<a href="https://evil.invalid/20261210_00:01/">bad</a>
               <a href="20261208_00%3A01/">older</a>
               <a href="20261209_13:01/">latest</a>
               <a href="20261201_00:01/">oldest</a>"""))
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
