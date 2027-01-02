package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.Ios27Motion
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

// Agclio: let a short tap on a mounted surface reach a visible gloss before fading.
private const val TouchEffectTapGlow = 0.24f
private const val TouchEffectTapGlowMs = 32

/**
 * Observe-only FlClash `ElasticPress` (`prism_ui/lib/navigation_dock.dart`) combined with
 * Telegram-iOS `TouchEffect.swift` radial specular press highlight.
 *
 * Tracks press and drag without consuming pointer events, cancelling gracefully whenever a parent
 * scrollable or inner scroll container consumes move events. Uses isotropic swell capped at
 * [maxGrowth] (`growthOf = min(0.25, maxGrowth / longestSide)`) plus per-axis pull stretch and
 * a fixed radial white gloss clipped to [highlightShape], when supplied (`120ms` in / `220ms` out).
 */
@Composable
fun Modifier.dsElasticPress(
    enabled: Boolean = true,
    maxGrowth: Dp = Ios27Motion.ElasticPressMaxGrowth,
    maxPull: Dp = Ios27Motion.ElasticPressMaxPull,
    highlightShape: Shape? = null,
): Modifier {
    val reducedMotion = AgclioDesign.reducedMotion
    if (!enabled || reducedMotion) return this
    return composed {
        val density = LocalDensity.current
        val isDark = isAppInDarkTheme()
        val maxGrowthPx = with(density) { maxGrowth.toPx() }
        val maxPullFallbackPx = with(density) { maxPull.toPx() }
        val highlightRadiusPx = with(density) { (Ios27Motion.TouchEffectHighlightDiameter * 0.5f).toPx() }
        val scope = rememberCoroutineScope()
        val touchEffect = highlightShape != null
        val liftIn = remember(touchEffect) {
            if (touchEffect) Ios27Motion.touchEffectLiftSpring(tracking = true) else Ios27Motion.elasticPressIn()
        }
        val liftOut = remember(touchEffect) {
            if (touchEffect) Ios27Motion.touchEffectLiftSpring(tracking = false) else Ios27Motion.elasticPressRelease()
        }

        val sizeRef = remember { androidx.compose.ui.node.Ref<IntSize>() }
        var touchPos by remember { mutableStateOf(Offset.Unspecified) }
        val pressAnim = remember { Animatable(0f, 0.001f) }
        val pullXAnim = remember { Animatable(0f, 0.05f) }
        val pullYAnim = remember { Animatable(0f, 0.05f) }
        val highlightAlphaAnim = remember { Animatable(0f, 0.005f) }
        var livePullX by remember { mutableFloatStateOf(0f) }
        var livePullY by remember { mutableFloatStateOf(0f) }
        var isLiveDragging by remember { mutableStateOf(false) }

        this
            .onSizeChanged { sizeRef.value = it }
            .pointerInput(enabled, maxPullFallbackPx, touchEffect) {
                var pressJob: Job? = null
                var pullJob: Job? = null
                var highlightJob: Job? = null
                var releaseVx = 0f
                var releaseVy = 0f
                var lastMoveNanos = 0L

                fun release(canceled: Boolean) {
                    val startX = if (isLiveDragging) livePullX else pullXAnim.value
                    val startY = if (isLiveDragging) livePullY else pullYAnim.value
                    val vx = if (canceled) 0f else releaseVx.coerceIn(-900f, 900f)
                    val vy = if (canceled) 0f else releaseVy.coerceIn(-900f, 900f)
                    releaseVx = 0f
                    releaseVy = 0f
                    lastMoveNanos = 0L
                    pressJob?.cancel()
                    pullJob?.cancel()
                    highlightJob?.cancel()
                    val spec = if (canceled) AppMotion.Springs.tactileScrollCancel() else liftOut
                    pressJob = scope.launch {
                        if (!touchEffect && !canceled && pressAnim.value < AppMotion.ElasticPress.LIFT_SNAP) {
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
                        pressAnim.animateTo(0f, spec, initialVelocity = if (touchEffect && !canceled) 0f else pressAnim.velocity)
                    }
                    pullJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        if (isLiveDragging) {
                            pullXAnim.snapTo(startX)
                            pullYAnim.snapTo(startY)
                            isLiveDragging = false
                        }
                        coroutineScope {
                            launch { pullXAnim.animateTo(0f, spec, initialVelocity = vx) }
                            launch { pullYAnim.animateTo(0f, spec, initialVelocity = vy) }
                        }
                    }
                    if (touchEffect) {
                        highlightJob = scope.launch {
                            if (!canceled && highlightAlphaAnim.value < TouchEffectTapGlow) {
                                highlightAlphaAnim.animateTo(TouchEffectTapGlow, tween(TouchEffectTapGlowMs, easing = Ios27Motion.TouchEffectEaseOut))
                            }
                            highlightAlphaAnim.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis = Ios27Motion.TouchEffectFadeOutMs,
                                    easing = Ios27Motion.TouchEffectEaseInOut,
                                ),
                            )
                        }
                    }
                }

                awaitPointerEventScope {
                    var activePointerId: Long? = null
                    var downPos = Offset.Zero
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val changes = event.changes
                        if (activePointerId == null) {
                            val down = changes.firstOrNull { it.pressed && !it.previousPressed }
                            if (down != null) {
                                activePointerId = down.id.value
                                downPos = down.position
                                if (touchEffect) touchPos = down.position
                                releaseVx = 0f
                                releaseVy = 0f
                                lastMoveNanos = System.nanoTime()
                                pressJob?.cancel()
                                pullJob?.cancel()
                                highlightJob?.cancel()
                                pressJob = scope.launch {
                                    pressAnim.animateTo(1f, liftIn, initialVelocity = if (touchEffect) 0f else pressAnim.velocity)
                                }
                                if (touchEffect) {
                                    highlightJob = scope.launch {
                                        highlightAlphaAnim.animateTo(
                                            targetValue = 1f,
                                            animationSpec = tween(
                                                durationMillis = Ios27Motion.TouchEffectFadeInMs,
                                                easing = Ios27Motion.TouchEffectEaseOut,
                                            ),
                                        )
                                    }
                                }
                            }
                        } else {
                            val tracked = changes.firstOrNull { it.id.value == activePointerId }
                            if (tracked == null || !tracked.pressed) {
                                activePointerId = null
                                release(canceled = tracked == null)
                            } else if (tracked.isConsumed && tracked.previousPosition != tracked.position) {
                                // Scroll container claimed the drag: settle silently without pulling the card.
                                activePointerId = null
                                release(canceled = true)
                            } else if (tracked.previousPosition != tracked.position) {
                                if (touchEffect) touchPos = tracked.position
                                val delta = tracked.position - downPos
                                val limit = DsTactilePhysics.elasticPullLimit(
                                    widthPx = (sizeRef.value?.width ?: 0).toFloat(),
                                    heightPx = (sizeRef.value?.height ?: 0).toFloat(),
                                    maxPullPx = maxPullFallbackPx,
                                )
                                val damped = DsTactilePhysics.rubberBand2D(delta.x, delta.y, limit, gain = 0.65f)
                                val now = System.nanoTime()
                                if (isLiveDragging && lastMoveNanos > 0L) {
                                    val dt = ((now - lastMoveNanos) / 1_000_000_000f).coerceIn(0.004f, 0.064f)
                                    val instVx = (damped.x - livePullX) / dt
                                    val instVy = (damped.y - livePullY) / dt
                                    releaseVx = (releaseVx * 0.45f + instVx * 0.55f).coerceIn(-900f, 900f)
                                    releaseVy = (releaseVy * 0.45f + instVy * 0.55f).coerceIn(-900f, 900f)
                                }
                                lastMoveNanos = now
                                livePullX = damped.x
                                livePullY = damped.y
                                isLiveDragging = true
                            }
                        }
                    }
                }
            }
            .graphicsLayer {
                val measured = sizeRef.value ?: IntSize.Zero
                val w = measured.width.toFloat()
                val h = measured.height.toFloat()
                val limit = DsTactilePhysics.elasticPullLimit(
                    widthPx = w,
                    heightPx = h,
                    maxPullPx = maxPullFallbackPx,
                )
                val activePullX = if (isLiveDragging) livePullX else pullXAnim.value
                val activePullY = if (isLiveDragging) livePullY else pullYAnim.value
                val t = DsTactilePhysics.computeContinuousStretch(
                    lift = pressAnim.value,
                    pullX = activePullX,
                    pullY = activePullY,
                    limitPx = limit,
                    widthPx = w,
                    heightPx = h,
                    maxGrowthPx = maxGrowthPx,
                    maxStretchFraction = 0.11f,
                    poissonRatio = 0.30f,
                    followFraction = 0.78f,
                )
                transformOrigin = TransformOrigin(t.pivotX, t.pivotY)
                scaleX = t.shellScaleX
                scaleY = t.shellScaleY
                translationX = t.shellTranslationX
                translationY = t.shellTranslationY
            }
            .then(
                if (highlightShape != null) {
                    Modifier.drawWithCache {
                        val outline = Path().apply { addOutline(highlightShape.createOutline(this@drawWithCache.size, layoutDirection, this@drawWithCache)) }
                        // Fixed gradient geometry; draw-only translation follows the pointer without rebuilding the shader.
                        val stops = Array(8) { index ->
                            if (index == 0) 0f to Color.White
                            else {
                                val t = (index - 1) / 6f
                                (0.5f + 0.5f * t) to Color.White.copy(
                                    alpha = 0.5f * (1f - Ios27Motion.TouchEffectEaseInOut.transform(t)),
                                )
                            }
                        }
                        val radius = highlightRadiusPx.coerceAtLeast(1f)
                        val brush = Brush.radialGradient(*stops, center = Offset.Zero, radius = radius)
                        // Telegram peak is 0.10; retain the app's softer 0.08 on light surfaces.
                        val peak = if (isDark) 0.10f else 0.08f
                        onDrawWithContent {
                            drawContent()
                            val glow = highlightAlphaAnim.value.coerceIn(0f, 1f)
                            val center = touchPos
                            if (glow > 0.005f && center != Offset.Unspecified && highlightRadiusPx > 1f) {
                                clipPath(outline) {
                                    translate(center.x, center.y) {
                                        drawCircle(brush, radius = radius, center = Offset.Zero, alpha = peak * glow, blendMode = BlendMode.Screen)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
    }
}
