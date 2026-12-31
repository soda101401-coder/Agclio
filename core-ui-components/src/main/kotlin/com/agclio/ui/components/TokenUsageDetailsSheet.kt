package com.agclio.ui.components

import com.agclio.core.resources.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.resolveNativeCatalogDisplayName
import com.agclio.domain.model.TokenUsage
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsMetricBar
import com.agclio.ui.designsystem.DsMetricTile
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import java.util.Locale

/** Prefer reported monetary cost; otherwise show only an observed quota delta. */
internal fun replyConsumptionLabel(usage: TokenUsage?): String? =
    replyCostLabel(usage) ?: usage?.equivalentApiUsd?.let { "≈" + formatTelemetryCost(it, "USD") }
        ?: usage?.equivalentApiCny?.let { "≈" + formatTelemetryCost(it, "CNY") }
        ?: usage?.quotaDeltaLabel?.takeIf(String::isNotBlank)

private fun replyCostLabel(usage: TokenUsage?): String? {
    val cost = usage?.costUsd?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    val prefix = if (usage.isEstimated || !usage.costDetail.isNullOrBlank()) "≈" else ""
    return prefix + formatTelemetryCost(cost, usage.costCurrency)
}

/** The model name as the usage pill shows it (short); the sheet shows the full id. */
fun shortModelName(model: String): String = model.substringAfterLast('/').removePrefix("claude-")

internal fun telemetryModelLabel(
    modelId: String?,
    models: List<AiModel>,
    kind: AgentKind,
    acpProvider: String?,
): String? = modelId?.takeIf { it.isNotBlank() }
    ?.let { resolveNativeCatalogDisplayName(it, models, kind, acpProvider) }

private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)

internal fun formatMetricTileCount(n: Long): String =
    if (n >= 1_000_000L) formatTelemetryTokens(n) else String.format(Locale.US, "%,d", n)

fun formatTelemetryCost(amount: Double, currency: String?): String = when (currency?.uppercase(Locale.US)) {
    "CNY", "RMB" -> String.format(Locale.US, "¥%.4f", amount)
    null, "", "USD" -> String.format(Locale.US, "$%.4f", amount)
    else -> String.format(Locale.US, "%.4f %s", amount, currency.uppercase(Locale.US))
}

@Composable
internal fun CleanStatRow(
    label: String,
    value: String,
    labelMaxLines: Int = 1,
    onClick: (() -> Unit)? = null
) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (onClick != null) Modifier.clip(RoundedCornerShape(AgclioDesign.radii.xs)).clickable(onClick = onClick)
            else Modifier
        )
        .padding(vertical = AgclioDesign.spacing.sm)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = labelMaxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        DsRollingText(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFeatureSettings = "tnum",
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ReplyConsumptionRows(usage: TokenUsage?) {
    if (usage == null) return
    if (!usage.isEstimated) replyCostLabel(usage)?.let { costValue ->
        CleanStatRow(stringResource(R.string.reply_usage_cost), costValue)
    }
    EquivalentApiCostRows(usage.equivalentApiCny, usage.equivalentApiUsd)
    ObservedQuotaDeltaRows(usage.quotaDeltaLabel)
    usage.costDetail?.takeIf(String::isNotBlank)?.let { detail ->
        if (detail != "API" && (!detail.startsWith("≈¥") || usage.equivalentApiCny == null)) {
            CleanStatRow(stringResource(R.string.reply_usage_balance_change), detail)
        }
    }
}

/** Two currencies of the same Rust pricing projection; no local conversion or assumed FX. */
@Composable
internal fun EquivalentApiCostRows(cny: Double?, usd: Double?) {
    cny?.takeIf { it.isFinite() && it >= 0.0 }?.let {
        CleanStatRow(stringResource(R.string.reply_usage_api_equiv_cost_cny), "≈" + formatTelemetryCost(it, "CNY"))
    }
    usd?.takeIf { it.isFinite() && it >= 0.0 }?.let {
        CleanStatRow(stringResource(R.string.reply_usage_api_equiv_cost_usd), "≈" + formatTelemetryCost(it, "USD"))
    }
}

internal fun TokenUsage.cacheReadFraction(): Float? =
    com.agclio.domain.model.normalizedCacheHit(promptTokens.toLong(), cachedTokens.toLong(), cacheCreationTokens.toLong())

@Composable
internal fun UsageTokenPair(input: Long?, output: Long?, cumulative: Boolean = false, normalized: Boolean = true) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        DsMetricTile(
            label = stringResource(when {
                cumulative && normalized -> R.string.reply_usage_cumulative_uncached_input
                cumulative -> R.string.reply_usage_cumulative_input
                normalized -> R.string.reply_usage_uncached_input
                else -> R.string.reply_usage_input
            }),
            value = input?.let(::formatMetricTileCount) ?: "—",
            detail = "tokens",
            rollingValue = true,
            modifier = Modifier.weight(1f)
        )
        DsMetricTile(
            label = stringResource(if (cumulative) R.string.reply_usage_cumulative_output else R.string.reply_usage_output),
            value = output?.let(::formatMetricTileCount) ?: "—",
            detail = "tokens",
            rollingValue = true,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
internal fun TurnUsageTotals(usage: TokenUsage?, nativeCounters: Map<String, out Number>?) {
    if (nativeCounters == null && usage == null) return
    // Never fill a missing native counter from an unrelated fallback estimate.
    UsageTokenPair(
        input = if (nativeCounters != null) nativeCounters["inputTokens"]?.toLong() else usage?.reportedPromptTokens,
        output = if (nativeCounters != null) nativeCounters["outputTokens"]?.toLong() else usage?.reportedOutputTokens,
        normalized = nativeCounters == null,
    )
}

/**
 * Reusable single-turn statistics body used by the unified [ChatTelemetryContent] turn tab.
 */
@Composable
internal fun TurnUsageDetailsBody(
    usage: TokenUsage?,
    onViewPayload: (() -> Unit)?,
    onDismiss: () -> Unit,
    stepCount: Int = 0,
    nativeCounters: Map<String, out Number>? = null,
    responseDurationMs: Long? = usage?.durationMs?.takeIf { it > 0L },
    modelLabel: (String?) -> String? = { it },
    reportedModelId: String? = usage?.model,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        if (nativeCounters != null) {
            DsGroupedCard {
                Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                    listOf(
                        "cachedReadTokens" to stringResource(R.string.reply_usage_cache_read),
                        "cachedWriteTokens" to stringResource(R.string.reply_usage_cache_write),
                        "thoughtTokens" to stringResource(R.string.reply_usage_reasoning),
                        "totalTokens" to stringResource(R.string.reply_usage_native_total)
                    ).forEach { (key, label) ->
                        val raw = nativeCounters[key]
                        if (raw != null) {
                            CleanStatRow(label, String.format(Locale.US, "%,d", raw.toLong()) + " tokens")
                        }
                    }
                    reportedModelId?.takeIf { it.isNotBlank() }?.let { model ->
                        CleanStatRow(stringResource(R.string.token_usage_details_sheet_model),
                            modelLabel(model) ?: stringResource(R.string.chat_telemetry_unknown))
                    }
                    responseDurationMs?.takeIf { it > 0L }?.let { ms ->
                        CleanStatRow(stringResource(R.string.reply_usage_elapsed), formatTelemetryDuration(ms))
                    }
                    usage?.firstTokenLatencyMs?.takeIf { it > 0L }?.let {
                        CleanStatRow(stringResource(R.string.reply_usage_first_token), formatTelemetryDuration(it))
                    }
                    usage?.tokensPerSecond?.takeIf { it.isFinite() && it > 0.0 }?.let {
                        CleanStatRow(stringResource(R.string.reply_usage_generation_rate), String.format(Locale.US, "%.1f tok/s", it))
                    }
                    if (stepCount > 0) CleanStatRow(stringResource(R.string.reply_usage_steps), stepCount.toString())
                    usage?.requestCount?.takeIf { it > 0 }?.let {
                        CleanStatRow(stringResource(R.string.reply_usage_requests), it.toString())
                    }
                    ReplyConsumptionRows(usage)
                }
            }
            Text(
                text = stringResource(R.string.reply_usage_native_counting),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else if (usage != null) {
            usage.cacheReadFraction()?.let { fraction ->
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.md)) {
                        DsMetricBar(
                            label = stringResource(R.string.reply_usage_cache_share),
                            value = "${(fraction * 100f).toInt()}%",
                            fraction = fraction,
                            tone = DsStatusTone.SUCCESS
                        )
                    }
                }
            }

            val hasTimingGroup = !reportedModelId.isNullOrBlank() ||
                (responseDurationMs != null && responseDurationMs > 0L) ||
                (usage.firstTokenLatencyMs?.let { it > 0L } == true) ||
                (usage.tokensPerSecond?.let { it > 0.0 } == true)
            val hasCacheGroup = usage.reasoningTokens > 0 || usage.cachedTokens > 0 || usage.cacheCreationTokens > 0
            val hasMetaGroup = stepCount > 0 || usage.requestCount > 0 || usage.totalTokens > 0 ||
                replyConsumptionLabel(usage) != null ||
                !usage.costDetail.isNullOrBlank() ||
                usage.updatedAtMs > 0L

            if (hasTimingGroup || hasCacheGroup || hasMetaGroup) {
                DsGroupedCard {
                    Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                        reportedModelId?.takeIf { it.isNotBlank() }?.let { model ->
                            CleanStatRow(
                                label = stringResource(R.string.token_usage_details_sheet_model),
                                value = modelLabel(model) ?: stringResource(R.string.chat_telemetry_unknown),
                                onClick = {
                                    copyPlainTextToClipboard(context, "Model", model, context.getString(R.string.reply_usage_model_copied))
                                }
                            )
                            if (model.contains('/')) {
                                CleanStatRow(label = stringResource(R.string.reply_usage_provider_label), value = model.substringBefore('/'))
                            }
                        }
                        responseDurationMs?.takeIf { it > 0L }?.let { ms ->
                            CleanStatRow(label = stringResource(R.string.reply_usage_elapsed), value = formatTelemetryDuration(ms))
                        }
                        usage.firstTokenLatencyMs?.takeIf { it > 0 }?.let { ttft ->
                            CleanStatRow(label = stringResource(R.string.reply_usage_first_token), value = formatTelemetryDuration(ttft))
                        }
                        usage.tokensPerSecond?.takeIf { it > 0.0 }?.let { tps ->
                            CleanStatRow(label = stringResource(R.string.reply_usage_generation_rate), value = String.format(Locale.US, "%.1f tok/s", tps))
                        }

                        if (hasTimingGroup && hasCacheGroup) {
                            DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))
                        }
                        if (usage.reasoningTokens > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_reasoning), value = "${grouped(usage.reasoningTokens)} tokens")
                        }
                        if (usage.cachedTokens > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_cache_read), value = "${grouped(usage.cachedTokens)} tokens")
                        }
                        if (usage.cacheCreationTokens > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_cache_write), value = "${grouped(usage.cacheCreationTokens)} tokens")
                        }

                        if ((hasTimingGroup || hasCacheGroup) && hasMetaGroup) {
                            DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))
                        }
                        if (stepCount > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_steps), value = stepCount.toString())
                        }
                        if (usage.requestCount > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_requests), value = usage.requestCount.toString())
                        }
                        if (usage.totalTokens > 0) {
                            CleanStatRow(stringResource(R.string.reply_usage_turn_total), "${grouped(usage.totalTokens)} tokens")
                        }
                        ReplyConsumptionRows(usage)
                        val updatedStr = formatTelemetryTime(usage.updatedAtMs)
                        if (updatedStr.isNotEmpty()) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_updated_at), value = updatedStr)
                        }
                    }
                }
            }
        } else if (responseDurationMs != null && responseDurationMs > 0L) {
            DsGroupedCard {
                Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                    CleanStatRow(stringResource(R.string.reply_usage_elapsed), formatTelemetryDuration(responseDurationMs))
                }
            }
        }

        if (onViewPayload != null) {
            DsButton(
                text = stringResource(R.string.token_usage_details_sheet_view_raw_payload),
                onClick = { onViewPayload() },
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Code,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
