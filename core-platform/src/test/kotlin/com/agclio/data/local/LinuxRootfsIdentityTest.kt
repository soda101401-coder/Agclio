package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LinuxRootfsIdentityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun absoluteAndRelativeLinksResolveWithinGuest() {
        val root = temp.newFolder("guest")
        val shell = File(root, "usr/bin/dash").apply { parentFile!!.mkdirs(); writeText("shell") }
        Files.createSymbolicLink(File(root, "bin").toPath(), Paths.get("/usr/bin"))
        Files.createSymbolicLink(File(root, "usr/bin/sh").toPath(), Paths.get("dash"))
        assertEquals(shell.canonicalFile, LinuxRootfsIdentity.resolve(root, "/bin/sh"))
        assertTrue(LinuxRootfsIdentity.keyFiles(root).contains(shell.canonicalFile))
        val first = LinuxCompatibility.stamp(shell)
        shell.writeText("updated shell")
        assertNotEquals(first, LinuxCompatibility.stamp(shell))
    }

    @Test fun crestBackingResolvesOnlyWithinTheOwnedRootfs() {
        val root = temp.newFolder("crest-parent").resolve("rootfs").apply { mkdir() }.canonicalFile
        LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.CREST)
        LinuxSystemBindings.ensureL2sStore(root)
        val data = File(root, ".l2s/.l2s.123").apply { writeText("guest binary") }
        Files.createSymbolicLink(File(root, "binary").toPath(), data.toPath())
        assertEquals(data, LinuxRootfsIdentity.resolve(root, "/binary"))
        val outside = temp.newFile("outside")
        Files.createSymbolicLink(File(root, "bad").toPath(), outside.toPath())
        assertNull(LinuxRootfsIdentity.resolve(root, "/bad"))
        LinuxSystemBindings.executorOwnerFile(root).delete()
        assertNull(LinuxRootfsIdentity.resolve(root, "/binary"))
    }

    @Test fun missingAndCyclicLinksDoNotInspectHostPaths() {
        val root = temp.newFolder("guest")
        val host = temp.newFile("outside")
        Files.createSymbolicLink(File(root, "escape").toPath(), host.toPath())
        assertNull(LinuxRootfsIdentity.resolve(root, "/escape"))
        Files.createSymbolicLink(File(root, "a").toPath(), Paths.get("b"))
        Files.createSymbolicLink(File(root, "b").toPath(), Paths.get("a"))
        assertNull(LinuxRootfsIdentity.resolve(root, "/a"))
        assertTrue(LinuxRootfsIdentity.incompatibility(root, RuntimeLibc.GLIBC)!!.contains("/bin/sh"))
    }

    private fun elf(root: File, relative: String, machine: Int, interpreter: String? = null): File {
        val file = File(root, relative)
        file.parentFile!!.mkdirs()
        val name = interpreter?.let { (it + "\u0000").toByteArray() } ?: byteArrayOf()
        val bytes = ByteBuffer.allocate(120 + name.size).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(0, 0x464c457f)
        bytes.put(4, 2)
        bytes.put(5, 1)
        bytes.putShort(18, machine.toShort())
        bytes.putLong(32, 64L)
        bytes.putShort(54, 56)
        bytes.putShort(56, 1)
        bytes.putInt(64, if (interpreter == null) 1 else 3)
        if (interpreter != null) {
            bytes.putLong(72, 120L)
            bytes.putLong(96, name.size.toLong())
            bytes.position(120)
            bytes.put(name)
        }
        file.writeBytes(bytes.array())
        return file
    }

    @Test fun guestElfAbiLibcAndLoaderAreChecked() {
        val root = temp.newFolder("elf-guest")
        val loader = "/lib/ld-linux-aarch64.so.1"
        elf(root, "bin/sh", 183, loader)
        elf(root, "usr/bin/env", 183, loader)
        assertTrue(LinuxRootfsIdentity.incompatibility(root, RuntimeLibc.GLIBC)!!.contains("Missing guest loader"))
        elf(root, "lib/ld-linux-aarch64.so.1", 183)
        assertNull(LinuxRootfsIdentity.incompatibility(root, RuntimeLibc.GLIBC))
        assertTrue(LinuxRootfsIdentity.incompatibility(root, RuntimeLibc.MUSL)!!.contains("libc mismatch"))
        elf(root, "bin/sh", 62, loader)
        assertTrue(LinuxRootfsIdentity.incompatibility(root, RuntimeLibc.GLIBC)!!.contains("ABI mismatch"))
    }

    @Test fun invalidRootfsDoesNotFallbackEvenWhenHostWorks() {
        val availability = LinuxExecutorAvailability(true, true, true, true, true, "CLEAR",
            "arm64-v8a", 37, "6.12", 16384L, "image", RuntimeLibc.GLIBC, agclioRtPackaged = true)
        val result = LinuxExecutorSelector.select(availability, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) {
            LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.ROOTFS_INCOMPATIBLE,
                detail = "missing guest loader", hostReady = true)
        }
        assertNull(result.executor)
        assertEquals(1, result.attempts.size)
        assertEquals(true, result.attempts.single().hostReady)
    }

    @Test fun probeMarkerRequiresSuccessfulExitAndNoTimeout() {
        assertTrue(LinuxCompatibility.ProbeObservation("ready\n", 0).marker("ready"))
        assertFalse(LinuxCompatibility.ProbeObservation("ready\n", 1).marker("ready"))
        assertFalse(LinuxCompatibility.ProbeObservation("ready\n", null, true).marker("ready"))
        assertFalse(LinuxCompatibility.ProbeObservation("not-ready\n", 0).marker("ready"))
        assertTrue(LinuxCompatibility.ProbeObservation("error", null, true).detail().contains("timeout"))
    }

    @Test fun componentStoreSymlinksResolveOnlyWhenStoreRootIsProvided() {
        val root = temp.newFolder("guest-zero")
        val store = temp.newFolder("components-zero")
        val bin = File(store, "agy/linux-arm64/1.6.5/agy").apply {
            parentFile!!.mkdirs()
            writeText("elf")
        }
        val gen = File(root, "root/.local/share/agclio/cli/agy/1.6.5/01234567-1234-1234-1234-012345678901").apply { mkdirs() }
        Files.createSymbolicLink(File(gen, "package").toPath(), Paths.get("${SharedTools.STORE_GUEST_ROOT}/agy/linux-arm64/1.6.5"))
        val guestPath = "/root/.local/share/agclio/cli/agy/1.6.5/01234567-1234-1234-1234-012345678901/package/agy"
        assertNull(LinuxRootfsIdentity.resolve(root, guestPath))
        assertEquals(bin.canonicalFile, LinuxRootfsIdentity.resolve(root, guestPath, store))
    }
}
