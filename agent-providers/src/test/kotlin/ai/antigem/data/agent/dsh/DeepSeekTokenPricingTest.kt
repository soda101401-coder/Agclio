package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DeepSeekTokenPricingTest {

    private fun beijingMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
        cal.set(year, month - 1, day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    @Test
    fun peakHoursMatchBeijingWorkdayWindowsAndExcludeWeekendsAndHolidays() {
        // Tuesday 2026-12-15 10:30 CST -> Peak
        assertTrue(DeepSeekTokenPricing.isPeakHour(beijingMillis(2026, 12, 15, 10, 30)))
        // Tuesday 2026-12-15 12:00 CST -> Off-peak (lunch break)
        assertFalse(DeepSeekTokenPricing.isPeakHour(beijingMillis(2026, 12, 15, 12, 0)))
        // Tuesday 2026-12-15 14:00 CST -> Peak
        assertTrue(DeepSeekTokenPricing.isPeakHour(beijingMillis(2026, 12, 15, 14, 0)))
        // Tuesday 2026-12-15 18:00 CST -> Off-peak
        assertFalse(DeepSeekTokenPricing.isPeakHour(beijingMillis(2026, 12, 15, 18, 0)))
        // Saturday 2026-12-12 10:30 CST -> Off-peak (weekend)
        assertFalse(DeepSeekTokenPricing.isPeakHour(beijingMillis(2026, 12, 12, 10, 30)))
        // Thursday 2026-10-01 10:30 CST -> Off-peak (National Day holiday)
        assertFalse(DeepSeekTokenPricing.isPeakHour(beijingMillis(2026, 10, 1, 10, 30)))
    }

    @Test
    fun flashOffPeakAndPeakCnyCostsMatchOfficialPricing() {
        val usage = TokenUsage(
            promptTokens = 500_000,   // cache miss
            cachedTokens = 1_000_000, // cache hit
            outputTokens = 250_000,
            totalTokens = 1_750_000
        )
        // Off-peak: 1M * 0.02 + 0.5M * 1.0 + 0.25M * 4.0 = 0.02 + 0.50 + 1.00 = 1.52 CNY
        val offPeak = DeepSeekTokenPricing.estimateCost(
            modelId = "deepseek-account:deepseek-flash",
            usage = usage,
            timestampMs = beijingMillis(2026, 12, 15, 22, 0),
            currency = "CNY"
        )
        assertNotNull(offPeak)
        assertEquals(1.52, offPeak!!.cost, 1e-6)
        assertEquals("CNY", offPeak.currency)
        assertFalse(offPeak.isPeak)
        assertTrue(offPeak.detail.startsWith("谷时"))

        // Peak (2x): 3.04 CNY
        val peak = DeepSeekTokenPricing.estimateCost(
            modelId = "DeepSeek-V4.1-Flash-1214",
            usage = usage,
            timestampMs = beijingMillis(2026, 12, 15, 10, 0),
            currency = "CNY"
        )
        assertNotNull(peak)
        assertEquals(3.04, peak!!.cost, 1e-6)
        assertTrue(peak.isPeak)
        assertTrue(peak.detail.startsWith("峰时"))
    }

    @Test
    fun v4ProUsdPricingAndThirdPartyProviderFiltering() {
        val usage = TokenUsage(
            promptTokens = 1_000_000,
            cachedTokens = 1_000_000,
            outputTokens = 1_000_000,
            totalTokens = 3_000_000
        )
        // USD Off-peak V4 Pro: 0.022 + 0.66 + 1.98 = 2.662 USD
        val estimate = DeepSeekTokenPricing.estimateCost(
            modelId = "deepseek-account:deepseek-v4-pro",
            usage = usage,
            timestampMs = beijingMillis(2026, 12, 15, 23, 0),
            currency = "USD"
        )
        assertNotNull(estimate)
        assertEquals(2.662, estimate!!.cost, 1e-6)
        assertEquals("USD", estimate.currency)

        // Third-party provider should not be priced with DeepSeek official rates
        assertNull(
            DeepSeekTokenPricing.estimateCost(
                modelId = "openai:gpt-5",
                usage = usage,
                timestampMs = beijingMillis(2026, 12, 15, 23, 0),
                currency = "USD"
            )
        )
    }

    @Test
    fun unknownInputsAndUnverifiedAliasesAreNotCharged() {
        val time = beijingMillis(2026, 12, 15, 15)
        val tokens = TokenUsage(promptTokens = 100)
        assertNull(DeepSeekTokenPricing.estimateCost(null, tokens, time, "CNY"))
        assertNull(DeepSeekTokenPricing.estimateCost("other/deepseek-flash", tokens, time, "CNY"))
        assertNull(DeepSeekTokenPricing.estimateCost("deepseek-v4-pro-custom", tokens, time, "CNY"))
        assertNull(DeepSeekTokenPricing.estimateCost("deepseek-flash", tokens, time, "EUR"))
        assertNull(DeepSeekTokenPricing.estimateCost("deepseek-flash", tokens, 0L, "USD"))
        assertNull(DeepSeekTokenPricing.estimateCost("deepseek-flash", TokenUsage(), time, "USD"))
    }

    @Test
    fun holidayRatesMatchThe2027Notice() {
        assertFalse(DeepSeekTokenPricing.isPeakHour(beijingMillis(2027, 2, 12, 10)))
        assertTrue(DeepSeekTokenPricing.isPeakHour(beijingMillis(2027, 6, 10, 10)))
        assertTrue(DeepSeekTokenPricing.isPeakHour(beijingMillis(2027, 9, 16, 10)))
    }
}
