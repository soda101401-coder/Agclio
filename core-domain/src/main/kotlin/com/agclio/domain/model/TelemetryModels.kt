package com.agclio.domain.model

import kotlinx.serialization.Serializable

/**
 * Provenance / reliability of a reported telemetry value.
 */
@Serializable
enum class MetricSource {
    EXACT,
    ESTIMATED,
    LAST_KNOWN,
    UNKNOWN
}

/**
 * Wrapper distinguishing exact, estimated, last-known, and unknown numeric metrics with update timestamp.
 */
@Serializable
data class MetricValue<T>(
    val value: T? = null,
    val source: MetricSource = if (value == null) MetricSource.UNKNOWN else MetricSource.EXACT,
    val updatedAtMs: Long = 0L
) {
    val isKnown: Boolean get() = value != null && source != MetricSource.UNKNOWN

    companion object {
        fun <T> exact(value: T, updatedAtMs: Long = System.currentTimeMillis()): MetricValue<T> =
            MetricValue(value = value, source = MetricSource.EXACT, updatedAtMs = updatedAtMs)

        fun <T> estimated(value: T, updatedAtMs: Long = System.currentTimeMillis()): MetricValue<T> =
            MetricValue(value = value, source = MetricSource.ESTIMATED, updatedAtMs = updatedAtMs)

        fun <T> lastKnown(value: T, updatedAtMs: Long = System.currentTimeMillis()): MetricValue<T> =
            MetricValue(value = value, source = MetricSource.LAST_KNOWN, updatedAtMs = updatedAtMs)

        fun <T> unknown(): MetricValue<T> = MetricValue(value = null, source = MetricSource.UNKNOWN, updatedAtMs = 0L)
    }
}

@Serializable
data class ContextTokenGroup(
    val name: String,
    val tokens: Int,
    val category: String = ""
)

@Serializable
data class ContextCompactionRecord(
    val timestampMs: Long,
    val beforeTokens: Int? = null,
    val afterTokens: Int? = null,
    val summary: String = ""
)

/**
 * Scope 1: Current Context Window occupancy & compaction state.
 * Independent from cumulative turn/session token totals.
 */
@Serializable
data class ContextWindowState(
    val currentTokens: MetricValue<Int> = MetricValue.unknown(),
    val maxContextTokens: MetricValue<Int> = MetricValue.unknown(),
    val autoCompactionThresholdTokens: MetricValue<Int> = MetricValue.unknown(),
    val isCompacting: Boolean = false,
    val compactionCount: Int = 0,
    val lastCompaction: ContextCompactionRecord? = null,
    val tokenGroups: List<ContextTokenGroup> = emptyList(),
    val modelId: String? = null,
    val updatedAtMs: Long = 0L,
    val reportedUsagePercent: Float? = null,
) {
    val remainingTokens: Int?
        get() {
            val used = currentTokens.value ?: return null
            val max = maxContextTokens.value?.takeIf { it > 0 } ?: return null
            return (max - used).coerceAtLeast(0)
        }

    val usageFraction: Float?
        get() {
            val used = currentTokens.value
            val max = maxContextTokens.value?.takeIf { it > 0 }
            if (used != null && max != null) {
                return (used.toFloat() / max.toFloat()).coerceIn(0f, 1f)
            }
            return reportedUsagePercent?.takeIf { it.isFinite() && it >= 0f }?.let { (it / 100f).coerceIn(0f, 1f) }
        }

    val hasAnyData: Boolean
        get() = currentTokens.isKnown || maxContextTokens.isKnown ||
            (reportedUsagePercent?.let { it.isFinite() && it >= 0f } == true) ||
            isCompacting || compactionCount > 0 || tokenGroups.isNotEmpty()

    companion object {
        val EMPTY = ContextWindowState()
    }
}

/**
 * Single model invocation usage (one LLM request within an agent turn).
 */
@Serializable
data class ModelRequestUsage(
    val requestId: String = "",
    val modelId: String? = null,
    /** Non-cached input tokens (uncached prompt). */
    val inputTokens: Int = 0,
    /** Total output tokens (excluding or including reasoning depending on provider; see [reasoningTokens]). */
    val outputTokens: Int = 0,
    /** Reasoning / thinking output tokens reported separately when available. */
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    /** Total context tokens seen by this request (input + cacheRead + cacheWrite when non-overlapping). */
    val contextTokens: Int = 0,
    val durationMs: Long = 0L,
    val costUsd: Double? = null,
    val timestampMs: Long = 0L,
    val source: MetricSource = MetricSource.EXACT
)

/**
 * Scope 2: Single Agent Turn usage (aggregated across all model requests in this turn).
 */
@Serializable
data class TurnUsageStats(
    val turnId: String = "",
    val modelId: String? = null,
    /** Uncached input tokens across this turn's requests. */
    val inputTokens: Int = 0,
    /** Visible/total output tokens across this turn's requests (excluding reasoning if separated, or total if combined). */
    val outputTokens: Int = 0,
    /** Reasoning / thinking tokens when reported by provider. */
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val requestCount: Int = 0,
    val durationMs: Long = 0L,
    val firstTokenLatencyMs: Long? = null,
    val tokensPerSecond: Double? = null,
    val costUsd: Double? = null,
    val costCurrency: String? = null,
    val costDetail: String? = null,
    val quotaDeltaLabel: String? = null,
    val source: MetricSource = MetricSource.EXACT,
    val updatedAtMs: Long = 0L,
    val isLive: Boolean = false,
    val requests: List<ModelRequestUsage> = emptyList(),
    val equivalentCostUsd: Double? = null,
    val equivalentCostCny: Double? = null,
) {
    /** Total prompt-side tokens processed (uncached input + cache read + cache write). */
    val totalInputSideTokens: Int
        get() = inputTokens + cacheReadTokens + cacheWriteTokens

    /** Cache reads / normalized prompt-side tokens, including cache creation (a miss). */
    val cacheHitFraction: Float?
        get() = normalizedCacheHit(inputTokens.toLong(), cacheReadTokens.toLong(), cacheWriteTokens.toLong())

    val totalTokens: Int
        get() = inputTokens + outputTokens + reasoningTokens + cacheReadTokens + cacheWriteTokens
}

@Serializable
data class ModelUsageRecord(
    val modelId: String,
    val requestCount: Int = 0,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val costUsd: Double? = null,
    val costCurrency: String? = null,
    val costEstimated: Boolean = false,
)

/** Legacy normalized wire counts cannot distinguish an absent input/cache counter from zero.
 * Do not turn a partial cache receipt into a fabricated 100% hit rate. */
fun normalizedCacheHit(input: Long, read: Long, write: Long): Float? {
    if (input <= 0L || read <= 0L) return null
    return (read.toDouble() / (input.toDouble() + read.toDouble() + write.coerceAtLeast(0L).toDouble()))
        .toFloat().coerceIn(0f, 1f)
}

/** Raw provider-reported counts whose scope or cache overlap is not guaranteed. */
data class ReportedTokenUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null
)

/**
 * Scope 3: Cumulative Session usage across all turns in the conversation.
 */
@Serializable
data class SessionUsageSummary(
    val conversationId: String = "",
    val totalInputTokens: Long = 0L,
    val totalOutputTokens: Long = 0L,
    val totalReasoningTokens: Long = 0L,
    val totalCacheReadTokens: Long = 0L,
    val totalCacheWriteTokens: Long = 0L,
    val reportedTotalTokens: Long? = null,
    val totalRequests: Int = 0,
    val totalDurationMs: Long = 0L,
    val totalCostUsd: Double? = null,
    val costCurrency: String? = null,
    val quotaDeltaLabel: String? = null,
    val source: MetricSource = MetricSource.UNKNOWN,
    val modelRecords: List<ModelUsageRecord> = emptyList(),
    val compactionRecords: List<ContextCompactionRecord> = emptyList(),
    val updatedAtMs: Long = 0L,
    val equivalentCostUsd: Double? = null,
    val equivalentCostCny: Double? = null,
) {
    val totalTokens: Long
        get() = reportedTotalTokens?.takeIf { it > 0L }
            ?: (totalInputTokens + totalOutputTokens + totalReasoningTokens + totalCacheReadTokens + totalCacheWriteTokens)
    val reportedInputTokens: Long? get() = totalInputTokens.takeIf { it > 0L }
    val reportedOutputTokens: Long? get() = totalOutputTokens.takeIf { it > 0L }

    val cacheHitFraction: Float?
        get() = normalizedCacheHit(totalInputTokens, totalCacheReadTokens, totalCacheWriteTokens)

    val equivalentApiUsd: Double? get() = equivalentCostUsd ?: totalCostUsd?.takeIf {
        source == MetricSource.ESTIMATED && (costCurrency.isNullOrBlank() || costCurrency.equals("USD", true))
    }
    val equivalentApiCny: Double? get() = equivalentCostCny ?: totalCostUsd?.takeIf {
        source == MetricSource.ESTIMATED && (costCurrency.equals("CNY", true) || costCurrency.equals("RMB", true))
    }

    val hasAnyData: Boolean
        get() = totalTokens > 0L || totalRequests > 0 || totalDurationMs > 0L || totalCostUsd != null || equivalentApiUsd != null ||
            equivalentApiCny != null || !quotaDeltaLabel.isNullOrBlank()

    companion object {
        val EMPTY = SessionUsageSummary()
    }
}
