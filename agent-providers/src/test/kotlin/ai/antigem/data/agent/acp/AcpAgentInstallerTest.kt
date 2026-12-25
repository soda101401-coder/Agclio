package ai.antigem.data.agent.acp

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpAgentInstallerTest {

    @Test
    fun isManagedInstallPathAcceptsSharedAndLegacyAndRejectsTraversal() {
        assertTrue(AcpAgentInstaller.isManagedInstallPath("/opt/agclio/agent-data/acp-tools/goose"))
        assertTrue(AcpAgentInstaller.isManagedInstallPath("/data/user/0/ai.antigem/files/agent-data/acp-tools/goose"))
        assertTrue(AcpAgentInstaller.isManagedInstallPath("/root/.agclio/acp/goose"))

        assertFalse(AcpAgentInstaller.isManagedInstallPath("/opt/agclio/agent-data/acp-tools"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("/opt/agclio/agent-data/acp-tools/../profiles"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("/root/.agclio/acp"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("/root"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("relative/agent-data/acp-tools/goose"))
    }

    @Test
    fun packagePrerequisitesUseOneNativeInventoryAndPreserveSelectedPaths() {
        runBlocking {
            val invocations = mutableListOf<List<String>>()
            val npm = AcpAgentInstaller.inspectPackageTools("npx") { commands ->
                invocations += commands
                mapOf("npm" to "/opt/agclio/kernel-tools/node/v1/bin/npm",
                    "npx" to "/opt/agclio/kernel-tools/node/v1/bin/npx")
            }
            assertEquals(listOf(listOf("npm", "npx")), invocations)
            assertEquals("/opt/agclio/kernel-tools/node/v1/bin/npm", npm["npm"])
            val uv = AcpAgentInstaller.inspectPackageTools("uvx") { commands ->
                invocations += commands
                mapOf("uv" to "/root/.local/bin/uv")
            }
            val uvx = AcpAgentInstaller.inspectPackageTools("uvx") {
                mapOf("uvx" to "/usr/bin/uvx")
            }
            assertEquals(listOf("uv", "uvx"), invocations.last())
            assertEquals(mapOf("uv" to "/root/.local/bin/uv"), uv)
            assertEquals(mapOf("uvx" to "/usr/bin/uvx"), uvx)
        }
    }

    @Test
    fun unreadableInventoryDoesNotBecomeMissingOrRetryViaGuestShell() {
        var invocations = 0
        val unreadable = assertThrows(IOException::class.java) {
            runBlocking {
                AcpAgentInstaller.inspectPackageTools("npx") { invocations++; null }
            }
        }
        assertTrue(unreadable.message.orEmpty().contains("无法确认"))
        assertEquals(1, invocations)
        val missing = assertThrows(IOException::class.java) {
            runBlocking {
                AcpAgentInstaller.inspectPackageTools("npx") {
                    invocations++
                    mapOf("npm" to "/usr/bin/npm")
                }
            }
        }
        assertTrue(missing.message.orEmpty().contains("未安装"))
        assertEquals(2, invocations)
    }

    @Test
    fun inventoryCancellationAndInvalidReceiptDoNotReachPackageManager() {
        val cancellation = CancellationException("selection changed")
        val failure = assertThrows(CancellationException::class.java) {
            runBlocking { AcpAgentInstaller.inspectPackageTools("uvx") { throw cancellation } }
        }
        assertSame(cancellation, failure)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                AcpAgentInstaller.inspectPackageTools("uvx") { mapOf("uv" to "uv") }
            }
        }
    }

    @Test
    fun deletionNeverTraversesPackageOrParentSymlinks() {
        val root = Files.createTempDirectory("acp-nofollow").toRealPath()
        try {
            val actual = Files.createDirectories(root.resolve("packages/original"))
            val marker = actual.resolve("preserve")
            Files.writeString(marker, "original")
            Files.createSymbolicLink(root.resolve("packages/alias"), actual)
            Files.createSymbolicLink(root.resolve("redirected"), root.resolve("packages"))
            assertThrows(IllegalStateException::class.java) {
                AcpAgentInstaller.deleteManagedDirectory(root, Paths.get("packages/alias"))
            }
            assertThrows(IllegalStateException::class.java) {
                AcpAgentInstaller.deleteManagedDirectory(root, Paths.get("redirected/original"))
            }
            assertThrows(IllegalStateException::class.java) {
                AcpAgentInstaller.deleteManagedDirectory(root.resolve("redirected"), Paths.get("original"))
            }
            assertTrue(Files.exists(marker))
            assertTrue(Files.isSymbolicLink(root.resolve("packages/alias")))
        } finally {
            // Unlink fixture links before using conventional recursive cleanup.
            Files.deleteIfExists(root.resolve("packages/alias"))
            Files.deleteIfExists(root.resolve("redirected"))
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun deletionUnlinksInteriorLinksAndKeepsOutsideFiles() {
        val root = Files.createTempDirectory("acp-nofollow-child").toRealPath()
        try {
            val sibling = Files.createDirectories(root.resolve("packages/other"))
            val marker = sibling.resolve("preserve")
            Files.writeString(marker, "other")
            val target = Files.createDirectories(root.resolve("packages/target"))
            Files.writeString(target.resolve("remove"), "target")
            Files.createSymbolicLink(target.resolve("dir-link"), sibling)
            Files.createSymbolicLink(target.resolve("file-link"), marker)
            Files.createSymbolicLink(target.resolve("dangling"), root.resolve("missing"))
            AcpAgentInstaller.deleteManagedDirectory(root, Paths.get("packages/target"))
            assertFalse(Files.exists(target, NOFOLLOW_LINKS))
            assertEquals("other", Files.readString(marker))
            // Idempotent absence, no implicit fallback.
            AcpAgentInstaller.deleteManagedDirectory(root, Paths.get("packages/target"))
            assertThrows(IllegalArgumentException::class.java) {
                AcpAgentInstaller.deleteManagedDirectory(root, Paths.get("packages/../packages/other"))
            }
            assertTrue(Files.exists(marker))
        } finally {
            listOf("dir-link", "file-link", "dangling").forEach {
                Files.deleteIfExists(root.resolve("packages/target").resolve(it))
            }
            root.toFile().deleteRecursively()
        }
    }
}
