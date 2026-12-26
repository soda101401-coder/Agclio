package ai.antigem.ui.designsystem

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import ai.antigem.theme.DsSurfaceLevel
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.LocalSurfaceLevel
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The real visible control's draw layer, left in its original layout and hit target. */
class DsFluidPopupTrigger internal constructor(internal val layer: GraphicsLayer) {
    internal var bounds by mutableStateOf<IntRect?>(null)
    internal var recorded by mutableStateOf(false)
    internal var represented by mutableStateOf(false)
    internal var takenOver by mutableStateOf(false)
    internal var activePart by mutableStateOf<IntRect?>(null)
    internal var remapTouches = false
    internal var hitMap: PopupFluidHitMap? = null
    val retainsPopup: Boolean get() = represented

    /** Maps carried touch in the current drawing back to the ordinary menu layout. */
    fun mapCarriedTouch(point: Offset?): Offset? =
        if (point == null || !remapTouches) point else hitMap?.map(point)
}

@Composable
fun rememberDsFluidPopupTrigger(): DsFluidPopupTrigger {
    val layer = rememberGraphicsLayer()
    return remember(layer) { DsFluidPopupTrigger(layer) }
}

@Composable
fun Modifier.dsFluidPopupTrigger(trigger: DsFluidPopupTrigger, enabled: Boolean = true): Modifier {
    if (!enabled) return this
    DisposableEffect(trigger) {
        onDispose {
            trigger.bounds = null
            trigger.recorded = false
            trigger.represented = false
            trigger.takenOver = false
            trigger.activePart = null
            trigger.remapTouches = false
            trigger.hitMap = null
        }
    }
    return onGloballyPositioned { coordinates ->
        val p = coordinates.positionInWindow()
        val x = p.x.roundToInt()
        val y = p.y.roundToInt()
        trigger.bounds = IntRect(x, y, x + coordinates.size.width, y + coordinates.size.height)
    }.drawWithContent {
        // Always record the latest control appearance; hide it in the host window once the popup
        // window has committed its first frame so there is neither an empty hole nor a double-button ghost.
        trigger.layer.record { this@drawWithContent.drawContent() }
        trigger.layer.alpha = 1f
        if (!trigger.takenOver) {
            drawLayer(trigger.layer)
        } else {
            val whole = trigger.bounds
            val part = trigger.activePart
            if (whole != null && part != null && whole != part) {
                clipRect(
                    (part.left - whole.left).toFloat(), (part.top - whole.top).toFloat(),
                    (part.right - whole.left).toFloat(), (part.bottom - whole.top).toFloat(),
                    clipOp = ClipOp.Difference,
                ) { drawLayer(trigger.layer) }
            }
        }
        if (!trigger.recorded) trigger.recorded = true
    }
}

internal data class PopupFluidSpace(val top: Int, val bottom: Int) {
    val vertical get() = top + bottom
    companion object { val None = PopupFluidSpace(0, 0) }

    fun bodySize(size: IntSize) = IntSize(size.width, (size.height - vertical).coerceAtLeast(0))
    fun windowOffset(bodyOffset: IntOffset) = IntOffset(bodyOffset.x, bodyOffset.y - top)
}

internal data class PopupFluidPlacement(val control: Rect, val body: Rect, val origin: IntOffset)

internal data class PopupFluidHitMap(val from: Rect, val to: Rect, val screen: Offset) {
    fun map(screenPoint: Offset): Offset? {
        val local = screenPoint - screen
        if (!from.contains(local)) return null
        val scale = from.width / to.width.coerceAtLeast(1f)
        return screen + to.topLeft + (local - from.topLeft) / scale.coerceAtLeast(.01f)
    }
}

internal data class PopupFluidSample(
    val pose: PopupFluidPose,
    val origin: IntOffset,
    val handoff: PopupFluidHandoff? = null,
) {
    private fun offsetTo(target: IntOffset) =
        Offset((origin.x - target.x).toFloat(), (origin.y - target.y).toFloat())

    fun at(target: IntOffset): PopupFluidPose {
        val delta = offsetTo(target)
        return pose.copy(platter = pose.platter.translate(delta), drop = pose.drop.translate(delta))
    }

    fun handoffAt(target: IntOffset): PopupFluidHandoff? = handoff?.translate(offsetTo(target))
}

internal fun popupFluidPlacement(
    source: IntRect,
    realWindow: IntOffset,
    bodySize: IntSize,
    space: PopupFluidSpace,
    shadow: Int,
): PopupFluidPlacement? {
    if (source.width <= 0 || source.height <= 0 ||
        bodySize.width <= shadow * 2 || bodySize.height <= shadow * 2) return null
    return PopupFluidPlacement(
        Rect((source.left - realWindow.x).toFloat(), (source.top - realWindow.y).toFloat(),
            (source.right - realWindow.x).toFloat(), (source.bottom - realWindow.y).toFloat()),
        Rect(shadow.toFloat(), (space.top + shadow).toFloat(),
            (bodySize.width - shadow).toFloat(), (space.top + bodySize.height - shadow).toFloat()),
        realWindow,
    )
}

// The existing floating surface only drops its own paint while the shared silhouette is drawn.
internal val LocalFluidPopupBody = compositionLocalOf<Boolean?> { null }

@Composable
internal fun DsFluidPopupWindowBody(
    trigger: DsFluidPopupTrigger,
    expanded: Boolean,
    placement: PopupFluidPlacement?,
    space: PopupFluidSpace,
    radius: Dp,
    onDismissRequest: () -> Unit,
    onClosed: (() -> Unit)? = null,
    onSourceTap: ((IntOffset) -> Boolean)? = null,
    sameWindow: Boolean = false,
    slide: DsPopupSlideMenu? = null,
    content: @Composable () -> Unit,
) = key(trigger) {
    val density = LocalDensity.current
    val densityValue = density.density
    val radiusPx = with(density) { radius.toPx() }
    val top = with(density) { space.top.toDp() }
    val bottom = with(density) { space.bottom.toDp() }
    var seconds by remember { mutableFloatStateOf(0f) }
    val bodyLayer = rememberGraphicsLayer()
    val maskPath = remember { Path() }
    val sourceMask = remember { Path() }
    val sourcePaint = remember { Paint() }
    val blurs = remember { mutableMapOf<Int, RenderEffect>() }
    val shader = remember { RuntimeShader(FluidPopupGlassShader) }
    val brush = remember(shader) { ShaderBrush(shader) }
    val fixedDark = LocalDarkWorkspaceUi.current
    val isDark = isAppInDarkTheme() || fixedDark
    val surfaceBase = dsElevatedFloatingSurfaceColor()
    val base = surfaceBase.let {
        if (fixedDark) it.copy(alpha = 1f) else dsExpandedSurfaceColor(base = it, isDark = isDark)
    }
    val hairline = dsPrismHairlineAlphas(isDark, DsSurfaceRimTier.FLOATING)
    val bevelAlpha = dsFloatingBevelTopAlpha(isDark, DsSurfaceRimTier.FLOATING)
    var opening by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    var settledOpen by remember { mutableStateOf(false) }
    val frostedBackdrop = LocalFluidOverlayBackdrop.current ?: dsFrostedCardBackdrop()
    val frostedLayer = if (frostedBackdrop != null) rememberGraphicsLayer() else null
    val frostedBase = dsGroupedCardColor()
    val maskPaint = remember { Paint() }
    var interrupted by remember { mutableStateOf(false) }
    var initial by remember { mutableStateOf<PopupFluidSample?>(null) }
    val lastDrawn = remember { arrayOfNulls<PopupFluidSample>(1) }
    val capturedBodySize = remember { arrayOfNulls<IntSize>(1) }
    val shadowSpec = dsSoftPopoverShadowSpec(isDark)
    val rimSpec = dsActivePanelOpticalRimSpec(isDark)
    val shadowElevationStrength = (DsMaterialPreset.popoverShadowElevation.resolve(isDark) / 16.dp).coerceIn(0.35f, 1f)
    var popupScreen by remember { mutableStateOf<Offset?>(null) }
    var popupHeight by remember { mutableStateOf(0) }
    val ready = placement != null && trigger.recorded
    val dismiss by rememberUpdatedState(onDismissRequest)
    val closeAction by rememberUpdatedState(onClosed)
    val sourceTap by rememberUpdatedState(onSourceTap)
    val currentPlacement by rememberUpdatedState(placement)
    val currentSpace by rememberUpdatedState(space)
    fun tapBand(point: Offset, lower: Boolean) {
        val origin = currentPlacement?.origin
        if (origin != null) {
            val bandY = if (lower) (popupHeight - currentSpace.bottom).coerceAtLeast(0) else 0
            val mapped = IntOffset(origin.x + point.x.roundToInt(), origin.y + bandY + point.y.roundToInt())
            if (sourceTap?.invoke(mapped) == true) return
        }
        dismiss()
    }
    DisposableEffect(trigger) {
        onDispose {
            trigger.represented = false
            trigger.takenOver = false
            trigger.remapTouches = false
            trigger.hitMap = null
        }
    }
    LaunchedEffect(expanded, ready, trigger) {
        if (!ready) {
            if (!expanded && !trigger.represented) closeAction?.invoke()
            return@LaunchedEffect
        }
        if (!expanded && !trigger.represented) {
            closeAction?.invoke()
            return@LaunchedEffect
        }
        val p = placement
        val overlaps = popupFluidOverlapsAnchor(p.control, p.body)
        val wasMoving = moving
        val from = popupFluidResolveStartPose(
            lastDrawn = lastDrawn[0],
            settledOpen = settledOpen,
            placement = p,
            radiusPx = radiusPx,
            density = densityValue,
        )
        // Reuse the last actually displayed body, including interruption from settled open.
        // Fresh opening needs a body capture, but close must not snapshot disabled rows.
        if (!wasMoving && !settledOpen) {
            capturedBodySize[0] = null
        }
        val isMidFlightInterrupt = wasMoving && lastDrawn[0] != null
        // bodyAlpha alone says nothing about the visible glass/shadow/source.
        // Skip only when no frame of the new shell was actually painted.
        val closedBeforeVisibleOpen = !expanded && !settledOpen && lastDrawn[0] == null
        trigger.remapTouches = true
        Snapshot.withMutableSnapshot {
            seconds = 0f
            opening = expanded
            interrupted = isMidFlightInterrupt
            initial = from
            settledOpen = false
            moving = true
            trigger.represented = true
            if (sameWindow && !closedBeforeVisibleOpen) {
                // Same-window overlay commits in the exact same VSync as the host trigger,
                // so takeover is atomic with zero 1-frame cross-window handoff latency.
                trigger.takenOver = true
            }
        }
        val duration = (if (expanded) POPUP_FLUID_OPEN_MS else POPUP_FLUID_CLOSE_MS) / 1000f
        if (!closedBeforeVisibleOpen) {
            val start = if (!sameWindow && !trigger.takenOver) {
                // Cross-window fallback (e.g. Dialog): wait one frame before hiding host trigger.
                withFrameNanos { it }
                trigger.takenOver = true
                withFrameNanos { it }
            } else {
                withFrameNanos { it }
            }
            while (seconds < duration) {
                seconds = withFrameNanos { ((it - start) / 1_000_000_000f).coerceAtMost(duration) }
            }
        } else {
            seconds = duration
        }
        if (!sameWindow) {
            if (!expanded || !overlaps) {
                trigger.takenOver = false
                withFrameNanos { it }
            } else {
                trigger.takenOver = true
            }
        }
        Snapshot.withMutableSnapshot {
            moving = false
            settledOpen = expanded
            if (!expanded) {
                lastDrawn[0] = null
                trigger.represented = false
                trigger.takenOver = false
            } else {
                trigger.takenOver = overlaps
            }
        }
        trigger.remapTouches = false
        trigger.hitMap = null
        if (!expanded) closeAction?.invoke()
    }

    val activeVisible = ready && (moving || (expanded && trigger.represented))
    Box(
        Modifier.onGloballyPositioned {
            popupScreen = it.localToScreen(Offset.Zero).takeIf { p -> p.x.isFinite() && p.y.isFinite() }
            popupHeight = it.size.height
        }.then(if (slide != null) Modifier.dsPopupSlideTracking(
            slide.controller, expanded, slide.carryState, slide.scrollState,
            fluid = trigger, fluidBounds = placement?.body, onInvalidRelease = slide.onDismiss,
            directInputEnabled = expanded && settledOpen,
            observeOnly = slide.observeOnly,
        ) else Modifier),
    ) {
        // Layer 0 (recorder): always records the live frosted backdrop BEFORE Layer 1 composites it,
        // so opening frame 1, mid-flight frames, settled open, and closing never lag or go stale.
        if (frostedLayer != null && activeVisible) {
            Box(
                Modifier.matchParentSize()
                    .drawWithContent {
                        frostedLayer.record { this@drawWithContent.drawContent() }
                    }
                    .dsFrostedSurface(frostedBackdrop, RectangleShape, frostedBase, isDark, rim = false),
            )
        }
        // Layer 1 (single unified renderer): draws backdrop, shadow, optical rim, card content, and
        // anchor droplet atomically in one draw pass across opening, settled open, and closing.
        val bodyHit = if (!moving) Modifier else Modifier.pointerInput(Unit) {
            // The laid-out rows are not hit at their final coordinates while the visible menu moves.
            // Carried long presses and source-band taps are handled separately.
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
        Box(
            // Parent keeps the untransformed pointer frame; this one layer moves the
            // glass, rim, shadow, rows and row hit positions as a single surface.
            (if (slide != null && placement != null) Modifier.dsPopupOvershootStretch(
                slide.controller, expanded || trigger.represented, RoundedCornerShape(radius), fluidBounds = placement.body,
            ) else Modifier).drawWithContent {
                if (!activeVisible) return@drawWithContent
                val p = placement ?: return@drawWithContent
                val isMovingNow = moving
                val pose: PopupFluidPose
                val renderDrop: Rect
                val dropAlpha: Float
                val fluidAlpha: Float
                val shadowStrength: Float
                if (!isMovingNow) {
                    pose = popupFluidSettled(p.body, radiusPx)
                    renderDrop = pose.drop
                    dropAlpha = 0f
                    fluidAlpha = 1f
                    shadowStrength = 1f
                    lastDrawn[0] = PopupFluidSample(
                        popupFluidOpen(p.control, p.body, radiusPx, densityValue, POPUP_FLUID_OPEN_MS / 1000f),
                        p.origin,
                        PopupFluidHandoff(p.control, if (trigger.takenOver) 0f else 1f, 1f, 1f),
                    )
                } else {
                    val sample = initial ?: return@drawWithContent
                    val previous = sample.handoffAt(p.origin).takeIf { interrupted }
                    val from = sample.at(p.origin).let { start ->
                        if (previous == null) start else start.copy(drop = previous.drop, sourceAlpha = previous.sourceAlpha)
                    }
                    val overlaps = popupFluidOverlapsAnchor(p.control, p.body)
                    val duration = (if (opening) POPUP_FLUID_OPEN_MS else POPUP_FLUID_CLOSE_MS) / 1000f
                    pose = if (opening) popupFluidOpen(p.control, p.body, radiusPx, densityValue, seconds, from.takeIf { interrupted })
                        else popupFluidReturn(p.control, from, densityValue, seconds)
                    val paintDetachedTrigger = !overlaps && !trigger.takenOver
                    val attachedDrop = !overlaps && !paintDetachedTrigger
                    val frame = popupFluidResolveHandoff(
                        nominal = PopupFluidHandoff(
                            drop = if (attachedDrop) popupFluidAttachedDrop(p.control, p.body, opening, seconds, duration, densityValue)
                                else pose.drop,
                            sourceAlpha = if (overlaps) pose.sourceAlpha else 1f,
                            shellAlpha = popupFluidShellAlpha(opening, interrupted, seconds, duration),
                            shadowStrength = popupFluidShadowScale(opening, seconds, duration, pose.platter.width, p.body.width),
                        ),
                        previous = previous,
                        opening = opening,
                        attachedDrop = attachedDrop,
                        seconds = seconds,
                    )
                    renderDrop = frame.drop
                    dropAlpha = frame.sourceAlpha
                    fluidAlpha = frame.shellAlpha
                    shadowStrength = frame.shadowStrength
                    lastDrawn[0] = PopupFluidSample(pose, p.origin, frame)
                    trigger.hitMap = popupScreen?.takeIf { pose.bodyAlpha > .015f }?.let {
                        PopupFluidHitMap(pose.platter, p.body, it)
                    }
                    val currentSize = IntSize(size.width.roundToInt(), size.height.roundToInt())
                    if (currentSize.width > 0 && currentSize.height > 0 && capturedBodySize[0] != currentSize) {
                        bodyLayer.record { this@drawWithContent.drawContent() }
                        capturedBodySize[0] = currentSize
                    }
                }
                shader.setFloatUniform("plate", pose.platter.left, pose.platter.top, pose.platter.right, pose.platter.bottom)
                shader.setFloatUniform("drop", renderDrop.left, renderDrop.top, renderDrop.right, renderDrop.bottom)
                shader.setFloatUniform("rim", pose.platterRadius, pose.blend, densityValue)
                shader.setFloatUniform("tint", base.red, base.green, base.blue, if (frostedLayer == null) base.alpha else 0f)
                shader.setFloatUniform("outerRim", hairline.side, hairline.corner, hairline.flat, if (isDark) 1f else 0f)
                shader.setFloatUniform("innerRim", DS_PRISM_HAIRLINE_WIDTH.toPx(), .55.dp.toPx(), bevelAlpha)
                shader.setFloatUniform(
                    "frostedSpecRim",
                    rimSpec.specularPrimaryAlpha,
                    rimSpec.specularShoulderAlpha,
                    rimSpec.specularMidAlpha,
                    rimSpec.specularSecondaryAlpha,
                )
                shader.setFloatUniform(
                    "frostedChromRim",
                    rimSpec.chromaticPrimaryAlpha,
                    rimSpec.chromaticMidAlpha,
                    rimSpec.chromaticSecondaryAlpha,
                    if (frostedLayer != null) 1f else 0f,
                )
                shader.setFloatUniform(
                    "frostedRimWidth",
                    rimSpec.chromaticRimWidth.toPx(),
                    rimSpec.specularRimWidth.toPx(),
                )
                val shadowAlpha = shadowStrength * base.alpha
                shader.setFloatUniform(
                    "shadow",
                    (shadowSpec.ambientBlur.toPx() * shadowElevationStrength).coerceAtLeast(1f),
                    shadowSpec.ambientOffsetY.toPx() * shadowElevationStrength * shadowStrength,
                    shadowSpec.ambientAlpha * shadowAlpha,
                )
                shader.setFloatUniform(
                    "contactShadow",
                    (shadowSpec.contactBlur.toPx() * shadowElevationStrength).coerceAtLeast(1f),
                    shadowSpec.contactOffsetY.toPx() * shadowElevationStrength * shadowStrength,
                    shadowSpec.contactAlpha * shadowAlpha,
                )
                shader.setFloatUniform("masterAlpha", fluidAlpha)
                val feather = 42f * densityValue
                val minLeft = if (renderDrop.isEmpty) pose.platter.left else min(pose.platter.left, renderDrop.left)
                val minTop = if (renderDrop.isEmpty) pose.platter.top else min(pose.platter.top, renderDrop.top)
                val maxRight = if (renderDrop.isEmpty) pose.platter.right else max(pose.platter.right, renderDrop.right)
                val maxBottom = if (renderDrop.isEmpty) pose.platter.bottom else max(pose.platter.bottom, renderDrop.bottom)
                val left = (minLeft - feather).coerceAtLeast(0f)
                val topY = (minTop - feather).coerceAtLeast(0f)
                val right = (maxRight + feather).coerceAtMost(size.width)
                val bottomY = (maxBottom + feather).coerceAtMost(size.height)
                if (fluidAlpha > .002f && right > left && bottomY > topY) {
                    val bounds = Rect(left, topY, right, bottomY)
                    if (frostedLayer != null) {
                        clipRect(left, topY, right, bottomY) {
                            val canvas = drawContext.canvas
                            canvas.saveLayer(bounds, maskPaint)
                            drawLayer(frostedLayer)
                            shader.setFloatUniform("renderMode", 2f)
                            drawRect(brush, bounds.topLeft, bounds.size, blendMode = BlendMode.ColorDodge)
                            shader.setFloatUniform("renderMode", 1f)
                            drawRect(brush, bounds.topLeft, bounds.size, blendMode = BlendMode.DstIn)
                            canvas.restore()
                        }
                    }
                    shader.setFloatUniform("renderMode", 0f)
                    drawRect(brush, bounds.topLeft, bounds.size)
                }
                if (!isMovingNow) {
                    // The settled content itself is the next transition's source.
                    // Do not recapture dimmed/disabled children on the first close frame.
                    bodyLayer.record { this@drawWithContent.drawContent() }
                    capturedBodySize[0] = IntSize(size.width.roundToInt(), size.height.roundToInt())
                    bodyLayer.alpha = 1f
                    if (bodyLayer.renderEffect != null) bodyLayer.renderEffect = null
                    maskPath.reset()
                    maskPath.addRoundRect(RoundRect(p.body, CornerRadius(radiusPx)))
                    clipPath(maskPath) { drawLayer(bodyLayer) }
                } else if (pose.bodyAlpha > .002f) {
                    maskPath.reset()
                    maskPath.addRoundRect(RoundRect(pose.platter, CornerRadius(pose.platterRadius)))
                    clipPath(maskPath) {
                        val scaleX = (pose.platter.width / p.body.width).coerceAtLeast(.01f)
                        val scaleY = (pose.platter.height / p.body.height).coerceAtLeast(.01f)
                        val old = p.body.topLeft
                        val target = pose.platter.topLeft
                        bodyLayer.alpha = pose.bodyAlpha
                        val nextEffect = dsCachedBlurEffect(
                            cache = blurs,
                            rawBlurPx = pose.bodyBlurDp * densityValue,
                            tileMode = Shader.TileMode.DECAL,
                        )
                        if (bodyLayer.renderEffect != nextEffect) bodyLayer.renderEffect = nextEffect
                        withTransform({
                            translate(target.x - old.x * scaleX, target.y - old.y * scaleY)
                            scale(scaleX, scaleY, Offset.Zero)
                        }) { drawLayer(bodyLayer) }
                    }
                }
                if (isMovingNow && dropAlpha > .002f && trigger.takenOver) {
                    drawFluidSource(trigger, renderDrop, dropAlpha, feather, sourceMask, sourcePaint)
                }
            },
        ) {
            Box(Modifier.padding(top = top, bottom = bottom).then(bodyHit)) {
                CompositionLocalProvider(
                    LocalFluidPopupBody provides true,
                    LocalSurfaceLevel provides DsSurfaceLevel.Card,
                    content = content,
                )
            }
        }
        // Only the small extra geometry bands belong to this Popup, not the whole activity.
        // Dismiss immediately on pointer-down (matching iOS / Popup outside touch) for crisp interruption.
        if (expanded || moving) Box(Modifier.matchParentSize()) {
            if (space.top > 0) Spacer(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(top)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        tapBand(down.position, lower = false)
                    }
                })
            if (space.bottom > 0) Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(bottom)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        tapBand(down.position, lower = true)
                    }
                })
        }
    }
}

private fun DrawScope.drawFluidSource(
    trigger: DsFluidPopupTrigger,
    drop: Rect,
    alpha: Float,
    feather: Float,
    mask: Path,
    paint: Paint,
) {
    val layer = trigger.layer
    val bounds = trigger.bounds ?: return
    val part = trigger.activePart ?: bounds
    if (layer.size.width <= 0 || layer.size.height <= 0 || part.width <= 0 || part.height <= 0) return
    val sx = (drop.width / part.width).coerceAtLeast(.01f)
    val sy = (drop.height / part.height).coerceAtLeast(.01f)
    val wholeSource = part == bounds
    fun DrawScope.drawSourceLayer() {
        withTransform({
            translate(drop.left - (part.left - bounds.left) * sx, drop.top - (part.top - bounds.top) * sy)
            scale(sx, sy, Offset.Zero)
        }) { drawLayer(layer) }
    }
    // Whole controls already contain the actual capsule's shape, rim and exterior
    // shadow. At the last opaque frame draw the same layer as the host without
    // clipping its halo; only a shared capsule slot must be masked.
    if (wholeSource && alpha >= 1f) {
        drawSourceLayer()
        return
    }
    paint.alpha = alpha.coerceIn(0f, 1f)
    drawIntoCanvas { canvas ->
        val paintBounds = popupFluidSourceLayerBounds(drop, wholeSource, feather * max(sx, sy))
        canvas.saveLayer(paintBounds, paint)
        try {
            if (wholeSource) {
                drawSourceLayer()
            } else {
                mask.reset()
                mask.addRoundRect(RoundRect(drop, CornerRadius(min(drop.width, drop.height) * .5f)))
                clipPath(mask) { drawSourceLayer() }
            }
        } finally {
            canvas.restore()
        }
    }
}

internal fun popupFluidSettled(body: Rect, radiusPx: Float): PopupFluidPose = PopupFluidPose(
    platter = body,
    platterRadius = radiusPx.coerceAtMost(min(body.width, body.height) * 0.5f),
    drop = Rect(body.center.x, body.center.y, body.center.x, body.center.y),
    blend = 0f,
    bodyAlpha = 1f,
    bodyBlurDp = 0f,
    sourceAlpha = 0f,
)

internal fun popupFluidResolveStartPose(
    lastDrawn: PopupFluidSample?,
    settledOpen: Boolean,
    placement: PopupFluidPlacement,
    radiusPx: Float,
    density: Float,
): PopupFluidSample = lastDrawn ?: PopupFluidSample(
    pose = if (settledOpen) {
        popupFluidOpen(placement.control, placement.body, radiusPx, density, POPUP_FLUID_OPEN_MS / 1000f)
    } else {
        popupFluidClosed(placement.control)
    },
    origin = placement.origin,
)

internal fun popupFluidShellAlpha(
    opening: Boolean,
    interrupted: Boolean,
    seconds: Float,
    duration: Float,
): Float = when {
    opening && !interrupted -> fluidSmoothStep(0f, .035f, seconds)
    opening -> 1f
    duration <= 0f -> 0f
    else -> 1f - fluidSmoothStep(0.78f, 0.98f, (seconds / duration).coerceIn(0f, 1f))
}

internal fun popupFluidShadowScale(
    opening: Boolean,
    seconds: Float,
    duration: Float,
    platterWidth: Float,
    bodyWidth: Float,
): Float {
    val raw = (platterWidth / bodyWidth.coerceAtLeast(1f)).coerceIn(0f, 1f)
    if (opening || duration <= 0f) return raw
    val absorbed = fluidSmoothStep(0.62f, 0.94f, (seconds / duration).coerceIn(0f, 1f))
    return raw * (1f - absorbed)
}

private fun fluidSmoothStep(edge0: Float, edge1: Float, x: Float): Float {
    if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * Returns a 2px-quantized [RenderEffect] blur cached in [cache] so animations do not allocate
 * platform RenderEffect objects every frame. Returns null when [rawBlurPx] is below 0.5px.
 */
internal fun dsCachedBlurEffect(
    cache: MutableMap<Int, RenderEffect>,
    rawBlurPx: Float,
    tileMode: Shader.TileMode = Shader.TileMode.DECAL,
): RenderEffect? {
    val blur = if (rawBlurPx < 0.5f) 0 else ((rawBlurPx / 2f).roundToInt() * 2).coerceAtLeast(1)
    return if (blur > 0) {
        cache.getOrPut(blur) {
            AndroidRenderEffect.createBlurEffect(blur.toFloat(), blur.toFloat(), tileMode)
                .asComposeRenderEffect()
        }
    } else {
        null
    }
}

/** Smooth union of two rounded signed-distance fields (third_party/NOTICES.md). */
private const val FluidPopupGlassShader = """
uniform float4 plate;
uniform float4 drop;
uniform float3 rim;
uniform float4 tint;
uniform float4 outerRim;
uniform float3 innerRim;
uniform float4 frostedSpecRim;
uniform float4 frostedChromRim;
uniform float2 frostedRimWidth;
uniform float3 shadow;
uniform float3 contactShadow;
uniform float masterAlpha;
uniform float renderMode;

float roundedDistance(float2 p, float4 b, float r) {
    float2 halfSize = (b.zw - b.xy) * .5;
    r = min(r, min(halfSize.x, halfSize.y));
    float2 q = abs(p - (b.xy + halfSize)) - halfSize + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}
float fluidDistance(float2 p) {
    float a = roundedDistance(p, plate, rim.x);
    if (rim.y <= .001 || drop.z <= drop.x || drop.w <= drop.y) return a;
    float b = roundedDistance(p, drop, min(drop.z - drop.x, drop.w - drop.y) * .5);
    float k = rim.y;
    float h = clamp(.5 + .5 * (b-a) / k, 0.0, 1.0);
    return mix(b, a, h) - k * h * (1.0-h);
}
float erfcApprox(float x) {
    float ax = abs(x);
    float t = 1.0 / (1.0 + 0.3275911 * ax);
    float poly = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429))));
    float res = poly * exp(-ax * ax);
    return x >= 0.0 ? res : 2.0 - res;
}
half4 main(float2 p) {
    float d = fluidDistance(p);
    float mask = 1.0 - smoothstep(-.7, .7, d);
    if (renderMode > 1.5) {
        float2 lo = min(plate.xy, drop.xy);
        float2 hi = max(plate.zw, drop.zw);
        float2 span = max(hi - lo, float2(1.0));
        float uDiag = clamp(dot(p - lo, span) / max(dot(span, span), 1.0), 0.0, 1.0);
        float chromA = uDiag <= 0.48
            ? mix(frostedChromRim.x, frostedChromRim.y, uDiag / 0.48)
            : mix(frostedChromRim.y, frostedChromRim.z, (uDiag - 0.48) / 0.52);
        float chromBand = mask * smoothstep(-frostedRimWidth.x - 0.55, -frostedRimWidth.x + 0.55, d);
        float c = chromA * chromBand * masterAlpha;
        return half4(half3(c), half(c));
    }
    if (renderMode > .5) return half4(0.0, 0.0, 0.0, half(mask * masterAlpha));
    float2 lo = min(plate.xy, drop.xy);
    float2 hi = max(plate.zw, drop.zw);
    float2 span = max(hi - lo, float2(1.0));
    float alpha = mask * tint.a;
    float3 rgb = tint.rgb * alpha;
    if (frostedChromRim.w > 0.5) {
        float uDiag = clamp(dot(p - lo, span) / max(dot(span, span), 1.0), 0.0, 1.0);
        float specA = uDiag <= 0.30
            ? mix(frostedSpecRim.x, frostedSpecRim.y, uDiag / 0.30)
            : (uDiag <= 0.54
                ? mix(frostedSpecRim.y, frostedSpecRim.z, (uDiag - 0.30) / 0.24)
                : mix(frostedSpecRim.z, frostedSpecRim.w, (uDiag - 0.54) / 0.46));
        float specBand = mask * smoothstep(-frostedRimWidth.y - 0.5, -frostedRimWidth.y + 0.5, d);
        float spec = specA * specBand;
        rgb = mix(rgb, float3(1.0), spec);
        alpha += spec * (1.0 - alpha);
    } else {
        float across = clamp(min(span.x, span.y) * .5 / span.x, .08, .40);
        float side = min(clamp((p.x - lo.x) / span.x, 0.0, 1.0), clamp((hi.x - p.x) / span.x, 0.0, 1.0));
        float q = across * .25;
        float edge = side <= q ? mix(outerRim.x, outerRim.y, side / q) :
            mix(outerRim.y, outerRim.z, clamp((side-q) / (across-q), 0.0, 1.0));
        float line = edge * mask * smoothstep(-innerRim.x - .6, -innerRim.x + .6, d);
        float y = clamp((p.y-lo.y) / span.y, 0.0, 1.0);
        float glint = y <= .38 ? mix(1.0, .12, y/.38) : mix(.12, .20, (y-.38)/.62);
        float bevel = innerRim.z * glint * (1.0-smoothstep(-innerRim.x-.6,-innerRim.x+.6,d)) *
            smoothstep(-innerRim.x-innerRim.y-.6,-innerRim.x-innerRim.y+.6,d);
        rgb = mix(rgb, float3(outerRim.w), line);
        alpha += line * (1.0 - alpha);
        rgb = mix(rgb, float3(1.0), bevel);
        alpha += bevel * (1.0 - alpha);
    }
    float ambSigma = 0.57735 * max(1.0, shadow.x) + 0.5;
    float ambientShade = 0.5 * erfcApprox(fluidDistance(p - float2(0.0, shadow.y)) / (1.41421356 * ambSigma)) * shadow.z;
    float conSigma = 0.57735 * max(1.0, contactShadow.x) + 0.5;
    float contactShade = 0.5 * erfcApprox(fluidDistance(p - float2(0.0, contactShadow.y)) / (1.41421356 * conSigma)) * contactShadow.z;
    float shade = clamp(ambientShade + contactShade * (1.0 - ambientShade), 0.0, 1.0) * (1.0 - mask);
    return half4(half3(rgb), half(alpha + shade * (1.0 - alpha))) * half(masterAlpha);
}
"""
