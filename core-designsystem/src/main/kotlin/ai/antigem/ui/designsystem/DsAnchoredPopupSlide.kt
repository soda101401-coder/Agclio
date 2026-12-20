package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.Ios27Motion
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot

/** Registered row target inside a [DsAnchoredPopup] for Press-and-Slide selection. */
internal data class DsPopupSlideItem(
    val id: Any,
    val boundsInHost: Rect,
    val enabled: Boolean,
    val onClick: () -> Unit,
    val onDwell: (() -> Unit)? = null,
)

/**
 * Coordinates Press-and-Slide row highlighting, light selection haptics, and 400ms submenu dwell
 * across all [DsActionItem]s hosted inside a [DsAnchoredPopup].
 */
@Stable
internal class DsPopupSlideController {
    private val items = LinkedHashMap<Any, DsPopupSlideItem>()
    internal var hostCoordinates: LayoutCoordinates? = null

    var hoveredId by mutableStateOf<Any?>(null)
        private set

    var hoveredBounds by mutableStateOf<Rect?>(null)
        private set

    var isSliding by mutableStateOf(false)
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

    /** Updates hover state from a screen-space pointer carried over from an anchor control. */
    fun updateHoverAtScreen(screenPosition: Offset, sliding: Boolean): Boolean {
        val host = hostCoordinates?.takeIf { it.isAttached } ?: return false
        val local = host.screenToLocal(screenPosition)
        return updateHover(findItemAt(local), sliding = sliding)
    }
}

/**
 * Bridges a single continuous touch gesture across an anchor control in the main window and the
 * separate Android [androidx.compose.ui.window.Popup] window of [DsAnchoredPopup].
 *
 * Attach [Modifier.dsPopupAnchorCarry] to the anchor and pass this state to
 * `DsAnchoredPopup(carryState = state, ...)`. Tapping keeps the popup open for normal clicking;
 * pressing/holding and sliding smoothly highlights rows and commits on release.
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
            ctrl.clearHover()
        }
    }
}

@Composable
fun rememberDsPopupCarryState(): DsPopupCarryState = remember { DsPopupCarryState() }

/**
 * Forwards pointer movement and release from an anchor control to its linked [DsAnchoredPopup]
 * via screen coordinates so a single continuous press-and-slide works across Android Popup windows.
 *
 * When [openImmediately] is true (e.g. a single-purpose picker row), pressing down opens the popup
 * immediately; when false (e.g. a button with a primary tap and a long-press menu), it passively
 * forwards the active finger once the popup becomes open without hijacking the primary tap.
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
    var anchorCoords by remember { androidx.compose.runtime.mutableStateOf<LayoutCoordinates?>(null) }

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
                                    // Brief hold delay lets vertical scroll gestures claim the drag cleanly.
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
                                    // Cancel pending hold-open if the user starts scrolling before the popup opens.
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
 * Attaches Press-and-Slide pointer tracking, spring-animated sliding pill highlight, light
 * selection haptics, and 400ms submenu dwell to a [DsAnchoredPopup] content container.
 */
@Composable
internal fun Modifier.dsPopupSlideContainer(
    controller: DsPopupSlideController,
    interactive: Boolean,
    carryState: DsPopupCarryState? = null,
): Modifier = composed {
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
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

    DisposableEffect(carryState, controller, interactive) {
        if (carryState != null && interactive) {
            carryState.attach(controller) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
        onDispose {
            carryState?.detach(controller)
        }
    }

    // 400ms dwell timer for submenu parent rows while finger holds or slides over them.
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
            controller.hostCoordinates = coords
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
        .pointerInput(controller, interactive, touchSlop) {
            if (!interactive) return@pointerInput
            awaitPointerEventScope {
                var activePointerId: Long? = null
                var downPos = Offset.Zero
                var downItemId: Any? = null
                var slideEngaged = false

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
                            if (hit != null) {
                                controller.updateHover(hit, sliding = true)
                            }
                        }
                    } else {
                        val tracked = changes.firstOrNull { it.id.value == activePointerId }
                        if (tracked == null || !tracked.pressed) {
                            if (slideEngaged) {
                                // User slid across rows: commit the row currently under the finger.
                                controller.commitHovered()
                                tracked?.consume()
                            } else {
                                controller.clearHover()
                            }
                            activePointerId = null
                            downItemId = null
                            slideEngaged = false
                        } else {
                            val hit = controller.findItemAt(tracked.position)
                            val moved = hypot(
                                (tracked.position.x - downPos.x).toDouble(),
                                (tracked.position.y - downPos.y).toDouble(),
                            ).toFloat()
                            if (!slideEngaged && (hit?.id != downItemId || moved > touchSlop * 0.6f)) {
                                slideEngaged = true
                            }
                            val changed = controller.updateHover(hit, sliding = true)
                            if (changed && hit != null) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                }
            }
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
        val host = controller.hostCoordinates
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
