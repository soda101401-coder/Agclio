package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.protocol.dsh.DshProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshTranscriptTest {
    @Test
    fun agentPresetLockIsSnapshotScopedAndIndependentOfPermissions() {
        val transcript = DshTranscript("session")
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
            "type":"snapshot","projections":{"values":{"agentPreset":"chat","agentPresetSelectable":false,
            "permissions":{"currentValue":"read-only"}}}
        }"""))
        assertEquals(DshAgentPresetLock("session", "chat"), transcript.agentPresetLock)
        assertEquals("read-only", transcript.currentPermissionPreset)
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{"type":"snapshot","projections":{"agentPreset":"standard"}}"""))
        assertNull(transcript.agentPresetLock)
    }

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

    @Test
    fun extractsNestedAttachmentBlocksAndHydratesImages() {
        var cachedPath: String? = null
        val transcript = DshTranscript(
            conversationId = "sess-img",
            resolveCachedImagePath = { attId -> if (attId == "sha256:abc123") cachedPath else null }
        )
        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{
                  "type": "snapshot",
                  "events": [
                    {
                      "seq": 1,
                      "type": "user/message",
                      "data": {
                        "source": {"kind": "user"},
                        "content": [
                          {"type": "text", "text": "看看这张图"},
                          {
                            "type": "image",
                            "attachment": {
                              "attachmentId": "sha256:abc123",
                              "mediaType": "image/jpeg",
                              "bytes": 2048,
                              "width": 640,
                              "height": 480,
                              "name": "photo.jpg"
                            }
                          },
                          {
                            "type": "file",
                            "attachment": {
                              "attachmentId": "sha256:def456",
                              "name": "notes.txt",
                              "bytes": 128
                            }
                          }
                        ]
                      }
                    }
                  ]
                }"""
            )
        )

        val missing = transcript.missingImageRefs()
        assertEquals(1, missing.size)
        assertEquals("sha256:abc123", missing[0].attachmentId)
        assertEquals("image/jpeg", missing[0].mediaType)
        assertEquals("photo.jpg", missing[0].name)
        assertEquals(2048L, missing[0].bytes)
        assertEquals(640, missing[0].width)
        assertEquals(480, missing[0].height)
        assertTrue(missing[0].complete)

        cachedPath = "/tmp/cache/sha256_abc123.jpg"
        assertTrue(transcript.missingImageRefs().isEmpty())

        val msgs = transcript.toChatMessages()
        assertEquals(1, msgs.size)
        assertEquals(2, msgs[0].attachments.size)
        val img = msgs[0].attachments[0]
        assertEquals("sha256:abc123", img.id)
        assertEquals("photo.jpg", img.name)
        assertEquals("/tmp/cache/sha256_abc123.jpg", img.path)
        assertEquals("file:///tmp/cache/sha256_abc123.jpg", img.localUri)
        assertEquals(2048L, img.size)
        assertEquals("image/jpeg", img.mimeType)
        val file = msgs[0].attachments[1]
        assertEquals("sha256:def456", file.id)
        assertEquals("notes.txt", file.name)
        assertEquals(128L, file.size)
    }

    @Test
    fun deliveryKeepsTextReasoningAndToolResultInSameProjection() {
        val thread = DshTranscript("mixed")
        thread.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot","events":[
            {"seq":1,"type":"turn/start"},
            {"seq":2,"type":"assistant/message","data":{"content":[
              {"type":"reasoning","text":"Inspect"},
              {"type":"text","text":"Checking"},
              {"type":"tool-call","callId":"read1","name":"read_file"}]}},
            {"seq":3,"type":"tool/result","data":{"callId":"read1","parts":[{"type":"text","text":"ok"}]}},
            {"seq":4,"type":"deliverables/presented","data":{"files":[{"path":"/root/example.md"}]}},
            {"seq":5,"type":"turn/end"}
          ]
        }"""))
        val blocks = thread.toChatMessages().single().structuredBlocks
        assertEquals("Inspect", blocks.filterIsInstance<StructuredBlock.Thinking>().single().text)
        assertEquals("Checking", blocks.filterIsInstance<StructuredBlock.Text>().single().markdown)
        assertEquals("ok", blocks.filterIsInstance<StructuredBlock.ToolExecution>().single().toolCall.output)
        assertEquals("/root/example.md", blocks.filterIsInstance<StructuredBlock.ArtifactDelivery>().single().uri)
    }

    @Test
    fun deliveryDoesNotRebaseFileUrisOrHomeOntoProject() {
        val cwd = "/opt/agclio/projects/demo"
        val thread = DshTranscript("delivery", sessionCwd = cwd)
        thread.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
            "type":"snapshot","events":[
                {"seq":1,"type":"deliverables/presented","data":{"files":[
                    {"path":"file:///opt/agclio/projects/demo/a%20b.md"},
                    {"path":"~/notes.md"},{"path":"/root/report.md"},{"path":"docs/log.md"}
                ]}}
            ]
        }"""))
        val files = thread.toChatMessages().single().structuredBlocks.filterIsInstance<StructuredBlock.ArtifactDelivery>()
        assertEquals(
            listOf("file://$cwd/a%20b.md", "~/notes.md", "/root/report.md", "$cwd/docs/log.md"),
            files.map { it.uri }
        )
    }

    @Test
    fun deliveryBeforeFirstAssistantDoesNotRewritePreviousTurn() {
        val thread = DshTranscript("two-turns")
        thread.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot","events":[
            {"seq":1,"type":"turn/start"},
            {"seq":2,"type":"assistant/message","data":{"content":[{"type":"text","text":"Done"}]}},
            {"seq":3,"type":"turn/end"},
            {"seq":4,"type":"turn/start"},
            {"seq":5,"type":"deliverables/presented","data":{"files":[{"path":"/root/new.md"}]}}
          ]
        }"""))
        val messages = thread.toChatMessages()
        assertEquals(2, messages.size)
        assertTrue(messages.first().structuredBlocks.single() is StructuredBlock.Text)
        assertTrue(messages.last().structuredBlocks.single() is StructuredBlock.ArtifactDelivery)
    }

    @Test
    fun tracksCompactionLifecycleAndThresholdFromProjectionAndEvents() {
        val thread = DshTranscript("dsh-compact")
        thread.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "projections":{
            "values":{
              "contextPressure":{
                "contextWindow":128000,
                "projectedTokens":96000,
                "thresholdTokens":102400
              }
            }
          },
          "events":[]
        }"""))
        assertEquals(128000, thread.contextWindow)
        assertEquals(96000, thread.contextOccupancyTokens)
        assertEquals(102400, thread.autoCompactionThresholdTokens)
        assertFalse(thread.isCompacting)
        assertEquals(0, thread.contextCompactionCount)

        thread.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{"seq":1,"type":"context/compacting","time":1000}
        }"""))
        assertTrue(thread.isCompacting)
        assertEquals(AgentRunPhase.COMPACTING, thread.currentPhase())

        thread.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{
            "seq":2,
            "type":"context/compacted",
            "time":2000,
            "data":{"beforeTokens":96000,"afterTokens":24000,"summary":"保留核心变更"}
          }
        }"""))
        assertFalse(thread.isCompacting)
        assertEquals(1, thread.contextCompactionCount)
        assertEquals(24000, thread.contextOccupancyTokens)
        assertEquals(96000, thread.lastContextCompaction?.beforeTokens)
        assertEquals(24000, thread.lastContextCompaction?.afterTokens)
        assertEquals("保留核心变更", thread.lastContextCompaction?.summary)
        assertEquals(
            AgentRunPhase.COMPACTING,
            thread.runSnapshot(
                hasPendingApproval = false,
                hasPendingQuestion = false,
                isCompactingOverride = true
            ).phase
        )
    }
}
