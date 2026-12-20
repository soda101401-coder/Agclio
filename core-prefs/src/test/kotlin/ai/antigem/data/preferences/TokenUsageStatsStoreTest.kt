package ai.antigem.data.preferences

import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.SessionUsageSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class TokenUsageStatsStoreTest {

    @Test
    fun recordsPositiveDeltasWithoutDoubleCounting() {
        val state = TokenUsageLedgerState("test-salt")
        val t1 = LocalDate.of(2026, 12, 16).atTime(10, 15).toInstant(ZoneOffset.UTC).toEpochMilli()
        val t2 = LocalDate.of(2026, 12, 16).atTime(11, 30).toInstant(ZoneOffset.UTC).toEpochMilli()

        val turn1 = SessionUsageSummary(
            conversationId = "conv-1",
            totalInputTokens = 1_000L,
            totalOutputTokens = 200L,
            totalReasoningTokens = 50L,
            totalCacheReadTokens = 4_000L,
            totalCacheWriteTokens = 100L,
            totalRequests = 1,
            totalCostUsd = 0.05,
            modelRecords = listOf(
                ModelUsageRecord(
                    modelId = "claude-sonnet-4-5",
                    requestCount = 1,
                    inputTokens = 1_000,
                    outputTokens = 200,
                    reasoningTokens = 50,
                    cacheReadTokens = 4_000,
                    cacheWriteTokens = 100,
                    costUsd = 0.05,
                )
            ),
            source = MetricSource.EXACT,
            updatedAtMs = t1,
        )

        assertTrue(state.record("claude", "profile-a", turn1, t1, t1, nowMs = t1, zoneId = ZoneOffset.UTC))
        // Replaying the exact same snapshot must be a no-op
        assertFalse(state.record("claude", "profile-a", turn1, t1, t1, nowMs = t2, zoneId = ZoneOffset.UTC))

        val turn2 = turn1.copy(
            totalInputTokens = 1_600L,
            totalOutputTokens = 500L,
            totalReasoningTokens = 100L,
            totalCacheReadTokens = 7_000L,
            totalCacheWriteTokens = 100L,
            totalRequests = 2,
            totalCostUsd = 0.09,
            modelRecords = listOf(
                ModelUsageRecord(
                    modelId = "claude-sonnet-4-5",
                    requestCount = 2,
                    inputTokens = 1_600,
                    outputTokens = 500,
                    reasoningTokens = 100,
                    cacheReadTokens = 7_000,
                    cacheWriteTokens = 100,
                    costUsd = 0.09,
                )
            ),
            updatedAtMs = t2,
        )
        assertTrue(state.record("claude", "profile-a", turn2, t1, t1, nowMs = t2, zoneId = ZoneOffset.UTC))

        val daySlice = TokenUsageStatsStore.aggregatePeriod(
            buckets = state.snapshotBuckets(),
            period = TokenStatsPeriod.DAY,
            offset = 0,
            today = LocalDate.of(2026, 12, 16),
        )

        assertEquals(24, daySlice.slots.size)
        assertEquals(5_350L, daySlice.slots[10].totalTokens)
        assertEquals(3_950L, daySlice.slots[11].totalTokens)
        assertEquals(9_300L, daySlice.totals.totalTokens)
        assertEquals(2, daySlice.totals.requestCount)
        assertEquals(0.09, daySlice.totals.costUsd, 1e-6)
        assertEquals(1, daySlice.modelRows.size)
        assertEquals("claude-sonnet-4-5", daySlice.modelRows.first().modelId)
    }

    @Test
    fun oldHistoryIsABaselineAndNeverBilledToTheOpenHour() {
        val state = TokenUsageLedgerState("test-salt")
        val t = LocalDate.of(2026, 12, 16).atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        val old = SessionUsageSummary(
            conversationId = "private-session-id",
            totalInputTokens = 900,
            totalRequests = 4,
            source = MetricSource.EXACT,
            updatedAtMs = t - 1,
        )
        assertTrue(state.record("codex", "profile-a", old, t - 5_000, t, t, ZoneOffset.UTC))
        assertTrue(state.snapshotBuckets().isEmpty())
        val checkpoints = state.snapshotCheckpoints()
        assertEquals(1, checkpoints.size)
        assertTrue(checkpoints.keys.single().matches(Regex("[0-9a-f]{64}")))
        assertFalse(checkpoints.keys.single().contains(old.conversationId))
        val t1 = t + 12 * 60_000
        val newest = old.copy(totalInputTokens = 950, totalRequests = 5, updatedAtMs = t1)
        assertTrue(state.record("codex", "profile-a", newest, t - 5_000, t, t + 90 * 60_000, ZoneOffset.UTC))
        assertEquals(50L, state.snapshotBuckets().single().inputTokens)
        assertEquals(10, state.snapshotBuckets().single().hour)
    }

    @Test
    fun identicalSessionIdsInDifferentAccountScopesDoNotShareCheckpoints() {
        val state = TokenUsageLedgerState("test-salt")
        val t = LocalDate.of(2026, 12, 16).atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        val usage = SessionUsageSummary(
            conversationId = "same-id",
            totalInputTokens = 15,
            totalRequests = 1,
            source = MetricSource.EXACT,
            updatedAtMs = t,
        )
        assertTrue(state.record("codex", "account-a", usage, t, t, t, ZoneOffset.UTC))
        assertTrue(state.record("codex", "account-b", usage, t, t, t, ZoneOffset.UTC))
        assertFalse(state.record("codex", "account-a", usage, t, t, t, ZoneOffset.UTC))
        assertEquals(2, state.snapshotCheckpoints().size)
        assertEquals(30L, state.snapshotBuckets().single().inputTokens)
    }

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

    @Test
    fun attributesUnattributedRemainderToKnownModelInsteadOfUnknown() {
        val state = TokenUsageLedgerState("salt")
        val t0 = 1_797_400_000_000L
        val summary = SessionUsageSummary(
            conversationId = "c-rem",
            totalInputTokens = 1_500L,
            totalOutputTokens = 500L,
            totalRequests = 1,
            source = MetricSource.EXACT,
            modelRecords = listOf(
                ModelUsageRecord(modelId = "claude-opus-4-6", inputTokens = 1_000, outputTokens = 300, requestCount = 1),
                ModelUsageRecord(modelId = "unknown", inputTokens = 200, outputTokens = 100, requestCount = 0),
            ),
            updatedAtMs = t0 + 1_000L,
        )
        assertTrue(state.record("claude", "acct", summary, t0, t0 - 1_000L, nowMs = t0 + 2_000L))
        val buckets = state.snapshotBuckets()
        assertEquals(1, buckets.size)
        assertEquals("claude-opus-4-6", buckets.single().modelId)
        assertEquals(1_500L, buckets.single().inputTokens)
        assertEquals(500L, buckets.single().outputTokens)
    }
}
