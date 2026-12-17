package ai.antigem.data.agent.codex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.*
import org.junit.Test

class CodexHistoryRefreshTest {
    private fun wire(body: String): Result<JsonElement> = Result.success(Json.parseToJsonElement(body))
    private fun publishedHistory(
        current: List<String>,
        keepVisibleHistory: Boolean,
        replacement: List<String>,
        result: CodexHistoryReload,
    ): List<String> = if (result.shouldPublish(keepVisibleHistory)) replacement else current

    @Test fun failedThreadReadKeepsVisibleHistoryAndGenuineEmptyRetryCanReplaceIt() = runBlocking {
        val published = listOf("old-message")
        val failure = readCodexHistorySnapshot("current", false) { method, _ ->
            assertEquals("thread/read", method)
            Result.failure(IllegalStateException("not connected"))
        }
        assertEquals("not connected", failure.exceptionOrNull()?.message)
        assertEquals(published, publishedHistory(published, true, emptyList(), CodexHistoryReload.NOT_APPLIED))

        val retry = readCodexHistorySnapshot("current", false) { method, _ ->
            if (method == "thread/read") wire("""{"thread":{"id":"current"}}""") else wire("""{"data":[]}""")
        }.getOrThrow()
        assertTrue(retry.turns.isEmpty())
        assertEquals(emptyList<String>(), publishedHistory(published, true, emptyList(), CodexHistoryReload.TRANSCRIPT_ONLY))
        assertFalse(CodexHistoryReload.TRANSCRIPT_ONLY.catalogUpdated)
    }

    @Test fun failedSecondPageCannotPublishAPartialOrEmptySnapshotAndRetryReadsBothPages() = runBlocking {
        var failSecondPage = true
        suspend fun read() = readCodexHistorySnapshot("current", false) { method, params ->
            assertEquals("\"current\"", params["threadId"].toString())
            if (method == "thread/read") wire("""{"thread":{"id":"current"}}""")
            else if (params["cursor"] == null) wire("""{"data":[{"id":"new"}],"nextCursor":"page-2"}""")
            else if (failSecondPage) Result.failure(IllegalStateException("history page unavailable"))
            else wire("""{"data":[{"id":"old"}],"nextCursor":null}""")
        }
        assertEquals("history page unavailable", read().exceptionOrNull()?.message)
        assertFalse(CodexHistoryReload.NOT_APPLIED.shouldPublish(keepVisibleHistory = true))
        failSecondPage = false
        assertEquals(listOf("\"new\"", "\"old\""), read().getOrThrow().turns.map { it["id"].toString() })
        assertTrue(CodexHistoryReload.TRANSCRIPT_ONLY.shouldPublish(keepVisibleHistory = true))
        assertTrue(CodexHistoryReload.TRANSCRIPT_AND_CATALOG.catalogUpdated)
    }

    @Test fun rejectsWrongThreadAndMalformedPageInsteadOfReplacingHistory() = runBlocking {
        val other = readCodexHistorySnapshot("current", false) { method, _ ->
            assertEquals("thread/read", method)
            wire("""{"thread":{"id":"another"}}""")
        }
        assertTrue(other.isFailure)
        val malformed = readCodexHistorySnapshot("current", false) { method, _ ->
            if (method == "thread/read") wire("""{"thread":{"id":"current"}}""") else wire("""{"nextCursor":null}""")
        }
        assertTrue(malformed.isFailure)
        assertTrue(CodexHistoryReload.NOT_APPLIED.shouldPublish(keepVisibleHistory = false))
    }
}
