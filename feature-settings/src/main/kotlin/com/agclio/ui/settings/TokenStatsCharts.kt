package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.preferences.CostDisplayCurrency
import com.agclio.data.preferences.TokenPeriodSlice
import com.agclio.data.preferences.TokenStatsPeriod
import com.agclio.data.preferences.TokenUsageStatsStore
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.pressScaleFeedback
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import com.agclio.ui.designsystem.dsBorder
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import com.agclio.ui.designsystem.DsSquircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun PeriodStepper(
    canStepNext: Boolean,
    insetBg: Color,
    borderColor: Color,
    onPrev: () -> Unit,
    onNext: () -> Unit,
) {
    TokenStatsInset(
        shape = CircleShape,
        color = insetBg,
        border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val prevInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(width = 34.dp, height = 30.dp)
                    .pressScaleFeedback(prevInteraction)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = prevInteraction,
                        indication = null,
                        role = Role.Button,
                        onClick = onPrev,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Left,
                    contentDescription = stringResource(R.string.token_stats_prev_period),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(16.dp),
                )
            }

            val nextInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(width = 34.dp, height = 30.dp)
                    .then(if (canStepNext) Modifier.pressScaleFeedback(nextInteraction) else Modifier)
                    .clip(CircleShape)
                    .clickable(
                        enabled = canStepNext,
                        interactionSource = nextInteraction,
                        indication = null,
                        role = Role.Button,
                        onClick = onNext,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = stringResource(R.string.token_stats_next_period),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (canStepNext) 1f else 0.28f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun CacheTickRing(
    ratio: Float,
    activeColor: Color,
    inactiveColor: Color,
    known: Boolean = true,
) {
    val animatedRatio by animateFloatAsState(
        targetValue = ratio.coerceIn(0f, 1f),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.TOKEN_STATS_VALUE, AgclioDesign.reducedMotion),
        label = "cacheTickRingRatio",
    )
    val totalTicks = 48
    val litTicks = (totalTicks * animatedRatio).roundToInt()

    Box(
        modifier = Modifier.size(92.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val rOuter = size.minDimension * 0.46f
            val rInner = size.minDimension * 0.37f
            val strokePx = 2.1.dp.toPx()

            for (i in 0 until totalTicks) {
                val angleRad = (i.toDouble() / totalTicks.toDouble()) * 2.0 * PI - PI / 2.0
                val cosA = cos(angleRad).toFloat()
                val sinA = sin(angleRad).toFloat()
                drawLine(
                    color = if (i < litTicks) activeColor else inactiveColor,
                    start = Offset(cx + cosA * rInner, cy + sinA * rInner),
                    end = Offset(cx + cosA * rOuter, cy + sinA * rOuter),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (known) "${(animatedRatio * 100f).roundToInt()}%" else "—",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.token_stats_cache_label),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = activeColor,
            )
        }
    }
}

@Composable
internal fun TokenBarChart(
    slice: TokenPeriodSlice,
    selectedSlot: Int?,
    barColor: Color,
    dimBarColor: Color,
    emptyBarColor: Color,
    insetBg: Color,
    borderColor: Color,
    onSelectSlot: (Int) -> Unit,
    onClearSelection: () -> Unit,
) {
    val peak = remember(slice.slots) {
        slice.slots.maxOfOrNull { it.totalTokens } ?: 0L
    }
    val hasSelection = selectedSlot != null

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        // Top row: Peak label + Selected slot inspector chip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (peak > 0L) TokenUsageStatsStore.formatCompactTokensString(peak) else if (slice.totals.native != null && slice.totals.reportedTokens() == null) "—" else "0 tok",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            )

            if (selectedSlot != null && selectedSlot in slice.slots.indices) {
                val slotVal = slice.slots[selectedSlot].totalTokens
                TokenStatsInset(
                    shape = CircleShape,
                    color = insetBg,
                    border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onClearSelection),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(barColor)
                        )
                        Text(
                            text = "${slotLabel(slice, selectedSlot)} · ${TokenUsageStatsStore.formatCompactTokensString(slotVal)} ×",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        // Hairline top guide
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(AgclioDesign.borders.hairline)
                .background(borderColor.copy(alpha = 0.7f))
        )

        // Vertical bars
        val barGap = when (slice.period) {
            TokenStatsPeriod.WEEK -> 10.dp
            TokenStatsPeriod.DAY -> 3.dp
            TokenStatsPeriod.MONTH -> 2.dp
        }
        val maxBarWidth = when (slice.period) {
            TokenStatsPeriod.WEEK -> 22.dp
            TokenStatsPeriod.DAY -> 11.dp
            TokenStatsPeriod.MONTH -> 8.dp
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(142.dp)
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(barGap),
            verticalAlignment = Alignment.Bottom,
        ) {
            slice.slots.forEachIndexed { index, slot ->
                val isEmpty = slot.totalTokens <= 0L
                val targetFraction = if (!isEmpty && peak > 0L) {
                    (slot.totalTokens.toFloat() / peak.toFloat()).coerceIn(0.05f, 1f)
                } else {
                    0.025f
                }
                val animatedFraction by animateFloatAsState(
                    targetValue = targetFraction,
                    animationSpec = AppMotion.standardTween(AppMotion.Durations.TOKEN_STATS_BAR, AgclioDesign.reducedMotion),
                    label = "barHeight_$index",
                )
                val resolvedColor = when {
                    isEmpty -> emptyBarColor.copy(alpha = 0.55f)
                    hasSelection && selectedSlot != index -> dimBarColor
                    else -> barColor
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            enabled = !isEmpty,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onSelectSlot(index) },
                        ),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = maxBarWidth)
                            .fillMaxWidth()
                            .fillMaxHeight(animatedFraction)
                            .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 2.dp, bottomEnd = 2.dp))
                            .background(resolvedColor)
                    )
                }
            }
        }

        // X-axis labels
        val axisLabels = axisLabelsFor(slice)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            axisLabels.forEach { lbl ->
                Text(
                    text = lbl,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                )
            }
        }
    }
}


@Composable
internal fun CostBarChart(
    slice: TokenPeriodSlice,
    selectedSlot: Int?,
    displayCurrency: CostDisplayCurrency,
    usdToCnyRate: Double,
    barColor: Color,
    dimBarColor: Color,
    emptyBarColor: Color,
    insetBg: Color,
    borderColor: Color,
    onSelectSlot: (Int) -> Unit,
    onClearSelection: () -> Unit,
) {
    val peak = remember(slice.slots) {
        slice.slots.maxOfOrNull { it.costUsd } ?: 0.0
    }
    val hasSelection = selectedSlot != null

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = TokenUsageStatsStore.formatCost(peak, displayCurrency, usdToCnyRate) ?: if (slice.previousDevice) "${displayCurrency.symbol}0.00" else "—",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            )

            if (selectedSlot != null && selectedSlot in slice.slots.indices) {
                val slotCost = slice.slots[selectedSlot].costUsd
                val formattedSlot = TokenUsageStatsStore.formatCost(slotCost, displayCurrency, usdToCnyRate) ?: if (slice.previousDevice) "${displayCurrency.symbol}0.00" else "—"
                TokenStatsInset(
                    shape = CircleShape,
                    color = insetBg,
                    border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onClearSelection),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(barColor)
                        )
                        Text(
                            text = "${slotLabel(slice, selectedSlot)} · $formattedSlot ×",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(AgclioDesign.borders.hairline)
                .background(borderColor.copy(alpha = 0.7f))
        )

        val barGap = when (slice.period) {
            TokenStatsPeriod.WEEK -> 10.dp
            TokenStatsPeriod.DAY -> 3.dp
            TokenStatsPeriod.MONTH -> 2.dp
        }
        val maxBarWidth = when (slice.period) {
            TokenStatsPeriod.WEEK -> 22.dp
            TokenStatsPeriod.DAY -> 11.dp
            TokenStatsPeriod.MONTH -> 8.dp
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(142.dp)
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(barGap),
            verticalAlignment = Alignment.Bottom,
        ) {
            slice.slots.forEachIndexed { index, slot ->
                val isEmpty = slot.costUsd <= 0.0
                val targetFraction = if (!isEmpty && peak > 0.0) {
                    (slot.costUsd / peak).toFloat().coerceIn(0.05f, 1f)
                } else {
                    0.025f
                }
                val animatedFraction by animateFloatAsState(
                    targetValue = targetFraction,
                    animationSpec = AppMotion.standardTween(AppMotion.Durations.TOKEN_STATS_BAR, AgclioDesign.reducedMotion),
                    label = "costBarHeight_$index",
                )
                val resolvedColor = when {
                    isEmpty -> emptyBarColor.copy(alpha = 0.55f)
                    hasSelection && selectedSlot != index -> dimBarColor
                    else -> barColor
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            enabled = !isEmpty,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onSelectSlot(index) },
                        ),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = maxBarWidth)
                            .fillMaxWidth()
                            .fillMaxHeight(animatedFraction)
                            .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 2.dp, bottomEnd = 2.dp))
                            .background(resolvedColor)
                    )
                }
            }
        }

        val axisLabels = axisLabelsFor(slice)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            axisLabels.forEach { lbl ->
                Text(
                    text = lbl,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                )
            }
        }
    }
}

@Composable
internal fun MetricMiniCard(
    modifier: Modifier = Modifier,
    dotColor: Color,
    label: String,
    value: String,
    hint: String,
    containerColor: Color,
    borderColor: Color,
) {
    TokenStatsInset(
        modifier = modifier,
        shape = DsSquircleShape(AgclioDesign.radii.cardGroup),
        color = containerColor,
        border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = label,
                    style = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = hint,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Inset statistics labels preserve the compact shape rather than expanding to a full-width card. */
@Composable
internal fun TokenStatsInset(
    shape: Shape,
    color: Color,
    modifier: Modifier = Modifier,
    border: BorderStroke? = null,
    content: @Composable () -> Unit,
) {
    Box(
        modifier.clip(shape).background(color).then(
            if (border == null) Modifier else Modifier.dsBorder(border, shape)
        ),
        propagateMinConstraints = true,
    ) { content() }
}
