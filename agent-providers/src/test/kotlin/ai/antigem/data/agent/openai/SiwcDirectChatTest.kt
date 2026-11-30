package ai.antigem.data.agent.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SiwcDirectChatTest {
    @Test fun textDeltaIsNotCompletionAndFinalOutputIsAuthoritative() {
        val response = SiwcTextResponse()
        response.accept(Json.parseToJsonElement("""{"type":"response.output_text.delta","delta":"Hel"}""").jsonObject)
        assertEquals("Hel", response.text)
        assertFalse(response.completed)
        response.accept(Json.parseToJsonElement("""{"type":"response.completed","response":{"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Hello"}]}],"usage":{"input_tokens":12,"output_tokens":4,"total_tokens":16,"input_tokens_details":{"cached_tokens":2}}}}""").jsonObject)
        assertTrue(response.completed)
        assertEquals("Hello", response.text)
        assertEquals(10, response.usage?.promptTokens)
        assertEquals(2, response.usage?.cachedTokens)
        assertEquals(16, response.usage?.totalTokens)
    }

    @Test fun toolEventsAreNotExecutedOrAddedToText() {
        val response = SiwcTextResponse()
        response.accept(Json.parseToJsonElement("""{"type":"response.function_call_arguments.delta","delta":"untrusted"}""").jsonObject)
        assertEquals("", response.text)
        assertFalse(response.completed)
    }
}
