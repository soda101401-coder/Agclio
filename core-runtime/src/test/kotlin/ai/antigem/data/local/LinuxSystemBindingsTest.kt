package ai.antigem.data.local

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class LinuxSystemBindingsTest {
    @Test fun catalogDigestChangeKeepsInstalledImage() {
        val old = "ubuntu:24.04@sha256:" + "a".repeat(64)
        val latest = "ubuntu:24.04@sha256:" + "b".repeat(64)
        assertTrue(LinuxSystemBindings.validInstalledImage(old, latest))
        assertFalse(LinuxSystemBindings.validInstalledImage(old.replace("ubuntu", "debian"), latest))
        assertFalse(LinuxSystemBindings.validInstalledImage("ubuntu:24.04@sha256:bad", latest))
    }

    @Test fun deviceAllowlistNeverMapsTheWholeHostDeviceTree() {
        val dir = Files.createTempDirectory("agclio-dev").toFile()
        try {
            listOf("null", "zero", "ptmx", "dangerous").forEach { dir.resolve(it).createNewFile() }
            dir.resolve("pts").mkdir()
            assertEquals(setOf("null", "zero", "ptmx", "pts"),
                LinuxSystemBindings.deviceBinds(dir).map { it.substringAfterLast('/') }.toSet())
        } finally { dir.deleteRecursively() }
    }

    @Test fun liveProcFilesArePreservedAndMissingGlobalsAreScoped() {
        val base = Files.createTempDirectory("agclio-proc").toFile().canonicalFile
        try {
            val host = base.resolve("host-proc").apply { mkdir() }
            host.resolve("loadavg").writeText("live\n")
            val root = base.resolve("rootfs").apply { mkdir() }
            val binds = LinuxSystemBindings.prepareProcFallbacks(root, host, 1234)
            assertEquals(listOf(base.resolve("proc-compat/stat").absolutePath + ":/proc/stat"), binds)
            assertTrue(base.resolve("proc-compat/stat").readText().contains("btime 1234\n"))
            assertFalse(base.resolve("proc-compat/loadavg").exists())
            assertFalse(root.resolve("proc/stat").exists())
        } finally { base.deleteRecursively() }
    }

    @Test fun procCompatibilityRejectsSymlinkDirectory() {
        val base = Files.createTempDirectory("agclio-proc-link").toFile().canonicalFile
        try {
            val target = base.resolve("target").apply { mkdir() }
            val root = base.resolve("rootfs").apply { mkdir() }
            val host = base.resolve("host-proc").apply { mkdir() }
            Files.createSymbolicLink(base.resolve("proc-compat").toPath(), target.toPath())
            try {
                LinuxSystemBindings.prepareProcFallbacks(root, host, 1234)
                fail("symlink compatibility directory accepted")
            } catch (_: IllegalArgumentException) {
                assertTrue(target.list().orEmpty().isEmpty())
            }
        } finally { Files.deleteIfExists(base.resolve("proc-compat").toPath()); base.deleteRecursively() }
    }

    @Test fun guestDevicesPreserveExistingLinksAndCreateMissingPaths() {
        val root = Files.createTempDirectory("agclio-guest").toFile()
        try {
            val dev = root.resolve("dev").apply { mkdir() }
            Files.createSymbolicLink(dev.resolve("stdout").toPath(), java.nio.file.Paths.get("custom"))
            LinuxSystemBindings.prepareGuestDevices(root)
            assertEquals("custom", Files.readSymbolicLink(dev.resolve("stdout").toPath()).toString())
            assertEquals("../proc/self/fd", Files.readSymbolicLink(dev.resolve("fd").toPath()).toString())
            assertTrue(dev.resolve("shm").isDirectory)
            assertTrue(root.resolve("tmp").isDirectory)
            assertTrue(root.resolve("run").isDirectory)
            assertEquals(1023, (Files.getAttribute(root.resolve("tmp").toPath(), "unix:mode") as Int) and 4095)
        } finally {
            root.resolve("dev").listFiles()?.filter { Files.isSymbolicLink(it.toPath()) }?.forEach { Files.delete(it.toPath()) }
            root.deleteRecursively()
        }
    }

    @Test fun hardLinksAreAnIndependentCapability() {
        assertEquals(LinuxCompatibility.HardLinks.AVAILABLE, LinuxCompatibility.hardLinkResult("hardlink=available\n"))
        assertEquals(LinuxCompatibility.HardLinks.UNAVAILABLE, LinuxCompatibility.hardLinkResult("hardlink=unavailable\n"))
        assertEquals(LinuxCompatibility.HardLinks.UNKNOWN, LinuxCompatibility.hardLinkResult(""))
    }
}
