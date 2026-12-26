package ai.antigem.data.preferences

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** Formatting and presentation of legacy hourly buckets only. No writer or collector. */
object TokenUsageStatsStore {
    /** Aggregates buckets into a DAY (24 hourly slots), WEEK (7 daily slots), or MONTH (28..31 daily slots) slice. */
    fun aggregatePeriod(
        buckets: List<TokenUsageBucket>,
        period: TokenStatsPeriod,
        offset: Int,
        today: LocalDate = LocalDate.now(),
        pricing: ModelPricingSnapshot = PublicModelPricingCatalog.snapshot.value,
    ): TokenPeriodSlice {
        val safeOffset = offset.coerceAtLeast(0)
        val startDate: LocalDate
        val endDate: LocalDate
        val slotCount: Int

        when (period) {
            TokenStatsPeriod.DAY -> {
                val target = today.minusDays(safeOffset.toLong())
                startDate = target
                endDate = target
                slotCount = 24
            }
            TokenStatsPeriod.WEEK -> {
                val thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                startDate = thisMonday.minusWeeks(safeOffset.toLong())
                endDate = startDate.plusDays(6)
                slotCount = 7
            }
            TokenStatsPeriod.MONTH -> {
                val targetMonth = YearMonth.from(today).minusMonths(safeOffset.toLong())
                startDate = targetMonth.atDay(1)
                endDate = targetMonth.atEndOfMonth()
                slotCount = targetMonth.lengthOfMonth()
            }
        }

        val startKey = startDate.toString()
        val endKey = endDate.toString()

        val slotAcc = Array(slotCount) { MutableAcc() }
        val slotByDay = if (period == TokenStatsPeriod.DAY) null else HashMap<String, Int>(slotCount)
        val totalAcc = MutableAcc()
        val ratesByEngine = HashMap<String, MutableMap<String, ModelTokenRates?>>()
        val byModel = LinkedHashMap<String, MutableBreakdown>()
        val byEngine = LinkedHashMap<String, MutableBreakdown>()

        for (b in buckets) {
            if (b.dayKey < startKey || b.dayKey > endKey) continue
            val slotIndex = if (slotByDay == null) b.hour.coerceIn(0, 23) else {
                slotByDay.getOrPut(b.dayKey) {
                    val day = runCatching { LocalDate.parse(b.dayKey) }.getOrNull() ?: return@getOrPut -1
                    if (period == TokenStatsPeriod.WEEK) {
                        (day.toEpochDay() - startDate.toEpochDay()).toInt().coerceIn(0, 6)
                    } else (day.dayOfMonth - 1).coerceIn(0, slotCount - 1)
                }
            }
            if (slotIndex < 0) continue

            val effectiveCostUsd = if (b.costUsd > 0.0) {
                b.costUsd
            } else if (b.totalTokens <= 0L || pricing.isEmpty) {
                0.0
            } else {
                val modelRates = ratesByEngine.getOrPut(b.engineId) { HashMap() }
                val rates = modelRates[b.modelId] ?: if (modelRates.containsKey(b.modelId)) null
                    else pricing.resolve(b.engineId, b.modelId).also { modelRates[b.modelId] = it }
                rates?.estimateCostUsd(b) ?: 0.0
            }

            slotAcc[slotIndex].add(b, effectiveCostUsd)
            totalAcc.add(b, effectiveCostUsd)

            val modelKey = b.modelId.trim().ifBlank { "unknown" }
            byModel.getOrPut(modelKey) {
                MutableBreakdown(
                    id = "model:$modelKey",
                    displayName = formatModelDisplayName(modelKey),
                    engineId = b.engineId,
                    modelId = modelKey,
                )
            }.add(b, effectiveCostUsd)

            val engineKey = b.engineId.trim().ifBlank { "unknown" }
            byEngine.getOrPut(engineKey) {
                MutableBreakdown(
                    id = "engine:$engineKey",
                    displayName = formatEngineDisplayName(engineKey),
                    engineId = engineKey,
                    modelId = null,
                )
            }.add(b, effectiveCostUsd)
        }

        return TokenPeriodSlice(
            period = period,
            offset = safeOffset,
            startDate = startDate,
            endDate = endDate,
            totals = totalAcc.toSlotSummary(),
            slots = slotAcc.map { it.toSlotSummary() },
            modelRows = byModel.values.map { it.toRow() }.sortedByDescending { it.totalTokens },
            engineRows = byEngine.values.map { it.toRow() }.sortedByDescending { it.totalTokens },
        )
    }

    /** Formats a token count as `(number, unit)` pair, e.g. `("2.86", "M")`, `("452", "K")`, `("840", "tok")`. */
    fun formatCompactTokens(tokens: Long): Pair<String, String> {
        val safe = tokens.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000_000L -> String.format(Locale.US, "%.2f", safe / 1_000_000_000.0) to "B"
            safe >= 1_000_000L -> String.format(Locale.US, "%.2f", safe / 1_000_000.0) to "M"
            safe >= 100_000L -> String.format(Locale.US, "%.0f", safe / 1_000.0) to "K"
            safe >= 1_000L -> String.format(Locale.US, "%.1f", safe / 1_000.0) to "K"
            else -> safe.toString() to "tok"
        }
    }

    fun formatCompactTokensString(tokens: Long): String {
        val (num, unit) = formatCompactTokens(tokens)
        return "$num $unit"
    }

    /** Formats a positive USD cost in either USD or CNY, returning `null` when zero/unknown. */
    fun formatCost(
        costUsd: Double,
        currency: CostDisplayCurrency = CostDisplayCurrency.USD,
        usdToCnyRate: Double = FxRateSnapshot.DEFAULT_USD_TO_CNY,
    ): String? {
        if (!costUsd.isFinite() || costUsd <= 0.0) return null
        val safeRate = if (usdToCnyRate.isFinite() && usdToCnyRate > 0.0) {
            usdToCnyRate
        } else {
            FxRateSnapshot.DEFAULT_USD_TO_CNY
        }
        val amount = if (currency == CostDisplayCurrency.CNY) costUsd * safeRate else costUsd
        val sym = currency.symbol
        return when {
            amount >= 0.01 -> String.format(Locale.US, "%s%.2f", sym, amount)
            amount >= 0.0001 -> String.format(Locale.US, "%s%.4f", sym, amount)
            else -> "<${sym}0.0001"
        }
    }

    /** Formats a positive USD cost for breakdown detail cells, returning `null` when zero/unknown. */
    fun formatCostUsd(costUsd: Double): String? = formatCost(costUsd, CostDisplayCurrency.USD)

    fun formatModelDisplayName(modelId: String): String {
        val trimmed = modelId.trim()
        if (trimmed.isBlank() || trimmed.equals("unknown", ignoreCase = true)) return "Unknown Model"
        return trimmed.substringAfterLast('/')
    }

    fun formatEngineDisplayName(engineId: String): String = when (engineId.lowercase(Locale.ROOT)) {
        "claude" -> "Claude Code"
        "codex" -> "Codex"
        "opencode" -> "OpenCode"
        "agy" -> "Antigravity"
        "dsh" -> "DeepSeek DSH"
        "paseo" -> "Paseo"
        else -> if (engineId.startsWith("acp:", ignoreCase = true)) {
            val provider = engineId.substringAfter(':').trim()
            if (provider.isBlank()) "ACP" else "ACP · $provider"
        } else {
            engineId
        }
    }

    private class MutableAcc {
        var input = 0L
        var output = 0L
        var reasoning = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var requests = 0
        var cost = 0.0

        fun add(b: TokenUsageBucket, effectiveCostUsd: Double) {
            input += b.inputTokens
            output += b.outputTokens
            reasoning += b.reasoningTokens
            cacheRead += b.cacheReadTokens
            cacheWrite += b.cacheWriteTokens
            requests += b.requestCount
            cost += effectiveCostUsd
        }

        fun toSlotSummary() = TokenSlotSummary(
            totalTokens = input + output + reasoning + cacheRead + cacheWrite,
            inputTokens = input,
            outputTokens = output,
            reasoningTokens = reasoning,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            requestCount = requests,
            costUsd = cost,
        )
    }

    private class MutableBreakdown(
        val id: String,
        val displayName: String,
        val engineId: String,
        val modelId: String?,
    ) {
        var input = 0L
        var output = 0L
        var reasoning = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var requests = 0
        var cost = 0.0

        fun add(b: TokenUsageBucket, effectiveCostUsd: Double) {
            input += b.inputTokens
            output += b.outputTokens
            reasoning += b.reasoningTokens
            cacheRead += b.cacheReadTokens
            cacheWrite += b.cacheWriteTokens
            requests += b.requestCount
            cost += effectiveCostUsd
        }

        fun toRow() = TokenBreakdownRow(
            id = id,
            displayName = displayName,
            engineId = engineId,
            modelId = modelId,
            inputTokens = input,
            outputTokens = output,
            reasoningTokens = reasoning,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            requestCount = requests,
            costUsd = cost,
        )
    }
}
