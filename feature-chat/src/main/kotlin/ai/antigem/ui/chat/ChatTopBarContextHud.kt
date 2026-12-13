package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
 * it into the elevated Context HUD card.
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
 * continuously interpolates width, content-hugging height, corner radius, unified sheet scrim,
 * and grouped Agclio V1 body content 1:1 with the user's finger.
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

    var measuredExpandedHeightPx by remember { mutableIntStateOf(0) }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxCardW = (maxWidth - 32.dp).coerceIn(264.dp, 388.dp)
        val startW = state.collapsedWidthDp.coerceIn(104.dp, maxCardW)
        val widthFactor = t.toDouble().pow(0.85).toFloat()
        val cardW = lerp(startW, maxCardW, widthFactor)
        val targetExpandedH = if (measuredExpandedHeightPx > 0) {
            with(density) { measuredExpandedHeightPx.toDp() }.coerceAtLeast(168.dp)
        } else {
            212.dp
        }
        val cardH = lerp(40.dp, targetExpandedH, t) + (over * 18f).dp
        val corner = lerp(20.dp, AgclioDesign.radii.sheet, t)
        val shape = RoundedCornerShape(corner)
        val cardBase = dsElevatedFloatingSurfaceColor()
        val bodyAlpha = ((t - 0.24f) / 0.56f).coerceIn(0f, 1f)
        val bodyInteractive = bodyAlpha >= 0.55f
        val bodyShiftPx = with(density) { (-6).dp.toPx() } * (1f - bodyAlpha)
        val dragRangePx = with(density) { 170.dp.toPx() }

        // Unified ease-out scrim curve matching DsBottomSheet
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = AppMotion.Sheet.scrimAlpha(t, isDark)))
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

        // Elevated Context HUD Card (opaque elevated surface with subtle specular rim & hairline)
        val tintedCard = dsMaterialCardColor(cardBase)
        val cardFill = tintedCard.copy(alpha = tintedCard.alpha.coerceAtLeast(if (isDark) 0.95f else 0.98f))
        val borderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f)
        val insetGroupBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.055f else 0.04f)
        val insetGroupShape = RoundedCornerShape(AgclioDesign.radii.lg)

        Box(
            modifier = Modifier
                .statusBarsPadding()
                .padding(top = 10.dp)
                .width(cardW)
                .height(cardH)
                .shadow(elevation = if (isDark) 12.dp else 14.dp, shape = shape, clip = false)
                .clip(shape)
                .background(cardFill, shape)
                .dsSubtleSpecularHighlight(shape, enabled = true)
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
                            Box(
                                modifier = Modifier
                                    .padding(start = 8.dp, end = 6.dp)
                                    .graphicsLayer { alpha = bodyAlpha }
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
                        if (t > 0.45f) {
                            val collapseInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .graphicsLayer { alpha = bodyAlpha }
                                    .size(28.dp)
                                    .pressScaleFeedback(collapseInteraction)
                                    .clip(CircleShape)
                                    .background(dsSoftSelectedFill())
                                    .clickable(
                                        interactionSource = collapseInteraction,
                                        indication = LocalIndication.current,
                                        enabled = bodyInteractive,
                                        role = Role.Button,
                                        onClick = dismissHud,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Up,
                                    contentDescription = stringResource(R.string.agent_tool_call_card_collapse),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }

                // Smoothly revealed grouped Context HUD body
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = bodyAlpha
                            translationY = bodyShiftPx
                        }
                        .padding(top = 6.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 1. Unified inset info group: Context meter + Active workspace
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
                            "${formatHudTokens(used)} / ${formatHudTokens(max)} · ${(fraction * 100f).toInt()}%"
                        used != null -> formatHudTokens(used)
                        else -> "0%"
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(insetGroupShape)
                            .background(insetGroupBg),
                    ) {
                        // Context window section
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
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
                                                enabled = bodyInteractive && !ctx.isCompacting,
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
                                }
                            }
                            DsProgress(
                                progress = (fraction ?: 0f).coerceIn(0f, 1f),
                                tone = progressTone,
                                trackHeight = 4.dp,
                            )
                        }

                        DsHairlineDivider(modifier = Modifier.padding(horizontal = 13.dp))

                        // Active workspace row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 13.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            DsRollingText(
                                text = state.projectName,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp),
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // 2. Primary + Secondary pill action pair
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HudActionPill(
                            label = stringResource(R.string.agclio_capsule_action_model),
                            icon = DsRoundedIcons.Model,
                            primary = true,
                            enabled = bodyInteractive,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                dismissHud()
                                state.onOpenModelPicker()
                            },
                        )
                        HudActionPill(
                            label = stringResource(R.string.agclio_context_long_press),
                            icon = DsRoundedIcons.Context,
                            primary = false,
                            enabled = bodyInteractive,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                dismissHud()
                                state.onOpenTelemetry()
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
private fun HudActionPill(
    label: String,
    icon: ImageVector,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val bg = if (primary) dsHighContrastFill() else dsSoftSelectedFill()
    val fg = if (primary) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurface
    val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val chipInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .height(40.dp)
            .pressScaleFeedback(chipInteraction)
            .clip(pillShape)
            .background(bg)
            .clickable(
                interactionSource = chipInteraction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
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
