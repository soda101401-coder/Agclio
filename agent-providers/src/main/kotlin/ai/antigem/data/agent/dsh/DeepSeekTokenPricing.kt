package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.TokenUsage
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Official DeepSeek API token-based cost estimator (peak / off-peak, CNY & USD).
 *
 * Pricing source: https://api-docs.deepseek.com/quick_start/pricing/
 * - Peak hours: Monday–Friday, 09:00–12:00 and 14:00–18:00 Beijing Time (UTC+8),
 *   excluding Chinese statutory public holidays.
 * - Off-peak hours (50% off): all other times, including weekends and Chinese public holidays.
 * - Server-side search/fetch calls are no longer billed separately (since 2026-11-18 12:00 UTC+8);
 *   their returned content is billed as model tokens.
 */
object DeepSeekTokenPricing {

    data class PerMillionRates(
        val cacheHit: Double,
        val cacheMiss: Double,
        val output: Double
    ) {
        internal val displayRates = listOf(cacheHit, cacheMiss, output).joinToString("/") { formatRate(it) }
    }

    data class ModelPricing(
        val canonicalId: String,
        val cnyOffPeak: PerMillionRates,
        val cnyPeak: PerMillionRates,
        val usdOffPeak: PerMillionRates,
        val usdPeak: PerMillionRates
    )

    data class TurnCostEstimate(
        val cost: Double,
        val currency: String,
        val isPeak: Boolean,
        val modelCanonicalId: String,
        val detail: String
    )

    private val BEIJING_TIME_ZONE: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private val FLASH_PRICING = ModelPricing(
        canonicalId = "deepseek-flash",
        cnyOffPeak = PerMillionRates(cacheHit = 0.02, cacheMiss = 1.0, output = 4.0),
        cnyPeak = PerMillionRates(cacheHit = 0.04, cacheMiss = 2.0, output = 8.0),
        usdOffPeak = PerMillionRates(cacheHit = 0.003, cacheMiss = 0.15, output = 0.60),
        usdPeak = PerMillionRates(cacheHit = 0.006, cacheMiss = 0.30, output = 1.20)
    )

    private val V4_PRO_PRICING = ModelPricing(
        canonicalId = "deepseek-v4-pro",
        cnyOffPeak = PerMillionRates(cacheHit = 0.15, cacheMiss = 4.5, output = 13.5),
        cnyPeak = PerMillionRates(cacheHit = 0.30, cacheMiss = 9.0, output = 27.0),
        usdOffPeak = PerMillionRates(cacheHit = 0.022, cacheMiss = 0.66, output = 1.98),
        usdPeak = PerMillionRates(cacheHit = 0.044, cacheMiss = 1.32, output = 3.96)
    )

    // Statutory Chinese public holidays (YYYY-MM-DD in Asia/Shanghai) billed at off-peak rates all day.
    private val CHINA_PUBLIC_HOLIDAYS: Set<String> = setOf(
        // 2026
        "2026-01-01", "2026-01-02", "2026-01-03",
        "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18",
        "2026-02-19", "2026-02-20", "2026-02-21", "2026-02-22", "2026-02-23",
        "2026-04-04", "2026-04-05", "2026-04-06",
        "2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05",
        "2026-06-19", "2026-06-20", "2026-06-21",
        "2026-09-25", "2026-09-26", "2026-09-27",
        "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04",
        "2026-10-05", "2026-10-06", "2026-10-07",
        // 2027: State Council notice 国办发明电〔2026〕10号, 2026-11-05
        "2027-01-01", "2027-01-02", "2027-01-03",
        "2027-02-05", "2027-02-06", "2027-02-07", "2027-02-08",
        "2027-02-09", "2027-02-10", "2027-02-11", "2027-02-12", "2027-02-13",
        "2027-04-03", "2027-04-04", "2027-04-05",
        "2027-05-01", "2027-05-02", "2027-05-03", "2027-05-04", "2027-05-05",
        "2027-06-09",
        "2027-09-15",
        "2027-10-01", "2027-10-02", "2027-10-03", "2027-10-04",
        "2027-10-05", "2027-10-06", "2027-10-07"
    )

    /**
     * Resolves an official DeepSeek model pricing entry from a raw DSH model ID
     * (e.g. `"deepseek-account:deepseek-flash"`, `"deepseek:deepseek-v4-pro"`, `"DeepSeek-V4.1-Flash-1214"`).
     * Returns `null` for third-party providers or unknown models.
     */
    fun resolveModelPricing(rawModelId: String?): ModelPricing? {
        val trimmed = rawModelId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = trimmed.lowercase(Locale.US)
        val modelPart = if (':' in lower) {
            val provider = lower.substringBefore(':')
            if (provider != "deepseek-account" && provider != "deepseek") return null
            lower.substringAfter(':')
        } else {
            lower
        }
        return when (modelPart) {
            "deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp",
            "deepseek-v4.1-flash", "deepseek-v4.1-flash-1214" -> FLASH_PRICING
            "deepseek-v4-pro", "deepseek-v4-pro-0813" -> V4_PRO_PRICING
            else -> null
        }
    }

    /**
     * Returns `true` if [timestampMs] falls in DeepSeek official peak hours:
     * Monday–Friday, 09:00–12:00 or 14:00–18:00 Beijing Time (Asia/Shanghai),
     * excluding Chinese statutory public holidays.
     */
    fun isPeakHour(timestampMs: Long): Boolean =
        isPeakHour(timestampMs, Locale.getDefault(Locale.Category.FORMAT))

    private fun isPeakHour(timestampMs: Long, calendarLocale: Locale): Boolean {
        val cal = Calendar.getInstance(BEIJING_TIME_ZONE, calendarLocale).apply {
            timeInMillis = timestampMs
        }
        val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
        if (dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY) return false
        val dateKey = String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
        if (dateKey in CHINA_PUBLIC_HOLIDAYS) return false
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return (hour in 9..11) || (hour in 14..17)
    }

    /**
     * Estimates per-turn cost from official DeepSeek peak/off-peak rates and reported token counts.
     * Returns `null` if the model is not an official DeepSeek priced model or has no billable tokens.
     */
    fun estimateCost(
        modelId: String?,
        usage: TokenUsage,
        timestampMs: Long,
        currency: String,
        language: String = "zh",
        calendarLocale: Locale = Locale.getDefault(Locale.Category.FORMAT)
    ): TurnCostEstimate? {
        val pricing = resolveModelPricing(modelId) ?: return null
        // 2026-08-17 00:00 Beijing: official peak rates begin; holidays known through 2027.
        if (timestampMs !in 1_786_896_000_000L until 1_830_268_800_000L) return null
        if (usage.promptTokens < 0 || usage.cachedTokens < 0 || usage.cacheCreationTokens < 0 ||
            usage.outputTokens < 0 || usage.reasoningTokens < 0 || usage.totalTokens < 0
        ) return null
        val cacheHit = usage.cachedTokens.toLong()
        val cacheMiss = usage.promptTokens.toLong() + usage.cacheCreationTokens.toLong()
        val rawOutput = usage.outputTokens.toLong()
        val reasoning = usage.reasoningTokens.toLong()
        val combined = cacheHit + cacheMiss + rawOutput
        // Avoid counting the same reasoning twice. Add only a separately attested amount.
        val billableOutput = if (reasoning > 0L && usage.totalTokens.toLong() == combined + reasoning) {
            rawOutput + reasoning
        } else rawOutput
        if (cacheHit == 0L && cacheMiss == 0L && billableOutput == 0L) return null

        val peak = isPeakHour(timestampMs, calendarLocale)
        val normalizedCurrency = when (currency.trim().uppercase(Locale.US)) {
            "USD" -> "USD"
            "RMB", "CNY" -> "CNY"
            else -> return null
        }
        val rates = when {
            normalizedCurrency == "USD" && peak -> pricing.usdPeak
            normalizedCurrency == "USD" -> pricing.usdOffPeak
            peak -> pricing.cnyPeak
            else -> pricing.cnyOffPeak
        }
        val cost = (
            cacheHit * rates.cacheHit +
                cacheMiss * rates.cacheMiss +
                billableOutput * rates.output
            ) / 1_000_000.0
        if (!cost.isFinite() || cost < 0.0) return null

        val period = if (language == "zh") {
            if (peak) "峰时估算" else "谷时估算"
        } else if (peak) "Peak estimate" else "Off-peak estimate"
        val labels = if (language == "zh") "命中/未命中/输出" else "hit/miss/out"
        val detail = "$period · $normalizedCurrency/1M · $labels ${rates.displayRates}"
        return TurnCostEstimate(
            cost = cost,
            currency = normalizedCurrency,
            isPeak = peak,
            modelCanonicalId = pricing.canonicalId,
            detail = detail
        )
    }

    private fun formatRate(rate: Double): String {
        val formatted = String.format(Locale.US, "%.3f", rate)
            .trimEnd('0')
            .trimEnd('.')
        return formatted
    }
}
