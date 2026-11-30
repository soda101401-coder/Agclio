package ai.antigem.ui.components

import ai.antigem.core.resources.R
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsMetricTile
import ai.antigem.ui.designsystem.DsStatusTone
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ReplyUsageLink(
    message: ChatMessage,
    usage: TokenUsage,
    @Suppress("UNUSED_PARAMETER") agent: AgentKind?,
    @Suppress("UNUSED_PARAMETER") displayModel: String?,
    onViewPayload: (() -> Unit)?
) {
    var showDetails by remember(message.id) { mutableStateOf(false) }
    val duration = remember(usage.durationMs) {
        if (usage.durationMs > 0L) durationText(usage.durationMs) else ""
    }
    Text(
        text = duration.ifBlank { stringResource(R.string.reply_usage_short) },
        modifier = Modifier
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.reply_usage_title),
                onClick = { showDetails = true }
            )
            .sizeIn(minWidth = AntiGemDesign.sizes.touchTarget, minHeight = AntiGemDesign.sizes.touchTarget)
            .wrapContentSize(Alignment.CenterEnd)
            .padding(horizontal = AntiGemDesign.spacing.xs),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = AntiGemDesign.typography.rowSubtitle
    )
    if (showDetails) {
        TokenUsageDetailsSheet(
            usage = usage,
            onViewPayload = onViewPayload,
            onDismiss = { showDetails = false },
            stepCount = usage.stepCount ?: 0
        )
    }
}

/** Raw counters are intentionally displayed independently of normalized legacy totals. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NativeReportedUsageLink(message: ChatMessage, onViewPayload: (() -> Unit)?) {
    val counters = message.nativeReportedTokens ?: return
    var show by remember(message.id) { mutableStateOf(false) }
    Text(text = stringResource(R.string.reply_usage_short),
        modifier = Modifier.clickable(role = Role.Button, onClick = { show = true })
            .sizeIn(minWidth = AntiGemDesign.sizes.touchTarget, minHeight = AntiGemDesign.sizes.touchTarget)
            .wrapContentSize(Alignment.CenterEnd).padding(horizontal = AntiGemDesign.spacing.xs),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = AntiGemDesign.typography.rowSubtitle)
    if (show) DsBottomSheet(onDismiss = { show = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = AntiGemDesign.spacing.xl)
            .padding(bottom = AntiGemDesign.spacing.xxl), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
            Text("AGY 原生回合统计", style = MaterialTheme.typography.titleMedium)
            Text("以下为本次 prompt 返回的原生口径；缓存与思考可能已计入其他字段，不重复相加。不是上下文占用或订阅额度。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsGroupedCard {
                Column(Modifier.padding(AntiGemDesign.spacing.md)) {
                    listOf("inputTokens" to "输入", "outputTokens" to "输出", "cachedReadTokens" to "缓存读取",
                        "cachedWriteTokens" to "缓存写入", "thoughtTokens" to "思考", "totalTokens" to "原生总量").forEach { (key, label) ->
                        CleanStatRow(label, counters[key]?.let { String.format(Locale.US, "%,d", it) + " tokens" } ?: "未知")
                    }
                    CleanStatRow("独立模型请求数", "未知")
                }
            }
            onViewPayload?.let { DsButton(text = "查看原生返回", onClick = it, kind = DsButtonKind.SECONDARY) }
        }
    }
}

/** The model name as the usage pill shows it (short); the sheet shows the full id. */
fun shortModelName(model: String): String = model.substringAfterLast('/').removePrefix("claude-")

private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)

private fun durationText(ms: Long): String = when {
    ms < 1000 -> "$ms 毫秒"
    ms < 60_000 -> {
        val sec = ms / 1000.0
        if (sec >= 10.0) "${sec.toInt()} 秒" else String.format(Locale.US, "%.1f 秒", sec)
    }
    else -> "${ms / 60_000} 分 ${(ms % 60_000) / 1000} 秒"
}

private fun formatUpdatedAt(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))
}

@Composable
private fun CleanStatRow(
    label: String,
    value: String,
    onClick: (() -> Unit)? = null
) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (onClick != null) Modifier.clip(RoundedCornerShape(AntiGemDesign.radii.xs)).clickable(onClick = onClick)
            else Modifier
        )
        .padding(vertical = AntiGemDesign.spacing.sm)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Clean grouped key-value sheet for one reply's turn execution statistics (Plan B detail view).
 * Minimal developer-tool hierarchy: left muted label, right aligned monospace value, no decorative icons/cards.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TokenUsageDetailsSheet(
    usage: TokenUsage,
    onViewPayload: (() -> Unit)?,
    onDismiss: () -> Unit,
    stepCount: Int = 0
) {
    val context = LocalContext.current
    val effectiveSource = if (usage.isEstimated && usage.source == MetricSource.EXACT) {
        MetricSource.ESTIMATED
    } else {
        usage.source
    }

    DsBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AntiGemDesign.spacing.xl)
                .padding(bottom = AntiGemDesign.spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.reply_usage_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (effectiveSource != MetricSource.EXACT) {
                    MetricSourceBadge(effectiveSource)
                }
            }

            // Summary metric tiles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                DsMetricTile(
                    label = stringResource(R.string.reply_usage_input),
                    value = grouped(usage.promptTokens),
                    detail = "tokens",
                    modifier = Modifier.weight(1f)
                )
                DsMetricTile(
                    label = stringResource(R.string.reply_usage_output),
                    value = grouped(usage.outputTokens),
                    detail = "tokens",
                    modifier = Modifier.weight(1f)
                )
            }

            if (usage.cachedTokens > 0) {
                val denom = usage.promptTokens + usage.cachedTokens
                val fraction = if (denom > 0) (usage.cachedTokens.toFloat() / denom.toFloat()).coerceIn(0f, 1f) else null
                val pctLabel = fraction?.let { "${(it * 100f).toInt()}%" } ?: grouped(usage.cachedTokens)
                DsGroupedCard {
                    Column(Modifier.padding(AntiGemDesign.spacing.md)) {
                        DsMetricBar(
                            label = stringResource(R.string.reply_usage_cache_share),
                            value = pctLabel,
                            fraction = fraction,
                            tone = DsStatusTone.SUCCESS
                        )
                    }
                }
            }

            // Group 1: Model & Timing
            DsGroupedCard {
                Column(Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.xs)) {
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
                    if (usage.durationMs > 0) {
                        CleanStatRow(label = stringResource(R.string.reply_usage_elapsed), value = durationText(usage.durationMs))
                    }
                    usage.firstTokenLatencyMs?.takeIf { it > 0 }?.let { ttft ->
                        CleanStatRow(label = stringResource(R.string.reply_usage_first_token), value = durationText(ttft))
                    }
                    usage.tokensPerSecond?.takeIf { it > 0.0 }?.let { tps ->
                        CleanStatRow(label = stringResource(R.string.reply_usage_generation_rate), value = String.format(Locale.US, "%.1f tok/s", tps))
                    }

                    // Input and output totals are already displayed in the summary tiles.
                    if (usage.reasoningTokens > 0 || usage.cachedTokens > 0 || usage.cacheCreationTokens > 0) {
                        DsHairlineDivider(modifier = Modifier.padding(vertical = AntiGemDesign.spacing.xs))
                    }
                    // Group 2: Additional token and cache details
                    if (usage.reasoningTokens > 0) {
                        CleanStatRow(label = stringResource(R.string.reply_usage_reasoning), value = "${grouped(usage.reasoningTokens)} tokens")
                    }
                    if (usage.cachedTokens > 0) {
                        CleanStatRow(label = stringResource(R.string.reply_usage_cache_read), value = "${grouped(usage.cachedTokens)} tokens")
                    }
                    if (usage.cacheCreationTokens > 0) {
                        CleanStatRow(label = stringResource(R.string.reply_usage_cache_write), value = "${grouped(usage.cacheCreationTokens)} tokens")
                    }

                    // Group 3: Steps, Requests & Cost
                    val hasMetaGroup = stepCount > 0 || usage.requestCount > 0 ||
                        (usage.costUsd != null && usage.costUsd!! > 0.0) || usage.updatedAtMs > 0L
                    if (hasMetaGroup) {
                        DsHairlineDivider(modifier = Modifier.padding(vertical = AntiGemDesign.spacing.xs))
                        if (stepCount > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_steps), value = stepCount.toString())
                        }
                        if (usage.requestCount > 0) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_requests), value = usage.requestCount.toString())
                        }
                        usage.costUsd?.takeIf { it > 0.0 }?.let { cost ->
                            CleanStatRow(label = stringResource(R.string.reply_usage_cost), value = String.format(Locale.US, "$%.4f", cost))
                        }
                        val updatedStr = formatUpdatedAt(usage.updatedAtMs)
                        if (updatedStr.isNotEmpty()) {
                            CleanStatRow(label = stringResource(R.string.reply_usage_updated_at), value = updatedStr)
                        }
                    }
                }
            }

            if (onViewPayload != null) {
                DsButton(
                    text = stringResource(R.string.token_usage_details_sheet_view_raw_payload),
                    onClick = { onDismiss(); onViewPayload() },
                    kind = DsButtonKind.OUTLINE,
                    leadingIcon = DsRoundedIcons.Code,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
