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

    @Test
    fun nativePostCompactionEstimateUpdatesContextWithoutAnotherRequest() {
        val t = CodexTranscript("chat")
        t.apply("turn/started", obj("""{"turn":{"id":"previous"}}"""))
        t.apply("thread/tokenUsage/updated", obj("""{"turnId":"previous","tokenUsage":{
            "total":{"inputTokens":1000,"totalTokens":1050},"last":{"inputTokens":1000,"totalTokens":1050},
            "modelContextWindow":2000}}"""))
        t.apply("turn/completed", obj("""{"turn":{"id":"previous","status":"completed"}}"""))
        t.apply("turn/started", obj("""{"turn":{"id":"compact-turn"}}"""))
        t.apply("item/started", obj("""{"turnId":"compact-turn","item":{"id":"compact","type":"contextCompaction"}}"""))
        val billed = obj("""{"inputTokens":1100,"totalTokens":1160}""")
        t.apply("thread/tokenUsage/updated", obj("""{"turnId":"compact-turn","tokenUsage":{
            "total":$billed,"last":{"inputTokens":100,"totalTokens":110},"modelContextWindow":2000}}"""))
        t.apply("thread/tokenUsage/updated", obj("""{"turnId":"compact-turn","tokenUsage":{
            "total":$billed,"last":{"inputTokens":0,"cachedInputTokens":0,"cacheWriteInputTokens":0,
            "outputTokens":0,"reasoningOutputTokens":0,"totalTokens":80},"modelContextWindow":2000}}"""))
        assertEquals(80, t.buildContextWindowState().currentTokens.value)
        assertEquals(1, t.turns.getValue("compact-turn").requestCount)
        assertEquals(billed, t.sessionTotalUsage)
        t.apply("item/completed", obj("""{"turnId":"compact-turn","item":{"id":"compact","type":"contextCompaction"}}"""))
        t.apply("turn/completed", obj("""{"turn":{"id":"compact-turn","status":"completed"}}"""))
        val state = t.buildContextWindowState()
        assertEquals(80, state.currentTokens.value)
        assertEquals(1000, state.lastCompaction?.beforeTokens)
        assertEquals(80, state.lastCompaction?.afterTokens)
        assertEquals(false, state.isCompacting)
    }
}
