package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Registered row target inside a [DsAnchoredPopup] for Press-and-Slide selection. */
internal data class DsPopupSlideItem(
    val id: Any,
    val boundsInHost: Rect,
    val enabled: Boolean,
    val onClick: () -> Unit,
    val onDwell: (() -> Unit)? = null,
)

/** Computes the continuous 2D overshoot vector from a resting rectangle `(0..w, 0..h)` to [pos]. */
internal fun popupOvershootVector(pos: Offset, width: Float, height: Float): Offset {
    if (!pos.x.isFinite() || !pos.y.isFinite() || width <= 0f || height <= 0f) return Offset.Zero
    val ox = when {
        pos.x < 0f -> pos.x
        pos.x > width -> pos.x - width
        else -> 0f
    }
    val oy = when {
        pos.y < 0f -> pos.y
        pos.y > height -> pos.y - height
        else -> 0f
    }
    return Offset(ox, oy)
}

/**
 * Coordinates Press-and-Slide row highlighting, light selection haptics, 400ms submenu dwell,
 * and continuous 360° overshoot finger-following stretch across a [DsAnchoredPopup].
 */
@Stable
internal class DsPopupSlideController {
    private val items = LinkedHashMap<Any, DsPopupSlideItem>()
    /** Untransformed outer host coordinates so overshoot never feeds back through graphicsLayer. */
    internal var outerCoordinates: LayoutCoordinates? = null
    /** Inner list coordinates used to register row bounds invariant under popover stretch. */
    internal var pillHostCoordinates: LayoutCoordinates? = null

    var hoveredId by mutableStateOf<Any?>(null)
        private set

    var hoveredBounds by mutableStateOf<Rect?>(null)
        private set

    var isSliding by mutableStateOf(false)
        private set

    /** Live untransformed 2D overshoot outside the menu box while dragging. */
    var overshoot by mutableStateOf(Offset.Zero)
        private set

    /** Synchronously updated rubber-band pull (px) read in graphicsLayer for 0-lag finger tracking. */
    internal var livePullX by mutableFloatStateOf(0f)
        private set
    internal var livePullY by mutableFloatStateOf(0f)
        private set

    /** Flips only when entering/exiting edge overshoot, never per pixel. */
    internal var isStretching by mutableStateOf(false)
        private set

    /** Current pull limit (px) supplied by [dsPopupOvershootStretch]. */
    internal var pullLimitPx: Float = 0f

    internal var releaseVelocityX: Float = 0f
        private set
    internal var releaseVelocityY: Float = 0f
        private set
    private var lastStretchNanos: Long = 0L

    /** True while an active pointer is pressing/sliding inside or outside this popup. */
    var isPointerActive by mutableStateOf(false)
        private set

    /** Last local touch coordinate (in untransformed box space) for radial touch gloss. */
    var touchPoint by mutableStateOf(Offset.Unspecified)
        private set

    /** Prevents the underlying clickable row from double-firing right after a slide-release commit. */
    private var lastCommittedId: Any? = null
    private var lastCommitTimestampNanos: Long = 0L

    fun register(item: DsPopupSlideItem) {
        items[item.id] = item
        if (hoveredId == item.id) {
            hoveredBounds = item.boundsInHost
        }
    }

    fun updateMeta(id: Any, enabled: Boolean, onClick: () -> Unit, onDwell: (() -> Unit)?) {
        val existing = items[id] ?: return
        items[id] = existing.copy(enabled = enabled, onClick = onClick, onDwell = onDwell)
        if (!enabled && hoveredId == id) {
            clearHover()
        }
    }

    fun unregister(id: Any) {
        items.remove(id)
        if (hoveredId == id) {
            hoveredId = null
            hoveredBounds = null
        }
    }

    var viewportCoordinates: LayoutCoordinates? = null
    var fluidBodyBounds: Rect? = null

    fun findItemAt(positionInHost: Offset): DsPopupSlideItem? {
        val host = outerCoordinates?.takeIf { it.isAttached } ?: return null
        val body = fluidBodyBounds ?: Rect(Offset.Zero, Size(host.size.width.toFloat(), host.size.height.toFloat()))
        if (!body.contains(positionInHost)) return null
        val viewport = viewportCoordinates?.takeIf { it.isAttached }
        if (viewport != null) {
            val point = viewport.localPositionOf(host, positionInHost)
            if (!Rect(Offset.Zero, Size(viewport.size.width.toFloat(), viewport.size.height.toFloat())).contains(point)) return null
        }
        val pillHost = pillHostCoordinates?.takeIf { it.isAttached } ?: host
        val pointInRows = pillHost.localPositionOf(host, positionInHost)
        return items.values.firstOrNull { it.enabled && it.boundsInHost.contains(pointInRows) }
    }

    fun updateHover(item: DsPopupSlideItem?, sliding: Boolean): Boolean {
        val nextId = item?.id
        val changed = nextId != hoveredId
        hoveredId = nextId
        if (item != null) {
            hoveredBounds = item.boundsInHost
        }
        isSliding = sliding && item != null
        return changed
    }

    fun updatePointerStretch(localPos: Offset, hostWidth: Float, hostHeight: Float, allowStretch: Boolean) {
        isPointerActive = true
        touchPoint = localPos
        val nextOvershoot = if (allowStretch) popupOvershootVector(localPos, hostWidth, hostHeight) else Offset.Zero
        overshoot = nextOvershoot
        val outside = nextOvershoot.x != 0f || nextOvershoot.y != 0f
        if (outside) {
            val limit = pullLimitPx.takeIf { it > 1f } ?: 48f
            val damped = DsTactilePhysics.rubberBand2D(nextOvershoot.x, nextOvershoot.y, limit, gain = 0.65f)
            val now = System.nanoTime()
            if (isStretching && lastStretchNanos > 0L) {
                val dt = ((now - lastStretchNanos) / 1_000_000_000f).coerceIn(0.004f, 0.064f)
                val instVx = (damped.x - livePullX) / dt
                val instVy = (damped.y - livePullY) / dt
                releaseVelocityX = (releaseVelocityX * 0.45f + instVx * 0.55f).coerceIn(-900f, 900f)
                releaseVelocityY = (releaseVelocityY * 0.45f + instVy * 0.55f).coerceIn(-900f, 900f)
            } else {
                releaseVelocityX = 0f
                releaseVelocityY = 0f
            }
            livePullX = damped.x
            livePullY = damped.y
            lastStretchNanos = now
            isStretching = true
        } else {
            isStretching = false
            lastStretchNanos = 0L
        }
    }

    fun clearPointerStretch() {
        isPointerActive = false
        isStretching = false
        overshoot = Offset.Zero
        lastStretchNanos = 0L
    }

    fun activeDwellAction(): (() -> Unit)? {
        val id = hoveredId ?: return null
        return items[id]?.takeIf { it.enabled }?.onDwell
    }

    fun commitHovered(): Boolean {
        val id = hoveredId ?: return false
        val item = items[id]?.takeIf { it.enabled } ?: return false
        lastCommittedId = id
        lastCommitTimestampNanos = System.nanoTime()
        clearHover()
        clearPointerStretch()
        item.onClick()
        return true
    }

    fun consumeIfRecentlyCommitted(id: Any): Boolean {
        if (lastCommittedId != id) return false
        val elapsedNanos = System.nanoTime() - lastCommitTimestampNanos
        if (elapsedNanos in 0L..120_000_000L) {
            lastCommittedId = null
            return true
        }
        return false
    }

    fun clearHover() {
        hoveredId = null
        isSliding = false
    }

    fun clearAll() {
        clearHover()
        clearPointerStretch()
    }

    /** Updates hover and continuous 2D overshoot from a screen-space pointer carried from an anchor. */
    fun updateHoverAtScreen(screenPosition: Offset, sliding: Boolean): Boolean {
        val local = updateStretchAtScreen(screenPosition)
        return updateHover(local?.let(::findItemAt), sliding = sliding)
    }

    fun updateStretchAtScreen(screenPosition: Offset): Offset? {
        val host = outerCoordinates?.takeIf { it.isAttached } ?: return null
        val local = host.screenToLocal(screenPosition)
        if (!local.x.isFinite() || !local.y.isFinite()) {
            clearPointerStretch()
            return null
        }
        val body = fluidBodyBounds ?: Rect(Offset.Zero, Size(host.size.width.toFloat(), host.size.height.toFloat()))
        updatePointerStretch(local - body.topLeft, body.width, body.height, allowStretch = !body.contains(local))
        return local
    }
}

/** Carries the original down/move/up across same-window overlays and Popup windows. */
@Stable
class DsPopupCarryState internal constructor() {
    internal var controller: DsPopupSlideController? = null
        private set
    private var onHapticTick: (() -> Unit)? = null
    private var onInvalidRelease: (() -> Unit)? = null
    private var mapTouch: ((Offset) -> Offset?)? = null

    /** The specialized history/model lists keep their existing hover and row identity. */
    fun previewDrag(screenPosition: Offset) {
        val ctrl = controller ?: return
        val mapper = mapTouch
        val point = if (mapper != null) mapper(screenPosition) else screenPosition
        if (point != null) ctrl.updateStretchAtScreen(point)
        else ctrl.clearPointerStretch()
    }

    fun clearPreview() { controller?.clearPointerStretch() }
    var pointerHeld by mutableStateOf(false)
        private set
    internal var heldOpen: Boolean = false
        private set

    /** Call from the real accessible long-click action, not from a separate gesture timer. */
    fun openedFromLongPress() {
        heldOpen = pointerHeld
    }

    internal fun begin() {
        pointerHeld = true
        heldOpen = false
    }

    internal fun attach(
        controller: DsPopupSlideController,
        onInvalidRelease: (() -> Unit)?,
        mapTouch: ((Offset) -> Offset?)?,
        onHapticTick: () -> Unit,
    ) {
        this.controller = controller
        this.onInvalidRelease = onInvalidRelease
        this.mapTouch = mapTouch
        this.onHapticTick = onHapticTick
    }

    internal fun detach(controller: DsPopupSlideController) {
        if (this.controller === controller) {
            this.controller = null
            onHapticTick = null
            onInvalidRelease = null
            mapTouch = null
        }
    }

    internal fun onCarryMove(screenPosition: Offset, tick: Boolean = true) {
        val ctrl = controller ?: return
        val mapper = mapTouch
        val point = if (mapper != null) mapper(screenPosition) else screenPosition
        if (point == null) {
            ctrl.clearAll()
            return
        }
        val changed = ctrl.updateHoverAtScreen(point, sliding = true)
        if (tick && changed && ctrl.hoveredId != null) onHapticTick?.invoke()
    }

    internal fun end(sliding: Boolean, cancelled: Boolean) {
        val ctrl = controller
        val result = popupCarryRelease(heldOpen, sliding, cancelled, ctrl?.hoveredId != null)
        heldOpen = false
        pointerHeld = false
        if (result == PopupCarryRelease.Select && ctrl?.commitHovered() == true) return
        ctrl?.clearAll()
        if (result == PopupCarryRelease.Dismiss) onInvalidRelease?.invoke()
    }
}

@Composable
fun rememberDsPopupCarryState(): DsPopupCarryState = remember { DsPopupCarryState() }

/**
 * Observes the trigger's original touch. Taps and accessible long-clicks remain owned
 * by the button. It claims the touch only after the menu opens and travel clears the slop.
 */
@Composable
fun Modifier.dsPopupAnchorCarry(
    state: DsPopupCarryState,
    enabled: Boolean = true,
    openImmediately: Boolean = false,
    onOpen: (() -> Unit)? = null,
): Modifier = composed {
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val latestOnOpen by rememberUpdatedState(onOpen)
    var anchorCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    onGloballyPositioned { coords -> anchorCoords = coords }
        .pointerInput(state, enabled, openImmediately, touchSlop) {
            if (!enabled) return@pointerInput
            coroutineScope {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    state.begin()
                    var sliding = false
                    var released = false
                    var holdOpenJob = if (openImmediately) launch {
                        delay(140L)
                        latestOnOpen?.invoke()
                    } else null
                    try {
                        while (true) {
                            val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                            val change = changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed || changes.any { it.id != down.id && it.pressed }) break
                            val distance = (change.position - down.position).getDistance()
                            if (distance > touchSlop || state.controller != null || !change.pressed) {
                                holdOpenJob?.cancel()
                                holdOpenJob = null
                            }
                            if (state.controller != null && (sliding ||
                                    popupCarryStartsSlide(distance, touchSlop, openImmediately))) {
                                val coords = anchorCoords?.takeIf { it.isAttached } ?: break
                                val screen = coords.localToScreen(change.position)
                                if (!screen.x.isFinite() || !screen.y.isFinite()) break
                                sliding = true
                                // The up sample may differ from the last move or follow a scroll;
                                // resolve against the actual live viewport before committing.
                                state.onCarryMove(screen, tick = change.pressed)
                                change.consume()
                            }
                            if (!change.pressed) {
                                released = true
                                break
                            }
                        }
                    } finally {
                        holdOpenJob?.cancel()
                        state.end(sliding, cancelled = !released)
                    }
                }
            }
        }
}

internal val LocalPopupSlideController = compositionLocalOf<DsPopupSlideController?> { null }

internal class DsPopupSlideMenu(
    val controller: DsPopupSlideController,
    val carryState: DsPopupCarryState?,
    val scrollState: ScrollState?,
    val onDismiss: (() -> Unit)? = null,
    val observeOnly: Boolean = false,
)
internal val LocalButtonPopupSlideMenu = compositionLocalOf<DsPopupSlideMenu?> { null }


/**
 * Untransformed outer host modifier for [DsAnchoredPopup]: captures raw pointer coordinates in the
 * menu's stable resting coordinate space so row hit-testing and 360° overshoot stretching stay
 * rock-solid with zero coordinate feedback oscillation.
 */
@Composable
internal fun Modifier.dsPopupSlideTracking(
    controller: DsPopupSlideController,
    interactive: Boolean,
    carryState: DsPopupCarryState? = null,
    scrollState: ScrollState? = null,
    fluid: DsFluidPopupTrigger? = null,
    fluidBounds: Rect? = null,
    onInvalidRelease: (() -> Unit)? = null,
    directInputEnabled: Boolean = interactive,
    observeOnly: Boolean = false,
): Modifier = composed {
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentHoveredId = controller.hoveredId

    val currentBounds by rememberUpdatedState(fluidBounds)
    val latestInvalidRelease by rememberUpdatedState(onInvalidRelease)
    SideEffect { controller.fluidBodyBounds = fluidBounds }
    DisposableEffect(carryState, controller, interactive, fluid) {
        if (carryState != null && interactive) {
            carryState.attach(controller, { latestInvalidRelease?.invoke() }, fluid?.let { source ->
                { point -> source.mapCarriedTouch(point) }
            }) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
        onDispose {
            carryState?.detach(controller)
            controller.clearAll()
        }
    }

    LaunchedEffect(currentHoveredId, interactive) {
        if (!interactive || currentHoveredId == null) return@LaunchedEffect
        val dwell = controller.activeDwellAction() ?: return@LaunchedEffect
        delay(Ios27Motion.SubmenuDwellMillis)
        if (controller.hoveredId == currentHoveredId) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            controller.clearHover()
            dwell()
        }
    }

    this
        .onGloballyPositioned { coords ->
            controller.outerCoordinates = coords
        }
        .pointerInput(controller, directInputEnabled, touchSlop, scrollState, observeOnly) {
            if (!directInputEnabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val origin = down.position
                var sliding = false
                var pulledOutside = false
                try {
                    var body = currentBounds ?: Rect(Offset.Zero, Size(size.width.toFloat(), size.height.toFloat()))
                    if (!body.contains(origin)) return@awaitEachGesture
                    controller.updatePointerStretch(origin - body.topLeft, body.width, body.height, allowStretch = false)
                    controller.updateHover(controller.findItemAt(origin), sliding = true)
                    while (true) {
                        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                        val change = changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed || changes.any { it.id != down.id && it.pressed }) break
                        body = currentBounds ?: Rect(Offset.Zero, Size(size.width.toFloat(), size.height.toFloat()))
                        val pos = change.position
                        val outside = !body.contains(pos)
                        val delta = pos - origin
                        // Once the list owns a vertical gesture, it owns it until up, even
                        // when the finger reverses into the slop or leaves the viewport.
                        if (popupBodyStartsScroll(scrollState?.maxValue?.let { it > 0 } == true,
                                outside, pulledOutside, delta.x, delta.y, touchSlop)) break
                        if (!sliding && (outside || delta.getDistance() > touchSlop * 0.6f)) sliding = true
                        if (outside) pulledOutside = true
                        // A compact control card can stretch, but never steal a drag already
                        // owned by its slider, text, or scrollable.
                        if (observeOnly && change.pressed) {
                            awaitPointerEvent(PointerEventPass.Final)
                            if (change.isConsumed) break
                        }
                        val hit = if (outside) null else controller.findItemAt(pos)
                        if (!change.pressed) {
                            val changed = if (sliding) controller.updateHover(hit, sliding = true) else false
                            if (!observeOnly && sliding && (controller.commitHovered() || pulledOutside || changed)) change.consume()
                            break
                        }
                        val changed = controller.updateHover(hit, sliding = true)
                        if (changed && hit != null) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        controller.updatePointerStretch(pos - body.topLeft, body.width, body.height, allowStretch = outside)
                        // Do not hand an already stretched drag over to the scrollable on re-entry.
                        if (!observeOnly && pulledOutside) change.consume()
                    }
                } finally {
                    controller.clearAll()
                }
            }
        }
}

/**
 * Draws the spring-animated sliding row highlight pill behind menu items inside [DsFloatingPopover].
 */
@Composable
internal fun Modifier.dsPopupSlidePillBackground(
    controller: DsPopupSlideController,
): Modifier = composed {
    val reducedMotion = AgclioDesign.reducedMotion
    val pillFill = dsPressHighlightFill()
    val pillRadius = AgclioDesign.radii.md

    val currentHoveredId = controller.hoveredId
    val currentBounds = controller.hoveredBounds
    val pillVisible = controller.isSliding && currentHoveredId != null && currentBounds != null

    val pillTop by animateFloatAsState(
        targetValue = currentBounds?.top ?: 0f,
        animationSpec = Ios27Motion.slidePillSpring(reducedMotion),
        label = "popup_slide_pill_top",
    )
    val pillHeight by animateFloatAsState(
        targetValue = currentBounds?.height ?: 0f,
        animationSpec = Ios27Motion.slidePillSpring(reducedMotion),
        label = "popup_slide_pill_height",
    )
    val pillAlpha by animateFloatAsState(
        targetValue = if (pillVisible) 1f else 0f,
        animationSpec = Ios27Motion.popupAlphaSpring(open = pillVisible, reducedMotion = reducedMotion),
        label = "popup_slide_pill_alpha",
    )

    this
        .onGloballyPositioned { coords ->
            controller.pillHostCoordinates = coords
        }
        .drawBehind {
            val alpha = pillAlpha
            if (alpha > 0.01f && pillHeight > 1f) {
                val bounds = controller.hoveredBounds
                val left = bounds?.left ?: 0f
                val width = bounds?.width ?: size.width
                drawRoundRect(
                    color = pillFill.copy(alpha = pillFill.alpha * alpha),
                    topLeft = Offset(left, pillTop),
                    size = Size(width, pillHeight),
                    cornerRadius = CornerRadius(pillRadius.toPx()),
                )
            }
        }
}

/**
 * Applies continuous 360° finger-following opposite-edge rubber-band stretch + volume-preserving
 * cross-axis narrowing + subtle touch gloss to [DsFloatingPopover].
 *
 * Driven purely in the graphics/draw phases from [DsPopupSlideController.overshoot] so the popup
 * surface, rim, content, and soft shadow deform and rebound together with zero recomposition.
 */
@Composable
internal fun Modifier.dsPopupOvershootStretch(
    controller: DsPopupSlideController,
    enabled: Boolean,
    highlightShape: Shape? = null,
    fluidBounds: Rect? = null,
): Modifier {
    val reducedMotion = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    if (!enabled || reducedMotion || motionStyle == PopupMotionStyle.CRISP) return this
    return composed {
        val density = LocalDensity.current
        val isDark = isAppInDarkTheme()
        val isJelly = motionStyle == PopupMotionStyle.JELLY
        // Keep max pull comfortably inside DS_POPOVER_SHADOW_INSET (24dp) so card + shadow never clip.
        val pullLimitPx = with(density) { (if (isJelly) 20.dp else 12.dp).toPx() }
        val maxStretch = if (isJelly) 0.14f else 0.075f
        val poissonRatio = if (isJelly) 0.34f else 0.24f
        val maxGrowthPx = with(density) { (if (isJelly) 6.dp else 3.dp).toPx() }
        val highlightRadiusPx = with(density) { (Ios27Motion.TouchEffectHighlightDiameter * 0.5f).toPx() }

        SideEffect { controller.pullLimitPx = pullLimitPx }

        val pullXAnim = remember { Animatable(0f, 0.05f) }
        val pullYAnim = remember { Animatable(0f, 0.05f) }
        val liftAnim = remember { Animatable(0f, 0.001f) }
        val glowAnim = remember { Animatable(0f, 0.005f) }
        var isLiveDragging by remember { mutableStateOf(false) }

        val pointerActive = controller.isPointerActive
        val isStretching = controller.isStretching

        LaunchedEffect(isStretching, pointerActive, isJelly) {
            if (pointerActive && isStretching) {
                isLiveDragging = true
            } else {
                if (isLiveDragging) {
                    pullXAnim.snapTo(controller.livePullX)
                    pullYAnim.snapTo(controller.livePullY)
                    isLiveDragging = false
                }
                val spec = spring(
                    stiffness = if (isJelly) 320f else 420f,
                    dampingRatio = if (isJelly) 0.62f else 0.78f,
                    visibilityThreshold = 0.05f,
                )
                val vx = controller.releaseVelocityX
                val vy = controller.releaseVelocityY
                launch { pullXAnim.animateTo(0f, spec, initialVelocity = vx) }
                launch { pullYAnim.animateTo(0f, spec, initialVelocity = vy) }
            }
        }

        LaunchedEffect(pointerActive, isStretching, isJelly) {
            val targetLift = when {
                !pointerActive -> 0f
                isStretching -> 1f
                else -> 0.25f
            }
            val liftSpec = if (pointerActive) {
                Ios27Motion.touchEffectLiftSpring(tracking = true)
            } else {
                spring(
                    stiffness = if (isJelly) 320f else 420f,
                    dampingRatio = if (isJelly) 0.66f else 0.80f,
                    visibilityThreshold = 0.001f,
                )
            }
            launch { liftAnim.animateTo(targetLift, liftSpec) }
            if (highlightShape != null) {
                launch {
                    glowAnim.animateTo(
                        targetValue = if (pointerActive) 1f else 0f,
                        animationSpec = tween(
                            durationMillis = if (pointerActive) Ios27Motion.TouchEffectFadeInMs else Ios27Motion.TouchEffectFadeOutMs,
                            easing = if (pointerActive) Ios27Motion.TouchEffectEaseOut else Ios27Motion.TouchEffectEaseInOut,
                        ),
                    )
                }
            }
        }

        this
            .graphicsLayer {
                val activePullX = if (isLiveDragging) controller.livePullX else pullXAnim.value
                val activePullY = if (isLiveDragging) controller.livePullY else pullYAnim.value
                val width = fluidBounds?.width ?: size.width
                val height = fluidBounds?.height ?: size.height
                val t = DsTactilePhysics.computeContinuousStretch(
                    lift = liftAnim.value,
                    pullX = activePullX,
                    pullY = activePullY,
                    limitPx = pullLimitPx,
                    widthPx = width,
                    heightPx = height,
                    maxGrowthPx = maxGrowthPx,
                    maxStretchFraction = maxStretch,
                    poissonRatio = poissonRatio,
                    followFraction = 0.78f,
                )
                transformOrigin = if (fluidBounds != null) {
                    TransformOrigin(
                        (fluidBounds.left + width * t.pivotX) / size.width.coerceAtLeast(1f),
                        (fluidBounds.top + height * t.pivotY) / size.height.coerceAtLeast(1f),
                    )
                } else TransformOrigin(t.pivotX, t.pivotY)
                scaleX = t.shellScaleX
                scaleY = t.shellScaleY
                translationX = t.shellTranslationX
                translationY = t.shellTranslationY
            }
            .then(
                if (highlightShape != null) {
                    Modifier.drawWithCache {
                        val outline = Path().apply {
                            addOutline(highlightShape.createOutline(fluidBounds?.size ?: size, layoutDirection, this@drawWithCache))
                        }
                        val surfaceOffset = fluidBounds?.topLeft ?: Offset.Zero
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
                        val peak = if (isDark) 0.10f else 0.07f
                        onDrawWithContent {
                            drawContent()
                            val glow = glowAnim.value.coerceIn(0f, 1f)
                            val center = controller.touchPoint
                            if (glow > 0.005f && center != Offset.Unspecified && highlightRadiusPx > 1f) {
                                translate(surfaceOffset.x, surfaceOffset.y) {
                                    clipPath(outline) {
                                        translate(center.x, center.y) {
                                            drawCircle(
                                                brush = brush,
                                                radius = radius,
                                                center = Offset.Zero,
                                                alpha = peak * glow,
                                                blendMode = BlendMode.Screen,
                                            )
                                        }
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

/**
 * Registers an individual [DsActionItem] with its enclosing [DsAnchoredPopup]'s slide controller.
 */
@Composable
internal fun Modifier.dsPopupSlideRow(
    rowId: Any,
    enabled: Boolean,
    onClick: () -> Unit,
    onDwell: (() -> Unit)?,
): Modifier {
    val controller = LocalPopupSlideController.current ?: return this
    val latestOnClick by rememberUpdatedState(onClick)
    val latestOnDwell by rememberUpdatedState(onDwell)
    val latestEnabled by rememberUpdatedState(enabled)

    DisposableEffect(controller, rowId) {
        onDispose { controller.unregister(rowId) }
    }

    SideEffect {
        controller.updateMeta(
            id = rowId,
            enabled = latestEnabled,
            onClick = { latestOnClick() },
            onDwell = latestOnDwell,
        )
    }

    return onGloballyPositioned { coords ->
        val host = controller.pillHostCoordinates ?: controller.outerCoordinates
        if (host != null && host.isAttached && coords.isAttached) {
            val bounds = host.localBoundingBoxOf(coords, clipBounds = false)
            controller.register(
                DsPopupSlideItem(
                    id = rowId,
                    boundsInHost = bounds,
                    enabled = latestEnabled,
                    onClick = { latestOnClick() },
                    onDwell = latestOnDwell,
                )
            )
        }
    }
}
