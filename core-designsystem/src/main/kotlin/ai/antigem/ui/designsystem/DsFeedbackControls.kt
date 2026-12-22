package ai.antigem.ui.designsystem

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.ChatToastType
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import android.text.format.Formatter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal fun dsNotificationHasExpandableDetail(message: String, detail: String? = null): Boolean {
    if (!detail.isNullOrBlank()) return true
    if (message.contains('\n')) return true
    val visualUnits = message.sumOf { ch -> if (ch.code > 0x00FF) 2 else 1 }
    return visualUnits > 56
}

private fun dsSplitNotificationContent(message: String, detail: String?): Pair<String, String?> {
    val explicitDetail = detail?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitDetail != null) return message.trim() to explicitDetail
    val trimmed = message.trim()
    if (!dsNotificationHasExpandableDetail(trimmed, null)) return trimmed to null
    val firstLine = trimmed.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: trimmed
    return firstLine to trimmed
}

@Composable
fun DsNotificationCard(
    message: String,
    type: ChatToastType,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    detail: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    showDismiss: Boolean = false,
    showAppLogo: Boolean = false,
    backdrop: Boolean = false,
    expanded: Boolean? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    maxDetailHeight: Dp = 200.dp
) {
    val tone = when (type) {
        ChatToastType.SUCCESS -> DsStatusTone.SUCCESS
        ChatToastType.ERROR -> DsStatusTone.DANGER
        ChatToastType.INFO -> DsStatusTone.NEUTRAL
    }
    val icon = dsFeedbackIcon(tone)
    val reducedMotion = AgclioDesign.reducedMotion
    val (summaryText, expandableDetail) = remember(message, detail) {
        dsSplitNotificationContent(message, detail)
    }
    var localExpanded by remember(message, detail) { mutableStateOf(false) }
    val isExpanded = if (expandableDetail == null) false else (expanded ?: localExpanded)
    val toggleExpanded: () -> Unit = {
        val next = !isExpanded
        if (onExpandedChange != null) onExpandedChange(next) else localExpanded = next
    }
    val estimatedVisualUnits = remember(summaryText) {
        summaryText.fold(0) { units, ch -> units + if (ch.code > 0x00FF) 2 else 1 }
    }
    val useRolling = expandableDetail == null && !summaryText.contains('\n') && estimatedVisualUnits <= 24
    val headerClick: (() -> Unit)? = when {
        expandableDetail != null -> toggleExpanded
        actionLabel == null -> onDismiss
        else -> null
    }
    val cardInteraction = remember { MutableInteractionSource() }
    val capsuleShape = RoundedCornerShape(AgclioDesign.radii.popover)
    val clipboard = LocalClipboardManager.current
    var copied by remember(expandableDetail) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1600L)
            copied = false
        }
    }
    val disclosureRotation = AppMotion.disclosureRotation(isExpanded)

    DsFloatingPopover(
        modifier = modifier
            .widthIn(min = 180.dp, max = 420.dp)
            .heightIn(min = 48.dp),
        contentPadding = PaddingValues(0.dp),
        backdrop = backdrop,
        animateSizeChanges = true
    ) {
        DisableSelection {
            Row(
                modifier = Modifier
                    .widthIn(min = 180.dp)
                    .heightIn(min = 48.dp)
                    .clip(capsuleShape)
                    .then(
                        if (headerClick != null) {
                            Modifier.clickable(
                                interactionSource = cardInteraction,
                                indication = null,
                                onClick = headerClick
                            )
                        } else {
                            Modifier
                        }
                    )
                    .dsRowPressHighlight(enabled = headerClick != null)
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
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = dsStatusContentColor(tone),
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (useRolling) {
                        DsRollingText(
                            text = summaryText,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (!subtitle.isNullOrBlank()) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = if (!subtitle.isNullOrBlank()) 1 else 2
                        )
                    } else {
                        Text(
                            text = summaryText,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (!subtitle.isNullOrBlank()) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = if (expandableDetail != null || !subtitle.isNullOrBlank()) 1 else 2,
                            overflow = TextOverflow.Ellipsis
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
                if (expandableDetail != null) {
                    val toggleInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .dsOpacityPressFeedback(enabled = true)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = toggleInteraction,
                                indication = null,
                                onClick = toggleExpanded
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Right,
                            contentDescription = stringResource(if (isExpanded) R.string.notice_collapse_log else R.string.notice_expand_log),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(DsRoundedIcons.popoverSize)
                                .graphicsLayer { rotationZ = disclosureRotation.value }
                        )
                    }
                }
                if ((showDismiss || isExpanded) && onDismiss != null) {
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
        if (expandableDetail != null) {
            DsExpandableContent(expanded = isExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = AgclioDesign.spacing.md,
                            end = AgclioDesign.spacing.md,
                            bottom = AgclioDesign.spacing.sm
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AgclioDesign.radii.md),
                        color = dsGroupedCanvasColor(),
                        tonalElevation = AgclioDesign.elevation.flat
                    ) {
                        SelectionContainer {
                            Text(
                                text = expandableDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = maxDetailHeight)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DsButton(
                            text = stringResource(if (copied) R.string.notice_log_copied else R.string.notice_copy_log),
                            onClick = {
                                clipboard.setText(AnnotatedString(expandableDetail))
                                copied = true
                            },
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Copy,
                            minHeight = 32.dp
                        )
                    }
                }
            }
        }
    }
}

/** Recoverable service disconnect: compact single row by default; long reason folds behind an expand toggle. */
@OptIn(ExperimentalLayoutApi::class)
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
    var detailExpanded by remember(title, reason) { mutableStateOf(false) }
    val disclosureRotation = AppMotion.disclosureRotation(detailExpanded)
    val colors = MaterialTheme.colorScheme
    val fill = dsGroupedCardColor()
    val foreground = dsReadableForeground(fill, colors.onSurface)
    val muted = dsReadableForeground(fill, colors.onSurfaceVariant)
    val hasExpandedCard = detailExpanded && reason != null
    val shape = if (hasExpandedCard) RoundedCornerShape(AgclioDesign.radii.cardGroup) else RoundedCornerShape(AgclioDesign.radii.lg)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = fill,
        contentColor = foreground,
        border = androidx.compose.foundation.BorderStroke(
            AgclioDesign.borders.hairline, colors.outlineVariant.copy(alpha = 0.55f)
        ),
        tonalElevation = AgclioDesign.elevation.flat
    ) {
        Column(Modifier.fillMaxWidth()) {
            DisableSelection {
                BoxWithConstraints {
                    val stackActions = maxWidth - AgclioDesign.spacing.md * 2 < 240.dp ||
                        androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
                    val headerModifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (reason != null) {
                                Modifier
                                    .clip(shape)
                                    .clickable { detailExpanded = !detailExpanded }
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
                    val header: @Composable RowScope.() -> Unit = {
                        Icon(
                            DsRoundedIcons.Disconnected,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize),
                            tint = dsStatusContentColor(DsStatusTone.DANGER)
                        )
                        Text(
                            title,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                            color = foreground,
                            maxLines = if (stackActions) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (reason != null) {
                            val toggleInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .dsOpacityPressFeedback(enabled = true)
                                    .clip(CircleShape)
                                    .clickable(
                                        interactionSource = toggleInteraction,
                                        indication = null,
                                        onClick = { detailExpanded = !detailExpanded }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Right,
                                    contentDescription = stringResource(if (detailExpanded) R.string.notice_collapse_details else R.string.notice_expand_details),
                                    tint = muted,
                                    modifier = Modifier
                                        .size(DsRoundedIcons.popoverSize)
                                        .graphicsLayer { rotationZ = disclosureRotation.value }
                                )
                            }
                        }
                    }
                    val actions: @Composable () -> Unit = {
                        if (detailActionLabel != null && onDetailAction != null) {
                            DsButton(
                                text = detailActionLabel,
                                onClick = onDetailAction,
                                kind = DsButtonKind.TEXT,
                                minHeight = 36.dp
                            )
                        }
                        DsButton(text = actionLabel, onClick = onAction, minHeight = 36.dp)
                    }
                    if (stackActions) {
                        Column {
                            Row(
                                headerModifier,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                content = header,
                            )
                            FlowRow(
                                Modifier.fillMaxWidth().padding(
                                    start = AgclioDesign.spacing.md,
                                    end = AgclioDesign.spacing.md,
                                    bottom = AgclioDesign.spacing.xs,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs, Alignment.End),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            ) { actions() }
                        }
                    } else {
                        Row(
                            headerModifier,
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            header()
                            actions()
                        }
                    }
                }
            }
            if (reason != null) {
                DsExpandableContent(expanded = detailExpanded) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = AgclioDesign.spacing.md,
                                end = AgclioDesign.spacing.md,
                                bottom = AgclioDesign.spacing.sm
                            ),
                        shape = RoundedCornerShape(AgclioDesign.radii.md),
                        color = dsGroupedCanvasColor(),
                        tonalElevation = AgclioDesign.elevation.flat
                    ) {
                        SelectionContainer {
                            Text(
                                reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 112.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                            )
                        }
                    }
                }
            }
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (showPercent) {
                    Text(
                        text = "$percent%",
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        modifier = Modifier.padding(start = AgclioDesign.spacing.sm)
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

/** Returns finite fraction in 0f..1f only when real transfer byte totals exist. */
fun dsTransferFraction(downloaded: Long?, total: Long?): Float? {
    if (downloaded == null || total == null || downloaded <= 0L || total < downloaded) return null
    return (downloaded.toDouble() / total.toDouble()).toFloat()
}

/**
 * Unified download/install/transfer progress row across all modules.
 * - Determinate bytes (`downloadedBytes` + `totalBytes`): linear bar + bytes label + tabular `%`.
 * - Determinate fraction (`progress` in `0f..1f`): linear bar + `label` + tabular `%`.
 * - Indeterminate received bytes (`downloadedBytes > 0`, no total): block-scan `DsLoadingRow` + received bytes.
 * - Indeterminate stage (`processingLabel` or unknown progress): block-scan `DsLoadingRow` + stage/fallback label.
 */
@Composable
fun DsTransferProgress(
    label: String,
    modifier: Modifier = Modifier,
    downloadedBytes: Long? = null,
    totalBytes: Long? = null,
    progress: Float? = null,
    processingLabel: String? = null,
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    onCancel: (() -> Unit)? = null,
    cancelLabel: String? = null,
) {
    val context = LocalContext.current
    val byteFraction = if (processingLabel == null) dsTransferFraction(downloadedBytes, totalBytes) else null
    val activeFraction = byteFraction ?: if (processingLabel == null) {
        progress?.takeIf { it.isFinite() && it in 0f..1f }
    } else {
        null
    }
    val rowContent: @Composable () -> Unit = {
        DsMorphingContent(
            targetState = activeFraction != null,
            modifier = Modifier.fillMaxWidth(),
            label = "ds_transfer_progress"
        ) { determinate ->
            if (determinate && activeFraction != null) {
                val barLabel = if (byteFraction != null && downloadedBytes != null && totalBytes != null) {
                    stringResource(
                        R.string.component_transfer_bytes,
                        Formatter.formatFileSize(context, downloadedBytes),
                        Formatter.formatFileSize(context, totalBytes)
                    )
                } else {
                    label
                }
                DsProgress(
                    progress = activeFraction,
                    label = barLabel,
                    tone = tone,
                    modifier = Modifier.fillMaxWidth(),
                    showPercent = true
                )
            } else {
                val text = processingLabel ?: downloadedBytes?.takeIf { it > 0L }?.let {
                    stringResource(R.string.component_transfer_received, Formatter.formatFileSize(context, it))
                } ?: label
                DsLoadingRow(text, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    if (onCancel != null && !cancelLabel.isNullOrBlank()) {
        Row(
            modifier = modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Box(Modifier.weight(1f)) { rowContent() }
            DsButton(
                text = cancelLabel,
                kind = DsButtonKind.SECONDARY,
                size = DsButtonSize.COMPACT,
                minHeight = 34.dp,
                onClick = onCancel,
            )
        }
    } else {
        Box(modifier = modifier.fillMaxWidth()) { rowContent() }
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
    val fillState = dsAnimatedProgress(progress)
    val clampedProgress = dsProgressFraction(progress)
    Box(modifier.size(diameter).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(clampedProgress, 0f..1f)
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val line = strokeWidth.toPx().coerceAtMost(size.minDimension)
            val d = (size.minDimension - line).coerceAtLeast(0f)
            if (d <= 0f || line <= 0f) return@Canvas
            val origin = Offset((size.width - d) / 2, (size.height - d) / 2)
            val bounds = Size(d, d)
            val stroke = Stroke(width = line, cap = StrokeCap.Round)
            val fill = fillState.value
            drawArc(trackColor, -90f, 360f, false, origin, bounds, style = stroke)
            if (fill > 0f) drawArc(color, -90f, 360f * fill, false, origin, bounds, style = stroke)
        }
        if (showPercent) Text("${(clampedProgress * 100).toInt()}%",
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

@Suppress("UNUSED_PARAMETER")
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
    val phase = AppMotion.repeatingPhase(ready && !reduced, 1350, "ds_block_scan_compact")
    Canvas(modifier.size(diameter).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }) {
        if (!ready) return@Canvas
        val w = size.width
        val h = size.height
        val actualDp = size.minDimension / density
        val count = if (actualDp <= 22f) 3 else 4
        val gapRatio = 0.45f
        val blockW = w / (count + (count - 1) * gapRatio)
        val gap = blockW * gapRatio
        val baseH = (h * 0.56f).coerceAtLeast(blockW * 1.15f).coerceAtMost(h * 0.78f)
        val maxLift = (h - baseH).coerceAtLeast(0f) * 0.45f
        val corner = (blockW * 0.32f).coerceAtLeast(1f)
        val p = phase?.value ?: 0f
        val baseTop = (h - baseH) / 2f + maxLift * 0.25f

        for (i in 0 until count) {
            val metrics = if (reduced) {
                DsBlockScanMetrics(
                    alpha = 0.34f + 0.48f * (i.toFloat() / (count - 1).coerceAtLeast(1)),
                    scaleX = 1f,
                    scaleY = 1f,
                    liftFraction = 0f,
                )
            } else {
                dsBlockScanFrame(phase = p, blockCount = count, index = i)
            }
            val drawW = blockW * metrics.scaleX
            val drawH = (baseH * metrics.scaleY).coerceAtMost(h)
            val centerX = i * (blockW + gap) + blockW / 2f
            val liftY = maxLift * metrics.liftFraction
            val left = (centerX - drawW / 2f).coerceIn(0f, (w - drawW).coerceAtLeast(0f))
            val top = (baseTop + (baseH - drawH) - liftY).coerceIn(0f, (h - drawH).coerceAtLeast(0f))
            drawRoundRect(
                color = color.copy(alpha = color.alpha * metrics.alpha),
                topLeft = Offset(left, top),
                size = Size(drawW, drawH),
                cornerRadius = CornerRadius(corner, corner),
            )
        }
    }
}

/**
 * Compact 3-dot animated typing indicator for IM-style chat bubbles.
 * Renders a smooth left-to-right breathing wave (raised-cosine bell curve per dot with a calm
 * rest pause between waves) using the shared [AppMotion.repeatingPhase] clock, degrading
 * gracefully to static dots when [AgclioDesign.reducedMotion] is enabled.
 */
@Composable
fun DsTypingDotsIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    dotSize: Dp = 8.5.dp,
    dotSpacing: Dp = 5.5.dp,
) {
    val reduced = AgclioDesign.reducedMotion
    val phase = AppMotion.repeatingPhase(!reduced, 1500, "ds_typing_dots")
    val totalWidth = dotSize * 3 + dotSpacing * 2
    val totalHeight = dotSize * 2.15f
    Canvas(
        modifier = modifier
            .size(width = totalWidth, height = totalHeight)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate },
    ) {
        val radius = dotSize.toPx() / 2f
        val spacingPx = dotSpacing.toPx()
        val baseCenterY = size.height * 0.60f
        val liftPx = dotSize.toPx() * 0.48f
        val phaseValue = phase?.value ?: 0f
        val pulseWindow = 0.44f
        val stagger = 0.16f
        for (i in 0 until 3) {
            val cx = radius + i * (dotSize.toPx() + spacingPx)
            if (reduced) {
                drawCircle(
                    color = color.copy(alpha = 0.50f),
                    radius = radius,
                    center = Offset(cx, size.height / 2f),
                )
            } else {
                val local = phaseValue - i * stagger
                val wave = if (local in 0f..pulseWindow) {
                    val u = local / pulseWindow
                    ((1.0 - cos(u * 2.0 * PI)) * 0.5).toFloat()
                } else {
                    0f
                }
                val alpha = 0.34f + 0.54f * wave
                val cy = baseCenterY - wave * liftPx
                drawCircle(
                    color = color.copy(alpha = alpha),
                    radius = radius,
                    center = Offset(cx, cy),
                )
            }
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
        DsBlockScanIndicator(
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            blockCount = 3,
            blockWidth = 4.2.dp,
            blockHeight = 9.dp,
            blockSpacing = 2.4.dp,
            lift = 1.5.dp,
            cornerRadius = 1.6.dp,
            delayMillis = AppMotion.Durations.ACTIVITY_DELAY,
        )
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
        modifier = modifier.dsCollapsibleGap(),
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
    val effectiveMinHeight = if (compact) minHeight else maxOf(minHeight, AgclioDesign.sizes.settingsRowMinHeight)
    val horizontalPad = if (compact) AgclioDesign.spacing.sm else AgclioDesign.spacing.lg
    val rowInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(if (compact) AgclioDesign.radii.sm else AgclioDesign.radii.md))
            .clickable(
                interactionSource = rowInteraction,
                indication = null,
                onClickLabel = stringResource(
                    if (expanded) R.string.notice_collapse_details else R.string.notice_expand_details
                ),
                onClick = onToggle
            )
            .dsRowPressHighlight()
            .heightIn(min = effectiveMinHeight)
            .padding(horizontal = horizontalPad),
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
