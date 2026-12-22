package ai.antigem.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Calibrated iOS 27 (`prism_ui` / Xcode 27) physical motion constants shared across
 * page transitions, notification banners, anchored popups, confirm dialogs, and elastic-press surfaces.
 */
object Ios27Motion {
    // Page Push / Pop (prism_ui/lib/page_transition.dart)
    // Critically damped (zeta = 1.0) 300ms spring launched at 9x distance per second.
    const val PagePushSeconds = 0.30f
    const val PagePushLaunchSpeed = 9.0f
    val PagePushEasing: Easing = criticallyDampedSpringEasing(
        seconds = PagePushSeconds,
        launchSpeed = PagePushLaunchSpeed,
    )

    // Notification Banner (prism_ui/lib/banner.dart)
    // mass = 1, stiffness = 256, damping = 27.2 => zeta = 27.2 / (2 * sqrt(256)) = 0.85.
    const val BannerDropStiffness = 256f
    const val BannerDropDamping = 27.2f
    val BannerDropDampingRatio: Float = BannerDropDamping / (2f * sqrt(BannerDropStiffness))
    const val BannerExitDurationMs = 170
    val BannerPullExtent = 40.dp
    const val BannerPullCoefficient = 0.55f
    const val BannerDismissVelocityDpPerSec = 700f
    const val BannerDismissFraction = 0.5f
    const val BannerReboundVisibilityThresholdPx = 0.5f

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

    // Anchored Menu Bouncy & Droplet Return (prism_ui/lib/popup.dart)
    const val PopupBouncyOpenStiffness = 460f
    const val PopupBouncyOpenDampingRatio = 0.80f
    const val PopupBouncyCloseStiffness = 210f
    const val PopupBouncyCloseDampingRatio = 0.84f
    const val PopupDropletReturnStiffness = 165f
    const val PopupDropletReturnDampingRatio = 0.80f

    // Agclio's two-axis droplet adaptation. Prism's opening uses one 400 / 0.754 spring.
    // Opening: X leads (460 / 0.78); Y reuses Prism's opening spring.
    // Closing: Y leads (210 / 0.84); X retains the softer droplet tail (165 / 0.80).
    const val PopupDropletOpenXStiffness = 460f
    const val PopupDropletOpenXDampingRatio = 0.78f
    const val PopupDropletOpenYStiffness = PopupOpenStiffness
    const val PopupDropletOpenYDampingRatio = PopupOpenDampingRatio
    const val PopupDropletCloseXStiffness = PopupDropletReturnStiffness
    const val PopupDropletCloseXDampingRatio = PopupDropletReturnDampingRatio
    const val PopupDropletCloseYStiffness = PopupBouncyCloseStiffness
    const val PopupDropletCloseYDampingRatio = PopupBouncyCloseDampingRatio

    // TelegramMessenger/Telegram-iOS TouchEffect.swift (2d3694841e804, GPL-2.0-or-later).
    // Independent Compose mapping of the spring parameters and fixed radial highlight.
    const val TouchEffectLiftOnMass = 1.36f
    const val TouchEffectLiftOnStiffness = 568f
    const val TouchEffectLiftOnDamping = 39.7f
    const val TouchEffectLiftOffMass = 2f
    const val TouchEffectLiftOffStiffness = 460f
    const val TouchEffectLiftOffDamping = 21.8f
    const val TouchEffectFadeInMs = 120
    const val TouchEffectFadeOutMs = 220
    val TouchEffectHighlightDiameter = 300.dp

    // Pull / Swipe-to-trigger droplet arm pop & rebound (iOS 27 Messages reply & pull-to-create)
    const val PullTriggerArmPopStiffness = 480f
    const val PullTriggerArmPopDampingRatio = 0.58f
    const val PullTriggerReturnStiffness = PopupOpenStiffness
    const val PullTriggerReturnDampingRatio = PopupOpenDampingRatio
    val TouchEffectEaseOut: Easing = CubicBezierEasing(0f, 0f, 0.58f, 1f)
    val TouchEffectEaseInOut: Easing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)

    fun touchEffectLiftSpring(tracking: Boolean): SpringSpec<Float> {
        val mass = if (tracking) TouchEffectLiftOnMass else TouchEffectLiftOffMass
        val stiffness = if (tracking) TouchEffectLiftOnStiffness else TouchEffectLiftOffStiffness
        val damping = if (tracking) TouchEffectLiftOnDamping else TouchEffectLiftOffDamping
        return spring(
            stiffness = stiffness / mass,
            dampingRatio = damping / (2f * sqrt(stiffness * mass)),
            visibilityThreshold = 0.001f,
        )
    }

    // Inline Disclosure Unfold (prism_ui/lib/collapsible_section.dart)
    const val UnfoldStiffness = 631.65f
    const val UnfoldDampingRatio = Spring.DampingRatioNoBouncy

    // ElasticPress (prism_ui/lib/navigation_dock.dart)
    const val ElasticPressPressGrowth = 0.125f
    const val ElasticPressMaxGrowthDp = 16f
    const val ElasticPressLiftSnap = 0.975f
    const val ElasticPressHoverSwell = 0.4f
    const val ElasticPressPullLimitFraction = 7f / 32f
    const val ElasticPressPullStretch = 0.5f
    const val ElasticPressRubberBandGain = 0.55f
    const val ElasticPressRestEpsilon = 0.001f
    val ElasticPressMaxGrowth = 16.dp
    val ElasticPressMaxPull = 16.dp
    const val ElasticPressInStiffness = 311f
    const val ElasticPressInDampingRatio = 0.593f
    const val ElasticPressTrackStiffness = 2741.5568f
    const val ElasticPressTrackDampingRatio = 1.0f
    const val ElasticPressReleaseStiffness = 311f
    const val ElasticPressReleaseDampingRatio = 0.593f

    // Interactive DragBack (prism_ui/lib/drag_back.dart)
    // _followSpring: 80ms, bounce 0.15 => k = (2*PI/0.08)^2 = 6168.5028, zeta = 0.85
    // _releaseSpring: 300ms, bounce 0.15 => k = (2*PI/0.30)^2 = 438.6491, zeta = 0.85
    const val DragBackFollowStiffness = 6168.5028f
    const val DragBackFollowDampingRatio = 0.85f
    const val DragBackReleaseStiffness = 438.6491f
    const val DragBackReleaseDampingRatio = 0.85f
    const val DragBackPopReach = 0.4665f
    const val DragBackPopLeadSeconds = 0.35f
    const val DragBackFlickRampStart = 1.0f
    const val DragBackFlickSpeed = 1.5f
    const val DragBackFlickBoost = 4.25f
    const val DragBackRubberCoefficient = 0.55f
    const val DragBackRubberReach = 0.5f

    // TopBar Glass Item Presence (prism_ui/lib/bar_item_presence.dart)
    // _presenceSpring: 416ms, bounce 0.25 => k = (2*PI/0.416)^2 = 228.1204, zeta = 0.75
    const val BarItemPresenceStiffness = 228.1204f
    const val BarItemPresenceDampingRatio = 0.75f
    const val BarItemAbsentScale = 1.2f
    const val BarItemSwappedGlyphScale = 0.2f

    /**
     * Analytical critically damped spring sampled over [seconds] with initial velocity [launchSpeed]
     * (in normalized distance units per second). Linearly removes any tiny residual at t = [seconds]
     * so Compose seekable transitions land cleanly on 1.0.
     */
    fun criticallyDampedSpringEasing(
        seconds: Float = PagePushSeconds,
        launchSpeed: Float = PagePushLaunchSpeed,
    ): Easing {
        val duration = seconds.coerceAtLeast(0.01f)
        val omega = (2.0 * PI) / duration.toDouble()
        val v0 = launchSpeed.toDouble()
        fun raw(t: Double): Double = 1.0 - exp(-omega * t) * (1.0 + (omega - v0) * t)
        val residual = 1.0 - raw(duration.toDouble())
        return Easing { fraction ->
            val u = fraction.coerceIn(0f, 1f).toDouble()
            when {
                u <= 0.0 -> 0f
                u >= 1.0 -> 1f
                else -> (raw(u * duration.toDouble()) + residual * u).toFloat().coerceIn(0f, 1f)
            }
        }
    }

    /** UIKit-style rubber-band resistance: limit * (1 - 1 / (|overshoot| * coeff / limit + 1)) * sign. */
    fun rubberBand(
        overshoot: Float,
        limit: Float,
        coefficient: Float = BannerPullCoefficient,
    ): Float {
        if (overshoot == 0f || limit <= 0f || coefficient <= 0f) return 0f
        val pull = 1f - 1f / (abs(overshoot) * coefficient / limit + 1f)
        return limit * pull * sign(overshoot)
    }

    /** Inverse of [rubberBand] so re-grabbing a surface mid-rebound preserves its exact visual offset. */
    fun inverseRubberBand(
        displaced: Float,
        limit: Float,
        coefficient: Float = BannerPullCoefficient,
    ): Float {
        if (displaced == 0f || limit <= 0f || coefficient <= 0f) return 0f
        val ratio = (abs(displaced) / limit).coerceAtMost(0.999f)
        val raw = (ratio / (1f - ratio)) * (limit / coefficient)
        return raw * sign(displaced)
    }

    fun <T> bannerDropSpring(
        reducedMotion: Boolean = false,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = BannerDropDampingRatio,
            stiffness = BannerDropStiffness,
            visibilityThreshold = visibilityThreshold,
        )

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

    fun popupBouncyOpenSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupBouncyOpenDampingRatio,
            stiffness = PopupBouncyOpenStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupBouncyCloseSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupBouncyCloseDampingRatio,
            stiffness = PopupBouncyCloseStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupDropletReturnSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupDropletReturnDampingRatio,
            stiffness = PopupDropletReturnStiffness,
            visibilityThreshold = 0.001f,
        )

    fun <T> unfoldSpring(
        reducedMotion: Boolean = false,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = UnfoldDampingRatio,
            stiffness = UnfoldStiffness,
            visibilityThreshold = visibilityThreshold,
        )

    fun elasticPressTrack(): SpringSpec<Float> =
        spring(
            dampingRatio = ElasticPressTrackDampingRatio,
            stiffness = ElasticPressTrackStiffness,
            visibilityThreshold = 0.001f,
        )

    fun elasticPressRelease(): SpringSpec<Float> =
        spring(
            dampingRatio = ElasticPressReleaseDampingRatio,
            stiffness = ElasticPressReleaseStiffness,
            visibilityThreshold = 0.001f,
        )

    /** True when displacement + 0.35s velocity projection reaches 46.65% of container width. */
    fun dragBackShouldPop(translationPx: Float, velocityPxPerSec: Float, widthPx: Float): Boolean {
        if (widthPx <= 0f) return false
        return translationPx + DragBackPopLeadSeconds * velocityPxPerSec >= DragBackPopReach * widthPx
    }

    /** Applies iOS 27 flick ramp (1.0 -> 1.5 widths/s boosts release velocity up to 4.25x). */
    fun dragBackReleaseSpeed(widthsPerSecond: Float): Float {
        val boost = ((widthsPerSecond - DragBackFlickRampStart) /
            (DragBackFlickSpeed - DragBackFlickRampStart)).coerceIn(0f, 1f)
        return widthsPerSecond * (1f + (DragBackFlickBoost - 1f) * boost)
    }

    /** Maps raw horizontal drag delta into target px (forward clamped to [0, width], reverse rubber-banded). */
    fun dragBackTargetPx(rawTranslationPx: Float, widthPx: Float): Float {
        if (widthPx <= 0f) return 0f
        return if (rawTranslationPx >= 0f) {
            rawTranslationPx.coerceAtMost(widthPx)
        } else {
            rubberBand(
                overshoot = rawTranslationPx,
                limit = DragBackRubberReach * widthPx,
                coefficient = DragBackRubberCoefficient,
            )
        }
    }

    fun dragBackFollowSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = DragBackFollowDampingRatio,
            stiffness = DragBackFollowStiffness,
            visibilityThreshold = 0.001f,
        )

    fun dragBackReleaseSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = DragBackReleaseDampingRatio,
            stiffness = DragBackReleaseStiffness,
            visibilityThreshold = 0.001f,
        )

    fun barItemPresenceSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = BarItemPresenceDampingRatio,
            stiffness = BarItemPresenceStiffness,
            visibilityThreshold = 0.001f,
        )

    /**
     * `prism_ui/lib/motion.dart` impulse envelope peaking at exactly `1.0` when `timeSec == peakSec`.
     */
    fun riseAndFall(timeSec: Float, peakSec: Float, sharpness: Float): Float {
        if (timeSec <= 0f || peakSec <= 0f || sharpness <= 0f) return 0f
        val x = (timeSec / peakSec).toDouble()
        val s = sharpness.toDouble()
        return (x.pow(s) * exp(s * (1.0 - x))).toFloat()
    }

    fun popupDropletOpenXSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupDropletOpenXDampingRatio,
            stiffness = PopupDropletOpenXStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupDropletOpenYSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupDropletOpenYDampingRatio,
            stiffness = PopupDropletOpenYStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupDropletCloseXSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupDropletCloseXDampingRatio,
            stiffness = PopupDropletCloseXStiffness,
            visibilityThreshold = 0.001f,
        )

    fun popupDropletCloseYSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PopupDropletCloseYDampingRatio,
            stiffness = PopupDropletCloseYStiffness,
            visibilityThreshold = 0.001f,
        )

    fun pullTriggerArmPopSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PullTriggerArmPopDampingRatio,
            stiffness = PullTriggerArmPopStiffness,
            visibilityThreshold = 0.001f,
        )

    fun pullTriggerReturnSpring(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(
            dampingRatio = PullTriggerReturnDampingRatio,
            stiffness = PullTriggerReturnStiffness,
            visibilityThreshold = 0.5f,
        )
}
