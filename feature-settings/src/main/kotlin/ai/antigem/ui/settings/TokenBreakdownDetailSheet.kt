package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.CostDisplayCurrency
import ai.antigem.data.preferences.PublicModelPricingCatalog
import ai.antigem.data.preferences.ModelPricingSnapshot
import ai.antigem.data.preferences.TokenBreakdownRow
import ai.antigem.data.preferences.TokenPeriodSlice
import ai.antigem.data.preferences.TokenStatsPeriod
import ai.antigem.data.preferences.TokenUsageBucket
import ai.antigem.data.preferences.TokenUsageStatsStore
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSnapBottomSheet
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Bottom sheet detail card for a single model or engine row.
 * Replaces inline row accordion expansion with a dedicated modal card showing
 * share badge, period KPI, 48-tick cache ring, per-slot trend bar chart, and split summary cards.
 */
@Composable
internal fun TokenBreakdownDetailSheet(
    row: TokenBreakdownRow,
    groupBy: TokenGroupBy,
    metric: TokenStatsMetric,
    period: TokenStatsPeriod,
    offset: Int,
    allBuckets: List<TokenUsageBucket>,
    pricing: ModelPricingSnapshot,
    parentSlice: TokenPeriodSlice,
    displayCurrency: CostDisplayCurrency,
    usdToCnyRate: Double,
    accentColor: Color,
    onDismiss: () -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    val insetBg = MaterialTheme.colorScheme.surfaceVariant
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val dataSuccess = AppColors.success
    val dataAmber = AppColors.warning

    val today = remember { LocalDate.now() }
    val itemSlice = remember(allBuckets, row.id, groupBy, period, offset, today, pricing) {
        val filtered = allBuckets.filter { bucket ->
            when (groupBy) {
                TokenGroupBy.MODEL -> bucket.modelId.trim().ifBlank { "unknown" } == row.modelId
                TokenGroupBy.ENGINE -> bucket.engineId.trim().ifBlank { "unknown" } == row.engineId
            }
        }
        TokenUsageStatsStore.aggregatePeriod(
            buckets = filtered,
            period = period,
            offset = offset,
            today = today,
            pricing = pricing,
        )
    }

    var selectedSlot by remember(row.id, period, offset) { mutableStateOf<Int?>(null) }
    val activeSlotIndex = selectedSlot?.takeIf { idx ->
        idx in itemSlice.slots.indices && if (metric == TokenStatsMetric.COST) {
            itemSlice.slots[idx].costUsd > 0.0
        } else {
            itemSlice.slots[idx].totalTokens > 0L
        }
    }
    val activeSummary = if (activeSlotIndex != null) itemSlice.slots[activeSlotIndex] else itemSlice.totals

    val sharePct = remember(row, parentSlice, metric) {
        val ratio = when (metric) {
            TokenStatsMetric.TOKENS -> if (parentSlice.totals.totalTokens > 0L) {
                row.totalTokens.toDouble() / parentSlice.totals.totalTokens.toDouble()
            } else 0.0
            TokenStatsMetric.COST -> if (parentSlice.totals.costUsd > 0.0) {
                row.costUsd / parentSlice.totals.costUsd
            } else 0.0
        }
        (ratio * 100.0).roundToInt().coerceIn(0, 100)
    }

    val barColor = resolveBrandBarColor(
        row = row,
        groupBy = groupBy,
        monochromeForeground = MaterialTheme.colorScheme.onSurface,
        fallback = accentColor,
    )

    DsSnapBottomSheet(onDismiss = onDismiss) { dismissSheet ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .navigationBarsPadding()
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Sheet Header: circular Close button + centered title
            Box(modifier = Modifier.fillMaxWidth()) {
                val closeInteraction = remember { MutableInteractionSource() }
                TokenStatsInset(
                    shape = CircleShape,
                    color = cardBg,
                    border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(36.dp)
                        .pressScaleFeedback(closeInteraction)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = closeInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = dismissSheet,
                        ),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = DsRoundedIcons.Close,
                            contentDescription = stringResource(R.string.token_stats_sheet_close),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                Text(
                    text = stringResource(
                        if (groupBy == TokenGroupBy.MODEL) R.string.token_stats_sheet_model_title
                        else R.string.token_stats_sheet_engine_title
                    ),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            // 2. Identity Row: Brand Logo + Name + ID & Share Pill ("占 XX%")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TokenStatsInset(
                    shape = RoundedCornerShape(14.dp),
                    color = cardBg,
                    border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                    modifier = Modifier.size(46.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        BreakdownBrandMark(row = row, groupBy = groupBy)
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = row.displayName,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (groupBy == TokenGroupBy.MODEL) {
                                row.modelId ?: row.engineId
                            } else {
                                row.engineId
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TokenStatsInset(
                            shape = CircleShape,
                            color = insetBg,
                            border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                        ) {
                            Text(
                                text = stringResource(R.string.token_stats_sheet_share_pct, sharePct),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // 3. Inner Detail Card (KPI + Cache Ring + Per-Slot Bar Chart + Split Mini-Cards)
            DsCard(
                containerColor = cardBg,
                cornerRadius = AgclioDesign.radii.sheet,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 18.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = periodHeading(itemSlice),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        if (metric == TokenStatsMetric.COST) {
                            val formattedCost = TokenUsageStatsStore.formatCost(
                                costUsd = activeSummary.costUsd,
                                currency = displayCurrency,
                                usdToCnyRate = usdToCnyRate,
                            ) ?: "${displayCurrency.symbol}0.00"
                            val costToggleInteraction = remember { MutableInteractionSource() }
                            Row(
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(
                                        interactionSource = costToggleInteraction,
                                        indication = null,
                                        role = Role.Button,
                                        onClick = {
                                            val next = if (displayCurrency == CostDisplayCurrency.USD) {
                                                CostDisplayCurrency.CNY
                                            } else {
                                                CostDisplayCurrency.USD
                                            }
                                            PublicModelPricingCatalog.setDisplayCurrency(next)
                                        },
                                    ),
                            ) {
                                Text(
                                    text = formattedCost,
                                    style = MaterialTheme.typography.displaySmall.copy(
                                        fontSize = 32.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = (-0.8).sp,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                )
                                Text(
                                    text = displayCurrency.code,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 4.dp),
                                )
                            }
                        } else {
                            val (heroNum, heroUnit) = remember(activeSummary.totalTokens) {
                                TokenUsageStatsStore.formatCompactTokens(activeSummary.totalTokens)
                            }
                            Row(
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = heroNum,
                                    style = MaterialTheme.typography.displaySmall.copy(
                                        fontSize = 32.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = (-0.8).sp,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                )
                                Text(
                                    text = heroUnit,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 4.dp),
                                )
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "↓ ${TokenUsageStatsStore.formatCompactTokensString(activeSummary.allInputTokens)}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "↑ ${TokenUsageStatsStore.formatCompactTokensString(activeSummary.outputTokens)}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Spacer(Modifier.width(12.dp))

                    CacheTickRing(
                        ratio = activeSummary.cacheHitRatio,
                        activeColor = dataSuccess,
                        inactiveColor = borderColor,
                    )
                }

                Spacer(Modifier.height(12.dp))

                if (metric == TokenStatsMetric.COST) {
                    CostBarChart(
                        slice = itemSlice,
                        selectedSlot = activeSlotIndex,
                        displayCurrency = displayCurrency,
                        usdToCnyRate = usdToCnyRate,
                        barColor = barColor,
                        dimBarColor = barColor.copy(alpha = 0.22f),
                        emptyBarColor = insetBg,
                        insetBg = insetBg,
                        borderColor = borderColor,
                        onSelectSlot = { idx -> selectedSlot = if (selectedSlot == idx) null else idx },
                        onClearSelection = { selectedSlot = null },
                    )
                } else {
                    TokenBarChart(
                        slice = itemSlice,
                        selectedSlot = activeSlotIndex,
                        barColor = barColor,
                        dimBarColor = barColor.copy(alpha = 0.22f),
                        emptyBarColor = insetBg,
                        insetBg = insetBg,
                        borderColor = borderColor,
                        onSelectSlot = { idx -> selectedSlot = if (selectedSlot == idx) null else idx },
                        onClearSelection = { selectedSlot = null },
                    )
                }

                Spacer(Modifier.height(8.dp))

                val cachePct = (activeSummary.cacheHitRatio * 100f).roundToInt()
                val formattedEstCost = TokenUsageStatsStore.formatCost(
                    costUsd = activeSummary.costUsd,
                    currency = displayCurrency,
                    usdToCnyRate = usdToCnyRate,
                ) ?: "—"
                val avgReqUsd = if (activeSummary.requestCount > 0 && activeSummary.costUsd > 0.0) {
                    activeSummary.costUsd / activeSummary.requestCount.toDouble()
                } else {
                    0.0
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MetricMiniCard(
                        modifier = Modifier.weight(1f),
                        dotColor = dataSuccess,
                        label = stringResource(R.string.token_stats_cache_hit_title),
                        value = TokenUsageStatsStore.formatCompactTokensString(activeSummary.cacheReadTokens),
                        hint = if (activeSummary.cacheReadTokens > 0L) {
                            stringResource(R.string.token_stats_cache_hit_hint, cachePct)
                        } else {
                            stringResource(R.string.token_stats_cache_hit_none)
                        },
                        containerColor = insetBg,
                        borderColor = borderColor,
                    )

                    if (metric == TokenStatsMetric.COST) {
                        MetricMiniCard(
                            modifier = Modifier.weight(1f),
                            dotColor = dataAmber,
                            label = stringResource(R.string.token_stats_cost_avg_title),
                            value = TokenUsageStatsStore.formatCost(avgReqUsd, displayCurrency, usdToCnyRate) ?: "—",
                            hint = stringResource(R.string.token_stats_requests_only, activeSummary.requestCount),
                            containerColor = insetBg,
                            borderColor = borderColor,
                        )
                    } else {
                        MetricMiniCard(
                            modifier = Modifier.weight(1f),
                            dotColor = dataAmber,
                            label = stringResource(R.string.token_stats_detail_cost),
                            value = formattedEstCost,
                            hint = stringResource(R.string.token_stats_requests_only, activeSummary.requestCount),
                            containerColor = insetBg,
                            borderColor = borderColor,
                        )
                    }
                }
            }
        }
    }
}
