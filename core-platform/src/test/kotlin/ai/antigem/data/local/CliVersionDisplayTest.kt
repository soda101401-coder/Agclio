package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class CliVersionDisplayTest {
    @Test fun comparesUpdateVersionsWithoutDowngrading() {
        assertTrue(SharedTools.compareCliVersions("1.10.0", "1.9.0")!! > 0)
        assertEquals(0, SharedTools.compareCliVersions("v1.5.18", "1.5.18"))
        assertTrue(SharedTools.compareCliVersions("1.5.17", "1.5.18")!! < 0)
        assertTrue(SharedTools.compareCliVersions("1.5.18", "1.5.18-beta.2")!! > 0)
        assertTrue(SharedTools.compareCliVersions("1.5.18-beta.10", "1.5.18-beta.2")!! > 0)
        assertTrue(SharedTools.compareCliVersions("rust-v0.176.0", "codex-cli 0.175.0")!! > 0)
        assertEquals(0, SharedTools.compareCliVersions("rust-v0.176.0", "0.176.0"))
        assertTrue(SharedTools.compareCliVersions("rust-v0.176.0", "rust-v0.177.0")!! < 0)
        assertNull(SharedTools.compareCliVersions("1.5.18", "local-abcdef"))
        assertTrue(SharedTools.compareCliVersions("go1.24.2", "go1.24.1")!! > 0)
        assertEquals(0, SharedTools.compareCliVersions("go1.24.0", "go1.24"))
        assertTrue(SharedTools.compareCliVersions("bun-v1.2.4", "bun-v1.2.3")!! > 0)
        assertTrue(SharedTools.compareCliVersions("jdk-21.0.6+7", "jdk-21.0.5+11")!! > 0)
        assertTrue(SharedTools.compareCliVersions("jq-1.8.0", "jq-1.7.1")!! > 0)
    }

    @Test fun pythonRebuildsUsePublisherDatesWithoutChangingOtherComponents() {
        val older = "3.12.12+20251014"
        val newer = "3.12.12+20251120"
        assertTrue(SharedTool.PYTHON.compareReleaseVersions(newer, older)!! > 0)
        assertTrue(SharedTool.PYTHON.compareReleaseVersions(older, newer)!! < 0)
        assertEquals(0, SharedTool.PYTHON.compareReleaseVersions(older, older))
        assertTrue(SharedTool.PYTHON.compareReleaseVersions("3.12.13+20251014", newer)!! > 0)
        assertEquals(0, SharedTool.BUN.compareReleaseVersions(newer, older))
        assertNull(SharedTool.PYTHON.compareReleaseVersions(newer, "local-abcdef"))
    }

    @Test fun readsNativeVersionOutput() {
        assertEquals("0.169.0", SharedTools.parseCliVersionOutput("codex-cli 0.169.0"))
        assertEquals("1.5.18", SharedTools.parseCliVersionOutput("agy version 1.5.18"))
        assertEquals("2.1.10", SharedTools.parseCliVersionOutput("2.1.10 (Claude Code)"))
        assertEquals("1.2.3-beta.1", SharedTools.parseCliVersionOutput("v1.2.3-beta.1"))
        assertEquals("2.67.0", SharedTools.parseCliVersionOutput("gh version 2.67.0 (2025-02-11)\nhttps://github.com/cli/cli/releases/tag/v2.67.0\n"))
        assertEquals(0, SharedTools.compareCliVersions("v2.67.0", "2.67.0"))
        assertNull(SharedTools.parseCliVersionOutput("error: expected version 1.2.3"))
    }
}
