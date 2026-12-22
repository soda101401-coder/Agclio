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
object AppMotion {
    object Press {
        /** 单层控制组件在非壳/字分离场景下的克制按压回落（不再出现老式缩瘪）。 */
        const val CONTROL_SCALE = 0.985f
        /** 大面积卡片等容器按压缩放（与 DsTactilePreset.CARD 对齐）。 */
        const val SURFACE_SCALE = 0.992f
        /** 实体按钮/胶囊按压保持不透明不发暗；透明轻暗仅归属二档纯字/纯图标按钮。 */
        const val CONTROL_ALPHA = 1.0f
        /** 二档（纯文字 / 纯图标按钮）按下时的瞬时轻暗不透明度（iOS 原生 plain button 手感）。 */
        const val TEXT_ICON_ALPHA = 0.36f
        /** 一档（列表行 / 设置行）与通用表面按下时的满铺底色高亮不透明度（深色 / 浅色）。 */
        const val HIGHLIGHT_ALPHA_DARK = 0.08f
        const val HIGHLIGHT_ALPHA_LIGHT = 0.055f
        /** 复合玻璃胶囊按下时的表面微高光不透明度。 */
        const val CAPSULE_HIGHLIGHT_ALPHA = 0.055f
    }

    internal object LiquidGlassControls {
        private val EaseOutBack = CubicBezierEasing(0.175f, 0.885f, 0.32f, 1.275f)
        private val EaseOutCubic = CubicBezierEasing(0.215f, 0.61f, 0.355f, 1f)
        // FlClash prism_ui/lib/switch.dart: 150ms easeOutCubic lift, 300ms easeOutBack toggle.
        val switchLift: FiniteAnimationSpec<Float> = tween(150, easing = EaseOutCubic)
        val sliderLift = spring<Float>(
            dampingRatio = Ios27Motion.ElasticPressInDampingRatio,
            stiffness = Ios27Motion.ElasticPressInStiffness,
            visibilityThreshold = 0.001f,
        )
        val liftReturn: FiniteAnimationSpec<Float> = tween(150, easing = EaseOutCubic)
        val switchSettle: FiniteAnimationSpec<Float> = tween(300, easing = EaseOutBack)
    }

    object Durations {
        const val INSTANT = 0
        const val MICRO = 110
        const val PRESS_HIGHLIGHT_IN = 0
        const val PRESS_HIGHLIGHT_OUT = 170
        const val FAST = 160
        const val NORMAL = 220
        const val EMPHASIZED = 300
        const val SLOW = 380
        const val SKELETON_CYCLE = 1400
        const val TOKEN_STATS_VALUE = 360
        const val TOKEN_STATS_BAR = 320
        const val ACTIVITY_RING_CYCLE = 1750
        const val ACTIVITY_DELAY = 150
        const val CAPSULE_SWIPE_HINT_DELAY = 650L
        const val CAPSULE_SWIPE_HINT_LEAD = 260

        // Existing loop rhythms: retain the visual identity of each dedicated effect.
        const val STATUS_PULSE_HALF_CYCLE = 850
        const val SUBAGENT_WAVE_CYCLE = 900
        const val AGENT_LABEL_SHIMMER_CYCLE = 2100
        const val AGENT_SPARK_CYCLE = 3200
        const val COMPOSER_GLOW_ROTATION_CYCLE = 3200
        const val COMPOSER_GLOW_BREATH_HALF_CYCLE = 2200
        const val RUN_ARC_ROTATION_CYCLE = 1000L
        const val RUN_ARC_BREATH_CYCLE = 1600L
        const val RUN_COMPLETION_MORPH = 520.0
        const val RUN_COMPLETION_POP_LEAD = 110.0
        const val RUN_COMPLETION_POP = 230.0
        const val WEB_PREVIEW_ACTION_RIPPLE = 750
        const val CRASH_BOB_HALF_CYCLE = 1400
        const val CRASH_STAR_CYCLE = 2600
        const val CRASH_BLINK_CYCLE = 3400
        const val CRASH_DROP_CYCLE = 1700

        fun resolve(durationMs: Int, reducedMotion: Boolean): Int =
            if (reducedMotion) INSTANT else durationMs
    }

    object Easings {
        internal val PopupGather: Easing = CubicBezierEasing(0.34f, -0.28f, 0.68f, 1f)
        internal val PopupFold: Easing = CubicBezierEasing(0.36f, 0.10f, 0.66f, 0.96f)
        internal val PopupSettle: Easing = CubicBezierEasing(0.60f, 0f, 0.80f, 0.25f)
        val Standard: Easing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
        val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
        val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)
        val RunArcBreathing: Easing = CubicBezierEasing(0.45f, 0f, 0.3f, 1f)
        val RunCompletionPop: Easing = CubicBezierEasing(0f, 0f, 0.58f, 1f)
        // Android / Material 3 predictive back decelerate curve (BackProgressInterpolator).
        val PredictiveBackScale: Easing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)
        val PagePush: Easing = Ios27Motion.PagePushEasing
        /** Unified bottom-sheet entrance: effortless fast lift with velvety zero-bounce landing. */
        val SheetEnter: Easing = CubicBezierEasing(0.18f, 0.96f, 0.28f, 1f)
        /** Unified bottom-sheet dismissal: crisp accelerated exit. */
        val SheetExit: Easing = CubicBezierEasing(0.32f, 0f, 0.67f, 0f)
        /** Continuous progress-coupled scrim curve: soft initial dim, calm plateau, clean release. */
        val SheetScrim: Easing = CubicBezierEasing(0.22f, 0.88f, 0.32f, 1f)
    }

    /** Unified bottom-sheet physics, animation curves, and progress-coupled scrim dimming. */
    object Sheet {
        const val ENTER_DURATION_MS = 320
        const val EXIT_DURATION_MS = 230
        const val EXIT_MIN_DURATION_MS = 130
        const val SCRIM_MAX_ALPHA_LIGHT = 0.36f
        const val SCRIM_MAX_ALPHA_DARK = 0.54f
        const val DISMISS_DISTANCE_FRACTION = 0.26f
        const val DISMISS_MIN_DP = 96f
        const val DISMISS_VELOCITY_DP_PER_SEC = 520f
        const val UPWARD_OVERDRAG_MAX_DP = 14f

        fun scrimAlpha(progress: Float, isDark: Boolean): Float {
            val p = progress.coerceIn(0f, 1f)
            if (p <= 0f) return 0f
            val maxAlpha = if (isDark) SCRIM_MAX_ALPHA_DARK else SCRIM_MAX_ALPHA_LIGHT
            return maxAlpha * Easings.SheetScrim.transform(p)
        }

        /** C1-continuous upward rubber-band resistance past the expanded top anchor. */
        fun upwardOverdrag(rawUpwardPx: Float, maxOverdragPx: Float): Float {
            if (rawUpwardPx <= 0f || maxOverdragPx <= 0f) return 0f
            return (rawUpwardPx * maxOverdragPx) / (rawUpwardPx + maxOverdragPx)
        }

        fun <T> enterSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = SPRING_STIFFNESS)

        fun <T> exitSpec(remainingFraction: Float = 1f, reducedMotion: Boolean = false): FiniteAnimationSpec<T> {
            if (reducedMotion) return snap()
            val clamped = remainingFraction.coerceIn(0.15f, 1f)
            val duration = (EXIT_MIN_DURATION_MS + (EXIT_DURATION_MS - EXIT_MIN_DURATION_MS) * clamped).roundToInt()
            return tween(durationMillis = duration, easing = Easings.SheetExit)
        }

        /** Normalized UIKit UISheetPresentationController spring (`mass = 3, stiffness = 1000`). */
        const val SPRING_STIFFNESS = 1000f / 3f
        const val PRESENTATION_VISIBILITY_THRESHOLD = 0.001f
        const val DETENT_VISIBILITY_THRESHOLD_PX = 0.5f

        fun <T> settleSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.94f, stiffness = 620f)

        /** Critically damped UIKit sheet presentation spring (~500 ms, zero bounce). */
        fun presentationSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = 1f,
                stiffness = SPRING_STIFFNESS,
                visibilityThreshold = PRESENTATION_VISIBILITY_THRESHOLD,
            )

        /** Detent settle spring with dynamic damping (`1.0f` calm, down to `0.8f` on fast throw). */
        fun detentSpec(
            dampingRatio: Float = 1f,
            reducedMotion: Boolean = false,
        ): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = dampingRatio.coerceIn(0.8f, 1f),
                stiffness = SPRING_STIFFNESS,
                visibilityThreshold = DETENT_VISIBILITY_THRESHOLD_PX,
            )

        /** Stacked-sheet cover scale & peek transition spring. */
        fun stackedCoverSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = 1f,
                stiffness = SPRING_STIFFNESS,
                visibilityThreshold = PRESENTATION_VISIBILITY_THRESHOLD,
            )
    }

    val MessageEnter get() = AppMessageEnterMotion

    /** First-use swipe hint: preserve the top-bar capsule's lead, counter-move, and settle. */
    suspend fun nudgeTopBarCapsule(
        offset: Animatable<Float, AnimationVector1D>,
        distancePx: Float,
        reducedMotion: Boolean = false
    ) {
        if (reducedMotion) {
            offset.snapTo(0f)
            return
        }
        offset.animateTo(distancePx, standardTween(Durations.CAPSULE_SWIPE_HINT_LEAD))
        offset.animateTo(-distancePx * 0.42f, standardTween(Durations.NORMAL))
        offset.animateTo(0f, Springs.snappy())
    }

    /** FlClash (`prism_ui/lib/navigation_dock.dart`) ElasticPress jelly physics constants. */
    object ElasticPress {
        const val PRESS_GROWTH = 0.125f
        const val MAX_PRESS_GROWTH_DP = 16f
        const val LIFT_SNAP = 0.975f
        const val HOVER_SWELL = 0.4f
        const val PULL_LIMIT_FRACTION = 7f / 32f
        const val PULL_STRETCH = 0.5f
        const val RUBBER_BAND_GAIN = 0.55f
        const val REST_EPSILON = 0.001f
    }

    object Springs {
        fun <T> snappy(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.78f, stiffness = 560f)

        fun <T> gentle(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMediumLow)

        /** Predictive Back settles crisply without overshoot. */
        fun <T> predictiveBackSettle(): SpringSpec<T> =
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 680f)

        /** Silky visual-space cancel spring for Predictive Back without curve-slope slam. */
        fun <T> predictiveBackCancel(): SpringSpec<T> =
            spring(dampingRatio = 0.92f, stiffness = 620f)

        /** Chat edge-pull capsule: fast tracking until armed, then a spring into the badge. */
        fun <T> chatPullWidth(reducedMotion: Boolean): FiniteAnimationSpec<T> =
            if (reducedMotion) snap() else spring(dampingRatio = 0.64f, stiffness = 480f)

        fun <T> chatPullHeight(armed: Boolean, reducedMotion: Boolean): FiniteAnimationSpec<T> =
            when {
                reducedMotion -> snap()
                armed -> spring(dampingRatio = 0.62f, stiffness = 460f)
                else -> spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 1800f)
            }

        fun <T> chatPullBadge(reducedMotion: Boolean): FiniteAnimationSpec<T> =
            if (reducedMotion) snap() else spring(dampingRatio = 0.56f, stiffness = 520f)

        /** Preserve the existing critically damped edge-return physics. */
        fun <T> overscrollReturn(): SpringSpec<T> =
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 200f)

        /** M07 modal scale-in spring. */
        fun <T> modalEnter(): SpringSpec<T> =
            spring(dampingRatio = 0.76f, stiffness = 700f)

        fun <T> pressFeedback(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.62f, stiffness = 680f)

        /** Dual-spring iOS liquid jelly pair for sliding pill indicators (leading fast, trailing chase). */
        fun tactileHighlightEnter(): SpringSpec<Float> =
            spring(dampingRatio = 0.72f, stiffness = 460f, visibilityThreshold = 0.001f)

        fun tactileHighlightExit(): SpringSpec<Float> =
            spring(dampingRatio = 0.62f, stiffness = 320f, visibilityThreshold = 0.001f)

        fun liquidGlassPress(): SpringSpec<Float> =
            spring(dampingRatio = 0.45f, stiffness = 320f, visibilityThreshold = 0.001f)

        /** Crisp tactile press-in for shell/content elastic controls. */
        fun tactilePressIn(): SpringSpec<Float> =
            spring(dampingRatio = 0.78f, stiffness = 620f, visibilityThreshold = 0.001f)

        /** Responsive drag-tracking spring for tactile rubber-band displacement. */
        fun tactileDragTrack(): SpringSpec<Float> =
            spring(dampingRatio = 0.88f, stiffness = 780f, visibilityThreshold = 0.05f)

        /** Resilient velocity-inheriting release snap-back (single restrained overshoot). */
        fun tactileRelease(): SpringSpec<Float> =
            spring(dampingRatio = 0.70f, stiffness = 420f, visibilityThreshold = 0.001f)

        /** Stronger card elasticity is opt-in. The ordinary press and parent-scroll settle are unchanged. */
        fun jellyCardReleaseX(): SpringSpec<Float> =
            spring(dampingRatio = 0.60f, stiffness = 400f, visibilityThreshold = 0.001f)

        fun jellyCardReleaseY(): SpringSpec<Float> =
            spring(dampingRatio = 0.56f, stiffness = 440f, visibilityThreshold = 0.001f)

        /** Critically damped zero-overshoot settle when parent scrolling claims the gesture. */
        fun tactileScrollCancel(): SpringSpec<Float> =
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 680f, visibilityThreshold = 0.001f)

        /** Single-capsule JELLY search bar morph (circle trigger <-> wide search pill). */
        fun jellySearchMorph(): SpringSpec<Float> =
            spring(dampingRatio = 0.84f, stiffness = 420f, visibilityThreshold = 0.001f)

        /** FlClash-matched focus/active search-field <-> trailing circular close button spring. */
        fun searchCancelLink(): SpringSpec<Float> =
            spring(dampingRatio = 0.75f, stiffness = 390f, visibilityThreshold = 0.001f)

        /** Snappier return spring matching FlClash _searchCloseSpring. */
        fun searchCancelClose(): SpringSpec<Float> =
            spring(dampingRatio = 0.75f, stiffness = 600f, visibilityThreshold = 0.001f)

        /** FlClash ElasticPress swell-in spring (stiffness=311, dampingRatio=0.593). */
        fun elasticPressIn(): SpringSpec<Float> =
            spring(dampingRatio = 0.593f, stiffness = 311f, visibilityThreshold = 0.001f)

        /** FlClash ElasticPress critically damped drag-tracking spring (120ms duration). */
        fun elasticPressTrack(): SpringSpec<Float> =
            spring(dampingRatio = 1.0f, stiffness = 2741.5568f, visibilityThreshold = 0.001f)

        /** FlClash ElasticPress release & snap-back spring (stiffness=311, dampingRatio=0.593). */
        fun elasticPressRelease(): SpringSpec<Float> =
            spring(dampingRatio = 0.593f, stiffness = 311f, visibilityThreshold = 0.001f)

        /** FlClash ElasticPress hover/settle spring (500ms duration, bounce=0.32). */
        fun elasticPressSettle(): SpringSpec<Float> =
            spring(dampingRatio = 0.68f, stiffness = 157.9137f, visibilityThreshold = 0.001f)

        /** Velocity-inheriting notification banner drop spring (FlClash _dropSpring). */
        fun bannerDrop(reducedMotion: Boolean = false, visibilityThreshold: Float = 0.001f): FiniteAnimationSpec<Float> =
            Ios27Motion.bannerDropSpring(reducedMotion = reducedMotion, visibilityThreshold = visibilityThreshold)

        /** Velocity-inheriting notification banner drag rebound spring. */
        fun bannerRebound(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            Ios27Motion.bannerDropSpring(
                reducedMotion = reducedMotion,
                visibilityThreshold = Ios27Motion.BannerReboundVisibilityThresholdPx,
            )

        internal fun collapseReboundX(style: PopupMotionStyle): SpringSpec<Float> =
            if (style == PopupMotionStyle.JELLY) {
                spring(dampingRatio = 0.75f, stiffness = 360f, visibilityThreshold = 0.001f)
            } else {
                spring(dampingRatio = 0.80f, stiffness = 440f, visibilityThreshold = 0.001f)
            }

        internal fun collapseReboundY(style: PopupMotionStyle): SpringSpec<Float> =
            if (style == PopupMotionStyle.JELLY) {
                spring(dampingRatio = 0.72f, stiffness = 380f, visibilityThreshold = 0.001f)
            } else {
                spring(dampingRatio = 0.78f, stiffness = 460f, visibilityThreshold = 0.001f)
            }

        fun capsuleStretchX(): SpringSpec<Float> =
            spring(dampingRatio = 0.48f, stiffness = 260f, visibilityThreshold = 0.001f)

        fun capsuleStretchY(): SpringSpec<Float> =
            spring(dampingRatio = 0.50f, stiffness = 260f, visibilityThreshold = 0.001f)

        fun capsuleVelocity(): SpringSpec<Float> =
            spring(dampingRatio = 0.45f, stiffness = 300f, visibilityThreshold = 0.01f)

        fun jellyLead(): SpringSpec<Float> =
            spring(dampingRatio = 0.68f, stiffness = 980f, visibilityThreshold = 0.5f)

        fun jellyTrail(): SpringSpec<Float> =
            spring(dampingRatio = 0.72f, stiffness = 480f, visibilityThreshold = 0.5f)

        /** FlClash UnfoldMotion spring (`k = 631.65, dampingRatio = 1.0`, ~250ms, zero overshoot). */
        fun disclosureSize(reducedMotion: Boolean = false): FiniteAnimationSpec<IntSize> =
            Ios27Motion.unfoldSpring(reducedMotion = reducedMotion, visibilityThreshold = IntSize.VisibilityThreshold)

        fun disclosureFloat(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            Ios27Motion.unfoldSpring(reducedMotion = reducedMotion)

        /** 顶栏玻璃「+」展开按钮旋转弹簧（45° 轻微回弹）。 */
        fun topBarExpandRotate(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow)

        /** FlClash UnfoldMotion card enter spring (`k = 631.65, dampingRatio = 1.0`). */
        fun <T> topBarExpandCardEnter(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            Ios27Motion.unfoldSpring(reducedMotion = reducedMotion)

        /** FlClash UnfoldMotion card exit spring (`k = 631.65, dampingRatio = 1.0`). */
        fun <T> topBarExpandCardExit(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            Ios27Motion.unfoldSpring(reducedMotion = reducedMotion)

        /** 滚动折叠浮层 / 输入栏收起与恢复弹簧（轻微阻尼无明显回弹）。 */
        fun <T> scrollCollapse(reduced: Boolean = false): FiniteAnimationSpec<T> =
            if (reduced) snap() else spring(dampingRatio = 0.88f, stiffness = 420f)

        /** 液态玻璃开关/滑块抬升归位弹簧。 */
        fun switchThumb(reduced: Boolean = false): FiniteAnimationSpec<Float> =
            if (reduced) snap() else spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium)

        /** 液态玻璃开关拨动回弹弹簧。 */
        fun switchLift(reduced: Boolean = false): FiniteAnimationSpec<Float> =
            if (reduced) snap() else spring(dampingRatio = 0.68f, stiffness = 420f)

        /** 顶栏下拉上下文 HUD 松手归位弹簧（打开与关闭均随弹窗动效档位切换）。 */
        fun topBarHudSettle(
            style: PopupMotionStyle,
            reduced: Boolean = false,
            open: Boolean = true
        ): FiniteAnimationSpec<Float> = when {
            reduced -> snap()
            open && style == PopupMotionStyle.JELLY ->
                spring(dampingRatio = 0.72f, stiffness = 310f, visibilityThreshold = 0.001f)
            open ->
                spring(dampingRatio = 0.88f, stiffness = 390f, visibilityThreshold = 0.001f)
            style == PopupMotionStyle.JELLY ->
                Ios27Motion.popupDropletReturnSpring(reducedMotion = false)
            style == PopupMotionStyle.BOUNCY ->
                spring(dampingRatio = 0.84f, stiffness = 340f, visibilityThreshold = 0.001f)
            else ->
                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 430f, visibilityThreshold = 0.001f)
        }
    }

    fun glassLuminanceTween(): TweenSpec<Float> = tween(durationMillis = 500)

    fun <T> standardTween(durationMs: Int = Durations.NORMAL, reducedMotion: Boolean = false): TweenSpec<T> =
        tween(durationMillis = Durations.resolve(durationMs, reducedMotion), easing = Easings.Standard)

    /** M03: right-facing disclosure chevrons share rotation and timing. */
    @Composable
    fun disclosureRotation(expanded: Boolean): androidx.compose.runtime.State<Float> {
        val reduced = LocalReducedMotion.current
        return animateFloatAsState(
            targetValue = if (expanded) 90f else 0f,
            animationSpec = Springs.disclosureFloat(reduced),
            label = "disclosure_rotation"
        )
    }

    /** 顶栏展开按钮旋转角状态（默认 0° ↔ 45°）；请在 graphicsLayer 内读取避免逐帧重组。 */
    @Composable
    fun topBarExpandRotation(
        expanded: Boolean,
        expandedDegrees: Float = 45f
    ): androidx.compose.runtime.State<Float> {
        val reduced = LocalReducedMotion.current
        return animateFloatAsState(
            targetValue = if (expanded) expandedDegrees else 0f,
            animationSpec = Springs.topBarExpandRotate(reduced),
            label = "ds_top_bar_expand_rotation"
        )
    }

    /** Shared reduced-motion-aware infinite float loop. Read State in draw/layout to avoid per-frame recomposition. */
    @Composable
    fun repeatingFloat(
        active: Boolean,
        durationMs: Int,
        label: String,
        initialValue: Float = 0f,
        targetValue: Float = 1f,
        easing: Easing = LinearEasing,
        repeatMode: RepeatMode = RepeatMode.Restart
    ): androidx.compose.runtime.State<Float>? {
        if (!active || LocalReducedMotion.current || LocalRouteMotionActive.current) return null
        return rememberInfiniteTransition(label = label).animateFloat(
            initialValue = initialValue,
            targetValue = targetValue,
            animationSpec = infiniteRepeatable(tween(durationMs, easing = easing), repeatMode),
            label = "${label}_value"
        )
    }

    /** Normalized linear cycle, owned by the visible consumer. Read State in draw/layout. */
    @Composable
    fun repeatingPhase(active: Boolean, durationMs: Int, label: String): androidx.compose.runtime.State<Float>? =
        repeatingFloat(active = active, durationMs = durationMs, label = label)

    /** Status dots share a single breathing rhythm; semantic opacity remains caller-owned. */
    @Composable
    fun statusPulseAlpha(active: Boolean, minimumAlpha: Float = 0.4f): androidx.compose.runtime.State<Float>? {
        if (!active || LocalReducedMotion.current || LocalRouteMotionActive.current) return null
        return rememberInfiniteTransition(label = "status_pulse").animateFloat(
            1f, minimumAlpha,
            infiniteRepeatable(tween(Durations.STATUS_PULSE_HALF_CYCLE), RepeatMode.Reverse),
            label = "status_alpha"
        )
    }

    /** Bottom-anchored compact cards share reveal timing and displacement. */
    const val PopoverRevealOffsetDp = 8
    fun popoverReveal(open: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        Ios27Motion.popupAlphaSpring(open = open, reducedMotion = reducedMotion)

    // Shared by NavDisplay and retained full-screen surfaces driven by system Back progress.
    // Follows Android Predictive Back guidelines: 90% min scale, 8dp opposite-edge gap, decelerated progress.
    const val PredictiveBackTargetScale = 0.90f
    const val PredictiveBackTravel = 0.05f
    const val PredictiveBackEdgeMarginDp = 8
    const val PredictiveBackExitTravel = 1.12f
    const val PredictiveBackVerticalLimitDp = 24
    const val PredictiveBackVerticalResponseDp = 110
    const val PredictiveBackMaxVelocity = 1.6f

    // Full-page M11 only. Do not change independent cards, sheets or image previews.
    const val PageBackMinScale = 0.965f
    val PageBackCurve: Easing = Easing { raw ->
        val p = raw.coerceIn(0f, 1f)
        p + 0.40f * (predictiveBackProgress(p) - p)
    }

    fun predictiveBackProgress(progress: Float): Float =
        Easings.PredictiveBackScale.transform(progress.coerceIn(0f, 1f))

    fun predictiveBackScale(progress: Float): Float =
        1f + (PredictiveBackTargetScale - 1f) * predictiveBackProgress(progress)

    /** A fully previewed surface leaves the physical edge margin on the opposite side. */
    fun predictiveBackPreviewOffset(sizePx: Float, edgeMarginPx: Float): Float =
        (sizePx * PredictiveBackTravel - edgeMarginPx).coerceAtLeast(0f)

    /** Full exit travel is driven solely by committed back completion, never by gesture progress. */
    fun predictiveBackTranslationX(widthPx: Float, edgeMarginPx: Float, progress: Float, completion: Float): Float {
        val preview = predictiveBackPreviewOffset(widthPx, edgeMarginPx) * predictiveBackProgress(progress)
        return preview + (widthPx * PredictiveBackExitTravel - preview) * completion.coerceIn(0f, 1f)
    }

    object Transitions {
        fun notificationEnter(reducedMotion: Boolean): EnterTransition =
            if (reducedMotion) EnterTransition.None
            else fadeIn(tween(Durations.MICRO, easing = LinearEasing)) +
                slideInVertically(
                    animationSpec = Ios27Motion.bannerDropSpring(
                        reducedMotion = reducedMotion,
                        visibilityThreshold = IntOffset.VisibilityThreshold,
                    )
                ) { -it }

        fun notificationExit(reducedMotion: Boolean): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else slideOutVertically(
                tween(Ios27Motion.BannerExitDurationMs, easing = CubicBezierEasing(0.42f, 0f, 1f, 1f))
            ) { -it } +
                fadeOut(tween(Ios27Motion.BannerExitDurationMs, easing = CubicBezierEasing(0.42f, 0f, 1f, 1f)))

        /** 小型角标 / 状态圆点统一弹入与退出（缩放 0.72f + 淡入淡出）。 */
        fun badgePopEnter(reduced: Boolean = false): EnterTransition =
            if (reduced) EnterTransition.None
            else fadeIn(standardTween(Durations.MICRO, reduced)) +
                scaleIn(initialScale = 0.72f, animationSpec = Springs.snappy(reduced))

        fun badgePopExit(reduced: Boolean = false): ExitTransition =
            if (reduced) ExitTransition.None
            else fadeOut(standardTween(Durations.MICRO, reduced)) +
                scaleOut(targetScale = 0.72f, animationSpec = Springs.snappy(reduced))

        /** iOS 27 TopBar glass item presence (prism_ui/lib/bar_item_presence.dart): 1.2x spring settle. */
        fun barItemPresenceEnter(reducedMotion: Boolean = false): EnterTransition =
            if (reducedMotion) EnterTransition.None
            else fadeIn(standardTween(Durations.FAST)) +
                scaleIn(
                    initialScale = Ios27Motion.BarItemAbsentScale,
                    animationSpec = Ios27Motion.barItemPresenceSpring(reducedMotion),
                )

        fun barItemPresenceExit(reducedMotion: Boolean = false): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else fadeOut(standardTween(Durations.MICRO)) +
                scaleOut(
                    targetScale = Ios27Motion.BarItemAbsentScale,
                    animationSpec = Ios27Motion.barItemPresenceSpring(reducedMotion),
                )

        fun capsuleContent(reducedMotion: Boolean): ContentTransform =
            if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
            else (fadeIn(standardTween(Durations.FAST)) +
                scaleIn(initialScale = 0.96f, animationSpec = Springs.snappy())) togetherWith
                fadeOut(standardTween(Durations.MICRO))

        fun searchBarSwitch(toSearch: Boolean, reducedMotion: Boolean): ContentTransform =
            if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
            else {
                val slideSpec = spring<IntOffset>(
                    dampingRatio = 0.88f,
                    stiffness = 520f,
                    visibilityThreshold = IntOffset.VisibilityThreshold,
                )
                if (toSearch) {
                    (fadeIn(standardTween(Durations.FAST)) +
                        slideInHorizontally(slideSpec) { it / 8 } +
                        scaleIn(
                            initialScale = 0.96f,
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0.5f),
                            animationSpec = Springs.snappy()
                        )) togetherWith
                        (fadeOut(standardTween(Durations.MICRO)) +
                            slideOutHorizontally(slideSpec) { -it / 12 })
                } else {
                    (fadeIn(standardTween(Durations.FAST)) +
                        slideInHorizontally(slideSpec) { -it / 12 }) togetherWith
                        (fadeOut(standardTween(Durations.MICRO)) +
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
            else fadeIn(standardTween(Durations.FAST))

        fun selectionExit(reducedMotion: Boolean): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else fadeOut(standardTween(Durations.MICRO))

        /** Full-width horizontal overlays retain their edge travel with common timing. */
        fun sidePanelScrimEnter(reducedMotion: Boolean): EnterTransition =
            if (reducedMotion) EnterTransition.None
            else fadeIn(standardTween(Durations.EMPHASIZED))

        fun sidePanelScrimExit(reducedMotion: Boolean): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else fadeOut(standardTween(Durations.NORMAL))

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
            return (fadeIn(tween(Durations.FAST, easing = Easings.EmphasizedDecelerate)) +
                scaleIn(initialScale = 0.985f, animationSpec = Ios27Motion.alertSpring(reducedMotion))) togetherWith
                fadeOut(tween(Durations.MICRO, easing = Easings.EmphasizedAccelerate))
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
            val pageCurve = Easings.PagePush
            val offsetSpec = tween<androidx.compose.ui.unit.IntOffset>(Durations.EMPHASIZED, easing = pageCurve)
            val floatSpec = tween<Float>(Durations.EMPHASIZED, easing = pageCurve)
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
            val offsetSpec = tween<androidx.compose.ui.unit.IntOffset>(Durations.FAST, easing = backCurve)
            val floatSpec = tween<Float>(Durations.FAST, easing = backCurve)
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
                animationSpec = Springs.disclosureSize(),
                expandFrom = Alignment.Top
            ) + fadeIn(tween(Durations.NORMAL, easing = Easings.EmphasizedDecelerate))

        fun collapse(reducedMotion: Boolean): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else shrinkVertically(
                animationSpec = Springs.disclosureSize(),
                shrinkTowards = Alignment.Top
            ) + fadeOut(tween(Durations.NORMAL, easing = Easings.Standard))

        /** 顶栏右上角锚点大卡片弹簧展开转场（对标 FlClash UnfoldMotion，无冲突双重缩放）。 */
        fun topBarExpandCardEnter(
            reducedMotion: Boolean,
            transformOrigin: TransformOrigin = TransformOrigin(1f, 0f),
            style: PopupMotionStyle = PopupMotionStyle.CRISP
        ): EnterTransition = when {
            reducedMotion -> EnterTransition.None
            style == PopupMotionStyle.CRISP -> expandVertically(
                animationSpec = Springs.topBarExpandCardEnter(),
                expandFrom = Alignment.Top
            )
            else -> expandVertically(
                animationSpec = Springs.topBarExpandCardEnter(),
                expandFrom = Alignment.Top
            ) + scaleIn(
                initialScale = topBarExpandCardJellyStartX(style),
                transformOrigin = transformOrigin,
                animationSpec = topBarExpandCardJellyScaleX(true, style, reducedMotion = false)
            ) + fadeIn(popoverAlpha(open = true, style = style))
        }

        /** 顶栏右上角锚点大卡片收起转场（对标 FlClash UnfoldMotion 与 dropletReturn）。 */
        fun topBarExpandCardExit(
            reducedMotion: Boolean,
            transformOrigin: TransformOrigin = TransformOrigin(1f, 0f),
            style: PopupMotionStyle = PopupMotionStyle.CRISP
        ): ExitTransition = when {
            reducedMotion -> ExitTransition.None
            style == PopupMotionStyle.CRISP -> shrinkVertically(
                animationSpec = Springs.topBarExpandCardExit(),
                shrinkTowards = Alignment.Top
            )
            else -> shrinkVertically(
                animationSpec = Springs.topBarExpandCardExit(),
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

        fun topBarExpandCardJellyStartY(style: PopupMotionStyle): Float = when (style) {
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
                spring(dampingRatio = 0.80f, stiffness = 460f, visibilityThreshold = 0.001f)
            open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
            else -> AppPopupLanding.scaleX(style)
        }

        fun topBarExpandCardJellyScaleY(
            open: Boolean,
            style: PopupMotionStyle,
            reducedMotion: Boolean = false
        ): FiniteAnimationSpec<Float> = when {
            reducedMotion || style == PopupMotionStyle.CRISP -> snap()
            open && style == PopupMotionStyle.BOUNCY ->
                spring(dampingRatio = 0.80f, stiffness = 460f, visibilityThreshold = 0.001f)
            open -> Ios27Motion.popupOpenSpring(reducedMotion = false)
            else -> AppPopupLanding.scaleY(style)
        }

        fun selectionBarEnter(reducedMotion: Boolean = false): EnterTransition =
            if (reducedMotion) EnterTransition.None
            else slideInVertically(
                spring(
                    dampingRatio = 0.88f,
                    stiffness = 560f,
                    visibilityThreshold = IntOffset.VisibilityThreshold,
                )
            ) { it / 2 } + fadeIn(standardTween(Durations.FAST))

        fun selectionBarExit(reducedMotion: Boolean = false): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else slideOutVertically(
                spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = 560f,
                    visibilityThreshold = IntOffset.VisibilityThreshold,
                )
            ) { it / 2 } + fadeOut(standardTween(Durations.MICRO))

        fun modalEnter(reducedMotion: Boolean = false): EnterTransition =
            if (reducedMotion) EnterTransition.None
            else fadeIn(standardTween(Durations.FAST)) +
                scaleIn(initialScale = 0.92f, animationSpec = Springs.modalEnter())

        fun modalExit(reducedMotion: Boolean = false): ExitTransition =
            if (reducedMotion) ExitTransition.None
            else fadeOut(standardTween(Durations.MICRO)) +
                scaleOut(targetScale = 0.97f, animationSpec = Ios27Motion.alertSpring(reducedMotion))

        const val PopoverClosedScale = 0.82f

        fun popoverClosedScale(style: PopupMotionStyle): Float = when (style) {
            PopupMotionStyle.CRISP -> PopoverClosedScale
            PopupMotionStyle.BOUNCY -> 0.72f
            PopupMotionStyle.JELLY -> 0.64f
        }

        fun popoverScale(open: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> = when {
            reducedMotion -> snap()
            open -> Springs.snappy()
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
                spring(dampingRatio = 0.80f, stiffness = 460f, visibilityThreshold = 0.001f)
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
                spring(dampingRatio = 0.80f, stiffness = 460f, visibilityThreshold = 0.001f)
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
                spring(dampingRatio = 0.80f, stiffness = 460f, visibilityThreshold = 0.001f)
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
                spring(dampingRatio = 0.80f, stiffness = 460f, visibilityThreshold = 0.001f)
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
            val enterSpec = spring<androidx.compose.ui.unit.IntOffset>(
                dampingRatio = 0.82f,
                stiffness = 520f,
                visibilityThreshold = androidx.compose.ui.unit.IntOffset.VisibilityThreshold,
            )
            val exitSpec = standardTween<androidx.compose.ui.unit.IntOffset>(Durations.FAST)
            val enterFade = fadeIn(standardTween(Durations.NORMAL))
            val exitFade = fadeOut(standardTween(Durations.FAST))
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
         * resizing with a critically damped zero-bounce spring ([Springs.disclosureSize]) and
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
                tween(durationMillis = 65, easing = Easings.EmphasizedAccelerate)
            )
            val enterFade = fadeIn(
                tween(durationMillis = 135, easing = Easings.EmphasizedDecelerate)
            )
            val contentTransform = if (direction == 0) {
                enterFade togetherWith exitFade
            } else {
                val sign = if (direction > 0) 1 else -1
                val enterSlide = slideInHorizontally(
                    animationSpec = tween(
                        durationMillis = 165,
                        easing = Easings.EmphasizedDecelerate
                    )
                ) { sign * (it / 8) }
                val exitSlide = slideOutHorizontally(
                    animationSpec = tween(
                        durationMillis = 85,
                        easing = Easings.EmphasizedAccelerate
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
}

val LocalReducedMotion = staticCompositionLocalOf { false }

/** 读取系统动画缩放比例（为 0 时自动降级为减少动态效果模式）。 */
@Composable
fun rememberReducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun readReducedMotion() = runCatching {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    val reduced = remember(resolver) { mutableStateOf(readReducedMotion()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced.value = readReducedMotion()
            }
        }
        val registered = runCatching {
            resolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer
            )
        }.isSuccess
        reduced.value = readReducedMotion()
        onDispose { if (registered) resolver.unregisterContentObserver(observer) }
    }
    return reduced.value
}
