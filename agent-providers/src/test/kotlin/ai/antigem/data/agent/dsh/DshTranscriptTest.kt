package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.protocol.dsh.DshProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DshTranscriptTest {
    @Test
    fun onlyMatchingNativeTurnEndConfirmsDshExecution() {
        val transcript = DshTranscript("session")
        fun frame(json: String) = transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(json))
        fun state() = transcript.runSnapshot(hasPendingApproval = false, hasPendingQuestion = false)
        frame("""{"type":"event","event":{"seq":1,"type":"turn/start","data":{"turn":1}}}""")
        frame("""{"type":"projection","running":false}""")
        assertEquals(AgentRunPhase.IDLE, state().phase)
        assertFalse(state().terminalConfirmed)
        frame("""{"type":"event","event":{"seq":2,"type":"turn/end","data":{"turn":1,"reason":{"kind":"error","error":{"message":"Failure"}}}}}""")
        assertEquals(AgentRunPhase.FAILED, state().phase)
        assertTrue(state().terminalConfirmed)
        frame("""{"type":"event","event":{"seq":3,"type":"turn/start","data":{"turn":2}}}""")
        frame("""{"type":"event","event":{"seq":4,"type":"turn/end","data":{"turn":1,"reason":{"kind":"completed"}}}}""")
        assertEquals("2", state().turnId)
        assertTrue(state().isActive)
        frame("""{"type":"event","event":{"seq":5,"type":"turn/end","data":{"turn":2,"reason":{"kind":"completed"}}}}""")
        assertEquals(AgentRunPhase.COMPLETED, state().phase)
        assertTrue(state().terminalConfirmed)
    }

    @Test
    fun userEchoKeepsTheRpcIdentityWithoutChangingItsNativeActionId() {
        val transcript = DshTranscript("session")
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
            "type":"snapshot","events":[
              {"seq":1,"type":"user/message","data":{"source":{"kind":"user","rpcId":"request-1"},
                "content":[{"type":"text","text":"hello"}]}},
              {"seq":2,"type":"user/message","data":{"content":[{"type":"text","text":"hello"}]}}
            ]
        }"""))
        val messages = transcript.toChatMessages()
        assertEquals(listOf("dsh-u-1", "dsh-u-2"), messages.map { it.id })
        assertEquals(listOf("request-1", null), messages.map { it.renderClientId })
    }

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
        assertEquals(2, inProgress.size)
        assertEquals(1000L, inProgress[0].replyDurationMs)
        assertEquals(30, inProgress[0].tokenUsage?.promptTokens)
        assertEquals(7, inProgress[0].tokenUsage?.outputTokens)
        assertEquals(3, inProgress[0].tokenUsage?.cacheCreationTokens)
        assertNull(inProgress[1].replyDurationMs)
        assertNull(transcript.lastCompletedTurnAssistantId)
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{"type":"event","event":{"seq":7,"type":"turn/end","time":2600}}"""))
        val completed = transcript.toChatMessages()
        assertEquals(2, completed.size)
        assertEquals(500L, completed[1].replyDurationMs)
        assertEquals(completed[1].id, transcript.lastCompletedTurnAssistantId)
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
                """{"type":"event","event":{"seq":3,"type":"turn/end","data":{"reason":{"kind":"completed"}}}}"""
            )
        )

        val finalMsgs = transcript.toChatMessages()
        assertEquals(2, finalMsgs.size)
        assertFalse(finalMsgs[1].isStreaming)
        assertEquals(AgentRunPhase.COMPLETED, transcript.currentPhase())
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
        assertTrue(settled[1].isStreaming)
        assertEquals(live[1].id, settled[1].id)
        assertEquals(1, settled[1].toolCalls.size)
        assertEquals("call-1", settled[1].toolCalls[0].id)
        assertEquals("官方协议会话", transcript.sessionTitle)

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"event","event":{"seq":3,"type":"turn/end","time":1700000000400}}"""
            )
        )
        val finished = transcript.toChatMessages()
        assertEquals(2, finished.size)
        assertFalse(finished[1].isStreaming)
        assertEquals("UNKNOWN", finished[1].toolCalls.single().status)
        assertEquals(ExecutionState.UNKNOWN, finished[1].structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single().status)

        transcript.applyFollowFrame(
            DshProtocol.json.parseToJsonElement(
                """{"type":"event","event":{"seq":4,"type":"turn/start","data":{"turn":2}}}"""
            )
        )
        val prior = transcript.toChatMessages().first { it.id == finished[1].id }
        assertEquals("UNKNOWN", prior.toolCalls.single().status)
        assertEquals(ExecutionState.UNKNOWN, prior.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single().status)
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
        val compacted = thread.toChatMessages().flatMap { it.structuredBlocks }
            .filterIsInstance<StructuredBlock.CompactionEvent>().single()
        assertEquals(ExecutionState.SUCCESS, compacted.status)
        assertEquals(96000, compacted.beforeTokens)
        assertEquals(24000, compacted.afterTokens)
        assertEquals("保留核心变更", compacted.summary)
        assertEquals(
            AgentRunPhase.COMPACTING,
            thread.runSnapshot(
                hasPendingApproval = false,
                hasPendingQuestion = false,
                isCompactingOverride = true
            ).phase
        )
    }

    @Test
    fun streamingDraftDeltasReuseDurableProjectionCacheAndMatchFullProjection() {
        val snapshotFrame = DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "projections":{"values":{"running":true}},
          "events":[
            {"seq":1,"type":"turn/start","time":1000},
            {"seq":2,"type":"user/message","time":1010,"data":{"source":{"kind":"user"},"content":[{"type":"text","text":"第一步"}]}},
            {"seq":3,"type":"assistant/message","time":1200,"data":{"content":[
              {"type":"reasoning","text":"先分析"},
              {"type":"text","text":"已完成"},
              {"type":"tool-call","callId":"c1","name":"read_file","arguments":"{\"path\":\"a.kt\"}"}
            ]}},
            {"seq":4,"type":"tool/result","time":1300,"data":{"callId":"c1","parts":[{"type":"text","text":"file-ok"}]}},
            {"seq":5,"type":"turn/end","time":1500},
            {"seq":6,"type":"turn/start","time":2000},
            {"seq":7,"type":"user/message","time":2010,"data":{"source":{"kind":"user"},"content":[{"type":"text","text":"第二步"}]}}
          ]
        }""")
        val deltas = listOf(
            DshProtocol.json.parseToJsonElement("""{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"reasoning-delta","delta":"思考中"}}"""),
            DshProtocol.json.parseToJsonElement("""{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"text-delta","delta":"正在"}}"""),
            DshProtocol.json.parseToJsonElement("""{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"text-delta","delta":"输出"}}"""),
            DshProtocol.json.parseToJsonElement("""{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"tool-call-delta","callId":"c2","name":"bash","argumentsDelta":"{\"cmd\":\"pwd\"}"}}""")
        )

        val transcript = DshTranscript("cache-stream")
        transcript.applyFollowFrame(snapshotFrame)
        val initial = transcript.toChatMessages()
        assertEquals(3, initial.size)
        assertEquals(1, transcript.durableProjectionBuildCount)
        val initialRev = transcript.durableProjectionRevision

        var prevList = initial
        for (delta in deltas) {
            transcript.applyFollowFrame(delta)
            val current = transcript.toChatMessages()
            assertEquals(1, transcript.durableProjectionBuildCount)
            assertEquals(initialRev, transcript.durableProjectionRevision)
            assertNotSame(prevList, current)
            assertEquals(4, current.size)
            for (i in 0 until 3) {
                assertSame(initial[i], current[i])
            }
            prevList = current
        }

        val fresh = DshTranscript("cache-stream")
        fresh.applyFollowFrame(snapshotFrame)
        deltas.forEach(fresh::applyFollowFrame)
        val expected = fresh.toChatMessages()

        assertEquals(expected.size, prevList.size)
        assertEquals(expected.dropLast(1), prevList.dropLast(1))
        assertEquals(fresh.lastCompletedTurnAssistantId, transcript.lastCompletedTurnAssistantId)

        val expectedDraft = expected.last()
        val actualDraft = prevList.last()
        assertEquals(
            expectedDraft.copy(createdAt = 0L, structuredBlocks = emptyList()),
            actualDraft.copy(createdAt = 0L, structuredBlocks = emptyList())
        )
        assertEquals(expectedDraft.structuredBlocks.size, actualDraft.structuredBlocks.size)
        assertEquals(
            expectedDraft.structuredBlocks.filterIsInstance<StructuredBlock.Thinking>().single().text,
            actualDraft.structuredBlocks.filterIsInstance<StructuredBlock.Thinking>().single().text
        )
        assertEquals(
            expectedDraft.structuredBlocks.filterIsInstance<StructuredBlock.Text>().single().markdown,
            actualDraft.structuredBlocks.filterIsInstance<StructuredBlock.Text>().single().markdown
        )
        assertEquals(
            expectedDraft.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single().toolCall,
            actualDraft.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single().toolCall
        )
    }

    @Test
    fun durableEventAndSnapshotInvalidateProjectionCache() {
        val snapshot1 = DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "events":[
            {"seq":1,"type":"turn/start","time":1000},
            {"seq":2,"type":"user/message","time":1010,"data":{"source":{"kind":"user"},"content":[{"type":"text","text":"问"}]}},
            {"seq":3,"type":"assistant/message","time":1400,"data":{"content":[{"type":"text","text":"答"}]}}
          ]
        }""")
        val turnEndEvent = DshProtocol.json.parseToJsonElement("""{"type":"event","event":{"seq":4,"type":"turn/end","time":1600}}""")
        val snapshot2 = DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "events":[
            {"seq":10,"type":"user/message","time":5000,"data":{"source":{"kind":"user"},"content":[{"type":"text","text":"新快照"}]}}
          ]
        }""")

        val transcript = DshTranscript("cache-invalidate")
        transcript.applyFollowFrame(snapshot1)
        val beforeEnd = transcript.toChatMessages()
        assertEquals(1, transcript.durableProjectionBuildCount)
        assertEquals(2, beforeEnd.size)
        assertNull(transcript.lastCompletedTurnAssistantId)

        // Repeated read without durable mutation reuses cache.
        assertEquals(beforeEnd, transcript.toChatMessages())
        assertEquals(1, transcript.durableProjectionBuildCount)
        val revBeforeEvent = transcript.durableProjectionRevision

        // New durable event invalidates cache and updates projection + lastCompletedTurnAssistantId.
        transcript.applyFollowFrame(turnEndEvent)
        assertTrue(transcript.durableProjectionRevision > revBeforeEvent)
        val afterEnd = transcript.toChatMessages()
        assertEquals(2, transcript.durableProjectionBuildCount)
        assertEquals("dsh-turn-1", transcript.lastCompletedTurnAssistantId)
        assertEquals(600L, afterEnd[1].replyDurationMs)

        val freshAfterEnd = DshTranscript("cache-invalidate")
        freshAfterEnd.applyFollowFrame(snapshot1)
        freshAfterEnd.applyFollowFrame(turnEndEvent)
        assertEquals(freshAfterEnd.toChatMessages(), afterEnd)
        assertEquals(freshAfterEnd.lastCompletedTurnAssistantId, transcript.lastCompletedTurnAssistantId)

        // Replacement snapshot invalidates cache and replaces durable prefix immediately.
        val revBeforeSnapshot2 = transcript.durableProjectionRevision
        transcript.applyFollowFrame(snapshot2)
        assertTrue(transcript.durableProjectionRevision > revBeforeSnapshot2)
        val afterSnapshot2 = transcript.toChatMessages()
        assertEquals(3, transcript.durableProjectionBuildCount)
        assertNull(transcript.lastCompletedTurnAssistantId)
        assertEquals(1, afterSnapshot2.size)
        assertEquals("新快照", afterSnapshot2[0].content)

        val freshAfterSnapshot2 = DshTranscript("cache-invalidate")
        freshAfterSnapshot2.applyFollowFrame(snapshot2)
        assertEquals(freshAfterSnapshot2.toChatMessages(), afterSnapshot2)
    }

    @Test
    fun cachedDurableProjectionRefreshesWhenUnresolvedImageHydrates() {
        var cachedPath: String? = null
        val transcript = DshTranscript(
            conversationId = "cache-img",
            resolveCachedImagePath = { attId -> if (attId == "sha256:lazy1") cachedPath else null }
        )
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "events":[
            {
              "seq":1,
              "type":"user/message",
              "time":1000,
              "data":{
                "source":{"kind":"user"},
                "content":[
                  {"type":"text","text":"看图"},
                  {"type":"image","attachment":{"attachmentId":"sha256:lazy1","name":"pic.png","mediaType":"image/png","bytes":512}}
                ]
              }
            }
          ]
        }"""))

        val unhydrated = transcript.toChatMessages()
        assertEquals(1, transcript.durableProjectionBuildCount)
        assertNull(unhydrated[0].attachments[0].localUri)

        // Still unresolved: cache is reused.
        assertEquals(unhydrated, transcript.toChatMessages())
        assertEquals(1, transcript.durableProjectionBuildCount)

        // Once hydrated, cache refreshes automatically and resolves localUri/path.
        cachedPath = "/tmp/cache/lazy1.png"
        val hydrated = transcript.toChatMessages()
        assertEquals(2, transcript.durableProjectionBuildCount)
        assertEquals("/tmp/cache/lazy1.png", hydrated[0].attachments[0].path)
        assertEquals("file:///tmp/cache/lazy1.png", hydrated[0].attachments[0].localUri)

        // Subsequent reads reuse the hydrated cache.
        assertEquals(hydrated, transcript.toChatMessages())
        assertEquals(2, transcript.durableProjectionBuildCount)
    }

    @Test
    fun multiStepTurnFoldsIntoSingleStableMessageWithContinuousStreamingAndChronologicalOrder() {
        val transcript = DshTranscript("multi-step")
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "projections":{"values":{"running":true}},
          "events":[
            {"seq":1,"type":"turn/start","time":1000},
            {"seq":2,"type":"user/message","time":1010,"data":{"source":{"kind":"user"},"content":[{"type":"text","text":"帮我检查文件"}]}}
          ]
        }"""))

        // Attempt 1 streaming: Text -> Tool -> Reasoning (must preserve exact arrival order)
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(
            """{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"text-delta","delta":"先读取文件"}} """
        ))
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(
            """{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"tool-call-delta","callId":"c1","name":"read_file","argumentsDelta":"{\"path\":\"a.kt\"}"}} """
        ))
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(
            """{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"reasoning-delta","delta":"分析中"}} """
        ))

        val step1Draft = transcript.toChatMessages()
        assertEquals(2, step1Draft.size)
        val draftAsst = step1Draft[1]
        assertEquals("dsh-turn-1", draftAsst.id)
        assertEquals("dsh-turn-1", draftAsst.nativeTurnId)
        assertTrue(draftAsst.isStreaming)
        assertEquals(3, draftAsst.structuredBlocks.size)
        assertEquals(listOf(0, 1, 2), draftAsst.structuredBlocks.map { it.sequence })
        assertTrue(draftAsst.structuredBlocks[0] is StructuredBlock.Text)
        assertTrue((draftAsst.structuredBlocks[0] as StructuredBlock.Text).isIntermediate)
        assertTrue(draftAsst.structuredBlocks[1] is StructuredBlock.ToolExecution)
        assertEquals("c1", (draftAsst.structuredBlocks[1] as StructuredBlock.ToolExecution).nativeEventId)
        assertTrue(draftAsst.structuredBlocks[2] is StructuredBlock.Thinking)

        // Durable assistant/message arrives (clears draft) while turn is still running: ZERO isStreaming=false gap!
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{
            "seq":3,
            "type":"assistant/message",
            "time":1200,
            "data":{
              "content":[
                {"type":"text","text":"先读取文件"},
                {"type":"tool-call","callId":"c1","name":"read_file","arguments":"{\"path\":\"a.kt\"}"},
                {"type":"reasoning","text":"分析中"}
              ]
            }
          }
        }"""))
        val midTurnSettled = transcript.toChatMessages()
        assertEquals(2, midTurnSettled.size)
        assertEquals("dsh-turn-1", midTurnSettled[1].id)
        assertEquals("dsh-turn-1", midTurnSettled[1].nativeTurnId)
        assertTrue(midTurnSettled[1].isStreaming)
        assertEquals(listOf(0, 1, 2), midTurnSettled[1].structuredBlocks.map { it.sequence })
        assertEquals("c1", (midTurnSettled[1].structuredBlocks[1] as StructuredBlock.ToolExecution).nativeEventId)

        // Tool result + Attempt 2 streaming: folds into the SAME ChatMessage
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{"seq":4,"type":"tool/result","time":1300,"data":{"callId":"c1","parts":[{"type":"text","text":"ok"}]}}
        }"""))
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(
            """{"type":"assistant-stream","attemptId":"att-2","chunk":{"type":"text-delta","delta":"检查完成。"}} """
        ))
        val step2Draft = transcript.toChatMessages()
        assertEquals(2, step2Draft.size)
        val combined = step2Draft[1]
        assertEquals("dsh-turn-1", combined.id)
        assertEquals("dsh-turn-1", combined.nativeTurnId)
        assertTrue(combined.isStreaming)
        assertEquals(4, combined.structuredBlocks.size)
        assertEquals(listOf(0, 1, 2, 3), combined.structuredBlocks.map { it.sequence })
        assertTrue((combined.structuredBlocks[0] as StructuredBlock.Text).isIntermediate)
        assertEquals("ok", (combined.structuredBlocks[1] as StructuredBlock.ToolExecution).toolCall.output)
        assertEquals("c1", (combined.structuredBlocks[1] as StructuredBlock.ToolExecution).nativeEventId)
        assertFalse((combined.structuredBlocks[3] as StructuredBlock.Text).isIntermediate)
        assertEquals("检查完成。", (combined.structuredBlocks[3] as StructuredBlock.Text).markdown)

        // Durable attempt 2 + turn/end
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{"seq":5,"type":"assistant/message","time":1500,"data":{"content":[{"type":"text","text":"检查完成。"}]}}
        }"""))
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{"seq":6,"type":"turn/end","time":1600}
        }"""))
        val finished = transcript.toChatMessages()
        assertEquals(2, finished.size)
        val finalMsg = finished[1]
        assertEquals("dsh-turn-1", finalMsg.id)
        assertFalse(finalMsg.isStreaming)
        assertEquals(listOf(0, 1, 2, 3), finalMsg.structuredBlocks.map { it.sequence })
        val firstText = finalMsg.structuredBlocks[0] as StructuredBlock.Text
        val lastText = finalMsg.structuredBlocks[3] as StructuredBlock.Text
        assertTrue(firstText.isIntermediate)
        assertFalse(firstText.isFinal)
        assertFalse(lastText.isIntermediate)
        assertTrue(lastText.isFinal)
    }

    @Test
    fun workflowBlocksStayAttachedToOwningTurnWithMonotonicSequence() {
        val transcript = DshTranscript("wf-turn")
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "projections":{"values":{"running":true}},
          "events":[
            {"seq":1,"type":"turn/start","time":1000},
            {"seq":2,"type":"tool-workflow/run-start","time":1010,"data":{"runId":"r1","name":"Review"}},
            {"seq":3,"type":"tool-workflow/agent-start","time":1020,"data":{"runId":"r1","childId":"ch1","label":"Auditor"}}
          ]
        }"""))
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(
            """{"type":"assistant-stream","attemptId":"att-1","chunk":{"type":"text-delta","delta":"汇总中"}} """
        ))
        val live = transcript.toChatMessages()
        assertEquals(1, live.size)
        assertEquals("dsh-turn-1", live[0].id)
        assertEquals(listOf(0, 1), live[0].structuredBlocks.map { it.sequence })
        val wf = live[0].structuredBlocks[0] as StructuredBlock.SubagentActivity
        assertEquals(ExecutionState.RUNNING, wf.status)
        assertEquals("r1", wf.nativeEventId)

        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"event",
          "event":{"seq":4,"type":"tool-workflow/agent-end","time":1050,"data":{"runId":"r1","childId":"ch1","outcome":"completed"}}
        }"""))
        val updated = transcript.toChatMessages()
        assertEquals(1, updated.size)
        assertEquals("dsh-turn-1", updated[0].id)
        val completed = updated[0].structuredBlocks[0] as StructuredBlock.SubagentActivity
        assertEquals(ExecutionState.SUCCESS, completed.status)
        assertEquals(30L, completed.durationMs)
    }

    @Test
    fun userMessageCarriesRenderClientIdAcrossEchoAndFallbackBinding() {
        val transcript = DshTranscript("user-render-id")
        transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement("""{
          "type":"snapshot",
          "events":[
            {"seq":1,"type":"user/message","time":1000,"data":{"source":{"kind":"user","rpcId":"client-uuid-1"},"content":[{"type":"text","text":"第一条"}]}},
            {"seq":2,"type":"user/message","time":2000,"data":{"source":{"kind":"user"},"content":[{"type":"text","text":"第二条"}]}}
          ]
        }"""))

        val initial = transcript.toChatMessages()
        assertEquals(2, initial.size)
        assertEquals("client-uuid-1", initial[0].renderClientId)
        assertNull(initial[1].renderClientId)

        transcript.bindUserRenderClientId(2, "client-uuid-2")
        val bound = transcript.toChatMessages()
        assertNotNull(bound[1].renderClientId)
        assertEquals("client-uuid-2", bound[1].renderClientId)
    }
}
