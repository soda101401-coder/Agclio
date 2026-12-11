package ai.antigem.ui.components

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class A2UiActionPayloadTest {
    @Test
    fun preservesMultilineFieldsAndFormTypes() {
        val note = "first line\nsecond\tline \"quoted\""
        val payload = a2UiActionPayload(
            surfaceId = "card\n1",
            actionName = "send",
            formValues = mapOf("note" to note, "enabled" to true, "count" to 3, "tags" to listOf("a", "b\nc"))
        )
        assertFalse(payload.any { it.code < 0x20 })
        val action = Json.parseToJsonElement(payload)
            .jsonObject.getValue("renderer_to_agent").jsonObject.getValue("userAction").jsonObject
        assertEquals(JsonPrimitive("card\n1"), action["surfaceId"])
        assertEquals(JsonPrimitive("send"), action["name"])
        val form = action.getValue("dataModel").jsonObject
        assertEquals(JsonPrimitive(note), form["note"])
        assertEquals(JsonPrimitive(true), form["enabled"])
        assertEquals(JsonPrimitive(3), form["count"])
        assertEquals(JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b\nc"))), form["tags"])
    }
}
