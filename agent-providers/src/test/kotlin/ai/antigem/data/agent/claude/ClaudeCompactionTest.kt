package ai.antigem.data.agent.claude

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeCompactionTest {
    @Test
    fun nativeSummaryReplacesTheObservedBoundaryInBothLiveAndHistory() {
        val boundary = Json.parseToJsonElement(
            """{"type":"system","subtype":"compact_boundary","uuid":"boundary"}"""
        ).jsonObject
        val summary = Json.parseToJsonElement(
            """{"type":"user","uuid":"summary","isCompactSummary":true,"message":{"content":"Previous work summary"}}"""
        ).jsonObject

        for (live in listOf(true, false)) {
            val transcript = ClaudeTranscript()
            if (live) transcript.applyLive(boundary) else transcript.applyHistory(boundary)
            val notice = transcript.toChatMessages().single()
            assertTrue(notice.structuredBlocks.single() is StructuredBlock.CompactionEvent)

            if (live) transcript.applyLive(summary) else transcript.applyHistory(summary)
            val message = transcript.toChatMessages().single()
            assertEquals(notice.id, message.id)
            assertEquals(MessageRole.SUMMARY, message.role)
            assertEquals("Previous work summary", message.contextSummary)
        }
    }
}
