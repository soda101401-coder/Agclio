package com.agclio.data.agent.acp

import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpTransportSelectionTest {
    @Test
    fun unsavedLocalAgyTransportDefaultsToOfficialAcp() {
        assertEquals("acp", savedAcpTransport(AgentKind.AGY, null, local = true) { error("No saved provider to resolve") })
        assertEquals("", savedAcpTransport(AgentKind.AGY, null, local = false) { error("No saved provider to resolve") })
        assertEquals("", savedAcpTransport(AgentKind.CODEX, null, local = true) { error("No saved provider to resolve") })
        assertEquals("", savedAcpTransport(AgentKind.AGY, "", local = true) { false })
    }

    @Test
    fun explicitAcpAndNativeTransportChoicesRemainDistinct() {
        assertEquals("acp", savedAcpTransport(AgentKind.AGY, "acp", local = true) { false })
        assertEquals("acp", savedAcpTransport(AgentKind.AGY, "acp", local = false) { false })
        assertEquals("", savedAcpTransport(AgentKind.AGY, "", local = true) { false })
        assertEquals("provider:custom", savedAcpTransport(AgentKind.CLAUDE, "provider:custom", local = true) { false })
    }
}
