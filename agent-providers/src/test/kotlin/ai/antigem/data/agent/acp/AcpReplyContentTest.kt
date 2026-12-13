package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpReplyContentTest {
    private fun event(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun message() = ChatMessage(conversationId = "s", role = MessageRole.ASSISTANT, content = "", isStreaming = true)

    @Test
    fun imageDoesNotDisappearOrContaminateSurroundingMarkdown() {
        val start = message()
        val first = projectAcpBlocks(start, start.copy(content = "a"),
            event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"a"}}"""))
        val image = projectAcpBlocks(first, first, event("""{"sessionUpdate":"agent_message_chunk","content":{
            "type":"image","data":"hidden","mimeType":"image/png","uri":"https://example.org/image"}}"""))
        val end = projectAcpBlocks(image, image.copy(content = "ab"),
            event("""{"sessionUpdate":"agent_message_chunk","content":{"text":"b"}}"""))
        val replay = reconcileAcpHistory(listOf(message()), listOf(finishAcpMessage(end))).single()
        assertEquals("ab", replay.content)
        assertEquals(listOf("a", "图片", "b"), replay.structuredBlocks.map {
            if (it is StructuredBlock.Text) it.markdown else (it as StructuredBlock.ArtifactDelivery).name
        })
        assertTrue(replay.structuredBlocks.none { "hidden" in it.toString() || "https:" in it.toString() })
    }

    @Test
    fun nonTextRepliesUseInertCardsNotAgentChosenLinksOrText() {
        for (type in listOf("image", "audio", "resource", "resource_link")) {
            val m = message()
            val update = event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"$type",
                "name":"secret","uri":"file:///secret","resource":{"text":"secret","blob":"secret"}}}""")
            val card = projectAcpBlocks(m, m, update).structuredBlocks.single() as StructuredBlock.ArtifactDelivery
            assertTrue(card.userFacing && card.uri.isEmpty() && "secret" !in card.toString())
        }
        val m = message()
        assertSame(m, projectAcpBlocks(m, m, event("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"image"}}""")))
    }

    @Test
    fun toolMediaCannotFallBackToRawBase64OrHideText() {
        val blocks = """[{"type":"content","content":{"type":"text","text":"read"}},
            {"type":"content","content":{"type":"image","data":"hidden"}}]"""
        assertEquals("read\n[图片]", acpToolDisplayOutput(event("""{"content":$blocks,"rawOutput":{"metadata":{}}}"""), null))
        assertEquals("stdout\n[图片]", acpToolDisplayOutput(event("""{"content":$blocks,"rawOutput":{"stdout":"stdout"}}"""), null))
        assertEquals("[图片]", acpToolDisplayOutput(event("""{"content":[{"type":"content",
            "content":{"type":"image","data":"secret"}}]}"""), null))
    }

    @Test
    fun ordinaryToolUpdatesRetainPreviousFallbacks() {
        assertEquals("before", acpToolDisplayOutput(event("""{"status":"completed"}"""), "before"))
        assertEquals("before", acpToolDisplayOutput(event("""{"content":[{"type":"diff"},{"type":"session"}]}"""), "before"))
        assertEquals("terminal: t", acpToolDisplayOutput(event("""{"content":[{"type":"terminal","terminalId":"t"}]}"""), null))
        assertEquals("out\nerr", acpToolDisplayOutput(event("""{"rawOutput":{"stdout":"out","stderr":"err"}}"""), null))
    }
}
