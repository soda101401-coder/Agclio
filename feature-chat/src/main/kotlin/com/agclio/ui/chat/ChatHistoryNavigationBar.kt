package com.agclio.ui.chat

import com.agclio.theme.ReportActivityNavigationBarSurface
import com.agclio.ui.designsystem.dsGroupedCanvasColor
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.LayoutDirection

@Composable
internal fun rememberChatHistoryNavigationBarReporter(drawerState: DrawerState, isVisible: Boolean): Modifier {
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val windowInfo = LocalWindowInfo.current
    val navigationBars = WindowInsets.navigationBars
    val tappableElement = WindowInsets.tappableElement
    val ime = WindowInsets.ime
    var drawerWidthPx by remember { mutableIntStateOf(0) }
    val coversGestureHandle by remember(drawerState, density, isRtl, windowInfo, navigationBars, tappableElement, ime) {
        derivedStateOf {
            navigationBars.getBottom(density) > 0 &&
                tappableElement.getBottom(density) == 0 && ime.getBottom(density) == 0 &&
                historyDrawerCoversNavigationCenter(
                    windowInfo.containerSize.width, drawerWidthPx, drawerState.currentOffset, isRtl,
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
    isRtl: Boolean = false,
): Boolean {
    if (windowWidthPx <= 0 || drawerWidthPx <= 0 || !drawerOffsetPx.isFinite()) return false
    // Material anchors the sheet from -drawerWidth (closed) to 0 (open), mirrored in RTL (0 to +drawerWidth).
    val center = windowWidthPx / 2f
    return if (isRtl) {
        val left = windowWidthPx - drawerWidthPx + drawerOffsetPx
        val right = windowWidthPx + drawerOffsetPx
        left < center && right >= center
    } else {
        drawerOffsetPx <= center && drawerWidthPx + drawerOffsetPx > center
    }
}
