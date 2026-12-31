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
    @Test fun agyAccountQuotaAppearsAsTwoNativeWindowRows() {
        assertEquals(listOf(
            ObservedQuotaDelta(null, 7L, 'd', "-1.2%"),
            ObservedQuotaDelta(null, 5L, 'h', "-0.4%"),
        ), observedQuotaDeltas("Weekly Limit Remaining 7d -1.2% · Five Hour Limit Remaining 5h -0.4%"))
    }

    @Test fun quotaRowsPreserveActualPoolPeriodAndValueWithoutInventingWindow() {
        assertEquals(listOf(
            ObservedQuotaDelta(null, 5L, 'h', "-1%"),
            ObservedQuotaDelta("Spark", 7L, 'd', "-0.3%"),
            ObservedQuotaDelta("Custom pool", null, null, "+2%"),
        ), observedQuotaDeltas("5h -1% · Spark 7d -0.3% · Custom pool +2%"))
        assertEquals(emptyList<ObservedQuotaDelta>(), observedQuotaDeltas("malformed"))
        assertEquals(emptyList<ObservedQuotaDelta>(), observedQuotaDeltas(null))
    }

    @Test fun usageModelNamesResolveScopedCatalogAndNeverExposeOpaqueNativeIds() {
        val id = "MODEL_PLACEHOLDER_M533"
        val catalog = listOf(com.agclio.domain.model.AiModel(id, "Gemini Neon"))
        assertEquals("Gemini 4 Neon", telemetryModelLabel(id, catalog, com.agclio.domain.model.AgentKind.AGY, null))
        assertNull(telemetryModelLabel(id, emptyList(), com.agclio.domain.model.AgentKind.AGY, null))
        // No native name guessing from another model's current selection.
        assertNull(telemetryModelLabel(id, listOf(com.agclio.domain.model.AiModel("other", "Other")),
            com.agclio.domain.model.AgentKind.AGY, null))
        assertEquals("Gemini Neon", telemetryModelLabel(id, catalog, com.agclio.domain.model.AgentKind.AGY, "custom-acp"))
        assertEquals("gpt-native", telemetryModelLabel("gpt-native", emptyList(), com.agclio.domain.model.AgentKind.CODEX, null))
    }
    @Test fun dshCompositeIdIsNotAModelDisplayName() {
        val kind = com.agclio.domain.model.AgentKind.DSH
        val id = "deepseek-account:deepseek-flash"
        val catalog = listOf(com.agclio.domain.model.AiModel(id, "DeepSeek-V4.1-Flash"))
        assertEquals("DeepSeek-V4.1-Flash", telemetryModelLabel(id, catalog, kind, null))
        assertNull(telemetryModelLabel(id, emptyList(), kind, null))
        assertNull(telemetryModelLabel(id, listOf(com.agclio.domain.model.AiModel(id, id)), kind, null))
    }

    @Test fun sharedStatOrderKeepsMissingRowsBlankAndKnownNativeZerosVisible() {
        val raw = turnUsagePanel(
            usage = TokenUsage(promptTokens = 80, cachedTokens = 30, outputTokens = 99,
                equivalentCostCny = 0.0, equivalentCostUsd = 0.01, costUsd = 0.0),
            nativeCounters = mapOf("cachedReadTokens" to 0L, "totalTokens" to 0L),
            durationMs = 1000L,
            model = "Public model",
        )
        val rows = raw.coreRows()
        val blank = turnUsagePanel(null, emptyMap(), null, null).coreRows()
        assertEquals(rows.map { it.field }, blank.map { it.field })
        assertEquals(true, blank.all { it.value == null })
        fun value(field: UsageField) = rows.single { it.field == field }.value
        assertEquals("0 tokens", value(UsageField.CACHE_READ))
        assertEquals("0 tokens", value(UsageField.TOTAL))
        assertNull(value(UsageField.CACHE_WRITE))
        assertEquals("≈¥0.0000", value(UsageField.API_CNY))
        assertEquals("≈\$0.0100", value(UsageField.API_USD))
        assertEquals("\$0.0000", value(UsageField.ACTUAL_COST))
        // The two scopes use the same relative order and number of common rows.
        val cumulative = UsagePanelDetails(cumulative = true).coreRows()
        assertEquals(listOf(UsageField.MODEL, UsageField.DURATION, UsageField.REQUESTS, UsageField.TOTAL,
            UsageField.CACHE_READ, UsageField.CACHE_WRITE, UsageField.CACHE_HIT, UsageField.REASONING,
            UsageField.ACTUAL_COST, UsageField.API_CNY, UsageField.API_USD), rows.map { it.field })
        assertEquals(rows.map { it.field }, cumulative.map { it.field })
    }

    @Test fun legacyZeroCountsDontInventAnObservedZeroAndScopedCatalogIgnoresOtherModels() {
        val panel = turnUsagePanel(TokenUsage(totalTokens = 2), null, null, null)
        assertNull(panel.cacheRead)
        assertNull(panel.cacheWrite)
        assertNull(panel.requests)
        val kind = com.agclio.domain.model.AgentKind.OPENCODE
        assertNull(telemetryModelLabel("provider/model", emptyList(), kind, null))
        assertEquals("Public Model", telemetryModelLabel("provider/model",
            listOf(com.agclio.domain.model.AiModel("provider/model", "Public Model")), kind, null))
    }
}
