package ai.antigem.ui.chat

import androidx.compose.foundation.LocalIndication
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.pow

/**
 * Shared state driving the 1:1 continuous finger-morphing top-bar capsule <-> Context HUD card.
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
    var canCompact by mutableStateOf(false)
    var collapsedWidthDp by mutableStateOf(128.dp)
    var onCompact: () -> Unit = {}
    var onOpenModelPicker: () -> Unit = {}
    var onOpenTelemetry: () -> Unit = {}
}

/**
 * 1:1 finger-tracking downward drag on the center top-bar capsule/title that continuously morphs
 * it into the frosted-glass Context HUD card (matching the interactive HTML preview).
 * Coexists cleanly with horizontal swipe and tap/long-press gestures on the capsule.
 */
internal fun Modifier.topBarPullDownContextHud(
    enabled: Boolean,
    hudState: TopBarContextHudState?,
    onDragStarted: () -> Unit = {},
): Modifier = composed {
    if (!enabled || hudState == null) return@composed this
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AgclioDesign.reducedMotion
    val scope = rememberCoroutineScope()
    val dragRangePx = with(density) { 170.dp.toPx() }
    val latestOnStart by rememberUpdatedState(onDragStarted)
    pointerInput(enabled, hudState, dragRangePx, reducedMotion) {
        var startP = 0f
        var accumulatedY = 0f
        var lastDeltaY = 0f
        var armed = false
        detectVerticalDragGestures(
            onDragStart = {
                startP = hudState.progress.value
                accumulatedY = 0f
                lastDeltaY = 0f
                armed = startP > 0.36f
                scope.launch(start = CoroutineStart.UNDISPATCHED) { hudState.progress.stop() }
                latestOnStart()
            },
            onDragCancel = {
                val p = hudState.progress.value
                val target = if (p > 0.36f) 1f else 0f
                scope.launch {
                    hudState.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                }
            },
            onDragEnd = {
                val p = hudState.progress.value
                val target = when {
                    lastDeltaY > 10f && p > 0.14f -> 1f
                    lastDeltaY < -10f && p < 0.86f -> 0f
                    p > 0.36f -> 1f
                    else -> 0f
                }
                scope.launch {
                    hudState.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                }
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
    }
}

/**
 * Full-screen overlay hosted inside ChatScreenScaffold's DsMaterialHost so the morphing capsule
 * continuously interpolates width, height, radius, real Haze glass blur, and body content 1:1
 * with the user's finger.
 */
@Composable
internal fun TopBarMorphingContextHudOverlay(
    state: TopBarContextHudState,
    modifier: Modifier = Modifier,
) {
    val p = state.progress.value
    if (p <= 0.004f) return
    val t = p.coerceIn(0f, 1f)
    val over = (p - 1f).coerceAtLeast(0f)
    val scope = rememberCoroutineScope()
    val reducedMotion = AgclioDesign.reducedMotion
    val density = LocalDensity.current
    val isDark = isAppInDarkTheme()
    val dismissHud: () -> Unit = {
        scope.launch {
            state.progress.animateTo(0f, AppMotion.Springs.snappy(reducedMotion))
        }
    }
    BackHandler(enabled = t > 0.35f) { dismissHud() }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxCardW = (maxWidth - 32.dp).coerceIn(256.dp, 384.dp)
        val startW = state.collapsedWidthDp.coerceIn(104.dp, maxCardW)
        val widthFactor = t.toDouble().pow(0.85).toFloat()
        val cardW = lerp(startW, maxCardW, widthFactor)
        val cardH = lerp(40.dp, 236.dp, t) + (over * 22f).dp
        val corner = lerp(20.dp, 26.dp, t)
        val shape = RoundedCornerShape(corner)
        val cardBase = dsElevatedFloatingSurfaceColor()
        val hasGlass = dsMaterialHasBackdrop()
        val bodyAlpha = ((t - 0.28f) / 0.54f).coerceIn(0f, 1f)
        val bodyShiftPx = with(density) { (-8).dp.toPx() } * (1f - bodyAlpha)
        val dragRangePx = with(density) { 170.dp.toPx() }

        // Dim scrim behind the morphing HUD card
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = t * (if (isDark) 0.48f else 0.28f)))
                .then(
                    if (t > 0.35f) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = dismissHud,
                        )
                    } else Modifier
                )
        )

        // Morphing frosted-glass Capsule <-> Context HUD Card
        val cardFill = dsMaterialCardColor(cardBase)
        val borderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.14f else 0.09f)
        val innerTileBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.055f else 0.045f)
        val innerTileBorder = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.06f)

        Box(
            modifier = Modifier
                .statusBarsPadding()
                .padding(top = 10.dp)
                .width(cardW)
                .height(cardH)
                .shadow(elevation = if (isDark) 10.dp else 12.dp, shape = shape, clip = false)
                .clip(shape)
                .then(
                    if (hasGlass) Modifier.dsMaterialBackdrop(shape, cardBase)
                    else Modifier.background(cardFill, shape).dsSubtleSpecularHighlight(shape)
                )
                .border(AgclioDesign.borders.hairline, borderColor, shape)
                .pointerInput(state, dragRangePx, reducedMotion) {
                    var startP = 1f
                    var accumulatedY = 0f
                    var lastDeltaY = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            startP = state.progress.value
                            accumulatedY = 0f
                            lastDeltaY = 0f
                            scope.launch(start = CoroutineStart.UNDISPATCHED) { state.progress.stop() }
                        },
                        onDragCancel = {
                            val target = if (state.progress.value > 0.45f) 1f else 0f
                            scope.launch {
                                state.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                            }
                        },
                        onDragEnd = {
                            val curP = state.progress.value
                            val target = when {
                                lastDeltaY < -10f && curP < 0.88f -> 0f
                                lastDeltaY > 10f && curP > 0.25f -> 1f
                                curP > 0.45f -> 1f
                                else -> 0f
                            }
                            scope.launch {
                                state.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                            }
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
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
            ) {
                // Anchored 40dp capsule header row matching the resting pill pixel-for-pixel
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (t < 0.22f) Arrangement.Center else Arrangement.Start,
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
                    if (t >= 0.22f) {
                        Spacer(Modifier.weight(1f))
                        if (!state.modelId.isNullOrBlank()) {
                            Text(
                                text = state.modelId.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .graphicsLayer { alpha = bodyAlpha },
                            )
                        }
                        if (t > 0.55f) {
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_collapse),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .graphicsLayer { alpha = bodyAlpha }
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable(onClick = dismissHud)
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                }

                // Smoothly revealed Context HUD body
                if (bodyAlpha > 0.01f) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer {
                                alpha = bodyAlpha
                                translationY = bodyShiftPx
                            }
                            .padding(top = 4.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        // 1. Context window meter tile with inline Compact action
                        val ctx = state.contextState
                        val fraction = ctx.usageFraction
                        val used = ctx.currentTokens.value
                        val max = ctx.maxContextTokens.value
                        val barColor = when {
                            ctx.isCompacting -> AppColors.warning
                            fraction != null && fraction >= 0.90f -> AppColors.danger
                            fraction != null && fraction >= 0.75f -> AppColors.warning
                            else -> MaterialTheme.colorScheme.primary
                        }
                        val summaryText = when {
                            ctx.isCompacting -> stringResource(R.string.agclio_context_compacting)
                            used != null && max != null && fraction != null ->
                                "${formatHudTokens(used)} / ${formatHudTokens(max)} · ${(fraction * 100f).toInt()}%"
                            used != null -> formatHudTokens(used)
                            else -> null
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(innerTileBg)
                                .border(AgclioDesign.borders.hairline, innerTileBorder, RoundedCornerShape(16.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.agclio_capsule_action_context),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (summaryText != null) {
                                        DsRollingText(
                                            text = summaryText,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (ctx.isCompacting) AppColors.warning else MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                                if (state.canCompact) {
                                    val compactInteraction = remember { MutableInteractionSource() }
                                    Box(
                                        modifier = Modifier
                                            .pressScaleFeedback(compactInteraction)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                                            .clickable(
                                                interactionSource = compactInteraction,
                                                indication = LocalIndication.current,
                                                enabled = !ctx.isCompacting
                                            ) {
                                                dismissHud()
                                                state.onCompact()
                                            }
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = stringResource(if (ctx.isCompacting) R.string.agclio_context_compacting else R.string.slash_compact_label),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                            if (fraction != null) {
                                val animatedFraction by animateFloatAsState(
                                    targetValue = fraction.coerceIn(0f, 1f),
                                    animationSpec = AppMotion.Springs.snappy(reducedMotion),
                                    label = "context_hud_bar_fraction",
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(animatedFraction.coerceIn(0f, 1f))
                                            .height(5.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(barColor)
                                    )
                                }
                            }
                        }

                        // 2. Active workspace strip
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(innerTileBg)
                                .border(AgclioDesign.borders.hairline, innerTileBorder, RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                            DsRollingText(
                                text = state.projectName,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        // 3. Quick action chips
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HudQuickChip(
                                label = stringResource(R.string.agclio_capsule_action_model),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    state.onOpenModelPicker()
                                },
                            )
                            HudQuickChip(
                                label = stringResource(R.string.agclio_context_long_press),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    state.onOpenTelemetry()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HudQuickChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val isDark = isAppInDarkTheme()
    val bg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.06f)
    val fg = MaterialTheme.colorScheme.onSurface
    val chipInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .height(34.dp)
            .pressScaleFeedback(chipInteraction)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(
                interactionSource = chipInteraction,
                indication = LocalIndication.current,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = if (enabled) fg else fg.copy(alpha = 0.45f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatHudTokens(tokens: Int): String = when {
    tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000f)
    tokens >= 1_000 -> String.format("%.1fk", tokens / 1_000f)
    else -> tokens.toString()
}
