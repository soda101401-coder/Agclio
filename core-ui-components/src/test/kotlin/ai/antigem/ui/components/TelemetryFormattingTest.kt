package ai.antigem.ui.components

import ai.antigem.domain.model.TokenUsage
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
}
