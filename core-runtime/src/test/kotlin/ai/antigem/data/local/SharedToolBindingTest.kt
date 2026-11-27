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

    @Test fun appOwnsOneReleaseAndTwoGuestsShareIt() {
        val store = File(temp.root, "components")
        val v1 = release(store, "v1.0.0")
        val ubuntu = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT)
        val debian = SharedTools.binding(store, LinuxTerminalRuntime.DEBIAN, LinuxExecPolicy.DEFAULT)
        assertEquals(ubuntu, debian)
        assertEquals(v1.path, ubuntu.mounts.single().source)
        assertEquals("/opt/agclio/tools/node/bin:/usr/bin", ubuntu.path("/usr/bin"))
        val v2 = release(store, "v2.0.0")
        assertEquals(v1.path, ubuntu.mounts.single().source)
        assertEquals(v2.path, SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT).mounts.single().source)
        assertTrue(v1.isDirectory)
        assertTrue(SharedTools.binding(store, LinuxTerminalRuntime.ALPINE, LinuxExecPolicy.DEFAULT).mounts.isEmpty())
        assertTrue(SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.KERNEL_EXEC).mounts.isEmpty())
    }

    @Test fun inventorySwitchAndDeactivatePreserveReleases() {
        val store = File(temp.root, "components")
        val first = release(store, "v1.0.0")
        val second = release(store, "v2.0.0")
        val before = SharedTools.inventory(store, SharedTool.NODE)
        assertEquals("v2.0.0", before.active)
        assertEquals(setOf("v1.0.0", "v2.0.0"), before.releases.map { it.version }.toSet())
        assertTrue(before.bytes > 0)
        SharedTools.selectRelease(store, SharedTool.NODE, "v1.0.0")
        assertEquals(first, SharedTools.activeRelease(store, SharedTool.NODE))
        assertTrue(runCatching { SharedTools.selectRelease(store, SharedTool.NODE, "../bad") }.isFailure)
        SharedTools.selectRelease(store, SharedTool.NODE, null)
        assertNull(SharedTools.activeRelease(store, SharedTool.NODE))
        assertTrue(first.isDirectory && second.isDirectory)
        assertEquals(before.bytes, SharedTools.inventory(store, SharedTool.NODE).bytes)
    }

    @Test fun redirectedComponentCannotBeMounted() {
        val store = File(temp.root, "components").apply { mkdirs() }
        val other = File(temp.root, "other")
        release(other, "v1.0.0")
        Files.createSymbolicLink(File(store, "node").toPath(), File(other, "node").toPath())
        assertNull(SharedTools.activeRelease(store, SharedTool.NODE))
    }
}
