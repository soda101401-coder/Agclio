package ai.antigem.ui.designsystem

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.ChatToastType
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Composable
fun DsNotificationCard(
    message: String,
    type: ChatToastType,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    showDismiss: Boolean = false,
    showAppLogo: Boolean = false,
    backdrop: Boolean = false
) {
    val tone = when (type) {
        ChatToastType.SUCCESS -> DsStatusTone.SUCCESS
        ChatToastType.ERROR -> DsStatusTone.DANGER
        ChatToastType.INFO -> DsStatusTone.NEUTRAL
    }
    val icon = dsFeedbackIcon(tone)
    val reducedMotion = AgclioDesign.reducedMotion
    val estimatedVisualUnits = remember(message) {
        message.fold(0) { units, ch -> units + if (ch.code > 0x00FF) 2 else 1 }
    }
    val useRolling = !message.contains('\n') && estimatedVisualUnits <= 24
    val tapDismiss = if (actionLabel == null) onDismiss else null
    val cardInteraction = remember { MutableInteractionSource() }
    val capsuleShape = RoundedCornerShape(AgclioDesign.radii.popover)
    DsFloatingPopover(
        modifier = modifier
            .then(if (tapDismiss != null) Modifier.pressScaleFeedback(cardInteraction) else Modifier)
            .widthIn(min = 180.dp, max = 420.dp)
            .heightIn(min = 48.dp)
            .animateContentSize(
                animationSpec = if (reducedMotion) snap() else AppMotion.Springs.snappy()
            ),
        contentPadding = PaddingValues(0.dp),
        backdrop = backdrop
    ) {
        DisableSelection {
            Row(
                modifier = Modifier
                    .widthIn(min = 180.dp)
                    .heightIn(min = 48.dp)
                    .clip(capsuleShape)
                    .then(
                        if (tapDismiss != null) {
                            Modifier.clickable(
                                interactionSource = cardInteraction,
                                indication = LocalIndication.current,
                                onClick = tapDismiss
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
            if (showAppLogo) {
                Box(modifier = Modifier.size(36.dp)) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = androidx.compose.ui.res.painterResource(
                                    ai.antigem.core.resources.R.drawable.ic_agclio_notification
                                ),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .size(15.dp)
                            .align(Alignment.BottomEnd)
                            .offset(x = 2.dp, y = 2.dp),
                        shape = CircleShape,
                        color = dsStatusContentColor(tone),
                        border = androidx.compose.foundation.BorderStroke(
                            1.5.dp,
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        )
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.size(9.dp)
                            )
                        }
                    }
                }
            } else {
                Icon(icon, contentDescription = null, tint = dsStatusContentColor(tone),
                    modifier = Modifier.size(22.dp))
            }
            Column(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (useRolling) {
                    DsRollingText(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (!subtitle.isNullOrBlank()) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (!subtitle.isNullOrBlank()) 1 else 2
                    )
                } else {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())
                    )
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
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
        shape = if (expanded) RoundedCornerShape(AgclioDesign.radii.cardGroup) else CircleShape,
        color = fill,
        contentColor = foreground,
        border = androidx.compose.foundation.BorderStroke(
            AgclioDesign.borders.hairline, colors.outlineVariant.copy(alpha = 0.55f)
        ),
        tonalElevation = AgclioDesign.elevation.flat
    ) {
        Row(
            Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Icon(DsRoundedIcons.Disconnected, null,
                modifier = Modifier.size(if (expanded) DsRoundedIcons.settingsSize else DsRoundedIcons.popoverSize),
                tint = muted)
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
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

/** True, clamped progress. Invalid fractions never produce invalid drawing geometry. */
private fun dsProgressFraction(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

@Composable
private fun dsAnimatedProgress(progress: Float): State<Float> =
    animateFloatAsState(
        dsProgressFraction(progress),
        AppMotion.standardTween(reducedMotion = AgclioDesign.reducedMotion),
        label = "ds_progress"
    )

/** Determinate progress only when the business layer knows the actual fraction. */
@Composable
fun DsProgress(
    progress: Float,
    modifier: Modifier = Modifier,
    label: String? = null,
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    trackHeight: Dp = 5.dp,
    color: Color = if (tone == DsStatusTone.NEUTRAL) dsHighContrastFill() else dsStatusContentColor(tone),
    showPercent: Boolean = false
) {
    val fillState = dsAnimatedProgress(progress)
    val clampedProgress = dsProgressFraction(progress)
    val percent = (clampedProgress * 100).toInt()
    val trackColor = dsSoftSelectedFill()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (label != null || showPercent) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (label != null) {
                    Text(
                        text = label,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (showPercent) {
                    Text(
                        text = "$percent%",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(trackHeight)
                .semantics {
                    progressBarRangeInfo = ProgressBarRangeInfo(clampedProgress, 0f..1f)
                }
        ) {
            val radius = CornerRadius(size.height / 2f)
            drawRoundRect(color = trackColor, cornerRadius = radius)
            val fillWidth = (size.width * fillState.value).coerceIn(0f, size.width)
            if (fillWidth > 0f) {
                val fillLeft = if (layoutDirection == LayoutDirection.Rtl) size.width - fillWidth else 0f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(fillLeft, 0f),
                    size = Size(fillWidth, size.height),
                    cornerRadius = radius
                )
            }
        }
    }
}

/** Shared determinate ring; small specialist meters may provide their existing size and stroke. */
@Composable
fun DsProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    diameter: Dp = 38.dp,
    strokeWidth: Dp = 3.dp,
    color: Color = dsHighContrastFill(),
    trackColor: Color = dsSoftSelectedFill(),
    showPercent: Boolean = false
) {
    val fill by dsAnimatedProgress(progress)
    Box(modifier.size(diameter).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(dsProgressFraction(progress), 0f..1f)
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val line = strokeWidth.toPx().coerceAtMost(size.minDimension)
            val d = (size.minDimension - line).coerceAtLeast(0f)
            if (d <= 0f || line <= 0f) return@Canvas
            val origin = Offset((size.width - d) / 2, (size.height - d) / 2)
            val bounds = Size(d, d)
            val stroke = Stroke(width = line, cap = StrokeCap.Round)
            drawArc(trackColor, -90f, 360f, false, origin, bounds, style = stroke)
            if (fill > 0f) drawArc(color, -90f, 360f * fill, false, origin, bounds, style = stroke)
        }
        if (showPercent) Text("${(dsProgressFraction(progress) * 100).toInt()}%",
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Fluent-style single round-ended arc, with smooth growth and contraction. */
internal fun dsActivityArc(phase: Float): Pair<Float, Float> {
    val t = phase.coerceIn(0f, 1f)
    val rotation = 900f * t
    fun smooth(value: Float): Float = value * value * (3f - 2f * value)
    val trimStart = if (t <= 0.5f) 0f else smooth((t - 0.5f) * 2f) * 180f
    val trimEnd = if (t <= 0.5f) smooth(t * 2f) * 180f else 180f
    return (rotation + trimStart - 90f) to (trimEnd - trimStart).coerceAtLeast(0.036f)
}

@Composable
fun DsActivityIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    strokeWidth: Dp = Dp.Unspecified,
    diameter: Dp = 20.dp,
    delayMillis: Int = AppMotion.Durations.ACTIVITY_DELAY,
    visible: Boolean = true
) {
    if (!visible) return
    var ready by remember(delayMillis) { mutableStateOf(delayMillis <= 0) }
    LaunchedEffect(delayMillis) {
        if (delayMillis > 0) delay(delayMillis.toLong())
        ready = true
    }
    val reduced = AgclioDesign.reducedMotion
    val phase = AppMotion.repeatingPhase(ready, AppMotion.Durations.ACTIVITY_RING_CYCLE, "ds_activity_ring")
    Canvas(modifier.size(diameter).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }) {
        if (!ready) return@Canvas
        val d = size.minDimension
        val actualDp = d / density
        val defaultStroke = when {
            actualDp <= 14f -> 1.75.dp
            actualDp <= 20f -> 2.dp
            actualDp <= 28f -> 2.45.dp
            else -> 2.7.dp
        }
        val line = (if (strokeWidth == Dp.Unspecified) defaultStroke else strokeWidth).toPx()
        val arcDiameter = (d - line).coerceAtLeast(0f)
        if (arcDiameter > 0f && line > 0f) {
            val (start, sweep) = if (reduced) -90f to 100f else dsActivityArc(phase?.value ?: 0f)
            drawArc(color = color, startAngle = start, sweepAngle = sweep, useCenter = false,
                topLeft = Offset((size.width - arcDiameter) / 2f, (size.height - arcDiameter) / 2f),
                size = Size(arcDiameter, arcDiameter), style = Stroke(width = line, cap = StrokeCap.Round))
        }
    }
}

/** Localized label is required; no fake percent or endless shimmer for an unknown duration. */
@Composable
fun DsLoadingRow(label: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.heightIn(min = AgclioDesign.sizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        DsActivityIndicator()
        Text(label, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One brush state per loading region; read it only in draw, not composition. */
@Composable
fun dsSkeletonBrush(): State<Brush> {
    val color = MaterialTheme.colorScheme.surfaceVariant
    val phase = AppMotion.repeatingPhase(true, AppMotion.Durations.SKELETON_CYCLE, "ds_skeleton")
    return remember(color, phase) {
        val colors = listOf(color.copy(alpha = 0.65f), color.copy(alpha = 0.25f), color.copy(alpha = 0.65f))
        val still = SolidColor(colors.first())
        derivedStateOf<Brush> {
            if (phase == null) still
            else {
                val offset = phase.value * 1200f
                Brush.linearGradient(
                    colors = colors,
                    start = Offset(offset - 400f, offset - 400f),
                    end = Offset(offset, offset)
                )
            }
        }
    }
}

/** Shared shimmer fill for custom placeholder shapes; caller owns the clip. */
fun Modifier.dsSkeletonFill(brush: State<Brush>): Modifier = drawBehind {
    drawRect(brush = brush.value)
}

@Composable
fun DsSkeletonLine(brush: State<Brush>, height: Dp, modifier: Modifier = Modifier) {
    Box(modifier.height(height).clip(RoundedCornerShape(AgclioDesign.radii.xs)).dsSkeletonFill(brush))
}

/** Single expansion motion used by records, settings sections and other collapsible content. */
@Composable
fun DsExpandableContent(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val reduced = AgclioDesign.reducedMotion
    AnimatedVisibility(
        visible = expanded,
        modifier = modifier,
        enter = AppMotion.Transitions.expand(reduced),
        exit = AppMotion.Transitions.collapse(reduced)
    ) {
        // AnimatedVisibility places multiple direct children at the same origin.
        // A disclosure is a vertical content group, including during measurement/animation.
        Column { content() }
    }
}

@Composable
fun DsDisclosureHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    summaryContent: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    compact: Boolean = false,
    contentColor: Color? = null,
    minHeight: androidx.compose.ui.unit.Dp = AgclioDesign.sizes.touchTarget
) {
    val colors = MaterialTheme.colorScheme
    val secondaryColor = contentColor ?: colors.onSurfaceVariant
    val rotation = AppMotion.disclosureRotation(expanded)
    Row(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .clickable(onClick = onToggle)
            .heightIn(min = minHeight)
            .padding(horizontal = AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        leading?.invoke()
        Text(title, modifier = Modifier.weight(1f),
            style = if (compact) AgclioDesign.typography.rowSubtitle else AgclioDesign.typography.rowTitle,
            color = contentColor ?: if (compact) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (summaryContent != null) {
            summaryContent()
        } else if (!summary.isNullOrBlank()) {
            Text(summary, style = AgclioDesign.typography.rowSubtitle, color = secondaryColor,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(DsRoundedIcons.Right, contentDescription = null,
            tint = secondaryColor, modifier = Modifier.size(AgclioDesign.iconSizes.md).graphicsLayer { rotationZ = rotation.value })
    }
}

/** Unknown duration: no percentage; reduced motion uses a static track and status label. */
@Composable
fun DsIndeterminateProgress(label: String, modifier: Modifier = Modifier) {
    // 时长未知时不画左右滑动的进度条：与百分比进度条同屏会出现两种进度语言。
    // 用统一的加载行表达「在做事但还不知道多久」，真正的百分比只交给 DsProgress。
    DsLoadingRow(label = label, modifier = modifier)
}
