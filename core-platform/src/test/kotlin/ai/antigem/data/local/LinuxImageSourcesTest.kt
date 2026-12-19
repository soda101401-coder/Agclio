package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxImageSourcesTest {
    @Test fun deviceLocaleAndTimeZoneDetermineDomesticPreference() {
        assertTrue(LinuxImageSources.preferDomestic(java.util.Locale("zh", "CN"), "UTC"))
        assertTrue(LinuxImageSources.preferDomestic(java.util.Locale("zh"), "America/Los_Angeles"))
        assertTrue(LinuxImageSources.preferDomestic(java.util.Locale("en", "US"), "Asia/Shanghai"))
        assertTrue(LinuxImageSources.preferDomestic(java.util.Locale("en", "US"), "Asia/Urumqi"))
        assertFalse(LinuxImageSources.preferDomestic(java.util.Locale("zh", "TW"), "Asia/Taipei"))
        assertFalse(LinuxImageSources.preferDomestic(java.util.Locale("zh", "HK"), "Asia/Hong_Kong"))
        assertFalse(LinuxImageSources.preferDomestic(java.util.Locale("en", "US"), "America/Los_Angeles"))
        assertTrue(LinuxImageSources.isChinaTimeZone("Asia/Shanghai"))
        assertTrue(LinuxImageSources.isChinaTimeZone("Asia/Urumqi"))
        assertFalse(LinuxImageSources.isChinaTimeZone("America/Los_Angeles"))
        assertFalse(LinuxImageSources.isChinaTimeZone("Asia/Taipei"))
        assertEquals(
            listOf(LinuxImageSources.NPM_MIRROR_REGISTRY, LinuxImageSources.NPM_OFFICIAL_REGISTRY),
            LinuxImageSources.npmRegistries(domestic = true),
        )
        assertEquals(
            listOf(LinuxImageSources.NPM_OFFICIAL_REGISTRY, LinuxImageSources.NPM_MIRROR_REGISTRY),
            LinuxImageSources.npmRegistries(domestic = false),
        )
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
                    assertEquals(listOf("Aliyun", "Huawei Cloud", "Tsinghua"), sources.map { it.label })
            }
            val fallbacks = LinuxImageSources.domesticLxcFallback(distro)
            assertEquals(listOf("Tsinghua", "BFSU"), fallbacks.map { it.label })
            assertTrue(fallbacks.all { it.rolling && it.directory.endsWith("/arm64/default/") })
            val international = LinuxImageSources.international(distro)
            assertEquals("Linux Containers", international.last().label)
            if (distro == LinuxTerminalRuntime.UBUNTU) {
                val direct = international.first()
                assertEquals("Canonical", direct.label)
                assertEquals("https://cdimage.ubuntu.com/ubuntu-base/releases/24.04.5/release/SHA256SUMS",
                    direct.base + direct.directory + direct.checksum)
                assertEquals(sources.first().filename, direct.filename)
                assertFalse(direct.rolling)
            } else assertEquals(1, international.size)
        }
    }

    @Test fun availablePreferencesFollowDistroAndTimeZone() {
        val debianChina = LinuxImageSources.availablePreferences(LinuxTerminalRuntime.DEBIAN, chinaTimeZone = true)
        assertEquals(LinuxImageSourcePreference.AUTO, debianChina.first())
        assertEquals(LinuxImageSourcePreference.TSINGHUA, debianChina[1])
        assertEquals(LinuxImageSourcePreference.BFSU, debianChina[2])
        assertFalse(LinuxImageSourcePreference.ALIYUN in debianChina)

        val debianGlobal = LinuxImageSources.availablePreferences(LinuxTerminalRuntime.DEBIAN, chinaTimeZone = false)
        assertEquals(LinuxImageSourcePreference.AUTO, debianGlobal.first())
        assertEquals(LinuxImageSourcePreference.DOCKER_HUB, debianGlobal[1])
        assertEquals(LinuxImageSourcePreference.GCR, debianGlobal[2])

        val ubuntuChina = LinuxImageSources.availablePreferences(LinuxTerminalRuntime.UBUNTU, chinaTimeZone = true)
        assertTrue(LinuxImageSourcePreference.ALIYUN in ubuntuChina)
        assertTrue(LinuxImageSourcePreference.CANONICAL in ubuntuChina)
        assertEquals(ubuntuChina.size, ubuntuChina.distinct().size)
    }

    @Test fun sourceMetadataDoesNotRequireKnownMirrorNames() {
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("https-archive:Huawei Cloud"))
        assertTrue(LinuxInstalledImageReceipt.validSourceMetadata("https-archive:BFSU"))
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
