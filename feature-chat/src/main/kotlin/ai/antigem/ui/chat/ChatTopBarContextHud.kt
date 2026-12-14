package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.agents.AgentStatusEntry
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp as lerpFloat
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Shared state driving the 1:1 continuous finger-morphing top-bar capsule <-> Agent Runtime HUD card.
 */
internal class TopBarContextHudState(
    val progress: Animatable<Float, AnimationVector1D> = Animatable(0f),
) {
    var agentLabel by mutableStateOf("")
    var activeAgent by mutableStateOf(AgentKind.AGY)
    var activeCustomAcp by mutableStateOf<ai.antigem.data.agent.acp.AcpProvider?>(null)
    var isPaseoChat by mutableStateOf(false)
    var paseoProvider by mutableStateOf<String?>(null)
    var modelId by mutableStateOf<String?>(null)
    var projectName by mutableStateOf("")
    var contextState by mutableStateOf(ContextWindowState.EMPTY)
    var sessionUsage by mutableStateOf(SessionUsageSummary.EMPTY)
    var agentStatus by mutableStateOf<AgentStatusEntry?>(null)
    var canCompact by mutableStateOf(false)
    var compactBusy by mutableStateOf(false)
    var collapsedWidthDp by mutableStateOf(128.dp)
    var isDragging by mutableStateOf(false)
    var settleJob: kotlinx.coroutines.Job? = null
    var onCompact: () -> Unit = {}
    var onOpenModelPicker: () -> Unit = {}
    var onOpenTelemetry: () -> Unit = {}
    var onOpenNativeReview by mutableStateOf<(() -> Unit)?>(null)
    var onOpenNativeTerminals by mutableStateOf<(() -> Unit)?>(null)
    var onOpenLocalServerOutput: () -> Unit = {}
}

/**
 * 1:1 finger-tracking downward drag on the center top-bar capsule/title that continuously morphs
 * it into the elevated Agent Runtime HUD card.
 * Coexists cleanly with horizontal swipe and tap/long-press gestures on the capsule.
 */
@Composable
internal fun Modifier.topBarPullDownContextHud(
    enabled: Boolean,
    hudState: TopBarContextHudState?,
    onDragStarted: () -> Unit = {},
): Modifier {
    if (hudState == null) return this
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AgclioDesign.reducedMotion
    val scope = rememberCoroutineScope()
    val dragRangePx = with(density) { 170.dp.toPx() }.coerceAtLeast(1f)
    val latestOnStart by rememberUpdatedState(onDragStarted)
    if (!enabled) return this
    return this.pointerInput(enabled, hudState, dragRangePx, reducedMotion) {
        var startP = 0f
        var accumulatedY = 0f
        var lastDeltaY = 0f
        var armed = false
        var activeDrag = false
        fun settleTo(target: Float) {
            hudState.settleJob?.cancel()
            val spec = if (target == 0f) {
                AppMotion.standardTween<Float>(AppMotion.Durations.FAST, reducedMotion)
            } else {
                AppMotion.Springs.snappy<Float>(reducedMotion)
            }
            hudState.settleJob = scope.launch {
                hudState.progress.animateTo(target, spec)
                if (target == 0f) hudState.progress.snapTo(0f)
            }
        }
        try {
            detectVerticalDragGestures(
                onDragStart = {
                    activeDrag = true
                    hudState.isDragging = true
                    startP = hudState.progress.value
                    accumulatedY = 0f
                    lastDeltaY = 0f
                    armed = startP > 0.36f
                    hudState.settleJob?.cancel()
                    hudState.settleJob = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { hudState.progress.stop() }
                    latestOnStart()
                },
                onDragCancel = {
                    activeDrag = false
                    hudState.isDragging = false
                    val p = hudState.progress.value
                    settleTo(if (p > 0.36f) 1f else 0f)
                },
                onDragEnd = {
                    activeDrag = false
                    hudState.isDragging = false
                    val p = hudState.progress.value
                    val target = when {
                        lastDeltaY > 10f && p > 0.14f -> 1f
                        lastDeltaY < -10f && p < 0.86f -> 0f
                        p > 0.36f -> 1f
                        else -> 0f
                    }
                    settleTo(target)
                },
                onVerticalDrag = { change, dragAmount ->
                    if (dragAmount > 0f || hudState.progress.value > 0f) {
                        change.consume()
                        accumulatedY += dragAmount
                        lastDeltaY = dragAmount
                        val nextP = (startP + accumulatedY / dragRangePx).coerceIn(0f, 1.12f)
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            hudState.progress.snapTo(nextP)
                        }
                        val nowArmed = nextP >= 0.36f
                        if (nowArmed && !armed) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        armed = nowArmed
                    }
                },
            )
        } finally {
            if (activeDrag) {
                activeDrag = false
                hudState.isDragging = false
                val p = hudState.progress.value
                settleTo(if (p > 0.36f) 1f else 0f)
            }
        }
    }
}

/**
 * Full-screen overlay hosted inside ChatScreenScaffold's DsMaterialHost so the morphing capsule
 * continuously interpolates width, content-hugging height, corner radius, unified sheet scrim
 * (exact AppMotion.Sheet.scrimAlpha draw-phase curve), and non-redundant Agent Runtime HUD body
 * 1:1 with the user's finger.
 */
private fun hudBodyAlpha(progress: Float): Float =
    ((progress.coerceIn(0f, 1f) - 0.24f) / 0.56f).coerceIn(0f, 1f)

private class MorphRoundedRectShape(
    private val startRadiusDp: Dp,
    private val endRadiusDp: Dp,
    private val progressProvider: () -> Float,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val t = progressProvider().coerceIn(0f, 1f)
        val radiusPx = with(density) { lerp(startRadiusDp, endRadiusDp, t).toPx() }
        return Outline.Rounded(
            RoundRect(
                left = 0f,
                top = 0f,
                right = size.width,
                bottom = size.height,
                cornerRadius = CornerRadius(radiusPx, radiusPx),
            )
        )
    }
}

@Composable
internal fun TopBarMorphingContextHudOverlay(
    state: TopBarContextHudState,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val reducedMotion = AgclioDesign.reducedMotion
    var measuredExpandedHeightPx by remember { mutableIntStateOf(0) }
    val isVisible by remember(state) {
        computedStateOf { state.progress.value > 0.004f || state.isDragging }
    }
    val isPartiallyOpen by remember(state) {
        computedStateOf {
            val p = state.progress.value
            p > 0.004f && p < 0.999f
        }
    }
    val isInteractive by remember(state) {
        computedStateOf { state.progress.value > 0.004f && !state.isDragging }
    }
    val isHeaderExpanded by remember(state) {
        computedStateOf { state.progress.value >= 0.22f }
    }
    val bodyInteractive by remember(state) {
        computedStateOf { state.progress.value >= 0.548f }
    }
    LaunchedEffect(state.isDragging, isPartiallyOpen, reducedMotion) {
        if (!state.isDragging && isPartiallyOpen && state.settleJob?.isActive != true) {
            val target = if (state.progress.value > 0.36f) 1f else 0f
            val spec = if (target == 0f) {
                AppMotion.standardTween<Float>(AppMotion.Durations.FAST, reducedMotion)
            } else {
                AppMotion.Springs.snappy<Float>(reducedMotion)
            }
            state.progress.animateTo(target, spec)
            if (target == 0f) state.progress.snapTo(0f)
        }
    }
    if (!isVisible) return
    val density = LocalDensity.current
    val isDark = isAppInDarkTheme()
    val dismissHud: () -> Unit = remember(state, scope, reducedMotion) {
        {
            state.settleJob?.cancel()
            state.settleJob = scope.launch {
                state.progress.animateTo(0f, AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion))
                state.progress.snapTo(0f)
            }
        }
    }
    BackHandler(enabled = isInteractive, onBack = dismissHud)

    val sheetRadius = AgclioDesign.radii.sheet
    val morphShape = remember(state, sheetRadius) {
        MorphRoundedRectShape(
            startRadiusDp = 20.dp,
            endRadiusDp = sheetRadius,
            progressProvider = { state.progress.value },
        )
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxCardW = (maxWidth - 32.dp).coerceIn(264.dp, 388.dp)
        val startW = state.collapsedWidthDp.coerceIn(104.dp, maxCardW)
        val startWPx = with(density) { startW.toPx() }
        val maxCardWPx = with(density) { maxCardW.toPx() }
        val collapsedHPx = with(density) { 40.dp.toPx() }
        val minExpandedHPx = with(density) { 168.dp.roundToPx() }
        val fallbackExpandedHPx = with(density) { 218.dp.roundToPx() }
        val overdragPx = with(density) { 18.dp.toPx() }
        val shadowElevationPx = with(density) { (if (isDark) 12.dp else 14.dp).toPx() }
        val bodyMaxShiftPx = with(density) { (-6).dp.toPx() }
        val dragRangePx = with(density) { 170.dp.toPx() }.coerceAtLeast(1f)
        val cardBase = dsElevatedFloatingSurfaceColor()
        val scrimInteraction = remember { MutableInteractionSource() }

        // Draw-phase unified scrim matching DsBottomSheet (AppMotion.Sheet.scrimAlpha)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val t = state.progress.value.coerceIn(0f, 1f)
                    val alpha = AppMotion.Sheet.scrimAlpha(t, isDark)
                    if (alpha > 0.002f) {
                        drawRect(Color.Black.copy(alpha = alpha))
                    }
                }
                .clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    enabled = isInteractive,
                    onClick = dismissHud,
                )
        )

        // Elevated Agent Runtime HUD Card (Layout + GraphicsLayer + Draw phase morph)
        val tintedCard = dsMaterialCardColor(cardBase)
        val cardFill = tintedCard.copy(alpha = tintedCard.alpha.coerceAtLeast(if (isDark) 0.95f else 0.98f))
        val borderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f)
        val insetGroupBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.055f else 0.04f)
        val insetGroupShape = RoundedCornerShape(AgclioDesign.radii.lg)

        Box(
            modifier = Modifier
                .statusBarsPadding()
                .padding(top = 10.dp)
                .layout { measurable, _ ->
                    val p = state.progress.value
                    val t = p.coerceIn(0f, 1f)
                    val over = (p - 1f).coerceAtLeast(0f)
                    val widthFactor = t.toDouble().pow(0.85).toFloat()
                    val wPx = lerpFloat(startWPx, maxCardWPx, widthFactor).roundToInt().coerceAtLeast(1)
                    val expandedHPx = if (measuredExpandedHeightPx > 0) {
                        measuredExpandedHeightPx.coerceAtLeast(minExpandedHPx)
                    } else {
                        fallbackExpandedHPx
                    }
                    val hPx = (lerpFloat(collapsedHPx, expandedHPx.toFloat(), t) + over * overdragPx)
                        .roundToInt()
                        .coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(wPx, hPx))
                    layout(wPx, hPx) {
                        placeable.placeRelative(0, 0)
                    }
                }
                .graphicsLayer {
                    val t = state.progress.value.coerceIn(0f, 1f)
                    shadowElevation = shadowElevationPx
                    shape = RoundedCornerShape(lerp(20.dp, sheetRadius, t))
                    clip = true
                }
                .drawBehind { drawRect(cardFill) }
                .dsSubtleSpecularHighlight(morphShape, enabled = true)
                .border(AgclioDesign.borders.hairline, borderColor, morphShape)
                .pointerInput(state, dragRangePx, reducedMotion) {
                    var startP = 1f
                    var accumulatedY = 0f
                    var lastDeltaY = 0f
                    var activeDrag = false
                    fun settleTo(target: Float) {
                        state.settleJob?.cancel()
                        val spec = if (target == 0f) {
                            AppMotion.standardTween<Float>(AppMotion.Durations.FAST, reducedMotion)
                        } else {
                            AppMotion.Springs.snappy<Float>(reducedMotion)
                        }
                        state.settleJob = scope.launch {
                            state.progress.animateTo(target, spec)
                            if (target == 0f) state.progress.snapTo(0f)
                        }
                    }
                    try {
                        detectVerticalDragGestures(
                            onDragStart = {
                                activeDrag = true
                                state.isDragging = true
                                startP = state.progress.value
                                accumulatedY = 0f
                                lastDeltaY = 0f
                                state.settleJob?.cancel()
                                state.settleJob = null
                                scope.launch(start = CoroutineStart.UNDISPATCHED) { state.progress.stop() }
                            },
                            onDragCancel = {
                                activeDrag = false
                                state.isDragging = false
                                settleTo(if (state.progress.value > 0.45f) 1f else 0f)
                            },
                            onDragEnd = {
                                activeDrag = false
                                state.isDragging = false
                                val curP = state.progress.value
                                val target = when {
                                    lastDeltaY < -10f && curP < 0.88f -> 0f
                                    lastDeltaY > 10f && curP > 0.25f -> 1f
                                    curP > 0.45f -> 1f
                                    else -> 0f
                                }
                                settleTo(target)
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                accumulatedY += dragAmount
                                lastDeltaY = dragAmount
                                val nextP = (startP + accumulatedY / dragRangePx).coerceIn(0f, 1.12f)
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    state.progress.snapTo(nextP)
                                }
                            },
                        )
                    } finally {
                        if (activeDrag) {
                            activeDrag = false
                            state.isDragging = false
                            settleTo(if (state.progress.value > 0.45f) 1f else 0f)
                        }
                    }
                },
        ) {
            // Unbounded vertical measurement guarantees exact content-hugging height with zero blank void
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(align = Alignment.Top, unbounded = true)
                    .onSizeChanged { size ->
                        if (size.height > 0) {
                            measuredExpandedHeightPx = size.height
                        }
                    }
                    .padding(horizontal = 14.dp),
            ) {
                // Anchored 40dp capsule header row: Agent identity on left, live health pill on right
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (!isHeaderExpanded) Arrangement.Center else Arrangement.Start,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        val customAcp = state.activeCustomAcp
                        if (customAcp != null) {
                            ai.antigem.ui.components.AcpAgentIcon(
                                registryId = customAcp.registryId,
                                name = customAcp.name,
                                iconUrl = customAcp.iconUrl,
                                containerSize = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                iconSize = 13.dp,
                            )
                        } else if (!state.isPaseoChat || ai.antigem.data.agent.paseo.paseoAgentKind(state.paseoProvider) != null) {
                            ai.antigem.ui.components.AgentBrandLogo(
                                agent = state.activeAgent,
                                size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor,
                            )
                        } else {
                            ai.antigem.ui.components.BrandLogo(
                                spec = ai.antigem.ui.components.BrandMarks.PASEO,
                                size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor,
                            )
                        }
                        DsRollingText(
                            text = state.agentLabel,
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                    if (isHeaderExpanded) {
                        Spacer(Modifier.weight(1f))
                        val statusEntry = state.agentStatus
                        if (statusEntry != null) {
                            Row(
                                modifier = Modifier
                                    .graphicsLayer { alpha = hudBodyAlpha(state.progress.value) }
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(dsSoftSelectedFill())
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.5.dp)
                                        .clip(CircleShape)
                                        .background(statusEntry.color)
                                )
                                Text(
                                    text = statusEntry.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else if (!state.modelId.isNullOrBlank()) {
                            Box(
                                modifier = Modifier
                                    .graphicsLayer { alpha = hudBodyAlpha(state.progress.value) }
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(dsSoftSelectedFill())
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = state.modelId.orEmpty(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                // Smoothly revealed Agent Runtime HUD body
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            val a = hudBodyAlpha(state.progress.value)
                            alpha = a
                            translationY = bodyMaxShiftPx * (1f - a)
                        }
                        .padding(top = 6.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 1. Unified inset card: Context window (clickable -> Telemetry) + Live telemetry / engine detail
                    val ctx = state.contextState
                    val fraction = ctx.usageFraction
                    val used = ctx.currentTokens.value
                    val max = ctx.maxContextTokens.value
                    val progressTone = when {
                        ctx.isCompacting -> DsStatusTone.WARNING
                        fraction != null && fraction >= 0.90f -> DsStatusTone.DANGER
                        fraction != null && fraction >= 0.75f -> DsStatusTone.WARNING
                        else -> DsStatusTone.NEUTRAL
                    }
                    val metricText = when {
                        ctx.isCompacting -> stringResource(R.string.agclio_context_compacting)
                        used != null && max != null && fraction != null ->
                            "${formatHudTokens(used.toLong())} / ${formatHudTokens(max.toLong())} · ${(fraction * 100f).toInt()}%"
                        used != null -> formatHudTokens(used.toLong())
                        else -> "—"
                    }
                    val contextRowInteraction = remember { MutableInteractionSource() }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(insetGroupShape)
                            .background(insetGroupBg),
                    ) {
                        // Context meter section (tap opens full telemetry sheet)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = contextRowInteraction,
                                    indication = LocalIndication.current,
                                    enabled = bodyInteractive,
                                    role = Role.Button,
                                ) {
                                    dismissHud()
                                    state.onOpenTelemetry()
                                }
                                .padding(horizontal = 13.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Context,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = stringResource(R.string.agclio_capsule_action_context),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.weight(1f))
                                DsRollingText(
                                    text = metricText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when {
                                        ctx.isCompacting -> AppColors.warning
                                        used == null && fraction == null -> MaterialTheme.colorScheme.onSurfaceVariant
                                        else -> MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                )
                                if (state.canCompact) {
                                    val compactInteraction = remember { MutableInteractionSource() }
                                    Box(
                                        modifier = Modifier
                                            .pressScaleFeedback(compactInteraction)
                                            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                            .background(dsHighContrastFill())
                                            .clickable(
                                                interactionSource = compactInteraction,
                                                indication = LocalIndication.current,
                                                enabled = bodyInteractive && !state.compactBusy && !ctx.isCompacting,
                                                role = Role.Button,
                                            ) {
                                                dismissHud()
                                                state.onCompact()
                                            }
                                            .padding(horizontal = 9.dp, vertical = 3.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = stringResource(
                                                if (ctx.isCompacting) R.string.agclio_context_compacting
                                                else R.string.slash_compact_label
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = dsOnHighContrastFill(),
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = DsRoundedIcons.Right,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                            if (fraction != null) {
                                DsProgress(
                                    progress = fraction,
                                    tone = progressTone,
                                    trackHeight = 4.dp,
                                )
                            }
                        }

                        DsHairlineDivider(modifier = Modifier.padding(horizontal = 13.dp))

                        // Live session telemetry summary OR engine health detail & quick action
                        val usage = state.sessionUsage
                        val totalSessionTokens = usage.totalTokens
                        val hasUsage = usage.hasAnyData
                        val statusEntry = state.agentStatus

                        if (hasUsage) {
                            val totalCostUsd = usage.totalCostUsd
                            val thirdLabel = when {
                                totalCostUsd != null -> stringResource(R.string.agclio_capsule_hud_estimated_cost)
                                !usage.quotaDeltaLabel.isNullOrBlank() -> stringResource(R.string.agclio_capsule_hud_quota_change)
                                else -> stringResource(R.string.agclio_capsule_hud_total_duration)
                            }
                            val thirdValue = when {
                                totalCostUsd != null -> ai.antigem.ui.components.formatTelemetryCost(totalCostUsd, usage.costCurrency)
                                !usage.quotaDeltaLabel.isNullOrBlank() -> usage.quotaDeltaLabel.orEmpty()
                                usage.totalDurationMs > 0L -> formatHudDuration(usage.totalDurationMs)
                                else -> "--"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 13.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HudTelemetryCell(
                                    label = stringResource(R.string.agclio_capsule_hud_requests),
                                    value = if (usage.totalRequests > 0) usage.totalRequests.toString() else "--",
                                    modifier = Modifier.weight(1f),
                                )
                                HudTelemetryCell(
                                    label = stringResource(R.string.agclio_capsule_session_tokens),
                                    value = if (totalSessionTokens > 0L) formatHudTokens(totalSessionTokens) else "--",
                                    modifier = Modifier.weight(1f),
                                )
                                HudTelemetryCell(
                                    label = thirdLabel,
                                    value = thirdValue,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        } else {
                            val detailText = statusEntry?.detail?.takeIf { it.isNotBlank() }
                                ?: if (statusEntry?.isReady == true) {
                                    stringResource(R.string.agclio_capsule_hud_runtime_ready, state.agentLabel)
                                } else {
                                    statusEntry?.label ?: state.agentLabel
                                }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 13.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = detailText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                val quickAction = statusEntry?.action
                                if (quickAction != null) {
                                    val actionInteraction = remember { MutableInteractionSource() }
                                    Box(
                                        modifier = Modifier
                                            .pressScaleFeedback(actionInteraction)
                                            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                            .background(dsHighContrastFill())
                                            .clickable(
                                                interactionSource = actionInteraction,
                                                indication = LocalIndication.current,
                                                enabled = bodyInteractive,
                                                role = Role.Button,
                                            ) {
                                                dismissHud()
                                                quickAction.onClick()
                                            }
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = quickAction.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = dsOnHighContrastFill(),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2. Exclusive workbench dock (zero overlap with bottom composer)
                    val reviewAction = state.onOpenNativeReview
                    val terminalAction = state.onOpenNativeTerminals
                    val hasNativeWorkbench = reviewAction != null || terminalAction != null
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (reviewAction != null) {
                            HudWorkbenchTile(
                                label = stringResource(R.string.agclio_capsule_hud_diff),
                                icon = DsRoundedIcons.Diff,
                                enabled = bodyInteractive,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    reviewAction()
                                },
                            )
                        }
                        if (terminalAction != null) {
                            HudWorkbenchTile(
                                label = stringResource(R.string.agclio_capsule_hud_terminal),
                                icon = DsRoundedIcons.Terminal,
                                enabled = bodyInteractive,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    terminalAction()
                                },
                            )
                        }
                        if (!hasNativeWorkbench) {
                            HudWorkbenchTile(
                                label = stringResource(R.string.agclio_capsule_hud_telemetry),
                                icon = DsRoundedIcons.Context,
                                enabled = bodyInteractive,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    state.onOpenTelemetry()
                                },
                            )
                        }
                        HudWorkbenchTile(
                            label = stringResource(R.string.agent_status_ui_server_logs),
                            icon = DsRoundedIcons.Server,
                            enabled = bodyInteractive,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                dismissHud()
                                state.onOpenLocalServerOutput()
                            },
                        )
                    }

                    // 3. Subtle drag-up handle cue
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 1.dp, bottom = 1.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(32.dp)
                                .height(3.5.dp)
                                .clip(CircleShape)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                        alpha = if (isDark) 0.30f else 0.22f
                                    )
                                )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HudTelemetryCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        DsRollingText(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HudWorkbenchTile(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val isDark = isAppInDarkTheme()
    val tileBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.075f else 0.05f)
    val tileShape = RoundedCornerShape(AgclioDesign.radii.md)
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .pressScaleFeedback(interaction)
            .clip(tileShape)
            .background(tileBg)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatHudTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format("%.1fM", tokens / 1_000_000f)
    tokens >= 1_000L -> String.format("%.1fk", tokens / 1_000f)
    else -> tokens.toString()
}

private fun formatHudDuration(durationMs: Long): String {
    if (durationMs < 1_000L) return "${durationMs}ms"
    val seconds = durationMs / 1000.0
    return if (seconds < 60.0) {
        String.format("%.1fs", seconds)
    } else {
        val mins = (seconds / 60).toInt()
        val remSec = (seconds % 60).toInt()
        "${mins}m${remSec}s"
    }
}
