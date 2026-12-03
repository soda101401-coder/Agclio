package ai.antigem.data.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTranscriptPresentationTest {
    @Test
    fun titleSubjectUsesVisibleTextAndAttachedFileNames() {
        val files = ai.antigem.data.files.AttachedFiles.block(
            listOf(
                ai.antigem.data.files.AttachedFiles.Ref("/workspace/report.txt", "text/plain", 12),
                ai.antigem.data.files.AttachedFiles.Ref("/workspace/image.png", "image/png", 42),
            )
        )
        assertEquals("Inspect these\nAttached files: report.txt, image.png", titleSubject("Inspect these\n$files"))
        assertEquals("Attached files: report.txt, image.png", titleSubject(files))
        assertEquals("Inspect these", titleSubject("  Inspect these  "))
        assertEquals("", titleSubject("   "))
    }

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
