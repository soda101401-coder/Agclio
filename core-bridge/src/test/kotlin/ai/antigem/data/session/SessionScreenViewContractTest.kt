package ai.antigem.data.session

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionScreenViewContractTest {
    @OptIn(ExperimentalSerializationApi::class)
    private val strictJson = Json {
        ignoreUnknownKeys = false
        explicitNulls = false
        encodeDefaults = true
        isLenient = false
    }

    @Test
    fun decodesScreenViewWithInterleavedTimelineAndFullU64Hash() {
        val raw = """
        {
          "key": {"profile": "default", "provider": "codex", "conversationId": "conv-screen-1"},
          "bridgeEpoch": 7,
          "revision": 42,
          "title": "Wave 22 View",
          "cwd": "/repo",
          "timeline": [
            {
              "itemId": "msg-1:0",
              "messageId": "msg-1",
              "role": "assistant",
              "turnId": "turn-1",
              "contentHash": 14695981039346656037,
              "streaming": false,
              "aborted": false,
              "updatedAtMs": 1735000000100,
              "kind": {"type": "reasoning", "text": "Inspecting state"}
            },
            {
              "itemId": "msg-1:1",
              "messageId": "msg-1",
              "role": "assistant",
              "contentHash": 18446744073709551615,
              "streaming": true,
              "aborted": false,
              "updatedAtMs": 1735000000200,
              "kind": {"type": "text", "text": "Done"}
            },
            {
              "itemId": "msg-1:2",
              "messageId": "msg-1",
              "role": "assistant",
              "contentHash": 12345,
              "streaming": false,
              "aborted": true,
              "updatedAtMs": 1735000000300,
              "kind": {
                "type": "toolCall",
                "tool": {"id": "t1", "kind": "bash", "name": "Shell", "status": "completed", "output": "ok"}
              }
            }
          ],
          "activeInteraction": {
            "item": {
              "requestId": "req-1",
              "kind": "command",
              "title": "Run tests",
              "options": [{"id": "accept", "label": "Allow"}]
            },
            "remainingCount": 2
          },
          "statusHud": {
            "phase": "waitingApproval",
            "activeTurnId": "turn-1",
            "statusText": "Waiting",
            "compacting": false,
            "planMode": true,
            "queuedCount": 1,
            "pendingApprovalCount": 3
          },
          "composerPolicy": {
            "canSend": true,
            "canCancel": true,
            "canSteer": false,
            "canQueue": true
          },
          "banners": [
            {"kind": "archived"},
            {"kind": "compacting"},
            {"kind": "pendingApproval", "count": 3},
            {"kind": "error", "message": "boom"}
          ],
          "contextState": {"usedTokens": 1200, "maxTokens": 8000, "percent": 15.0},
          "usage": {"inputTokens": 1000, "outputTokens": 200, "cachedInputTokens": 0, "totalTokens": 1200},
          "configOptions": [],
          "slashCommands": [],
          "plans": [],
          "updatedAtMs": 1735000000300
        }
        """.trimIndent()

        val view = strictJson.decodeFromString(SessionScreenView.serializer(), raw)
        assertEquals(ProviderId.CODEX, view.key.provider)
        assertEquals(3, view.timeline.size)
        assertEquals(18446744073709551615uL, view.timeline[1].contentHash)
        assertTrue(view.timeline[0].kind is TimelineItemKind.Reasoning)
        assertTrue(view.timeline[1].kind is TimelineItemKind.Text)
        assertTrue(view.timeline[2].kind is TimelineItemKind.ToolCall)
        assertEquals(2, view.activeInteraction?.remainingCount)
        assertEquals(RunPhase.WAITING_APPROVAL, view.statusHud.phase)
        assertTrue(view.statusHud.planMode)
        assertTrue(view.composerPolicy.canQueue)
        assertEquals(4, view.banners.size)
        assertEquals(SessionBanner.Archived, view.banners[0])
        assertEquals(SessionBanner.Compacting, view.banners[1])
        assertEquals(SessionBanner.PendingApproval(3), view.banners[2])
        assertEquals(SessionBanner.Error("boom"), view.banners[3])
    }

    @Test
    fun decodesSessionMessageWithBlocksAndContentRev() {
        val raw = """
        {
          "id": "m1",
          "role": "assistant",
          "text": "Hello",
          "blocks": [
            {"kind": "reasoning", "text": "Thinking"},
            {"kind": "toolCall", "toolId": "t1"},
            {"kind": "text", "text": "Hello"}
          ],
          "contentRev": 9,
          "streaming": false,
          "updatedAtMs": 1735000000100
        }
        """.trimIndent()

        val msg = strictJson.decodeFromString(SessionMessage.serializer(), raw)
        assertEquals(9uL, msg.contentRev)
        assertEquals(3, msg.blocks.size)
        assertEquals(MessageBlock.Reasoning("Thinking"), msg.blocks[0])
        assertEquals(MessageBlock.ToolCall("t1"), msg.blocks[1])
        assertEquals(MessageBlock.Text("Hello"), msg.blocks[2])
    }
}
