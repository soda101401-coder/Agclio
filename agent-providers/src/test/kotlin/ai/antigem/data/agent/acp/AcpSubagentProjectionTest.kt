package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AcpSubagentProjectionTest {
    private fun update(id: String, payload: String) = Json.parseToJsonElement(
        """{"method":"session/update","params":{"sessionId":"$id","update":$payload}}"""
    ).jsonObject

    private fun projection(setup: AcpChildSetup) = AcpSubagentProjection("root", setup) { id, history, event, startNew ->
        val text = (event["content"] as? JsonObject)?.get("text") as? JsonPrimitive
        if (startNew || history.isEmpty()) history += ChatMessage(conversationId = id,
            role = MessageRole.ASSISTANT, content = text?.content.orEmpty())
        else history[history.lastIndex] = history.last().copy(content = history.last().content + text?.content.orEmpty())
    }

    @Test fun nestedSessionAndDirectedMessagesAreIsolatedInTransportOrder() {
        val p = projection(AcpChildSetup.LIVE)
        assertFalse(p.accept(update("child", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"unowned"}}""")))
        assertTrue(p.accept(update("root", """{"sessionUpdate":"subagent_update","sessionId":"child"}""")))
        assertTrue(p.accept(update("child", """{"sessionUpdate":"subagent_update","sessionId":"nested"}""")))
        for (id in listOf("root", "child", "nested")) {
            assertTrue(p.accept(update(id, """{"sessionUpdate":"session_message","messageId":"same","content":[{"type":"text","text":"$id"}]}""")))
        }
        assertFalse(p.accept(update("root", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"root reply"}}""")))
        for (id in listOf("child", "nested")) {
            p.accept(update(id, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$id reply"}}"""))
            p.accept(update(id, """{"sessionUpdate":"session_message_chunk","messageId":"same","content":{"type":"text","text":" update"}}"""))
        }
        assertEquals(1, p.rootDirectedMessages().size)
        assertEquals(listOf("child", "nested"), p.snapshot().map { it.sessionId })
        assertEquals("child", p.snapshot().last().parentId)
        for (child in p.snapshot()) {
            assertEquals(2, child.entries.size)
            assertTrue(child.entries.first() is AcpNativeChildEntry.Directed)
            assertEquals("${child.sessionId} reply", (child.entries.last() as AcpNativeChildEntry.Message).message.content)
            assertEquals("same", (child.entries.first() as AcpNativeChildEntry.Directed).message.messageId)
        }
    }

    @Test fun nativeMessageIdsAreScopedAndLateChunksUpdateTheirOwnEntry() {
        val p = projection(AcpChildSetup.LIVE)
        p.accept(update("root", """{"sessionUpdate":"subagent_update","sessionId":"a"}"""))
        p.accept(update("root", """{"sessionUpdate":"subagent_update","sessionId":"b"}"""))
        for (id in listOf("a", "b")) {
            p.accept(update(id, """{"sessionUpdate":"agent_message_chunk","messageId":"same","content":{"type":"text","text":"$id"}}"""))
            p.accept(update(id, """{"sessionUpdate":"agent_message_chunk","messageId":"other","content":{"type":"text","text":"other"}}"""))
            p.accept(update(id, """{"sessionUpdate":"agent_message_chunk","messageId":"same","content":{"type":"text","text":" late"}}"""))
        }
        for (child in p.snapshot()) {
            val messages = child.entries.filterIsInstance<AcpNativeChildEntry.Message>()
            assertEquals(listOf("${child.sessionId} late", "other"), messages.map { it.message.content })
        }
    }

    @Test fun loadConfigurationAndStateDoNotBecomeCurrentAtResponse() {
        val p = projection(AcpChildSetup.LOAD)
        p.accept(update("root", """{"sessionUpdate":"subagent_update","sessionId":"child","state":{"state":"running"},"capabilities":{"cancel":{}}}"""))
        p.accept(update("child", """{"sessionUpdate":"config_option_update","configOptions":[]}"""))
        p.completeSetup()
        val historical = p.snapshot().single()
        assertNull(historical.metadata["state"])
        assertTrue(historical.currentUpdates.isEmpty())
        assertTrue("config_option_update" in historical.historicalUpdates)
        assertFalse(p.registry.canCancel("child"))
        p.accept(update("root", """{"sessionUpdate":"subagent_update","sessionId":"child","state":{"state":"running"},"capabilities":{"cancel":{}}}"""))
        p.accept(update("child", """{"sessionUpdate":"usage_update","used":20,"size":100}"""))
        val live = p.snapshot().single()
        assertTrue(p.registry.canCancel("child"))
        assertTrue("usage_update" in live.currentUpdates)
        val disconnected = live.disconnected()
        assertFalse(disconnected.connected)
        assertNull(disconnected.metadata["state"])
        assertNull(disconnected.metadata["capabilities"])
        assertTrue(disconnected.currentUpdates.isEmpty())
        assertTrue("usage_update" in disconnected.historicalUpdates)
    }
}
