package com.agclio.ui.components

import com.agclio.core.resources.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.resolveNativeCatalogDisplayName
import com.agclio.domain.model.TokenUsage
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsMetricTile
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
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

/** The short model name used by usage pills. The details sheet uses the catalogue display name. */
fun shortModelName(model: String): String = model.substringAfterLast('/').removePrefix("claude-")

internal fun telemetryModelLabel(
    modelId: String?,
    models: List<AiModel>,
    kind: AgentKind,
    acpProvider: String?,
): String? = modelId?.takeIf { it.isNotBlank() }
    ?.let { id ->
        val label = resolveNativeCatalogDisplayName(id, models, kind, acpProvider)
        // Composite native IDs identify the provider/account plus its model.
        // Without a distinct catalogue label, leave them blank rather than guessing.
        label?.takeUnless { it == id && (':' in id || '/' in id) }
    }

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
    valueMaxLines: Int = 1,
    onClick: (() -> Unit)? = null
) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (onClick != null) Modifier.clip(RoundedCornerShape(AgclioDesign.radii.xs)).clickable(onClick = onClick)
            else Modifier
        )
        .heightIn(min = 44.dp)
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
        Box(
            modifier = Modifier.weight(1f).clipToBounds(),
            contentAlignment = Alignment.CenterEnd,
        ) {
            val valueStyle = MaterialTheme.typography.bodyMedium.copy(
                fontFeatureSettings = "tnum",
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
            )
            if (valueMaxLines > 1) {
                Text(value, style = valueStyle.copy(fontFamily = null),
                    color = MaterialTheme.colorScheme.onSurface, maxLines = valueMaxLines,
                    overflow = TextOverflow.Ellipsis)
            } else {
                DsRollingText(value, style = valueStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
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
            value = input?.let(::formatMetricTileCount) ?: "",
            detail = "tokens",
            rollingValue = true,
            modifier = Modifier.weight(1f)
        )
        DsMetricTile(
            label = stringResource(if (cumulative) R.string.reply_usage_cumulative_output else R.string.reply_usage_output),
            value = output?.let(::formatMetricTileCount) ?: "",
            detail = "tokens",
            rollingValue = true,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
internal fun TurnUsageTotals(usage: TokenUsage?, nativeCounters: Map<String, Number>?) {
    // Never fill a missing native counter from an unrelated fallback estimate.
    UsageTokenPair(
        input = if (nativeCounters != null) nativeCounters["inputTokens"]?.toLong() else usage?.reportedPromptTokens,
        output = if (nativeCounters != null) nativeCounters["outputTokens"]?.toLong() else usage?.reportedOutputTokens,
        normalized = nativeCounters == null,
    )
}

/** Uses the same detail card and row order as the cumulative scope. */
@Composable
internal fun TurnUsageDetailsBody(
    usage: TokenUsage?,
    onViewPayload: (() -> Unit)?,
    nativeCounters: Map<String, Number>? = null,
    responseDurationMs: Long? = usage?.durationMs?.takeIf { it > 0L },
    modelLabel: (String?) -> String? = { it },
    reportedModelId: String? = usage?.model,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        UsagePanelRows(
            details = turnUsagePanel(usage, nativeCounters, responseDurationMs, modelLabel(reportedModelId)),
            modelClick = reportedModelId?.takeIf { it.isNotBlank() }?.let { model ->
                { copyPlainTextToClipboard(context, "Model", model, context.getString(R.string.reply_usage_model_copied)) }
            },
        )
        if (onViewPayload != null) {
            DsButton(
                text = stringResource(R.string.token_usage_details_sheet_view_raw_payload),
                onClick = { onViewPayload() },
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Code,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
