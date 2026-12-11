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

    @Test fun guestIdentityPreservesPasswdAndExplicitOverrides() {
        val root = Files.createTempDirectory("agclio-id").toFile()
        try {
            val etc = root.resolve("etc").apply { mkdir() }
            val passwd = etc.resolve("passwd").apply { writeText("root:x:0:0:root:/custom:/bin/bash\n") }
            val before = passwd.readText()
            val defaults = LinuxSystemBindings.guestIdentity(root, emptyMap())
            assertEquals("/custom", defaults["HOME"])
            assertEquals("/bin/bash", defaults["SHELL"])
            assertEquals("root", defaults["LOGNAME"])
            assertEquals("/custom/.config", defaults["XDG_CONFIG_HOME"])
            assertEquals("/custom/.local/state", defaults["XDG_STATE_HOME"])
            val custom = LinuxSystemBindings.guestIdentity(root, mapOf("HOME" to "/other", "LANG" to "en_US.UTF-8"))
            assertEquals("/other/.config", custom["XDG_CONFIG_HOME"])
            assertEquals("/other/.local/state", custom["XDG_STATE_HOME"])
            assertEquals("en_US.UTF-8", custom["LANG"])
            assertEquals(before, passwd.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun crestHardlinkStoreIsRecognizedOnlyWhenOwned() {
        val parent = Files.createTempDirectory("agclio-crest-l2s").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            assertNull(LinuxSystemBindings.executorOwner(root))
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.CREST)
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
            LinuxSystemBindings.ensureCrestStore(root)
            // Empty .l2s directory must stay CLEAR so switching back to PRoot is never blocked.
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
            root.resolve(".l2s/.l2s.123").writeText("package data")
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CREST, LinuxSystemBindings.hardlinkMetadata(root))
            LinuxSystemBindings.executorOwnerFile(root).delete()
            assertEquals(LinuxSystemBindings.HardlinkMetadata.LEGACY, LinuxSystemBindings.hardlinkMetadata(root))
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            assertEquals(LinuxSystemBindings.HardlinkMetadata.PROOT, LinuxSystemBindings.hardlinkMetadata(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun hardlinkProbeStorageIsSeparateAndMetadataBlocksSwitching() {
        val parent = Files.createTempDirectory("agclio-l2s").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val backing = LinuxSystemBindings.hardlinkProbeDirectory(root)
            assertEquals(parent.resolve("hardlink-probes"), backing.parentFile)
            assertNotEquals(backing, LinuxSystemBindings.hardlinkProbeDirectory(root))
            assertFalse(LinuxSystemBindings.hasHardlinkMetadata(root))
            val meta = root.resolve(".l2s").apply { mkdir() }
            assertFalse(LinuxSystemBindings.hasHardlinkMetadata(root))
            meta.resolve("backing").writeText("data")
            assertTrue(LinuxSystemBindings.hasHardlinkMetadata(root))
            assertEquals("data", meta.resolve("backing").readText())
        } finally { parent.deleteRecursively() }
    }

    @Test fun registeredBackingBlocksBothStableExecutorsEvenWhenEmpty() {
        val parent = Files.createTempDirectory("agclio-managed-l2s").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val store = LinuxSystemBindings.hardlinkStore(root).apply { mkdir() }
            assertEquals(LinuxSystemBindings.HardlinkMetadata.UNKNOWN, LinuxSystemBindings.hardlinkMetadata(root))
            val backing = store.resolve("backing").apply { mkdir() }
            val record = store.resolve("format").apply { writeText(LinuxSystemBindings.hardlinkRecord(root)) }
            assertEquals(LinuxSystemBindings.HardlinkMetadata.MANAGED, LinuxSystemBindings.hardlinkMetadata(root))
            backing.resolve("orphan").writeText("preserve")
            assertTrue(LinuxSystemBindings.hasHardlinkMetadata(root))
            record.writeText("unknown-version")
            assertEquals(LinuxSystemBindings.HardlinkMetadata.UNKNOWN, LinuxSystemBindings.hardlinkMetadata(root))
            assertEquals("preserve", backing.resolve("orphan").readText())
            record.writeText(LinuxSystemBindings.hardlinkRecord(root).replace(root.path, "/old/rootfs"))
            assertEquals(LinuxSystemBindings.HardlinkMetadata.UNKNOWN, LinuxSystemBindings.hardlinkMetadata(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun successfulIsolatedProbeDoesNotAuthorizeSimulation() {
        val caps = LinuxCompatibility.ProotCapabilities(false, LinuxCompatibility.HardLinks.UNAVAILABLE,
            LinuxCompatibility.HardLinks.AVAILABLE)
        val clear = LinuxSystemBindings.HardlinkMetadata.CLEAR
        assertEquals(LinuxCompatibility.HardlinkState.SIMULATION_LIMITED, LinuxCompatibility.hardlinkState(clear, caps))
        assertEquals(LinuxCompatibility.HardlinkState.INCOMPATIBLE_METADATA,
            LinuxCompatibility.hardlinkState(LinuxSystemBindings.HardlinkMetadata.MANAGED, caps))
        assertEquals(LinuxCompatibility.HardlinkState.NATIVE,
            LinuxCompatibility.hardlinkState(clear, caps.copy(hardLinks = LinuxCompatibility.HardLinks.AVAILABLE)))
        assertEquals(LinuxCompatibility.HardlinkState.UNKNOWN, LinuxCompatibility.hardlinkState(clear, null))
    }

    @Test fun burrowHardlinkStoreStaysInsideRootfsUntilCompatibilityIsAccepted() {
        val parent = Files.createTempDirectory("agclio-burrow-l2s").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val store = LinuxSystemBindings.ensureProotL2sStore(root)
            assertEquals(root.resolve(".l2s").canonicalFile, store.canonicalFile)
            assertFalse(parent.resolve("proot-hardlinks-v1").exists())
            assertNull(LinuxSystemBindings.executorOwner(root))
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun dematerializeHardlinkMetadataConvertsL2sSymlinksAndPreservesRegularSymlinks() {
        val parent = Files.createTempDirectory("agclio-demat").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val l2s = LinuxSystemBindings.ensureProotL2sStore(root)
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            val backing = l2s.resolve(".l2s.0001.2").apply { writeText("shared-binary-content") }
            val backingGuestAbs = l2s.resolve(".l2s.0002.1").apply { writeText("guest-abs-content") }

            val bin = root.resolve("usr/bin").apply { mkdirs() }
            val linkA = bin.resolve("git").toPath()
            val linkB = bin.resolve("git-receive-pack").toPath()
            val linkGuestAbs = bin.resolve("tool-abs").toPath()
            val normalLink = bin.resolve("sh").toPath()

            Files.createSymbolicLink(linkA, java.nio.file.Paths.get("../../.l2s/.l2s.0001.2"))
            Files.createSymbolicLink(linkB, java.nio.file.Paths.get("../../.l2s/.l2s.0001.2"))
            Files.createSymbolicLink(linkGuestAbs, java.nio.file.Paths.get("/.l2s/.l2s.0002.1"))
            Files.createSymbolicLink(normalLink, java.nio.file.Paths.get("dash"))

            assertEquals(LinuxSystemBindings.HardlinkMetadata.PROOT, LinuxSystemBindings.hardlinkMetadata(root))
            val converted = LinuxSystemBindings.dematerializeHardlinkMetadata(root)
            assertEquals(3, converted)
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
            assertFalse(l2s.exists())

            assertFalse(Files.isSymbolicLink(linkA))
            assertFalse(Files.isSymbolicLink(linkB))
            assertFalse(Files.isSymbolicLink(linkGuestAbs))
            assertEquals("shared-binary-content", linkA.toFile().readText())
            assertEquals("shared-binary-content", linkB.toFile().readText())
            assertEquals("guest-abs-content", linkGuestAbs.toFile().readText())

            // Regular non-.l2s symlink must remain untouched.
            assertTrue(Files.isSymbolicLink(normalLink))
            assertEquals("dash", Files.readSymbolicLink(normalLink).toString())
        } finally { parent.deleteRecursively() }
    }

    @Test fun migrationResolvesRealProotIntermediateAndCountedBacking() {
        val parent = Files.createTempDirectory("agclio-proot-chain").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val store = LinuxSystemBindings.ensureProotL2sStore(root)
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            val intermediate = store.resolve(".l2s.tmp_obj_heEiQ50001").toPath()
            val backing = store.resolve(".l2s.tmp_obj_heEiQ50001.0003").apply { writeText("package-object") }
            Files.createSymbolicLink(intermediate, backing.toPath())
            val bin = root.resolve("usr/bin").apply { mkdirs() }
            val a = bin.resolve("a").toPath()
            val b = bin.resolve("b").toPath()
            val c = bin.resolve("c").toPath()
            Files.createSymbolicLink(a, intermediate)
            Files.createSymbolicLink(b, java.nio.file.Paths.get("../../.l2s/" + intermediate.fileName))
            Files.createSymbolicLink(c, java.nio.file.Paths.get("/.l2s/" + intermediate.fileName))
            assertEquals(3, LinuxSystemBindings.dematerializeHardlinkMetadata(root))
            for (link in listOf(a, b, c)) {
                assertFalse(Files.isSymbolicLink(link))
                assertEquals("package-object", Files.readString(link))
            }
            assertFalse(store.exists())
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun migrationRejectsInvalidProotIntermediateWithoutChangingFiles() {
        val parent = Files.createTempDirectory("agclio-proot-invalid-chain").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val store = LinuxSystemBindings.ensureProotL2sStore(root)
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            val outside = parent.resolve("outside").apply { writeText("outside") }
            val backing = store.resolve("valid").apply { writeText("keep") }
            val good = root.resolve("good").toPath()
            Files.createSymbolicLink(good, backing.toPath())
            val intermediate = store.resolve(".l2s.invalid0001").toPath()
            val broken = root.resolve("broken").toPath()
            Files.createSymbolicLink(broken, intermediate)
            // External targets, missing backing objects and symlink cycles
            // must all fail before the valid member is materialized.
            for (target in listOf(outside.toPath(), store.resolve("missing").toPath(), intermediate)) {
                Files.deleteIfExists(intermediate)
                Files.createSymbolicLink(intermediate, target)
                assertTrue(runCatching { LinuxSystemBindings.dematerializeHardlinkMetadata(root) }.isFailure)
                assertTrue(Files.isSymbolicLink(good))
                assertTrue(Files.isSymbolicLink(broken))
                assertEquals("keep", backing.readText())
                assertEquals("outside", outside.readText())
            }
        } finally { parent.deleteRecursively() }
    }

    @Test fun migrationHandlesRestrictedBindDirectoriesAndPreservesGuestModes() {
        val parent = Files.createTempDirectory("agclio-demat-permissions").toFile().canonicalFile
        val root = parent.resolve("rootfs").apply { mkdir() }
        val pts = root.resolve("dev/pts").apply { mkdirs() }.toPath()
        val privateDir = root.resolve("private").apply { mkdir() }.toPath()
        val l2s = LinuxSystemBindings.ensureProotL2sStore(root)
        LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
        l2s.resolve("shared").writeText("keep")
        val link = privateDir.resolve("file")
        Files.createSymbolicLink(link, java.nio.file.Paths.get("../.l2s/shared"))
        try {
            Files.setAttribute(pts, "unix:mode", 0)
            Files.setAttribute(privateDir, "unix:mode", 0)
            assertEquals(1, LinuxSystemBindings.dematerializeHardlinkMetadata(root))
            assertEquals(0, (Files.getAttribute(pts, "unix:mode") as Int) and 4095)
            assertEquals(0, (Files.getAttribute(privateDir, "unix:mode") as Int) and 4095)
            assertFalse(l2s.exists())
            Files.setAttribute(privateDir, "unix:mode", 448)
            assertFalse(Files.isSymbolicLink(link))
            assertEquals("keep", Files.readString(link))
        } finally {
            Files.setAttribute(pts, "unix:mode", 448)
            Files.setAttribute(privateDir, "unix:mode", 448)
            parent.deleteRecursively()
        }
    }

    @Test fun burrowOwnedL2sStoreIsRecognizedOnRestartWithoutBecomingProot() {
        val parent = Files.createTempDirectory("agclio-burrow-restart").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.BURROW)
            val store = LinuxSystemBindings.ensureProotL2sStore(root)
            store.resolve(".l2s.0001").writeText("installed package")
            assertEquals(LinuxSystemBindings.HardlinkMetadata.BURROW, LinuxSystemBindings.hardlinkMetadata(root))
            assertEquals(LinuxExecutor.BURROW, LinuxSystemBindings.executorOwner(root))
            assertEquals(LinuxSystemBindings.HardlinkMetadata.BURROW, LinuxSystemBindings.hardlinkMetadata(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun dematerializeHardlinkMetadataConvertsBurrowL2sStoreAndAllowsSwitchingOut() {
        val parent = Files.createTempDirectory("agclio-burrow-demat").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdirs() }
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.BURROW)
            val l2s = LinuxSystemBindings.ensureProotL2sStore(root)
            val backing = l2s.resolve(".l2s.12345.0002").apply { writeText("burrow-payload") }
            val intermediate = l2s.resolve(".l2s.12345").toPath()
            Files.createSymbolicLink(intermediate, backing.toPath())
            val usrBin = root.resolve("usr/bin").apply { mkdirs() }
            val linkA = usrBin.resolve("tool-a").toPath()
            val linkB = usrBin.resolve("tool-b").toPath()
            Files.createSymbolicLink(linkA, intermediate)
            Files.createSymbolicLink(linkB, intermediate)

            assertEquals(LinuxSystemBindings.HardlinkMetadata.BURROW, LinuxSystemBindings.hardlinkMetadata(root))
            val materialized = LinuxSystemBindings.dematerializeHardlinkMetadata(root)
            assertEquals(2, materialized)
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
            assertFalse(l2s.exists())
            assertTrue(Files.isRegularFile(linkA, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isRegularFile(linkB, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertEquals("burrow-payload", linkA.toFile().readText())
            assertEquals("burrow-payload", linkB.toFile().readText())
        } finally { parent.deleteRecursively() }
    }

    @Test fun clearL2sStoreWithStaleOwnerRemainsSwitchable() {
        val parent = Files.createTempDirectory("agclio-clear-owner").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            LinuxSystemBindings.ensureProotL2sStore(root)
            assertEquals(LinuxSystemBindings.HardlinkMetadata.CLEAR, LinuxSystemBindings.hardlinkMetadata(root))
            assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", LinuxExecutor.PROOT, LinuxExecutor.CREST))
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.CREST)
            assertEquals(LinuxExecutor.CREST, LinuxSystemBindings.executorOwner(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun failedHardlinkMigrationPreservesBackingAndOriginalLinks() {
        val parent = Files.createTempDirectory("agclio-demat-failed").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val l2s = LinuxSystemBindings.ensureProotL2sStore(root)
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            val backing = l2s.resolve("present").apply { writeText("keep") }
            val restricted = root.resolve("dev/pts").apply { mkdirs() }.toPath()
            Files.setAttribute(restricted, "unix:mode", 0)
            val good = root.resolve("good").toPath()
            val broken = root.resolve("broken").toPath()
            Files.createSymbolicLink(good, java.nio.file.Paths.get(".l2s/present"))
            Files.createSymbolicLink(broken, java.nio.file.Paths.get(".l2s/missing"))
            assertTrue(runCatching { LinuxSystemBindings.dematerializeHardlinkMetadata(root) }.isFailure)
            assertTrue(Files.isSymbolicLink(good))
            assertTrue(Files.isSymbolicLink(broken))
            assertEquals("keep", backing.readText())
            assertEquals(LinuxExecutor.PROOT, LinuxSystemBindings.executorOwner(root))
            assertEquals(0, (Files.getAttribute(restricted, "unix:mode") as Int) and 4095)
        } finally {
            parent.resolve("rootfs/dev/pts").takeIf { it.exists() }?.let {
                Files.setAttribute(it.toPath(), "unix:mode", 448)
            }
            parent.deleteRecursively()
        }
    }

    @Test fun packagePrerequisitesAreNotPackageManagementAcceptance() {
        assertEquals(LinuxCompatibility.Capability.UNKNOWN, LinuxCompatibility.result("identity=available", "package-prerequisites"))
        assertEquals(LinuxCompatibility.Capability.AVAILABLE, LinuxCompatibility.result("flock=available\n", "flock"))
        assertEquals(LinuxCompatibility.Capability.UNAVAILABLE, LinuxCompatibility.result("permissions=unavailable\n", "permissions"))
    }

    @Test fun persistentExecutorLinksAreMaterializedWhileTheStoreStillExists() {
        val parent = Files.createTempDirectory("agclio-persistent-links").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val store = LinuxSystemBindings.ensureProotL2sStore(root)
            LinuxSystemBindings.writeExecutorOwner(root, LinuxExecutor.PROOT)
            val intermediate = store.resolve(".l2s.tmp_obj_Sy0nSz0001").toPath()
            val backing = store.resolve(".l2s.tmp_obj_Sy0nSz0001.0003").apply { writeText("git object") }
            Files.createSymbolicLink(intermediate, backing.toPath())
            val projects = parent.resolve("projects")
            val objects = projects.resolve("repo/.git/objects/39").apply { mkdirs() }
            val first = objects.resolve("120fa62").toPath()
            val second = objects.resolve("228aa64").toPath()
            Files.createSymbolicLink(first, java.nio.file.Paths.get("/.l2s/" + intermediate.fileName))
            Files.createSymbolicLink(second, intermediate)
            val userLink = objects.resolve("head").toPath()
            Files.createSymbolicLink(userLink, java.nio.file.Paths.get("../../../../../README"))

            val result = LinuxSystemBindings.dematerializePersistentLinks(root, listOf(projects))
            assertEquals(2, result.materialized)
            assertTrue(result.dangling.isEmpty())
            for (link in listOf(first, second)) {
                assertFalse(Files.isSymbolicLink(link))
                assertEquals("git object", Files.readString(link))
            }
            // An ordinary user symlink is never executor residue.
            assertTrue(Files.isSymbolicLink(userLink))
            // The store survives: a running executor may still need it.
            assertTrue(Files.isRegularFile(backing.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertEquals(LinuxSystemBindings.HardlinkMetadata.PROOT, LinuxSystemBindings.hardlinkMetadata(root))
        } finally { parent.deleteRecursively() }
    }

    @Test fun persistentLinksWithoutBackingAreReportedAndNeverRewritten() {
        val parent = Files.createTempDirectory("agclio-persistent-dangling").toFile().canonicalFile
        try {
            // Rootfs was replaced: nothing is left of the store it used to have.
            val root = parent.resolve("rootfs").apply { mkdir() }
            val objects = parent.resolve("projects/repo/.git/objects/39").apply { mkdirs() }
            val link = objects.resolve("120fa62").toPath()
            Files.createSymbolicLink(link, java.nio.file.Paths.get("/.l2s/.l2s.tmp_obj_Sy0nSz0001"))
            val userLink = objects.resolve("notes").toPath()
            Files.createSymbolicLink(userLink, java.nio.file.Paths.get("/.l2s/notes.txt"))

            val residue = LinuxSystemBindings.scanPersistentLinks(root, listOf(parent.resolve("projects")))
            assertEquals(1, residue.links)
            assertEquals(1, residue.dangling.size)
            assertEquals(0, residue.repairable)

            val result = LinuxSystemBindings.dematerializePersistentLinks(root, listOf(parent.resolve("projects")))
            assertEquals(0, result.materialized)
            assertEquals(1, result.dangling.size)
            assertTrue(Files.isSymbolicLink(link))
            // Links that merely land in the store are not executor backing.
            assertTrue(Files.isSymbolicLink(userLink))
        } finally { parent.deleteRecursively() }
    }

    @Test fun persistentScanSkipsNestedDirectoriesAndMissingMounts() {
        val parent = Files.createTempDirectory("agclio-persistent-nested").toFile().canonicalFile
        try {
            val root = parent.resolve("rootfs").apply { mkdir() }
            val store = LinuxSystemBindings.ensureProotL2sStore(root)
            store.resolve(".l2s.0001").writeText("content")
            val projects = parent.resolve("projects")
            val nested = projects.resolve("repo").apply { mkdirs() }
            val link = nested.resolve("object").toPath()
            Files.createSymbolicLink(link, java.nio.file.Paths.get("/.l2s/.l2s.0001"))
            // Counting the nested directory twice would materialize the same
            // file twice and is forbidden by the deduplicated scan roots.
            val result = LinuxSystemBindings.dematerializePersistentLinks(root,
                listOf(projects, nested, parent.resolve("absent")))
            assertEquals(1, result.materialized)
            assertFalse(Files.isSymbolicLink(link))
            assertEquals("content", Files.readString(link))
        } finally { parent.deleteRecursively() }
    }

    @Test fun hardLinksAreAnIndependentCapability() {
        assertEquals(LinuxCompatibility.HardLinks.AVAILABLE, LinuxCompatibility.hardLinkResult("hardlink=available\n"))
        assertEquals(LinuxCompatibility.HardLinks.UNAVAILABLE, LinuxCompatibility.hardLinkResult("hardlink=unavailable\n"))
        assertEquals(LinuxCompatibility.HardLinks.UNKNOWN, LinuxCompatibility.hardLinkResult(""))
    }
}
