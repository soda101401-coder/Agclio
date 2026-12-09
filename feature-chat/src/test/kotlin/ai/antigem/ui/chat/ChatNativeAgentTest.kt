package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatNativeAgentTest {
    @Test
    fun nativeAgentClassificationPreservesExistingRouting() {
        for (agent in AgentKind.entries + listOf(null)) {
            for (acp in listOf(false, true)) {
                for (paseo in listOf(false, true)) {
                    val selected = nativeChatAgent(agent, acp, paseo)
                    val claude = !acp && !paseo && agent == AgentKind.CLAUDE
                    val opencode = !acp && !paseo && agent == AgentKind.OPENCODE
                    val codex = !acp && !paseo && agent == AgentKind.CODEX
                    val dsh = !acp && !paseo && agent == AgentKind.DSH
                    val agy = !acp && !paseo && !claude && !opencode && !codex && !dsh
                    assertEquals(claude, selected == AgentKind.CLAUDE)
                    assertEquals(opencode, selected == AgentKind.OPENCODE)
                    assertEquals(codex, selected == AgentKind.CODEX)
                    assertEquals(dsh, selected == AgentKind.DSH)
                    assertEquals(agy, selected == AgentKind.AGY)
                }
            }
        }
    }
}
