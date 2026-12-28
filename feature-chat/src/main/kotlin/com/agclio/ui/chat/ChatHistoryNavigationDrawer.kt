package com.agclio.ui.chat

import com.agclio.navigation.appPredictiveBackForeground
import com.agclio.navigation.rememberAppPredictiveBackProgress
import com.agclio.ui.designsystem.DsRouteMotionHold
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Only the full-screen history route opts in. Register before the drawer children, so search,
 * teams and the workspace detail own Back first. Material still handles regular horizontal swipes,
 * pane semantics and scrim taps. The sheet uses the overload without its own Back controller.
 */
@Composable
internal fun ChatHistoryNavigationDrawer(
    drawerState: DrawerState,
    gesturesEnabled: Boolean,
    drawerContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val back = rememberAppPredictiveBackProgress(
        enabled = gesturesEnabled && drawerState.targetValue == DrawerValue.Open,
        holdOffscreenAfterCommit = true,
        routeKey = drawerState,
    ) {
        // The layer has already travelled all the way to the start edge. Never play close() again.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { drawerState.snapTo(DrawerValue.Closed) }
    }
    val scrim = DrawerDefaults.scrimColor
    val start = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f
    var drawerWidth by remember { mutableIntStateOf(0) }
    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = gesturesEnabled && !back.isPreviewActive,
        scrimColor = Color.Transparent,
        drawerContent = {
            val moving by remember(drawerState) {
                derivedStateOf {
                    val offset = drawerState.currentOffset
                    drawerState.isAnimationRunning ||
                        (drawerWidth > 0 && offset.isFinite() && abs(offset) > .5f && abs(offset) < drawerWidth - .5f)
                }
            }
            DsRouteMotionHold(isMoving = moving || back.isPreviewActive) {
                Box(
                    Modifier.onSizeChanged { drawerWidth = it.width }
                        .appPredictiveBackForeground(back, exitDirection = start)
                ) { drawerContent() }
            }
        },
    ) {
        // Material's default scrim only follows the drag offset. Include predictive travel in the
        // draw phase as well so it doesn't flash off at the final snap or recompose the timeline.
        Box(Modifier.fillMaxSize().drawWithContent {
            drawContent()
            val width = drawerWidth
            val x = drawerState.currentOffset
            if (width > 0 && x.isFinite()) {
                val fraction = (1f - abs(x) / width).coerceIn(0f, 1f) * (1f - back.foregroundTravel)
                if (fraction > 0f) drawRect(scrim.copy(alpha = scrim.alpha * fraction))
            }
        }) { content() }
    }
}

// When the child pager owns the horizontal gesture, only its unused start-edge drag can open
// history. A successful drag release still goes through the existing drawer's open animation.
@Composable
internal fun rememberHistoryPagerEdgeHandoff(
    pager: PagerState,
    drawer: DrawerState,
    enabled: Boolean,
): NestedScrollConnection {
    val latestEnabled by rememberUpdatedState(enabled)
    val scope = rememberCoroutineScope()
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val flingThreshold = with(LocalDensity.current) { 400.dp.toPx() }
    val handoff = remember(pager, drawer, direction, flingThreshold) {
        HistoryPagerEdgeHandoff(
            canOpen = {
                latestEnabled && pager.settledPage == 0 && !pager.canScrollBackward &&
                    drawer.isClosed && drawer.targetValue == DrawerValue.Closed
            },
            direction = direction,
            flingThreshold = flingThreshold,
            // Match Material's positional threshold (half the actual closed drawer travel).
            distanceThreshold = { abs(drawer.currentOffset) * 0.5f },
            open = { scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.open() } },
        )
    }
    LaunchedEffect(pager, handoff) {
        pager.interactionSource.interactions.collect(handoff::onInteraction)
    }
    return handoff
}

private class HistoryPagerEdgeHandoff(
    private val canOpen: () -> Boolean,
    private val direction: Float,
    private val flingThreshold: Float,
    private val distanceThreshold: () -> Float,
    private val open: () -> Unit,
) : NestedScrollConnection {
    private var drag: DragInteraction.Start? = null
    private var released = false
    private var distance = 0f
    private var velocity: Float? = null

    private fun reset() {
        drag = null
        released = false
        distance = 0f
        velocity = null
    }

    fun onInteraction(interaction: Interaction) {
        when (interaction) {
            is DragInteraction.Start -> {
                reset()
                if (canOpen()) drag = interaction
            }
            is DragInteraction.Stop -> if (interaction.start == drag) {
                released = true
                finishIfReleased()
            }
            is DragInteraction.Cancel -> if (interaction.start == drag) reset()
        }
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || drag == null || released) return Offset.Zero
        if (consumed.x != 0f || !canOpen()) {
            reset()
            return Offset.Zero
        }
        val openingDistance = available.x * direction
        if (openingDistance <= 0f) return Offset.Zero
        distance += openingDistance
        return Offset(available.x, 0f)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (drag != null) {
            velocity = available.x * direction
            finishIfReleased()
        }
        return Velocity.Zero
    }

    private fun finishIfReleased() {
        val releaseVelocity = velocity ?: return
        if (!released) return
        val threshold = distanceThreshold()
        val shouldOpen = canOpen() && distance > 0f && threshold > 0f &&
            (distance >= threshold || releaseVelocity >= flingThreshold)
        reset()
        if (shouldOpen) open()
    }
}
