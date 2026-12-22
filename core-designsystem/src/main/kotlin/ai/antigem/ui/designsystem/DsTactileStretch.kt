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
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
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
    val maxTranslationDp: Float,
    val contentParallax: Float,
    val glowAlphaDark: Float,
    val glowAlphaLight: Float,
    val glowRadiusScale: Float,
) {
    BUTTON(
        maxTranslationDp = 24f,
        contentParallax = 1f,
        glowAlphaDark = 0.18f,
        glowAlphaLight = 0.34f,
        glowRadiusScale = 1.25f,
    ),
    CAPSULE(
        maxTranslationDp = 32f,
        contentParallax = 1f,
        glowAlphaDark = 0.20f,
        glowAlphaLight = 0.38f,
        glowRadiusScale = 1.30f,
    ),
    CARD(
        maxTranslationDp = 14f,
        contentParallax = 1f,
        glowAlphaDark = 0.12f,
        glowAlphaLight = 0.22f,
        glowRadiusScale = 1.15f,
    ),
    JELLY_CARD(
        maxTranslationDp = 44f,
        contentParallax = 1f,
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

    /** Unified FlClash pull-limit calculation capped by [maxPullPx]. */
    fun elasticPullLimit(widthPx: Float, heightPx: Float, maxPullPx: Float): Float {
        val safeMax = maxPullPx.takeIf { it.isFinite() && it > 0f } ?: 0f
        if (safeMax <= 0f) return 0f
        val shortest = minOf(widthPx, heightPx)
        return if (shortest.isFinite() && shortest > 1f) {
            shortest * AppMotion.ElasticPress.PULL_LIMIT_FRACTION
        } else {
            safeMax
        }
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

    /** Radial 2D hyperbolic rubber-band (`c = 0.55`): isotropic across all 360° angles with no diagonal corners. */
    fun rubberBand2D(
        rawX: Float,
        rawY: Float,
        limit: Float,
        gain: Float = AppMotion.ElasticPress.RUBBER_BAND_GAIN,
    ): Offset {
        if (!rawX.isFinite() || !rawY.isFinite() || !limit.isFinite() || limit <= EPSILON || gain <= EPSILON) {
            return Offset.Zero
        }
        val dist = hypot(rawX.toDouble(), rawY.toDouble()).toFloat()
        if (dist <= EPSILON) return Offset.Zero
        val damped = limit * (1f - 1f / (dist * gain / limit + 1f))
        val ratio = damped / dist
        return Offset(rawX * ratio, rawY * ratio)
    }

    /**
     * Continuous 360° finger-following elastic deformation:
     * - Opposite-point anchoring (`pivot = 0.5 - 0.5 * u`) so any pulled edge or corner stretches
     *   toward the finger while the opposite side stays grounded, with C^∞ smoothness across axes.
     * - Continuum 2D strain projection (`dx² - ν·dy²`, `dy² - ν·dx²`) delivering volume-preserving
     *   elongation along the exact pull angle and subtle cross-axis narrowing.
     * - Center-compensated isotropic content layer so typography and icons stay sharp and centered.
     */
    fun computeContinuousStretch(
        lift: Float,
        pullX: Float,
        pullY: Float,
        limitPx: Float,
        widthPx: Float,
        heightPx: Float,
        maxGrowthPx: Float,
        maxStretchFraction: Float = 0.14f,
        poissonRatio: Float = 0.32f,
        followFraction: Float = 0.72f,
        contentParallax: Float = 1f,
    ): DsTactileTransform {
        val safeLift = if (lift.isFinite()) lift.coerceIn(0f, 1.35f) else 0f
        val safePullX = if (pullX.isFinite()) pullX else 0f
        val safePullY = if (pullY.isFinite()) pullY else 0f
        val safeW = if (widthPx.isFinite() && widthPx > EPSILON) widthPx else 0f
        val safeH = if (heightPx.isFinite() && heightPx > EPSILON) heightPx else 0f
        val longestSide = maxOf(safeW, safeH)
        val swell = 1f + safeLift * elasticGrowthOf(longestSide, maxGrowthPx)

        val safeLimit = if (limitPx.isFinite() && limitPx > EPSILON) limitPx else 1f
        val ux = (safePullX / safeLimit).coerceIn(-1f, 1f)
        val uy = (safePullY / safeLimit).coerceIn(-1f, 1f)
        val mag = hypot(ux.toDouble(), uy.toDouble()).toFloat().coerceIn(0f, 1f)

        val pivotX = (0.5f - 0.5f * ux).coerceIn(0f, 1f)
        val pivotY = (0.5f - 0.5f * uy).coerceIn(0f, 1f)

        val scaleX: Float
        val scaleY: Float
        if (mag > EPSILON) {
            val dx = ux / mag
            val dy = uy / mag
            val parallel = maxStretchFraction.coerceAtLeast(0f) * mag
            val nu = poissonRatio.coerceIn(0f, 0.5f)
            val strainX = parallel * (dx * dx - nu * dy * dy)
            val strainY = parallel * (dy * dy - nu * dx * dx)
            scaleX = swell * (1f + strainX)
            scaleY = swell * (1f + strainY)
        } else {
            scaleX = swell
            scaleY = swell
        }

        val shellTx = safePullX * followFraction
        val shellTy = safePullY * followFraction
        // Exact visual center shift of the stretched shell so isotropic inner content tracks centered.
        val centerShiftX = shellTx + (0.5f - pivotX) * safeW * (scaleX - 1f)
        val centerShiftY = shellTy + (0.5f - pivotY) * safeH * (scaleY - 1f)

        return DsTactileTransform(
            shellScaleX = scaleX,
            shellScaleY = scaleY,
            shellTranslationX = shellTx,
            shellTranslationY = shellTy,
            contentScale = swell,
            contentTranslationX = centerShiftX * contentParallax,
            contentTranslationY = centerShiftY * contentParallax,
            pivotX = pivotX,
            pivotY = pivotY,
        )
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
    private val pressInSpec = AppMotion.Springs.elasticPressIn()
    private val releaseSpec = AppMotion.Springs.elasticPressRelease()
    private val releaseXSpec = releaseSpec
    private val releaseYSpec = releaseSpec
    private val scrollCancelSpec = AppMotion.Springs.tactileScrollCancel()

    private val pressAnim = Animatable(0f, 0.001f)
    private val offsetXAnim = Animatable(0f, 0.05f)
    private val offsetYAnim = Animatable(0f, 0.05f)

    private var liveOffsetX by mutableFloatStateOf(0f)
    private var liveOffsetY by mutableFloatStateOf(0f)
    private var isLiveDragging by mutableStateOf(false)

    private var pressJob: Job? = null
    private var offsetJob: Job? = null

    // Preserve natural spring overshoot of FlClash ElasticPress (311 / 0.593 ~10% crest).
    val pressProgress: Float get() = pressAnim.value.coerceAtLeast(0f)
    val offsetX: Float get() = if (isLiveDragging) liveOffsetX else offsetXAnim.value
    val offsetY: Float get() = if (isLiveDragging) liveOffsetY else offsetYAnim.value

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
        offsetJob?.cancel()
        isLiveDragging = false
        liveOffsetX = 0f
        liveOffsetY = 0f
        isActive = false
        animationScope.launch {
            pressAnim.snapTo(0f)
            offsetXAnim.snapTo(0f)
            offsetYAnim.snapTo(0f)
        }
    }

    internal suspend fun detect(pointer: PointerInputScope) {
        val density = pointer.density
        val maxTravelPx = (preset.maxTranslationDp * density).coerceAtLeast(0f)
        var origin = Offset.Zero
        var releaseVx = 0f
        var releaseVy = 0f
        var lastMoveNanos = 0L

        try {
            with(pointer) {
                dsInspectDragGestures(
                    ignoreConsumed = false,
                    observeConsumedClickRelease = true,
                    onDragStart = { down ->
                        origin = down.position
                        touchPosition = down.position
                        releaseVx = 0f
                        releaseVy = 0f
                        lastMoveNanos = System.nanoTime()
                        settleJob?.cancel()
                        pressJob?.cancel()
                        offsetJob?.cancel()
                        isActive = true
                        pressJob = animationScope.launch { pressAnim.animateTo(1f, pressInSpec) }
                    },
                    onDragEnd = { _ ->
                        animateRest(
                            canceled = false,
                            initialVx = releaseVx.coerceIn(-900f, 900f),
                            initialVy = releaseVy.coerceIn(-900f, 900f),
                        )
                        releaseVx = 0f
                        releaseVy = 0f
                        lastMoveNanos = 0L
                    },
                    onDragCancel = {
                        // Parent scrollable or gesture arena claimed the pointer: settle silently.
                        releaseVx = 0f
                        releaseVy = 0f
                        lastMoveNanos = 0L
                        animateRest(canceled = true, initialVx = 0f, initialVy = 0f)
                    },
                ) { change, _ ->
                    touchPosition = change.position
                    val delta = change.position - origin
                    val pullLimit = DsTactilePhysics.elasticPullLimit(
                        widthPx = size.width.toFloat(),
                        heightPx = size.height.toFloat(),
                        maxPullPx = maxTravelPx,
                    )
                    val damped = DsTactilePhysics.rubberBand2D(delta.x, delta.y, pullLimit, gain = 0.65f)
                    val now = System.nanoTime()
                    if (isLiveDragging && lastMoveNanos > 0L) {
                        val dt = ((now - lastMoveNanos) / 1_000_000_000f).coerceIn(0.004f, 0.064f)
                        val instVx = (damped.x - liveOffsetX) / dt
                        val instVy = (damped.y - liveOffsetY) / dt
                        releaseVx = (releaseVx * 0.45f + instVx * 0.55f).coerceIn(-900f, 900f)
                        releaseVy = (releaseVy * 0.45f + instVy * 0.55f).coerceIn(-900f, 900f)
                    }
                    lastMoveNanos = now
                    liveOffsetX = damped.x
                    liveOffsetY = damped.y
                    isLiveDragging = true
                }
            }
        } finally {
            animateRest(canceled = true, initialVx = 0f, initialVy = 0f)
        }
    }

    private fun animateRest(canceled: Boolean, initialVx: Float, initialVy: Float) {
        val startX = if (isLiveDragging) liveOffsetX else offsetXAnim.value
        val startY = if (isLiveDragging) liveOffsetY else offsetYAnim.value
        val spec = if (canceled) scrollCancelSpec else releaseSpec
        settleJob?.cancel()
        pressJob?.cancel()
        offsetJob?.cancel()
        val snapThreshold = AppMotion.ElasticPress.LIFT_SNAP
        val pJob = animationScope.launch {
            if (!canceled && pressAnim.value < snapThreshold) {
                try {
                    pressAnim.animateTo(1f, pressInSpec) {
                        if (value >= snapThreshold) {
                            throw LiftSnapReachedException
                        }
                    }
                } catch (_: LiftSnapReachedException) {
                    // FlClash navigation_dock.dart:827-833: rebound immediately on reaching LIFT_SNAP.
                }
            }
            pressAnim.animateTo(0f, spec, initialVelocity = pressAnim.velocity)
        }
        val xSpec = if (canceled) scrollCancelSpec else releaseXSpec
        val ySpec = if (canceled) scrollCancelSpec else releaseYSpec
        val oJob = animationScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (isLiveDragging) {
                offsetXAnim.snapTo(startX)
                offsetYAnim.snapTo(startY)
                isLiveDragging = false
            }
            coroutineScope {
                launch { offsetXAnim.animateTo(0f, xSpec, initialVelocity = initialVx) }
                launch { offsetYAnim.animateTo(0f, ySpec, initialVelocity = initialVy) }
            }
        }
        pressJob = pJob
        offsetJob = oJob
        settleJob = animationScope.launch {
            pJob.join()
            oJob.join()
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
        val pullLimit = DsTactilePhysics.elasticPullLimit(
            widthPx = size.width,
            heightPx = size.height,
            maxPullPx = preset.maxTranslationDp.dp.toPx(),
        )
        val stretchFraction = when (preset) {
            DsTactilePreset.JELLY_CARD -> 0.11f
            DsTactilePreset.CARD -> 0.06f
            DsTactilePreset.CAPSULE -> 0.12f
            DsTactilePreset.BUTTON -> 0.10f
        }
        val t = DsTactilePhysics.computeContinuousStretch(
            lift = state.pressProgress,
            pullX = state.offsetX,
            pullY = state.offsetY,
            limitPx = pullLimit,
            widthPx = size.width,
            heightPx = size.height,
            maxGrowthPx = AppMotion.ElasticPress.MAX_PRESS_GROWTH_DP.dp.toPx(),
            maxStretchFraction = stretchFraction,
            poissonRatio = if (preset == DsTactilePreset.CARD) 0.24f else 0.32f,
            followFraction = 0.78f,
            contentParallax = preset.contentParallax,
        )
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
            val press = state.pressProgress.coerceIn(0f, 1f)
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
        val pullLimit = DsTactilePhysics.elasticPullLimit(
            widthPx = size.width,
            heightPx = size.height,
            maxPullPx = preset.maxTranslationDp.dp.toPx(),
        )
        val stretchFraction = when (preset) {
            DsTactilePreset.JELLY_CARD -> 0.11f
            DsTactilePreset.CARD -> 0.06f
            DsTactilePreset.CAPSULE -> 0.12f
            DsTactilePreset.BUTTON -> 0.10f
        }
        val t = DsTactilePhysics.computeContinuousStretch(
            lift = state.pressProgress,
            pullX = state.offsetX,
            pullY = state.offsetY,
            limitPx = pullLimit,
            widthPx = size.width,
            heightPx = size.height,
            maxGrowthPx = AppMotion.ElasticPress.MAX_PRESS_GROWTH_DP.dp.toPx(),
            maxStretchFraction = stretchFraction,
            poissonRatio = if (preset == DsTactilePreset.CARD) 0.24f else 0.32f,
            followFraction = 0.78f,
            contentParallax = preset.contentParallax,
        )
        transformOrigin = TransformOrigin.Center
        translationX = t.contentTranslationX
        translationY = t.contentTranslationY
        scaleX = t.contentScale
        scaleY = t.contentScale
    }
}

internal object LiftSnapReachedException : Exception()
