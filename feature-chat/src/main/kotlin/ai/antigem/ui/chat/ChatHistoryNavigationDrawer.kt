package ai.antigem.ui.chat

import ai.antigem.navigation.appPredictiveBackForeground
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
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
            Box(
                Modifier.onSizeChanged { drawerWidth = it.width }
                    .appPredictiveBackForeground(back, exitDirection = start)
            ) { drawerContent() }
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
