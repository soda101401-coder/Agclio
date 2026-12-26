package ai.antigem.ui.settings

import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ExtensionNavigationTest {
    @Test fun onlyEnabledNativeAdaptersExposeManualPluginSource() {
        assertFalse(canAddNativePluginSource(true, true, emptySet()))
        assertFalse(canAddNativePluginSource(true, false, setOf(AgentKind.CODEX)))
        assertFalse(canAddNativePluginSource(false, true, setOf(AgentKind.CLAUDE)))
        assertFalse(canAddNativePluginSource(true, true, setOf(AgentKind.AGY, AgentKind.OPENCODE, AgentKind.DSH)))
        assertTrue(canAddNativePluginSource(true, false, setOf(AgentKind.CLAUDE)))
        assertTrue(canAddNativePluginSource(false, true, setOf(AgentKind.CODEX)))
    }
}
