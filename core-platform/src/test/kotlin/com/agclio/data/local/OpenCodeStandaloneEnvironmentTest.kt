package com.agclio.data.local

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

    @Test
    fun oneShotExtractionKeepsXdgConfigAndSharedLoaderCompatibility() {
        val xdg = mapOf("XDG_CONFIG_HOME" to "/profile/config", "XDG_DATA_HOME" to "/profile/data")
        val path = "/profile/config/opencode/opencode.json"
        assertEquals(xdg + mapOf(
            "OPENCODE_CONFIG" to path,
            "OPENCODE_DISABLE_AUTOUPDATE" to "1",
            "BUN_FEATURE_FLAG_DISABLE_STANDALONE_MADVISE" to "1",
        ), openCodeExtractionEnvironment(RuntimeEnvironmentType.INDEPENDENT_LINUX, xdg, path))
        assertEquals(xdg + mapOf("OPENCODE_DISABLE_AUTOUPDATE" to "1"),
            openCodeExtractionEnvironment(RuntimeEnvironmentType.ANDROID_NATIVE, xdg, null))
    }
}
