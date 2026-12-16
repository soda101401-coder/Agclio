package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Scroll-coupled collapse coordinator for dual-layer floating bottom chrome:
 * scrolling down collapses the lower dock/action layer and lets an upper live status
 * pill sink and narrow cleanly into the vacated bottom center; scrolling back up
 * restores both layers with critically damped spring motion.
 */
@Stable
class DsScrollDockCollapseState(
    private val collapseThresholdPx: Float,
    private val expandThresholdPx: Float,
) {
    var collapsed by mutableStateOf(false)
        private set

    internal var lockedExpanded by mutableStateOf(false)
    private var accumDownPx = 0f
    private var accumUpPx = 0f

    fun expand() {
        accumDownPx = 0f
        accumUpPx = 0f
        if (collapsed) collapsed = false
    }

    val connection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (lockedExpanded) {
                expand()
                return Offset.Zero
            }
            val dy = available.y
            if (dy < -0.5f) {
                accumDownPx += -dy
                accumUpPx = 0f
                if (!collapsed && accumDownPx >= collapseThresholdPx) {
                    collapsed = true
                }
            } else if (dy > 0.5f) {
                accumUpPx += dy
                accumDownPx = 0f
                if (collapsed && accumUpPx >= expandThresholdPx) {
                    collapsed = false
                }
            }
            return Offset.Zero
        }
    }
}

@Composable
fun rememberDsScrollDockCollapseState(
    collapseThreshold: Dp = 44.dp,
    expandThreshold: Dp = 20.dp,
    lockedExpanded: Boolean = false,
): DsScrollDockCollapseState {
    val density = LocalDensity.current
    val collapsePx = remember(density, collapseThreshold) { with(density) { collapseThreshold.toPx() } }
    val expandPx = remember(density, expandThreshold) { with(density) { expandThreshold.toPx() } }
    val state = remember(collapsePx, expandPx) {
        DsScrollDockCollapseState(collapseThresholdPx = collapsePx, expandThresholdPx = expandPx)
    }
    state.lockedExpanded = lockedExpanded
    LaunchedEffect(lockedExpanded) {
        if (lockedExpanded) state.expand()
    }
    return state
}

@Composable
fun DsScrollDockCollapseState.animatedProgress(
    lockedExpanded: Boolean = false,
): State<Float> {
    val reducedMotion = AgclioDesign.reducedMotion
    val target = if (!lockedExpanded && collapsed) 1f else 0f
    return animateFloatAsState(
        targetValue = target,
        animationSpec = if (reducedMotion) snap() else spring(
            dampingRatio = 0.88f,
            stiffness = 420f
        ),
        label = "ds_scroll_dock_collapse_progress"
    )
}

/**
 * Slides, slightly scales, and fades out the lower floating dock/action layer as [progress]
 * moves from `0f` (expanded) to `1f` (collapsed). Runs strictly in the draw/graphicsLayer phase.
 */
fun Modifier.dsDockCollapseLowerLayer(
    progress: () -> Float,
    slideDistanceDp: Dp = 72.dp,
): Modifier = graphicsLayer {
    val p = progress().coerceIn(0f, 1f)
    if (p > 0.001f) {
        translationY = slideDistanceDp.toPx() * p
        val s = 1f - 0.06f * p
        scaleX = s
        scaleY = s
        transformOrigin = TransformOrigin(0.5f, 1f)
        alpha = (1f - p * 1.35f).coerceIn(0f, 1f)
    }
}

/**
 * Smoothly sinks an upper live status strip into the space vacated by the collapsing lower dock.
 */
fun Modifier.dsDockCollapseUpperStatus(
    progress: () -> Float,
    sinkDistanceDp: Dp = 56.dp,
): Modifier = graphicsLayer {
    val p = progress().coerceIn(0f, 1f)
    if (p > 0.001f) {
        translationY = sinkDistanceDp.toPx() * p
    }
}
