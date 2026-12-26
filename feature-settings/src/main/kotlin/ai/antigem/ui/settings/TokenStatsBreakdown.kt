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
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.key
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
import ai.antigem.ui.designsystem.DsSquircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

internal enum class TokenStatsMetric { TOKENS, COST }

internal const val TOKEN_STATS_TOP_LIMIT = 5

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun TokenRankedSummaryCard(
    title: String,
    footerLabel: String,
    rows: List<TokenBreakdownRow>,
    groupBy: TokenGroupBy,
    metric: TokenStatsMetric,
    cardBg: Color,
    insetBg: Color,
    dividerColor: Color,
    fallbackBarColor: Color,
    displayCurrency: CostDisplayCurrency,
    usdToCnyRate: Double,
    onRowClick: (TokenBreakdownRow) -> Unit,
    onOpenAll: (() -> Unit)? = null,
) {
    if (rows.isEmpty()) return
    val canExpandInline = rows.size > TOKEN_STATS_TOP_LIMIT
    var expanded by rememberSaveable(groupBy, metric) { mutableStateOf(false) }
    val visibleRows = remember(rows, expanded) {
        if (expanded || !canExpandInline) rows else rows.take(TOKEN_STATS_TOP_LIMIT)
    }
    val maxVal = remember(rows, metric) {
        when (metric) {
            TokenStatsMetric.TOKENS -> rows.maxOf { it.totalTokens }.coerceAtLeast(1L).toDouble()
            TokenStatsMetric.COST -> rows.maxOf { it.costUsd }.coerceAtLeast(1e-9)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = title)

        DsCard(
            containerColor = cardBg,
            cornerRadius = AgclioDesign.radii.cardGroup,
            contentPadding = PaddingValues(6.dp),
        ) {
            visibleRows.forEachIndexed { idx, row ->
                key(row.id) {
                    val rawVal = if (metric == TokenStatsMetric.COST) row.costUsd else row.totalTokens.toDouble()
                    val fraction = (rawVal / maxVal).toFloat().coerceIn(0.05f, 1f)
                    TokenBreakdownItemRow(
                        row = row,
                        groupBy = groupBy,
                        fraction = fraction,
                        fallbackBarColor = fallbackBarColor,
                        insetBg = insetBg,
                        displayCurrency = displayCurrency,
                        usdToCnyRate = usdToCnyRate,
                        metric = metric,
                        onClick = { onRowClick(row) },
                    )
                    if (idx < visibleRows.lastIndex) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.cardPadding)
                                .height(AgclioDesign.borders.hairline)
                                .background(dividerColor)
                        )
                    }
                }
            }

            if (canExpandInline) {
                // Inline expand/collapse footer: "全部模型  N" / "全部引擎  N"
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.cardPadding)
                        .height(AgclioDesign.borders.hairline)
                        .background(dividerColor)
                )
                val footerInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressScaleFeedback(footerInteraction)
                        .clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .clickable(
                            interactionSource = footerInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = { expanded = !expanded },
                        )
                        .padding(horizontal = AgclioDesign.spacing.cardPadding, vertical = 13.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = footerLabel,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${rows.size}",
                            style = AgclioDesign.typography.rowTitle.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            imageVector = DsRoundedIcons.Right,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            modifier = Modifier
                                .size(16.dp)
                                .graphicsLayer { rotationZ = if (expanded) -90f else 90f },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TokenBreakdownItemRow(
    row: TokenBreakdownRow,
    groupBy: TokenGroupBy,
    fraction: Float,
    fallbackBarColor: Color,
    insetBg: Color,
    displayCurrency: CostDisplayCurrency = CostDisplayCurrency.USD,
    usdToCnyRate: Double = FxRateSnapshot.DEFAULT_USD_TO_CNY,
    metric: TokenStatsMetric = TokenStatsMetric.TOKENS,
    onClick: () -> Unit,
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
                .clip(DsSquircleShape(AgclioDesign.radii.cardGroup))
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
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
                    val primaryValue = if (metric == TokenStatsMetric.COST) {
                        TokenUsageStatsStore.formatCost(row.costUsd, displayCurrency, usdToCnyRate) ?: "—"
                    } else {
                        formatUsageCount(row.reportedTokens())
                    }
                    Text(
                        text = primaryValue,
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

    }
}

/**
 * Renders authentic Agclio bundled brand marks via [ModelBrandLogo] / [AgentBrandLogo] / [ProviderBrandLogo]
 * with [BrandLogoTone.BrandColor] (never overriding colorful brand artwork with tint, per docs/ui/icons.md).
 */
@Composable
internal fun BreakdownBrandMark(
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

internal fun resolveBrandBarColor(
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
        TokenStatsPeriod.DAY -> String.format(Locale.US, "%02d:00", (slice.slotLocalHours?.getOrNull(index) ?: index).coerceIn(0, 23))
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
