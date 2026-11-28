package ai.antigem.ui.designsystem

import androidx.compose.ui.semantics.semantics

import androidx.compose.ui.semantics.progressBarRangeInfo

import androidx.compose.ui.semantics.ProgressBarRangeInfo

import androidx.compose.ui.graphics.Color

import androidx.compose.foundation.shape.CircleShape

import androidx.compose.foundation.border


import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Floating app notices are distinct from inline hint banners and reuse the menu material. */
@Composable
fun DsToastNotice(toast: ChatToast, modifier: Modifier = Modifier) =
    DsNotificationCard(toast.message, toast.type, modifier = modifier)

@Composable
fun DsNotificationCard(
    message: String,
    type: ChatToastType,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    showDismiss: Boolean = false,
    backdrop: Boolean = false
) {
    val tone = when (type) {
        ChatToastType.SUCCESS -> DsStatusTone.SUCCESS
        ChatToastType.ERROR -> DsStatusTone.DANGER
        ChatToastType.INFO -> DsStatusTone.NEUTRAL
    }
    val icon = dsFeedbackIcon(tone)
    DsFloatingPopover(
        modifier = modifier.widthIn(max = 420.dp).width(IntrinsicSize.Max),
        contentPadding = PaddingValues(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
        backdrop = backdrop
    ) {
        Row(
            modifier = if (actionLabel == null && onDismiss != null)
                Modifier.clickable(onClick = onDismiss) else Modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
        ) {
            Icon(icon, contentDescription = null, tint = dsStatusContentColor(tone),
                modifier = Modifier.size(22.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f, fill = false)
                    .heightIn(max = 160.dp).verticalScroll(rememberScrollState())
            )
            if (actionLabel != null && onAction != null) {
                DsButton(text = actionLabel, onClick = onAction, kind = DsButtonKind.TEXT)
            }
            if (showDismiss && onDismiss != null) {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = androidx.compose.ui.res.stringResource(ai.antigem.core.resources.R.string.accounts_ui_close),
                    onClick = onDismiss,
                    modifier = Modifier.size(32.dp),
                    iconSize = DsRoundedIcons.popoverSize
                )
            }
        }
    }
}

/** Recoverable service disconnect: one row, pill without detail; card with a real reason. */
@Composable
fun DsConnectionNotice(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    detailActionLabel: String? = null,
    onDetailAction: (() -> Unit)? = null
) {
    val reason = detail?.trim()?.takeIf { it.isNotEmpty() }
    val expanded = reason != null || (detailActionLabel != null && onDetailAction != null)
    val colors = MaterialTheme.colorScheme
    val fill = dsGroupedCardColor()
    val foreground = dsReadableForeground(fill, colors.onSurface)
    val muted = dsReadableForeground(fill, colors.onSurfaceVariant)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = if (expanded) RoundedCornerShape(AntiGemDesign.radii.cardGroup) else CircleShape,
        color = fill,
        contentColor = foreground,
        border = androidx.compose.foundation.BorderStroke(
            AntiGemDesign.borders.hairline, colors.outlineVariant.copy(alpha = 0.55f)
        ),
        tonalElevation = AntiGemDesign.elevation.flat
    ) {
        Row(
            Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
        ) {
            Icon(DsRoundedIcons.Disconnected, null,
                modifier = Modifier.size(if (expanded) DsRoundedIcons.settingsSize else DsRoundedIcons.popoverSize),
                tint = muted)
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
            ) {
                Text(title, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, color = foreground)
                if (reason != null) {
                    Text(reason, style = MaterialTheme.typography.bodySmall, color = muted,
                        modifier = Modifier.heightIn(max = 112.dp).verticalScroll(rememberScrollState()))
                }
                if (detailActionLabel != null && onDetailAction != null) {
                    Text(detailActionLabel, style = MaterialTheme.typography.labelMedium,
                        color = foreground, modifier = Modifier.clickable(onClick = onDetailAction)
                            .heightIn(min = 40.dp).wrapContentHeight(Alignment.CenterVertically))
                }
            }
            DsButton(text = actionLabel, onClick = onAction, minHeight = 40.dp)
        }
    }
}

/** Determinate progress only when the business layer knows the actual fraction. */
@Composable
fun DsProgress(
    progress: Float,
    modifier: Modifier = Modifier,
    label: String? = null,
    tone: DsStatusTone = DsStatusTone.NEUTRAL
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        if (label != null) Text(label, style = AntiGemDesign.typography.rowSubtitle)
        LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = if (tone == DsStatusTone.NEUTRAL) dsHighContrastFill() else dsStatusContentColor(tone),
            trackColor = dsSoftSelectedFill()
        )
    }
}

/**
 * WinUI 11 ProgressRing-inspired timing: 2 seconds, 900 degrees of rotation,
 * first half grows to 180 degrees, second half retracts. No background track.
 * Reference: https://github.com/microsoft/microsoft-ui-xaml/blob/main/controls/dev/ProgressRing/AnimatedVisuals/ProgressRingIndeterminate.cpp
 */
internal fun dsActivityArc(phase: Float): Pair<Float, Float> {
    val t = phase.coerceIn(0f, 1f)
    val rotation = 900f * t
    val trimStart = if (t <= 0.5f) 0f else (t - 0.5f) * 360f
    val trimEnd = if (t <= 0.5f) t * 360f else 180f
    return (rotation + trimStart - 90f) to (trimEnd - trimStart).coerceAtLeast(0.036f)
}

@Composable
fun DsActivityIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    strokeWidth: Dp = Dp.Unspecified
) {
    val reduced = AntiGemDesign.reducedMotion
    val phase = if (reduced) null else {
        val transition = rememberInfiniteTransition(label = "ds_activity_ring")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(AppMotion.Durations.ACTIVITY_RING_CYCLE, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "ds_activity_ring_phase"
        )
    }
    Canvas(modifier.size(22.dp).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }) {
        val diameter = size.minDimension
        val line = if (strokeWidth == Dp.Unspecified) diameter * 0.09375f else strokeWidth.toPx()
        val inset = (diameter * 0.0625f).coerceAtLeast(line / 2f)
        val arcDiameter = (diameter - inset * 2f).coerceAtLeast(0f)
        if (arcDiameter > 0f && line > 0f) {
            val (start, sweep) = if (reduced) -90f to 100f else dsActivityArc(phase?.value ?: 0f)
            drawArc(color = color, startAngle = start, sweepAngle = sweep, useCenter = false,
                topLeft = Offset((size.width - arcDiameter) / 2f, (size.height - arcDiameter) / 2f),
                size = Size(arcDiameter, arcDiameter), style = Stroke(width = line, cap = StrokeCap.Round))
        }
    }
}

/** Compact unknown-duration track for existing toolbars and diff previews. */
@Composable
fun DsIndeterminateTrack(
    modifier: Modifier = Modifier,
    color: Color = dsHighContrastFill()
) {
    val track = modifier.height(AntiGemDesign.borders.strong)
    if (AntiGemDesign.reducedMotion) {
        Box(track.background(dsSoftSelectedFill()).semantics {
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        })
    } else {
        LinearProgressIndicator(modifier = track, color = color, trackColor = dsSoftSelectedFill())
    }
}

/** Localized label is required; no fake percent or endless shimmer for an unknown duration. */
@Composable
fun DsLoadingRow(label: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        DsActivityIndicator(modifier = Modifier.size(22.dp))
        Text(label, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One brush per loading region. Consumers share it across placeholders; reduced motion is static. */
@Composable
fun dsSkeletonBrush(): Brush {
    val color = MaterialTheme.colorScheme.surfaceVariant
    if (AntiGemDesign.reducedMotion) return SolidColor(color.copy(alpha = 0.65f))
    val transition = rememberInfiniteTransition(label = "ds_skeleton")
    val offset by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1200f,
        animationSpec = infiniteRepeatable(
            animation = tween(AppMotion.Durations.SKELETON_CYCLE, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ds_skeleton_offset"
    )
    return Brush.linearGradient(
        colors = listOf(color.copy(alpha = 0.65f), color.copy(alpha = 0.25f), color.copy(alpha = 0.65f)),
        start = Offset(offset - 400f, offset - 400f),
        end = Offset(offset, offset)
    )
}

@Composable
fun DsSkeletonLine(brush: Brush, height: Dp, modifier: Modifier = Modifier) {
    Box(modifier.height(height).clip(RoundedCornerShape(AntiGemDesign.radii.xs)).background(brush))
}

/** Native nested-scroll refresh; host supplies real refreshing state and owns the request. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsPullToRefresh(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = modifier, content = content)
}

/** Single expansion motion used by records, settings sections and other collapsible content. */
@Composable
fun DsExpandableContent(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val reduced = AntiGemDesign.reducedMotion
    AnimatedVisibility(
        visible = expanded,
        modifier = modifier,
        enter = AppMotion.Transitions.expand(reduced),
        exit = AppMotion.Transitions.collapse(reduced)
    ) { content() }
}

@Composable
fun DsDisclosureHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    leading: (@Composable () -> Unit)? = null,
    compact: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
        label = "ds_disclosure"
    )
    Row(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.sm))
            .clickable(onClick = onToggle)
            .heightIn(min = AntiGemDesign.sizes.touchTarget)
            .padding(horizontal = AntiGemDesign.spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        leading?.invoke()
        Text(title, modifier = Modifier.weight(1f),
            style = if (compact) AntiGemDesign.typography.rowSubtitle else AntiGemDesign.typography.rowTitle,
            color = if (compact) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!summary.isNullOrBlank()) {
            Text(summary, style = AntiGemDesign.typography.rowSubtitle, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(DsRoundedIcons.Right, contentDescription = null,
            tint = colors.onSurfaceVariant, modifier = Modifier.size(AntiGemDesign.iconSizes.md).rotate(rotation))
    }
}

/** Unknown duration: no percentage; reduced motion uses a static track and status label. */
@Composable
fun DsIndeterminateProgress(label: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        Text(label, style = AntiGemDesign.typography.rowSubtitle)
        DsIndeterminateTrack(Modifier.fillMaxWidth().height(AntiGemDesign.borders.strong))
    }
}
