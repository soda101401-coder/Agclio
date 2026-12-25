package ai.antigem.ui.settings

import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ExtensionNavigationTest {
    @Test fun installedInventoriesLeadWithoutLosingSavedSelections() {
        assertEquals(listOf(ExtensionPage.MCP, ExtensionPage.SKILLS, ExtensionPage.DISCOVER), ExtensionPage.entries.toList())
        assertEquals(ExtensionPage.MCP, ExtensionPage.fromSavedId(1))
        assertEquals(ExtensionPage.SKILLS, ExtensionPage.fromSavedId(2))
        assertEquals(ExtensionPage.DISCOVER, ExtensionPage.fromSavedId(0))
        assertEquals(ExtensionPage.MCP, ExtensionPage.fromSavedId(-1))
    }

    @Test fun onlyEnabledNativeAdaptersExposeManualPluginSource() {
        assertFalse(canAddNativePluginSource(true, true, emptySet()))
        assertFalse(canAddNativePluginSource(true, false, setOf(AgentKind.CODEX)))
        assertFalse(canAddNativePluginSource(false, true, setOf(AgentKind.CLAUDE)))
        assertFalse(canAddNativePluginSource(true, true, setOf(AgentKind.AGY, AgentKind.OPENCODE, AgentKind.DSH)))
        assertTrue(canAddNativePluginSource(true, false, setOf(AgentKind.CLAUDE)))
        assertTrue(canAddNativePluginSource(false, true, setOf(AgentKind.CODEX)))
    }
}
