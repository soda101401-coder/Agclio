package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.preferences.CostDisplayCurrency
import com.agclio.data.preferences.PublicModelPricingCatalog
import com.agclio.data.preferences.TokenBreakdownRow
import com.agclio.data.preferences.TokenPeriodSlice
import com.agclio.data.preferences.TokenSlotSummary
import com.agclio.data.preferences.TokenUsageStatsStore
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight

/**
 * Standalone vertical Cost section rendered below Token usage inside [TokenStatsScreen].
 * Keeps currency switching right where the user reads spend: both tapping the hero amount
 * directly and using the inline ¥ / $ selector toggle USD <-> CNY.
 */
@Composable
internal fun TokenStatsCostSection(
    slice: TokenPeriodSlice,
    selectedCostSlot: Int?,
    displayCurrency: CostDisplayCurrency,
    usdToCnyRate: Double,
    cardBg: Color,
    insetBg: Color,
    borderColor: Color,
    onSelectCostSlot: (Int) -> Unit,
    onClearCostSlot: () -> Unit,
    onRowClick: (TokenBreakdownRow, TokenGroupBy) -> Unit,
    onOpenFullList: (TokenGroupBy) -> Unit,
) {
    val costAccent = MaterialTheme.colorScheme.onSurface
    val dataSuccess = AppColors.success
    val dataAmber = AppColors.warning

    val modelsByCost = remember(slice.modelRows) {
        slice.modelRows.filter { it.costUsd > 0.0 }.sortedByDescending { it.costUsd }
    }
    val enginesByCost = remember(slice.engineRows) {
        slice.engineRows.filter { it.costUsd > 0.0 }.sortedByDescending { it.costUsd }
    }

    val activeSlotIndex = selectedCostSlot?.takeIf { idx ->
        idx in slice.slots.indices && slice.slots[idx].costUsd > 0.0
    }
    val activeSummary: TokenSlotSummary = if (activeSlotIndex != null) {
        slice.slots[activeSlotIndex]
    } else {
        slice.totals
    }

    val toggleCurrency = remember(displayCurrency) {
        {
            val next = if (displayCurrency == CostDisplayCurrency.USD) {
                CostDisplayCurrency.CNY
            } else {
                CostDisplayCurrency.USD
            }
            PublicModelPricingCatalog.setDisplayCurrency(next)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(
            title = stringResource(R.string.token_stats_cost_section_title),
            trailingAction = if (usdToCnyRate.isFinite() && usdToCnyRate > 0.0) {
                {
                    Text(
                        text = stringResource(R.string.token_stats_cost_fx_rate, usdToCnyRate),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            } else null,
        )

        // Standalone Estimated Cost Overview Card
        DsCard(
            containerColor = cardBg,
            cornerRadius = AgclioDesign.radii.sheet,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 18.dp),
        ) {
            val formattedHero = TokenUsageStatsStore.formatCost(
                costUsd = activeSummary.costUsd,
                currency = displayCurrency,
                usdToCnyRate = usdToCnyRate,
            ) ?: if (slice.previousDevice) "${displayCurrency.symbol}0.00" else "—"

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                val amountInteraction = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(
                            interactionSource = amountInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = toggleCurrency,
                        ),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = formattedHero,
                            style = MaterialTheme.typography.displaySmall.copy(
                                fontSize = 36.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = (-0.8).sp,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                        Text(
                            text = displayCurrency.code,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 5.dp),
                        )
                    }

                    Text(
                        text = activeSummary.reportedRequests()?.let { requests ->
                            stringResource(R.string.token_stats_cost_billed_reqs, requests, formatUsageCount(activeSummary.reportedTokens()))
                        } ?: stringResource(R.string.token_stats_requests_unreported),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                DsSlidingSelector(
                    options = listOf(
                        DsSegmentOption(CostDisplayCurrency.CNY, CostDisplayCurrency.CNY.symbol),
                        DsSegmentOption(CostDisplayCurrency.USD, CostDisplayCurrency.USD.symbol),
                    ),
                    selected = displayCurrency,
                    onSelect = PublicModelPricingCatalog::setDisplayCurrency,
                    style = DsSlidingSelectorStyle.Soft,
                    size = DsSlidingSelectorSize.Compact,
                    containerColor = insetBg,
                    border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                )
            }

            Spacer(Modifier.height(10.dp))

            CostBarChart(
                slice = slice,
                selectedSlot = activeSlotIndex,
                displayCurrency = displayCurrency,
                usdToCnyRate = usdToCnyRate,
                barColor = costAccent,
                dimBarColor = costAccent.copy(alpha = 0.22f),
                emptyBarColor = insetBg,
                insetBg = insetBg,
                borderColor = borderColor,
                onSelectSlot = onSelectCostSlot,
                onClearSelection = onClearCostSlot,
            )

            Spacer(Modifier.height(6.dp))

            val avgCostUsd = if (slice.previousDevice && activeSummary.requestCount > 0 && activeSummary.costUsd > 0.0) {
                activeSummary.costUsd / activeSummary.requestCount.toDouble()
            } else {
                0.0
            }
            val topModel = modelsByCost.firstOrNull()
            val topSharePct = if (topModel != null && slice.totals.costUsd > 0.0) {
                ((topModel.costUsd / slice.totals.costUsd) * 100.0).roundToInt().coerceIn(0, 100)
            } else {
                0
            }

            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricMiniCard(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    dotColor = dataAmber,
                    label = stringResource(R.string.token_stats_cost_avg_title),
                    value = TokenUsageStatsStore.formatCost(avgCostUsd, displayCurrency, usdToCnyRate) ?: "—",
                    hint = stringResource(R.string.token_stats_cost_avg_hint),
                    containerColor = insetBg,
                    borderColor = borderColor,
                )
                MetricMiniCard(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    dotColor = dataSuccess,
                    label = stringResource(R.string.token_stats_cost_top_share_title),
                    value = if (topModel != null) "$topSharePct%" else "—",
                    hint = topModel?.displayName ?: stringResource(R.string.token_stats_cost_top_share_none),
                    containerColor = insetBg,
                    borderColor = borderColor,
                )
            }
        }
    }

    // Ranked Cost Cards (By Model & By Engine, Top 5 + "All ... N >")
    if (modelsByCost.isEmpty() && enginesByCost.isEmpty()) {
        DsCard(
            containerColor = cardBg,
            cornerRadius = AgclioDesign.radii.cardGroup,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
        ) {
            DsEmptyState(
                icon = DsRoundedIcons.Usage,
                title = stringResource(R.string.token_stats_cost_empty_title),
                subtitle = stringResource(R.string.token_stats_cost_empty_subtitle),
                kind = DsEmptyStateKind.INLINE,
            )
        }
    } else {
        TokenRankedSummaryCard(
            title = stringResource(R.string.token_stats_cost_model_title),
            footerLabel = stringResource(R.string.token_stats_all_models_cost),
            rows = modelsByCost,
            groupBy = TokenGroupBy.MODEL,
            metric = TokenStatsMetric.COST,
            cardBg = cardBg,
            insetBg = insetBg,
            dividerColor = borderColor.copy(alpha = 0.6f),
            fallbackBarColor = costAccent,
            displayCurrency = displayCurrency,
            usdToCnyRate = usdToCnyRate,
            onRowClick = { row -> onRowClick(row, TokenGroupBy.MODEL) },
            onOpenAll = { onOpenFullList(TokenGroupBy.MODEL) },
        )

        TokenRankedSummaryCard(
            title = stringResource(R.string.token_stats_cost_engine_title),
            footerLabel = stringResource(R.string.token_stats_all_engines_cost),
            rows = enginesByCost,
            groupBy = TokenGroupBy.ENGINE,
            metric = TokenStatsMetric.COST,
            cardBg = cardBg,
            insetBg = insetBg,
            dividerColor = borderColor.copy(alpha = 0.6f),
            fallbackBarColor = costAccent,
            displayCurrency = displayCurrency,
            usdToCnyRate = usdToCnyRate,
            onRowClick = { row -> onRowClick(row, TokenGroupBy.ENGINE) },
            onOpenAll = { onOpenFullList(TokenGroupBy.ENGINE) },
        )
    }
}
