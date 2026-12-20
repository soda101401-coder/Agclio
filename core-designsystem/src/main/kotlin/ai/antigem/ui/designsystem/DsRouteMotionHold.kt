package ai.antigem.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * True while the enclosing route is actively transitioning (push/pop animation or covered
 * underneath another route). Infinite decorative loops pause cleanly while true.
 */
val LocalRouteMotionActive = compositionLocalOf { false }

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
    var held by remember { mutableStateOf(isMoving) }
    LaunchedEffect(isMoving, settleGraceMs) {
        if (isMoving) {
            held = true
        } else if (held) {
            if (settleGraceMs > 0L) delay(settleGraceMs)
            held = false
        }
    }
    CompositionLocalProvider(LocalRouteMotionActive provides (isMoving || held)) {
        content()
    }
}
