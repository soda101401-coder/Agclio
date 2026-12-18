package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.CostDisplayCurrency
import ai.antigem.data.preferences.FxRateSnapshot
import ai.antigem.data.preferences.TokenBreakdownRow
import ai.antigem.data.preferences.TokenPeriodSlice
import ai.antigem.data.preferences.TokenStatsPeriod
import ai.antigem.data.preferences.TokenUsageStatsStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.ProviderBrandLogo
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.Icon
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun TokenBreakdownItemRow(
    row: TokenBreakdownRow,
    groupBy: TokenGroupBy,
    fraction: Float,
    expanded: Boolean,
    fallbackBarColor: Color,
    successColor: Color,
    insetBg: Color,
    displayCurrency: CostDisplayCurrency = CostDisplayCurrency.USD,
    usdToCnyRate: Double = FxRateSnapshot.DEFAULT_USD_TO_CNY,
    onToggle: () -> Unit,
) {
    val barColor = resolveBrandBarColor(
        row = row,
        groupBy = groupBy,
        monochromeForeground = MaterialTheme.colorScheme.onSurface,
        fallback = fallbackBarColor,
    )
    val animatedWidth by animateFloatAsState(
        targetValue = fraction,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.TOKEN_STATS_VALUE, AgclioDesign.reducedMotion),
        label = "rowProgress_${row.id}",
    )
    val interaction = remember { MutableInteractionSource() }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pressScaleFeedback(interaction)
                .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onToggle,
                )
                .padding(horizontal = AgclioDesign.spacing.cardPadding, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Box(
                modifier = Modifier.size(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                BreakdownBrandMark(row = row, groupBy = groupBy)
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = row.displayName,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(AgclioDesign.spacing.sm))
                    Text(
                        text = TokenUsageStatsStore.formatCompactTokensString(row.totalTokens),
                        style = AgclioDesign.typography.rowTitle.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(insetBg)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedWidth)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(barColor)
                    )
                }
            }
        }

        DsExpandableContent(expanded = expanded) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = AgclioDesign.spacing.cardPadding,
                        end = AgclioDesign.spacing.cardPadding,
                        bottom = 14.dp,
                    )
            ) {
            TokenStatsInset(
                shape = RoundedCornerShape(AgclioDesign.radii.md),
                color = insetBg,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DetailCell(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_stats_detail_input),
                            value = TokenUsageStatsStore.formatCompactTokensString(row.allInputTokens),
                        )
                        DetailCell(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_stats_detail_output),
                            value = TokenUsageStatsStore.formatCompactTokensString(row.outputTokens),
                        )
                        DetailCell(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_stats_detail_reasoning),
                            value = TokenUsageStatsStore.formatCompactTokensString(row.reasoningTokens),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DetailCell(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_stats_detail_cache),
                            value = "${(row.cacheHitRatio * 100f).roundToInt()}%",
                            valueColor = if (row.cacheReadTokens > 0L) successColor else MaterialTheme.colorScheme.onSurface,
                        )
                        DetailCell(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_stats_detail_requests),
                            value = "${row.requestCount}",
                        )
                        DetailCell(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_stats_detail_cost),
                            value = TokenUsageStatsStore.formatCost(row.costUsd, displayCurrency, usdToCnyRate) ?: "—",
                        )
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun DetailCell(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = AgclioDesign.typography.rowSubtitle.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Renders authentic Agclio bundled brand marks via [ModelBrandLogo] / [AgentBrandLogo] / [ProviderBrandLogo]
 * with [BrandLogoTone.BrandColor] (never overriding colorful brand artwork with tint, per docs/ui/icons.md).
 */
@Composable
private fun BreakdownBrandMark(
    row: TokenBreakdownRow,
    groupBy: TokenGroupBy,
) {
    val size = 28.dp
    val modelId = row.modelId
    if (groupBy == TokenGroupBy.MODEL && !modelId.isNullOrBlank()) {
        val modelSpec = remember(modelId, row.displayName) {
            BrandMarks.forModel(modelId = modelId, displayName = row.displayName)
        }
        if (modelSpec != null) {
            BrandLogo(
                spec = modelSpec,
                size = size,
                tone = BrandLogoTone.BrandColor,
            )
            return
        }
    }
    when (row.engineId.lowercase(Locale.ROOT)) {
        "claude" -> AgentBrandLogo(AgentKind.CLAUDE, size = size, tone = BrandLogoTone.BrandColor)
        "codex" -> AgentBrandLogo(AgentKind.CODEX, size = size, tone = BrandLogoTone.BrandColor)
        "opencode" -> AgentBrandLogo(AgentKind.OPENCODE, size = size, tone = BrandLogoTone.BrandColor)
        "agy" -> AgentBrandLogo(AgentKind.AGY, size = size, tone = BrandLogoTone.BrandColor)
        "dsh" -> AgentBrandLogo(AgentKind.DSH, size = size, tone = BrandLogoTone.BrandColor)
        "paseo" -> BrandLogo(BrandMarks.PASEO, size = size, tone = BrandLogoTone.BrandColor)
        else -> {
            val providerId = row.engineId.substringAfter("acp:", row.engineId)
            val providerSpec = remember(providerId) { BrandMarks.forProvider(providerId = providerId) }
            if (providerSpec != null) {
                ProviderBrandLogo(providerId = providerId, size = size, tone = BrandLogoTone.BrandColor)
            } else {
                Icon(
                    imageVector = DsRoundedIcons.Usage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

private fun resolveBrandBarColor(
    row: TokenBreakdownRow,
    groupBy: TokenGroupBy,
    monochromeForeground: Color,
    fallback: Color,
): Color {
    val key = (if (groupBy == TokenGroupBy.MODEL) row.modelId.orEmpty() else row.engineId).lowercase(Locale.ROOT)
    return when {
        "claude" in key || "anthropic" in key -> Color(0xFFD97757)
        "codex" in key || "gpt" in key || "openai" in key || key.startsWith("o1") || key.startsWith("o3") || key.startsWith("o4") -> Color(0xFF7A9DFF)
        "deepseek" in key || key == "dsh" -> Color(0xFF4D6BFE)
        "gemini" in key || "agy" in key || "antigravity" in key || "google" in key -> Color(0xFF3186FF)
        "opencode" in key -> monochromeForeground
        else -> fallback
    }
}

@Composable
internal fun periodHeading(slice: TokenPeriodSlice): String = when (slice.period) {
    TokenStatsPeriod.DAY -> when (slice.offset) {
        0 -> stringResource(R.string.token_stats_today)
        1 -> stringResource(R.string.token_stats_yesterday)
        else -> slice.startDate.format(DateTimeFormatter.ofPattern("M/d", Locale.getDefault()))
    }
    TokenStatsPeriod.WEEK -> when (slice.offset) {
        0 -> stringResource(R.string.token_stats_this_week)
        1 -> stringResource(R.string.token_stats_last_week)
        else -> "${slice.startDate.monthValue}/${slice.startDate.dayOfMonth}"
    }
    TokenStatsPeriod.MONTH -> when (slice.offset) {
        0 -> stringResource(R.string.token_stats_this_month)
        1 -> stringResource(R.string.token_stats_last_month)
        else -> slice.startDate.format(DateTimeFormatter.ofPattern("yyyy/MM", Locale.getDefault()))
    }
}

internal fun periodSubtitle(slice: TokenPeriodSlice): String {
    val locale = Locale.getDefault()
    val isChinese = locale.language.startsWith("zh", ignoreCase = true)
    return when (slice.period) {
        TokenStatsPeriod.DAY -> {
            val dow = slice.startDate.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            if (isChinese) "${slice.startDate.monthValue}月${slice.startDate.dayOfMonth}日 $dow"
            else "${slice.startDate.format(DateTimeFormatter.ofPattern("MMM d", locale))} · $dow"
        }
        TokenStatsPeriod.WEEK -> {
            if (isChinese) {
                "${slice.startDate.monthValue}月${slice.startDate.dayOfMonth}日 – ${slice.endDate.monthValue}月${slice.endDate.dayOfMonth}日"
            } else {
                val fmt = DateTimeFormatter.ofPattern("MMM d", locale)
                "${slice.startDate.format(fmt)} – ${slice.endDate.format(fmt)}"
            }
        }
        TokenStatsPeriod.MONTH -> {
            if (isChinese) "${slice.startDate.year}年${slice.startDate.monthValue}月"
            else slice.startDate.format(DateTimeFormatter.ofPattern("MMMM yyyy", locale))
        }
    }
}

internal fun slotLabel(slice: TokenPeriodSlice, index: Int): String {
    val locale = Locale.getDefault()
    val isChinese = locale.language.startsWith("zh", ignoreCase = true)
    return when (slice.period) {
        TokenStatsPeriod.DAY -> String.format(Locale.US, "%02d:00", index.coerceIn(0, 23))
        TokenStatsPeriod.WEEK -> slice.startDate.plusDays(index.toLong()).dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        TokenStatsPeriod.MONTH -> {
            val day = index + 1
            if (isChinese) "${slice.startDate.monthValue}月${day}日"
            else "${slice.startDate.monthValue}/$day"
        }
    }
}

internal fun axisLabelsFor(slice: TokenPeriodSlice): List<String> {
    val locale = Locale.getDefault()
    val isChinese = locale.language.startsWith("zh", ignoreCase = true)
    return when (slice.period) {
        TokenStatsPeriod.DAY -> listOf("0", "6", "12", "18")
        TokenStatsPeriod.WEEK -> (0..6).map { i ->
            slice.startDate.plusDays(i.toLong()).dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        }
        TokenStatsPeriod.MONTH -> listOf(1, 8, 15, 22, slice.slots.size).map { day ->
            if (isChinese) "${day}日" else "$day"
        }
    }
}
