package ai.antigem.data.agent.acp
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
class AgyNativeMcpActivityTest {
    @Test fun identifiesLazyCallAndKeepsSessionIsolation() {
        val call = Json.parseToJsonElement("""{"sessionUpdate":"tool_call","toolCallId":"x","title":"call_mcp_tool","status":"in_progress","rawInput":{"ServerName":"s","ToolName":"t","Arguments":{"token":"secret"}}}""").jsonObject
        val root = observeAgyMcpUpdate(emptyList(), "root", call, 1)
        assertEquals("s", root.single().server)
        assertFalse(root.toString().contains("secret"))
        val both = observeAgyMcpUpdate(root, "child", call, 2)
        val update = Json.parseToJsonElement("""{"sessionUpdate":"tool_call_update","toolCallId":"x","status":"completed"}""").jsonObject
        val result = observeAgyMcpUpdate(both, "root", update, 3)
        assertEquals("completed", result.first { it.nativeSessionId == "root" }.status)
        assertEquals("in_progress", result.first { it.nativeSessionId == "child" }.status)
        val eager = observeAgyMcpUpdate(emptyList(), "root", JsonObject(call + ("title" to JsonPrimitive("mcp_a_b_c"))), 1)
        assertNull(eager.single().server)
    }
}
