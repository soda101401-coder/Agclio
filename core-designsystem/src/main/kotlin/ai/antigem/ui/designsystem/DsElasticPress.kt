package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.tanh

/**
 * Pure math for iOS 27 `ElasticPress` (`maxGrowth = 4dp`, `maxPull = 3dp`).
 * Keeps surface deformation subtle and strictly bounded regardless of drag distance.
 */
internal object DsElasticPressPhysics {
    private const val EPSILON = 1e-4f

    fun growthScale(sizePx: Float, maxGrowthPx: Float, progress: Float): Float {
        if (!sizePx.isFinite() || sizePx <= EPSILON || !maxGrowthPx.isFinite() || maxGrowthPx <= 0f) {
            return 1f
        }
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1.25f) ?: 0f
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
        val magnitude = maxPullPx * tanh((dist / resistancePx).toDouble()).toFloat()
        val factor = magnitude / dist
        return (deltaX * factor) to (deltaY * factor)
    }
}

/**
 * Observe-only iOS 27 whole-surface elastic press (`prism_ui` `ElasticPress`).
 *
 * Watches pointer events on [PointerEventPass.Initial] without consuming them so child buttons,
 * menu items, and scroll containers retain full native input priority. While pressed, the surface
 * swells gently by up to [maxGrowth] and tracks drag displacement up to [maxPull] via hyperbolic
 * rubber-banding, then springs back cleanly on release.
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
        val maxPullPx = with(density) { maxPull.toPx() }
        val resistancePx = with(density) { 48.dp.toPx() }
        val scope = rememberCoroutineScope()

        var size by remember { mutableStateOf(IntSize.Zero) }
        val pressAnim = remember { Animatable(0f) }
        val pullXAnim = remember { Animatable(0f) }
        val pullYAnim = remember { Animatable(0f) }

        this
            .onSizeChanged { size = it }
            .pointerInput(enabled, maxPullPx, resistancePx) {
                awaitPointerEventScope {
                    var activePointerId: Long? = null
                    var downPos = Offset.Zero
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val changes = event.changes
                        if (activePointerId == null) {
                            val down = changes.firstOrNull { it.pressed }
                            if (down != null) {
                                activePointerId = down.id.value
                                downPos = down.position
                                scope.launch {
                                    pressAnim.animateTo(1f, Ios27Motion.elasticPressIn())
                                }
                            }
                        } else {
                            val tracked = changes.firstOrNull { it.id.value == activePointerId }
                            if (tracked == null || !tracked.pressed) {
                                activePointerId = null
                                scope.launch {
                                    pressAnim.animateTo(0f, Ios27Motion.elasticPressRelease())
                                }
                                scope.launch {
                                    pullXAnim.animateTo(0f, Ios27Motion.elasticPressRelease())
                                }
                                scope.launch {
                                    pullYAnim.animateTo(0f, Ios27Motion.elasticPressRelease())
                                }
                            } else {
                                val delta = tracked.position - downPos
                                val (tx, ty) = DsElasticPressPhysics.rubberBandPull(
                                    deltaX = delta.x,
                                    deltaY = delta.y,
                                    maxPullPx = maxPullPx,
                                    resistancePx = resistancePx,
                                )
                                scope.launch { pullXAnim.snapTo(tx) }
                                scope.launch { pullYAnim.snapTo(ty) }
                            }
                        }
                    }
                }
            }
            .graphicsLayer {
                val progress = pressAnim.value
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                scaleX = DsElasticPressPhysics.growthScale(w, maxGrowthPx, progress)
                scaleY = DsElasticPressPhysics.growthScale(h, maxGrowthPx, progress)
                translationX = pullXAnim.value
                translationY = pullYAnim.value
            }
    }
}
