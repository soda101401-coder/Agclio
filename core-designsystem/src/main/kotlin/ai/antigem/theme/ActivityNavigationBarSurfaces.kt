package ai.antigem.theme

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView

internal class ActivityNavigationBarSurfaces(val view: View) {
    private var source: Any? = null
    var current by mutableStateOf<Color?>(null)
        private set

    fun show(source: Any, surface: Color) {
        this.source = source
        current = surface
    }

    fun clear(source: Any) {
        if (this.source === source) {
            this.source = null
            current = null
        }
    }
}

internal val LocalActivityNavigationBarSurfaces =
    staticCompositionLocalOf<ActivityNavigationBarSurfaces?> { null }

/** Report the overlay's real surface to the Activity's existing system bar owner. */
@Composable
fun ReportActivityNavigationBarSurface(surface: Color?) {
    val owner = LocalActivityNavigationBarSurfaces.current ?: return
    // Dialogs have their own system-bar owner even when they inherit the composition locals.
    if (surface == null || owner.view !== LocalView.current) return
    val source = remember { Any() }
    DisposableEffect(owner, source) {
        onDispose { owner.clear(source) }
    }
    SideEffect { owner.show(source, surface) }
}
