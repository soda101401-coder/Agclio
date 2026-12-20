package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.hypot
import kotlin.math.tanh

/**
 * Calibrated physical profiles for interactive elastic surfaces.
 *
 * Buttons and floating capsules receive firmer tactile travel; scrollable cards stay restrained
 * so long lists never feel floaty or jittery.
 */
enum class DsTactilePreset(
    val pressedScale: Float,
    val maxTranslationDp: Float,
    val dragResistanceDp: Float,
    val maxStretch: Float,
    val pivotInfluence: Float,
    val contentParallax: Float,
    val glowAlphaDark: Float,
    val glowAlphaLight: Float,
    val glowRadiusScale: Float,
) {
    BUTTON(
        pressedScale = 1.045f,
        maxTranslationDp = 24f,
        dragResistanceDp = 38f,
        maxStretch = 0.095f,
        pivotInfluence = 0.30f,
        contentParallax = 0.65f,
        glowAlphaDark = 0.18f,
        glowAlphaLight = 0.34f,
        glowRadiusScale = 1.25f,
    ),
    CAPSULE(
        pressedScale = 1.055f,
        maxTranslationDp = 32f,
        dragResistanceDp = 42f,
        maxStretch = 0.115f,
        pivotInfluence = 0.32f,
        contentParallax = 0.68f,
        glowAlphaDark = 0.20f,
        glowAlphaLight = 0.38f,
        glowRadiusScale = 1.30f,
    ),
    CARD(
        pressedScale = 1.012f,
        maxTranslationDp = 14f,
        dragResistanceDp = 30f,
        maxStretch = 0.045f,
        pivotInfluence = 0.22f,
        contentParallax = 0.65f,
        glowAlphaDark = 0.12f,
        glowAlphaLight = 0.22f,
        glowRadiusScale = 1.15f,
    ),
    JELLY_CARD(
        pressedScale = 1.012f,
        maxTranslationDp = 44f,
        dragResistanceDp = 52f,
        maxStretch = 0.110f,
        pivotInfluence = 0.34f,
        contentParallax = 0.65f,
        glowAlphaDark = 0.14f,
        glowAlphaLight = 0.24f,
        glowRadiusScale = 1.18f,
    );

    internal val isCard: Boolean get() = this == CARD || this == JELLY_CARD
}

internal fun tactileCardPreset(style: PopupMotionStyle): DsTactilePreset? = when (style) {
    PopupMotionStyle.CRISP -> null
    PopupMotionStyle.BOUNCY -> DsTactilePreset.CARD
    PopupMotionStyle.JELLY -> DsTactilePreset.JELLY_CARD
}

/**
 * Per-frame physical transform output split cleanly into an elastic outer shell and an
 * isotropic, parallax-following inner content layer so typography and icons never distort.
 */
internal data class DsTactileTransform(
    val shellTranslationX: Float,
    val shellTranslationY: Float,
    val shellScaleX: Float,
    val shellScaleY: Float,
    val contentTranslationX: Float,
    val contentTranslationY: Float,
    val contentScale: Float,
    val pivotX: Float,
    val pivotY: Float,
)

internal object DsTactilePhysics {
    private const val EPSILON = 1e-4f

    /**
     * Maps raw pointer displacement into isotropic radial rubber-band translation using `tanh`,
     * preventing diagonal pulls from travelling further than cardinal pulls.
     */
    fun rubberBand(
        rawDeltaX: Float,
        rawDeltaY: Float,
        resistancePx: Float,
        maxTravelPx: Float,
    ): Pair<Float, Float> {
        if (!rawDeltaX.isFinite() || !rawDeltaY.isFinite() ||
            resistancePx <= EPSILON || maxTravelPx <= 0f
        ) {
            return 0f to 0f
        }
        val distance = hypot(rawDeltaX.toDouble(), rawDeltaY.toDouble()).toFloat()
        if (distance <= EPSILON) return 0f to 0f
        // UIKit-style hyperbolic rubber band: responsive initial travel, asymptotic ceiling.
        val denom = distance / resistancePx + 1f
        val magnitude = maxTravelPx * (1f - 1f / denom)
        val factor = magnitude / distance
        return (rawDeltaX * factor) to (rawDeltaY * factor)
    }

    /**
     * Computes exact area-preserving shell deformation (`shellScaleX * shellScaleY == baseScale^2`)
     * paired with a strictly isotropic content layer (`contentScale` on both axes) moving at
     * [DsTactilePreset.contentParallax] of the shell displacement.
     */
    fun compute(
        preset: DsTactilePreset,
        pressProgress: Float,
        offsetX: Float,
        offsetY: Float,
        maxTravelPx: Float,
        touchX: Float,
        touchY: Float,
        widthPx: Float,
        heightPx: Float,
    ): DsTactileTransform {
        val press = pressProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val tx = offsetX.takeIf { it.isFinite() } ?: 0f
        val ty = offsetY.takeIf { it.isFinite() } ?: 0f
        val baseScale = lerp(1f, preset.pressedScale, press)

        val travelDist = hypot(tx.toDouble(), ty.toDouble()).toFloat()
        val (nx, ny) = if (travelDist > EPSILON && maxTravelPx > EPSILON) {
            (tx / maxTravelPx).coerceIn(-1f, 1f) to (ty / maxTravelPx).coerceIn(-1f, 1f)
        } else {
            0f to 0f
        }
        // Independent dual-axis stretch with gentle cross-axis squash so 45-degree diagonal pulls deform smoothly.
        val ax = abs(nx) * preset.maxStretch
        val ay = abs(ny) * preset.maxStretch * 1.15f
        val shellScaleX = baseScale * (1f + ax - ay * 0.24f)
        val shellScaleY = baseScale * (1f + ay - ax * 0.20f)

        // Anchor shifts opposite the drag direction so the pulled side visibly elongates toward the finger.
        val pivotX = if (abs(nx) > EPSILON) {
            (0.5f - nx * preset.pivotInfluence).coerceIn(0.15f, 0.85f)
        } else if (widthPx > EPSILON && touchX.isFinite()) {
            val normX = (touchX / widthPx).coerceIn(0f, 1f)
            0.5f + (normX - 0.5f) * (preset.pivotInfluence * 0.45f) * press
        } else {
            0.5f
        }
        val pivotY = if (abs(ny) > EPSILON) {
            (0.5f - ny * preset.pivotInfluence).coerceIn(0.15f, 0.85f)
        } else if (heightPx > EPSILON && touchY.isFinite()) {
            val normY = (touchY / heightPx).coerceIn(0f, 1f)
            0.5f + (normY - 0.5f) * (preset.pivotInfluence * 0.45f) * press
        } else {
            0.5f
        }

        return DsTactileTransform(
            shellTranslationX = tx,
            shellTranslationY = ty,
            shellScaleX = shellScaleX,
            shellScaleY = shellScaleY,
            contentTranslationX = tx * preset.contentParallax,
            contentTranslationY = ty * preset.contentParallax,
            contentScale = baseScale,
            pivotX = pivotX,
            pivotY = pivotY,
        )
    }

    /** Scales raw pointer release velocity down through the rubber-band derivative at rest. */
    fun dampedReleaseVelocity(
        rawVelocityPxPerSec: Float,
        resistancePx: Float,
        maxTravelPx: Float,
    ): Float {
        if (!rawVelocityPxPerSec.isFinite() || resistancePx <= EPSILON || maxTravelPx <= 0f) return 0f
        val gain = (maxTravelPx / resistancePx).coerceIn(0.05f, 0.35f)
        val cap = maxTravelPx * 18f
        return (rawVelocityPxPerSec * gain).coerceIn(-cap, cap)
    }
    /**
     * Carry velocity through the radial rubber band at the current displacement, not its
     * slope at the origin. At large pulls, outward velocity must not kick the card again.
     */
    fun cardReleaseVelocity(
        displacement: Offset,
        velocity: Offset,
        resistancePx: Float,
        maxTravelPx: Float,
    ): Offset {
        val distance = displacement.getDistance()
        val baseGain = maxTravelPx / resistancePx
        val cap = maxTravelPx * 18f
        val damped = if (distance <= EPSILON) {
            velocity * baseGain
        } else {
            val direction = displacement / distance
            val denom = distance / resistancePx + 1f
            val ratio = 1f - 1f / denom
            val parallel = direction * (velocity.x * direction.x + velocity.y * direction.y)
            val perpendicular = velocity - parallel
            parallel * (baseGain / (denom * denom)) +
                perpendicular * (maxTravelPx * ratio / distance)
        }
        return Offset(damped.x.coerceIn(-cap, cap), damped.y.coerceIn(-cap, cap))
    }

    /** FlClash per-axis hyperbolic rubber band (`_rubberBand`, gain = 0.55). */
    fun elasticRubberBandAxis(overshoot: Float, limit: Float): Float {
        if (!overshoot.isFinite() || !limit.isFinite() || limit <= EPSILON) return 0f
        val pull = 1f - 1f / (abs(overshoot) * AppMotion.ElasticPress.RUBBER_BAND_GAIN / limit + 1f)
        return limit * pull * sign(overshoot)
    }

    /** FlClash proportional swell cap (`ElasticPress.growthOf`). */
    fun elasticGrowthOf(longestSidePx: Float, maxGrowthPx: Float): Float {
        if (!longestSidePx.isFinite() || longestSidePx <= EPSILON || !maxGrowthPx.isFinite() || maxGrowthPx <= 0f) {
            return 0f
        }
        return minOf(AppMotion.ElasticPress.PRESS_GROWTH * 2f, maxGrowthPx / longestSidePx)
    }

    /**
     * FlClash `ElasticPress` transform (`_RenderPressTransform`):
     * isotropic lift swell capped at [maxGrowthPx] + per-axis pull stretch (`1 + |pull|/span * 0.5`).
     */
    fun computeElasticPress(
        preset: DsTactilePreset,
        lift: Float,
        pullX: Float,
        pullY: Float,
        widthPx: Float,
        heightPx: Float,
        maxGrowthPx: Float,
    ): DsTactileTransform {
        val safeLift = if (lift.isFinite()) lift.coerceIn(0f, 1.35f) else 0f
        val safePullX = if (pullX.isFinite()) pullX else 0f
        val safePullY = if (pullY.isFinite()) pullY else 0f
        val safeW = if (widthPx.isFinite() && widthPx > EPSILON) widthPx else 0f
        val safeH = if (heightPx.isFinite() && heightPx > EPSILON) heightPx else 0f
        val longestSide = maxOf(safeW, safeH)
        val swell = 1f + safeLift * elasticGrowthOf(longestSide, maxGrowthPx)
        val scaleX = if (safeW > EPSILON) {
            swell * (1f + abs(safePullX) / safeW * AppMotion.ElasticPress.PULL_STRETCH)
        } else swell
        val scaleY = if (safeH > EPSILON) {
            swell * (1f + abs(safePullY) / safeH * AppMotion.ElasticPress.PULL_STRETCH)
        } else swell
        return DsTactileTransform(
            shellScaleX = scaleX,
            shellScaleY = scaleY,
            shellTranslationX = safePullX,
            shellTranslationY = safePullY,
            contentScale = swell,
            contentTranslationX = safePullX * preset.contentParallax,
            contentTranslationY = safePullY * preset.contentParallax,
            pivotX = 0.5f,
            pivotY = 0.5f,
        )
    }
}

/**
 * Observe-only tactile rubber-band interaction state for buttons, capsules, and interactive cards.
 *
 * Tracks press depth, damped drag displacement, touch point, and release velocity without
 * consuming pointer events, so wrapped `clickable`, `LazyColumn`, and `verticalScroll` keep
 * full native priority. When a parent scrollable takes over, the surface returns with a
 * critically damped zero-overshoot spring so scrolling lists stay rock-solid.
 */
@Stable
class DsTactileState internal constructor(
    val preset: DsTactilePreset,
    private val animationScope: CoroutineScope,
) {
    private val isElasticJelly = preset == DsTactilePreset.JELLY_CARD
    private val pressInSpec = if (isElasticJelly) AppMotion.Springs.elasticPressIn() else AppMotion.Springs.tactilePressIn()
    private val dragTrackSpec = if (isElasticJelly) AppMotion.Springs.elasticPressTrack() else AppMotion.Springs.tactileDragTrack()
    private val releaseSpec = if (isElasticJelly) AppMotion.Springs.elasticPressRelease() else AppMotion.Springs.tactileRelease()
    private val releaseXSpec = releaseSpec
    private val releaseYSpec = releaseSpec
    private val scrollCancelSpec = AppMotion.Springs.tactileScrollCancel()

    private val pressAnim = Animatable(0f, 0.001f)
    private val offsetXAnim = Animatable(0f, 0.05f)
    private val offsetYAnim = Animatable(0f, 0.05f)

    private var pressJob: Job? = null
    private var offsetXJob: Job? = null
    private var offsetYJob: Job? = null

    val pressProgress: Float get() = pressAnim.value.coerceIn(0f, 1f)
    val offsetX: Float get() = offsetXAnim.value
    val offsetY: Float get() = offsetYAnim.value

    var touchPosition by mutableStateOf(Offset.Zero)
        private set

    var size by mutableStateOf(IntSize.Zero)
        internal set

    /**
     * True while pressed or snapping back; flips only on gesture start and settle completion so
     * callers elevating `zIndex` never recompose per animation frame.
     */
    var isActive by mutableStateOf(false)
        private set

    private var settleJob: Job? = null

    internal fun resetImmediate() {
        settleJob?.cancel()
        pressJob?.cancel()
        offsetXJob?.cancel()
        offsetYJob?.cancel()
        isActive = false
        animationScope.launch {
            pressAnim.snapTo(0f)
            offsetXAnim.snapTo(0f)
            offsetYAnim.snapTo(0f)
        }
    }

    internal suspend fun detect(pointer: PointerInputScope) {
        val density = pointer.density
        val resistancePx = (preset.dragResistanceDp * density).coerceAtLeast(1f)
        val maxTravelPx = (preset.maxTranslationDp * density).coerceAtLeast(0f)
        val velocityTracker = VelocityTracker()
        var origin = Offset.Zero

        try {
            with(pointer) {
                dsInspectDragGestures(
                    ignoreConsumed = false,
                    observeConsumedClickRelease = preset.isCard,
                    onDragStart = { down ->
                        velocityTracker.resetTracking()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        origin = down.position
                        touchPosition = down.position
                        settleJob?.cancel()
                        pressJob?.cancel()
                        offsetXJob?.cancel()
                        offsetYJob?.cancel()
                        isActive = true
                        pressJob = animationScope.launch { pressAnim.animateTo(1f, pressInSpec) }
                    },
                    onDragEnd = { up ->
                        velocityTracker.addPosition(up.uptimeMillis, up.position)
                        val v = velocityTracker.calculateVelocity()
                        val velocity = if (preset.isCard) {
                            DsTactilePhysics.cardReleaseVelocity(
                                up.position - origin, Offset(v.x, v.y), resistancePx, maxTravelPx,
                            )
                        } else {
                            Offset(
                                DsTactilePhysics.dampedReleaseVelocity(v.x, resistancePx, maxTravelPx),
                                DsTactilePhysics.dampedReleaseVelocity(v.y, resistancePx, maxTravelPx),
                            )
                        }
                        animateRest(canceled = false, initialVx = velocity.x, initialVy = velocity.y)
                    },
                    onDragCancel = {
                        // Parent scrollable or gesture arena claimed the pointer: settle silently.
                        animateRest(canceled = true, initialVx = 0f, initialVy = 0f)
                    },
                ) { change, _ ->
                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                    touchPosition = change.position
                    val delta = change.position - origin
                    val (rx, ry) = if (isElasticJelly) {
                        val shortest = minOf(size.width, size.height).toFloat()
                        val pullLimit = if (shortest > 1f) {
                            (shortest * AppMotion.ElasticPress.PULL_LIMIT_FRACTION).coerceAtMost(maxTravelPx)
                        } else {
                            maxTravelPx
                        }
                        Offset(
                            DsTactilePhysics.elasticRubberBandAxis(delta.x, pullLimit),
                            DsTactilePhysics.elasticRubberBandAxis(delta.y, pullLimit),
                        )
                    } else {
                        DsTactilePhysics.rubberBand(delta.x, delta.y, resistancePx, maxTravelPx)
                    }
                    offsetXJob?.cancel()
                    offsetYJob?.cancel()
                    offsetXJob = animationScope.launch { offsetXAnim.animateTo(rx, dragTrackSpec) }
                    offsetYJob = animationScope.launch { offsetYAnim.animateTo(ry, dragTrackSpec) }
                }
            }
        } finally {
            animateRest(canceled = true, initialVx = 0f, initialVy = 0f)
        }
    }

    private fun animateRest(canceled: Boolean, initialVx: Float, initialVy: Float) {
        val spec = if (canceled) scrollCancelSpec else releaseSpec
        settleJob?.cancel()
        pressJob?.cancel()
        offsetXJob?.cancel()
        offsetYJob?.cancel()
        val snapThreshold = if (isElasticJelly) AppMotion.ElasticPress.LIFT_SNAP else 0.88f
        val pJob = animationScope.launch {
            if (!canceled && pressAnim.value < snapThreshold) {
                pressAnim.animateTo(1f, pressInSpec)
            }
            pressAnim.animateTo(0f, spec)
        }
        val xSpec = if (canceled) scrollCancelSpec else releaseXSpec
        val xJob = animationScope.launch { offsetXAnim.animateTo(0f, xSpec, initialVelocity = initialVx) }
        val ySpec = if (canceled) scrollCancelSpec else releaseYSpec
        val yJob = animationScope.launch { offsetYAnim.animateTo(0f, ySpec, initialVelocity = initialVy) }
        pressJob = pJob
        offsetXJob = xJob
        offsetYJob = yJob
        settleJob = animationScope.launch {
            pJob.join()
            xJob.join()
            yJob.join()
            isActive = false
        }
    }
}

@Composable
fun rememberDsTactileState(preset: DsTactilePreset): DsTactileState {
    val scope = rememberCoroutineScope()
    return remember(scope, preset) { DsTactileState(preset, scope) }
}

/**
 * Attaches observe-only pointer tracking and size measurement for [DsTactileState].
 * Never intercepts clicks or parent scrolling.
 */
@Composable
fun Modifier.dsTactilePointer(
    state: DsTactileState,
    enabled: Boolean = true,
): Modifier {
    val reducedMotion = LocalReducedMotion.current
    val active = enabled && !reducedMotion
    LaunchedEffect(state, active) {
        if (!active) state.resetImmediate()
    }
    if (!active) return this
    return this
        .onSizeChanged { state.size = it }
        .pointerInput(state) { state.detect(this) }
}

/**
 * Applies elastic outer-shell deformation (damped rubber-band travel, exact area-preserving
 * anisotropic stretch, touch-biased pivot, and pointer-following radial glow) in the graphics
 * and draw phases with zero recomposition per frame.
 */
@Composable
fun Modifier.dsTactileShell(
    state: DsTactileState,
    shape: Shape,
    enabled: Boolean = true,
    includeGlow: Boolean = true,
): Modifier {
    val reducedMotion = LocalReducedMotion.current
    if (!enabled || reducedMotion) return this
    val isDark = isAppInDarkTheme()
    val accent = MaterialTheme.colorScheme.primary
    val preset = state.preset

    val transformed = this.graphicsLayer {
        val t = if (preset == DsTactilePreset.JELLY_CARD) {
            DsTactilePhysics.computeElasticPress(
                preset = preset,
                lift = state.pressProgress,
                pullX = state.offsetX,
                pullY = state.offsetY,
                widthPx = size.width,
                heightPx = size.height,
                maxGrowthPx = AppMotion.ElasticPress.MAX_PRESS_GROWTH_DP.dp.toPx(),
            )
        } else {
            val maxTravelPx = preset.maxTranslationDp.dp.toPx()
            DsTactilePhysics.compute(
                preset = preset,
                pressProgress = state.pressProgress,
                offsetX = state.offsetX,
                offsetY = state.offsetY,
                maxTravelPx = maxTravelPx,
                touchX = state.touchPosition.x,
                touchY = state.touchPosition.y,
                widthPx = size.width,
                heightPx = size.height,
            )
        }
        transformOrigin = TransformOrigin(t.pivotX, t.pivotY)
        translationX = t.shellTranslationX
        translationY = t.shellTranslationY
        scaleX = t.shellScaleX
        scaleY = t.shellScaleY
    }

    if (!includeGlow) return transformed

    return transformed.drawWithCache {
        val hasSize = size.width > 0f && size.height > 0f
        val clipOutlinePath = if (hasSize) {
            Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
        } else {
            null
        }
        val radius = (size.minDimension * preset.glowRadiusScale).coerceAtLeast(1f)
        onDrawWithContent {
            drawContent()
            val press = state.pressProgress
            if (press > 0.001f && clipOutlinePath != null) {
                val center = state.touchPosition
                clipPath(clipOutlinePath) {
                    if (isDark) {
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = preset.glowAlphaDark * press),
                                    Color.Transparent,
                                ),
                                center = center,
                                radius = radius,
                            ),
                            blendMode = BlendMode.Plus,
                        )
                    } else {
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = preset.glowAlphaLight * press),
                                    accent.copy(alpha = 0.05f * press),
                                    Color.Transparent,
                                ),
                                center = center,
                                radius = radius,
                            ),
                            blendMode = BlendMode.SrcOver,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Applies strictly isotropic scale + parallax translation to inner labels and icons so they
 * track the outer shell with layered depth while remaining 100% distortion-free.
 */
@Composable
fun Modifier.dsTactileContent(
    state: DsTactileState,
    enabled: Boolean = true,
): Modifier {
    val reducedMotion = LocalReducedMotion.current
    if (!enabled || reducedMotion) return this
    val preset = state.preset
    return this.graphicsLayer {
        val t = if (preset == DsTactilePreset.JELLY_CARD) {
            DsTactilePhysics.computeElasticPress(
                preset = preset,
                lift = state.pressProgress,
                pullX = state.offsetX,
                pullY = state.offsetY,
                widthPx = size.width,
                heightPx = size.height,
                maxGrowthPx = AppMotion.ElasticPress.MAX_PRESS_GROWTH_DP.dp.toPx(),
            )
        } else {
            val maxTravelPx = preset.maxTranslationDp.dp.toPx()
            DsTactilePhysics.compute(
                preset = preset,
                pressProgress = state.pressProgress,
                offsetX = state.offsetX,
                offsetY = state.offsetY,
                maxTravelPx = maxTravelPx,
                touchX = state.touchPosition.x,
                touchY = state.touchPosition.y,
                widthPx = size.width,
                heightPx = size.height,
            )
        }
        transformOrigin = TransformOrigin(t.pivotX, t.pivotY)
        translationX = t.contentTranslationX
        translationY = t.contentTranslationY
        scaleX = t.contentScale
        scaleY = t.contentScale
    }
}
