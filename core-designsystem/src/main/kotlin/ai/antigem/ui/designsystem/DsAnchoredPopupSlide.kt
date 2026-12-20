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
import kotlinx.coroutines.delay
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
