package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeDraftControlsTest {
    private val remote = OpenCodeDraftOrigin(null, "https://server.invalid", "profile")
    private val snapshot = OpenCodeDraftControls(
        AgentControlBinding(remote, AgentControlScope.SESSION, "draft", null, "/project", "provider/model"),
        revision = 4, workspace = "/project", agent = "A", variant = "high", permission = "ask",
    )

    @Test fun theSameModelAndAgentDoNotReviveAnOlderDraftRevision() {
        assertNotEquals(snapshot, snapshot.copy(revision = 6))
        assertNotEquals(snapshot, snapshot.copy(agent = "B"))
        assertNotEquals(snapshot, snapshot.copy(binding = snapshot.binding.copy(workspaceId = "/other")))
        assertEquals(listOf("A", "provider/model", "high", "ask"),
            listOf(snapshot.agent, snapshot.binding.modelId, snapshot.variant, snapshot.permission))
    }

    @Test fun creationCannotMoveBetweenRemoteEndpointsOrToAnUnboundNativeService() {
        fun location(base: String, native: Boolean = false) =
            OpenCodeBridgeClient.McpLocation(null, base, native, null, null)
        assertTrue(snapshot.ownsCreationLocation(location("https://server.invalid/")))
        assertFalse(snapshot.ownsCreationLocation(location("https://new-server.invalid")))
        assertFalse(snapshot.ownsCreationLocation(location("https://server.invalid", native = true)))
    }
}
