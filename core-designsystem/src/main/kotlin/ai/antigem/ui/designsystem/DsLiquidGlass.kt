package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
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
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

private const val LUMINANCE_SAMPLE_SIZE = 5
private const val LUMINANCE_SAMPLE_INTERVAL_MS = 2_500L
private const val LUMINANCE_CHANGE_THRESHOLD = 0.02f

/**
 * Periodically downsamples the recorded glass backdrop [source] into a 5x5 GPU copy and estimates
 * perceived luminance (0.3..0.8) so liquid-glass surfaces stay legible over bright or dark content
 * without recomposing on every frame.
 */
@Composable
internal fun rememberDsGlassLuminance(
    source: GraphicsLayer,
    enabled: Boolean = true,
): State<Float> {
    val sample = rememberGraphicsLayer()
    val luminance = remember { Animatable(0.5f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current

    LaunchedEffect(source, sample, enabled, lifecycle, density, layoutDirection) {
        if (!enabled) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val pixels = IntArray(LUMINANCE_SAMPLE_SIZE * LUMINANCE_SAMPLE_SIZE)
            while (isActive) {
                val sourceSize = source.size
                if (sourceSize.width > 0 && sourceSize.height > 0) {
                    val target =
                        try {
                            sample.record(
                                density = density,
                                layoutDirection = layoutDirection,
                                size = IntSize(LUMINANCE_SAMPLE_SIZE, LUMINANCE_SAMPLE_SIZE),
                            ) {
                                scale(
                                    scaleX = LUMINANCE_SAMPLE_SIZE.toFloat() / sourceSize.width,
                                    scaleY = LUMINANCE_SAMPLE_SIZE.toFloat() / sourceSize.height,
                                    pivot = Offset.Zero,
                                ) {
                                    drawLayer(source)
                                }
                            }
                            sample.toImageBitmap().readPixels(pixels)
                            val average =
                                pixels.sumOf { color ->
                                    val r = (color shr 16 and 0xFF) / 255.0
                                    val g = (color shr 8 and 0xFF) / 255.0
                                    val b = (color and 0xFF) / 255.0
                                    0.2126 * r + 0.7152 * g + 0.0722 * b
                                } / pixels.size
                            average.toFloat().coerceIn(0.3f, 0.8f)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Keep last luminance and wait for the next lifecycle start.
                            return@repeatOnLifecycle
                        }
                    if (abs(target - luminance.targetValue) >= LUMINANCE_CHANGE_THRESHOLD) {
                        luminance.animateTo(target, AppMotion.glassLuminanceTween())
                    }
                }
                delay(LUMINANCE_SAMPLE_INTERVAL_MS)
            }
        }
    }
    return luminance.asState()
}

/**
 * Observe-only press/hold interaction state for liquid-glass capsules and interactive cards.
 * Tracks [pressProgress] (0..1) and local [touchPosition] with a juicy Q-弹 spring without
 * consuming pointer events, so wrapped clickable controls and scrollables keep working normally.
 */
class DsGlassInteraction(
    private val animationScope: CoroutineScope,
) {
    private val pressSpec = AppMotion.Springs.liquidGlassPress()
    private val pressAnimation = Animatable(0f, 0.001f)

    val pressProgress: Float get() = pressAnimation.value.coerceIn(0f, 1f)

    var touchPosition by mutableStateOf(Offset.Zero)
        private set

    private var startPosition by mutableStateOf(Offset.Zero)

    val dragOffset: Offset
        get() = touchPosition - startPosition

    suspend fun detectPress(
        pointer: PointerInputScope,
        ignoreConsumed: Boolean = false,
    ) {
        try {
            with(pointer) {
                dsInspectDragGestures(
                    ignoreConsumed = ignoreConsumed,
                    onDragStart = { down ->
                        startPosition = down.position
                        touchPosition = down.position
                        animationScope.launch { pressAnimation.animateTo(1f, pressSpec) }
                    },
                    onDragEnd = {
                        startPosition = touchPosition
                        animationScope.launch { pressAnimation.animateTo(0f, pressSpec) }
                    },
                    onDragCancel = {
                        startPosition = touchPosition
                        animationScope.launch { pressAnimation.animateTo(0f, pressSpec) }
                    },
                ) { change, _ ->
                    touchPosition = change.position
                }
            }
        } finally {
            startPosition = touchPosition
            animationScope.launch { pressAnimation.animateTo(0f, pressSpec) }
        }
    }
}

@Composable
fun rememberDsGlassInteraction(): DsGlassInteraction {
    val scope = rememberCoroutineScope()
    return remember(scope) { DsGlassInteraction(scope) }
}

/**
 * Lightweight 0-blur pointer-following radial glow + optional elastic Q-弹 press scale.
 * Works on any card or capsule regardless of blur/liquid-glass settings, never intercepts clicks
 * or list scrolling, and draws nothing when at rest (`pressProgress <= 0.001f`).
 */
@Composable
fun Modifier.dsTouchGlow(
    shape: Shape,
    enabled: Boolean = true,
    pressedScale: Float = 1f,
    glowRadiusScale: Float = 1.25f,
    interaction: DsGlassInteraction? = null,
    observePointer: Boolean = true,
): Modifier {
    val reducedMotion = LocalReducedMotion.current
    if (!enabled || reducedMotion) return this
    val isDark = isAppInDarkTheme()
    val accent = MaterialTheme.colorScheme.primary
    val activeInteraction = interaction ?: rememberDsGlassInteraction()
    val scaleModifier = if (pressedScale != 1f) {
        Modifier.graphicsLayer {
            val s = lerp(1f, pressedScale, activeInteraction.pressProgress)
            scaleX = s
            scaleY = s
        }
    } else {
        Modifier
    }
    return this
        .then(scaleModifier)
        .drawWithCache {
            val hasSize = size.width > 0f && size.height > 0f
            val clipOutlinePath = if (hasSize) {
                Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
            } else {
                null
            }
            val radius = (size.minDimension * glowRadiusScale).coerceAtLeast(1f)
            onDrawWithContent {
                drawContent()
                val press = activeInteraction.pressProgress
                if (press > 0.001f && clipOutlinePath != null) {
                    val center = activeInteraction.touchPosition
                    clipPath(clipOutlinePath) {
                        if (isDark) {
                            drawRect(
                                brush = Brush.radialGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.16f * press),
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
                                        Color.White.copy(alpha = 0.44f * press),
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
        .then(
            if (observePointer) {
                Modifier.pointerInput(activeInteraction) { activeInteraction.detectPress(this) }
            } else {
                Modifier
            }
        )
}

/**
 * Renders an interactive Kyant liquid-glass surface with vibrancy, luminance-adaptive blur,
 * edge lens refraction, directional rim highlight, adaptive surface veil, and pointer-following
 * press glow + elastic Q-弹 scale.
 *
 * The element MUST be a sibling of the [com.kyant.backdrop.backdrops.layerBackdrop] source.
 */

/**
 * Renders a progressive vertical edge blur + gradient veil on the shared Kyant [Backdrop]
 * (status bar -> row-1 capsules at top, or gesture bar -> composer top edge at bottom),
 * fading smoothly to 0% alpha via [BlendMode.DstIn] so row-2 floating pills stay crisp.
 */
internal fun Modifier.dsDrawProgressiveEdgeBackdrop(
    backdrop: Backdrop,
    edge: DsEdge,
    blurRadius: Dp,
    fadeBrush: Brush,
): Modifier {
    val maskBrush = when (edge) {
        DsEdge.Top -> Brush.verticalGradient(
            0f to Color.Black,
            0.40f to Color.Black,
            0.76f to Color.Black.copy(alpha = 0.44f),
            1f to Color.Transparent,
        )
        DsEdge.Bottom -> Brush.verticalGradient(
            0f to Color.Transparent,
            0.24f to Color.Black.copy(alpha = 0.40f),
            0.60f to Color.Black,
            1f to Color.Black,
        )
    }
    return this
        .graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        }
        .drawBackdrop(
            backdrop = backdrop,
            shape = { RectangleShape },
            shadow = null,
            innerShadow = null,
            highlight = null,
            effects = {
                if (size.width >= 1f && size.height >= 1f) {
                    blur(blurRadius.toPx().coerceAtLeast(0.5f))
                }
            },
            onDrawBackdrop = { drawBackdrop ->
                if (size.width > 0f && size.height > 0f) {
                    drawBackdrop()
                }
            },
            onDrawSurface = {
                if (size.width > 0f && size.height > 0f) {
                    drawRect(brush = fadeBrush)
                    drawRect(brush = maskBrush, blendMode = BlendMode.DstIn)
                }
            },
        )
}

internal fun Modifier.dsDrawInteractiveLiquidGlass(
    isDark: Boolean,
    backdrop: Backdrop,
    layer: GraphicsLayer?,
    luminance: () -> Float,
    shape: Shape,
    interaction: DsGlassInteraction?,
    reducedMotion: Boolean = false,
    pressedScale: Float = 1.07f,
    highlight: Highlight? = null,
    blurScale: Float = 1f,
    minScrim: Float = 0.12f,
    maxScrim: Float = 0.50f,
    lensHeight: Dp? = null,
    lensAmount: Dp? = null,
    innerShadow: InnerShadow? = null,
    plusMode: Boolean = false,
): Modifier {
    val activeInteraction = if (reducedMotion) null else interaction
    val resolvedHighlight = highlight
    return this
        .drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            shadow = null,
            innerShadow = innerShadow?.let { edge -> { edge } },
            highlight = resolvedHighlight?.let { rim -> { rim } },
            effects = {
                if (size.width >= 1f && size.height >= 1f) {
                    val l = (luminance() * 2f - 1f).let { sign(it) * it * it }
                    val press = if (plusMode) activeInteraction?.pressProgress ?: 0f else 0f
                    if (plusMode) {
                        vibrancy()
                        colorControls(
                            brightness = 0.04f,
                            contrast = 1f,
                            saturation = 1.65f,
                        )
                    } else {
                        // Single merged ColorFilter pass (vibrancy() is colorControls(saturation = 1.5f);
                        // stacking both would allocate two separate RenderEffect ColorFilter passes).
                        colorControls(
                            brightness = 0.04f,
                            contrast = 1f,
                            saturation = 1.80f,
                        )
                    }
                    // Standard mode keeps blur and lens geometry invariant across press animations
                    // so the GPU doesn't rebuild the RenderEffect/AGSL chain every frame.
                    // Plus mode clears frost into a crystal-clear convex lens droplet on press with
                    // spherical depth bend and rim chromatic dispersion, then returns to 0 dispersion at rest.
                    val restBlurPx = (
                        if (l > 0f) {
                            lerp(8f.dp.toPx(), 16f.dp.toPx(), l)
                        } else {
                            lerp(8f.dp.toPx(), 2f.dp.toPx(), -l)
                        }
                    ) * blurScale
                    val blurRadiusPx = (
                        if (plusMode && press > 0.001f) {
                            val crystalBlurPx = (restBlurPx * 0.14f).coerceAtMost(1.5f.dp.toPx())
                            lerp(restBlurPx, crystalBlurPx, press)
                        } else {
                            restBlurPx
                        }
                    ).coerceAtLeast(0.5f)
                    blur(blurRadiusPx)
                    // Keep refractionHeight bounded below the medial axis and skip lens refraction
                    // when the surface shrinks below 4px.
                    if (size.minDimension >= 4f) {
                        val maxLens = (size.minDimension * 0.44f).coerceAtLeast(1f)
                        val restLensHeight = (lensHeight?.toPx() ?: (size.minDimension / 4f))
                            .coerceIn(1f, maxLens)
                        val restLensAmount = (lensAmount?.toPx() ?: (size.minDimension / 2f))
                            .coerceAtLeast(1f)
                        val activeOptics = plusMode && press > 0.01f
                        val resolvedLensHeight = if (activeOptics) {
                            val dropletHeight = (size.minDimension * 0.34f).coerceIn(restLensHeight, maxLens)
                            lerp(restLensHeight, dropletHeight, press)
                        } else {
                            restLensHeight
                        }
                        val resolvedLensAmount = if (activeOptics) {
                            val dropletAmount = (size.minDimension * 0.62f)
                                .coerceIn(restLensAmount, 26f.dp.toPx().coerceAtLeast(restLensAmount))
                            lerp(restLensAmount, dropletAmount, press)
                        } else {
                            restLensAmount
                        }
                        lens(
                            refractionHeight = resolvedLensHeight,
                            refractionAmount = resolvedLensAmount,
                            depthEffect = activeOptics,
                            chromaticAberration = activeOptics,
                        )
                    }
                }
            },
            onDrawBackdrop = { drawBackdrop ->
                if (size.width > 0f && size.height > 0f) {
                    drawBackdrop()
                    layer?.record { drawBackdrop() }
                }
            },
            onDrawSurface = {
                if (size.width > 0f && size.height > 0f) {
                    // Native SimpMusic veil: adapts to sampled backdrop luminance (0.12..0.50)
                    // so glass stays rich over bright content without washing out.
                    val lumNorm = ((luminance() - 0.3f) / 0.5f).coerceIn(0f, 1f)
                    val veilColor = if (isDark) Color.Black else Color(0xFFF5F6F8)
                    val effectiveMin = if (isDark || plusMode) minScrim else maxOf(minScrim, 0.22f)
                    val effectiveMax = if (isDark || plusMode) maxScrim else maxOf(maxScrim, 0.56f)
                    val restVeilAlpha = lerp(effectiveMin, effectiveMax, lumNorm)
                    val press = activeInteraction?.pressProgress ?: 0f
                    val veilAlpha = if (plusMode && press > 0f) {
                        restVeilAlpha * (1f - 0.85f * press)
                    } else {
                        restVeilAlpha
                    }
                    drawRect(veilColor.copy(alpha = veilAlpha))
                    if (press > 0f) {
                        if (plusMode) {
                            drawRect(Color.Black.copy(alpha = 0.03f * press))
                            drawRect(
                                color = Color.White.copy(alpha = (if (isDark) 0.08f else 0.12f) * press),
                                blendMode = BlendMode.Plus,
                            )
                        }
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(
                                        alpha = (if (plusMode) {
                                            if (isDark) 0.16f else 0.36f
                                        } else {
                                            if (isDark) 0.20f else 0.42f
                                        }) * press,
                                    ),
                                    Color.Transparent,
                                ),
                                center = activeInteraction?.touchPosition
                                    ?: Offset(size.width / 2f, size.height / 2f),
                                radius = (size.minDimension * if (plusMode) 1.5f else 1.25f).coerceAtLeast(1f),
                            ),
                            blendMode = if (isDark) BlendMode.Plus else BlendMode.SrcOver,
                        )
                    }
                }
            },
            layerBlock = if (activeInteraction != null) {
                {
                    val p = activeInteraction.pressProgress
                    val targetScale = if (plusMode) maxOf(pressedScale, 1.07f) else pressedScale
                    val baseScale = lerp(1f, targetScale, p)
                    if (plusMode && p > 0.001f && size.width > 0f && size.height > 0f) {
                        val drag = activeInteraction.dragOffset
                        val stretchX = (0.025f * tanh((abs(drag.x) / size.width.coerceAtLeast(1f)) * 2.2f)) * p
                        val stretchY = (0.025f * tanh((abs(drag.y) / size.height.coerceAtLeast(1f)) * 2.2f)) * p
                        scaleX = baseScale + stretchX - stretchY * 0.45f
                        scaleY = baseScale + stretchY - stretchX * 0.45f
                    } else {
                        scaleX = baseScale
                        scaleY = baseScale
                    }
                }
            } else {
                null
            },
        )
        .then(
            if (activeInteraction != null) {
                Modifier.pointerInput(activeInteraction) { activeInteraction.detectPress(this) }
            } else {
                Modifier
            },
        )
}

/** Observe-only press/drag inspector that never consumes pointer events. */
internal suspend fun PointerInputScope.dsInspectDragGestures(
    ignoreConsumed: Boolean = false,
    // Cards observe after descendants and parents settle ownership; a clickable can consume up.
    observeConsumedClickRelease: Boolean = false,
    onDragStart: (down: PointerInputChange) -> Unit = {},
    onDragEnd: (change: PointerInputChange) -> Unit = {},
    onDragCancel: () -> Unit = {},
    onDrag: (change: PointerInputChange, dragAmount: Offset) -> Unit,
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val down = awaitFirstDown(requireUnconsumed = false)
        onDragStart(down)
        onDrag(down, Offset.Zero)
        val upEvent = dsTrackDrag(
            pointerId = down.id,
            ignoreConsumed = ignoreConsumed,
            observeConsumedClickRelease = observeConsumedClickRelease,
            onDrag = { onDrag(it, it.positionChange()) },
        )
        if (upEvent == null) {
            onDragCancel()
        } else {
            onDragEnd(upEvent)
        }
    }
}

private suspend inline fun AwaitPointerEventScope.dsTrackDrag(
    pointerId: PointerId,
    ignoreConsumed: Boolean = false,
    observeConsumedClickRelease: Boolean = false,
    onDrag: (PointerInputChange) -> Unit,
): PointerInputChange? {
    val isPointerUp = currentEvent.changes.fastFirstOrNull { it.id == pointerId }?.pressed != true
    if (isPointerUp) return null
    var pointer = pointerId
    val pass = if (observeConsumedClickRelease) PointerEventPass.Final else PointerEventPass.Main
    while (true) {
        val change = dsAwaitDragOrUp(pointer, pass) ?: return null
        val isUp = change.changedToUpIgnoreConsumed()
        if (!ignoreConsumed && change.isConsumed && !(isUp && observeConsumedClickRelease)) return null
        if (isUp) return change
        onDrag(change)
        pointer = change.id
    }
}

private suspend inline fun AwaitPointerEventScope.dsAwaitDragOrUp(
    pointerId: PointerId,
    pass: PointerEventPass,
): PointerInputChange? {
    var pointer = pointerId
    while (true) {
        val event = awaitPointerEvent(pass)
        val dragEvent = event.changes.fastFirstOrNull { it.id == pointer } ?: return null
        if (dragEvent.changedToUpIgnoreConsumed()) {
            val otherDown = event.changes.fastFirstOrNull { it.pressed }
            if (otherDown == null) {
                return dragEvent
            } else {
                pointer = otherDown.id
            }
        } else if (dragEvent.previousPosition != dragEvent.position) {
            return dragEvent
        }
    }
}
