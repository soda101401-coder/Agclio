package ai.antigem.data.agent

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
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

    @Test
    fun transcriptCompactionKeepsNativeOwnershipAndStatus() {
        val message = transcriptCompactionMessage("chat", "event:1", "native summary", 23,
            status = ExecutionState.RUNNING, nativeTurnId = "turn")
        val event = message.structuredBlocks.single() as StructuredBlock.CompactionEvent
        assertEquals("event:1", message.id)
        assertEquals("turn", message.nativeTurnId)
        assertEquals("event:1", event.nativeEventId)
        assertEquals("event_1", event.id)
        assertEquals(ExecutionState.RUNNING, event.status)
        assertEquals(MessageRole.SUMMARY, message.role)
        assertEquals("native summary", event.summary)
        assertEquals("上下文已压缩", (transcriptCompactionMessage("chat", "event", "", 0).structuredBlocks.single() as StructuredBlock.CompactionEvent).summary)
        assertEquals("\n\n📎 a, b", transcriptAttachmentSuffix(listOf("a", "b")))
        assertEquals("", transcriptAttachmentSuffix(emptyList()))
    }
}
