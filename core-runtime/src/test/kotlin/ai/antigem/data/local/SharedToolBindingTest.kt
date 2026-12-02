package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedToolBindingTest {
    @get:Rule val temp = TemporaryFolder()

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
        ManagedCliProjection.materializeRelease(ubuntu.canonicalFile, v1, imported, SharedTool.NODE.entryPath)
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

    @Test fun privateKernelCliPathsAreResolvedWithoutWritableMounts() {
        val paths = listOf("/opt/agclio/kernel-cli/opencode/2.2.2", "/opt/agclio/kernel-cli/agy/1.5.16",
            "/opt/agclio/kernel-cli/claude/2.1.112", "/opt/agclio/kernel-tools/codex/0.169.0/bin")
        val binding = SharedTools.Binding(emptyList(), privateCliPaths = paths)
        assertEquals("${paths[0]}/opencode", binding.cliPath("opencode"))
        assertEquals("${paths[1]}/agy", binding.cliPath("agy"))
        assertEquals("${paths[2]}/claude", binding.cliPath("claude"))
        assertEquals("${paths[3]}/codex", binding.cliPath("codex"))
        assertNull(binding.cliPath("unknown"))
        assertEquals("2.2.2", binding.cliVersion("opencode"))
        assertEquals("1.5.16", binding.cliVersion("agy"))
        assertEquals("0.169.0", binding.cliVersion("codex"))
        assertNull(binding.cliVersion("unknown"))
        assertTrue(binding.encodedMounts().isEmpty())
        assertNull(binding.copy(privateCliPaths = paths + "/opt/agclio/kernel-cli/agy/1.5.18").cliPath("agy"))
        assertNull(binding.copy(privateCliPaths = listOf("/opt/agclio/kernel-cli/agy/1.5.16/unexpected")).cliPath("agy"))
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
        assertNull(binding().cliPath("codex"))
        assertNull(binding().cliMount("codex"))
        val bundled = File(release, "bin/codex")
        bundled.parentFile!!.mkdirs()
        legacy.copyTo(bundled)
        assertTrue(bundled.setExecutable(true))
        assertNull(binding().cliPath("codex"))
        assertNull(binding().cliMount("codex"))
        assertTrue(marker.delete())
        assertNull(binding().cliPath("codex"))
        assertEquals("0.169.0", SharedTools.Binding(emptyList(),
            privateCliPaths = listOf("/opt/agclio/kernel-tools/codex/0.169.0")).cliVersion("codex"))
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

}
