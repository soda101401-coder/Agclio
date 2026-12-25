package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshProtocolException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DshSelectionProtocolTest {
    @Test fun nativePresetUsesThisAgentAndPublishesHostValue() = runBlocking {
        val preset = selectDshAgentPreset("session-2", "minimal") { method, args ->
            assertEquals("agentPresets/select", method)
            assertEquals(Json.parseToJsonElement("""{"agentId":"session-2","agentPreset":"minimal"}"""), args)
            JsonPrimitive("standard")
        }
        assertEquals("standard", preset)
    }

    @Test fun missingAgentOrUnconfirmedAnswerIsNotSuccess() {
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            selectDshAgentPreset("", "minimal") { _, _ -> error("must not call") }
        } }
        listOf(JsonNull, JsonPrimitive(true), JsonObject(emptyMap())).forEach { raw ->
            assertThrows(DshProtocolException::class.java) { runBlocking {
                selectDshAgentPreset("s", "minimal") { _, _ -> raw }
            } }
        }
    }

    @Test fun missingModelInHostAckIsNotFilledFromRequest() {
        assertThrows(DshProtocolException::class.java) { decodeDshSelectedModel(null) }
        assertThrows(DshProtocolException::class.java) {
            decodeDshSelectedModel(Json.parseToJsonElement("""{"selected":{"provider":"p"}}""").jsonObject)
        }
        assertEquals(DshModelSelection("p", "m"), decodeDshSelectedModel(
            Json.parseToJsonElement("""{"selected":{"provider":"p","model":"m"}}""").jsonObject))
    }
}
