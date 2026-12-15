package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsNavigationTest {
    @Test
    fun settingsPagesReturnToTheirOwningCategory() {
        mapOf(
            SettingsSection.MCP to SettingsSection.ANTIGRAVITY,
            SettingsSection.SKILLS_PLUGINS to SettingsSection.ANTIGRAVITY,
            SettingsSection.BACKUPS to SettingsSection.MAIN,
            SettingsSection.PROJECT_CHECKPOINTS to SettingsSection.MAIN,
            SettingsSection.DATA_PROTECTION to SettingsSection.MAIN,
            SettingsSection.STORAGE_MANAGEMENT to SettingsSection.MAIN,
            SettingsSection.AGENT_MEMORY to SettingsSection.MAIN,
            SettingsSection.AGENT_TEAM to SettingsSection.MAIN,
            SettingsSection.AGENT_HISTORY to SettingsSection.MAIN,
            SettingsSection.SHARED_TOOLS to SettingsSection.MAIN,
            SettingsSection.GLOBAL_CONTEXT to SettingsSection.MAIN,
            SettingsSection.SLASH_COMMANDS to SettingsSection.MAIN,
            SettingsSection.STEM_RENDERING to SettingsSection.MAIN,
            SettingsSection.DSH to SettingsSection.MAIN,
            SettingsSection.DSH_PAGE to SettingsSection.DSH
        ).forEach { (page, parent) -> assertEquals(page.name, parent, page.parent) }
    }

    @Test
    fun shortcutsKeepTheirSourceAndChatSetupKeepsItsExit() {
        val main = SettingsSection.MAIN
        val agents = SettingsSection.AGENTS
        val memory = SettingsSection.AGENT_MEMORY
        val plaza = SettingsSection.EXTENSIONS
        listOf(
            SettingsSection.AGY_CLI, SettingsSection.CLAUDE_PAGE, SettingsSection.OPENCODE_PAGE,
            SettingsSection.CODEX_PAGE, SettingsSection.DSH_PAGE
        ).forEach { page ->
            assertEquals(listOf(page), settingsNavigationPath(page, page, null))
            assertEquals(listOf(main, page.parent, page), settingsNavigationPath(page, main, null))
            assertEquals(listOf(main, agents, page.parent, page), settingsNavigationPath(page, main, agents))
            assertEquals(listOf(main, agents, page.parent), settingsNavigationPath(page.parent, main, agents))
        }
        listOf(SettingsSection.CLAUDE_PAGE, SettingsSection.CODEX_PAGE).forEach { page ->
            assertEquals(listOf(main, memory, page), settingsNavigationPath(page, main, memory))
        }
        listOf(
            SettingsSection.SKILLS_PLUGINS, SettingsSection.CODEX_PAGE, SettingsSection.OPENCODE_PAGE,
            SettingsSection.DSH_PAGE, SettingsSection.CLAUDE_PAGE
        ).forEach { page ->
            assertEquals(listOf(main, plaza, page), settingsNavigationPath(page, main, plaza))
            assertEquals(listOf(plaza, page), settingsNavigationPath(page, plaza, plaza))
        }
    }
}
