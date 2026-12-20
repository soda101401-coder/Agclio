package ai.antigem.ui.designsystem

import ai.antigem.theme.LocalReducedMotion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.delay

enum class DsRouteMotionKind { Route, Sheet, Gesture }

/**
 * Aggregated motion coordinator matching FlClash/prism_ui's `_RouteMotion`:
 * tracks active route transitions, sheet animations, and interactive drags across nested scopes
 * so heavy subtrees can defer non-critical recomputations while surfaces are moving.
 */
@Stable
class DsRouteMotionState(
    private val parent: DsRouteMotionState? = null,
    private val reducedMotion: () -> Boolean = { false },
) {
    private val routeTokens = mutableStateMapOf<Any, Boolean>()
    private val sheetTokens = mutableStateMapOf<Any, Boolean>()
    private val dragTokens = mutableStateMapOf<Any, Boolean>()

    val isRouteTransitioning: Boolean
        get() = !reducedMotion() && (
            routeTokens.values.any { it } || (parent?.isRouteTransitioning == true)
        )

    val isSheetMoving: Boolean
        get() = !reducedMotion() && (
            sheetTokens.values.any { it } || (parent?.isSheetMoving == true)
        )

    val isGestureActive: Boolean
        get() = dragTokens.values.any { it } || (parent?.isGestureActive == true)

    val isMoving: Boolean
        get() = isRouteTransitioning || isSheetMoving || isGestureActive

    var isSettled by mutableStateOf(!isMoving)
        internal set

    fun setMotion(token: Any, kind: DsRouteMotionKind, active: Boolean) {
        val map = when (kind) {
            DsRouteMotionKind.Route -> routeTokens
            DsRouteMotionKind.Sheet -> sheetTokens
            DsRouteMotionKind.Gesture -> dragTokens
        }
        if (active) map[token] = true else map.remove(token)
    }

    fun clearToken(token: Any) {
        routeTokens.remove(token)
        sheetTokens.remove(token)
        dragTokens.remove(token)
    }
}

val LocalRouteMotionState = staticCompositionLocalOf<DsRouteMotionState?> { null }

/**
 * True while the enclosing route or sheet is actively transitioning or dragged.
 * Infinite decorative loops and heavy deferred updates pause cleanly while true.
 */
val LocalRouteMotionActive = compositionLocalOf { false }

/**
 * Registers a scoped motion signal into [LocalRouteMotionState] with guaranteed cleanup on
 * disposal so interrupted animations or popped sheets can never leave motion stuck active.
 */
@Composable
fun DsRouteMotionToken(
    active: Boolean,
    kind: DsRouteMotionKind = DsRouteMotionKind.Route,
) {
    val state = LocalRouteMotionState.current ?: return
    val token = remember { Any() }
    SideEffect {
        state.setMotion(token, kind, active)
    }
    DisposableEffect(state, token) {
        onDispose { state.clearToken(token) }
    }
}

/**
 * Settling gate matching FlClash/prism_ui's `route_motion_hold.dart`:
 * becomes active synchronously on the same frame [isMoving] turns true and releases
 * after [settleGraceMs] once motion stops. Adds no extra layout node.
 */
@Composable
fun DsRouteMotionHold(
    isMoving: Boolean,
    settleGraceMs: Long = 32L,
    content: @Composable () -> Unit,
) {
    val parent = LocalRouteMotionState.current
    val reduced = LocalReducedMotion.current
    val state = remember(parent) { DsRouteMotionState(parent = parent, reducedMotion = { reduced }) }
    val token = remember { Any() }

    SideEffect {
        state.setMotion(token, DsRouteMotionKind.Route, isMoving)
    }
    DisposableEffect(state, token) {
        onDispose { state.clearToken(token) }
    }

    val movingNow = !reduced && state.isMoving
    LaunchedEffect(state, movingNow, settleGraceMs) {
        if (movingNow) {
            state.isSettled = false
        } else if (!state.isSettled) {
            if (settleGraceMs > 0L) delay(settleGraceMs)
            state.isSettled = true
        }
    }

    CompositionLocalProvider(
        LocalRouteMotionState provides state,
        LocalRouteMotionActive provides (movingNow || !state.isSettled),
    ) {
        content()
    }
}

/**
 * Mirrors FlClash `RouteSettledMixin`: returns `true` once enclosing route/sheet motion has
 * remained idle for [settleGraceMs] (or immediately under reduced motion).
 */
@Composable
fun rememberRouteMotionSettled(settleGraceMs: Long = 32L): State<Boolean> {
    val reduced = LocalReducedMotion.current
    val active = LocalRouteMotionActive.current
    val settled = remember { mutableStateOf(reduced || !active) }
    LaunchedEffect(reduced, active, settleGraceMs) {
        if (reduced) {
            settled.value = true
        } else if (active) {
            settled.value = false
        } else if (!settled.value) {
            if (settleGraceMs > 0L) delay(settleGraceMs)
            settled.value = true
        }
    }
    return settled
}

/**
 * Mirrors FlClash `RouteMotionHoldMixin`: holds the last committed [value] while enclosing
 * route/sheet motion is active and flushes the latest value once settled (last-write-wins).
 */
@Composable
fun <T> rememberDeferredDuringRouteMotion(value: T): T {
    val reduced = LocalReducedMotion.current
    val active = LocalRouteMotionActive.current
    var committed by remember { mutableStateOf(value) }
    if (reduced || !active) {
        committed = value
    }
    return committed
}
