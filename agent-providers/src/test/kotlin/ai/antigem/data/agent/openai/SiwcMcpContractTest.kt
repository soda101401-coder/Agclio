package ai.antigem.data.agent.openai
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SiwcMcpContractTest {
    @Test fun namespaceAndStatelessContinuationAreExplicit() {
        val function = buildJsonObject { put("type", "function"); put("name", "mcp_test"); put("parameters", buildJsonObject { put("type", "object") }); put("strict", false) }
        val namespace = buildJsonObject { put("type", "namespace"); put("name", SiwcMcpSession.NAMESPACE); put("tools", JsonArray(listOf(function))) }
        val call = buildJsonObject { put("type", "function_call"); put("call_id", "call_1"); put("namespace", SiwcMcpSession.NAMESPACE); put("name", "mcp_test"); put("arguments", "{}") }
        val output = siwcFunctionOutput("call_1", "result")
        val request = SiwcProtocol.requestBody("m", listOf(SiwcMessage("user", "query"),
            SiwcMessage("assistant", "", responseItems = listOf(call, output))), null, toolNamespaces = listOf(namespace))
        assertEquals(namespace, request["tools"]!!.jsonArray.single())
        assertEquals(call, request["input"]!!.jsonArray[1])
        assertEquals(output, request["input"]!!.jsonArray[2])
        assertFalse(request.containsKey("previous_response_id"))
        assertFalse(SiwcProtocol.requestBody("m", listOf(SiwcMessage("user", "query")), null).containsKey("tools"))
    }
    @Test fun aliasesAreStableAndServerScoped() {
        assertEquals(SiwcMcpSession.alias("one", "tool"), SiwcMcpSession.alias("one", "tool"))
        assertNotEquals(SiwcMcpSession.alias("one", "tool"), SiwcMcpSession.alias("two", "tool"))
        assertTrue(SiwcMcpSession.alias("one", "tool").matches(Regex("[A-Za-z0-9_-]{1,64}")))
    }
}
