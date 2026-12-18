package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxSystemManagementTest {
    private val ubuntu = LinuxTerminalRuntime.UBUNTU

    @Test fun nativePackageFamiliesAndSupport() {
        assertEquals(LinuxSystemManagement.PackageFamily.APT, LinuxSystemManagement.family(ubuntu))
        assertEquals(LinuxSystemManagement.PackageFamily.APT, LinuxSystemManagement.family(LinuxTerminalRuntime.DEBIAN))
        assertEquals(LinuxSystemManagement.PackageFamily.APK, LinuxSystemManagement.family(LinuxTerminalRuntime.ALPINE))
        assertEquals(LinuxSystemManagement.PackageFamily.RPM, LinuxSystemManagement.family(LinuxTerminalRuntime.FEDORA))
        assertEquals(LinuxSystemManagement.PackageFamily.RPM, LinuxSystemManagement.family(LinuxTerminalRuntime.ROCKY))
        assertFalse(LinuxSystemManagement.supports(LinuxTerminalRuntime.FEDORA, LinuxSystemManagement.Query.UPDATES))
        assertTrue(runCatching { LinuxSystemManagement.mutationArgv(LinuxTerminalRuntime.ALPINE, LinuxSystemManagement.Action.INSTALL, "git") }.isFailure)
    }

    @Test fun exactNamesRejectAptModifiersAndShellInput() {
        assertEquals("libssl3:arm64", LinuxSystemManagement.packageName("libssl3:arm64"))
        for (value in listOf("--help", "git+", "git-", "git;id", "git\nsh", "git*", "git=2", "/tmp/git.deb")) {
            assertTrue(value, runCatching { LinuxSystemManagement.packageName(value) }.isFailure)
        }
        assertTrue(runCatching { LinuxSystemManagement.mutationArgv(ubuntu, LinuxSystemManagement.Action.REMOVE, "dpkg") }.isFailure)
        val install = LinuxSystemManagement.mutationArgv(ubuntu, LinuxSystemManagement.Action.INSTALL, "git")
        assertEquals("apt-get", install.first())
        assertTrue("--no-remove" in install)
        assertTrue("DPkg::Lock::Timeout=30" in install)
        assertEquals(listOf("--", "git"), install.takeLast(2))
        assertTrue("--only-upgrade" in LinuxSystemManagement.mutationArgv(ubuntu, LinuxSystemManagement.Action.UPGRADE_ONE, "git"))
        assertEquals("upgrade", LinuxSystemManagement.mutationArgv(ubuntu, LinuxSystemManagement.Action.UPGRADE_SYSTEM, "").last())
        assertTrue(LinuxSystemManagement.packageCommand(ubuntu, LinuxSystemManagement.Action.REMOVE, "git").contains("Essential or required package"))
    }

    @Test fun packageRecordsPreserveIncompleteStatus() {
        val rows = LinuxSystemManagement.parseInstalled("git\t2.43\tii \t100\tno\toptional\nlibc6:arm64\t2.39\tiU \t200\tyes\trequired\ninvalid")
        assertEquals(2, rows.size)
        assertEquals("ii ", rows[0].status)
        assertEquals(100L, rows[0].installedKiB)
        assertEquals("iU ", rows[1].status)
        assertTrue(rows[1].protected)
    }

    @Test fun socketObservationSeparatesAddressFamiliesAndOwnership() {
        val report = LinuxSystemManagement.parsePorts("""
            agclio-sockets=ss4
            tcp LISTEN 0 128 127.0.0.1:8080 0.0.0.0:* users:(("server",pid=5,fd=3))
            udp UNCONN 0 0 0.0.0.0:5353 0.0.0.0:*
            agclio-sockets=ss6
            tcp LISTEN 0 128 [::]:443 [::]:*
            agclio-sockets=complete
        """.trimIndent(), 0)
        assertTrue(report.complete)
        assertEquals(3, report.sockets.size)
        assertEquals(LinuxSystemManagement.Binding.LOOPBACK, report.sockets[0].binding)
        assertNotNull(report.sockets[0].ownerObservation)
        assertEquals("UDP", report.sockets[1].protocol)
        assertNull(report.sockets[1].ownerObservation)
        assertEquals("IPv6", report.sockets[2].family)
        assertEquals(LinuxSystemManagement.Binding.ALL_INTERFACES, report.sockets[2].binding)
    }

    @Test fun deniedSocketQueryNeverInventsRows() {
        val report = LinuxSystemManagement.parsePorts("agclio-sockets=ss4\nCannot open netlink socket: Permission denied", 1)
        assertFalse(report.complete)
        assertTrue(report.sockets.isEmpty())
        assertTrue(report.diagnostics.contains("Permission denied"))
    }

    @Test fun inodeAccountingDoesNotCountHardlinkAliasesTwice() {
        val seen = LinuxSystemStorage.InodeSet()
        assertTrue(seen.add(1, 42))
        assertFalse(seen.add(1, 42))
        assertTrue(seen.add(2, 42))
    }

    @Test fun storageScopesAreDisjointAndExternalMountsExcluded() {
        val category = LinuxSystemStorage::category
        assertEquals(LinuxSystemStorage.Category.HOME, category("root/.config/a"))
        assertEquals(LinuxSystemStorage.Category.PACKAGE_DATABASE, category("var/lib/dpkg/status"))
        assertEquals(LinuxSystemStorage.Category.PACKAGE_CACHE, category("var/cache/apt/archives/a.deb"))
        assertEquals(LinuxSystemStorage.Category.PROJECTIONS, category("opt/agclio/kernel-cli/bin/tool"))
        assertEquals(LinuxSystemStorage.Category.ROOTFS, category("usr/bin/git"))
        assertNull(category("opt/agclio/projects/a"))
        assertNull(category("proc/meminfo"))
        assertEquals(LinuxSystemStorage.Category.PACKAGE_DATABASE, category("var/lib/dpkg"))
        assertEquals(LinuxSystemStorage.Category.PACKAGE_CACHE, category("var/cache/apt/"))
        assertEquals(LinuxSystemStorage.Category.ROOTFS, category("var/lib/dpkg-backup/status"))
        assertEquals(LinuxSystemStorage.Category.ROOTFS, category("var/cache/aptitude/cache"))
        assertEquals(LinuxSystemStorage.Category.ROOTFS, category("opt/agclio/projects-old/a"))
        assertEquals(LinuxSystemStorage.Category.ROOTFS, category("proc-info/meminfo"))
        assertEquals(LinuxSystemStorage.Category.ROOTFS, category("root-other/file"))
    }
}
