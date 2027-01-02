package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedToolBindingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun managedVersionReceiptMatchesOnlyItsResolvedGeneration() {
        val runtime = "app:linux:ubuntu"
        val old = "/root/.local/share/agclio/cli/codex/v1/01234567-1234-1234-1234-012345678901/package/bin/codex"
        val next = "/root/.local/share/agclio/cli/codex/v2/01234567-1234-1234-1234-012345678902/package/bin/codex"
        val row = SharedTools.EnvToolStatus(runtime, "codex", true, old, "v1", true, true, "/host$old")
        fun view(r: SharedTools.EnvToolStatus = row) = SharedEnvironmentView(runtime, listOf(r), SharedTools.Binding(emptyList()))
        val pinned = view()
        val afterUpdate = view(row.copy(path = next, version = "v2", hostPath = "/host$next"))
        assertEquals("v1", pinned.exactManagedVersion(runtime, "codex", old))
        assertEquals("v2", afterUpdate.exactManagedVersion(runtime, "codex", next))
        assertNull(pinned.exactManagedVersion(runtime, "codex", next))
        assertNull(afterUpdate.exactManagedVersion(runtime, "codex", old))
        assertNull(pinned.exactManagedVersion("app:linux:debian", "codex", old))
        assertNull(pinned.exactManagedVersion(runtime, "claude", old))
        assertNull(view(row.copy(environmentId = "app:linux:debian")).exactManagedVersion(runtime, "codex", old))
        assertNull(view(row.copy(installed = false)).exactManagedVersion(runtime, "codex", old))
        assertNull(view(row.copy(compatible = false)).exactManagedVersion(runtime, "codex", old))
        assertNull(view(row.copy(managedImport = false)).exactManagedVersion(runtime, "codex", old))
        assertNull(view(row.copy(hostPath = null)).exactManagedVersion(runtime, "codex", old))
        assertNull(view(row.copy(version = null)).exactManagedVersion(runtime, "codex", old))
    }

    @Test fun agyColdVersionReusesOnlyExactManagedSource() {
        val runtime = "app:linux:ubuntu"
        val path = "/root/.local/share/agclio/cli/agy/v1/package/bin/agy"
        val source = temp.newFile("agy").apply { assertTrue(setExecutable(true)) }
        val changed = temp.newFile("other").apply { assertTrue(setExecutable(true)) }
        val row = SharedTools.EnvToolStatus(runtime, "agy", true, path, "v1", true, true, source.absolutePath)
        fun view(r: SharedTools.EnvToolStatus = row) = SharedEnvironmentView(runtime, listOf(r), SharedTools.Binding(emptyList()))
        var verifies = 0
        fun checkVersion(v: SharedEnvironmentView?, installed: String? = path,
                         guest: String = path, file: File = source, owner: String = runtime) =
            agyHubComponentVersion(v, owner, installed, guest, file) { verifies++; "verified" }
        assertEquals("v1", checkVersion(view()))
        assertEquals(0, verifies)
        assertEquals("verified", checkVersion(null)) // prepared/recovery
        assertEquals("verified", checkVersion(view(), installed = null)) // PATH/custom
        assertEquals("verified", checkVersion(view(), guest = "/usr/bin/agy"))
        assertEquals("verified", checkVersion(view(), file = changed))
        assertEquals("verified", checkVersion(view(), owner = "app:linux:debian"))
        assertEquals("verified", checkVersion(view(row.copy(managedImport = false))))
        assertEquals("verified", checkVersion(view(row.copy(version = null))))
        assertEquals("verified", checkVersion(view(row.copy(compatible = false))))
        assertEquals(8, verifies)
        assertNull(agyHubComponentVersion(null, runtime, path, path, source) { null })
    }

    private fun release(store: File, version: String): File {
        val target = File(store, "node/linux-arm64")
        val root = File(target, version)
        val bin = File(root, "bin/node")
        bin.parentFile!!.mkdirs()
        bin.writeText("fixture")
        assertTrue(bin.setExecutable(true))
        File(root, ".agclio-source-sha256").writeText("a".repeat(64) + "\n")
        File(target, "active").writeText("$version\n")
        return root.canonicalFile
    }

    @Test fun repositoryUpdatesDoNotChangeGuestSelection() {
        val store = File(temp.root, "components")
        val ubuntu = temp.newFolder("ubuntu")
        val debian = temp.newFolder("debian")
        val v1 = release(store, "v1.0.0")
        fun bound(root: File, policy: LinuxExecPolicy = LinuxExecPolicy.DEFAULT) =
            SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, policy, guestRoot = root)
        assertEquals("/usr/bin", bound(ubuntu).path("/usr/bin"))
        val imported = File(ubuntu, "opt/agclio/kernel-tools/node/v1.0.0")
        legacyNodeFixture(v1, imported)
        File(imported.parentFile, "selected").writeText("v1.0.0")
        for (policy in LinuxExecPolicy.entries) {
            val b = bound(ubuntu, policy)
            assertTrue(b.mounts.isEmpty())
            assertTrue(b.compatibleWith(policy, RuntimeLibc.GLIBC))
            assertEquals("/opt/agclio/kernel-tools/node/v1.0.0/bin:/usr/bin", b.path("/usr/bin"))
            b.requireComponents(LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE)))
        }
        release(store, "v2.0.0")
        assertEquals("/opt/agclio/kernel-tools/node/v1.0.0/bin:/usr/bin", bound(ubuntu).path("/usr/bin"))
        assertEquals("/usr/bin", bound(debian).path("/usr/bin"))
        assertTrue(imported.isDirectory)
    }

    /** Old installed layouts exist on upgraded devices, so build only a fixture for them. */
    private fun legacyNodeFixture(source: File, target: File) {
        assertTrue(source.copyRecursively(target))
        assertTrue(File(target, SharedTool.NODE.entryPath).setExecutable(true))
    }

    @Test fun twoGuestsLinkTheSamePortablePackageWithResourcesIntact() {
        val store = File(temp.root, "components")
        val source = release(store, "v1.0.0")
        val resource = File(source, "lib/node_modules/fixture").apply {
            parentFile!!.mkdirs()
            writeText("resource")
        }
        Files.createSymbolicLink(File(source, "bin/npm").toPath(), java.nio.file.Paths.get("../lib/node_modules/fixture"))
        val guests = listOf(temp.newFolder("ubuntu"), temp.newFolder("debian"))
        val paths = guests.map { guest ->
            val target = File(guest, "opt/agclio/kernel-tools/node/v1.0.0")
            ManagedCliProjection.linkRelease(guest, store, source, target, SharedTool.NODE.entryPath)
            File(target.parentFile, "selected").writeText("v1.0.0")
            assertTrue(Files.isSymbolicLink(target.toPath()))
            assertEquals(source, SharedTools.localPortableRelease(guest, SharedTool.NODE, store))
            Files.readSymbolicLink(target.toPath())
        }
        assertEquals(paths[0], paths[1])
        assertEquals("resource", resource.readText())
        assertEquals("resource", File(source, "bin/npm").readText())
    }

    @Test fun nativeToolDoesNotRequireRepositoryMount() {
        val store = File(temp.root, "components")
        release(store, "v1.0.0")
        val requirements = LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE))
        for (policy in LinuxExecPolicy.entries) {
            val binding = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, policy,
                nativeTools = mapOf(SharedTool.NODE to "/usr/bin/node"))
            assertTrue(binding.mounts.isEmpty())
            assertEquals("/usr/bin", binding.path("/usr/bin"))
            binding.requireComponents(requirements)
        }
    }

    @Test fun redirectedComponentCannotBeMounted() {
        val store = File(temp.root, "components").apply { mkdirs() }
        val other = File(temp.root, "other")
        release(other, "v1.0.0")
        Files.createSymbolicLink(File(store, "node").toPath(), File(other, "node").toPath())
        assertNull(SharedTools.activeRelease(store, SharedTool.NODE))
    }

    @Test fun codexStoreNeverShadowsEnvironmentCliEvenWhenReleaseExists() {
        val store = File(temp.root, "components")
        val target = File(store, "codex/linux-arm64")
        val release = File(target, "0.169.0").apply { mkdirs() }
        File(target, "active").writeText("0.169.0\n")
        val marker = File(release, ".agclio-source-sha256").apply { writeText("a".repeat(64)) }
        val elf = java.nio.ByteBuffer.allocate(120).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        elf.put(byteArrayOf(0x7f, 69, 76, 70, 2, 1, 1))
        elf.putShort(16, 2)
        elf.putShort(18, 183)
        elf.putLong(32, 64)
        elf.putShort(54, 56)
        elf.putShort(56, 1)
        val legacy = File(release, "codex").apply { writeBytes(elf.array()); assertTrue(setExecutable(true)) }
        fun binding() = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT)
        assertTrue(binding().mounts.isEmpty())
        assertEquals("/usr/bin", binding().path("/usr/bin"))
        val bundled = File(release, "bin/codex")
        bundled.parentFile!!.mkdirs()
        legacy.copyTo(bundled)
        assertTrue(bundled.setExecutable(true))
        assertTrue(binding().mounts.isEmpty())
        assertEquals("/usr/bin", binding().path("/usr/bin"))
        assertTrue(marker.delete())
        assertTrue(binding().mounts.isEmpty())
    }

    @Test fun pinnedCliVersionSurvivesAtomicAliasSwitch() {
        val home = temp.newFolder("cli-home").canonicalFile
        val bin = File(home, ".local/bin").apply { mkdirs() }
        fun payload(version: String): File {
            val generation = java.util.UUID.randomUUID().toString()
            return File(home, ".local/share/agclio/cli/opencode/$version/$generation/package/opencode").apply {
                parentFile!!.mkdirs()
                writeText("fixture")
                assertTrue(setExecutable(true))
            }
        }
        val old = payload("2.2.2")
        val next = payload("2.3.0")
        val alias = File(bin, "opencode").toPath()
        Files.createSymbolicLink(alias, bin.toPath().relativize(old.toPath()))
        fun version(file: File, guest: Boolean = false) =
            SharedTools.versionForHomeCli(home, "opencode", file.relativeTo(home).invariantSeparatorsPath, guest)
        assertEquals("2.2.2", version(old))
        assertEquals("2.2.2", version(alias.toFile()))
        val staged = bin.toPath().resolve(".next")
        Files.createSymbolicLink(staged, bin.toPath().relativize(next.toPath()))
        Files.move(staged, alias, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals("2.2.2", version(old))
        assertEquals("2.3.0", version(next))
        assertEquals("2.3.0", version(alias.toFile(), guest = true))
        val custom = File(bin, "custom").apply { writeText("fixture"); assertTrue(setExecutable(true)) }
        val legacy = File(home, ".local/share/agclio/installed/opencode.version").apply {
            parentFile!!.mkdirs()
            writeText("2.3.0")
        }
        assertNull(version(custom))
        assertTrue(legacy.exists())
        assertTrue(old.delete())
        assertNull(version(old))
        assertEquals("2.3.0", version(alias.toFile()))
    }

    @Test fun zeroCopyLinkReplacesSelectedCopyAndKeepsOlderPath() {
        val store = File(temp.root, "components")
        val ubuntu = temp.newFolder("ubuntu-zero")
        val v1 = release(store, "v1.0.0")
        val v2 = release(store, "v2.0.0")
        val toolDir = File(ubuntu, "opt/agclio/kernel-tools/node")
        val legacyV1 = File(toolDir, "v1.0.0")
        val legacyV2 = File(toolDir, "v2.0.0")
        legacyNodeFixture(v1, legacyV1)
        legacyNodeFixture(v2, legacyV2)
        assertFalse(Files.isSymbolicLink(legacyV2.toPath()))

        ManagedCliProjection.linkRelease(ubuntu.canonicalFile, store, v2, legacyV2, SharedTool.NODE.entryPath)
        File(toolDir, "selected").writeText("v2.0.0")

        assertTrue(Files.isSymbolicLink(legacyV2.toPath()))
        assertEquals("${SharedTools.STORE_GUEST_ROOT}/node/linux-arm64/v2.0.0", Files.readSymbolicLink(legacyV2.toPath()).toString())
        assertTrue(File(legacyV1, SharedTool.NODE.entryPath).canExecute())
        assertEquals(v2.canonicalFile, SharedTools.localPortableRelease(ubuntu, SharedTool.NODE, store))
        val bound = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT, guestRoot = ubuntu)
        assertEquals("/opt/agclio/kernel-tools/node/v2.0.0/bin:/usr/bin", bound.path("/usr/bin"))
    }
}
