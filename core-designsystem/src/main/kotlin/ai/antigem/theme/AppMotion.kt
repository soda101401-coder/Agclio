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
        val switchLift: FiniteAnimationSpec<Float> = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = 700f,
            visibilityThreshold = 0.001f,
        )
        val sliderLift = spring<Float>(
            dampingRatio = Ios27Motion.ElasticPressInDampingRatio,
            stiffness = Ios27Motion.ElasticPressInStiffness,
            visibilityThreshold = 0.001f,
        )
        val liftReturn: FiniteAnimationSpec<Float> = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = 700f,
            visibilityThreshold = 0.001f,
        )
        val switchSettle: FiniteAnimationSpec<Float> = spring(
            dampingRatio = 0.68f,
            stiffness = 460f,
            visibilityThreshold = 0.001f,
        )
    }

    object Durations {
        const val STAGE_EXIT_FADE = 65
        const val STAGE_ENTER_FADE = 135
        const val STAGE_ENTER_SLIDE = 165
        const val STAGE_EXIT_SLIDE = 85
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
        val Standard: Easing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
        val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
        val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)
        val RunArcBreathing: Easing = CubicBezierEasing(0.45f, 0f, 0.3f, 1f)
        val RunCompletionPop: Easing = CubicBezierEasing(0f, 0f, 0.58f, 1f)
        // Android / Material 3 predictive back decelerate curve (BackProgressInterpolator).
        val PredictiveBackScale: Easing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)
        val PagePush: Easing = Ios27Motion.PagePushEasing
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

        fun <T> exitSpec(@Suppress("UNUSED_PARAMETER") remainingFraction: Float = 1f, reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 560f)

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
        offset.animateTo(distancePx, Springs.snappy())
        offset.animateTo(-distancePx * 0.42f, Springs.gentle())
        offset.animateTo(0f, Springs.snappy())
    }

    /** FlClash (`prism_ui/lib/navigation_dock.dart`) ElasticPress constants (delegated to [Ios27Motion]). */
    object ElasticPress {
        const val PRESS_GROWTH = Ios27Motion.ElasticPressPressGrowth
        const val MAX_PRESS_GROWTH_DP = Ios27Motion.ElasticPressMaxGrowthDp
        const val LIFT_SNAP = Ios27Motion.ElasticPressLiftSnap
        const val HOVER_SWELL = Ios27Motion.ElasticPressHoverSwell
        const val PULL_LIMIT_FRACTION = Ios27Motion.ElasticPressPullLimitFraction
        const val PULL_STRETCH = Ios27Motion.ElasticPressPullStretch
        const val RUBBER_BAND_GAIN = Ios27Motion.ElasticPressRubberBandGain
        const val REST_EPSILON = Ios27Motion.ElasticPressRestEpsilon
    }

    object Springs {
        fun <T> snappy(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.78f, stiffness = 560f)

        /** Critically damped physical page-push spring (~300ms, zero overshoot, velocity-inheriting). */
        fun pagePush(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Ios27Motion.DragBackReleaseStiffness,
                visibilityThreshold = 0.001f,
            )

        /** Crisp critically damped row/card unfold spring replacing fixed-duration Bezier staggers. */
        fun listRowEnter(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 560f,
                visibilityThreshold = 0.001f,
            )

        /** Critically damped Predictive Back commit spring replacing fixed-duration Bezier exit. */
        fun predictiveBackCommit(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 560f,
                visibilityThreshold = 0.001f,
            )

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

        fun stepSlide(): SpringSpec<IntOffset> = spring(
            dampingRatio = 0.88f,
            stiffness = 520f,
            visibilityThreshold = IntOffset.VisibilityThreshold,
        )

        fun selectionBarEnter(): SpringSpec<IntOffset> = spring(
            dampingRatio = 0.88f,
            stiffness = 560f,
            visibilityThreshold = IntOffset.VisibilityThreshold,
        )

        fun tickerSlideEnter(): SpringSpec<IntOffset> = spring(
            dampingRatio = 0.82f,
            stiffness = 520f,
            visibilityThreshold = IntOffset.VisibilityThreshold,
        )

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

        /** Resilient velocity-inheriting release snap-back (single restrained overshoot). */
        fun tactileRelease(): SpringSpec<Float> =
            spring(dampingRatio = 0.70f, stiffness = 420f, visibilityThreshold = 0.001f)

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

        /** FlClash ElasticPress swell-in spring (delegated to [Ios27Motion]). */
        fun elasticPressIn(): SpringSpec<Float> = Ios27Motion.elasticPressIn()

        /** FlClash ElasticPress critically damped drag-tracking spring (delegated to [Ios27Motion]). */
        fun elasticPressTrack(): SpringSpec<Float> = Ios27Motion.elasticPressTrack()

        /** FlClash ElasticPress release & snap-back spring (delegated to [Ios27Motion]). */
        fun elasticPressRelease(): SpringSpec<Float> = Ios27Motion.elasticPressRelease()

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
            spring(dampingRatio = 0.60f, stiffness = 250f, visibilityThreshold = 0.001f)

        fun capsuleStretchY(): SpringSpec<Float> =
            spring(dampingRatio = 0.70f, stiffness = 250f, visibilityThreshold = 0.001f)

        fun capsuleVelocity(): SpringSpec<Float> =
            spring(dampingRatio = 0.50f, stiffness = 300f, visibilityThreshold = 0.01f)

        fun jellyLead(): SpringSpec<Float> =
            spring(dampingRatio = 0.68f, stiffness = 980f, visibilityThreshold = 0.5f)

        fun jellyTrail(): SpringSpec<Float> =
            spring(dampingRatio = 0.72f, stiffness = 480f, visibilityThreshold = 0.5f)

        /** Decoupled visual-effects channel (alpha/tint): critically damped, C1-continuous, zero overshoot. */
        fun <T> effectsAlpha(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 1_600f)

        /** Spatial send-enter spring for user bubbles and supplement cards (responsive launch, soft settle). */
        fun <T> spatialBubbleEnter(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.84f, stiffness = 420f)

        /** Spatial disclosure spring for expandable chat cards and accordions (interruptible, velocity-preserving). */
        fun <T> spatialDisclosure(
            reducedMotion: Boolean = false,
            visibilityThreshold: T? = null,
        ): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(
                dampingRatio = 0.88f,
                stiffness = 385f,
                visibilityThreshold = visibilityThreshold,
            )

        /** Spatial status & scroll-follow spring for live status rows and compact dock transitions. */
        fun <T> spatialStatus(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
            if (reducedMotion) snap()
            else spring(dampingRatio = 0.84f, stiffness = 380f)

        /** Dual-axis dock collapse/expand horizontal spring (narrows first on collapse, widens cleanly on expand). */
        fun dockCollapseX(collapsed: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else if (collapsed) spring(dampingRatio = 0.74f, stiffness = 305f)
            else spring(dampingRatio = 0.86f, stiffness = 341f)

        /** Dual-axis dock collapse/expand vertical spring (settles gently on collapse, lifts first on expand). */
        fun dockCollapseY(collapsed: Boolean, reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            if (reducedMotion) snap()
            else if (collapsed) spring(dampingRatio = 0.76f, stiffness = 214f)
            else spring(dampingRatio = 0.78f, stiffness = 439f)

        /** Spatial disclosure size spring (`k = 385, dampingRatio = 0.88`). */
        fun disclosureSize(reducedMotion: Boolean = false): FiniteAnimationSpec<IntSize> =
            spatialDisclosure(reducedMotion = reducedMotion, visibilityThreshold = IntSize.VisibilityThreshold)

        fun disclosureFloat(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
            spatialDisclosure(reducedMotion = reducedMotion)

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

        /** 滚动折叠浮层 / 输入栏收起与恢复弹簧（空间通道，跟手且收尾柔和）。 */
        fun <T> scrollCollapse(reduced: Boolean = false): FiniteAnimationSpec<T> =
            spatialStatus(reducedMotion = reduced)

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

    /**
     * Unified non-spatial optical transitions (opacity, color fill, luminance, touch glow).
     * All spatial/geometric motion MUST use [Springs] or [Sheet] instead of [Optical].
     */
    object Optical {
        fun <T> fadeIn(
            durationMs: Int = Durations.FAST,
            reducedMotion: Boolean = false,
        ): TweenSpec<T> = tween(
            durationMillis = Durations.resolve(durationMs, reducedMotion),
            easing = Easings.Standard,
        )

        fun <T> fadeOut(
            durationMs: Int = Durations.FAST,
            reducedMotion: Boolean = false,
        ): TweenSpec<T> = tween(
            durationMillis = Durations.resolve(durationMs, reducedMotion),
            easing = Easings.Standard,
        )

        fun <T> colorTransition(
            durationMs: Int = Durations.FAST,
            reducedMotion: Boolean = false,
        ): TweenSpec<T> = tween(
            durationMillis = Durations.resolve(durationMs, reducedMotion),
            easing = Easings.Standard,
        )

        fun themeCrossFade(reducedMotion: Boolean = false): TweenSpec<Float> =
            fadeOut(durationMs = Durations.NORMAL, reducedMotion = reducedMotion)

        fun glassLuminance(): TweenSpec<Float> = tween(durationMillis = 500)
    }

    fun glassLuminanceTween(): TweenSpec<Float> = Optical.glassLuminance()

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

    val Transitions get() = AppMotionTransitions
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
