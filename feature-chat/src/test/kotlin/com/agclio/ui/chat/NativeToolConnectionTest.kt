package com.agclio.ui.chat

import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolConnectionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeToolConnectionTest {
    private val challenge = ToolConnectionRequest("GitHub", "https://github.com/login/device")
    private val tool = ToolCall(id = "gh", command = "gh auth login --web", connectionRequest = challenge)
    private val run = AgentRunSnapshot(conversationId = "chat", turnId = "turn", phase = AgentRunPhase.RUNNING_COMMAND)
    private val message = ChatMessage(id = "message", conversationId = "chat", role = MessageRole.ASSISTANT,
        content = "", nativeTurnId = "turn", toolCalls = listOf(tool))

    @Test fun exactOwnerAndTurnOnlyAndReplayDeduplicates() {
        val request = activeNativeToolConnections("chat", run, listOf(message, message))
        assertEquals(listOf(NativeToolConnection("message", "gh", challenge)), request)
        assertTrue(activeNativeToolConnections("other", run, listOf(message)).isEmpty())
        assertTrue(activeNativeToolConnections("chat", run, listOf(message.copy(nativeTurnId = "previous"))).isEmpty())
        assertTrue(activeNativeToolConnections("chat", run, listOf(message.copy(conversationId = "other"))).isEmpty())
    }

    @Test fun terminalCancellationAndUnconfirmedReconnectNeverDisplayStaleChallenge() {
        for (phase in listOf(AgentRunPhase.COMPLETED, AgentRunPhase.FAILED, AgentRunPhase.CANCELED, AgentRunPhase.RECONNECTING)) {
            assertTrue(activeNativeToolConnections("chat", run.copy(phase = phase), listOf(message)).isEmpty())
        }
        assertTrue(activeNativeToolConnections("chat", run.copy(isCanceling = true), listOf(message)).isEmpty())
        assertTrue(activeNativeToolConnections("chat", run, listOf(message.copy(toolCalls = listOf(tool.copy(status = "SUCCESS", exitCode = 0))))).isEmpty())
        assertTrue(activeNativeToolConnections("chat", run, listOf(message.copy(toolCalls = listOf(tool.copy(connectionRequest = null, output = challenge.url))))).isEmpty())
    }
}
