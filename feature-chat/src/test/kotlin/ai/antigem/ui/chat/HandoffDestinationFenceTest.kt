package ai.antigem.ui.chat

import org.junit.Assert.*
import org.junit.Test

class HandoffDestinationFenceTest {
    @Test fun scopeAndIdentityMustRemainExact() {
        val original = SendOriginSnapshot("s", "CODEX", false, "host/profile")
        val fence = HandoffDestinationFence("profile", original, "credentialHash")
        assertTrue(fence.matches("profile", original, "credentialHash"))
        assertFalse(fence.matches("other", original, "credentialHash"))
        assertFalse(fence.matches("profile", original.copy(hostKey = "different"), "credentialHash"))
        assertFalse(fence.matches("profile", original.copy(conversationId = "different"), "credentialHash"))
        assertFalse(fence.matches("profile", original.copy(agentName = "CLAUDE"), "credentialHash"))
        assertFalse(fence.matches("profile", original, "different"))
    }
}
