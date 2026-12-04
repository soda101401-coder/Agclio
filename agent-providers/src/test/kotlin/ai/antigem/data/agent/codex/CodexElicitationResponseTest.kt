package ai.antigem.data.agent.codex

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CodexElicitationResponseTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun formAcceptanceReturnsTypedNativeContent() {
        val params = obj("""{"mode":"form","message":"Select","requestedSchema":{"type":"object","required":["count"],"properties":{"count":{"type":"integer"},"enabled":{"type":"boolean"}}}}""")
        val content = obj("""{"count":3,"enabled":true}""")
        val reply = requireNotNull(codexElicitationResponse(params, "accept", content))
        assertEquals(content, reply["content"])
        assertEquals(JsonPrimitive("accept"), reply["action"])
        assertEquals(JsonNull, reply["_meta"])
        assertNull(codexElicitationResponse(params, "accept", null))
        assertNull(codexElicitationResponse(params, "accept", obj("""{"count":"3"}""")))
    }

    @Test
    fun unsupportedModesCannotBeAcceptedAsEmptyForms() {
        val params = obj("""{"mode":"url","message":"Login","url":"https://example.com"}""")
        assertNull(codexElicitationResponse(params, "accept", null))
        assertEquals(JsonPrimitive("cancel"), codexElicitationResponse(params, "cancel", null)?.get("action"))
    }
}
