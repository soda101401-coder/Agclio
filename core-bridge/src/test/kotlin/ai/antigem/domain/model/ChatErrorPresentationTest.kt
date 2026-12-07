package ai.antigem.domain.model

import ai.antigem.domain.chat.ChatErrorPresentation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatErrorPresentationTest {
    @Test
    fun preservesNativeDetailsAndEscapesJson() {
        val details = "line 1\nline 2: \"quoted\" \\ path"
        val error = ChatErrorPresentation("Failed", details, fullError = details,
            errorCode = 429, errorId = "id\"1", action = "opencode_providers", rawJson = details)
        val payload = Json.parseToJsonElement(error.json).jsonObject
        assertEquals(details, payload.getValue("userMessage").jsonPrimitive.content)
        assertEquals(details, payload.getValue("shortError").jsonPrimitive.content)
        assertEquals(details, payload.getValue("fullError").jsonPrimitive.content)
        assertEquals(details, payload.getValue("rawJson").jsonPrimitive.content)
        assertEquals(429, payload.getValue("errorCode").jsonPrimitive.int)
        assertEquals("id\"1", payload.getValue("errorId").jsonPrimitive.content)
        assertEquals("opencode_providers", payload.getValue("action").jsonPrimitive.content)
        assertEquals("<!-- error:7 -->\n${error.json}\n<!-- /error -->", error.marker(7))
    }

    @Test
    fun retainsExplicitEmptySummaryAndOmitsAbsentOptionalFields() {
        val error = ChatErrorPresentation("Failed", "message", shortError = "")
        val payload = Json.parseToJsonElement(error.json).jsonObject
        assertEquals("", payload.getValue("shortError").jsonPrimitive.content)
        assertFalse(payload.containsKey("errorCode"))
        assertFalse(payload.containsKey("errorId"))
        assertFalse(payload.containsKey("action"))
        assertTrue(error.marker().startsWith("<!-- error -->\n"))
    }
}
