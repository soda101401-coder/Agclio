package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.pow

/** Pull axis along which [DsLiquidPullTriggerBadge] stretches like a liquid droplet. */
enum class DsPullTriggerAxis {
    Horizontal,
    Vertical,
}

/**
 * Shared iOS 27 Liquid Glass pull/swipe-to-trigger physics used across message swipe-to-quote,
 * Team Dot swipe-to-reply, bottom pull-up new chat, and [DsOverscrollActionContainer].
 */
object DsPullTriggerPhysics {
    /**
     * Maps raw user drag distance (`rawPx >= 0`) into visual displacement:
     * - `0..thresholdPx`: responsive 1:1 tracking with no dead zone.
     * - `> thresholdPx`: UIKit rubber-band resistance (`coeff = 0.55`) approaching `thresholdPx + overpullLimitPx`
     *   smoothly instead of slamming into a hard wall.
     */
    fun rubberBandDrag(
        rawPx: Float,
        thresholdPx: Float,
        overpullLimitPx: Float,
    ): Float {
        if (!rawPx.isFinite() || rawPx <= 0f) return 0f
        if (!thresholdPx.isFinite() || thresholdPx <= 0f) return 0f
        if (rawPx <= thresholdPx) return rawPx
        val overshoot = rawPx - thresholdPx
        return thresholdPx + Ios27Motion.rubberBand(
            overshoot = overshoot,
            limit = overpullLimitPx.coerceAtLeast(1f),
            coefficient = Ios27Motion.BannerPullCoefficient,
        )
    }

    /** Normalized `[0f, 1f]` trigger progress up to [thresholdPx]. */
    fun progress(visualOffsetPx: Float, thresholdPx: Float): Float {
        if (!visualOffsetPx.isFinite() || !thresholdPx.isFinite() || thresholdPx <= 0f) return 0f
        return (visualOffsetPx / thresholdPx).coerceIn(0f, 1f)
    }

    /** Normalized `[0f, 1f]` elastic overpull beyond [thresholdPx]. */
    fun overpullFraction(
        visualOffsetPx: Float,
        thresholdPx: Float,
        overpullLimitPx: Float,
    ): Float {
        if (!visualOffsetPx.isFinite() || !thresholdPx.isFinite() || !overpullLimitPx.isFinite()) return 0f
        if (overpullLimitPx <= 0f || visualOffsetPx <= thresholdPx) return 0f
        return ((visualOffsetPx - thresholdPx) / overpullLimitPx).coerceIn(0f, 1f)
    }

    /**
     * Area-preserving droplet stretch along the pull axis (`first`) and cross-axis squash (`second`).
     */
    fun elasticStretch(progress: Float, overpull: Float): Pair<Float, Float> {
        val p = progress.coerceIn(0f, 1f)
        val o = overpull.coerceIn(0f, 1f)
        // Subtle elongation as the droplet pulls away from the edge, plus tension past threshold.
        val pullBell = 4f * p * (1f - p) // Peaks gently mid-pull (0..1)
        val mainAxis = (1f + 0.08f * pullBell + 0.14f * o).coerceIn(1f, 1.24f)
        val crossAxis = (1f / mainAxis.pow(0.58f)).coerceIn(0.84f, 1f)
        return mainAxis to crossAxis
    }

    /**
     * Droplet scale from emergence (`0.36`) to threshold (`0.96`) plus underdamped armed pop bounce.
     * `armedPop` may overshoot `1.0f` during the spring pop; the result stays safely bounded.
     */
    fun badgeScale(progress: Float, armedPop: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val base = 0.36f + 0.60f * p
        val popBoost = 0.10f * armedPop
        return (base + popBoost).coerceIn(0.32f, 1.26f)
    }
}

/**
 * Unified iOS 27 Liquid Glass circular pull/swipe-to-trigger droplet badge.
 *
 * Mirrors iOS 26/27 Messages swipe-to-reply and pull-to-trigger controls:
 * - Emerges smoothly from the edge with area-preserving droplet stretch along [axis].
 * - Draws an optional perimeter progress arc (`0% -> 100%`) while pulling.
 * - On arming (`armed = true`), fires an underdamped spring pop (`k=480, ζ=0.58`), shifts into
 *   accent/luminous glass fill, and brightens the continuous 45° specular rim (`BlendMode.Screen`).
 */
@Composable
fun DsLiquidPullTriggerBadge(
    progress: Float,
    armed: Boolean,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    overpull: Float = 0f,
    axis: DsPullTriggerAxis = DsPullTriggerAxis.Horizontal,
    size: Dp = 36.dp,
    iconSize: Dp = 18.dp,
    showProgressRing: Boolean = true,
    accentWhenArmed: Boolean = true,
    iconRotationUnarmedDeg: Float = -16f,
    iconRotationArmedDeg: Float = 0f,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val isDark = isAppInDarkTheme()
    val clampedProgress = progress.coerceIn(0f, 1f)
    val clampedOverpull = overpull.coerceIn(0f, 1f)

    val armedPop by animateFloatAsState(
        targetValue = if (armed) 1f else 0f,
        animationSpec = Ios27Motion.pullTriggerArmPopSpring(reducedMotion),
        label = "pull_trigger_armed_pop",
    )
    val armedClamped = armedPop.coerceIn(0f, 1f)

    val (mainStretch, crossSquash) = if (reducedMotion) {
        1f to 1f
    } else {
        DsPullTriggerPhysics.elasticStretch(clampedProgress, clampedOverpull)
    }
    val baseScale = if (reducedMotion) {
        if (clampedProgress > 0.01f) 1f else 0f
    } else {
        DsPullTriggerPhysics.badgeScale(clampedProgress, armedPop)
    }
    val finalScaleX = baseScale * if (axis == DsPullTriggerAxis.Horizontal) mainStretch else crossSquash
    val finalScaleY = baseScale * if (axis == DsPullTriggerAxis.Vertical) mainStretch else crossSquash
    val containerAlpha = (clampedProgress * 1.75f).coerceIn(0f, 1f)

    val idleFill = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.90f)
    }
    val armedFill = if (accentWhenArmed) {
        MaterialTheme.colorScheme.primary
    } else if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
    }
    val fillColor = lerpColor(idleFill, armedFill, armedClamped)

    val idleIconTint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.86f else 0.76f)
    val armedIconTint = if (accentWhenArmed) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.primary
    }
    val iconTint = lerpColor(idleIconTint, armedIconTint, armedClamped)

    val ringTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.14f else 0.10f)
    val ringActiveColor = lerpColor(
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.45f else 0.35f),
        Color.White.copy(alpha = 0.88f),
        armedClamped,
    )

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                alpha = containerAlpha
                scaleX = finalScaleX
                scaleY = finalScaleY
            }
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
            .clip(CircleShape)
            .background(fillColor)
            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING, enabled = true)
            .dsLiquidPullSpecularRim(
                intensity = (0.55f + 0.55f * armedClamped + 0.20f * clampedOverpull).coerceIn(0f, 1.25f),
                isDark = isDark,
                capsule = false,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (showProgressRing && clampedProgress > 0.04f && armedClamped < 0.98f) {
            val ringFade = (1f - armedClamped * 0.85f).coerceIn(0f, 1f)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeWidth = 2.dp.toPx()
                val inset = strokeWidth * 0.75f
                val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                drawArc(
                    color = ringTrackColor.copy(alpha = ringTrackColor.alpha * ringFade),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = androidx.compose.ui.geometry.Size(
                        (this.size.width - inset * 2f).coerceAtLeast(1f),
                        (this.size.height - inset * 2f).coerceAtLeast(1f),
                    ),
                    style = stroke,
                )
                drawArc(
                    color = ringActiveColor.copy(alpha = ringActiveColor.alpha * ringFade),
                    startAngle = -90f,
                    sweepAngle = 360f * clampedProgress,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = androidx.compose.ui.geometry.Size(
                        (this.size.width - inset * 2f).coerceAtLeast(1f),
                        (this.size.height - inset * 2f).coerceAtLeast(1f),
                    ),
                    style = stroke,
                )
            }
        }
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier
                .size(iconSize)
                .graphicsLayer {
                    if (!reducedMotion) {
                        val t = (clampedProgress * 0.55f + armedClamped * 0.45f).coerceIn(0f, 1f)
                        rotationZ = iconRotationUnarmedDeg + (iconRotationArmedDeg - iconRotationUnarmedDeg) * t
                    }
                },
        )
    }
}

/**
 * Draw-phase continuous 45° specular rim (`BlendMode.Screen`) shared across circular and pill
 * liquid pull/swipe trigger badges (`SwipeQuoteContent`, `ChatPullUpNewChatOverlay`, `DsOverscrollActionBadge`).
 */
fun Modifier.dsLiquidPullSpecularRim(
    intensity: Float,
    isDark: Boolean,
    capsule: Boolean = false,
): Modifier = drawWithContent {
    drawContent()
    val gain = intensity.coerceIn(0f, 1.25f)
    if (gain <= 0.01f) return@drawWithContent
    val strokePx = 1.dp.toPx()
    val rimBrush = dsSpecularRimBrush(
        start = Offset.Zero,
        end = Offset(size.width, size.height),
        isDark = isDark,
        intensity = gain,
    )
    if (capsule) {
        drawRoundRect(
            brush = rimBrush,
            topLeft = Offset(strokePx * 0.5f, strokePx * 0.5f),
            size = androidx.compose.ui.geometry.Size(
                (size.width - strokePx).coerceAtLeast(1f),
                (size.height - strokePx).coerceAtLeast(1f),
            ),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                size.height * 0.5f,
                size.height * 0.5f,
            ),
            style = Stroke(width = strokePx),
            blendMode = BlendMode.Screen,
        )
    } else {
        drawCircle(
            brush = rimBrush,
            radius = (size.minDimension - strokePx) * 0.5f,
            style = Stroke(width = strokePx),
            blendMode = BlendMode.Screen,
        )
    }
}
