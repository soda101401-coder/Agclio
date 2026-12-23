package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.acp.AcpSessionState
import ai.antigem.data.agent.acp.AcpTranscript
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.*
import org.junit.Test

class ContextCompactTest {
    private val chat = Conversation(id = "c", title = "test", sessionId = "native")
    private val history = listOf(ChatMessage(conversationId = chat.id, role = MessageRole.USER, content = "hi"))
    private val compact = SlashCommandItem("compact", "/compact", "", "command")

    @Test fun nativeCommandsRequireRealHistoryAndKnownOwner() {
        assertNull(contextCompact(chat, emptyList(), listOf(compact), false))
        assertNull(contextCompact(chat.copy(id = "other"), history, listOf(compact), false))
        assertNull(contextCompact(chat.copy(readOnly = true), history, listOf(compact), false))
        assertNull(contextCompact(chat.copy(paseo = true), history, listOf(compact), false))
        for (agent in listOf(AgentKind.AGY, AgentKind.CLAUDE)) {
            val owner = chat.copy(agent = agent)
            val scope = if (agent == AgentKind.AGY) agyCommandScope("hub", owner, owner.id) else null
            assertTrue(contextCompact(owner, history, listOf(compact), false, hubScope = scope)!!.enabled)
            for (commands in listOf(emptyList(), listOf(compact.copy(type = "skill")),
                listOf(compact.copy(pluginName = "same")), listOf(compact, compact))) {
                assertFalse(contextCompact(owner, history, commands, false, hubScope = scope)!!.enabled)
            }
        }
        val scope = agyCommandScope("hub", chat, chat.id)
        assertFalse(contextCompact(chat, history, listOf(compact.copy(argumentHint = "<required>")), false, hubScope = scope)!!.enabled)
        assertFalse(contextCompact(chat, history, listOf(compact), false, hubScope = scope.copy(cascadeId = "other"))!!.enabled)
        for (agent in listOf(AgentKind.CODEX, AgentKind.DSH)) {
            val owner = chat.copy(agent = agent)
            assertTrue(contextCompact(owner, history, emptyList(), false)!!.enabled)
            assertFalse(contextCompact(owner, history, emptyList(), true)!!.enabled)
        }
        assertFalse(contextCompact(chat.copy(agent = AgentKind.DSH, sessionId = ""), history, emptyList(), false)!!.enabled)
        val open = contextCompact(chat.copy(agent = AgentKind.OPENCODE), history, listOf(compact), false)!!
        assertTrue(open.openCodeSnapshot)
        assertFalse(open.enabled)
    }

    @Test fun slashMenuAndPanelIgnoreDisconnectedOrForeignCommandCatalogs() {
        val commands = listOf(AgentControlChoice("compact", "/compact"))
        val controls = AgentChatControls("c", AgentConnection.READY, commands = commands)
        assertEquals(commands, controls.liveAcpCommands("c"))
        assertTrue(controls.liveAcpCommands("other").isEmpty())
        assertTrue(controls.copy(connection = AgentConnection.DISCONNECTED).liveAcpCommands("c").isEmpty())
        assertTrue(controls.copy(connection = AgentConnection.CONNECTING).liveAcpCommands("c").isEmpty())
        assertTrue(controls.copy(commands = emptyList()).liveAcpCommands("c").isEmpty())
    }

    @Test fun promotedAcpUsesOnlyItsOwnConnectedCommands() {
        val provider = AcpProvider("agy", "AGY", listOf("agy"))
        val controls = AgentChatControls(chat.id, AgentConnection.READY, canSend = true,
            commands = listOf(AgentControlChoice("compact", "/compact")))
        for (agent in AgentKind.entries) {
            val owner = chat.copy(agent = agent, acpProvider = provider.id)
            val session = AcpSessionState(AcpTranscript(owner, provider, history), connected = true)
            fun action(c: AgentChatControls = controls, s: AcpSessionState = session) =
                contextCompact(owner, history, listOf(compact), false, c, s)!!
            assertTrue(action().enabled)
            assertFalse(action().openCodeSnapshot)
            assertFalse(action(controls.copy(commands = emptyList())).enabled)
            assertFalse(action(controls.copy(conversationId = "other")).enabled)
            assertFalse(action(controls.copy(canSend = false)).enabled)
            assertFalse(action(s = session.copy(connected = false)).enabled)
            assertFalse(action(s = session.copy(busy = true, canSteer = true)).enabled)
            assertFalse(action(s = session.copy(transcript = session.transcript.copy(continuationPending = true))).enabled)
        }
    }
}
