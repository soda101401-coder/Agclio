package ai.antigem.data.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTranscriptPresentationTest {
    @Test
    fun preservesNativeIdPrefixesAndSanitizesMarkerCharacters() {
        assertEquals("a_b-c_1", safeTranscriptId("a:b-c.1"))
    }

    @Test
    fun formatsTodoStatesAndSkipsInvalidRows() {
        val input = Json.parseToJsonElement("""{"todos":[{"status":"completed","content":"A"},{"status":"in_progress","content":"B"},{"status":"pending","content":"C"},null,{"content":null}]}""").jsonObject
        assertEquals("☑ A\n◐ B\n☐ C\n☐ ", renderTodoChecklist(input))
        assertEquals("", renderTodoChecklist(Json.parseToJsonElement("{}").jsonObject))
    }
}
