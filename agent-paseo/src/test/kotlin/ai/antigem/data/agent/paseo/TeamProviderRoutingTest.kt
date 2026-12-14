package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeamProviderRoutingTest {
    @Test fun teamKeepsTheSelectedProvider() {
        assertEquals("codex", teamProviderId(AgentKind.CODEX))
        assertEquals("claude", teamProviderId(AgentKind.CLAUDE))
        assertEquals("opencode", teamProviderId(AgentKind.OPENCODE))
        assertEquals("antigravity", teamProviderId(AgentKind.AGY))
        assertNull(teamProviderId(AgentKind.DSH))
    }

    @Test fun headerUsesTheActualProviderWithoutGuessing() {
        for (agent in listOf(AgentKind.CODEX, AgentKind.CLAUDE, AgentKind.OPENCODE)) {
            assertEquals(agent, paseoAgentKind(teamProviderId(agent)))
        }
        assertEquals(AgentKind.AGY, paseoAgentKind("antigravity"))
        assertNull(paseoAgentKind("unknown-provider"))
        assertNull(paseoAgentKind(null))
    }
}
