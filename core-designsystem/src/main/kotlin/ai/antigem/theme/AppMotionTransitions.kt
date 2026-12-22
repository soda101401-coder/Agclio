package ai.antigem.theme

import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import ai.antigem.ui.designsystem.LocalRouteMotionActive
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import kotlin.math.roundToInt

/**
 * AntiGem CN 统一原生 Compose 动效规范：
 * 覆盖交互反馈、页面过渡、状态变化、手势物理阻尼与系统级“减少动态效果”降级。
 */
enum class BackTransitionStyle(val label: String) {
    IOS_PARALLAX("视差滑出"),
    RECEDE_CARD("微缩退让"),
    VERTICAL_SHEET("下拉收起")
}

object BackTransitionStylePrefs {
    private const val PREFS_NAME = "back_transition_style_prefs"
    private const val KEY_STYLE = "style"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _style = kotlinx.coroutines.flow.MutableStateFlow(BackTransitionStyle.RECEDE_CARD)
    val style: kotlinx.coroutines.flow.StateFlow<BackTransitionStyle> = _style

    @Synchronized
    fun ensureInit(context: android.content.Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
        prefs = sp
        // Lock to RECEDE_CARD (微缩退让) as the single unified back transition style.
        _style.value = BackTransitionStyle.RECEDE_CARD
    }

    fun setStyle(context: android.content.Context, style: BackTransitionStyle) {
        ensureInit(context)
        prefs?.edit()?.putString(KEY_STYLE, BackTransitionStyle.RECEDE_CARD.name)?.apply()
        _style.value = BackTransitionStyle.RECEDE_CARD
    }
}

@Immutable
object AppMotionTransitions {
    fun notificationEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else fadeIn(tween(AppMotion.Durations.MICRO, easing = LinearEasing)) +
            slideInVertically(
                animationSpec = Ios27Motion.bannerDropSpring(
                    reducedMotion = reducedMotion,
                    visibilityThreshold = IntOffset.VisibilityThreshold,
                )
            ) { -it }

    fun notificationExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else slideOutVertically(
            tween(Ios27Motion.BannerExitDurationMs, easing = AppMotion.Easings.BannerExitEaseIn)
        ) { -it } +
            fadeOut(tween(Ios27Motion.BannerExitDurationMs, easing = AppMotion.Easings.BannerExitEaseIn))

    /** 小型角标 / 状态圆点统一弹入与退出（缩放 0.72f + 淡入淡出）。 */
    fun badgePopEnter(reduced: Boolean = false): EnterTransition =
        if (reduced) EnterTransition.None
        else fadeIn(AppMotion.standardTween(AppMotion.Durations.MICRO, reduced)) +
            scaleIn(initialScale = 0.72f, animationSpec = AppMotion.Springs.snappy(reduced))

    fun badgePopExit(reduced: Boolean = false): ExitTransition =
        if (reduced) ExitTransition.None
        else fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reduced)) +
            scaleOut(targetScale = 0.72f, animationSpec = AppMotion.Springs.snappy(reduced))

    /** iOS 27 TopBar glass item presence (prism_ui/lib/bar_item_presence.dart): 1.2x spring settle. */
    fun barItemPresenceEnter(reducedMotion: Boolean = false): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST)) +
            scaleIn(
                initialScale = Ios27Motion.BarItemAbsentScale,
                animationSpec = Ios27Motion.barItemPresenceSpring(reducedMotion),
            )

    fun barItemPresenceExit(reducedMotion: Boolean = false): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO)) +
            scaleOut(
                targetScale = Ios27Motion.BarItemAbsentScale,
                animationSpec = Ios27Motion.barItemPresenceSpring(reducedMotion),
            )

    fun capsuleContent(reducedMotion: Boolean): ContentTransform =
        if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
        else (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST)) +
            scaleIn(initialScale = 0.96f, animationSpec = AppMotion.Springs.snappy())) togetherWith
            fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO))

    fun searchBarSwitch(toSearch: Boolean, reducedMotion: Boolean): ContentTransform =
        if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
        else {
            val slideSpec = AppMotion.Springs.stepSlide()
            if (toSearch) {
                (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST)) +
                    slideInHorizontally(slideSpec) { it / 8 } +
                    scaleIn(
                        initialScale = 0.96f,
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0.5f),
                        animationSpec = AppMotion.Springs.snappy()
                    )) togetherWith
                    (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO)) +
                        slideOutHorizontally(slideSpec) { -it / 12 })
            } else {
                (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST)) +
                    slideInHorizontally(slideSpec) { -it / 12 }) togetherWith
                    (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO)) +
                        slideOutHorizontally(slideSpec) { it / 10 } +
                        scaleOut(
                            targetScale = 0.96f,
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0.5f),
                            animationSpec = Ios27Motion.popupCloseSpring(reducedMotion)
                        ))
            }
        }

    fun selectionEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST))

    fun selectionExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO))

    /** Full-width horizontal overlays retain their edge travel with common timing. */
    fun sidePanelScrimEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else fadeIn(AppMotion.standardTween(AppMotion.Durations.EMPHASIZED))

    fun sidePanelScrimExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else fadeOut(AppMotion.standardTween(AppMotion.Durations.NORMAL))

    fun sidePanelEnter(reducedMotion: Boolean, fade: Boolean = true): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else slideInHorizontally(
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Sheet.SPRING_STIFFNESS,
                visibilityThreshold = IntOffset.VisibilityThreshold,
            )
        ) { it } +
            (if (fade) sidePanelScrimEnter(false) else EnterTransition.None)

    fun sidePanelExit(reducedMotion: Boolean, fade: Boolean = true): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else slideOutHorizontally(
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Sheet.SPRING_STIFFNESS,
                visibilityThreshold = IntOffset.VisibilityThreshold,
            )
        ) { it } +
            (if (fade) sidePanelScrimExit(false) else ExitTransition.None)

    fun pageSwitch(reducedMotion: Boolean = false): ContentTransform {
        if (reducedMotion) {
            return EnterTransition.None togetherWith ExitTransition.None
        }
        return (fadeIn(tween(AppMotion.Durations.FAST, easing = AppMotion.Easings.EmphasizedDecelerate)) +
            scaleIn(initialScale = 0.985f, animationSpec = Ios27Motion.alertSpring(reducedMotion))) togetherWith
            fadeOut(tween(AppMotion.Durations.MICRO, easing = AppMotion.Easings.EmphasizedAccelerate))
    }

    fun horizontalPush(forward: Boolean = true, reducedMotion: Boolean = false): ContentTransform =
        pagePush(BackTransitionStylePrefs.style.value, forward = forward, reducedMotion = reducedMotion)

    /** NavDisplay seeks the entire animation during a held gesture; keep its endpoint a preview.
     * The navigation framework removes the outgoing destination only when the pop commits.
     */
    fun pagePush(
        style: BackTransitionStyle,
        forward: Boolean = true,
        reducedMotion: Boolean = false
    ): ContentTransform {
        if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None
        val pageCurve = AppMotion.Easings.PagePush
        val offsetSpec = tween<androidx.compose.ui.unit.IntOffset>(AppMotion.Durations.EMPHASIZED, easing = pageCurve)
        val floatSpec = tween<Float>(AppMotion.Durations.EMPHASIZED, easing = pageCurve)
        val zIndex = if (forward) 1f else -1f
        return when (style) {
            BackTransitionStyle.IOS_PARALLAX -> if (forward) {
                ContentTransform(
                    targetContentEnter = slideInHorizontally(offsetSpec) { it },
                    initialContentExit = slideOutHorizontally(offsetSpec) { -(it * 0.30f).roundToInt() },
                    targetContentZIndex = zIndex
                )
            } else {
                ContentTransform(
                    targetContentEnter = slideInHorizontally(offsetSpec) { -(it * 0.30f).roundToInt() },
                    initialContentExit = slideOutHorizontally(offsetSpec) { it },
                    targetContentZIndex = zIndex
                )
            }
            BackTransitionStyle.RECEDE_CARD -> if (forward) {
                ContentTransform(
                    targetContentEnter = slideInHorizontally(offsetSpec) { it },
                    initialContentExit = scaleOut(floatSpec, targetScale = 0.965f),
                    targetContentZIndex = zIndex
                )
            } else {
                ContentTransform(
                    targetContentEnter = scaleIn(floatSpec, initialScale = 0.965f),
                    initialContentExit = slideOutHorizontally(offsetSpec) { it },
                    targetContentZIndex = zIndex
                )
            }
            BackTransitionStyle.VERTICAL_SHEET -> if (forward) {
                ContentTransform(
                    targetContentEnter = slideInVertically(offsetSpec) { it },
                    initialContentExit = scaleOut(floatSpec, targetScale = 0.965f),
                    targetContentZIndex = zIndex
                )
            } else {
                ContentTransform(
                    targetContentEnter = scaleIn(floatSpec, initialScale = 0.965f),
                    initialContentExit = slideOutVertically(offsetSpec) { it },
                    targetContentZIndex = zIndex
                )
            }
        }
    }

    fun predictivePopForStyle(
        style: BackTransitionStyle,
        reducedMotion: Boolean = false,
        direction: Int = 1
    ): ContentTransform {
        if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None
        // Navigation 3 owns the gesture; use the same planar scale and curve as retained pages.
        val backCurve = PageBackCurve
        val offsetSpec = tween<androidx.compose.ui.unit.IntOffset>(AppMotion.Durations.FAST, easing = backCurve)
        val floatSpec = tween<Float>(AppMotion.Durations.FAST, easing = backCurve)
        return if (style == BackTransitionStyle.IOS_PARALLAX) {
            ContentTransform(
                targetContentEnter = slideInHorizontally(offsetSpec) { -(it * 0.30f).roundToInt() * direction },
                initialContentExit = slideOutHorizontally(offsetSpec) { it * direction },
                targetContentZIndex = -1f
            )
        } else {
            ContentTransform(
                targetContentEnter = scaleIn(floatSpec, initialScale = PageBackMinScale),
                initialContentExit = slideOutHorizontally(offsetSpec) { it * direction } +
                    scaleOut(floatSpec, targetScale = PageBackMinScale, transformOrigin = TransformOrigin.Center),
                targetContentZIndex = -1f
            )
        }
    }

    fun expand(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else expandVertically(
            animationSpec = AppMotion.Springs.disclosureSize(),
            expandFrom = Alignment.Top
        ) + fadeIn(tween(AppMotion.Durations.NORMAL, easing = AppMotion.Easings.EmphasizedDecelerate))

    fun collapse(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else shrinkVertically(
            animationSpec = AppMotion.Springs.disclosureSize(),
            shrinkTowards = Alignment.Top
        ) + fadeOut(tween(AppMotion.Durations.NORMAL, easing = AppMotion.Easings.Standard))

    /** 顶栏右上角锚点大卡片弹簧展开转场（对标 FlClash UnfoldMotion，无冲突双重缩放）。 */
    fun topBarExpandCardEnter(
        reducedMotion: Boolean,
        transformOrigin: TransformOrigin = TransformOrigin(1f, 0f),
        style: PopupMotionStyle = PopupMotionStyle.CRISP
    ): EnterTransition = when {
        reducedMotion -> EnterTransition.None
        style == PopupMotionStyle.CRISP -> expandVertically(
            animationSpec = AppMotion.Springs.topBarExpandCardEnter(),
            expandFrom = Alignment.Top
        )
        else -> expandVertically(
            animationSpec = AppMotion.Springs.topBarExpandCardEnter(),
            expandFrom = Alignment.Top
        ) + scaleIn(
            initialScale = topBarExpandCardJellyStartX(style),
            transformOrigin = transformOrigin,
            animationSpec = topBarExpandCardJellyScaleX(true, style, reducedMotion = false)
        ) + fadeIn(AppMotion.Springs.popoverAlpha(open = true, style = style))
    }

    /** 顶栏右上角锚点大卡片收起转场（对标 FlClash UnfoldMotion 与 dropletReturn）。 */
    fun topBarExpandCardExit(
        reducedMotion: Boolean,
        transformOrigin: TransformOrigin = TransformOrigin(1f, 0f),
        style: PopupMotionStyle = PopupMotionStyle.CRISP
    ): ExitTransition = when {
        reducedMotion -> ExitTransition.None
        style == PopupMotionStyle.CRISP -> shrinkVertically(
            animationSpec = AppMotion.Springs.topBarExpandCardExit(),
            shrinkTowards = Alignment.Top
        )
        else -> shrinkVertically(
            animationSpec = AppMotion.Springs.topBarExpandCardExit(),
            shrinkTowards = Alignment.Top
        ) + scaleOut(
            targetScale = topBarExpandCardJellyStartX(style),
            transformOrigin = transformOrigin,
            animationSpec = topBarExpandCardJellyScaleX(false, style, reducedMotion = false)
        ) + fadeOut(AppPopupLanding.finish(style))
    }

    fun topBarExpandCardJellyStartX(style: PopupMotionStyle): Float = when (style) {
        PopupMotionStyle.CRISP -> 1f
        PopupMotionStyle.BOUNCY -> 0.95f
        PopupMotionStyle.JELLY -> 0.92f
    }

    fun topBarExpandCardJellyScaleX(
        open: Boolean,
        style: PopupMotionStyle,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = when {
        reducedMotion || style == PopupMotionStyle.CRISP -> snap()
        open && style == PopupMotionStyle.BOUNCY ->
            Ios27Motion.popupBouncyOpenSpring(reducedMotion = false)
        open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
        else -> AppPopupLanding.scaleX(style)
    }

    fun selectionBarEnter(reducedMotion: Boolean = false): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else slideInVertically(AppMotion.Springs.selectionBarEnter()) { it / 2 } +
            fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST))

    fun selectionBarExit(reducedMotion: Boolean = false): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else slideOutVertically(
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 560f,
                visibilityThreshold = IntOffset.VisibilityThreshold,
            )
        ) { it / 2 } + fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO))

    fun modalEnter(reducedMotion: Boolean = false): EnterTransition =
        if (reducedMotion) EnterTransition.None
        else fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST)) +
            scaleIn(initialScale = 0.92f, animationSpec = AppMotion.Springs.modalEnter())

    fun modalExit(reducedMotion: Boolean = false): ExitTransition =
        if (reducedMotion) ExitTransition.None
        else fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO)) +
            scaleOut(targetScale = 0.97f, animationSpec = Ios27Motion.alertSpring(reducedMotion))

    const val PopoverClosedScale = 0.82f

    fun popoverClosedScale(style: PopupMotionStyle): Float = when (style) {
        PopupMotionStyle.CRISP -> PopoverClosedScale
        PopupMotionStyle.BOUNCY -> 0.72f
        PopupMotionStyle.JELLY -> 0.64f
    }

    fun popoverScale(open: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> = when {
        reducedMotion -> snap()
        open -> AppMotion.Springs.snappy()
        else -> Ios27Motion.popupCloseSpring(reducedMotion)
    }

    fun popoverScaleX(
        open: Boolean,
        style: PopupMotionStyle = PopupMotionStyle.CRISP,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = when {
        reducedMotion -> snap()
        style == PopupMotionStyle.CRISP -> popoverScale(open, reducedMotion = false)
        open && style == PopupMotionStyle.BOUNCY ->
            Ios27Motion.popupBouncyOpenSpring(reducedMotion = false)
        open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
        else -> AppPopupLanding.scaleX(style)
    }

    fun popoverScaleY(
        open: Boolean,
        style: PopupMotionStyle = PopupMotionStyle.CRISP,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = when {
        reducedMotion -> snap()
        style == PopupMotionStyle.CRISP -> popoverScale(open, reducedMotion = false)
        open && style == PopupMotionStyle.BOUNCY ->
            Ios27Motion.popupBouncyOpenSpring(reducedMotion = false)
        open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
        else -> AppPopupLanding.scaleY(style)
    }

    fun popoverAlpha(open: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        popoverAlpha(open = open, style = PopupMotionStyle.CRISP, reducedMotion = reducedMotion)

    fun popoverAlpha(
        open: Boolean,
        style: PopupMotionStyle,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = when {
        reducedMotion -> snap()
        style == PopupMotionStyle.CRISP -> Ios27Motion.popupAlphaSpring(open, reducedMotion)
        open -> Ios27Motion.popupAlphaSpring(open = true, reducedMotion = reducedMotion)
        else -> AppPopupLanding.finish(style)
    }

    fun compactPopoverClosedScaleX(style: PopupMotionStyle): Float = when (style) {
        PopupMotionStyle.CRISP -> 1f
        PopupMotionStyle.BOUNCY -> 0.94f
        PopupMotionStyle.JELLY -> 0.90f
    }

    fun compactPopoverClosedScaleY(style: PopupMotionStyle): Float = when (style) {
        PopupMotionStyle.CRISP -> 1f
        PopupMotionStyle.BOUNCY -> 0.94f
        PopupMotionStyle.JELLY -> 0.90f
    }

    fun compactPopoverScaleX(
        open: Boolean,
        style: PopupMotionStyle,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = when {
        reducedMotion || style == PopupMotionStyle.CRISP -> snap()
        open && style == PopupMotionStyle.BOUNCY ->
            Ios27Motion.popupBouncyOpenSpring(reducedMotion = false)
        open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
        else -> AppPopupLanding.scaleX(style)
    }

    fun compactPopoverScaleY(
        open: Boolean,
        style: PopupMotionStyle,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = when {
        reducedMotion || style == PopupMotionStyle.CRISP -> snap()
        open && style == PopupMotionStyle.BOUNCY ->
            Ios27Motion.popupBouncyOpenSpring(reducedMotion = false)
        open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
        else -> AppPopupLanding.scaleY(style)
    }

    /** Standard content swap for selection/state toggles. */
    fun selectionSwap(reducedMotion: Boolean = false): ContentTransform =
        selectionEnter(reducedMotion) togetherWith selectionExit(reducedMotion)

    /** Directional slide + fade ticker swap (horizontal or vertical), snapping cleanly under reduced motion. */
    fun tickerSlide(
        horizontal: Boolean,
        direction: Int,
        reducedMotion: Boolean = false
    ): ContentTransform {
        if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None
        val enterSpec = AppMotion.Springs.tickerSlideEnter()
        val exitSpec = standardTween<androidx.compose.ui.unit.IntOffset>(AppMotion.Durations.FAST)
        val enterFade = fadeIn(AppMotion.standardTween(AppMotion.Durations.NORMAL))
        val exitFade = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST))
        val sign = if (direction >= 0) 1 else -1
        return if (horizontal) {
            (slideInHorizontally(enterSpec) { sign * (it / 3) } + enterFade) togetherWith
                (slideOutHorizontally(exitSpec) { -sign * (it / 3) } + exitFade)
        } else {
            (slideInVertically(enterSpec) { sign * (it / 2) } + enterFade) togetherWith
                (slideOutVertically(exitSpec) { -sign * (it / 2) } + exitFade)
        }
    }

    /**
     * Telegram-style synchronized container-morph + content transition.
     *
     * Outgoing content fades/slides out rapidly (~85 ms) while the container immediately begins
     * resizing with a critically damped zero-bounce spring ([AppMotion.Springs.disclosureSize]) and
     * `clip = true`; incoming content fades/slides in after a brief 45 ms handoff so outgoing
     * and incoming text never clash mid-flight.
     *
     * @param direction `> 0` slides forward (right -> left), `< 0` slides backward (left -> right),
     * `0` performs an in-place crossfade with synchronized container size morphing.
     */
    fun morphSwap(
        direction: Int = 0,
        reducedMotion: Boolean = false
    ): ContentTransform {
        val sizeTransform = SizeTransform(clip = true) { _, _ ->
            if (reducedMotion) snap()
            else spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 680f,
                visibilityThreshold = androidx.compose.ui.unit.IntSize(1, 1)
            )
        }
        if (reducedMotion) {
            return ContentTransform(
                targetContentEnter = EnterTransition.None,
                initialContentExit = ExitTransition.None,
                sizeTransform = sizeTransform,
            )
        }
        val exitFade = fadeOut(
            tween(durationMillis = AppMotion.Durations.STAGE_EXIT_FADE, easing = AppMotion.Easings.EmphasizedAccelerate)
        )
        val enterFade = fadeIn(
            tween(durationMillis = AppMotion.Durations.STAGE_ENTER_FADE, easing = AppMotion.Easings.EmphasizedDecelerate)
        )
        val contentTransform = if (direction == 0) {
            enterFade togetherWith exitFade
        } else {
            val sign = if (direction > 0) 1 else -1
            val enterSlide = slideInHorizontally(
                animationSpec = tween(
                    durationMillis = AppMotion.Durations.STAGE_ENTER_SLIDE,
                    easing = AppMotion.Easings.EmphasizedDecelerate
                )
            ) { sign * (it / 8) }
            val exitSlide = slideOutHorizontally(
                animationSpec = tween(
                    durationMillis = AppMotion.Durations.STAGE_EXIT_SLIDE,
                    easing = AppMotion.Easings.EmphasizedAccelerate
                )
            ) { -sign * (it / 10) }
            (enterSlide + enterFade) togetherWith (exitSlide + exitFade)
        }
        return ContentTransform(
            targetContentEnter = contentTransform.targetContentEnter,
            initialContentExit = contentTransform.initialContentExit,
            targetContentZIndex = contentTransform.targetContentZIndex,
            sizeTransform = sizeTransform,
        )
    }
}
