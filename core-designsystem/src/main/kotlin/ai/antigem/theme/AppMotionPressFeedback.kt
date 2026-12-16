package ai.antigem.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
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
import kotlinx.coroutines.delay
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
                scaleAnim.animateTo(
                    targetScale,
                    if (pressed) AppMotion.Springs.tactilePressIn() else AppMotion.Springs.tactileRelease(),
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
/**
 * 弹窗或展开卡片收回时，对触发按钮施加“接力接住 → 压缩 → 果冻回弹”物理反馈（Modifier.Node 零重组实现）。
 * 仅在 [expanded] 从 true → false 且 [style] 不为 [PopupMotionStyle.CRISP] 时触发；减少动态效果时自动跳过。
 */
fun Modifier.dsCollapseRebound(
    expanded: Boolean,
    style: PopupMotionStyle = ThemeManager.popupMotionStyle,
    impactDelayMs: Long = 68L
): Modifier = this then CollapseReboundElement(
    expanded = expanded,
    style = style,
    impactDelayMs = impactDelayMs
)

private data class CollapseReboundElement(
    val expanded: Boolean,
    val style: PopupMotionStyle,
    val impactDelayMs: Long
) : ModifierNodeElement<CollapseReboundNode>() {
    override fun create() = CollapseReboundNode(
        expanded = expanded,
        style = style,
        impactDelayMs = impactDelayMs
    )

    override fun update(node: CollapseReboundNode) {
        node.update(expanded, style, impactDelayMs)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "dsCollapseRebound"
        properties["expanded"] = expanded
        properties["style"] = style
        properties["impactDelayMs"] = impactDelayMs
    }
}

private class CollapseReboundNode(
    private var expanded: Boolean,
    private var style: PopupMotionStyle,
    private var impactDelayMs: Long
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {

    override val shouldAutoInvalidate: Boolean = false

    private val scaleXAnim = Animatable(1f)
    private val scaleYAnim = Animatable(1f)
    private var reboundJob: Job? = null

    override fun onDetach() {
        reboundJob?.cancel()
        reboundJob = null
    }

    override fun onReset() {
        reboundJob?.cancel()
        reboundJob = null
    }

    fun update(
        newExpanded: Boolean,
        newStyle: PopupMotionStyle,
        newImpactDelayMs: Long
    ) {
        val collapsedNow = expanded && !newExpanded
        val reopenedNow = !expanded && newExpanded
        expanded = newExpanded
        style = newStyle
        impactDelayMs = newImpactDelayMs

        if (!isAttached) return
        if (reopenedNow) {
            reboundJob?.cancel()
            reboundJob = coroutineScope.launch {
                val reduced = currentValueOf(LocalReducedMotion)
                if (reduced) {
                    scaleXAnim.snapTo(1f)
                    scaleYAnim.snapTo(1f)
                } else {
                    coroutineScope {
                        launch { scaleXAnim.animateTo(1f, AppMotion.Springs.tactilePressIn()) }
                        launch { scaleYAnim.animateTo(1f, AppMotion.Springs.tactilePressIn()) }
                    }
                }
            }
        } else if (collapsedNow) {
            triggerCollapseRebound()
        }
    }

    private fun triggerCollapseRebound() {
        val reduced = currentValueOf(LocalReducedMotion)
        val activeStyle = style
        reboundJob?.cancel()
        if (reduced || activeStyle == PopupMotionStyle.CRISP) {
            reboundJob = coroutineScope.launch {
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
            }
            return
        }

        val delayMs = impactDelayMs
        val squashX = if (activeStyle == PopupMotionStyle.JELLY) 0.82f else 0.89f
        val squashY = if (activeStyle == PopupMotionStyle.JELLY) 0.77f else 0.85f
        val impactMs = if (activeStyle == PopupMotionStyle.JELLY) 58 else 52
        val reboundSpecX = AppMotion.Springs.collapseReboundX(activeStyle)
        val reboundSpecY = AppMotion.Springs.collapseReboundY(activeStyle)
        val velocityX = if (activeStyle == PopupMotionStyle.JELLY) 3.2f else 2.4f
        val velocityY = if (activeStyle == PopupMotionStyle.JELLY) 3.8f else 2.9f

        reboundJob = coroutineScope.launch {
            if (delayMs > 0L) delay(delayMs)
            coroutineScope {
                launch { scaleXAnim.animateTo(squashX, tween(impactMs, easing = AppMotion.Easings.EmphasizedAccelerate)) }
                launch { scaleYAnim.animateTo(squashY, tween(impactMs, easing = AppMotion.Easings.EmphasizedAccelerate)) }
            }
            coroutineScope {
                launch { scaleXAnim.animateTo(1f, reboundSpecX, initialVelocity = velocityX) }
                launch { scaleYAnim.animateTo(1f, reboundSpecY, initialVelocity = velocityY) }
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
