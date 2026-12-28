package com.agclio.ui.chat

import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.remote.SlashCommandItem
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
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

    @Test fun nativeOwnerNotTitleDeterminesAgyCommandScope() {
        val existing = chat.copy(title = "New Chat", workspaceUri = "/work")
        val scope = agyCommandScope("hub", existing, existing.id, "debian")
        assertEquals(existing.id, scope.cascadeId)
        assertEquals("file:///work", scope.workspaceUri)
        assertEquals("debian", scope.runtimeId)
        assertTrue(contextCompact(existing, history, listOf(compact.copy(command = "/COMPACT")), false, hubScope = scope)!!.enabled)
        assertEquals("", agyCommandScope("hub", existing, null, "ubuntu").cascadeId)
        assertNotEquals(scope, scope.copy(runtimeId = "ubuntu"))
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
        val controls = AgentChatControls(chat.id, AgentConnection.READY, canSend = true,
            commands = listOf(AgentControlChoice("compact", "/compact")))
        for (agent in AgentKind.entries) {
            val owner = chat.copy(agent = agent, acpProvider = "agy")
            fun action(c: AgentChatControls = controls, busy: Boolean = false, row: Conversation = owner) =
                contextCompact(row, history, listOf(compact), busy, c)!!
            assertTrue(action().enabled)
            assertFalse(action().openCodeSnapshot)
            assertFalse(action(controls.copy(commands = emptyList())).enabled)
            assertFalse(action(controls.copy(conversationId = "other")).enabled)
            assertFalse(action(controls.copy(canSend = false)).enabled)
            assertFalse(action(controls.copy(connection = AgentConnection.DISCONNECTED)).enabled)
            assertFalse(action(busy = true).enabled)
            assertFalse(action(row = owner.copy(sessionId = "")).enabled)
            assertFalse(action(controls.copy(commands = controls.commands + controls.commands)).enabled)
            assertFalse(action(controls.copy(commands = listOf(AgentControlChoice("compact", "/compact", argumentHint = "<instructions>")))).enabled)
        }
    }
}
