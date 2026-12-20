package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * Per-block frame geometry for [DsBlockScanIndicator].
 * Each block physically lifts, expands, and brightens as the scanning wave passes across it.
 */
internal data class DsBlockScanMetrics(
    val alpha: Float,
    val scaleX: Float,
    val scaleY: Float,
    val liftFraction: Float,
)

/**
 * Computes deterministic ping-pong wave motion for block [index] out of [blockCount] at [phase] in [0f, 1f].
 * Uses smoothstep easing on both the scan head and per-block wave envelope so each block rises,
 * stretches vertically, and settles cleanly instead of flickering in place.
 */
internal fun dsBlockScanFrame(
    phase: Float,
    blockCount: Int,
    index: Int,
): DsBlockScanMetrics {
    if (blockCount <= 1) {
        return DsBlockScanMetrics(alpha = 0.92f, scaleX = 1f, scaleY = 1f, liftFraction = 0.5f)
    }
    val wrapped = ((phase % 1f) + 1f) % 1f
    val tri = if (wrapped <= 0.5f) wrapped * 2f else (1f - wrapped) * 2f
    val easedHead = tri * tri * (3f - 2f * tri)
    val head = easedHead * (blockCount - 1)
    val dist = abs(index - head)
    val raw = (1f - dist / 1.55f).coerceIn(0f, 1f)
    val energy = raw * raw * (3f - 2f * raw)
    return DsBlockScanMetrics(
        alpha = 0.20f + 0.80f * energy,
        scaleX = 0.84f + 0.22f * energy,
        scaleY = 0.66f + 0.44f * energy,
        liftFraction = energy,
    )
}

/**
 * Developer-tool scanning block loader (OpenCode / terminal wave inspired).
 * Reads animation phase exclusively inside the [Canvas] draw scope to avoid per-frame recomposition.
 * Degrades cleanly to calm static blocks when [AgclioDesign.reducedMotion] is enabled.
 */
@Composable
fun DsBlockScanIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    blockCount: Int = 6,
    blockWidth: Dp = 10.dp,
    blockHeight: Dp = 14.dp,
    blockSpacing: Dp = 5.dp,
    lift: Dp = 3.5.dp,
    cornerRadius: Dp = 3.dp,
    cycleMillis: Int = 1350,
    delayMillis: Int = 0,
) {
    val count = blockCount.coerceAtLeast(2)
    var ready by remember(delayMillis) { mutableStateOf(delayMillis <= 0) }
    LaunchedEffect(delayMillis) {
        if (delayMillis > 0) delay(delayMillis.toLong())
        ready = true
    }
    val reduced = AgclioDesign.reducedMotion
    val phase = AppMotion.repeatingPhase(ready && !reduced, cycleMillis, "ds_block_scan")
    val totalWidth = blockWidth * count + blockSpacing * (count - 1)
    val totalHeight = blockHeight * 1.15f + lift

    Canvas(
        modifier = modifier
            .size(width = totalWidth, height = totalHeight)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }
    ) {
        if (!ready) return@Canvas
        val bw = blockWidth.toPx()
        val bh = blockHeight.toPx()
        val gap = blockSpacing.toPx()
        val liftPx = lift.toPx()
        val baseCr = cornerRadius.toPx()
        val baselineCenterY = size.height - bh * 0.55f
        val p = phase?.value ?: 0f

        for (i in 0 until count) {
            val metrics = if (reduced) {
                val center = count / 2
                if (i == center) DsBlockScanMetrics(0.85f, 1f, 1f, 0.35f)
                else DsBlockScanMetrics(0.24f, 0.88f, 0.78f, 0f)
            } else {
                dsBlockScanFrame(phase = p, blockCount = count, index = i)
            }
            val w = bw * metrics.scaleX
            val h = bh * metrics.scaleY
            val cx = bw * 0.5f + i * (bw + gap)
            val cy = baselineCenterY - liftPx * metrics.liftFraction
            val cr = (baseCr * metrics.scaleY).coerceAtMost(minOf(w, h) * 0.5f)
            drawRoundRect(
                color = color.copy(alpha = metrics.alpha),
                topLeft = Offset(cx - w * 0.5f, cy - h * 0.5f),
                size = Size(w, h),
                cornerRadius = CornerRadius(cr, cr),
            )
        }
    }
}

/**
 * Anti-flash helper that keeps a loading surface visible for at least [minimumDisplayMillis]
 * once shown, avoiding abrupt single-frame flicker on fast local or cached responses.
 */
@Composable
fun rememberMinimumLoadingVisible(
    loading: Boolean,
    minimumDisplayMillis: Int = 400,
): Boolean {
    var visible by remember { mutableStateOf(loading) }
    var shownAtMs by remember { mutableLongStateOf(if (loading) System.currentTimeMillis() else 0L) }
    LaunchedEffect(loading, minimumDisplayMillis) {
        if (loading) {
            if (!visible) shownAtMs = System.currentTimeMillis()
            visible = true
        } else if (visible) {
            val elapsed = System.currentTimeMillis() - shownAtMs
            val remaining = minimumDisplayMillis.toLong() - elapsed
            if (remaining > 0L) delay(remaining)
            visible = false
        }
    }
    return visible
}

/**
 * Centered full-page / empty-card developer-tool loading state:
 * animated scanning blocks + shimmering status label + blinking terminal block cursor.
 */
@Composable
fun DsLoadingState(
    label: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val reduced = AgclioDesign.reducedMotion
    val shimmerPhase = AppMotion.repeatingPhase(!reduced, 1800, "ds_loading_shimmer")
    val cursorPhase = AppMotion.repeatingPhase(!reduced, 1000, "ds_loading_cursor")
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val highlightColor = MaterialTheme.colorScheme.primary

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AgclioDesign.spacing.xl, horizontal = AgclioDesign.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        DsBlockScanIndicator(
            color = color,
            blockCount = 6,
            blockWidth = 10.dp,
            blockHeight = 14.dp,
            blockSpacing = 5.dp,
            lift = 3.5.dp,
            cornerRadius = 3.5.dp,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            val labelStyle = AgclioDesign.typography.rowSubtitle
            if (reduced) {
                Text(
                    text = label,
                    style = labelStyle,
                    color = mutedColor,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                val p = shimmerPhase?.value ?: 0f
                val brush = Brush.linearGradient(
                    colors = listOf(mutedColor, color, highlightColor, mutedColor),
                    start = Offset(x = -220f + p * 640f, y = 0f),
                    end = Offset(x = 20f + p * 640f, y = 0f),
                )
                Text(
                    text = label,
                    style = labelStyle.copy(brush = brush),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Canvas(
                modifier = Modifier
                    .padding(start = 5.dp)
                    .size(width = 6.dp, height = 12.dp)
            ) {
                val visible = reduced || ((cursorPhase?.value ?: 0f) < 0.55f)
                if (visible) {
                    drawRoundRect(
                        color = highlightColor.copy(alpha = if (reduced) 0.65f else 0.90f),
                        cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
                    )
                }
            }
        }

        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = mutedColor.copy(alpha = 0.78f),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Non-destructive slim top status strip for refreshing already-loaded lists without clearing them.
 */
@Composable
fun DsRefreshStatusBanner(
    visible: Boolean,
    label: String,
    modifier: Modifier = Modifier,
) {
    val reduced = AgclioDesign.reducedMotion
    val shape = RoundedCornerShape(AgclioDesign.radii.md)
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically(animationSpec = AppMotion.Springs.snappy(reduced)) +
            fadeIn(animationSpec = AppMotion.Springs.snappy(reduced)),
        exit = shrinkVertically(animationSpec = AppMotion.Springs.snappy(reduced)) +
            fadeOut(animationSpec = AppMotion.Springs.snappy(reduced)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f))
                .border(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), shape)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsBlockScanIndicator(
                color = MaterialTheme.colorScheme.primary,
                blockCount = 4,
                blockWidth = 4.dp,
                blockHeight = 8.5.dp,
                blockSpacing = 2.5.dp,
                lift = 1.5.dp,
                cornerRadius = 1.5.dp,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
