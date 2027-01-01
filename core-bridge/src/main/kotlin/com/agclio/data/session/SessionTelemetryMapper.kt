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

internal fun SessionSnapshot.resolveActiveModelId(fallbackModelId: String = ""): String? {
    val extObj = nativeExt.asObj()
    return configOptions.firstOrNull {
        it.category.equals("model", ignoreCase = true) || it.id.equals("model", ignoreCase = true)
    }?.value?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotBlank() }
        ?: contextState.modelId?.takeIf { it.isNotBlank() }
        ?: extObj?.let { it.str("modelId") ?: it.str("model") }
        ?: messages.asReversed().firstNotNullOfOrNull { it.meta.asObj()?.get("turnUsage").asObj()?.str("model") }
        ?: fallbackModelId.takeIf { it.isNotBlank() }
}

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

private data class ScopedUsageCost(val amount: Double, val currency: String, val estimated: Boolean)

/** The only safe fallback aggregate is a complete, single-currency, same-basis observation. */
private fun completeTurnCost(turns: List<TokenUsage>): ScopedUsageCost? {
    if (turns.isEmpty()) return null
    val known = turns.map { turn ->
        val amount = turn.costUsd?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val currency = turn.costCurrency?.uppercase(java.util.Locale.ROOT)?.let {
            if (it == "RMB") "CNY" else it
        } ?: "USD"
        ScopedUsageCost(amount, currency, turn.isEstimated)
    }
    val first = known.first()
    if (known.any { it.currency != first.currency || it.estimated != first.estimated }) return null
    return first.copy(amount = known.sumOf { it.amount })
}

private fun completeEquivalentCost(turns: List<TokenUsage>, usd: Boolean): Double? {
    if (turns.isEmpty()) return null
    return turns.map { turn ->
        (if (usd) turn.equivalentApiUsd else turn.equivalentApiCny)
            ?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    }.sum()
}

internal fun SessionSnapshot.acceptedUsageProjection(): CanonicalUsageProjection? =
    canonicalMeta.usageProjection?.takeIf { receipt ->
        receipt.version == 1 && receipt.key == key && receipt.bridgeEpoch != 0L &&
            receipt.bridgeEpoch == bridgeEpoch && receipt.revision in 1L..revision &&
            receipt.runtimeId == canonicalMeta.runtimeId && receipt.observedAtMs > 0L
    }

internal fun SessionSnapshot.projectSessionUsageSummary(fallbackModelId: String = ""): SessionUsageSummary {
    val canonical = acceptedUsageProjection()
    val pricesCanonical = canonical?.pricesComplete == true
    val extObj = if (pricesCanonical) null else nativeExt.asObj()
    val extCostObj = extObj?.get("cost").asObj()
    val extCostAmount = extCostObj?.double("amount")?.takeIf { it >= 0.0 }
    val extCostCurrency = extCostObj?.str("currency")

    // Canonical usage can fully describe the session without any transcript rows.
    // Zero-valued counters on older wires are not distinguishable from missing
    // counters, so retain the existing per-turn fallbacks and materialize them only
    // when a field actually needs one.
    val turnUsages by lazy(LazyThreadSafetyMode.NONE) {
        messages.mapNotNull { msg ->
            if (msg.role.equals("assistant", ignoreCase = true)) msg.extractTurnUsage() else null
        }
    }

    // A store-issued receipt proves Rust already projected these exact
    // cumulative fields, including legitimately absent/zero values. Only old
    // bridges or an invalidated receipt need to look at transcript rows.
    val totalInput = if (canonical != null) usage.inputTokens else usage.inputTokens.takeIf { it > 0L }
        ?: turnUsages.sumOf { it.promptTokens.toLong() }
    val totalOutput = if (canonical != null) usage.outputTokens else usage.outputTokens.takeIf { it > 0L }
        ?: turnUsages.sumOf { it.outputTokens.toLong() }
    val totalReasoning = if (canonical != null) usage.reasoningTokens else usage.reasoningTokens.takeIf { it > 0L }
        ?: turnUsages.sumOf { it.reasoningTokens.toLong() }
    val totalCacheRead = if (canonical != null) usage.cachedInputTokens else usage.cachedInputTokens.takeIf { it > 0L }
        ?: turnUsages.sumOf { it.cachedTokens.toLong() }
    val totalCacheWrite = if (canonical != null) usage.cacheWriteInputTokens else usage.cacheWriteInputTokens.takeIf { it > 0L }
        ?: turnUsages.sumOf { it.cacheCreationTokens.toLong() }
    val reportedTotal = usage.totalTokens.takeIf { it > 0L }
        ?: if (canonical == null) turnUsages.sumOf { it.totalTokens.toLong() }.takeIf { it > 0L } else null

    val authoritativeCost = usage.costUsd?.takeIf { it.isFinite() && it >= 0.0 }?.let {
        ScopedUsageCost(it, usage.costCurrency ?: "USD", usage.costEstimated)
    } ?: extCostAmount?.let {
        // An explicitly named costUsd field identifies USD; a generic amount
        // from a current bridge still needs a reported currency.
        val currency = extCostCurrency ?: if (canonical == null) "USD" else null
        currency?.let { cur -> ScopedUsageCost(it, cur, false) }
    }
    // A paginated/truncated transcript cannot price the unobserved history.
    val completeTurnScope by lazy(LazyThreadSafetyMode.NONE) {
        (historyWindow?.beforeCount ?: 0) == 0 &&
            (usage.totalTokens <= 0L || turnUsages.sumOf { it.totalTokens.toLong() } == usage.totalTokens)
    }
    val cost = authoritativeCost ?: if (!pricesCanonical && completeTurnScope) completeTurnCost(turnUsages) else null
    val totalCostUsd = cost?.amount
    val equivalentUsd = usage.equivalentCostUsd?.takeIf { it.isFinite() && it >= 0.0 }
        ?: if (!pricesCanonical && completeTurnScope) completeEquivalentCost(turnUsages, usd = true) else null
    val equivalentCny = usage.equivalentCostCny?.takeIf { it.isFinite() && it >= 0.0 }
        ?: if (!pricesCanonical && completeTurnScope) completeEquivalentCost(turnUsages, usd = false) else null
    // Turn quota deltas are observed account consumption during that one turn,
    // not an authoritative cumulative session observation.
    val quotaDeltaLabel = usage.quotaDeltaLabel?.takeIf { it.isNotBlank() }

    val totalDurationMs = if (canonical != null) usage.totalDurationMs else usage.totalDurationMs.takeIf { it > 0L }
        ?: turnUsages.sumOf { it.durationMs }.takeIf { it > 0L }
        ?: messages.sumOf { msg ->
            if (msg.role.equals("assistant", ignoreCase = true)) {
                msg.meta.asObj()?.long("responseDurationMs")?.takeIf { it > 0L } ?: 0L
            } else 0L
        }
    val totalRequests = if (canonical != null) usage.totalRequests else usage.totalRequests.takeIf { it > 0 }
        ?: turnUsages.sumOf { it.requestCount }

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

    // A canonical empty model list is an actual lack of model identity,
    // not permission to manufacture a model row from the current selection.
    val modelRecords = if (canonical != null || usage.modelRecords.isNotEmpty()) {
        usage.modelRecords.map { rec ->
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
    } else {
        // A current model selection is not historical evidence for untagged requests.
        turnUsages
            .filter { !it.model.isNullOrBlank() }
            .groupBy { it.model!! }
            .map { (mid, list) ->
                val modelCost = completeTurnCost(list)
                ModelUsageRecord(
                    modelId = mid,
                    requestCount = list.sumOf { it.requestCount },
                    inputTokens = list.sumOf { it.promptTokens.toLong() }.toSafeInt(),
                    outputTokens = list.sumOf { it.outputTokens.toLong() }.toSafeInt(),
                    reasoningTokens = list.sumOf { it.reasoningTokens.toLong() }.toSafeInt(),
                    cacheReadTokens = list.sumOf { it.cachedTokens.toLong() }.toSafeInt(),
                    cacheWriteTokens = list.sumOf { it.cacheCreationTokens.toLong() }.toSafeInt(),
                    costUsd = modelCost?.amount,
                    costCurrency = modelCost?.currency,
                    costEstimated = modelCost?.estimated == true,
                )
            }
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
        costCurrency = cost?.currency,
        quotaDeltaLabel = quotaDeltaLabel,
        equivalentCostUsd = equivalentUsd,
        equivalentCostCny = equivalentCny,
        source = if (cost?.estimated == true || cost == null && (equivalentUsd != null || equivalentCny != null))
            MetricSource.ESTIMATED else MetricSource.EXACT,
        modelRecords = modelRecords,
        updatedAtMs = canonical?.observedAtMs ?: updatedAtMs,
    )
}
