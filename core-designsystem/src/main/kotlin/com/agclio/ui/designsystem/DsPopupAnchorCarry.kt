package com.agclio.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    val anchorCoordsRef = remember { androidx.compose.ui.node.Ref<LayoutCoordinates>() }

    onGloballyPositioned { coords -> anchorCoordsRef.value = coords }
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
                                val coords = anchorCoordsRef.value?.takeIf { it.isAttached } ?: break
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
