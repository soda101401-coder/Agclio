package com.agclio.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.domain.model.TokenUsage
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsMetricBar
import com.agclio.ui.designsystem.DsStatusTone
import java.util.Locale

/** The presentation of one verified scope. Null stays blank; never infer a count from a different scope. */
internal data class UsagePanelDetails(
    val cumulative: Boolean = false,
    val model: String? = null,
    val durationMs: Long? = null,
    val requests: Int? = null,
    val total: Long? = null,
    val cacheRead: Long? = null,
    val cacheWrite: Long? = null,
    val reasoning: Long? = null,
    val cacheHit: Float? = null,
    val nativeCounting: Boolean = false,
    val firstTokenMs: Long? = null,
    val tokensPerSecond: Double? = null,
    val steps: Int? = null,
    val actualCost: Double? = null,
    val approximateActualCost: Boolean = false,
    val currency: String? = null,
    val equivalentCny: Double? = null,
    val equivalentUsd: Double? = null,
    val quota: String? = null,
    val costDetail: String? = null,
    val updatedAtMs: Long? = null,
    val messageCounts: String? = null,
    val tools: Int? = null,
)

internal fun turnUsagePanel(
    usage: TokenUsage?,
    nativeCounters: Map<String, Number>?,
    durationMs: Long?,
    model: String?,
): UsagePanelDetails {
    fun count(key: String, normalized: Int?): Long? =
        if (nativeCounters != null) nativeCounters[key]?.toLong()?.takeIf { it >= 0L }
        else normalized?.toLong()?.takeIf { it > 0L } // older normalized receipts cannot distinguish missing from zero
    val detail = usage?.costDetail?.takeIf {
        it.isNotBlank() && it != "API" && (!it.startsWith("≈¥") || usage.equivalentApiCny == null)
    }
    return UsagePanelDetails(
        model = model,
        durationMs = durationMs?.takeIf { it >= 0L },
        requests = usage?.requestCount?.takeIf { it > 0 },
        total = count("totalTokens", usage?.totalTokens),
        cacheRead = count("cachedReadTokens", usage?.cachedTokens),
        cacheWrite = count("cachedWriteTokens", usage?.cacheCreationTokens),
        reasoning = count("thoughtTokens", usage?.reasoningTokens),
        cacheHit = if (nativeCounters == null) usage?.cacheReadFraction() else null,
        nativeCounting = nativeCounters != null,
        firstTokenMs = usage?.firstTokenLatencyMs?.takeIf { it >= 0L },
        tokensPerSecond = usage?.tokensPerSecond,
        steps = usage?.stepCount?.takeIf { it > 0 },
        actualCost = usage?.costUsd?.takeIf { !usage.isEstimated },
        approximateActualCost = !usage?.costDetail.isNullOrBlank(),
        currency = usage?.costCurrency,
        equivalentCny = usage?.equivalentApiCny,
        equivalentUsd = usage?.equivalentApiUsd,
        quota = usage?.quotaDeltaLabel,
        costDetail = detail,
        updatedAtMs = usage?.updatedAtMs?.takeIf { it > 0L },
    )
}

internal enum class UsageField {
    MODEL, DURATION, REQUESTS, TOTAL, CACHE_READ, CACHE_WRITE, CACHE_HIT, REASONING,
    ACTUAL_COST, API_CNY, API_USD, FIRST_TOKEN, GENERATION_RATE, STEPS, COST_BASIS, UPDATED,
    MESSAGES, TOOLS,
}

internal data class UsagePanelRow(val field: UsageField, val label: Int, val value: String?)

private fun Long?.asTokens() = this?.takeIf { it >= 0 }?.let { String.format(Locale.US, "%,d tokens", it) }
private fun Double?.asCost(currency: String?, estimated: Boolean = false) =
    this?.takeIf { it.isFinite() && it >= 0 }?.let { (if (estimated) "≈" else "") + formatTelemetryCost(it, currency) }

/** Fixed common relative order; extra scope-specific metrics appear in the same shared card. */
internal fun UsagePanelDetails.coreRows(): List<UsagePanelRow> = listOf(
    UsagePanelRow(UsageField.MODEL, if (cumulative) R.string.chat_telemetry_current_model else R.string.token_usage_details_sheet_model, model),
    UsagePanelRow(UsageField.DURATION, if (cumulative) R.string.chat_telemetry_total_duration else R.string.reply_usage_elapsed, durationMs?.let(::formatTelemetryDuration)),
    UsagePanelRow(UsageField.REQUESTS, if (cumulative) R.string.chat_telemetry_total_requests else R.string.reply_usage_requests, requests?.toString()),
    UsagePanelRow(UsageField.TOTAL, if (nativeCounting && !cumulative) R.string.reply_usage_native_total
        else if (cumulative) R.string.chat_telemetry_total else R.string.reply_usage_turn_total, total.asTokens()),
    UsagePanelRow(UsageField.CACHE_READ, R.string.reply_usage_cache_read, cacheRead.asTokens()),
    UsagePanelRow(UsageField.CACHE_WRITE, R.string.reply_usage_cache_write, cacheWrite.asTokens()),
    UsagePanelRow(UsageField.CACHE_HIT, R.string.reply_usage_cache_share, cacheHit?.takeIf { it.isFinite() && it in 0f..1f }?.let { "${(it * 100f).toInt()}%" }),
    UsagePanelRow(UsageField.REASONING, R.string.reply_usage_reasoning, reasoning.asTokens()),
    UsagePanelRow(UsageField.ACTUAL_COST, if (cumulative) R.string.chat_telemetry_total_cost else R.string.reply_usage_cost, actualCost.asCost(currency, estimated = approximateActualCost)),
    UsagePanelRow(UsageField.API_CNY, R.string.reply_usage_api_equiv_cost_cny, equivalentCny.asCost("CNY", estimated = true)),
    UsagePanelRow(UsageField.API_USD, R.string.reply_usage_api_equiv_cost_usd, equivalentUsd.asCost("USD", estimated = true)),
)

internal fun UsagePanelDetails.scopeRows(): List<UsagePanelRow> = if (cumulative) listOf(
    UsagePanelRow(UsageField.MESSAGES, R.string.chat_telemetry_user_assistant, messageCounts),
    UsagePanelRow(UsageField.TOOLS, R.string.chat_telemetry_tool_calls, tools?.toString()),
    UsagePanelRow(UsageField.UPDATED, R.string.reply_usage_updated_at, updatedAtMs?.let(::formatTelemetryTime)),
) else listOf(
    UsagePanelRow(UsageField.FIRST_TOKEN, R.string.reply_usage_first_token, firstTokenMs?.let(::formatTelemetryDuration)),
    UsagePanelRow(UsageField.GENERATION_RATE, R.string.reply_usage_generation_rate, tokensPerSecond?.takeIf { it.isFinite() && it >= 0.0 }?.let { String.format(Locale.US, "%.1f tok/s", it) }),
    UsagePanelRow(UsageField.STEPS, R.string.reply_usage_steps, steps?.toString()),
    UsagePanelRow(UsageField.COST_BASIS, R.string.reply_usage_balance_change, costDetail),
    UsagePanelRow(UsageField.UPDATED, R.string.reply_usage_updated_at, updatedAtMs?.let(::formatTelemetryTime)),
)

@Composable
internal fun UsagePanelRows(details: UsagePanelDetails, modelClick: (() -> Unit)? = null) {
    val visibleCoreRows = details.coreRows().filter { !it.value.isNullOrBlank() }
    val quotaRows = observedQuotaDeltas(details.quota)
    val visibleScopeRows = details.scopeRows().filter { !it.value.isNullOrBlank() }
    if (visibleCoreRows.isNotEmpty() || quotaRows.isNotEmpty() || visibleScopeRows.isNotEmpty()) {
        DsGroupedCard {
            Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                visibleCoreRows.forEach { row ->
                    if (row.field == UsageField.CACHE_HIT) {
                        DsMetricBar(
                            label = stringResource(row.label),
                            value = row.value.orEmpty(),
                            fraction = details.cacheHit,
                            modifier = Modifier.heightIn(min = 44.dp).padding(vertical = AgclioDesign.spacing.xs),
                            tone = DsStatusTone.SUCCESS,
                        )
                    } else CleanStatRow(
                        label = stringResource(row.label),
                        value = row.value.orEmpty(),
                        labelMaxLines = 2,
                        valueMaxLines = if (row.field == UsageField.MODEL) 2 else 1,
                        onClick = modelClick.takeIf { row.field == UsageField.MODEL },
                    )
                }
                if (quotaRows.isNotEmpty()) {
                    ObservedQuotaDeltaRows(details.quota)
                }
                visibleScopeRows.forEach { row ->
                    CleanStatRow(stringResource(row.label), row.value.orEmpty(), labelMaxLines = 2)
                }
            }
        }
    }
    if (details.nativeCounting) {
        Text(
            text = stringResource(R.string.reply_usage_native_counting),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
