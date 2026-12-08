package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsNavigationTest {
    @Test
    fun settingsPagesReturnToTheirOwningCategory() {
        mapOf(
            SettingsSection.MCP to SettingsSection.ANTIGRAVITY,
            SettingsSection.SKILLS_PLUGINS to SettingsSection.ANTIGRAVITY,
            SettingsSection.BACKUPS to SettingsSection.DATA_SECURITY,
            SettingsSection.PROJECT_CHECKPOINTS to SettingsSection.DATA_SECURITY,
            SettingsSection.DATA_PROTECTION to SettingsSection.DATA_SECURITY,
            SettingsSection.AGENT_MEMORY to SettingsSection.DATA_SECURITY,
            SettingsSection.AGENT_HISTORY to SettingsSection.AGENT_MEMORY,
            SettingsSection.SHARED_TOOLS to SettingsSection.MAIN,
            SettingsSection.GLOBAL_CONTEXT to SettingsSection.MAIN,
            SettingsSection.SLASH_COMMANDS to SettingsSection.MAIN,
            SettingsSection.STEM_RENDERING to SettingsSection.CHAT
        ).forEach { (page, parent) -> assertEquals(page.name, parent, page.parent) }
    }
}
