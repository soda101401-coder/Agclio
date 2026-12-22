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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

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

    fun findItemAt(positionInHost: Offset): DsPopupSlideItem? =
        items.values.firstOrNull { item ->
            item.enabled && item.boundsInHost.contains(positionInHost)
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
        val host = outerCoordinates?.takeIf { it.isAttached } ?: return false
        val local = host.screenToLocal(screenPosition)
        val hit = findItemAt(local)
        val w = host.size.width.toFloat()
        val h = host.size.height.toFloat()
        updatePointerStretch(local, w, h, allowStretch = sliding && hit == null)
        return updateHover(hit, sliding = sliding)
    }
}

/**
 * Bridges a single continuous touch gesture across an anchor control in the main window and the
 * separate Android [androidx.compose.ui.window.Popup] window of [DsAnchoredPopup].
 *
 * Attach [Modifier.dsPopupAnchorCarry] to the anchor and pass this state to
 * `DsAnchoredPopup(carryState = state, ...)`. Tapping keeps the popup open for normal clicking;
 * pressing/holding and sliding smoothly highlights rows, stretches the menu when dragged past its
 * edges, and commits on release if resting on a row.
 */
@Stable
class DsPopupCarryState internal constructor() {
    internal var controller: DsPopupSlideController? = null
    internal var onHapticTick: (() -> Unit)? = null

    internal fun attach(controller: DsPopupSlideController, onHapticTick: () -> Unit) {
        this.controller = controller
        this.onHapticTick = onHapticTick
    }

    internal fun detach(controller: DsPopupSlideController) {
        if (this.controller === controller) {
            this.controller = null
            this.onHapticTick = null
        }
    }

    internal fun onCarryMove(screenPosition: Offset, sliding: Boolean) {
        val ctrl = controller ?: return
        val changed = ctrl.updateHoverAtScreen(screenPosition, sliding = sliding)
        if (changed && ctrl.hoveredId != null) {
            onHapticTick?.invoke()
        }
    }

    internal fun onCarryRelease(commitHovered: Boolean) {
        val ctrl = controller ?: return
        if (commitHovered && ctrl.hoveredId != null) {
            ctrl.commitHovered()
        } else {
            ctrl.clearAll()
        }
    }
}

@Composable
fun rememberDsPopupCarryState(): DsPopupCarryState = remember { DsPopupCarryState() }

/**
 * Forwards pointer movement and release from an anchor control to its linked [DsAnchoredPopup]
 * via screen coordinates so a single continuous press-and-slide works across Android Popup windows.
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

    this
        .onGloballyPositioned { coords -> anchorCoords = coords }
        .pointerInput(state, enabled, openImmediately, touchSlop) {
            if (!enabled) return@pointerInput
            coroutineScope {
                awaitPointerEventScope {
                    var activePointerId: Long? = null
                    var downPos = Offset.Zero
                    var slideEngaged = false
                    var holdOpenJob: Job? = null

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val changes = event.changes
                        if (activePointerId == null) {
                            val down = changes.firstOrNull { it.pressed }
                            if (down != null) {
                                activePointerId = down.id.value
                                downPos = down.position
                                slideEngaged = false
                                holdOpenJob?.cancel()
                                if (openImmediately) {
                                    holdOpenJob = launch {
                                        delay(140L)
                                        latestOnOpen?.invoke()
                                    }
                                }
                            }
                        } else {
                            val tracked = changes.firstOrNull { it.id.value == activePointerId }
                            if (tracked == null || !tracked.pressed) {
                                holdOpenJob?.cancel()
                                holdOpenJob = null
                                if (slideEngaged) {
                                    state.onCarryRelease(commitHovered = true)
                                    tracked?.consume()
                                } else {
                                    state.onCarryRelease(commitHovered = false)
                                }
                                activePointerId = null
                                slideEngaged = false
                            } else {
                                val moved = hypot(
                                    (tracked.position.x - downPos.x).toDouble(),
                                    (tracked.position.y - downPos.y).toDouble(),
                                ).toFloat()
                                if (state.controller == null) {
                                    if (moved > touchSlop) {
                                        holdOpenJob?.cancel()
                                        holdOpenJob = null
                                    }
                                } else {
                                    holdOpenJob?.cancel()
                                    holdOpenJob = null
                                    if (!slideEngaged && moved > touchSlop * 0.75f) {
                                        slideEngaged = true
                                    }
                                    val coords = anchorCoords
                                    if (slideEngaged && coords != null && coords.isAttached) {
                                        val screenPos = coords.localToScreen(tracked.position)
                                        state.onCarryMove(screenPos, sliding = true)
                                        tracked.consume()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
}

internal val LocalPopupSlideController = compositionLocalOf<DsPopupSlideController?> { null }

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
): Modifier = composed {
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentHoveredId = controller.hoveredId

    DisposableEffect(carryState, controller, interactive) {
        if (carryState != null && interactive) {
            carryState.attach(controller) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
        onDispose {
            carryState?.detach(controller)
            controller.clearPointerStretch()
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
        .pointerInput(controller, interactive, touchSlop, scrollState) {
            if (!interactive) return@pointerInput
            awaitPointerEventScope {
                var activePointerId: Long? = null
                var downPos = Offset.Zero
                var downItemId: Any? = null
                var slideEngaged = false
                var pulledOutside = false

                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val changes = event.changes
                    if (activePointerId == null) {
                        val down = changes.firstOrNull { it.pressed }
                        if (down != null) {
                            activePointerId = down.id.value
                            downPos = down.position
                            val hit = controller.findItemAt(down.position)
                            downItemId = hit?.id
                            slideEngaged = false
                            pulledOutside = false
                            controller.updatePointerStretch(
                                localPos = down.position,
                                hostWidth = size.width.toFloat(),
                                hostHeight = size.height.toFloat(),
                                allowStretch = false,
                            )
                            if (hit != null) {
                                controller.updateHover(hit, sliding = true)
                            }
                        }
                    } else {
                        val tracked = changes.firstOrNull { it.id.value == activePointerId }
                        if (tracked == null || !tracked.pressed) {
                            if (slideEngaged) {
                                val committed = controller.commitHovered()
                                if (!committed) controller.clearAll()
                                if (committed || pulledOutside) tracked?.consume()
                            } else {
                                controller.clearAll()
                            }
                            activePointerId = null
                            downItemId = null
                            slideEngaged = false
                            pulledOutside = false
                        } else {
                            val w = size.width.toFloat()
                            val h = size.height.toFloat()
                            val pos = tracked.position
                            val overshoot = popupOvershootVector(pos, w, h)
                            val isOutside = overshoot.x != 0f || overshoot.y != 0f
                            val isScrollable = scrollState != null && scrollState.maxValue > 0
                            val moved = hypot(
                                (pos.x - downPos.x).toDouble(),
                                (pos.y - downPos.y).toDouble(),
                            ).toFloat()

                            if (!slideEngaged && (isOutside || moved > touchSlop * 0.6f)) {
                                slideEngaged = true
                            }
                            if (isOutside) {
                                pulledOutside = true
                            }

                            val hit = if (isOutside) null else controller.findItemAt(pos)
                            // When a long menu is actively scrolling inside its bounds, keep hover/stretch quiet.
                            val scrollingInside = isScrollable && !isOutside && !pulledOutside &&
                                abs(pos.y - downPos.y) > touchSlop && abs(pos.y - downPos.y) >= abs(pos.x - downPos.x)

                            if (scrollingInside) {
                                controller.clearHover()
                                controller.updatePointerStretch(pos, w, h, allowStretch = false)
                            } else {
                                val changed = controller.updateHover(hit, sliding = true)
                                if (changed && hit != null) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                controller.updatePointerStretch(pos, w, h, allowStretch = isOutside)
                                // Consume pointer once stretched outside so verticalScroll never jumps on return.
                                if (isOutside) {
                                    tracked.consume()
                                }
                            }
                        }
                    }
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
    val pillFill = dsSoftSelectedFill()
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
                val t = DsTactilePhysics.computeContinuousStretch(
                    lift = liftAnim.value,
                    pullX = activePullX,
                    pullY = activePullY,
                    limitPx = pullLimitPx,
                    widthPx = size.width,
                    heightPx = size.height,
                    maxGrowthPx = maxGrowthPx,
                    maxStretchFraction = maxStretch,
                    poissonRatio = poissonRatio,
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
                        val outline = Path().apply {
                            addOutline(highlightShape.createOutline(this@drawWithCache.size, layoutDirection, this@drawWithCache))
                        }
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
