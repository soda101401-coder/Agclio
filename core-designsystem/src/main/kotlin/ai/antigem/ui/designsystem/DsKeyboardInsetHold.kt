package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Frozen bottom IME inset (in pixels) provided by [DsKeyboardInsetHold] while an underlying
 * screen or inactive tab is covered by another route or modal sheet. `null` means follow live IME.
 */
val LocalHeldImeBottomPx = staticCompositionLocalOf<Int?> { null }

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
    val liveBottomPx = WindowInsets.ime.getBottom(density)
    var hasFocusInside by remember { mutableStateOf(false) }
    val history = remember { HeldImeHistory() }

    val heldBottomPx = resolveHeldImeBottomPx(
        liveBottomPx = liveBottomPx,
        previousHeldPx = history.previousHeldPx,
        lastShownPx = history.lastShownPx,
        isActive = isActive,
        hasFocusInside = hasFocusInside,
    )
    SideEffect {
        history.previousHeldPx = heldBottomPx
        history.lastShownPx = heldBottomPx ?: liveBottomPx
    }

    CompositionLocalProvider(LocalHeldImeBottomPx provides heldBottomPx) {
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

/**
 * Drop-in alternative to `Modifier.imePadding()` that respects an enclosing [DsKeyboardInsetHold]
 * while participating in Compose's consumed-insets chain (never double-counting navigation bars).
 */
@Composable
fun Modifier.dsHeldImePadding(): Modifier {
    val heldPx = LocalHeldImeBottomPx.current
    return if (heldPx == null) {
        imePadding()
    } else {
        windowInsetsPadding(WindowInsets(bottom = heldPx.coerceAtLeast(0)))
    }
}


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

/**
 * Tracks early keyboard dismissal inside a sheet or floating surface: the instant [hasFocus]
 * drops while `WindowInsets.ime` is raised, glides the bottom inset toward `0` along the
 * critically damped UIKit sheet spring instead of waiting for Android's delayed IME drop.
 * Returns `null` when live `WindowInsets.ime` should be used directly.
 */
@Composable
fun rememberDsKeyboardDepartureBottomPx(
    hasFocus: Boolean,
    enabled: Boolean = true,
): Int? {
    val density = LocalDensity.current
    val liveBottomPx = WindowInsets.ime.getBottom(density)
    val latestLiveBottomPx by rememberUpdatedState(liveBottomPx)
    val state = remember { DsKeyboardDepartureState() }
    val glide = remember { DsDepartureGlide() }
    var isLeaving by remember { mutableStateOf(false) }
    var glidingPx by remember { mutableStateOf<Int?>(null) }

    SideEffect {
        state.onKeyboardInset(liveBottomPx.toFloat())
        state.onTypingChanged(hasFocus)
        isLeaving = enabled && state.isLeaving
    }

    LaunchedEffect(isLeaving) {
        if (!isLeaving) {
            glide.end()
            glidingPx = null
            return@LaunchedEffect
        }
        val startPx = state.leavingFromPx ?: latestLiveBottomPx.toFloat()
        if (startPx <= 0f) {
            glide.end()
            glidingPx = 0
            return@LaunchedEffect
        }
        glide.begin(startPx)
        glidingPx = startPx.roundToInt().coerceIn(0, latestLiveBottomPx.coerceAtLeast(0))
        while (state.isLeaving) {
            val frameNanos = withFrameNanos { it }
            val current = glide.at(0f, frameNanos)
            val clamped = current.roundToInt().coerceIn(0, latestLiveBottomPx.coerceAtLeast(0))
            glidingPx = clamped
            if (glide.isAt(0f) || clamped <= 0) {
                glidingPx = 0
                break
            }
        }
    }

    return if (isLeaving) glidingPx else null
}
