package ai.antigem.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable

/** The added water-drop shape and enhanced tactile profile are an explicit style, not the default. */
internal fun usesJellyPopupMotion(style: PopupMotionStyle, reduced: Boolean): Boolean =
    !reduced && style == PopupMotionStyle.JELLY

/** Composer gesture menus use the same switch as the shared popup motion. */
@Composable
fun isJellyPopupMotionEnabled(): Boolean =
    usesJellyPopupMotion(ThemeManager.popupMotionStyle, LocalReducedMotion.current)

/**
 * Shared popup return motion aligned to FlClash (`prism_ui/lib/popup.dart`):
 * - Geometry returns on `dropletSpring` (`stiffness = 165, dampingRatio = 0.80`).
 * - Content fades cleanly over `100ms` so labels disappear crisply during return.
 */
internal object AppPopupLanding {
    const val CONTENT_EXIT_DURATION_MS = 100

    fun scaleX(style: PopupMotionStyle): FiniteAnimationSpec<Float> =
        if (style == PopupMotionStyle.JELLY) {
            Ios27Motion.popupDropletReturnSpring()
        } else {
            spring(dampingRatio = 0.84f, stiffness = 210f, visibilityThreshold = 0.001f)
        }

    fun scaleY(style: PopupMotionStyle): FiniteAnimationSpec<Float> =
        if (style == PopupMotionStyle.JELLY) {
            Ios27Motion.popupDropletReturnSpring()
        } else {
            spring(dampingRatio = 0.84f, stiffness = 210f, visibilityThreshold = 0.001f)
        }

    fun <T> finish(style: PopupMotionStyle): FiniteAnimationSpec<T> =
        if (style == PopupMotionStyle.JELLY) {
            tween(durationMillis = CONTENT_EXIT_DURATION_MS, easing = AppMotion.Easings.EmphasizedAccelerate)
        } else {
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)
        }

    /** Gentle anchor absorption tween synchronized to the droplet return window. */
    fun impact(style: PopupMotionStyle): TweenSpec<Float> =
        tween(
            durationMillis = if (style == PopupMotionStyle.JELLY) 80 else 70,
            easing = AppMotion.Easings.EmphasizedAccelerate,
        )
}
