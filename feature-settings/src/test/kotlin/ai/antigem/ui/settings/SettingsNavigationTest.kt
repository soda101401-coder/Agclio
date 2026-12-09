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
            SettingsSection.AGENT_MEMORY to SettingsSection.MAIN,
            SettingsSection.AGENT_HISTORY to SettingsSection.DATA_SECURITY,
            SettingsSection.SHARED_TOOLS to SettingsSection.MAIN,
            SettingsSection.GLOBAL_CONTEXT to SettingsSection.MAIN,
            SettingsSection.SLASH_COMMANDS to SettingsSection.MAIN,
            SettingsSection.STEM_RENDERING to SettingsSection.CHAT,
            SettingsSection.DSH to SettingsSection.MAIN,
            SettingsSection.DSH_PAGE to SettingsSection.DSH
        ).forEach { (page, parent) -> assertEquals(page.name, parent, page.parent) }
    }
}
