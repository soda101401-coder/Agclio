package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.dsh.DshProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshTranscriptTest {
    @Test
    fun completedTurnDurationUsesNativeBoundariesAndTargetsOnlyFinalReply() {
        val transcript = DshTranscript("turn-metrics")
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot", "events":[
            {"seq":1,"type":"turn/start","time":1000},
            {"seq":2,"type":"assistant/message","time":1200,"data":{"content":[{"type":"text","text":"处理中"}],"usage":{"inputTokens":10,"outputTokens":2}}},
            {"seq":3,"type":"assistant/message","time":1800,"data":{"content":[{"type":"text","text":"完成"}],"usage":{"inputTokens":20,"outputTokens":5,"cacheWriteTokens":3}}},
            {"seq":4,"type":"turn/end","time":2000},
            {"seq":5,"type":"turn/start","time":2100},
            {"seq":6,"type":"assistant/message","time":2400,"data":{"content":[{"type":"text","text":"下一轮"}]}}
          ]
        }"""))
        val inProgress = transcript.toChatMessages()
        assertNull(inProgress[0].replyDurationMs)
        assertEquals(1000L, inProgress[1].replyDurationMs)
        assertEquals(3, inProgress[1].tokenUsage?.cacheCreationTokens)
        assertNull(inProgress[2].replyDurationMs)
        assertNull(transcript.lastCompletedTurnAssistantId)
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{"type":"event","event":{"seq":7,"type":"turn/end","time":2600}}"""))
        val completed = transcript.toChatMessages()
        assertEquals(500L, completed[2].replyDurationMs)
        assertEquals(completed[2].id, transcript.lastCompletedTurnAssistantId)
    }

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

    @Test
    fun foldsOfficialRecordsAndWrappedAssistantStreamFrames() {
        val transcript = DshTranscript("sess-2")

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{
                  "type": "snapshot",
                  "cursor": 1,
                  "projections": {"asOfSeq": 1, "values": {"title": "官方协议会话", "running": true}},
                  "records": [
                    {
                      "type": "event",
                      "event": {
                        "seq": 1,
                        "type": "user/message",
                        "time": 1700000000000,
                        "data": {
                          "source": {"kind": "user"},
                          "content": [{"type": "text", "text": "你好"}]
                        }
                      }
                    }
                  ]
                }"""
            )
        )

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"assistant-stream","frame":{"type":"start","attemptId":"att-2","revision":1,"startedAfterSeq":1,"turn":1,"step":1}}"""
            )
        )
        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"att-2","revision":2,"index":0,"time":1700000000100,"chunk":{"type":"text-delta","index":0,"text":"你好！"}}}"""
            )
        )
        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"att-2","revision":3,"index":1,"time":1700000000200,"chunk":{"type":"tool-call-delta","index":1,"id":"call-1","name":"bash","argumentsDelta":"{\"cmd\":\"ls\"}"}}}"""
            )
        )

        val live = transcript.toChatMessages()
        assertEquals(2, live.size)
        assertEquals("你好", live[0].content)
        assertEquals("你好！", live[1].content)
        assertEquals(1, live[1].toolCalls.size)
        assertEquals("call-1", live[1].toolCalls[0].id)
        assertTrue(live[1].isStreaming)

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{
                  "type": "event",
                  "event": {
                    "seq": 2,
                    "type": "assistant/message",
                    "time": 1700000000300,
                    "data": {
                      "turn": 1,
                      "step": 1,
                      "content": [
                        {"type": "text", "text": "你好！"},
                        {"type": "tool-call", "id": "call-1", "name": "bash", "arguments": "{\"cmd\":\"ls\"}"}
                      ]
                    }
                  }
                }"""
            )
        )

        val settled = transcript.toChatMessages()
        assertEquals(2, settled.size)
        assertFalse(settled[1].isStreaming)
        assertEquals(1, settled[1].toolCalls.size)
        assertEquals("call-1", settled[1].toolCalls[0].id)
        assertEquals("官方协议会话", transcript.sessionTitle)
    }
}
