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

    @Test fun managedResolverRefreshReopensNewFileByGuestPath() = withRoot { root ->
        val resolver = root.resolve("etc/resolv.conf")
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, listOf("192.0.2.53")))
        assertTrue(resolver.readText().contains("nameserver 192.0.2.53\n"))
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, listOf("2001:db8::53")))
        assertFalse(resolver.readText().contains("192.0.2.53"))
        assertTrue(resolver.readText().contains("nameserver 2001:db8:"))
        assertEquals(LinuxGuestDnsFiles.Result.MANAGED, LinuxGuestDnsFiles.update(root, emptyList()))
        assertFalse(resolver.readText().contains("nameserver"))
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
}
