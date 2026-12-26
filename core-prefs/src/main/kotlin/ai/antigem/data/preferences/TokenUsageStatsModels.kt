package ai.antigem.data.preferences

import java.time.LocalDate

/** One hourly token-usage bucket for a specific (day, hour, engine, model) tuple. */
data class TokenUsageBucket(
    val dayKey: String, // ISO-8601 local date: yyyy-MM-dd
    val hour: Int, // 0..23
    val engineId: String, // e.g. "claude", "codex", "opencode", "agy", "dsh", "paseo", "acp:<provider>"
    val modelId: String,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val requestCount: Int = 0,
    val costUsd: Double = 0.0,
) {
    val totalTokens: Long
        get() = inputTokens + outputTokens + reasoningTokens + cacheReadTokens + cacheWriteTokens

    /** Input tokens that are billed (fresh input + cache write). */
    val billedInputTokens: Long
        get() = inputTokens + cacheWriteTokens

    /** Total input context including cache hits. */
    val allInputTokens: Long
        get() = inputTokens + cacheReadTokens + cacheWriteTokens
}

enum class TokenStatsPeriod { DAY, WEEK, MONTH }

data class TokenBreakdownRow(
    val id: String,
    val displayName: String,
    val engineId: String,
    val modelId: String?,
    val inputTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val requestCount: Int,
    val costUsd: Double,
    val native: TokenNativeMetric? = null,
) {
    val totalTokens: Long
        get() = native?.grossTotalTokens ?: if (native != null) 0 else
            inputTokens + outputTokens + reasoningTokens + cacheReadTokens + cacheWriteTokens

    val allInputTokens: Long
        get() = inputTokens + cacheReadTokens + cacheWriteTokens

    val cacheHitRatio: Float
        get() {
            val denom = inputTokens + cacheReadTokens
            if (denom <= 0L || cacheReadTokens <= 0L) return 0f
            return (cacheReadTokens.toDouble() / denom.toDouble()).toFloat().coerceIn(0f, 1f)
        }
}

data class TokenSlotSummary(
    val totalTokens: Long = 0L,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val requestCount: Int = 0,
    val costUsd: Double = 0.0,
    val native: TokenNativeMetric? = null,
) {
    val allInputTokens: Long
        get() = inputTokens + cacheReadTokens + cacheWriteTokens

    val billedInputTokens: Long
        get() = inputTokens + cacheWriteTokens

    val cacheHitRatio: Float
        get() {
            val denom = inputTokens + cacheReadTokens
            if (denom <= 0L || cacheReadTokens <= 0L) return 0f
            return (cacheReadTokens.toDouble() / denom.toDouble()).toFloat().coerceIn(0f, 1f)
        }
}

data class TokenPeriodSlice(
    val period: TokenStatsPeriod,
    val offset: Int,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val totals: TokenSlotSummary,
    val slots: List<TokenSlotSummary>,
    val modelRows: List<TokenBreakdownRow>,
    val engineRows: List<TokenBreakdownRow>,
    val slotLocalHours: List<Int>? = null,
    val previousDevice: Boolean = false,
)

data class TokenNativeCost(val currency: String, val reportedByNative: Boolean, val amount: Double, val observedReceipts: Long)

data class TokenNativeMetric(
    val observedReceipts: Long,
    val grossReportedReceipts: Long,
    val nativeRequestReportedReceipts: Long,
    val grossTotalTokens: Long?,
    val grossInputTokens: Long?,
    val grossOutputTokens: Long?,
    val uncachedInputTokens: Long?,
    val cacheReadTokens: Long?,
    val cacheWriteTokens: Long?,
    val reasoningTokens: Long?,
    val nativeRequestCount: Long?,
    val nativeCosts: List<TokenNativeCost>,
) {
    val billedInputTokens: Long?
        get() = uncachedInputTokens?.let { input -> cacheWriteTokens?.let { write ->
            if (Long.MAX_VALUE - input < write) Long.MAX_VALUE else input + write
        } }
    val cacheRatio: Float?
        get() = grossInputTokens?.let { gross -> cacheReadTokens?.takeIf { it <= gross }?.let { read ->
            if (gross == 0L) 0f else (read.toDouble() / gross).toFloat()
        } }
}
