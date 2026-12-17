package ai.antigem.theme

import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable

/** The added water-drop shape and enhanced tactile profile are an explicit style, not the default. */
internal fun usesJellyPopupMotion(style: PopupMotionStyle, reduced: Boolean): Boolean =
    !reduced && style == PopupMotionStyle.JELLY

/** Composer gesture menus use the same switch as the shared popup motion. */
@Composable
fun isJellyPopupMotionEnabled(): Boolean =
    usesJellyPopupMotion(ThemeManager.popupMotionStyle, LocalReducedMotion.current)

/** Shared M03/M05/M06 return. Relative easing keeps an interrupted popup on its current frame. */
internal object AppPopupLanding {
    private fun duration(style: PopupMotionStyle) = if (style == PopupMotionStyle.JELLY) 185 else 165

    fun scaleX(style: PopupMotionStyle): TweenSpec<Float> = tween(duration(style), easing = AppMotion.Easings.PopupGather)
    fun scaleY(style: PopupMotionStyle): TweenSpec<Float> = tween(duration(style), easing = AppMotion.Easings.PopupFold)
    fun <T> finish(style: PopupMotionStyle): TweenSpec<T> = tween(duration(style), easing = AppMotion.Easings.PopupSettle)

    // Compress the anchor during the last third, so its spring releases on the landing frame.
    fun impact(style: PopupMotionStyle): TweenSpec<Float> {
        val total = duration(style)
        val compression = total / 3
        return tween(compression, delayMillis = total - compression, easing = AppMotion.Easings.EmphasizedAccelerate)
    }
}
