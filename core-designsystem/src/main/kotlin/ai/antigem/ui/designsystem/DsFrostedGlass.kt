package ai.antigem.ui.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls

/**
 * Agclio native frosted glass backdrop: applies Gaussian blur + gentle optical tone balancing
 * (softening busy contrast while lifting dark shadows / brightening light mist) before
 * compositing the theme veil.
 */
internal fun Modifier.dsDrawFrostedBackdrop(
    backdrop: Backdrop,
    shape: Shape,
    blurRadius: Dp,
    tintColor: Color,
    isDark: Boolean,
): Modifier {
    val veilAlpha = (tintColor.alpha * if (isDark) 0.72f else 0.68f).coerceIn(0f, 1f)
    val veil = tintColor.copy(alpha = veilAlpha)
    return drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        shadow = null,
        innerShadow = null,
        highlight = null,
        effects = {
            if (size.width >= 1f && size.height >= 1f) {
                blur(blurRadius.toPx().coerceAtLeast(0.5f))
                colorControls(
                    brightness = if (isDark) 0.03f else 0.06f,
                    contrast = if (isDark) 0.94f else 0.92f,
                    saturation = if (isDark) 1.25f else 1.18f,
                )
            }
        },
        onDrawBackdrop = { drawBackdrop ->
            if (size.width > 0f && size.height > 0f) drawBackdrop()
        },
        onDrawSurface = {
            if (size.width > 0f && size.height > 0f) drawRect(veil)
        },
    )
}

/**
 * Pure-Kotlin Agclio frosted surface tint for non-floating controls sitting on a solid/static
 * canvas where live backdrop capture would recurse or blur a uniform color. Keeps inset frosted
 * controls visually unified with floating frosted glass at zero offscreen-layer cost.
 */
internal fun dsFrostedSurfaceColor(
    backdropColor: Color,
    veilTint: Color,
    isDark: Boolean,
): Color {
    val base = if (backdropColor.alpha < 1f) {
        backdropColor.compositeOver(if (isDark) Color(0xFF121214) else Color(0xFFF2F2F7))
    } else {
        backdropColor
    }
    val baseLuma = 0.2126f * base.red + 0.7152f * base.green + 0.0722f * base.blue
    // Guard pure-white light surfaces so an inset pill never vanishes into a #FFFFFF dialog/card.
    val nearWhiteGuard = !isDark && baseLuma >= 0.96f
    val frostedBase = if (isDark) {
        lerp(base, Color(0xFF262930), 0.28f)
    } else {
        val sample = if (nearWhiteGuard) lerp(base, Color(0xFFE7EAF0), 0.45f) else base
        lerp(sample, Color(0xFFF7F8FA), if (nearWhiteGuard) 0.22f else 0.42f)
    }
    val veilAlpha = (veilTint.alpha * if (isDark) 0.72f else if (nearWhiteGuard) 0.36f else 0.62f).coerceIn(0f, 1f)
    return veilTint.copy(alpha = veilAlpha).compositeOver(frostedBase.copy(alpha = 1f))
}
