package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeLibc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpAgentInstallerTest {
    @Test
    fun resolveTargetBucketIsolatesBinaryPlatformAndUvxLibc() {
        val glibcOnlyBinary = AcpCatalogEntry(
            id = "sample-bin",
            name = "Sample",
            binaries = listOf(
                AcpBinaryDist(
                    platform = "linux-aarch64",
                    archiveUrl = "https://example.com/sample.tar.gz",
                    cmd = "sample",
                ),
            ),
            npx = AcpPackageDist(runner = "npx", packageSpec = "@example/sample@1.0.0"),
        )
        assertEquals("linux-aarch64", AcpAgentInstaller.resolveTargetBucket(glibcOnlyBinary, RuntimeLibc.GLIBC))
        assertEquals("npx", AcpAgentInstaller.resolveTargetBucket(glibcOnlyBinary, RuntimeLibc.MUSL))

        val muslBinary = AcpCatalogEntry(
            id = "musl-bin",
            name = "Musl",
            binaries = listOf(
                AcpBinaryDist(
                    platform = "linux-aarch64-musl",
                    archiveUrl = "https://example.com/musl.tar.gz",
                    cmd = "musl-bin",
                ),
            ),
        )
        assertEquals("linux-aarch64-musl", AcpAgentInstaller.resolveTargetBucket(muslBinary, RuntimeLibc.GLIBC))
        assertEquals("linux-aarch64-musl", AcpAgentInstaller.resolveTargetBucket(muslBinary, RuntimeLibc.MUSL))

        val uvxOnly = AcpCatalogEntry(
            id = "py-agent",
            name = "PyAgent",
            uvx = AcpPackageDist(runner = "uvx", packageSpec = "py-agent==1.2.3"),
        )
        assertEquals("uvx-glibc", AcpAgentInstaller.resolveTargetBucket(uvxOnly, RuntimeLibc.GLIBC))
        assertEquals("uvx-musl", AcpAgentInstaller.resolveTargetBucket(uvxOnly, RuntimeLibc.MUSL))
    }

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
}
