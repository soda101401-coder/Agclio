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
    }

    @Test fun readsNativeVersionOutput() {
        assertEquals("0.169.0", SharedTools.parseCliVersionOutput("codex-cli 0.169.0"))
        assertEquals("1.5.18", SharedTools.parseCliVersionOutput("agy version 1.5.18"))
        assertEquals("2.1.10", SharedTools.parseCliVersionOutput("2.1.10 (Claude Code)"))
        assertEquals("1.2.3-beta.1", SharedTools.parseCliVersionOutput("v1.2.3-beta.1"))
        assertNull(SharedTools.parseCliVersionOutput("error: expected version 1.2.3"))
    }
}
