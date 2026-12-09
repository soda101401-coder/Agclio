package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.dsh.DshProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DshTranscriptTest {
    @Test
    fun foldsSnapshotAndStreamingDeltasIntoChatMessages() {
        val transcript = DshTranscript("sess-1")

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{
                  "type": "snapshot",
                  "projections": {"title": "测试 DeepSeek", "running": "true"},
                  "events": [
                    {
                      "seq": 1,
                      "type": "user/message",
                      "source": {"kind": "user"},
                      "content": [{"type": "text", "text": "帮我看下日志"}]
                    }
                  ]
                }"""
            )
        )

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"reasoning-delta","delta":"先检查运行日志"}}"""
            )
        )
        assertEquals(AgentRunPhase.THINKING, transcript.currentPhase())

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"text-delta","delta":"好的，我来检查。"}}"""
            )
        )
        assertEquals(AgentRunPhase.GENERATING, transcript.currentPhase())

        val streamingMsgs = transcript.toChatMessages()
        assertEquals(2, streamingMsgs.size)
        assertEquals(MessageRole.USER, streamingMsgs[0].role)
        assertEquals("帮我看下日志", streamingMsgs[0].content)
        assertEquals(MessageRole.ASSISTANT, streamingMsgs[1].role)
        assertEquals("好的，我来检查。", streamingMsgs[1].content)
        assertEquals("先检查运行日志", streamingMsgs[1].thoughtText)
        assertTrue(streamingMsgs[1].isStreaming)

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{
                  "type": "event",
                  "event": {
                    "seq": 2,
                    "type": "assistant/message",
                    "model": "deepseek-account:deepseek-chat",
                    "content": [
                      {"type": "reasoning", "text": "先检查运行日志"},
                      {"type": "text", "text": "好的，我来检查。"}
                    ]
                  }
                }"""
            )
        )
        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"event","event":{"seq":3,"type":"turn/end"}}"""
            )
        )

        val finalMsgs = transcript.toChatMessages()
        assertEquals(2, finalMsgs.size)
        assertFalse(finalMsgs[1].isStreaming)
        assertEquals(AgentRunPhase.IDLE, transcript.currentPhase())
        assertEquals("测试 DeepSeek", transcript.sessionTitle)
    }
}
