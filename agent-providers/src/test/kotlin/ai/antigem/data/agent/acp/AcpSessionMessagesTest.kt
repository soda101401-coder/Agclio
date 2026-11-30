package ai.antigem.data.agent.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AcpSessionMessagesTest {
    private fun event(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun update(session: String, kind: String, fields: String) =
        event("""{"method":"session/update","params":{"sessionId":"$session","update":{"sessionUpdate":"$kind","messageId":"m"$fields}}}""")

    @Test fun replacementAndNullPatchesDoNotDuplicateChunks() {
        val messages = AcpSessionMessages("child")
        assertTrue(messages.accept(update("child", "session_message", ""","senderSessionId":"root","recipientSessionId":"child"""")))
        assertTrue(messages.accept(update("child", "session_message_chunk", ""","content":{"type":"text","text":"a"},"_meta":{"chunk":true}""")))
        assertTrue(messages.accept(update("child", "session_message_chunk", ""","content":{"type":"text","text":"b"}""")))
        assertEquals(event("""{"senderSessionId":"root","recipientSessionId":"child","content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}"""), messages.snapshot().single().fields)
        val replacement = update("child", "session_message", ""","content":[{"type":"text","text":"ab"}]""")
        messages.accept(replacement)
        messages.accept(replacement)
        assertEquals(event("""{"senderSessionId":"root","recipientSessionId":"child","content":[{"type":"text","text":"ab"}]}"""), messages.snapshot().single().fields)
        messages.accept(update("child", "session_message", ""","senderSessionId":null,"content":null"""))
        assertEquals(event("""{"recipientSessionId":"child"}"""), messages.snapshot().single().fields)
    }

    @Test fun equalMessageIdsOnDifferentSessionsStaySeparate() {
        val root = AcpSessionMessages("root")
        val child = AcpSessionMessages("child")
        val incoming = update("child", "session_message", ""","senderSessionId":"root"""")
        assertFalse(root.accept(incoming))
        assertTrue(child.accept(incoming))
        assertTrue(root.accept(update("root", "session_message", ""","recipientSessionId":"child"""")))
        assertEquals(event("""{"recipientSessionId":"child"}"""), root.snapshot().single().fields)
        assertEquals(event("""{"senderSessionId":"root"}"""), child.snapshot().single().fields)
    }
}
