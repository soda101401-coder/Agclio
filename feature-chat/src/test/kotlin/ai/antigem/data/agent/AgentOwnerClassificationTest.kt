package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentOwnerClassificationTest {
    @Test
    fun explicitAgentSwitchDoesNotDependOnDraftTitleOrMessages() {
        val dsh = Conversation(id = "dsh-session", title = "DeepSeek DSH", agent = AgentKind.DSH)
        for (agent in AgentKind.entries) {
            assertEquals(agent != AgentKind.DSH, AgentBackendRegistry.requiresNewChatForAgent(dsh, agent))
        }
        assertEquals(true, AgentBackendRegistry.requiresNewChatForAgent(null, AgentKind.DSH))
        assertEquals(true, AgentBackendRegistry.requiresNewChatForAgent(dsh.copy(paseo = true), AgentKind.DSH))
        assertEquals(true, AgentBackendRegistry.requiresNewChatForAgent(dsh.copy(acpProvider = "acp"), AgentKind.DSH))
    }

    @Test
    fun routesSpecializedSessionsBeforeNativeAgents() {
        for (agent in AgentKind.entries) {
            val native = Conversation(id = "session", title = "Test", agent = agent)
            assertEquals(AgentBackendRegistry.Owner.NATIVE, AgentBackendRegistry.classifyOwner(native))
            assertEquals(AgentBackendRegistry.Owner.ACP, AgentBackendRegistry.classifyOwner(native.copy(acpProvider = "acp")))
            assertEquals(AgentBackendRegistry.Owner.PASEO, AgentBackendRegistry.classifyOwner(native.copy(paseo = true, acpProvider = "acp")))
        }
        assertEquals(AgentBackendRegistry.Owner.NATIVE, AgentBackendRegistry.classifyOwner(null))
    }
}
