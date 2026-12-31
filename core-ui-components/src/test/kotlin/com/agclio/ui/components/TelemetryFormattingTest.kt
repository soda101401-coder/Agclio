package com.agclio.ui.components

import com.agclio.domain.model.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelemetryFormattingTest {
    @Test
    fun replyConsumptionPrefersCostThenQuotaAndMarksWalletEstimates() {
        assertEquals("\$0.1250", replyConsumptionLabel(TokenUsage(costUsd = 0.125, quotaDeltaLabel = "5h -1%")))
        assertEquals("≈¥0.0123", replyConsumptionLabel(TokenUsage(costUsd = 0.0123, costCurrency = "CNY", costDetail = "10 → 9.9877")))
        assertEquals("5h -1%", replyConsumptionLabel(TokenUsage(quotaDeltaLabel = "5h -1%")))
        assertEquals("\$0.0000", replyConsumptionLabel(TokenUsage(costUsd = 0.0)))
        assertNull(replyConsumptionLabel(TokenUsage()))
        assertNull(replyConsumptionLabel(TokenUsage(costUsd = Double.NaN)))
    }

    @Test
    fun durationPreservesExistingThresholdsAndMissingValuePolicies() {
        assertEquals("0 毫秒", formatTelemetryDuration(0))
        assertEquals("未知", formatTelemetryDuration(0, unknownNonPositive = true))
        assertEquals("未知", formatTelemetryDuration(-1, unknownNonPositive = true))
        assertEquals("999 毫秒", formatTelemetryDuration(999))
        assertEquals("1.5 秒", formatTelemetryDuration(1500))
        assertEquals("10 秒", formatTelemetryDuration(10999))
        assertEquals("1 分 1 秒", formatTelemetryDuration(61000))
    }

    @Test
    fun absentTelemetryTimeRemainsEmpty() {
        assertEquals("", formatTelemetryTime(0))
        assertEquals("", formatTelemetryTime(-1))
    }

    @Test fun turnRoundTripPreservesPricingBasisAndBothCurrencies() {
        val turn = com.agclio.domain.model.TurnUsageStats(inputTokens = 4, outputTokens = 2,
            costUsd = .12, source = com.agclio.domain.model.MetricSource.ESTIMATED,
            equivalentCostCny = .85, equivalentCostUsd = .12)
        val usage = turn.toTokenUsage()
        assertEquals(true, usage.isEstimated)
        assertEquals(6, usage.totalTokens)
        assertEquals(.12, usage.equivalentApiUsd!!, 1e-8)
        assertEquals(.85, usage.equivalentApiCny!!, 1e-8)
        assertEquals("≈\$0.1200", replyConsumptionLabel(usage))
        assertNull(TokenUsage(totalTokens = 900).reportedPromptTokens)
        assertNull(TokenUsage(totalTokens = 900).reportedOutputTokens)
    }

    @Test fun cacheRateIncludesWritesAndRejectsUnknownInput() {
        assertEquals(.5f, TokenUsage(promptTokens = 40, cachedTokens = 100, cacheCreationTokens = 60).cacheReadFraction()!!, .0001f)
        assertNull(TokenUsage(cachedTokens = 100).cacheReadFraction())
    }
}
