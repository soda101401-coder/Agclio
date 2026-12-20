package ai.antigem.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.dp

/**
 * Calibrated iOS 27 (`prism_ui` / Xcode 27) physical motion constants shared across
 * anchored popups, confirm dialogs, and elastic-press surfaces.
 */
object Ios27Motion {
    // Alert / DsConfirmDialog (prism_ui/lib/dialog.dart)
    // Critically damped (zeta = 1.0, mass = 1, k = 522.35 -> damping = 45.71, perceptual 275ms).
    const val AlertStiffness = 522.35f
    const val AlertDampingRatio = Spring.DampingRatioNoBouncy
    const val AlertEnterInitialScale = 1.20f
    const val AlertScrimAlphaLight = 0.20f
    const val AlertScrimAlphaDark = 0.48f
    const val AlertPressedFillShare = 0.40f
    const val AlertExitAlphaThreshold = 0.015f
    val AlertCornerRadius = 34.dp

    // Anchored Menu / DsAnchoredPopup (prism_ui/lib/popup.dart)
    const val PopupOpenStiffness = 400f
    const val PopupOpenDampingRatio = 0.754f
    const val PopupCloseStiffness = 195f
    const val PopupCloseDampingRatio = 0.84f
    const val PopupSlidePillStiffness = 520f
    const val PopupSlidePillDampingRatio = 0.82f
    const val SubmenuDwellMillis = 400L

    // ElasticPress (prism_ui/lib/navigation_dock.dart)
    val ElasticPressMaxGrowth = 4.dp
    val ElasticPressMaxPull = 3.dp
    const val ElasticPressInStiffness = 560f
    const val ElasticPressInDampingRatio = 0.82f
    const val ElasticPressReleaseStiffness = 420f
    const val ElasticPressReleaseDampingRatio = 0.72f

    fun alertSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = AlertDampingRatio,
            stiffness = AlertStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupOpenSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupOpenDampingRatio,
            stiffness = PopupOpenStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupCloseSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupCloseDampingRatio,
            stiffness = PopupCloseStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupAlphaSpring(open: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else if (open) {
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 620f,
                visibilityThreshold = 0.005f,
            )
        } else {
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 480f,
                visibilityThreshold = 0.01f,
            )
        }

    fun slidePillSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupSlidePillDampingRatio,
            stiffness = PopupSlidePillStiffness,
            visibilityThreshold = 0.5f,
        )

    fun elasticPressIn(): SpringSpec<Float> =
        spring(
            dampingRatio = ElasticPressInDampingRatio,
            stiffness = ElasticPressInStiffness,
            visibilityThreshold = 0.001f,
        )

    fun elasticPressRelease(): SpringSpec<Float> =
        spring(
            dampingRatio = ElasticPressReleaseDampingRatio,
            stiffness = ElasticPressReleaseStiffness,
            visibilityThreshold = 0.001f,
        )
}
