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
        val registry = AcpSubagentRegistry("root")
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
        val registry = AcpSubagentRegistry("root")
        assertTrue(registry.announce(announce("root", "child", ""","title":"Worker","capabilities":{"cancel":{}},"state":{"state":"idle","stopReason":"cancelled"}""")))
        assertTrue(registry.child("child")!!.canCancel)
        registry.announce(announce("root", "child", ""","state":{"state":"running"}"""))
        assertTrue(registry.child("child")!!.canCancel)
        assertEquals(event("""{"state":"running"}"""), registry.child("child")!!.metadata["state"])
        registry.announce(announce("root", "child", ""","capabilities":{},"title":null"""))
        assertFalse(registry.child("child")!!.canCancel)
        assertFalse(registry.child("child")!!.metadata.containsKey("title"))
        registry.announce(announce("root", "child", ""","capabilities":{"cancel":null},"state":null"""))
        assertFalse(registry.child("child")!!.canCancel)
        assertFalse(registry.child("child")!!.metadata.containsKey("state"))
    }

    @Test fun historyAndToolPayloadsCannotRegisterOrAuthorizeChildren() {
        val registry = AcpSubagentRegistry("root")
        val tool = event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"tool_call","sessionId":"child","content":[{"type":"session","sessionId":"child"}]}}}""")
        val request = event("""{"method":"session/request_permission","params":{"sessionId":"child"}}""")
        assertFalse(registry.announce(tool))
        assertNull(registry.childFor(request))
        registry.announce(announce("root", "child"))
        assertEquals("child", registry.childFor(request)?.sessionId)
        assertFalse(registry.child("child")!!.canCancel)
        assertNull(registry.childFor(tool))
        assertNull(AcpSubagentRegistry("root").childFor(request))
    }

    @Test fun invalidSessionIdIsNotCoercedToString() {
        val registry = AcpSubagentRegistry("root")
        assertFalse(registry.announce(event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"subagent_update","sessionId":123}}}""")))
        assertFalse(registry.owns("123"))
    }
}
