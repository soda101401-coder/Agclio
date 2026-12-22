package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import kotlin.math.pow

/** Pull axis along which liquid pull/swipe trigger capsules stretch. */
enum class DsPullTriggerAxis {
    Horizontal,
    Vertical,
}

/**
 * Shared pull/swipe-to-trigger physics used across message swipe-to-quote,
 * Team Dot swipe-to-reply, bottom pull-up new chat, and [DsOverscrollActionContainer].
 */
object DsPullTriggerPhysics {
    /**
     * Maps raw user drag distance (`rawPx >= 0`) into visual displacement:
     * - `0..thresholdPx`: responsive 1:1 tracking with no dead zone.
     * - `> thresholdPx`: rubber-band resistance (`coeff = 0.55`) approaching `thresholdPx + overpullLimitPx`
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
     * Area-preserving elastic stretch along the pull axis (`first`) and cross-axis squash (`second`).
     */
    fun elasticStretch(progress: Float, overpull: Float): Pair<Float, Float> {
        val p = progress.coerceIn(0f, 1f)
        val o = overpull.coerceIn(0f, 1f)
        val pullBell = 4f * p * (1f - p)
        val mainAxis = (1f + 0.08f * pullBell + 0.14f * o).coerceIn(1f, 1.24f)
        val crossAxis = (1f / mainAxis.pow(0.58f)).coerceIn(0.84f, 1f)
        return mainAxis to crossAxis
    }

    /**
     * Circular badge scale from emergence (`0.36`) to threshold (`0.96`) plus underdamped armed pop bounce.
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
 * Unified liquid pull-to-trigger capsule shared by both bottom pull-up new chat ([DsPullTriggerAxis.Vertical])
 * and message swipe-to-quote ([DsPullTriggerAxis.Horizontal]).
 *
 * - Outer frosted glass capsule stretches organically along [axis] with a subtle directional arrow.
 * - Inner circular badge and its 0° -> 360° accent progress ring stay strictly 1:1 round (uniform scaling only).
 * - Crossing the threshold retracts the outer shell into a tight circle with an underdamped spring pop,
 *   solid accent bloom, continuous 45° specular rim, and a subtle one-shot expanding halo ring.
 */
@Composable
fun DsLiquidPullCapsule(
    progress: Float,
    armed: Boolean,
    icon: ImageVector,
    axis: DsPullTriggerAxis,
    modifier: Modifier = Modifier,
    overpull: Float = 0f,
    capsuleCrossSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 44.dp else 38.dp,
    capsuleMaxLength: Dp = if (axis == DsPullTriggerAxis.Vertical) 82.dp else 68.dp,
    retractedSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 46.dp else 40.dp,
    unarmedCircleSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 38.dp else 32.dp,
    iconSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 20.dp else 17.dp,
    iconRotationUnarmedDeg: Float = if (axis == DsPullTriggerAxis.Vertical) 0f else -16f,
    iconRotationArmedDeg: Float = if (axis == DsPullTriggerAxis.Vertical) 90f else 0f,
) = DsLiquidPullCapsule(
    progress = { progress },
    armed = armed,
    icon = icon,
    axis = axis,
    modifier = modifier,
    overpull = { overpull },
    capsuleCrossSize = capsuleCrossSize,
    capsuleMaxLength = capsuleMaxLength,
    retractedSize = retractedSize,
    unarmedCircleSize = unarmedCircleSize,
    iconSize = iconSize,
    iconRotationUnarmedDeg = iconRotationUnarmedDeg,
    iconRotationArmedDeg = iconRotationArmedDeg,
)

/**
 * Lambda-based overload of [DsLiquidPullCapsule] that defers [progress] and [overpull] reads
 * into `layout {}`, `graphicsLayer {}`, and draw phases so dragging triggers zero recompositions.
 */
@Composable
fun DsLiquidPullCapsule(
    progress: () -> Float,
    armed: Boolean,
    icon: ImageVector,
    axis: DsPullTriggerAxis,
    modifier: Modifier = Modifier,
    overpull: () -> Float = { 0f },
    capsuleCrossSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 44.dp else 38.dp,
    capsuleMaxLength: Dp = if (axis == DsPullTriggerAxis.Vertical) 82.dp else 68.dp,
    retractedSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 46.dp else 40.dp,
    unarmedCircleSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 38.dp else 32.dp,
    iconSize: Dp = if (axis == DsPullTriggerAxis.Vertical) 20.dp else 17.dp,
    iconRotationUnarmedDeg: Float = if (axis == DsPullTriggerAxis.Vertical) 0f else -16f,
    iconRotationArmedDeg: Float = if (axis == DsPullTriggerAxis.Vertical) 90f else 0f,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val isDark = isAppInDarkTheme()
    val isVertical = axis == DsPullTriggerAxis.Vertical

    val armedPopState = animateFloatAsState(
        targetValue = if (armed) 1f else 0f,
        animationSpec = Ios27Motion.pullTriggerArmPopSpring(reducedMotion),
        label = "liquid_pull_capsule_armed",
    )

    // One-shot expanding halo ring when transitioning into armed state.
    val haloProgress = remember { Animatable(0f) }
    LaunchedEffect(armed) {
        if (armed && !reducedMotion) {
            haloProgress.snapTo(0f)
            haloProgress.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = 260f,
                    visibilityThreshold = 0.005f,
                ),
            )
        } else {
            haloProgress.snapTo(0f)
        }
    }

    val capsuleBaseColor = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surface
    }
    val capsuleBaseAlpha = if (isDark) 0.78f else 0.88f

    val idleCircleFill = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.90f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.96f)
    }
    val accentColor = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val idleIconTint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.90f else 0.78f)
    val ringTrackColor = accentColor.copy(alpha = if (isDark) 0.22f else 0.16f)
    val pullPillShape = remember { RoundedCornerShape(999.dp) }

    Box(
        modifier = modifier
            .layout { measurable, constraints ->
                val p = progress().coerceIn(0f, 1f)
                val o = overpull().coerceIn(0f, 1f)
                val armedClamped = armedPopState.value.coerceIn(0f, 1f)
                val overpullDp = (if (isVertical) 8.dp else 7.dp) * o
                val stretchedLength = lerp(capsuleCrossSize, capsuleMaxLength, p) + overpullDp
                val wDp = if (isVertical) {
                    lerp(capsuleCrossSize, retractedSize, armedClamped).coerceAtLeast(1.dp)
                } else {
                    lerp(stretchedLength, retractedSize, armedClamped).coerceAtLeast(1.dp)
                }
                val hDp = if (isVertical) {
                    lerp(stretchedLength, retractedSize, armedClamped).coerceAtLeast(1.dp)
                } else {
                    lerp(capsuleCrossSize, retractedSize, armedClamped).coerceAtLeast(1.dp)
                }
                val wPx = wDp.roundToPx().coerceAtLeast(1)
                val hPx = hDp.roundToPx().coerceAtLeast(1)
                val placeable = measurable.measure(
                    constraints.copy(minWidth = wPx, maxWidth = wPx, minHeight = hPx, maxHeight = hPx),
                )
                layout(placeable.width, placeable.height) {
                    placeable.placeRelative(0, 0)
                }
            }
            .dsFloatingControlElevation(shape = pullPillShape, isDark = isDark)
            .clip(pullPillShape)
            .drawBehind {
                val shellAlpha = (1f - armedPopState.value.coerceIn(0f, 1f)).coerceIn(0f, 1f)
                if (shellAlpha > 0.001f) {
                    drawRect(capsuleBaseColor.copy(alpha = capsuleBaseAlpha * shellAlpha))
                }
            }
            .dsSurfaceInnerRim(
                shape = pullPillShape,
                tier = DsSurfaceRimTier.FLOATING,
                enabled = !armed,
            ),
        contentAlignment = if (isVertical) Alignment.BottomCenter else Alignment.CenterStart,
    ) {
        Icon(
            imageVector = DsRoundedIcons.ArrowUp,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .align(if (isVertical) Alignment.TopCenter else Alignment.CenterEnd)
                .padding(
                    top = if (isVertical) 9.dp else 0.dp,
                    end = if (isVertical) 0.dp else 8.dp,
                )
                .size(if (isVertical) 14.dp else 13.dp)
                .graphicsLayer {
                    val p = progress().coerceIn(0f, 1f)
                    val shellAlpha = (1f - armedPopState.value.coerceIn(0f, 1f)).coerceIn(0f, 1f)
                    alpha = (((p - 0.18f) / 0.42f).coerceIn(0f, 0.85f)) * shellAlpha
                    rotationZ = if (isVertical) 0f else 90f
                },
        )

        // Halo + strictly 1:1 circular inner badge
        Box(
            modifier = Modifier
                .layout { measurable, constraints ->
                    val armedClamped = armedPopState.value.coerceIn(0f, 1f)
                    val insetPx = lerp(3.dp, 0.dp, armedClamped).roundToPx().coerceAtLeast(0)
                    val circlePx = lerp(unarmedCircleSize, retractedSize, armedClamped).roundToPx().coerceAtLeast(1)
                    val placeable = measurable.measure(
                        constraints.copy(
                            minWidth = circlePx,
                            maxWidth = circlePx,
                            minHeight = circlePx,
                            maxHeight = circlePx,
                        ),
                    )
                    val totalW = if (isVertical) placeable.width else placeable.width + insetPx
                    val totalH = if (isVertical) placeable.height + insetPx else placeable.height
                    layout(totalW, totalH) {
                        if (isVertical) {
                            placeable.placeRelative(0, 0)
                        } else {
                            placeable.placeRelative(insetPx, 0)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val haloT = haloProgress.value
                if (haloT > 0.01f && haloT < 0.99f) {
                    val haloScale = 0.88f + 0.56f * haloT
                    val haloAlpha = (1f - haloT) * 0.58f
                    drawCircle(
                        color = accentColor.copy(alpha = haloAlpha),
                        radius = (size.minDimension * 0.5f) * haloScale,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val s = if (reducedMotion) {
                            1f
                        } else {
                            val p = progress().coerceIn(0f, 1f)
                            val o = overpull().coerceIn(0f, 1f)
                            val armedPop = armedPopState.value
                            val armedClamped = armedPop.coerceIn(0f, 1f)
                            val idleGrow = 0.86f + 0.14f * p
                            val popBoost = 0.08f * armedPop + 0.03f * o * armedClamped
                            (idleGrow + popBoost).coerceIn(0.82f, 1.18f)
                        }
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .drawBehind {
                        val armedClamped = armedPopState.value.coerceIn(0f, 1f)
                        drawRect(lerpColor(idleCircleFill, accentColor, armedClamped))
                    }
                    .drawWithContent {
                        drawContent()
                        val armedClamped = armedPopState.value.coerceIn(0f, 1f)
                        val o = overpull().coerceIn(0f, 1f)
                        val gain = (0.48f + 0.62f * armedClamped + 0.16f * o).coerceIn(0f, 1.25f)
                        if (gain > 0.01f) {
                            val strokePx = 1.dp.toPx()
                            val rimBrush = dsSpecularRimBrush(
                                start = Offset.Zero,
                                end = Offset(size.width, size.height),
                                isDark = isDark,
                                intensity = gain,
                            )
                            drawCircle(
                                brush = rimBrush,
                                radius = (size.minDimension - strokePx) * 0.5f,
                                style = Stroke(width = strokePx),
                                blendMode = BlendMode.Screen,
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val p = progress().coerceIn(0f, 1f)
                    val armedClamped = armedPopState.value.coerceIn(0f, 1f)
                    if (p > 0.04f && armedClamped < 0.96f) {
                        val ringFade = (1f - armedClamped).coerceIn(0f, 1f)
                        val strokeWidth = 2.2.dp.toPx()
                        val inset = strokeWidth * 0.72f
                        val arcSize = Size(
                            (size.width - inset * 2f).coerceAtLeast(1f),
                            (size.height - inset * 2f).coerceAtLeast(1f),
                        )
                        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                        drawArc(
                            color = ringTrackColor.copy(alpha = ringTrackColor.alpha * ringFade),
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = stroke,
                        )
                        drawArc(
                            color = accentColor.copy(alpha = ringFade),
                            startAngle = -90f,
                            sweepAngle = 360f * p,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = stroke,
                        )
                    }
                }
                DsLiquidPullCapsuleIcon(
                    icon = icon,
                    idleTint = idleIconTint,
                    armedTint = onPrimary,
                    armedFraction = armedPopState,
                    modifier = Modifier
                        .size(iconSize)
                        .graphicsLayer {
                            if (!reducedMotion) {
                                val p = progress().coerceIn(0f, 1f)
                                val armedClamped = armedPopState.value.coerceIn(0f, 1f)
                                val t = if (isVertical) armedClamped else (p * 0.55f + armedClamped * 0.45f).coerceIn(0f, 1f)
                                rotationZ = iconRotationUnarmedDeg + (iconRotationArmedDeg - iconRotationUnarmedDeg) * t
                            }
                        },
                )
            }
        }
    }
}

@Composable
private fun DsLiquidPullCapsuleIcon(
    icon: ImageVector,
    idleTint: Color,
    armedTint: Color,
    armedFraction: androidx.compose.runtime.State<Float>,
    modifier: Modifier = Modifier,
) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = lerpColor(idleTint, armedTint, armedFraction.value.coerceIn(0f, 1f)),
        modifier = modifier,
    )
}

/**
 * Circular pull/swipe-to-trigger badge keeping a strictly 1:1 round silhouette with an accent
 * 0° -> 360° progress arc and underdamped armed pop.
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

    val uniformScale = if (reducedMotion) {
        if (clampedProgress > 0.01f) 1f else 0f
    } else {
        (DsPullTriggerPhysics.badgeScale(clampedProgress, armedPop) + 0.04f * clampedOverpull)
            .coerceIn(0.32f, 1.24f)
    }
    val containerAlpha = (clampedProgress * 1.75f).coerceIn(0f, 1f)

    val idleFill = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.86f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.96f)
    }
    val armedFill = if (accentWhenArmed) {
        MaterialTheme.colorScheme.primary
    } else if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
    }
    val fillColor = lerpColor(idleFill, armedFill, armedClamped)

    val idleIconTint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.88f else 0.78f)
    val armedIconTint = if (accentWhenArmed) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.primary
    }
    val iconTint = lerpColor(idleIconTint, armedIconTint, armedClamped)

    val accentColor = MaterialTheme.colorScheme.primary
    val ringTrackColor = accentColor.copy(alpha = if (isDark) 0.22f else 0.16f)

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                alpha = containerAlpha
                scaleX = uniformScale
                scaleY = uniformScale
            }
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
            .clip(CircleShape)
            .background(fillColor)
            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING, enabled = true)
            .dsLiquidPullSpecularRim(
                intensity = (0.55f + 0.55f * armedClamped + 0.18f * clampedOverpull).coerceIn(0f, 1.25f),
                isDark = isDark,
                capsule = false,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (showProgressRing && clampedProgress > 0.04f && armedClamped < 0.96f) {
            val ringFade = (1f - armedClamped).coerceIn(0f, 1f)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeWidth = 2.dp.toPx()
                val inset = strokeWidth * 0.75f
                val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                val arcSize = Size(
                    (this.size.width - inset * 2f).coerceAtLeast(1f),
                    (this.size.height - inset * 2f).coerceAtLeast(1f),
                )
                drawArc(
                    color = ringTrackColor.copy(alpha = ringTrackColor.alpha * ringFade),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = stroke,
                )
                drawArc(
                    color = accentColor.copy(alpha = ringFade),
                    startAngle = -90f,
                    sweepAngle = 360f * clampedProgress,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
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
            size = Size(
                (size.width - strokePx).coerceAtLeast(1f),
                (size.height - strokePx).coerceAtLeast(1f),
            ),
            cornerRadius = CornerRadius(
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
