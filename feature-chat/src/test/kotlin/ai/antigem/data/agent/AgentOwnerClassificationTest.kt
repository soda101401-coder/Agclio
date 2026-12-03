package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentOwnerClassificationTest {
    @Test
    fun routesSpecializedSessionsBeforeNativeAgents() {
        for (agent in AgentKind.entries) {
            val native = Conversation(id = "session", title = "Test", agent = agent)
            assertEquals(AgentBackendRegistry.Owner.NATIVE, AgentBackendRegistry.classifyOwner(native))
            assertEquals(AgentBackendRegistry.Owner.ACP, AgentBackendRegistry.classifyOwner(native.copy(acpProvider = "acp")))
            assertEquals(AgentBackendRegistry.Owner.PASEO, AgentBackendRegistry.classifyOwner(native.copy(paseo = true, acpProvider = "acp")))
            assertEquals(AgentBackendRegistry.Owner.SIWC, AgentBackendRegistry.classifyOwner(native.copy(siwcAccountId = "account", paseo = true, acpProvider = "acp")))
        }
        assertEquals(AgentBackendRegistry.Owner.NATIVE, AgentBackendRegistry.classifyOwner(null))
    }
}
