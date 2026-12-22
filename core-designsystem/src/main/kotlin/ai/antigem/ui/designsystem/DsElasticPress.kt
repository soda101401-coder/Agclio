package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.Ios27Motion
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Job
import kotlin.math.hypot
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Pure math helpers for `dsElasticPress`, unified onto FlClash `ElasticPress` formulas
 * (`DsTactilePhysics.elasticGrowthOf` + `DsTactilePhysics.elasticRubberBandAxis`).
 */
internal object DsElasticPressPhysics {
    private const val EPSILON = 1e-4f

    fun growthScale(sizePx: Float, maxGrowthPx: Float, progress: Float): Float {
        if (!sizePx.isFinite() || sizePx <= EPSILON || !maxGrowthPx.isFinite() || maxGrowthPx <= 0f) {
            return 1f
        }
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1.35f) ?: 0f
        return 1f + (maxGrowthPx / sizePx) * clamped
    }

    fun rubberBandPull(
        deltaX: Float,
        deltaY: Float,
        maxPullPx: Float,
        resistancePx: Float = 48f,
    ): Pair<Float, Float> {
        if (!deltaX.isFinite() || !deltaY.isFinite() ||
            !maxPullPx.isFinite() || maxPullPx <= 0f ||
            !resistancePx.isFinite() || resistancePx <= EPSILON
        ) {
            return 0f to 0f
        }
        val dist = hypot(deltaX.toDouble(), deltaY.toDouble()).toFloat()
        if (dist <= EPSILON) return 0f to 0f
        val pulled = DsTactilePhysics.elasticRubberBandAxis(dist, maxPullPx)
        val scale = pulled / dist
        return (deltaX * scale) to (deltaY * scale)
    }
}

/**
 * Observe-only FlClash `ElasticPress` modifier (`prism_ui/lib/navigation_dock.dart`).
 *
 * Tracks press and drag without consuming pointer events, cancelling gracefully whenever a parent
 * scrollable or inner scroll container consumes move events. Uses isotropic swell capped at
 * [maxGrowth] (`growthOf = min(0.25, maxGrowth / longestSide)`) plus per-axis pull stretch.
 */
@Composable
fun Modifier.dsElasticPress(
    enabled: Boolean = true,
    maxGrowth: Dp = Ios27Motion.ElasticPressMaxGrowth,
    maxPull: Dp = Ios27Motion.ElasticPressMaxPull,
): Modifier {
    val reducedMotion = AgclioDesign.reducedMotion
    if (!enabled || reducedMotion) return this
    return composed {
        val density = LocalDensity.current
        val maxGrowthPx = with(density) { maxGrowth.toPx() }
        val maxPullFallbackPx = with(density) { maxPull.toPx() }
        val scope = rememberCoroutineScope()

        var size by remember { mutableStateOf(IntSize.Zero) }
        val pressAnim = remember { Animatable(0f, 0.001f) }
        val pullXAnim = remember { Animatable(0f, 0.05f) }
        val pullYAnim = remember { Animatable(0f, 0.05f) }

        this
            .onSizeChanged { size = it }
            .pointerInput(enabled, maxPullFallbackPx) {
                var pressJob: Job? = null
                var pullXJob: Job? = null
                var pullYJob: Job? = null

                fun release(canceled: Boolean) {
                    pressJob?.cancel()
                    pullXJob?.cancel()
                    pullYJob?.cancel()
                    val spec = if (canceled) AppMotion.Springs.tactileScrollCancel() else Ios27Motion.elasticPressRelease()
                    pressJob = scope.launch {
                        if (!canceled && pressAnim.value < AppMotion.ElasticPress.LIFT_SNAP) {
                            try {
                                pressAnim.animateTo(1f, Ios27Motion.elasticPressIn()) {
                                    if (value >= AppMotion.ElasticPress.LIFT_SNAP) {
                                        throw LiftSnapReachedException
                                    }
                                }
                            } catch (_: LiftSnapReachedException) {
                                // FlClash navigation_dock.dart:827-833: rebound immediately on reaching LIFT_SNAP.
                            }
                        }
                        pressAnim.animateTo(0f, spec, initialVelocity = pressAnim.velocity)
                    }
                    pullXJob = scope.launch { pullXAnim.animateTo(0f, spec) }
                    pullYJob = scope.launch { pullYAnim.animateTo(0f, spec) }
                }

                awaitPointerEventScope {
                    var activePointerId: Long? = null
                    var downPos = Offset.Zero
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val changes = event.changes
                        if (activePointerId == null) {
                            val down = changes.firstOrNull { it.pressed }
                            if (down != null) {
                                activePointerId = down.id.value
                                downPos = down.position
                                pressJob?.cancel()
                                pullXJob?.cancel()
                                pullYJob?.cancel()
                                pressJob = scope.launch {
                                    pressAnim.animateTo(1f, Ios27Motion.elasticPressIn())
                                }
                            }
                        } else {
                            val tracked = changes.firstOrNull { it.id.value == activePointerId }
                            if (tracked == null || !tracked.pressed) {
                                activePointerId = null
                                release(canceled = false)
                            } else if (tracked.isConsumed && tracked.previousPosition != tracked.position) {
                                // Scroll container claimed the drag: settle silently without pulling the card.
                                activePointerId = null
                                release(canceled = true)
                            } else {
                                val delta = tracked.position - downPos
                                val shortest = minOf(size.width, size.height).toFloat()
                                val limit = if (shortest > 1f) {
                                    shortest * AppMotion.ElasticPress.PULL_LIMIT_FRACTION
                                } else {
                                    maxPullFallbackPx
                                }
                                val tx = DsTactilePhysics.elasticRubberBandAxis(delta.x, limit)
                                val ty = DsTactilePhysics.elasticRubberBandAxis(delta.y, limit)
                                pullXJob?.cancel()
                                pullYJob?.cancel()
                                val trackSpec = Ios27Motion.elasticPressTrack()
                                pullXJob = scope.launch { pullXAnim.animateTo(tx, trackSpec) }
                                pullYJob = scope.launch { pullYAnim.animateTo(ty, trackSpec) }
                            }
                        }
                    }
                }
            }
            .graphicsLayer {
                val lift = pressAnim.value.coerceAtLeast(0f)
                val pullX = pullXAnim.value
                val pullY = pullYAnim.value
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                val longest = maxOf(w, h)
                val swell = 1f + lift * DsTactilePhysics.elasticGrowthOf(longest, maxGrowthPx)
                transformOrigin = TransformOrigin.Center
                scaleX = if (w > 1e-4f) swell * (1f + abs(pullX) / w * AppMotion.ElasticPress.PULL_STRETCH) else swell
                scaleY = if (h > 1e-4f) swell * (1f + abs(pullY) / h * AppMotion.ElasticPress.PULL_STRETCH) else swell
                translationX = pullX
                translationY = pullY
            }
    }
}
