package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class LinuxGuestDnsFilesTest {
    private fun withRoot(test: (File) -> Unit) {
        val base = Files.createTempDirectory("agclio-dns").toFile()
        try {
            val root = base.resolve("environment/rootfs")
            root.resolve("etc").mkdirs()
            test(root)
        } finally { base.deleteRecursively() }
    }

    @Test fun explicitAutoPolicyDoesNotInheritLegacyPreference() = withRoot { root ->
        assertEquals("guest", LinuxGuestDnsFiles.readPolicy(root) { "guest" })
        LinuxGuestDnsFiles.writePolicy(root, null)
        assertNull(LinuxGuestDnsFiles.readPolicy(root) { error("must not read legacy preference") })
        LinuxGuestDnsFiles.writePolicy(root, "192.0.2.53")
        assertEquals("192.0.2.53", LinuxGuestDnsFiles.readPolicy(root) { "guest" })
        LinuxGuestDnsFiles.writePolicy(root, "android")
        assertEquals("android", LinuxGuestDnsFiles.readPolicy(root) { error("must not read legacy preference") })
        LinuxGuestDnsFiles.writePolicy(root, null)
    }

    @Test fun managedResolverRefreshReopensNewFileByGuestPath() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, listOf("192.0.2.53")))
        assertTrue(resolver.readText().contains("nameserver 192.0.2.53\n"))
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, listOf("2001:db8::53")))
        assertFalse(resolver.readText().contains("192.0.2.53"))
        assertTrue(resolver.readText().contains("nameserver 2001:db8:"))
        val before = resolver.readBytes()
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, emptyList()))
        assertArrayEquals(before, resolver.readBytes())
        assertEquals(LinuxGuestDnsFiles.normalizeServers(listOf("2001:db8::53")), LinuxGuestDnsFiles.configuredServers(root))
    }

    @Test fun noResolverAddressesDoNotCreateEmptyFileOrBackup() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, emptyList()))
        assertFalse(resolver.exists())
        assertFalse(LinuxGuestDnsFiles.hasBackup(root))
        assertTrue(runCatching { LinuxGuestDnsFiles.takeover(root, emptyList()) }.isFailure)
        assertFalse(resolver.exists())
        assertFalse(LinuxGuestDnsFiles.hasBackup(root))
    }

    @Test fun assignedSearchDomainsFollowNetworkWithoutReplacingGuestEdits() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED,
            LinuxGuestDnsFiles.update(root, listOf("2001:db8::53"), listOf("Corp.Example.", "vpn.example", "bad\nnameserver 1.1.1.1")))
        assertTrue(resolver.readText().contains("search corp.example vpn.example\n"))
        assertFalse(resolver.readText().contains("1.1.1.1"))
        LinuxGuestDnsFiles.update(root, listOf("2001:db8::54"), listOf("other.example"))
        assertTrue(resolver.readText().contains("search other.example\n"))
        assertFalse(resolver.readText().contains("corp.example"))
        LinuxGuestDnsFiles.update(root, listOf("2001:db8::54"))
        assertFalse(resolver.readText().contains("search "))
        LinuxGuestDnsFiles.updateTermux(root.resolve("glibc").apply { resolve("etc").mkdirs() },
            listOf("192.0.2.53"), listOf("vpn.example"))
        assertTrue(root.resolve("glibc/etc/resolv.conf").readText().contains("search vpn.example\n"))
    }

    @Test fun termuxResolverFollowsNetworkChangesAndPreservesUserEdits() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        resolver.writeText("nameserver 8.8.8.8\nnameserver 8.8.4.4\nnameserver 1.1.1.1\n")
        Files.setPosixFilePermissions(resolver.toPath(),
            java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED,
            LinuxGuestDnsFiles.updateTermux(root, listOf("192.0.2.53")))
        assertTrue(resolver.readText().contains("nameserver 192.0.2.53"))
        assertTrue(root.resolve("android-resolver-owner").isFile)
        assertFalse(root.parentFile.resolve("android-resolver-owner").exists())
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED,
            LinuxGuestDnsFiles.updateTermux(root, listOf("198.51.100.53")))
        val afterHandover = resolver.readText()
        assertTrue(afterHandover.contains("nameserver 198.51.100.53"))
        assertFalse(afterHandover.contains("192.0.2.53"))
        LinuxGuestDnsFiles.updateTermux(root, emptyList())
        assertEquals(afterHandover, resolver.readText())
        resolver.appendText("search custom.example\n")
        val custom = resolver.readText()
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED,
            LinuxGuestDnsFiles.updateTermux(root, listOf("203.0.113.53")))
        assertEquals(custom, resolver.readText())
    }

    @Test fun termuxCustomResolverAndGlibcSymlinkRemainUntouched() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf").apply { writeText("nameserver 192.0.2.9\n") }
        val glibc = root.resolve("glibc")
        val link = glibc.resolve("etc/resolv.conf")
        link.parentFile.mkdirs()
        Files.createSymbolicLink(link.toPath(), resolver.toPath())
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED,
            LinuxGuestDnsFiles.updateTermux(root, listOf("198.51.100.53")))
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED,
            LinuxGuestDnsFiles.updateTermux(glibc, listOf("198.51.100.53")))
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("nameserver 192.0.2.9\n", resolver.readText())
    }

    @Test fun modifiedManagedFileIsNeverOverwritten() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        LinuxGuestDnsFiles.update(root, listOf("192.0.2.53"))
        val custom = resolver.readText() + "search example.invalid\n"
        resolver.writeText(custom)
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED, LinuxGuestDnsFiles.update(root, listOf("198.51.100.53")))
        assertEquals(custom, resolver.readText())
    }

    @Test fun preexistingResolverAndDanglingSymlinkRemainUntouched() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        resolver.writeText("nameserver 192.0.2.1\n")
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED, LinuxGuestDnsFiles.update(root, listOf("192.0.2.2")))
        assertEquals("nameserver 192.0.2.1\n", resolver.readText())
        resolver.delete()
        Files.createSymbolicLink(resolver.toPath(), java.nio.file.Paths.get("../run/systemd/resolve/stub-resolv.conf"))
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED, LinuxGuestDnsFiles.update(root, listOf("192.0.2.2")))
        assertTrue(Files.isSymbolicLink(resolver.toPath()))
        Files.delete(resolver.toPath())
    }

    @Test fun rejectsSymlinkEtcAndNonNumericDns() = withRoot { root ->
        val target = root.resolve("outside").apply { mkdir() }
        root.resolve("etc").delete()
        Files.createSymbolicLink(root.resolve("etc").toPath(), target.toPath())
        assertEquals(LinuxGuestDnsFiles.Result.UNSAFE_PATH, LinuxGuestDnsFiles.update(root, listOf("192.0.2.1")))
        assertFalse(target.resolve("resolv.conf").exists())
        assertEquals(listOf("192.0.2.1"), LinuxGuestDnsFiles.normalizeServers(
            listOf("dns.example", "192.0.2.1", "192.0.2.1", "256.0.0.1", "fe80::1%wlan0", "1.1.1.1\nsearch bad")))
        Files.delete(root.resolve("etc").toPath())
    }

    @Test fun explicitTakeoverAndRestoreBrokenAbsoluteLink() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf").toPath()
        val link = java.nio.file.Paths.get("/run/systemd/resolve/stub-resolv.conf")
        Files.createSymbolicLink(resolver, link)
        assertEquals(LinuxGuestDnsFiles.Resolver.BROKEN_LINK, LinuxGuestDnsFiles.resolver(root))
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.takeover(root, listOf("192.0.2.1")))
        assertFalse(Files.isSymbolicLink(resolver))
        assertTrue(LinuxGuestDnsFiles.hasBackup(root))
        LinuxGuestDnsFiles.restore(root)
        assertTrue(Files.isSymbolicLink(resolver))
        assertEquals(link, Files.readSymbolicLink(resolver))
        assertFalse(LinuxGuestDnsFiles.hasBackup(root))
    }

    @Test fun originalBytesAndModeRestoredAndGuestEditsProtected() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        val original = byteArrayOf(0x23, 0x20, 0xff.toByte(), 10)
        resolver.writeBytes(original)
        Files.setPosixFilePermissions(resolver.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        LinuxGuestDnsFiles.takeover(root, listOf("192.0.2.1"))
        val managed = resolver.readBytes()
        resolver.appendText("# guest edit\n")
        assertTrue(runCatching { LinuxGuestDnsFiles.restore(root) }.isFailure)
        resolver.writeBytes(managed)
        LinuxGuestDnsFiles.restore(root)
        assertArrayEquals(original, resolver.readBytes())
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(resolver.toPath())))
    }

    @Test fun secondTakeoverDoesNotDestroyNewGuestEdits() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf").apply { writeText("original\n") }
        LinuxGuestDnsFiles.takeover(root, listOf("192.0.2.1"))
        resolver.writeText("new guest configuration\n")
        assertTrue(runCatching { LinuxGuestDnsFiles.takeover(root, listOf("192.0.2.2")) }.isFailure)
        assertEquals("new guest configuration\n", resolver.readText())
        assertTrue(LinuxGuestDnsFiles.hasBackup(root))
    }

    @Test fun originalAbsentCanBeRestored() = withRoot { root ->
        LinuxGuestDnsFiles.update(root, listOf("192.0.2.1"))
        LinuxGuestDnsFiles.restore(root)
        assertFalse(root.resolve("etc/resolv.conf").exists())
    }

    @Test fun unsafeMetadataPreventsWrite() = withRoot { root ->
        val original = root.resolve("etc/resolv.conf").apply { writeText("guest\n") }
        val host = root.parentFile.resolve("outside").apply { writeText("keep") }
        val backup = root.parentFile.resolve("android-resolver-original")
        Files.createSymbolicLink(backup.toPath(), host.toPath())
        assertTrue(runCatching { LinuxGuestDnsFiles.takeover(root, listOf("192.0.2.1")) }.isFailure)
        assertEquals("guest\n", original.readText())
        assertEquals("keep", host.readText())
        Files.delete(backup.toPath())
    }

    @Test fun pendingReceiptRecoveryDoesNotReplaceUnknownGuestEdit() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        val before = "# Agclio managed resolver\nnameserver 192.0.2.1\n"
        val after = "# Agclio managed resolver\nnameserver 192.0.2.2\n"
        fun b64(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray())
        fun entry(value: String) = "file:rw-r--r--:" + b64(value)
        LinuxGuestDnsFiles.update(root, listOf("192.0.2.1"))
        val journal = root.parentFile.resolve("android-resolver-pending")
        val record = listOf("v1", entry(before), entry(after), b64(after), "update").joinToString("\n")
        journal.writeText(record)
        resolver.writeText(after)
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.ownership(root))
        assertFalse(journal.exists())
        journal.writeText(record)
        resolver.writeText("user data\n")
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED, LinuxGuestDnsFiles.update(root, listOf("192.0.2.3")))
        assertEquals("user data\n", resolver.readText())
        assertTrue(journal.exists())
    }

    @Test fun permissionOnlyGuestEditRemainsOwnedByGuest() = withRoot { root ->
        LinuxGuestDnsFiles.update(root, listOf("192.0.2.1"))
        val resolver = root.resolve("etc/resolv.conf")
        Files.setPosixFilePermissions(resolver.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        assertEquals(LinuxGuestDnsFiles.Result.GUEST_OWNED, LinuxGuestDnsFiles.update(root, listOf("192.0.2.2")))
        assertTrue(resolver.readText().contains("192.0.2.1"))
        assertTrue(runCatching { LinuxGuestDnsFiles.restore(root) }.isFailure)
    }

    @Test fun scopedAndUnspecifiedAddressesAreNotInjected() {
        assertEquals(listOf("192.0.2.1"), LinuxGuestDnsFiles.normalizeServers(
            listOf("fe80::1", "fe80::1%wlan0", "::", "0.0.0.0", "224.0.0.1", "192.0.2.1")))
    }
}
