package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatAcpBrandTest {

    @Test
    fun disabledProviderRetainsKnownIdentity() {
        val conversation = Conversation(agent = AgentKind.OPENCODE, acpProvider = "provider:cline")
        val provider = AcpProvider(
            id = "provider:cline",
            name = "Cline",
            command = emptyList(),
            enabled = false,
            registryId = "cline",
            iconUrl = "https://example.com/cline.svg",
        )

        assertEquals(
            ChatAcpBrand("cline", "Cline", "https://example.com/cline.svg"),
            conversation.acpBrand(listOf(provider)),
        )
    }

    @Test
    fun removedProviderRetainsSavedNameInsteadOfRouteKind() {
        val conversation = Conversation(
            agent = AgentKind.OPENCODE,
            acpProvider = "provider:old",
            acpProviderName = "My ACP",
        )

        assertEquals(ChatAcpBrand("provider:old", "My ACP", null), conversation.acpBrand(emptyList()))
        assertEquals("ACP", conversation.copy(acpProviderName = null).acpBrand(emptyList())?.name)
    }

    @Test
    fun matchingNativeAgentAndNonAcpKeepExistingPresentation() {
        assertNull(Conversation(agent = AgentKind.OPENCODE).acpBrand(emptyList()))
        assertNull(Conversation(agent = AgentKind.OPENCODE, acpProvider = "opencode").acpBrand(emptyList()))
        assertEquals(
            ChatAcpBrand("codex", "ACP", null),
            Conversation(agent = AgentKind.OPENCODE, acpProvider = "codex").acpBrand(emptyList()),
        )
    }
}
