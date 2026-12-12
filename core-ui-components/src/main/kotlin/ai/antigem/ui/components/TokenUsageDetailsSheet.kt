package ai.antigem.ui.components

import ai.antigem.core.resources.R
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.TokenUsage
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import java.util.Locale

@Composable
internal fun ReplyUsageLink(
    message: ChatMessage,
    usage: TokenUsage?,
    onViewPayload: (() -> Unit)?,
    onOpenReplyTelemetry: ((ChatMessage) -> Unit)? = null
) {
    val nativeCounters = message.nativeReportedTokens
    val responseDurationMs = message.replyDurationMs
    if (nativeCounters == null && usage == null && responseDurationMs == null) return
    var showDetails by remember(message.id) { mutableStateOf(false) }
    val duration = responseDurationMs?.let { formatTelemetryDuration(it) }.orEmpty()
    val tint = DsRoundedIcons.foreground().copy(alpha = 0.84f)
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.reply_usage_title),
                onClick = {
                    if (onOpenReplyTelemetry != null) {
                        onOpenReplyTelemetry(message)
                    } else {
                        showDetails = true
                    }
                }
            )
            .sizeIn(minWidth = AgclioDesign.sizes.touchTarget, minHeight = AgclioDesign.sizes.touchTarget)
            .padding(horizontal = AgclioDesign.spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = DsRoundedIcons.Usage,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(DsRoundedIcons.messageSize)
        )
        DsRollingText(
            text = duration.ifBlank { stringResource(R.string.reply_usage_short) },
            color = tint,
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Icon(
            imageVector = DsRoundedIcons.Right,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(14.dp)
        )
    }
    if (showDetails && onOpenReplyTelemetry == null) {
        TokenUsageDetailsSheet(
            usage = usage,
            onViewPayload = onViewPayload,
            onDismiss = { showDetails = false },
            stepCount = usage?.stepCount ?: 0,
            nativeCounters = nativeCounters,
            responseDurationMs = responseDurationMs
        )
    }
}

/** Prefer reported monetary cost; otherwise show only an observed quota delta. */
internal fun replyConsumptionLabel(usage: TokenUsage?): String? =
    replyCostLabel(usage) ?: usage?.quotaDeltaLabel?.takeIf(String::isNotBlank)

private fun replyCostLabel(usage: TokenUsage?): String? {
    val cost = usage?.costUsd?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    val prefix = if (usage.costDetail.isNullOrBlank()) "" else "≈"
    return prefix + formatTelemetryCost(cost, usage.costCurrency)
}

/** The model name as the usage pill shows it (short); the sheet shows the full id. */
fun shortModelName(model: String): String = model.substringAfterLast('/').removePrefix("claude-")

private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)

internal fun formatMetricTileCount(n: Long): String =
    if (n >= 1_000_000L) formatTelemetryTokens(n) else String.format(Locale.US, "%,d", n)

internal fun formatTelemetryCost(amount: Double, currency: String?): String = when (currency?.uppercase(Locale.US)) {
    "CNY", "RMB" -> String.format(Locale.US, "¥%.4f", amount)
    null, "", "USD" -> String.format(Locale.US, "$%.4f", amount)
    else -> String.format(Locale.US, "%.4f %s", amount, currency.uppercase(Locale.US))
}

@Composable
internal fun CleanStatRow(
    label: String,
    value: String,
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
            maxLines = 1,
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
private fun RollingMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
) {
    DsCard(
        modifier = modifier,
        containerColor = dsGroupedCanvasColor(),
        borderColor = Color.Transparent,
        cornerRadius = AgclioDesign.radii.md,
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
        flat = true,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            DsRollingText(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ReplyConsumptionRows(usage: TokenUsage?) {
    if (usage == null) return
    replyConsumptionLabel(usage)?.let { value ->
        val label = if (replyCostLabel(usage) != null) R.string.reply_usage_cost else R.string.reply_usage_quota_consumption
        CleanStatRow(stringResource(label), value)
    }
    usage.costDetail?.takeIf(String::isNotBlank)?.let { detail ->
        CleanStatRow(stringResource(R.string.reply_usage_balance_change), detail)
    }
}

/**
 * Reusable single-turn statistics body shared by both standalone [TokenUsageDetailsSheet]
 * and the unified [ChatTelemetryContent] turn tab.
 */
@Composable
internal fun TurnUsageDetailsBody(
    usage: TokenUsage?,
    onViewPayload: (() -> Unit)?,
    onDismiss: () -> Unit,
    stepCount: Int = 0,
    nativeCounters: Map<String, out Number>? = null,
    responseDurationMs: Long? = usage?.durationMs?.takeIf { it > 0L }
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        if (nativeCounters != null) {
            val inputVal = nativeCounters["inputTokens"]?.let { formatMetricTileCount(it.toLong()) } ?: "—"
            val outputVal = nativeCounters["outputTokens"]?.let { formatMetricTileCount(it.toLong()) } ?: "—"
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                RollingMetricTile(
                    label = stringResource(R.string.reply_usage_input),
                    value = inputVal,
                    detail = "tokens",
                    modifier = Modifier.weight(1f)
                )
                RollingMetricTile(
                    label = stringResource(R.string.reply_usage_output),
                    value = outputVal,
                    detail = "tokens",
                    modifier = Modifier.weight(1f)
                )
            }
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
                    responseDurationMs?.takeIf { it > 0L }?.let { ms ->
                        CleanStatRow(stringResource(R.string.reply_usage_elapsed), formatTelemetryDuration(ms))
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                RollingMetricTile(
                    label = stringResource(R.string.reply_usage_input),
                    value = formatMetricTileCount(usage.promptTokens.toLong()),
                    detail = "tokens",
                    modifier = Modifier.weight(1f)
                )
                RollingMetricTile(
                    label = stringResource(R.string.reply_usage_output),
                    value = formatMetricTileCount(usage.outputTokens.toLong()),
                    detail = "tokens",
                    modifier = Modifier.weight(1f)
                )
            }

            if (usage.cachedTokens > 0) {
                val denom = usage.promptTokens.toLong() + usage.cachedTokens.toLong()
                val fraction = if (denom > 0L) (usage.cachedTokens.toDouble() / denom.toDouble()).toFloat().coerceIn(0f, 1f) else null
                val pctLabel = fraction?.let { "${(it * 100f).toInt()}%" } ?: grouped(usage.cachedTokens)
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.md)) {
                        DsMetricBar(
                            label = stringResource(R.string.reply_usage_cache_share),
                            value = pctLabel,
                            fraction = fraction,
                            tone = DsStatusTone.SUCCESS
                        )
                    }
                }
            }

            val hasTimingGroup = !usage.model.isNullOrBlank() ||
                (responseDurationMs != null && responseDurationMs > 0L) ||
                (usage.firstTokenLatencyMs?.let { it > 0L } == true) ||
                (usage.tokensPerSecond?.let { it > 0.0 } == true)
            val hasCacheGroup = usage.reasoningTokens > 0 || usage.cachedTokens > 0 || usage.cacheCreationTokens > 0
            val hasMetaGroup = stepCount > 0 || usage.requestCount > 0 ||
                replyConsumptionLabel(usage) != null ||
                !usage.costDetail.isNullOrBlank() ||
                usage.updatedAtMs > 0L

            if (hasTimingGroup || hasCacheGroup || hasMetaGroup) {
                DsGroupedCard {
                    Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                        usage.model?.takeIf { it.isNotBlank() }?.let { model ->
                            CleanStatRow(
                                label = stringResource(R.string.token_usage_details_sheet_model),
                                value = model.substringAfter('/').takeIf { model.contains('/') } ?: model,
                                onClick = {
                                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                        .setPrimaryClip(ClipData.newPlainText("Model", model))
                                    AppToastHelper.showToast(context.getString(R.string.reply_usage_model_copied), ChatToastType.SUCCESS)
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
                onClick = { onDismiss(); onViewPayload() },
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Code,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * Clean grouped key-value sheet for one reply's turn execution statistics.
 * Standalone wrapper used when no session telemetry context is provided.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TokenUsageDetailsSheet(
    usage: TokenUsage?,
    onViewPayload: (() -> Unit)?,
    onDismiss: () -> Unit,
    stepCount: Int = 0,
    nativeCounters: Map<String, out Number>? = null,
    responseDurationMs: Long? = usage?.durationMs?.takeIf { it > 0L }
) {
    val effectiveSource = usage?.let {
        if (it.isEstimated && it.source == MetricSource.EXACT) MetricSource.ESTIMATED else it.source
    } ?: MetricSource.EXACT

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true, imePadding = false) {
        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState, enabled = scrollState.maxValue > 0)
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.reply_usage_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (nativeCounters == null && effectiveSource != MetricSource.EXACT) {
                    MetricSourceBadge(effectiveSource)
                }
            }

            TurnUsageDetailsBody(
                usage = usage,
                onViewPayload = onViewPayload,
                onDismiss = onDismiss,
                stepCount = stepCount,
                nativeCounters = nativeCounters,
                responseDurationMs = responseDurationMs
            )
        }
    }
}
