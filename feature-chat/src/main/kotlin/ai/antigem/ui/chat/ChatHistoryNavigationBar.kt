package ai.antigem.ui.chat

import ai.antigem.theme.ReportActivityNavigationBarSurface
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo

@Composable
internal fun rememberChatHistoryNavigationBarReporter(drawerState: DrawerState, isVisible: Boolean): Modifier {
    val density = LocalDensity.current
    val windowInfo = LocalWindowInfo.current
    val navigationBars = WindowInsets.navigationBars
    val tappableElement = WindowInsets.tappableElement
    val ime = WindowInsets.ime
    var drawerWidthPx by remember { mutableIntStateOf(0) }
    val coversGestureHandle by remember(drawerState, density, windowInfo, navigationBars, tappableElement, ime) {
        derivedStateOf {
            navigationBars.getBottom(density) > 0 &&
                tappableElement.getBottom(density) == 0 && ime.getBottom(density) == 0 &&
                historyDrawerCoversNavigationCenter(
                    windowInfo.containerSize.width, drawerWidthPx, drawerState.currentOffset,
                )
        }
    }
    ReportActivityNavigationBarSurface(if (isVisible && coversGestureHandle) dsGroupedCanvasColor() else null)
    return Modifier.onSizeChanged { drawerWidthPx = it.width }
}

internal fun historyDrawerCoversNavigationCenter(
    windowWidthPx: Int,
    drawerWidthPx: Int,
    drawerOffsetPx: Float,
): Boolean {
    if (windowWidthPx <= 0 || drawerWidthPx <= 0 || !drawerOffsetPx.isFinite()) return false
    // Material anchors the sheet from -drawerWidth (closed) to 0 (open), mirrored in RTL.
    val center = windowWidthPx / 2f
    return drawerOffsetPx <= center && drawerWidthPx + drawerOffsetPx > center
}
