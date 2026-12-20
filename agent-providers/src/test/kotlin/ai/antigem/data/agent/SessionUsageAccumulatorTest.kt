package ai.antigem.data.agent

import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.MetricSource
import org.junit.Assert.*
import org.junit.Test

class SessionUsageAccumulatorTest {
    @Test
    fun addsPerModelTotalsAndKeepsNativeCumulativeOverrideSeparate() {
        val usage = SessionUsageAccumulator(5)
        usage.add("model-a", 10, 20, 3, 4, 5, 1, 7, 0.5, 10)
        usage.add("model-a", 5, 6, 1, 2, 3, 2, 8, null, 8)
        usage.add("model-b", 1, 2, 3, 4, 5, 1, 9, null)
        val compactions = listOf(ContextCompactionRecord(11))
        val before = usage.summary("chat", compactions)
        assertEquals(16L, before.totalInputTokens)
        assertEquals(28L, before.totalOutputTokens)
        assertEquals(7L, before.totalReasoningTokens)
        assertEquals(10L, before.totalCacheReadTokens)
        assertEquals(13L, before.totalCacheWriteTokens)
        assertEquals(4, before.totalRequests)
        assertEquals(24L, before.totalDurationMs)
        assertEquals(0.5, before.totalCostUsd!!, 0.0)
        assertEquals(10L, before.updatedAtMs)
        assertEquals(MetricSource.EXACT, before.source)
        assertEquals(listOf("model-a", "model-b"), before.modelRecords.map { it.modelId })
        assertEquals(15, before.modelRecords.first().inputTokens)
        assertEquals(3, before.modelRecords.first().requestCount)
        assertEquals(compactions, before.compactionRecords)
        usage.preferLargerTotals(1, 1, 1, 1, 1)
        assertEquals(before, usage.summary("chat", compactions))
        usage.preferLargerTotals(100, 20, 10, 30, 40)
        val after = usage.summary("chat", compactions)
        assertEquals(200L, after.totalTokens)
        assertEquals(before.modelRecords, after.modelRecords)
        assertEquals(before.totalRequests, after.totalRequests)
        assertEquals(before.totalCostUsd, after.totalCostUsd)
    }

    @Test
    fun preservesCostOnlyAndUnknownSourceSemantics() {
        val usage = SessionUsageAccumulator()
        usage.add("model", 0, 0, 0, 0, 0, 0, 0, 1.0)
        assertEquals(MetricSource.UNKNOWN, usage.summary("chat", emptyList()).source)
        assertEquals(MetricSource.EXACT, usage.summary("chat", emptyList(), costOnlyIsData = true).source)
        usage.add("model", 1, 0, 0, 0, 0, 1, 0, null, modelCostUsd = -0.25)
        val result = usage.summary("chat", emptyList())
        assertEquals(1.0, result.totalCostUsd!!, 0.0)
        assertEquals(0.75, result.modelRecords.single().costUsd!!, 0.0)
        assertNull(SessionUsageAccumulator().summary("empty", emptyList()).totalCostUsd)
    }

    @Test
    fun preferLargerTotalsWithFallbackModelDistributesRemainderAcrossMultiModelSession() {
        val usage = SessionUsageAccumulator(5)
        usage.add("gpt-5.2-codex", 100, 50, 0, 0, 0, 1, 10, null, 5)
        usage.add("gpt-5.3-codex", 200, 80, 0, 0, 0, 1, 10, null, 6)
        usage.preferLargerTotals(500, 200, 0, 0, 0, fallbackModelId = "gpt-5.3-codex")
        val summary = usage.summary("chat", emptyList())
        assertEquals(500L, summary.totalInputTokens)
        assertEquals(500, summary.modelRecords.sumOf { it.inputTokens })
        assertEquals(200, summary.modelRecords.sumOf { it.outputTokens })
        assertEquals(400, summary.modelRecords.first { it.modelId == "gpt-5.3-codex" }.inputTokens)
    }
}
