package ai.antigem.data.agent.codex

import org.junit.Assert.*
import org.junit.Test

/** Native protocol parameter construction now lives in Rust (`native/local-bridge/src/permissions/codex.rs`). */
class CodexPermissionParamsTest {
    @Test fun nativeModePrefixRoundTrips() {
        val mode = CodexPreferences.nativeMode("project-profile")
        assertEquals("native:project-profile", mode)
        assertEquals("project-profile", CodexPreferences.nativeProfileId(mode))
        for (legacy in CodexPreferences.MODES) {
            assertNull(CodexPreferences.nativeProfileId(legacy))
        }
    }
}
