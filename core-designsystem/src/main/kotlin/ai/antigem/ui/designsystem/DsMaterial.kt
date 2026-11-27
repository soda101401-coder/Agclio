package ai.antigem.ui.designsystem

import ai.antigem.theme.ThemeManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource

private val LocalMaterialBackdrop = compositionLocalOf<HazeState?> { null }

/** One capture coordinator per app host. Standard mode installs no capture or effect modifiers. */
@Composable
fun DsMaterialHost(content: @Composable () -> Unit) {
    val state = remember { HazeState() }
    CompositionLocalProvider(LocalMaterialBackdrop provides state, content = content)
}

/** Capture only the visible route. Never capture floating chrome inside its own source. */
@Composable
fun Modifier.dsMaterialSource(visible: Boolean = true): Modifier {
    val state = LocalMaterialBackdrop.current
    return if (visible && ThemeManager.frostedGlassEnabled && state != null) hazeSource(state) else this
}

@Composable
fun dsMaterialHasBackdrop(): Boolean =
    ThemeManager.frostedGlassEnabled && LocalMaterialBackdrop.current != null

/** Call on an overlay outside the captured layout, not on the text or its background source. */
@Composable
fun Modifier.dsMaterialBackdrop(shape: Shape, base: Color): Modifier {
    val state = LocalMaterialBackdrop.current
    if (!ThemeManager.frostedGlassEnabled || state == null) return this
    val radius = ThemeManager.glassBlurRadius.dp
    val style = remember(base, radius) {
        HazeStyle(
            backgroundColor = base.copy(alpha = 1f),
            tint = HazeTint(base.copy(alpha = 0.76f)),
            blurRadius = radius,
            noiseFactor = 0f,
            fallbackTint = HazeTint(base.copy(alpha = 1f))
        )
    }
    return clip(shape).hazeEffect(state = state, style = style)
}
