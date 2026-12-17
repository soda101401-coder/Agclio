package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeStandaloneEnvironmentTest {
    @Test
    fun independentLinuxOpenCodeSkipsBunStandalonePageHints() {
        assertEquals(
            mapOf("BUN_FEATURE_FLAG_DISABLE_STANDALONE_MADVISE" to "1"),
            openCodeStandaloneEnvironment("opencode", RuntimeEnvironmentType.INDEPENDENT_LINUX),
        )
    }

    @Test
    fun otherToolsAndRuntimesKeepTheirEnvironment() {
        assertTrue(openCodeStandaloneEnvironment("dsh", RuntimeEnvironmentType.INDEPENDENT_LINUX).isEmpty())
        assertTrue(openCodeStandaloneEnvironment("codex", RuntimeEnvironmentType.INDEPENDENT_LINUX).isEmpty())
        assertTrue(openCodeStandaloneEnvironment("opencode", RuntimeEnvironmentType.TERMUX).isEmpty())
        assertTrue(openCodeStandaloneEnvironment("opencode", RuntimeEnvironmentType.ANDROID_NATIVE).isEmpty())
    }
}
