package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.CostDisplayCurrency
import ai.antigem.data.preferences.PublicModelPricingCatalog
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
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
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

/** Agclio BuiltInThemes.blueAccent used exclusively for statistical data bars & billed-input indicator. */
private val DataBlueDark = Color(0xFF6485FF)
private val DataBlueLight = Color(0xFF4166E8)

@Composable
internal fun TokenStatsScreen() {
    val context = LocalContext.current
    remember(context) {
        TokenUsageStatsStore.init(context)
        PublicModelPricingCatalog.init(context)
    }
    LaunchedEffect(Unit) {
        PublicModelPricingCatalog.refreshIfStale()
    }

    val ledger by TokenUsageStatsStore.ledger.collectAsState()
    val pricing by PublicModelPricingCatalog.snapshot.collectAsState()
    val fxRate by PublicModelPricingCatalog.fxRate.collectAsState()
    val displayCurrency by PublicModelPricingCatalog.displayCurrency.collectAsState()
    val collectionStart by TokenUsageStatsStore.collectionStart.collectAsState()
    val isDark = isAppInDarkTheme()
    val dataPrimary = if (isDark) DataBlueDark else DataBlueLight
    val dataSuccess = AppColors.success
    val cardBg = dsGroupedCardColor()
    val insetBg = MaterialTheme.colorScheme.surfaceVariant
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    var period by rememberSaveable { mutableStateOf(TokenStatsPeriod.DAY) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var groupBy by rememberSaveable { mutableStateOf(TokenGroupBy.MODEL) }
    var selectedSlot by remember { mutableStateOf<Int?>(null) }
    var expandedRowId by remember { mutableStateOf<String?>(null) }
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

    val clearActionLabel = stringResource(R.string.token_stats_clear_action)
    if (ledger.buckets.isNotEmpty()) {
        SettingsTopBarActions {
            DsTopBarActionCapsule(
                actions = listOf(
                    DsTopBarCapsuleAction(
                        icon = DsRoundedIcons.Delete,
                        contentDescription = clearActionLabel,
                        onClick = { showClearDialog = true },
                    )
                )
            )
        }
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
                selectedSlot = null
                expandedRowId = null
                TokenUsageStatsStore.clearAll()
            },
            onDismiss = { showClearDialog = false },
        )
    }

    val activeSlotIndex = selectedSlot?.takeIf { idx ->
        idx in slice.slots.indices && slice.slots[idx].totalTokens > 0L
    }
    val activeSummary: TokenSlotSummary = if (activeSlotIndex != null) {
        slice.slots[activeSlotIndex]
    } else {
        slice.totals
    }

    val periodOptions = listOf(
        DsSegmentOption(TokenStatsPeriod.DAY, stringResource(R.string.token_stats_period_day)),
        DsSegmentOption(TokenStatsPeriod.WEEK, stringResource(R.string.token_stats_period_week)),
        DsSegmentOption(TokenStatsPeriod.MONTH, stringResource(R.string.token_stats_period_month)),
    )

    DsSettingsSubPage {
        // 1. Day / Week / Month monochrome sliding capsule
        DsSlidingSelector(
            options = periodOptions,
            selected = period,
            onSelect = { next ->
                if (next != period) {
                    period = next
                    offset = 0
                    selectedSlot = null
                    expandedRowId = null
                }
            },
            modifier = Modifier.fillMaxWidth(),
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = true,
            size = DsSlidingSelectorSize.Standard,
        )

        // 2. Main Statistics Card
        DsCard(
            containerColor = cardBg,
            cornerRadius = AgclioDesign.radii.sheet,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 18.dp),
        ) {
            // Card Header: Period title + subtitle + < > stepper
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
                        offset += 1
                        selectedSlot = null
                        expandedRowId = null
                    },
                    onNext = {
                        if (offset > 0) {
                            offset -= 1
                            selectedSlot = null
                            expandedRowId = null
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
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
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

            Spacer(Modifier.height(10.dp))

            // Standalone full-width cost & requests capsule (tap toggles USD/CNY)
            val formattedHeroCost = remember(activeSummary.costUsd, displayCurrency, fxRate.usdToCny) {
                TokenUsageStatsStore.formatCost(
                    costUsd = activeSummary.costUsd,
                    currency = displayCurrency,
                    usdToCnyRate = fxRate.usdToCny,
                )
            }
            val badgeText = if (formattedHeroCost != null) {
                stringResource(
                    R.string.token_stats_cost_and_requests,
                    formattedHeroCost,
                    activeSummary.requestCount,
                )
            } else {
                stringResource(R.string.token_stats_requests_only, activeSummary.requestCount)
            }
            val costCapsuleInteraction = remember { MutableInteractionSource() }
            TokenStatsInset(
                shape = CircleShape,
                color = insetBg,
                border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(
                        enabled = formattedHeroCost != null,
                        interactionSource = costCapsuleInteraction,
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
                    text = badgeText,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(6.dp))

            // Vertical Bar Chart
            TokenBarChart(
                slice = slice,
                selectedSlot = activeSlotIndex,
                barColor = dataPrimary,
                dimBarColor = dataPrimary.copy(alpha = if (isDark) 0.24f else 0.22f),
                emptyBarColor = insetBg,
                insetBg = insetBg,
                borderColor = borderColor,
                onSelectSlot = { idx ->
                    selectedSlot = if (selectedSlot == idx) null else idx
                },
                onClearSelection = { selectedSlot = null },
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

        // 3. Ranked Breakdown Section (Header + Model/Engine Toggle + Card)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = stringResource(
                    if (groupBy == TokenGroupBy.MODEL) R.string.token_stats_group_model
                    else R.string.token_stats_group_engine
                ),
                trailingAction = {
                    DsSlidingSelector(
                        options = listOf(
                            DsSegmentOption(TokenGroupBy.MODEL, stringResource(R.string.token_stats_group_by_model)),
                            DsSegmentOption(TokenGroupBy.ENGINE, stringResource(R.string.token_stats_group_by_engine)),
                        ),
                        selected = groupBy,
                        onSelect = { next ->
                            if (next != groupBy) {
                                groupBy = next
                                expandedRowId = null
                            }
                        },
                        style = DsSlidingSelectorStyle.Soft,
                        size = DsSlidingSelectorSize.Compact,
                        containerColor = cardBg,
                        border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                    )
                },
            )

            // 4. Ranked Breakdown Card or Empty State
            val rows = if (groupBy == TokenGroupBy.MODEL) slice.modelRows else slice.engineRows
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
                val maxRowTokens = remember(rows) { rows.maxOf { it.totalTokens }.coerceAtLeast(1L) }
                DsCard(
                    containerColor = cardBg,
                    cornerRadius = AgclioDesign.radii.cardGroup,
                    contentPadding = PaddingValues(6.dp),
                ) {
                    rows.forEach { row ->
                        key(row.id) {
                            TokenBreakdownItemRow(
                                row = row,
                                groupBy = groupBy,
                                fraction = (row.totalTokens.toFloat() / maxRowTokens.toFloat()).coerceIn(0.06f, 1f),
                                expanded = expandedRowId == row.id,
                                fallbackBarColor = dataPrimary,
                                successColor = dataSuccess,
                                insetBg = insetBg,
                                displayCurrency = displayCurrency,
                                usdToCnyRate = fxRate.usdToCny,
                                onToggle = {
                                    expandedRowId = if (expandedRowId == row.id) null else row.id
                                },
                            )
                        }
                    }
                }
            }
        }

        // 5. Local-only recording & display currency preferences
        DsSettingsGroup(count = 2, containerColor = cardBg) { index ->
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
                else -> DsSettingsRow(
                    title = stringResource(R.string.token_stats_currency_title),
                    subtitle = stringResource(R.string.token_stats_currency_subtitle, fxRate.usdToCny),
                    trailing = {
                        DsSlidingSelector(
                            options = listOf(
                                DsSegmentOption(CostDisplayCurrency.USD, CostDisplayCurrency.USD.symbol),
                                DsSegmentOption(CostDisplayCurrency.CNY, CostDisplayCurrency.CNY.symbol),
                            ),
                            selected = displayCurrency,
                            onSelect = PublicModelPricingCatalog::setDisplayCurrency,
                            style = DsSlidingSelectorStyle.Soft,
                            size = DsSlidingSelectorSize.Compact,
                            containerColor = insetBg,
                            border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                        )
                    },
                )
            }
        }
    }
}
