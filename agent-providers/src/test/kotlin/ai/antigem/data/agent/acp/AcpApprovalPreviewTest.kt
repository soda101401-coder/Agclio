package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AcpApprovalPreviewTest {
    private val tool = ToolCall(id = "t", name = "Edit", toolType = ToolType.EDIT_FILE, actionTitle = "修改配置", command = "",
        interactionType = "acp", filePaths = listOf("/app/a"), status = "QUEUED")
    private val message = ChatMessage(conversationId = "c", role = MessageRole.ASSISTANT, content = "",
        isStreaming = true, toolCalls = listOf(tool), structuredBlocks = listOf(
            StructuredBlock.FileDiff("d", nativeEventId = "t", entries = listOf(
                FileDiffEntry("/app/a", diffPreview = "-abc\n+def")))))

    private fun preview(call: String = """{"toolCallId":"t"}""", session: String = "s", turn: ChatMessage? = message) =
        acpApprovalPreview(Json.parseToJsonElement("""{"sessionId":"$session","toolCall":$call}""").jsonObject,
            "s", "c", turn)

    @Test fun idOnlyResolvesSameActiveTool() {
        val result = preview()
        assertEquals("修改配置", result.title)
        assertTrue(result.detail.orEmpty().contains("/app/a"))
        assertTrue(result.detail.orEmpty().contains("- abc\n+ def"))
    }

    @Test fun ignoresMismatchedOrStaleEvents() {
        listOf(preview(session = "child"), preview(session = ""), preview("""{"toolCallId":"other"}"""),
            preview(turn = null), preview(turn = message.copy(conversationId = "foreign")),
            preview(turn = message.copy(isStreaming = false)), preview(turn = message.copy(role = MessageRole.USER)),
            preview(turn = message.copy(toolCalls = listOf(tool.copy(status = "SUCCESS")))),
            preview(turn = message.copy(toolCalls = listOf(tool.copy(interactionType = "other")))),
            preview(turn = message.copy(toolCalls = listOf(tool, tool)))).forEach {
            assertFalse(it.detail.orEmpty().contains("/app/a"))
            assertFalse(it.title.contains("修改配置"))
        }
    }

    @Test fun codexPermissionOnlyRepeatsTheEditLocations() {
        val request = """{"toolCallId":"t","kind":"edit","title":"Edit files","locations":[{"path":"/app/a"}]}"""
        assertTrue(preview(request).detail.orEmpty().contains("+ def"))
        assertFalse(preview(request.replace("edit", "read")).detail.orEmpty().contains("def"))
    }

    @Test fun childForwardedByParentNeverBorrowsParentsToolContext() {
        val body = preview("""{"toolCallId":"t","_meta":{"opencode/child-session":{"id":"child"}}}""").detail.orEmpty()
        assertTrue(body.contains("子任务"))
        assertFalse(body.contains("/app/a"))
    }

    @Test fun freshDiffOverridesEarlierFile() {
        val result = preview("""{"toolCallId":"t","kind":"edit","content":[{"type":"diff",
            "path":"/app/b","oldText":"same\nold\n","newText":"same\nnew\n"}]}""")
        val body = result.detail.orEmpty()
        assertTrue(body.contains("/app/b"))
        assertTrue(body.contains("- old\n+ new"))
        assertFalse(body.contains("/app/a"))
        assertFalse(body.contains("same"))
    }

    @Test fun acceptsDirectCommandButNeverPrintsArbitraryArgumentsOrOutput() {
        val body = preview("""{"kind":"execute","rawInput":{"command":"ls -l","cwd":"/app",
            "env":{"key":"PRIVATE"},"foo":"PRIVATE"},"rawOutput":"PRIVATE"}""", session = "child").detail.orEmpty()
        assertTrue(body.contains("ls -l"))
        assertTrue(body.contains("/app"))
        assertFalse(body.contains("PRIVATE"))
    }

    @Test fun protectsSensitiveArgumentsAndDiff() {
        val result = preview("""{"title":"Authorization: Bearer PRIVATE","kind":"execute",
            "rawInput":{"command":"curl -u user:PRIVATE example.org","url":"https://example.org/?token=PRIVATE"},
            "content":[{"type":"diff","path":"config","newText":"API_KEY=PRIVATE"}]}""")
        assertFalse((result.title + result.detail).contains("PRIVATE"))
    }

    @Test fun explicitLocationsNeverBorrowUnrelatedDiff() {
        val body = preview("""{"toolCallId":"t","locations":[{"path":"/other"}]}""").detail.orEmpty()
        assertTrue(body.contains("/other"))
        assertFalse(body.contains("/app/a"))
        assertFalse(body.contains("abc"))
    }
}
