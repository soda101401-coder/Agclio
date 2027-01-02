package com.agclio.data.session

import com.agclio.domain.model.ContextWindowState as DomainContextWindowState
import com.agclio.domain.model.MetricSource
import com.agclio.domain.model.MetricValue
import com.agclio.domain.model.ModelUsageRecord
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.domain.model.TokenUsage
import com.agclio.domain.model.TurnUsageStats
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
private fun JsonObject.double(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private fun Long.toSafeInt(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

/**
 * Extracts standardized per-turn telemetry from Rust `SessionMessage.meta["turnUsage"]`.
 */
internal fun SessionMessage.extractTurnUsage(): TokenUsage? {
    val metaObj = meta.asObj() ?: return null
    val tu = metaObj["turnUsage"].asObj() ?: return null
    val input = tu.long("inputTokens") ?: 0L
    val output = tu.long("outputTokens") ?: 0L
    val reasoning = tu.long("reasoningTokens") ?: 0L
    val cached = tu.long("cachedTokens") ?: 0L
    val cacheWrite = tu.long("cacheCreationTokens") ?: 0L
    val total = tu.long("totalTokens") ?: (input + output + reasoning + cached + cacheWrite)
    val durationMs = tu.long("durationMs")?.takeIf { it > 0L }
        ?: metaObj.long("responseDurationMs")?.takeIf { it > 0L }
        ?: observedDurationMs?.takeIf { it > 0L }
        ?: 0L
    val costUsd = tu.double("costUsd")?.takeIf { it >= 0.0 }
    val costCurrency = tu.str("costCurrency")
    val costEstimated = tu.bool("costEstimated") == true
    val equivalentUsd = tu.double("equivalentCostUsd")?.takeIf { it >= 0.0 }
    val equivalentCny = tu.double("equivalentCostCny")?.takeIf { it >= 0.0 }
    val costDetail = tu.str("costDetail")
    val quotaDeltaLabel = tu.str("quotaDeltaLabel")
    val model = tu.str("model") ?: metaObj.str("model")
    val requestCount = tu.int("requestCount")?.coerceAtLeast(0) ?: 0
    val stepCount = tu.int("stepCount")?.takeIf { it > 0 }
    val ttft = tu.long("firstTokenLatencyMs")?.takeIf {
        it >= 0L && tu.str("firstTokenLatencySource") in setOf("native", "bridge-observed-native-dispatch")
    }
    // Old bridge receipts divided output by the entire turn including tools.
    // Only a native/verified generation-rate receipt can populate this field.
    val tps = tu.double("tokensPerSecond")?.takeIf {
        it > 0.0 && tu.str("tokensPerSecondSource") in setOf("native", "generation-duration")
    }
    val updatedAt = tu.long("updatedAtMs")?.takeIf { it > 0L } ?: updatedAtMs

    val hasAny = total > 0L || input > 0L || output > 0L || reasoning > 0L ||
        cached > 0L || cacheWrite > 0L || costUsd != null || equivalentUsd != null ||
        equivalentCny != null || !quotaDeltaLabel.isNullOrBlank() || durationMs > 0L ||
        requestCount > 0 || stepCount != null || ttft != null || tps != null
    if (!hasAny) return null

    return TokenUsage(
        promptTokens = input.toSafeInt(),
        outputTokens = output.toSafeInt(),
        cachedTokens = cached.toSafeInt(),
        cacheCreationTokens = cacheWrite.toSafeInt(),
        totalTokens = total.toSafeInt(),
        durationMs = durationMs,
        isEstimated = costEstimated,
        costUsd = costUsd,
        costCurrency = costCurrency,
        costDetail = costDetail,
        quotaDeltaLabel = quotaDeltaLabel,
        model = model,
        reasoningTokens = reasoning.toSafeInt(),
        requestCount = requestCount,
        source = if (costEstimated) MetricSource.ESTIMATED else MetricSource.EXACT,
        equivalentCostUsd = equivalentUsd,
        equivalentCostCny = equivalentCny,
        updatedAtMs = updatedAt,
        firstTokenLatencyMs = ttft,
        tokensPerSecond = tps,
        stepCount = stepCount,
    )
}

internal fun SessionMessage.extractTurnUsageStats(usage: TokenUsage?): TurnUsageStats? {
    if (usage == null) return null
    return TurnUsageStats(
        turnId = turnId ?: id,
        modelId = usage.model,
        inputTokens = usage.promptTokens,
        outputTokens = usage.outputTokens,
        reasoningTokens = usage.reasoningTokens,
        cacheReadTokens = usage.cachedTokens,
        cacheWriteTokens = usage.cacheCreationTokens,
        requestCount = usage.requestCount,
        durationMs = usage.durationMs,
        firstTokenLatencyMs = usage.firstTokenLatencyMs,
        tokensPerSecond = usage.tokensPerSecond,
        costUsd = usage.costUsd,
        costCurrency = usage.costCurrency,
        costDetail = usage.costDetail,
        quotaDeltaLabel = usage.quotaDeltaLabel,
        source = usage.source,
        equivalentCostUsd = usage.equivalentCostUsd,
        equivalentCostCny = usage.equivalentCostCny,
        updatedAtMs = usage.updatedAtMs,
        isLive = streaming,
    )
}

internal fun SessionSnapshot.resolveActiveModelId(fallbackModelId: String = ""): String? =
    configOptions.firstOrNull {
        it.category.equals("model", ignoreCase = true) || it.id.equals("model", ignoreCase = true)
    }?.value?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotBlank() }
        ?: contextState.modelId?.takeIf { it.isNotBlank() }
        ?: messages.asReversed().firstNotNullOfOrNull { it.meta.asObj()?.get("turnUsage").asObj()?.str("model") }
        ?: fallbackModelId.takeIf { it.isNotBlank() }

internal fun SessionSnapshot.projectContextWindowState(
    fallbackModelId: String = "",
    fallbackMaxTokens: Int? = null,
): DomainContextWindowState {
    val compacting = isCompacting()
    val reportedPercent = contextState.percent?.takeIf { it.isFinite() && it >= 0f }
    val resolvedModel = contextState.modelId?.takeIf { it.isNotBlank() }
        ?: resolveActiveModelId(fallbackModelId)
    val effectiveMax = when {
        contextState.maxTokens > 0L -> {
            val value = contextState.maxTokens.toSafeInt()
            if (contextState.maxTokensEstimated) MetricValue.estimated(value, updatedAtMs)
            else MetricValue.exact(value, updatedAtMs)
        }
        fallbackMaxTokens != null && fallbackMaxTokens > 0 &&
            (resolvedModel == null || resolvedModel.equals(fallbackModelId, ignoreCase = true)) ->
            MetricValue.estimated(fallbackMaxTokens, updatedAtMs)
        else -> MetricValue.unknown()
    }
    if (!compacting && contextState.usedTokens <= 0L && !effectiveMax.isKnown && reportedPercent == null) {
        return DomainContextWindowState.EMPTY
    }
    val current = if (contextState.usedTokens > 0L) {
        MetricValue.exact(contextState.usedTokens.toSafeInt(), updatedAtMs)
    } else {
        MetricValue.unknown()
    }
    val computedPercent = reportedPercent ?: run {
        val used = current.value
        val max = effectiveMax.value?.takeIf { it > 0 }
        if (used != null && max != null) ((used.toDouble() / max.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
        else null
    }
    return DomainContextWindowState(
        isCompacting = compacting,
        currentTokens = current,
        maxContextTokens = effectiveMax,
        modelId = resolvedModel,
        updatedAtMs = updatedAtMs,
        reportedUsagePercent = computedPercent,
    )
}

internal fun SessionSnapshot.acceptedUsageProjection(): CanonicalUsageProjection? =
    canonicalMeta.usageProjection?.takeIf { receipt ->
        receipt.version == 1 && receipt.key == key && receipt.bridgeEpoch != 0L &&
            receipt.bridgeEpoch == bridgeEpoch && receipt.revision in 1L..revision &&
            receipt.runtimeId == canonicalMeta.runtimeId && receipt.observedAtMs > 0L
    }

internal fun SessionSnapshot.projectSessionUsageSummary(@Suppress("UNUSED_PARAMETER") fallbackModelId: String = ""): SessionUsageSummary {
    val canonical = acceptedUsageProjection()
    val totalInput = usage.inputTokens
    val totalOutput = usage.outputTokens
    val totalReasoning = usage.reasoningTokens
    val totalCacheRead = usage.cachedInputTokens
    val totalCacheWrite = usage.cacheWriteInputTokens
    val reportedTotal = usage.totalTokens.takeIf { it > 0L }
    val totalCostUsd = usage.costUsd?.takeIf { it.isFinite() && it >= 0.0 }
    val costCurrency = if (totalCostUsd != null) usage.costCurrency ?: "USD" else null
    val equivalentUsd = usage.equivalentCostUsd?.takeIf { it.isFinite() && it >= 0.0 }
    val equivalentCny = usage.equivalentCostCny?.takeIf { it.isFinite() && it >= 0.0 }
    val quotaDeltaLabel = usage.quotaDeltaLabel?.takeIf { it.isNotBlank() }
    val totalDurationMs = usage.totalDurationMs
    val totalRequests = usage.totalRequests

    if (
        (reportedTotal ?: 0L) <= 0L &&
        totalInput <= 0L &&
        totalOutput <= 0L &&
        totalReasoning <= 0L &&
        totalCacheRead <= 0L &&
        totalCacheWrite <= 0L &&
        totalCostUsd == null &&
        equivalentUsd == null && equivalentCny == null &&
        totalDurationMs <= 0L && totalRequests <= 0 &&
        quotaDeltaLabel.isNullOrBlank()
    ) {
        return SessionUsageSummary.EMPTY
    }

    val modelRecords = usage.modelRecords.map { rec ->
        ModelUsageRecord(
            modelId = rec.modelId,
            requestCount = rec.requestCount,
            inputTokens = rec.inputTokens.toSafeInt(),
            outputTokens = rec.outputTokens.toSafeInt(),
            reasoningTokens = rec.reasoningTokens.toSafeInt(),
            cacheReadTokens = rec.cacheReadTokens.toSafeInt(),
            cacheWriteTokens = rec.cacheWriteTokens.toSafeInt(),
            costUsd = rec.costUsd,
            costCurrency = rec.costCurrency,
            costEstimated = rec.costEstimated,
        )
    }

    return SessionUsageSummary(
        conversationId = key.conversationId,
        totalInputTokens = totalInput,
        totalOutputTokens = totalOutput,
        totalReasoningTokens = totalReasoning,
        totalCacheReadTokens = totalCacheRead,
        totalCacheWriteTokens = totalCacheWrite,
        reportedTotalTokens = reportedTotal,
        totalRequests = totalRequests,
        totalDurationMs = totalDurationMs,
        totalCostUsd = totalCostUsd,
        costCurrency = costCurrency,
        quotaDeltaLabel = quotaDeltaLabel,
        equivalentCostUsd = equivalentUsd,
        equivalentCostCny = equivalentCny,
        source = if (usage.costEstimated || totalCostUsd == null && (equivalentUsd != null || equivalentCny != null))
            MetricSource.ESTIMATED else MetricSource.EXACT,
        modelRecords = modelRecords,
        updatedAtMs = canonical?.observedAtMs ?: updatedAtMs,
    )
}
