package com.agclio.ui.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Stable inset source shared by a route's dock and other inset-aware layout modifiers. */
private val LocalHeldImeInsets = staticCompositionLocalOf<WindowInsets?> { null }

private class HeldImeHistory(
    var lastShownPx: Int? = null,
    var previousHeldPx: Int? = null,
)

/**
 * Pure state transition matching FlClash/prism_ui's `KeyboardInsetHold`:
 * - If focus is inside the subtree, never hold (always follow live IME).
 * - While inactive and live IME is rising above the last held/shown inset, keep the older smaller inset.
 * - Once the live IME drops back to or below the held value, release the hold.
 */
internal fun resolveHeldImeBottomPx(
    liveBottomPx: Int,
    previousHeldPx: Int?,
    lastShownPx: Int?,
    isActive: Boolean,
    hasFocusInside: Boolean,
): Int? {
    if (hasFocusInside) return null
    val anchor = previousHeldPx ?: if (isActive) null else lastShownPx
    if (anchor == null || liveBottomPx <= anchor) {
        return if (isActive) null else liveBottomPx
    }
    return anchor
}

/**
 * A held value is route state, not a freshly composed PaddingValues on every IME frame.
 * When there is no hold the normal WindowInsets reads the platform edge directly in layout.
 */
internal class HeldImeInsets(private val live: WindowInsets) : WindowInsets {
    private val history = HeldImeHistory()
    private var heldBottomPx by mutableStateOf<Int?>(null)

    fun update(liveBottomPx: Int, isActive: Boolean, hasFocusInside: Boolean) {
        val held = resolveHeldImeBottomPx(
            liveBottomPx, history.previousHeldPx, history.lastShownPx, isActive, hasFocusInside
        )
        history.previousHeldPx = held
        history.lastShownPx = held ?: liveBottomPx
        heldBottomPx = held
    }

    override fun getBottom(density: Density): Int = heldBottomPx ?: live.getBottom(density)
    override fun getTop(density: Density): Int = if (heldBottomPx == null) live.getTop(density) else 0
    override fun getLeft(density: Density, layoutDirection: LayoutDirection): Int =
        if (heldBottomPx == null) live.getLeft(density, layoutDirection) else 0
    override fun getRight(density: Density, layoutDirection: LayoutDirection): Int =
        if (heldBottomPx == null) live.getRight(density, layoutDirection) else 0
}

/**
 * Prevents background pages or inactive tabs from re-laying out on every frame when a foreground
 * route, sheet, or dialog opens the soft keyboard. Descendants opt in via [Modifier.dsHeldImePadding].
 */
@Composable
fun DsKeyboardInsetHold(
    isActive: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    var hasFocusInside by remember { mutableStateOf(false) }
    val active = rememberUpdatedState(isActive)
    val held = remember(ime) { HeldImeInsets(ime) }

    // Remember the last shown edge even for an unmeasured retained route. The composition
    // never subscribes to the changing pixel value, and active layout never waits for this observer.
    LaunchedEffect(held, density) {
        snapshotFlow { Triple(ime.getBottom(density), active.value, hasFocusInside) }
            .collect { (bottom, routeActive, focused) -> held.update(bottom, routeActive, focused) }
    }

    CompositionLocalProvider(LocalHeldImeInsets provides held) {
        Box(
            modifier = modifier.onFocusChanged { focusState ->
                hasFocusInside = focusState.hasFocus
            },
            propagateMinConstraints = true,
        ) {
            content()
        }
    }
}

/** The same layout-time source can also be used to calculate space for an overlapping dock. */
@Composable
fun dsHeldImeInsets(): WindowInsets = LocalHeldImeInsets.current ?: WindowInsets.ime

/**
 * Drop-in alternative to `Modifier.imePadding()` that respects an enclosing [DsKeyboardInsetHold]
 * while participating in Compose's consumed-insets chain (never double-counting navigation bars).
 */
@Composable
fun Modifier.dsHeldImePadding(): Modifier = windowInsetsPadding(dsHeldImeInsets())

/**
 * Analytical UIKit sheet-spring departure math matching FlClash `prism_ui/lib/keyboard_departure.dart`
 * (`mass = 3, stiffness = 1000` => normalized `k = 1000 / 3`, critically damped `zeta = 1.0`).
 */
object DsKeyboardDepartureMath {
    const val SHEET_SPRING_STIFFNESS: Float = 1000f / 3f
    const val ARRIVAL_TOLERANCE_PX: Float = 0.5f
    const val RETARGET_EPSILON_PX: Float = 0.001f
    val OMEGA: Double = sqrt(SHEET_SPRING_STIFFNESS.toDouble())

    /** Critically damped decay from rest: `(1 + omega * t) * e^(-omega * t)`. */
    fun criticallyDampedDecay(timeSec: Double): Double {
        if (timeSec <= 0.0) return 1.0
        return (1.0 + OMEGA * timeSec) * exp(-OMEGA * timeSec)
    }

    /** Evaluates one edge moving from [from] to [target] at elapsed [timeSec]. */
    fun sample(from: Float, target: Float, timeSec: Double): Float {
        val decay = criticallyDampedDecay(timeSec)
        return (target + (from - target) * decay).toFloat()
    }
}

/**
 * Pure state machine mirroring FlClash `KeyboardDeparture`: enters `isLeaving` the instant
 * text-input focus drops while IME inset > 0 (before Android lowers `WindowInsets.ime`), and
 * cancels cleanly if IME hides completely or rises above `leavingFromPx`.
 */
class DsKeyboardDepartureState {
    var isTyping: Boolean = false
        private set
    var keyboardInsetPx: Float = 0f
        private set
    var leavingFromPx: Float? = null
        private set

    val isLeaving: Boolean get() = leavingFromPx != null

    fun onKeyboardInset(insetPx: Float): Boolean {
        keyboardInsetPx = insetPx.coerceAtLeast(0f)
        val from = leavingFromPx
        if (from != null && (keyboardInsetPx <= 0f || keyboardInsetPx > from)) {
            leavingFromPx = null
            return true
        }
        return false
    }

    fun onTypingChanged(typing: Boolean): Boolean {
        if (typing == isTyping) return false
        isTyping = typing
        val nextFrom = if (typing || keyboardInsetPx <= 0f) null else keyboardInsetPx
        if (nextFrom != leavingFromPx) {
            leavingFromPx = nextFrom
            return true
        }
        return false
    }
}

/**
 * Mirrors FlClash `DepartureGlide`: glides one layout edge along the critically damped sheet
 * spring, restarting cleanly from current [value] whenever the target changes mid-flight.
 */
class DsDepartureGlide {
    private var from: Float? = null
    private var target: Float? = null
    private var startNanos: Long? = null

    var value: Float = 0f
        private set

    val isActive: Boolean get() = from != null

    fun begin(initialValue: Float) {
        from = initialValue
        value = initialValue
        target = null
        startNanos = null
    }

    fun end() {
        from = null
        target = null
        startNanos = null
    }

    fun at(newTarget: Float, frameTimeNanos: Long): Float {
        val currentFrom = from ?: return newTarget
        val prevTarget = target
        val resolvedFrom = if (prevTarget != null && abs(newTarget - prevTarget) > DsKeyboardDepartureMath.RETARGET_EPSILON_PX) {
            startNanos = null
            value.also { from = it }
        } else {
            currentFrom
        }
        target = newTarget
        val t0 = startNanos ?: frameTimeNanos.also { startNanos = it }
        val timeSec = (frameTimeNanos - t0).coerceAtLeast(0L) / 1_000_000_000.0
        value = DsKeyboardDepartureMath.sample(resolvedFrom, newTarget, timeSec)
        return value
    }

    fun isAt(target: Float): Boolean = abs(value - target) < DsKeyboardDepartureMath.ARRIVAL_TOLERANCE_PX
}

