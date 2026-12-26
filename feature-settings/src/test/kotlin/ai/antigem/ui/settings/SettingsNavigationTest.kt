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
            SettingsSection.DSH to SettingsSection.AGENTS,
            SettingsSection.ANTIGRAVITY to SettingsSection.AGENTS,
            SettingsSection.CLAUDE to SettingsSection.AGENTS,
            SettingsSection.CODEX to SettingsSection.AGENTS,
            SettingsSection.OPENCODE to SettingsSection.AGENTS,
            SettingsSection.PASEO to SettingsSection.AGENTS,
            SettingsSection.DSH_PAGE to SettingsSection.DSH
        ).forEach { (page, parent) -> assertEquals(page.name, parent, page.parent) }
    }

    @Test
    fun independentSettingsAreDirectSiblings() {
        val main = SettingsSection.MAIN
        listOf(
            SettingsSection.SHARED_MCP, SettingsSection.SHARED_SKILLS, SettingsSection.EXTENSIONS,
            SettingsSection.GLOBAL_CONTEXT, SettingsSection.AGENT_MEMORY, SettingsSection.SLASH_COMMANDS,
            SettingsSection.LOCAL_AUTOMATIONS, SettingsSection.ANDROID_AUTOMATION, SettingsSection.ADB_CONNECT, SettingsSection.ROOT_ACCESS,
            SettingsSection.STORAGE_MANAGEMENT, SettingsSection.PROJECT_CHECKPOINTS, SettingsSection.BACKUPS, SettingsSection.AGENT_HISTORY,
        ).forEach { page ->
            assertEquals(listOf(main, page), settingsNavigationPath(page, main))
        }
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
            assertEquals(listOf(page), settingsNavigationPath(page, page))
            assertEquals(listOf(main, agents, page.parent, page), settingsNavigationPath(page, main))
            assertEquals(listOf(main, agents, page.parent, page), settingsNavigationPath(page, main, listOf(agents)))
            assertEquals(listOf(main, agents, page.parent), settingsNavigationPath(page.parent, main, listOf(agents)))
        }
        listOf(SettingsSection.CLAUDE_PAGE, SettingsSection.CODEX_PAGE).forEach { page ->
            assertEquals(listOf(main, memory, page), settingsNavigationPath(page, main, listOf(memory)))
        }
        listOf(
            SettingsSection.SKILLS_PLUGINS, SettingsSection.CODEX_PAGE, SettingsSection.OPENCODE_PAGE,
            SettingsSection.DSH_PAGE, SettingsSection.CLAUDE_PAGE
        ).forEach { page ->
            assertEquals(listOf(main, plaza, page), settingsNavigationPath(page, main, listOf(plaza)))
            assertEquals(listOf(plaza, page), settingsNavigationPath(page, plaza, listOf(plaza)))
        }
    }

    @Test
    fun dshServerOpenedFromAccountReturnsToAccountBeforeLeavingSettings() {
        val main = SettingsSection.MAIN
        val agents = SettingsSection.AGENTS
        val hub = SettingsSection.DSH
        val account = SettingsSection.DSH_PAGE
        val serverFromAccount = SettingsSection.DSH_ACCOUNT_SERVER
        assertEquals(listOf(main, agents, hub, account, serverFromAccount), settingsNavigationPath(serverFromAccount, main))
        assertEquals(listOf(account, serverFromAccount), settingsNavigationPath(serverFromAccount, account))
        assertEquals(
            listOf(main, agents, hub, account, serverFromAccount),
            settingsNavigationPath(serverFromAccount, main, listOf(agents))
        )
        assertEquals(listOf(main, agents, hub, account), settingsNavigationPath(account, main))
        assertEquals(listOf(account), settingsNavigationPath(account, account))
    }

    @Test
    fun automationAndTerminalShortcutsKeepTheirBackPath() {
        val main = SettingsSection.MAIN
        val phone = SettingsSection.ANDROID_AUTOMATION
        val adb = SettingsSection.ADB_CONNECT
        val terminal = SettingsSection.TERMINAL
        val servers = SettingsSection.SERVERS
        assertEquals(listOf(main, adb), settingsNavigationPath(adb, main))
        assertEquals(listOf(main, phone, adb), settingsNavigationPath(adb, main, listOf(phone)))
        assertEquals(listOf(main, terminal, servers), settingsNavigationPath(servers, main, listOf(terminal)))
        assertEquals(listOf(terminal, servers), settingsNavigationPath(servers, terminal, listOf(terminal)))
    }

    @Test
    fun discoveryInstallLinksOpenTheSameInventoriesAndReturnToDiscovery() {
        val main = SettingsSection.MAIN
        val discovery = SettingsSection.EXTENSIONS
        listOf(SettingsSection.SHARED_MCP, SettingsSection.SHARED_SKILLS).forEach { inventory ->
            assertEquals(listOf(main, inventory), settingsNavigationPath(inventory, main))
            assertEquals(listOf(main, discovery, inventory), settingsNavigationPath(inventory, main, listOf(discovery)))
            assertEquals(listOf(discovery, inventory), settingsNavigationPath(inventory, discovery, listOf(discovery)))
        }
    }
    @Test
    fun providerBackPathHasOneAgentDirectoryAndNeverCycles() {
        val main = SettingsSection.MAIN
        val agents = SettingsSection.AGENTS
        val codex = SettingsSection.CODEX
        assertEquals(listOf(main, agents, codex), settingsNavigationPath(codex, main))
        assertEquals(listOf(main, agents), settingsNavigationPath(agents, main, listOf(codex)))
        assertEquals(listOf(codex, agents), settingsNavigationPath(agents, codex, listOf(codex)))
        SettingsSection.entries.forEach { source ->
            SettingsSection.entries.forEach { target ->
                val path = settingsNavigationPath(target, main, listOf(source))
                assertEquals("No duplicate $source -> $target", path.distinct(), path)
                assertEquals(target, path.last())
            }
        }
    }

    @Test
    fun agentRowsOnlyAskForLoginWithAuthoritativeNativeAuthState() {
        assertEquals(AgentSetupDestination.ENABLE, agentSetupDestination(false, true, ai.antigem.data.session.AuthPhase.SIGNED_OUT))
        assertEquals(AgentSetupDestination.ACCOUNT, agentSetupDestination(true, true, ai.antigem.data.session.AuthPhase.SIGNED_OUT))
        assertEquals(AgentSetupDestination.ACCOUNT, agentSetupDestination(true, true, ai.antigem.data.session.AuthPhase.EXPIRED))
        assertEquals(AgentSetupDestination.ACCOUNT, agentSetupDestination(true, true, ai.antigem.data.session.AuthPhase.SIGNING_IN))
        assertEquals(AgentSetupDestination.DETAILS, agentSetupDestination(true, true, ai.antigem.data.session.AuthPhase.UNKNOWN))
        assertEquals(AgentSetupDestination.DETAILS, agentSetupDestination(true, true, ai.antigem.data.session.AuthPhase.SIGNED_IN))
        assertEquals(AgentSetupDestination.DETAILS, agentSetupDestination(true, false, ai.antigem.data.session.AuthPhase.SIGNED_OUT))
        assertEquals(AgentSetupDestination.DETAILS, agentSetupDestination(true, true, null))
    }

    @Test
    fun providerSignInShortcutLeadsToActualAccountPages() {
        assertEquals(SettingsSection.AGY_CLI, providerLoginRouteFor(ai.antigem.domain.model.AgentKind.AGY))
        assertEquals(SettingsSection.CLAUDE_PAGE, providerLoginRouteFor(ai.antigem.domain.model.AgentKind.CLAUDE))
        assertEquals(SettingsSection.CODEX_PAGE, providerLoginRouteFor(ai.antigem.domain.model.AgentKind.CODEX))
        assertEquals(SettingsSection.OPENCODE_PAGE, providerLoginRouteFor(ai.antigem.domain.model.AgentKind.OPENCODE))
        assertEquals(SettingsSection.DSH_PAGE, providerLoginRouteFor(ai.antigem.domain.model.AgentKind.DSH))
    }
}
