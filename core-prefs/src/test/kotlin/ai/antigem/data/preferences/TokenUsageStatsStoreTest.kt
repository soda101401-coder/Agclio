package ai.antigem.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class TokenUsageStatsStoreTest {
    @Test
    fun aggregatesAcrossWeekAndMonthAndFormatsCompactTokens() {
        val buckets = listOf(
            TokenUsageBucket(
                dayKey = "2026-12-14",
                hour = 9,
                engineId = "claude",
                modelId = "claude-sonnet-4-5",
                inputTokens = 200_000L,
                outputTokens = 50_000L,
                cacheReadTokens = 800_000L,
                requestCount = 5,
                costUsd = 0.30,
            ),
            TokenUsageBucket(
                dayKey = "2026-12-16",
                hour = 20,
                engineId = "codex",
                modelId = "gpt-5.2-codex",
                inputTokens = 300_000L,
                outputTokens = 100_000L,
                cacheReadTokens = 1_200_000L,
                requestCount = 8,
                costUsd = 0.45,
            ),
        )

        val today = LocalDate.of(2026, 12, 16)
        val week = TokenUsageStatsStore.aggregatePeriod(buckets, TokenStatsPeriod.WEEK, offset = 0, today = today)
        assertEquals(7, week.slots.size)
        assertEquals(1_050_000L, week.slots[0].totalTokens) // Monday Dec 14
        assertEquals(1_600_000L, week.slots[2].totalTokens) // Wednesday Dec 16
        assertEquals(2_650_000L, week.totals.totalTokens)
        assertEquals(2, week.engineRows.size)
        assertEquals("codex", week.engineRows[0].engineId)
        assertEquals("claude", week.engineRows[1].engineId)

        val month = TokenUsageStatsStore.aggregatePeriod(buckets, TokenStatsPeriod.MONTH, offset = 0, today = today)
        assertEquals(31, month.slots.size)
        assertEquals(2_650_000L, month.totals.totalTokens)

        assertEquals("2.65" to "M", TokenUsageStatsStore.formatCompactTokens(2_650_000L))
        assertEquals("452" to "K", TokenUsageStatsStore.formatCompactTokens(452_000L))
        assertEquals("840" to "tok", TokenUsageStatsStore.formatCompactTokens(840L))
    }

}
