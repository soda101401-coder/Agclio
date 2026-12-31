package com.agclio.data.agent.acp

import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpTransportSelectionTest {
    @Test
    fun unsavedAgyTransportIsNativeRegardlessOfHostAvailability() {
        assertEquals("", savedAcpTransport(AgentKind.AGY, null) { error("No saved provider to resolve") })
        assertEquals("", savedAcpTransport(AgentKind.AGY, "") { false })
    }

    @Test
    fun explicitAcpAndNativeTransportChoicesRemainDistinct() {
        assertEquals("acp", savedAcpTransport(AgentKind.AGY, "acp") { false })
        assertEquals("", savedAcpTransport(AgentKind.AGY, "") { false })
        assertEquals("provider:custom", savedAcpTransport(AgentKind.CLAUDE, "provider:custom") { false })
    }
}
