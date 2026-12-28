package com.agclio.ui.drawer

import com.agclio.data.session.ProviderCapabilities
import com.agclio.data.session.ProviderId
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMenuCapabilitiesTest {

    @Test
    fun observedCapabilitiesHideUnsupportedLifecycleActions() {
        val codexConv = Conversation(id = "c1", title = "Codex", agent = AgentKind.CODEX)
        val codexCaps = ProviderCapabilities(
            provider = ProviderId.CODEX,
            protocol = "codex",
            permissionModel = "codex",
            supportsDelete = true,
            supportsRename = true,
            supportsArchive = true,
            supportsFork = false,
        )
        val codexMenu = resolveConversationMenuCapabilities(codexConv, codexCaps) { true }
        assertFalse(codexMenu.canFork)
        assertTrue(codexMenu.canRename)
        assertTrue(codexMenu.canArchive)
        assertTrue(codexMenu.canDelete)

        val acpConv = Conversation(id = "a1", title = "ACP", agent = AgentKind.AGY, acpProvider = "kiro")
        val restrictedAcpCaps = ProviderCapabilities(
            provider = ProviderId.ACP,
            protocol = "acp",
            permissionModel = "acp_permission_options",
            supportsDelete = false,
            supportsRename = false,
            supportsArchive = false,
            supportsFork = true,
        )
        val acpMenuNoLiveFork = resolveConversationMenuCapabilities(acpConv, restrictedAcpCaps) { false }
        assertFalse(acpMenuNoLiveFork.canFork)
        assertFalse(acpMenuNoLiveFork.canRename)
        assertFalse(acpMenuNoLiveFork.canArchive)
        assertFalse(acpMenuNoLiveFork.canDelete)

        val acpMenuLiveFork = resolveConversationMenuCapabilities(acpConv, restrictedAcpCaps) { true }
        assertTrue(acpMenuLiveFork.canFork)
    }

    @Test
    fun unobservedCapabilitiesFailOpenForNativeProviders() {
        val codexConv = Conversation(id = "c1", title = "Codex", agent = AgentKind.CODEX)
        val codexMenu = resolveConversationMenuCapabilities(codexConv, null) { false }
        assertTrue(codexMenu.canFork)
        assertTrue(codexMenu.canRename)
        assertTrue(codexMenu.canArchive)
        assertTrue(codexMenu.canDelete)

    }

    @Test
    fun descriptorFromAnotherProviderDoesNotHideActions() {
        val codexConv = Conversation(id = "c1", title = "Codex", agent = AgentKind.CODEX)
        val stale = ProviderCapabilities(
            provider = ProviderId.ACP,
            protocol = "acp",
            permissionModel = "acp",
            supportsDelete = false,
            supportsRename = false,
            supportsArchive = false,
            supportsFork = false,
        )
        val menu = resolveConversationMenuCapabilities(codexConv, stale) { false }
        assertTrue(menu.canFork)
        assertTrue(menu.canRename)
        assertTrue(menu.canArchive)
        assertTrue(menu.canDelete)
    }
}
