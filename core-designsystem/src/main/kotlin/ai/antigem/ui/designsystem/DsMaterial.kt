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
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeSourceRetention
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

private val LocalMaterialBackdrop = compositionLocalOf<HazeState?> { null }

/** One capture coordinator per app host. Standard mode installs no capture or effect modifiers. */
@Composable
fun DsMaterialHost(content: @Composable () -> Unit) {
    val state = rememberHazeState()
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

/** In-route cards only tint their own background; do not sample a source containing themselves. */
@Composable
fun dsMaterialCardColor(base: Color): Color =
    base.copy(alpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f))

/** Call on an overlay outside the captured layout, not on the text or its background source. */
@Composable
fun Modifier.dsMaterialBackdrop(shape: Shape, base: Color): Modifier {
    val state = LocalMaterialBackdrop.current
    if (!ThemeManager.frostedGlassEnabled || state == null) return this
    val radius = ThemeManager.glassBlurRadius.dp
    val tintAlpha = dsMaterialCardColor(base).alpha
    val style = remember(base, radius, tintAlpha) {
        HazeBlurStyle {
            backgroundColor(base.copy(alpha = 1f))
            colorEffects(listOf(HazeColorEffect.tint(base.copy(alpha = tintAlpha))))
            blurRadius(radius)
            noiseFactor(0f)
            fallbackColorEffect(HazeColorEffect.tint(base.copy(alpha = 1f)))
        }
    }
    return clip(shape).hazeBlur(
        input = HazeInput.Sources(
            state = state,
            retention = HazeSourceRetention.ClearWhenUnavailable
        ),
        style = style
    )
}
