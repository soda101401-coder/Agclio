package ai.antigem.data.agent.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AcpSubagentRegistryTest {
    private fun event(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun announce(parent: String, child: String, patch: String = "") =
        event("""{"method":"session/update","params":{"sessionId":"$parent","update":{"sessionUpdate":"subagent_update","sessionId":"$child"$patch}}}""")

    @Test fun nestedOwnershipRequiresPriorAnnouncementAndCannotMove() {
        val registry = AcpSubagentRegistry("root", AcpChildSetup.LIVE)
        assertFalse(registry.announce(announce("child", "nested")))
        assertTrue(registry.announce(announce("root", "child")))
        assertTrue(registry.announce(announce("child", "nested")))
        assertFalse(registry.announce(announce("root", "nested")))
        assertFalse(registry.announce(announce("nested", "child")))
        assertFalse(registry.announce(announce("child", "root")))
        assertFalse(registry.announce(announce("child", "child")))
        assertEquals("child", registry.child("nested")?.parentId)
        assertEquals(2, registry.snapshot().size)
    }

    @Test fun patchesReplaceCapabilityAndStateRatherThanMerging() {
        val registry = AcpSubagentRegistry("root", AcpChildSetup.LIVE)
        assertTrue(registry.announce(announce("root", "child", ""","title":"Worker","capabilities":{"cancel":{}},"state":{"state":"idle","stopReason":"cancelled"}""")))
        assertTrue(registry.canCancel("child"))
        registry.announce(announce("root", "child", ""","state":{"state":"running"}"""))
        assertTrue(registry.canCancel("child"))
        assertEquals(event("""{"state":"running"}"""), registry.child("child")!!.metadata["state"])
        registry.announce(announce("root", "child", ""","capabilities":{},"title":null"""))
        assertFalse(registry.canCancel("child"))
        assertFalse(registry.child("child")!!.metadata.containsKey("title"))
        registry.announce(announce("root", "child", ""","capabilities":{"cancel":null},"state":null"""))
        assertFalse(registry.canCancel("child"))
        assertFalse(registry.child("child")!!.metadata.containsKey("state"))
    }

    @Test fun historyAndToolPayloadsCannotRegisterOrAuthorizeChildren() {
        val registry = AcpSubagentRegistry("root", AcpChildSetup.LIVE)
        val tool = event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"tool_call","sessionId":"child","content":[{"type":"session","sessionId":"child"}]}}}""")
        val request = event("""{"method":"session/request_permission","params":{"sessionId":"child"}}""")
        assertFalse(registry.announce(tool))
        assertNull(registry.childFor(request))
        registry.announce(announce("root", "child"))
        assertEquals("child", registry.childFor(request)?.sessionId)
        assertFalse(registry.canCancel("child"))
        assertNull(registry.childFor(tool))
        assertNull(AcpSubagentRegistry("root", AcpChildSetup.LIVE).childFor(request))
    }

    @Test fun loadReplayNeverGrantsControlOrConfirmsCurrentState() {
        val registry = AcpSubagentRegistry("root", AcpChildSetup.LOAD)
        val state = ""","state":{"state":"running"},"capabilities":{"cancel":{}}"""
        assertTrue(registry.announce(announce("root", "child", state)))
        assertFalse(registry.canCancel("child"))
        assertNull(registry.child("child")!!.metadata["state"])
        registry.completeSetup()
        assertFalse(registry.canCancel("child"))
        assertTrue(registry.announce(announce("root", "child", state)))
        assertTrue(registry.canCancel("child"))
        assertNotNull(registry.child("child")!!.metadata["state"])
    }

    @Test fun resumeCanReceiveCurrentStateButCannotCancelUntilSuccess() {
        val registry = AcpSubagentRegistry("root", AcpChildSetup.RESUME)
        registry.announce(announce("root", "child", ""","capabilities":{"cancel":{}}"""))
        assertFalse(registry.canCancel("child"))
        registry.completeSetup()
        assertTrue(registry.canCancel("child"))
        registry.failSetup()
        assertFalse(registry.owns("root"))
        assertFalse(registry.canCancel("child"))
        assertFalse(registry.announce(announce("root", "other")))
        assertTrue(registry.snapshot().isEmpty())
    }

    @Test fun invalidSessionIdIsNotCoercedToString() {
        val registry = AcpSubagentRegistry("root", AcpChildSetup.LIVE)
        assertFalse(registry.announce(event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"subagent_update","sessionId":123}}}""")))
        assertFalse(registry.owns("123"))
    }
}
