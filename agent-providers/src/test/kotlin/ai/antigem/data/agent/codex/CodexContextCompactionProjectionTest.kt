package ai.antigem.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexContextCompactionProjectionTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun CodexTranscript.count() = buildContextWindowState().compactionCount

    @Test
    fun oldTurnCorrectionsAndHookReplacementRefreshItemCount() {
        val t = CodexTranscript("chat")
        t.loadHistory(listOf(obj("""{"id":"old","status":"completed","items":[
            {"id":"compact","type":"contextCompaction"},
            {"id":"hook:h","type":"contextCompaction"}
        ]}""")), active = false)
        assertEquals(2, t.count())
        t.apply("item/completed", obj("""{"turnId":"old","item":{"id":"compact","type":"agentMessage","text":"done"}}"""))
        assertEquals(1, t.count())
        t.apply("hook/completed", obj("""{"turnId":"old","run":{"id":"h","status":"completed"}}"""))
        assertEquals(0, t.count())
    }

    @Test
    fun historyMergeAndResetDoNotReuseCountsFromPreviousTurns() {
        val t = CodexTranscript("chat")
        t.loadHistory(listOf(obj("""{"id":"old","status":"completed","items":[{"id":"i","type":"agentMessage"}]}""")), active = false)
        assertEquals(0, t.count())
        assertTrue(t.mergeCompletedTurn(obj("""{"id":"old","status":"completed","items":[{"id":"i","type":"contextCompaction"}]}""")))
        assertEquals(1, t.count())
        t.apply("turn/started", obj("""{"turn":{"id":"live"}}"""))
        t.apply("item/started", obj("""{"turnId":"live","item":{"id":"comp","type":"contextCompaction"}}"""))
        assertEquals(2, t.count())
        t.loadHistory(listOf(obj("""{"id":"live","status":"inProgress","items":[]}""")), active = true)
        assertEquals(1, t.count())
        t.loadHistory(emptyList(), active = false)
        assertEquals(0, t.count())
        t.reset("other")
        assertEquals(0, t.count())
    }

    @Test
    fun liveLifecycleStillUsesNativeRecordsAndContextTokens() {
        val t = CodexTranscript("chat")
        t.apply("turn/started", obj("""{"turn":{"id":"live"}}"""))
        t.apply("item/started", obj("""{"turnId":"live","item":{"id":"compact","type":"contextCompaction"}}"""))
        assertEquals(1, t.count())
        assertTrue(t.buildContextWindowState().isCompacting)
        t.apply("item/completed", obj("""{"turnId":"live","item":{"id":"compact","type":"contextCompaction","completedAtMs":42}}"""))
        t.apply("thread/tokenUsage/updated", obj("""{"turnId":"live","tokenUsage":{"total":{"inputTokens":13},"last":{"inputTokens":13},"modelContextWindow":400}}"""))
        val s = t.buildContextWindowState()
        assertEquals(false, s.isCompacting)
        assertEquals(1, s.compactionCount)
        assertEquals(42L, s.lastCompaction?.timestampMs)
        assertEquals(13, s.lastCompaction?.afterTokens)
        assertEquals(13, s.currentTokens.value)
        assertEquals(400, s.maxContextTokens.value)
    }
}
