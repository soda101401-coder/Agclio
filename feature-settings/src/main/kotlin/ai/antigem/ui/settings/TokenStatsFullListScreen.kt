package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.CostDisplayCurrency
import ai.antigem.data.preferences.PublicModelPricingCatalog
import ai.antigem.data.preferences.TokenStatsPeriod
import ai.antigem.data.preferences.TokenUsageStatsStore
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.time.LocalDate

private val FullListBlueDark = Color(0xFF6485FF)
private val FullListBlueLight = Color(0xFF4166E8)

/**
 * Full-list breakdown detail page ("All models" / "All engines") opened from [TokenStatsScreen].
 * Supports live Token/Cost sort toggle, inline currency toggle in Cost mode, and bottom-sheet row inspection.
 */
@Composable
internal fun TokenStatsFullListScreen(
    period: TokenStatsPeriod,
    offset: Int,
    groupBy: TokenGroupBy,
    initialMetric: TokenStatsMetric,
) {
    val context = LocalContext.current
    remember(context) {
        TokenUsageStatsStore.init(context)
        PublicModelPricingCatalog.init(context)
    }

    val ledger by TokenUsageStatsStore.ledger.collectAsStateWithLifecycle()
    val pricing by PublicModelPricingCatalog.snapshot.collectAsStateWithLifecycle()
    val fxRate by PublicModelPricingCatalog.fxRate.collectAsStateWithLifecycle()
    val displayCurrency by PublicModelPricingCatalog.displayCurrency.collectAsStateWithLifecycle()

    val isDark = isAppInDarkTheme()
    val dataPrimary = if (isDark) FullListBlueDark else FullListBlueLight
    val cardBg = dsGroupedCardColor()
    val insetBg = MaterialTheme.colorScheme.surfaceVariant
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    var metric by rememberSaveable(initialMetric) { mutableStateOf(initialMetric) }
    var detailRow by remember { mutableStateOf<ai.antigem.data.preferences.TokenBreakdownRow?>(null) }

    val today = remember { LocalDate.now() }
    val slice = remember(ledger.buckets, period, offset, today, pricing) {
        TokenUsageStatsStore.aggregatePeriod(
            buckets = ledger.buckets,
            period = period,
            offset = offset,
            today = today,
            pricing = pricing,
        )
    }

    val baseRows = if (groupBy == TokenGroupBy.MODEL) slice.modelRows else slice.engineRows
    val rows = remember(baseRows, metric) {
        when (metric) {
            TokenStatsMetric.TOKENS -> baseRows.sortedByDescending { it.totalTokens }
            TokenStatsMetric.COST -> baseRows.sortedByDescending { it.costUsd }
        }
    }


    detailRow?.let { row ->
        TokenBreakdownDetailSheet(
            row = row,
            groupBy = groupBy,
            metric = metric,
            period = period,
            offset = offset,
            allBuckets = ledger.buckets,
            pricing = pricing,
            parentSlice = slice,
            displayCurrency = displayCurrency,
            usdToCnyRate = fxRate.usdToCny,
            accentColor = if (metric == TokenStatsMetric.COST) MaterialTheme.colorScheme.onSurface else dataPrimary,
            onDismiss = { detailRow = null },
        )
    }

    DsSettingsSubPage {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = "${periodHeading(slice)} · ${rows.size}",
                trailingAction = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (metric == TokenStatsMetric.COST) {
                            DsSlidingSelector(
                                options = listOf(
                                    DsSegmentOption(CostDisplayCurrency.CNY, CostDisplayCurrency.CNY.symbol),
                                    DsSegmentOption(CostDisplayCurrency.USD, CostDisplayCurrency.USD.symbol),
                                ),
                                selected = displayCurrency,
                                onSelect = PublicModelPricingCatalog::setDisplayCurrency,
                                style = DsSlidingSelectorStyle.Soft,
                                size = DsSlidingSelectorSize.Compact,
                                containerColor = cardBg,
                                border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                            )
                        }
                        DsSlidingSelector(
                            options = listOf(
                                DsSegmentOption(TokenStatsMetric.TOKENS, stringResource(R.string.token_stats_metric_tokens)),
                                DsSegmentOption(TokenStatsMetric.COST, stringResource(R.string.token_stats_metric_cost)),
                            ),
                            selected = metric,
                            onSelect = { next ->
                                if (next != metric) metric = next
                            },
                            style = DsSlidingSelectorStyle.Soft,
                            size = DsSlidingSelectorSize.Compact,
                            containerColor = cardBg,
                            border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                        )
                    }
                },
            )

            if (rows.isEmpty()) {
                DsCard(
                    containerColor = cardBg,
                    cornerRadius = AgclioDesign.radii.cardGroup,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Usage,
                        title = stringResource(R.string.token_stats_empty_title),
                        subtitle = stringResource(R.string.token_stats_empty_subtitle),
                        kind = DsEmptyStateKind.INLINE,
                    )
                }
            } else {
                val maxVal = remember(rows, metric) {
                    when (metric) {
                        TokenStatsMetric.TOKENS -> rows.maxOf { it.totalTokens }.coerceAtLeast(1L).toDouble()
                        TokenStatsMetric.COST -> rows.maxOf { it.costUsd }.coerceAtLeast(1e-9)
                    }
                }
                DsCard(
                    containerColor = cardBg,
                    cornerRadius = AgclioDesign.radii.cardGroup,
                    contentPadding = PaddingValues(6.dp),
                ) {
                    rows.forEachIndexed { idx, row ->
                        key(row.id) {
                            val rawVal = if (metric == TokenStatsMetric.COST) row.costUsd else row.totalTokens.toDouble()
                            val fraction = (rawVal / maxVal).toFloat().coerceIn(0.05f, 1f)
                            TokenBreakdownItemRow(
                                row = row,
                                groupBy = groupBy,
                                fraction = fraction,
                                fallbackBarColor = if (metric == TokenStatsMetric.COST) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    dataPrimary
                                },
                                insetBg = insetBg,
                                displayCurrency = displayCurrency,
                                usdToCnyRate = fxRate.usdToCny,
                                metric = metric,
                                onClick = { detailRow = row },
                            )
                            if (idx < rows.lastIndex) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = AgclioDesign.spacing.cardPadding)
                                        .height(AgclioDesign.borders.hairline)
                                        .background(borderColor.copy(alpha = 0.6f))
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.token_stats_detail_tap_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    )
                }
            }
        }
    }
}
