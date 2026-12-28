package com.agclio.theme

import com.agclio.ui.designsystem.DsFluidPopupTrigger
import com.agclio.ui.designsystem.dsFluidPopupTrigger
import com.agclio.ui.designsystem.rememberDsFluidPopupTrigger
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 统一的轻触按压缩放与微透明反馈，支持系统减少动态效果降级（Modifier.Node 零重组实现）。 */
fun Modifier.pressScaleFeedback(
    interactionSource: InteractionSource,
    pressedScale: Float = AppMotion.Press.CONTROL_SCALE,
    pressedAlpha: Float = AppMotion.Press.CONTROL_ALPHA
): Modifier = this then PressScaleFeedbackElement(
    interactionSource = interactionSource,
    externalPressed = false,
    pressedScale = pressedScale,
    pressedAlpha = pressedAlpha
)

/** 状态驱动的轻触按压缩放与微透明反馈，供自定义手势或复合胶囊复用同一手感（Modifier.Node 零重组实现）。 */
fun Modifier.pressScaleFeedback(
    pressed: Boolean,
    pressedScale: Float = AppMotion.Press.CONTROL_SCALE,
    pressedAlpha: Float = AppMotion.Press.CONTROL_ALPHA
): Modifier = this then PressScaleFeedbackElement(
    interactionSource = null,
    externalPressed = pressed,
    pressedScale = pressedScale,
    pressedAlpha = pressedAlpha
)

private data class PressScaleFeedbackElement(
    val interactionSource: InteractionSource?,
    val externalPressed: Boolean,
    val pressedScale: Float,
    val pressedAlpha: Float,
) : ModifierNodeElement<PressScaleFeedbackNode>() {
    override fun create() = PressScaleFeedbackNode(
        interactionSource = interactionSource,
        externalPressed = externalPressed,
        pressedScale = pressedScale,
        pressedAlpha = pressedAlpha,
    )

    override fun update(node: PressScaleFeedbackNode) {
        node.update(interactionSource, externalPressed, pressedScale, pressedAlpha)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "pressScaleFeedback"
        properties["interactionSource"] = interactionSource
        properties["externalPressed"] = externalPressed
        properties["pressedScale"] = pressedScale
        properties["pressedAlpha"] = pressedAlpha
    }
}

private class PressScaleFeedbackNode(
    private var interactionSource: InteractionSource?,
    private var externalPressed: Boolean,
    private var pressedScale: Float,
    private var pressedAlpha: Float,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {

    override val shouldAutoInvalidate: Boolean = false

    private val scaleAnim = Animatable(1f)
    private val alphaAnim = Animatable(1f)
    private var interactionPressed = false
    private var collectJob: Job? = null
    private var scaleJob: Job? = null
    private var alphaJob: Job? = null

    private val effectivePressed: Boolean
        get() = if (interactionSource != null) interactionPressed else externalPressed

    override fun onAttach() {
        startCollectingInteractions()
        animateToCurrentState(snap = true)
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        scaleJob?.cancel()
        alphaJob?.cancel()
        interactionPressed = false
    }

    override fun onReset() {
        interactionPressed = false
        if (isAttached) {
            animateToCurrentState(snap = true)
        }
    }

    fun update(
        interactionSource: InteractionSource?,
        externalPressed: Boolean,
        pressedScale: Float,
        pressedAlpha: Float,
    ) {
        val sourceChanged = this.interactionSource != interactionSource
        val stateChanged = this.externalPressed != externalPressed ||
            this.pressedScale != pressedScale ||
            this.pressedAlpha != pressedAlpha

        this.interactionSource = interactionSource
        this.externalPressed = externalPressed
        this.pressedScale = pressedScale
        this.pressedAlpha = pressedAlpha

        if (sourceChanged && isAttached) {
            interactionPressed = false
            startCollectingInteractions()
            animateToCurrentState(snap = false)
        } else if (stateChanged && isAttached) {
            animateToCurrentState(snap = false)
        }
    }

    private fun startCollectingInteractions() {
        collectJob?.cancel()
        val source = interactionSource ?: return
        collectJob = coroutineScope.launch {
            var pressCount = 0
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> pressCount++
                    is PressInteraction.Release,
                    is PressInteraction.Cancel -> pressCount = (pressCount - 1).coerceAtLeast(0)
                }
                val nowPressed = pressCount > 0
                if (nowPressed != interactionPressed) {
                    interactionPressed = nowPressed
                    animateToCurrentState(snap = false)
                }
            }
        }
    }

    private fun animateToCurrentState(snap: Boolean) {
        if (!isAttached) return
        val reduced = currentValueOf(LocalReducedMotion)
        val pressed = effectivePressed
        val targetScale = if (pressed && !reduced) pressedScale else 1f
        val targetAlpha = if (pressed) pressedAlpha else 1f

        scaleJob?.cancel()
        alphaJob?.cancel()

        scaleJob = coroutineScope.launch {
            if (snap || reduced) {
                scaleAnim.snapTo(targetScale)
            } else {
                val jelly = ThemeManager.popupMotionStyle == PopupMotionStyle.JELLY
                scaleAnim.animateTo(
                    targetScale,
                    when {
                        jelly && pressed -> AppMotion.Springs.elasticPressIn()
                        jelly -> AppMotion.Springs.elasticPressRelease()
                        pressed -> AppMotion.Springs.tactilePressIn()
                        else -> AppMotion.Springs.tactileRelease()
                    },
                )
            }
        }
        alphaJob = coroutineScope.launch {
            if (snap || reduced || (pressed && AppMotion.Durations.PRESS_HIGHLIGHT_IN == 0)) {
                alphaAnim.snapTo(targetAlpha)
            } else {
                alphaAnim.animateTo(
                    targetAlpha,
                    AppMotion.standardTween(
                        durationMs = if (pressed) {
                            AppMotion.Durations.PRESS_HIGHLIGHT_IN
                        } else {
                            AppMotion.Durations.PRESS_HIGHLIGHT_OUT
                        },
                        reducedMotion = false,
                    ),
                )
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val s = scaleAnim.value
                scaleX = s
                scaleY = s
                alpha = alphaAnim.value
            }
        }
    }
}
/** The popup alone publishes whether its glass is still visually taking part in the handoff. */
@Stable
class DsPopupTriggerState internal constructor() {
    val dragSelection by lazy(LazyThreadSafetyMode.NONE) { com.agclio.ui.designsystem.DsPopupCarryState() }

    private enum class Phase { Idle, Open, Landed }

    private var phase by mutableStateOf(Phase.Idle)
    private var source: Any? = null
    internal var fluidTrigger by mutableStateOf<DsFluidPopupTrigger?>(null)
    internal val openForRebound: Boolean get() = phase == Phase.Open
    internal val hasLanded: Boolean get() = phase == Phase.Landed

    internal fun opened(source: Any) {
        this.source = source
        phase = Phase.Open
    }

    internal fun landed(source: Any) {
        if (this.source === source) {
            this.source = null
            phase = Phase.Landed
        }
    }

    internal fun released(source: Any) {
        if (this.source === source) {
            this.source = null
            phase = Phase.Idle
        }
    }
}

@Composable
fun rememberDsPopupTriggerState(): DsPopupTriggerState =
    remember { DsPopupTriggerState() }

@Composable
fun Modifier.dsCollapseRebound(expanded: Boolean, trigger: DsPopupTriggerState, kind: com.agclio.ui.designsystem.DsPopupSourceKind = com.agclio.ui.designsystem.DsPopupSourceKind.CONTROL): Modifier {
    val fluidEnabled = isJellyPopupMotionEnabled()
    val fluid = rememberDsFluidPopupTrigger(kind)
    DisposableEffect(trigger, fluid, fluidEnabled) {
        trigger.fluidTrigger = if (fluidEnabled) fluid else null
        onDispose { if (trigger.fluidTrigger === fluid) trigger.fluidTrigger = null }
    }
    return if (fluidEnabled) {
        dsFluidPopupTrigger(fluid, enabled = true)
    } else {
        dsCollapseRebound(expanded)
    }
}

/** Keep a paired button's glyph/tint on the same visual state without changing its business state. */
@Composable
fun isPopupTriggerVisuallyOpen(expanded: Boolean, trigger: DsPopupTriggerState?): Boolean =
    expanded && (trigger == null || !isJellyPopupMotionEnabled() || trigger.openForRebound || trigger.fluidTrigger != null)

@Composable
fun Modifier.dsJellyPopupRebound(expanded: Boolean, trigger: DsPopupTriggerState?, kind: com.agclio.ui.designsystem.DsPopupSourceKind = com.agclio.ui.designsystem.DsPopupSourceKind.CONTROL): Modifier {
    if (trigger == null) return dsJellyPopupRebound(expanded, closeAlreadyLanded = true)
    val fluidEnabled = isJellyPopupMotionEnabled()
    val fluid = rememberDsFluidPopupTrigger(kind)
    DisposableEffect(trigger, fluid, fluidEnabled) {
        trigger.fluidTrigger = if (fluidEnabled) fluid else null
        onDispose { if (trigger.fluidTrigger === fluid) trigger.fluidTrigger = null }
    }
    return if (fluidEnabled) {
        dsFluidPopupTrigger(fluid, enabled = true)
    } else {
        dsPairedPopupRebound(expanded && trigger.openForRebound, trigger)
    }
}

@Composable
fun Modifier.dsJellyPopupRebound(trigger: DsPopupTriggerState, activeAnchor: Boolean = true): Modifier =
    if (activeAnchor) dsPairedPopupRebound(trigger.openForRebound, trigger) else this

@Composable
private fun Modifier.dsPairedPopupRebound(expanded: Boolean, trigger: DsPopupTriggerState): Modifier =
    if (isJellyPopupMotionEnabled()) this then CollapseReboundElement(
        expanded = expanded,
        style = PopupMotionStyle.JELLY,
        closeAlreadyLanded = true,
        playCloseRebound = trigger.hasLanded,
    ) else this

/** M03/M05 触发胶囊：展开时轻弹，收回时与同一帧钟上的卡片落点接力。 */
fun Modifier.dsCollapseRebound(
    expanded: Boolean,
    style: PopupMotionStyle = ThemeManager.popupMotionStyle
): Modifier = this then CollapseReboundElement(expanded, style, closeAlreadyLanded = false)

/** A mounted-through-exit menu can signal its trigger only on the actual landing frame. */
@Composable
fun Modifier.dsJellyPopupRebound(expanded: Boolean, closeAlreadyLanded: Boolean = false): Modifier {
    val style = ThemeManager.popupMotionStyle
    if (!usesJellyPopupMotion(style, LocalReducedMotion.current)) return this
    return this then CollapseReboundElement(expanded, style, closeAlreadyLanded)
}

private data class CollapseReboundElement(
    val expanded: Boolean,
    val style: PopupMotionStyle,
    val closeAlreadyLanded: Boolean,
    val playCloseRebound: Boolean = true,
) : ModifierNodeElement<CollapseReboundNode>() {
    override fun create() = CollapseReboundNode(expanded, style, closeAlreadyLanded)

    override fun update(node: CollapseReboundNode) {
        node.update(expanded, style, closeAlreadyLanded, playCloseRebound)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "dsCollapseRebound"
        properties["expanded"] = expanded
        properties["style"] = style
    }
}

private class CollapseReboundNode(
    private var expanded: Boolean,
    private var style: PopupMotionStyle,
    private var closeAlreadyLanded: Boolean,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {

    override val shouldAutoInvalidate: Boolean = false

    private val scaleXAnim = Animatable(1f)
    private val scaleYAnim = Animatable(1f)
    private var reboundJob: Job? = null

    override fun onDetach() {
        reboundJob?.cancel()
        reboundJob = null
    }

    override fun onReset() = onDetach()

    fun update(newExpanded: Boolean, newStyle: PopupMotionStyle, landed: Boolean, playCloseRebound: Boolean) {
        val changed = expanded != newExpanded
        expanded = newExpanded
        style = newStyle
        closeAlreadyLanded = landed
        if (!isAttached) return
        reboundJob?.cancel()
        if (!changed || (!newExpanded && !playCloseRebound) ||
            currentValueOf(LocalReducedMotion) || style == PopupMotionStyle.CRISP
        ) {
            reboundJob = coroutineScope.launch {
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
            }
            return
        }

        val soft = style == PopupMotionStyle.JELLY
        val reboundX = AppMotion.Springs.collapseReboundX(style)
        val reboundY = AppMotion.Springs.collapseReboundY(style)
        val impact = AppPopupLanding.impact(style)
        reboundJob = coroutineScope.launch {
            if (newExpanded) {
                val kick = if (soft) 0.6f else 0.4f
                launch { scaleXAnim.animateTo(1f, reboundX, initialVelocity = kick) }
                launch { scaleYAnim.animateTo(1f, reboundX, initialVelocity = kick) }
            } else if (soft) {
                // JELLY: subtle isotropic absorption swell (1.03x) without harsh squashing.
                if (!closeAlreadyLanded) {
                    coroutineScope {
                        launch { scaleXAnim.animateTo(1.03f, impact) }
                        launch { scaleYAnim.animateTo(1.03f, impact) }
                    }
                }
                val kick = if (closeAlreadyLanded) 0.8f else -0.4f
                launch { scaleXAnim.animateTo(1f, reboundX, initialVelocity = kick) }
                launch { scaleYAnim.animateTo(1f, reboundX, initialVelocity = kick) }
            } else {
                if (!closeAlreadyLanded) {
                    coroutineScope {
                        launch { scaleXAnim.animateTo(0.97f, impact) }
                        launch { scaleYAnim.animateTo(0.97f, impact) }
                    }
                }
                launch { scaleXAnim.animateTo(1f, reboundX, initialVelocity = 0.6f) }
                launch { scaleYAnim.animateTo(1f, reboundY, initialVelocity = 0.6f) }
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                scaleX = scaleXAnim.value
                scaleY = scaleYAnim.value
            }
        }
    }
}
