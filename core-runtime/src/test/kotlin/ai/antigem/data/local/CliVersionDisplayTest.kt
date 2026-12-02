package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class CliVersionDisplayTest {
    @Test fun readsNativeVersionOutput() {
        assertEquals("0.169.0", SharedTools.parseCliVersionOutput("codex-cli 0.169.0"))
        assertEquals("1.5.18", SharedTools.parseCliVersionOutput("agy version 1.5.18"))
        assertEquals("2.1.10", SharedTools.parseCliVersionOutput("2.1.10 (Claude Code)"))
        assertEquals("1.2.3-beta.1", SharedTools.parseCliVersionOutput("v1.2.3-beta.1"))
        assertNull(SharedTools.parseCliVersionOutput("error: expected version 1.2.3"))
    }
}
