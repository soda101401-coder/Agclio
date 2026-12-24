package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.PublicModelPricingCatalog
import ai.antigem.data.preferences.TokenBreakdownRow
import ai.antigem.data.preferences.TokenSlotSummary
import ai.antigem.data.preferences.TokenStatsPeriod
import ai.antigem.data.preferences.TokenUsageStatsStore
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import kotlin.math.roundToInt

internal enum class TokenGroupBy { MODEL, ENGINE }

private data class TokenDetailTarget(
    val row: TokenBreakdownRow,
    val groupBy: TokenGroupBy,
    val metric: TokenStatsMetric,
)

/** Agclio BuiltInThemes.blueAccent used exclusively for statistical data bars & billed-input indicator. */
private val DataBlueDark = Color(0xFF6485FF)
private val DataBlueLight = Color(0xFF4166E8)

@Composable
internal fun TokenStatsScreen(
    period: TokenStatsPeriod,
    offset: Int,
    onPeriodChange: (TokenStatsPeriod) -> Unit,
    onOffsetChange: (Int) -> Unit,
    onOpenFullList: (TokenGroupBy, TokenStatsMetric) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    remember(context) {
        TokenUsageStatsStore.init(context)
        PublicModelPricingCatalog.init(context)
    }
    LaunchedEffect(Unit) {
        PublicModelPricingCatalog.refreshIfStale()
    }

    val ledger by TokenUsageStatsStore.ledger.collectAsStateWithLifecycle()
    val pricing by PublicModelPricingCatalog.snapshot.collectAsStateWithLifecycle()
    val fxRate by PublicModelPricingCatalog.fxRate.collectAsStateWithLifecycle()
    val displayCurrency by PublicModelPricingCatalog.displayCurrency.collectAsStateWithLifecycle()
    val collectionStart by TokenUsageStatsStore.collectionStart.collectAsStateWithLifecycle()
    val isDark = isAppInDarkTheme()
    val dataPrimary = if (isDark) DataBlueDark else DataBlueLight
    val dataSuccess = AppColors.success
    val cardBg = dsGroupedCardColor()
    val insetBg = MaterialTheme.colorScheme.surfaceVariant
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    var selectedTokenSlot by remember(period, offset) { mutableStateOf<Int?>(null) }
    var selectedCostSlot by remember(period, offset) { mutableStateOf<Int?>(null) }
    var detailTarget by remember { mutableStateOf<TokenDetailTarget?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }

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

    detailTarget?.let { target ->
        TokenBreakdownDetailSheet(
            row = target.row,
            groupBy = target.groupBy,
            metric = target.metric,
            period = period,
            offset = offset,
            allBuckets = ledger.buckets,
            pricing = pricing,
            parentSlice = slice,
            displayCurrency = displayCurrency,
            usdToCnyRate = fxRate.usdToCny,
            accentColor = if (target.metric == TokenStatsMetric.COST) {
                MaterialTheme.colorScheme.onSurface
            } else {
                dataPrimary
            },
            onDismiss = { detailTarget = null },
        )
    }

    if (showClearDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.token_stats_clear_confirm_title),
            message = stringResource(R.string.token_stats_clear_confirm_message),
            confirmLabel = stringResource(R.string.token_stats_clear_confirm_button),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                showClearDialog = false
                selectedTokenSlot = null
                selectedCostSlot = null
                detailTarget = null
                TokenUsageStatsStore.clearAll()
            },
            onDismiss = { showClearDialog = false },
        )
    }

    val activeTokenSlot = selectedTokenSlot?.takeIf { idx ->
        idx in slice.slots.indices && slice.slots[idx].totalTokens > 0L
    }
    val activeSummary: TokenSlotSummary = if (activeTokenSlot != null) {
        slice.slots[activeTokenSlot]
    } else {
        slice.totals
    }

    val periodOptions = listOf(
        DsSegmentOption(TokenStatsPeriod.DAY, stringResource(R.string.token_stats_period_day)),
        DsSegmentOption(TokenStatsPeriod.WEEK, stringResource(R.string.token_stats_period_week)),
        DsSegmentOption(TokenStatsPeriod.MONTH, stringResource(R.string.token_stats_period_month)),
    )

    DsSettingsSubPage {
        // 1. Single clean Day / Week / Month sliding capsule
        DsSlidingSelector(
            options = periodOptions,
            selected = period,
            onSelect = { next ->
                if (next != period) {
                    onPeriodChange(next)
                    onOffsetChange(0)
                    selectedTokenSlot = null
                    selectedCostSlot = null
                }
            },
            modifier = Modifier.fillMaxWidth(),
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = true,
            size = DsSlidingSelectorSize.Standard,
        )

        // 2. Main Token Statistics Card
        DsCard(
            containerColor = cardBg,
            cornerRadius = AgclioDesign.radii.sheet,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 18.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = periodHeading(slice),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = periodSubtitle(slice),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                PeriodStepper(
                    canStepNext = offset > 0,
                    insetBg = insetBg,
                    borderColor = borderColor,
                    onPrev = {
                        onOffsetChange(offset + 1)
                        selectedTokenSlot = null
                        selectedCostSlot = null
                    },
                    onNext = {
                        if (offset > 0) {
                            onOffsetChange(offset - 1)
                            selectedTokenSlot = null
                            selectedCostSlot = null
                        }
                    },
                )
            }

            Spacer(Modifier.height(6.dp))

            // Hero KPI + 48-tick Radial Cache Hit Ring
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val (heroNum, heroUnit) = remember(activeSummary.totalTokens) {
                    TokenUsageStatsStore.formatCompactTokens(activeSummary.totalTokens)
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = heroNum,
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
                            text = heroUnit,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 5.dp),
                        )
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
                        Text(
                            text = stringResource(R.string.token_stats_requests_only, activeSummary.requestCount),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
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

            Spacer(Modifier.height(10.dp))

            // Vertical Token Bar Chart
            TokenBarChart(
                slice = slice,
                selectedSlot = activeTokenSlot,
                barColor = dataPrimary,
                dimBarColor = dataPrimary.copy(alpha = if (isDark) 0.24f else 0.22f),
                emptyBarColor = insetBg,
                insetBg = insetBg,
                borderColor = borderColor,
                onSelectSlot = { idx ->
                    selectedTokenSlot = if (selectedTokenSlot == idx) null else idx
                },
                onClearSelection = { selectedTokenSlot = null },
            )

            Spacer(Modifier.height(4.dp))

            // Two Split Mini-Cards: Cache Hits & Billed Input
            val cachePct = (activeSummary.cacheHitRatio * 100f).roundToInt()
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
                MetricMiniCard(
                    modifier = Modifier.weight(1f),
                    dotColor = dataPrimary,
                    label = stringResource(R.string.token_stats_billed_input_title),
                    value = TokenUsageStatsStore.formatCompactTokensString(activeSummary.billedInputTokens),
                    hint = stringResource(R.string.token_stats_billed_input_hint),
                    containerColor = insetBg,
                    borderColor = borderColor,
                )
            }
        }

        // 3. Ranked Token Breakdown Cards (Model Top 5 + Engine Top 5)
        if (slice.modelRows.isEmpty() && slice.engineRows.isEmpty()) {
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
            TokenRankedSummaryCard(
                title = stringResource(R.string.token_stats_group_model),
                footerLabel = stringResource(R.string.token_stats_all_models),
                rows = slice.modelRows,
                groupBy = TokenGroupBy.MODEL,
                metric = TokenStatsMetric.TOKENS,
                cardBg = cardBg,
                insetBg = insetBg,
                dividerColor = borderColor.copy(alpha = 0.6f),
                fallbackBarColor = dataPrimary,
                displayCurrency = displayCurrency,
                usdToCnyRate = fxRate.usdToCny,
                onRowClick = { row ->
                    detailTarget = TokenDetailTarget(row, TokenGroupBy.MODEL, TokenStatsMetric.TOKENS)
                },
                onOpenAll = { onOpenFullList(TokenGroupBy.MODEL, TokenStatsMetric.TOKENS) },
            )

            TokenRankedSummaryCard(
                title = stringResource(R.string.token_stats_group_engine),
                footerLabel = stringResource(R.string.token_stats_all_engines),
                rows = slice.engineRows,
                groupBy = TokenGroupBy.ENGINE,
                metric = TokenStatsMetric.TOKENS,
                cardBg = cardBg,
                insetBg = insetBg,
                dividerColor = borderColor.copy(alpha = 0.6f),
                fallbackBarColor = dataPrimary,
                displayCurrency = displayCurrency,
                usdToCnyRate = fxRate.usdToCny,
                onRowClick = { row ->
                    detailTarget = TokenDetailTarget(row, TokenGroupBy.ENGINE, TokenStatsMetric.TOKENS)
                },
                onOpenAll = { onOpenFullList(TokenGroupBy.ENGINE, TokenStatsMetric.TOKENS) },
            )
        }

        // 4. Standalone Vertical Cost Section (Overview + Model Spend + Engine Spend)
        TokenStatsCostSection(
            slice = slice,
            selectedCostSlot = selectedCostSlot,
            displayCurrency = displayCurrency,
            usdToCnyRate = fxRate.usdToCny,
            cardBg = cardBg,
            insetBg = insetBg,
            borderColor = borderColor,
            onSelectCostSlot = { idx ->
                selectedCostSlot = if (selectedCostSlot == idx) null else idx
            },
            onClearCostSlot = { selectedCostSlot = null },
            onRowClick = { row, groupBy ->
                detailTarget = TokenDetailTarget(row, groupBy, TokenStatsMetric.COST)
            },
            onOpenFullList = { groupBy -> onOpenFullList(groupBy, TokenStatsMetric.COST) },
        )

        // 5. Bottom Settings Group: Local Recording + Destructive Clear
        val hasRecords = ledger.buckets.isNotEmpty()
        DsSettingsGroup(count = if (hasRecords) 2 else 1, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.token_stats_record_title),
                    subtitle = stringResource(R.string.token_stats_record_summary),
                    trailing = {
                        DsSwitch(
                            checked = collectionStart != null,
                            onCheckedChange = TokenUsageStatsStore::setCollectionEnabled,
                        )
                    },
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.token_stats_clear_action),
                    subtitle = stringResource(R.string.token_stats_clear_row_subtitle),
                    destructive = true,
                    showChevron = true,
                    onClick = { showClearDialog = true },
                )
            }
        }
    }
}
