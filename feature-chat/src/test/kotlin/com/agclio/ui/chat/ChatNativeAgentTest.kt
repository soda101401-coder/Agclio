package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatNativeAgentTest {
    @Test
    fun nativeAgentClassificationPreservesExistingRouting() {
        for (agent in AgentKind.entries + listOf(null)) {
            for (acp in listOf(false, true)) {
                val selected = nativeChatAgent(agent, acp)
                val claude = !acp && agent == AgentKind.CLAUDE
                val opencode = !acp && agent == AgentKind.OPENCODE
                val codex = !acp && agent == AgentKind.CODEX
                val dsh = !acp && agent == AgentKind.DSH
                val agy = !acp && !claude && !opencode && !codex && !dsh
                assertEquals(claude, selected == AgentKind.CLAUDE)
                assertEquals(opencode, selected == AgentKind.OPENCODE)
                assertEquals(codex, selected == AgentKind.CODEX)
                assertEquals(dsh, selected == AgentKind.DSH)
                assertEquals(agy, selected == AgentKind.AGY)
            }
        }
    }
}
