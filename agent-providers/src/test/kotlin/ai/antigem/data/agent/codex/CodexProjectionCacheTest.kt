package ai.antigem.data.agent.codex

import ai.antigem.domain.model.MessageRole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexProjectionCacheTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun replies(transcript: CodexTranscript, awaiting: Set<String> = emptySet()) =
        transcript.toChatMessages("chat", awaiting, null).filter { it.role == MessageRole.ASSISTANT }

    @Test
    fun completedTurnReusedAcrossLiveDeltaAndInvalidatedByLateUpdate() {
        val transcript = CodexTranscript("chat")
        transcript.loadHistory(listOf(
            obj("""{"id":"old","status":"completed","startedAt":1,"completedAt":2,"items":[{"id":"a","type":"agentMessage","text":"Old reply"}]}"""),
            obj("""{"id":"live","status":"inProgress","startedAt":3,"items":[{"id":"b","type":"agentMessage","text":"Live"}]}""")
        ), true)
        val first = replies(transcript)
        transcript.apply("item/agentMessage/delta", obj("""{"turnId":"live","itemId":"b","delta":" delta"}"""))
        val second = replies(transcript)
        assertSame(first[0], second[0])
        assertEquals("Live delta", second[1].content)
        transcript.apply("item/completed", obj("""{"turnId":"old","item":{"id":"a","type":"agentMessage","text":"Edited"}}"""))
        val third = replies(transcript)
        assertNotSame(first[0], third[0])
        assertEquals("Edited", third[0].content)
    }

    @Test
    fun pendingApprovalAndHistoryReloadCannotReuseCompletedProjection() {
        val transcript = CodexTranscript("chat")
        val turn = obj("""{"id":"old","status":"completed","startedAt":1,"items":[{"id":"tool","type":"commandExecution","command":"echo test","status":"completed"}]}""")
        transcript.loadHistory(listOf(turn), false)
        val first = replies(transcript).single()
        assertEquals("SUCCESS", first.toolCalls.single().status)
        val approval = replies(transcript, setOf("tool")).single()
        assertEquals("PENDING_APPROVAL", approval.toolCalls.single().status)
        val finished = replies(transcript).single()
        assertEquals("SUCCESS", finished.toolCalls.single().status)
        transcript.loadHistory(listOf(turn), false)
        assertNotSame(finished, replies(transcript).single())
    }

    @Test
    fun fallbackModelChangeAndConversationSwitchInvalidateProjection() {
        val transcript = CodexTranscript("chat")
        transcript.loadHistory(listOf(obj("""{"id":"old","status":"completed","items":[{"id":"a","type":"agentMessage","text":"Reply"}]}""")), false)
        transcript.model = "first"
        assertEquals("first", replies(transcript).single().modelId)
        transcript.model = "second"
        assertEquals("second", replies(transcript).single().modelId)
        assertEquals("other", transcript.toChatMessages("other", emptySet(), null).single().conversationId)
    }
}
