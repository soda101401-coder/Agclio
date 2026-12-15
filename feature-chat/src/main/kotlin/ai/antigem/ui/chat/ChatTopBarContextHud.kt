package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.agents.AgentStatusEntry
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsKeyValueRow
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal class TopBarContextHudState {
    val pull = HudPull()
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
    var onCompact: () -> Unit = {}
    var onOpenModelPicker: () -> Unit = {}
    var onOpenTelemetry: () -> Unit = {}
    var onOpenNativeReview by mutableStateOf<(() -> Unit)?>(null)
    var onOpenNativeTerminals by mutableStateOf<(() -> Unit)?>(null)
    var onOpenLocalServerOutput: () -> Unit = {}
}

private fun hudBodyAlpha(progress: Float): Float =
    ((progress - 0.24f) / 0.56f).coerceIn(0f, 1f)

@Composable
internal fun TopBarMorphingContextHudOverlay(
    state: TopBarContextHudState,
    modifier: Modifier = Modifier,
) {
    val pull = state.pull
    DisposableEffect(pull) { onDispose { pull.dispose() } }
    if (!pull.mounted) return
    val scope = rememberCoroutineScope()
    val reduced = AgclioDesign.reducedMotion
    val dark = isAppInDarkTheme()
    val dismiss = remember(pull, reduced, scope) {
        { pull.finish(scope, open = false, reduced = reduced) }
    }
    BackHandler(onBack = dismiss)

    val spacing = AgclioDesign.spacing
    val corner = AgclioDesign.radii.popover
    val elevation = AgclioDesign.elevation.modal
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier.fillMaxSize()
                .drawBehind {
                    val a = AppMotion.Sheet.scrimAlpha(pull.progress, dark)
                    if (a > 0f) drawRect(Color.Black.copy(alpha = a))
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = pull.interactive,
                    onClick = dismiss
                )
        )
        // The outer box reports its stationary destination, never the animated layer's bounds.
        Box(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = spacing.screenHorizontal, vertical = spacing.listItemGap)
                .widthIn(max = 388.dp)
                .fillMaxWidth()
                .dsReportButtonAnchor { pull.panel = it }
        ) {
            Box(
                Modifier.graphicsLayer {
                    pull.applyReveal(this, corner.toPx(), reduced)
                    shadowElevation = elevation.toPx() * pull.progress
                }.topBarPullDownContextHud(enabled = true, hudState = state, fromPanel = true)
            ) {
                DsFloatingPopover(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = spacing.lg),
                    cornerRadius = corner,
                    shadowElevation = AgclioDesign.elevation.flat,
                    backdrop = true,
                ) {
                    HudHeader(state)
                    val scroll = rememberScrollState()
                    val input = if (pull.interactive) Modifier else Modifier.clearAndSetSemantics {}
                    Column(
                        input.weight(1f, fill = false).fillMaxWidth()
                            .graphicsLayer {
                                val a = hudBodyAlpha(pull.progress)
                                alpha = a
                                translationY = if (reduced) 0f else (-6).dp.toPx() * (1f - a)
                            }
                            .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                            .padding(top = spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(spacing.md)
                    ) {
                        HudContext(state, dismiss)
                        HudActions(state, dismiss)
                    }
                    Box(
                        Modifier.align(Alignment.CenterHorizontally)
                            .padding(vertical = spacing.sm)
                            .graphicsLayer { alpha = hudBodyAlpha(pull.progress) }
                            .size(32.dp, 4.dp)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), CircleShape)
                    )
                }
            }
        }
    }
}

/** Keep the same logo, font and gap as the source capsule; glide to start rather than snap at 22%. */
@Composable
private fun HudHeader(state: TopBarContextHudState) {
    val pull = state.pull
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val gap = AgclioDesign.spacing.sm
    val inset = AgclioDesign.spacing.lg
    Row(
        Modifier.fillMaxWidth().heightIn(min = AgclioDesign.sizes.primaryPillHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap)
    ) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.graphicsLayer {
                    val remaining = 1f - pull.progress
                    val dx = ((pull.panel.width - size.width) / 2f - inset.toPx()).coerceAtLeast(0f)
                    translationX = (if (rtl) -dx else dx) * remaining
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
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
        }
        val status = state.agentStatus
        val model = state.modelId
        val mark = Modifier.widthIn(max = 132.dp).graphicsLayer { alpha = hudBodyAlpha(pull.progress) }
        if (status != null || !model.isNullOrBlank()) {
            Box(mark, contentAlignment = Alignment.CenterEnd) {
                if (status != null) DsStatusPill(status.label, dotColor = status.color)
                else DsStatusPill(model.orEmpty())
            }
        }
    }
}

@Composable
private fun HudContext(state: TopBarContextHudState, dismiss: () -> Unit) {
    val ctx = state.contextState
    val usage = state.sessionUsage
    val fraction = ctx.usageFraction?.takeIf { it.isFinite() && it in 0f..1f }
    val used = ctx.currentTokens.value
    val max = ctx.maxContextTokens.value
    val tone = when {
        ctx.isCompacting -> DsStatusTone.WARNING
        fraction != null && fraction >= 0.90f -> DsStatusTone.DANGER
        fraction != null && fraction >= 0.75f -> DsStatusTone.WARNING
        else -> DsStatusTone.NEUTRAL
    }
    val metric = when {
        ctx.isCompacting -> stringResource(R.string.agclio_context_compacting)
        used != null && max != null && fraction != null ->
            "${formatHudTokens(used.toLong())} / ${formatHudTokens(max.toLong())} · ${(fraction * 100f).toInt()}%"
        used != null -> formatHudTokens(used.toLong())
        else -> "—"
    }
    val details = stringResource(R.string.agclio_capsule_hud_telemetry)
    // The HUD reveal owns appearance; its settled state only gates actions.
    val inputEnabled = state.pull.interactive
    DsMetricBar(
        label = stringResource(R.string.agclio_capsule_action_context),
        value = metric,
        fraction = fraction,
        tone = tone,
        modifier = Modifier.clickable(enabled = inputEnabled, role = Role.Button, onClickLabel = details) {
            dismiss()
            state.onOpenTelemetry()
        }
    )
    if (usage.hasAnyData) {
        HudUsage(usage)
    } else {
        val status = state.agentStatus
        val detail = status?.detail?.takeIf { it.isNotBlank() }
            ?: if (status?.isReady == true) stringResource(R.string.agclio_capsule_hud_runtime_ready, state.agentLabel)
            else status?.label ?: state.agentLabel
        Text(detail, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        status?.action?.let { action ->
            DsButton(
                text = action.label,
                inputEnabled = inputEnabled,
                size = DsButtonSize.COMPACT,
                onClick = { dismiss(); action.onClick() }
            )
        }
    }
    val actions = buildList<DsAction> {
        add(DsAction(details, { dismiss(); state.onOpenTelemetry() }, leadingIcon = DsRoundedIcons.Context))
        if (state.canCompact) {
            add(DsAction(
                label = stringResource(if (ctx.isCompacting) R.string.agclio_context_compacting else R.string.slash_compact_label),
                onClick = { dismiss(); state.onCompact() },
                kind = DsButtonKind.PRIMARY,
                enabled = !state.compactBusy && !ctx.isCompacting,
            ))
        }
    }
    DsActionGroup(actions, size = DsButtonSize.COMPACT, inputEnabled = inputEnabled)
}

@Composable
private fun HudUsage(usage: SessionUsageSummary) {
    val cost = usage.totalCostUsd
    val thirdLabel = when {
        cost != null -> stringResource(R.string.agclio_capsule_hud_estimated_cost)
        !usage.quotaDeltaLabel.isNullOrBlank() -> stringResource(R.string.agclio_capsule_hud_quota_change)
        else -> stringResource(R.string.agclio_capsule_hud_total_duration)
    }
    val thirdValue = when {
        cost != null -> ai.antigem.ui.components.formatTelemetryCost(cost, usage.costCurrency)
        !usage.quotaDeltaLabel.isNullOrBlank() -> usage.quotaDeltaLabel.orEmpty()
        usage.totalDurationMs > 0L -> formatHudDuration(usage.totalDurationMs)
        else -> "—"
    }
    val total = usage.totalTokens
    val metrics = listOf(
        stringResource(R.string.agclio_capsule_hud_requests) to
            if (usage.totalRequests > 0) usage.totalRequests.toString() else "—",
        stringResource(R.string.agclio_capsule_session_tokens) to
            if (total > 0L) formatHudTokens(total) else "—",
        thirdLabel to thirdValue
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 292.dp * LocalDensity.current.fontScale || thirdValue.length > 12) {
            Column { metrics.forEach { (label, value) -> DsKeyValueRow(label, value) } }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                metrics.forEach { (label, value) ->
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 2,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, overflow = TextOverflow.Ellipsis)
                        DsRollingText(text = value, style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun HudActions(state: TopBarContextHudState, dismiss: () -> Unit) {
    val inputEnabled = state.pull.interactive
    val review = state.onOpenNativeReview
    val terminals = state.onOpenNativeTerminals
    if (review != null || terminals != null) {
        val actions = buildList<DsAction> {
            if (review != null) add(DsAction(stringResource(R.string.agclio_capsule_hud_diff),
                { dismiss(); review() }, leadingIcon = DsRoundedIcons.Diff))
            if (terminals != null) add(DsAction(stringResource(R.string.agclio_capsule_hud_terminal),
                { dismiss(); terminals() }, leadingIcon = DsRoundedIcons.Terminal))
        }
        DsActionGroup(actions, size = DsButtonSize.COMPACT, inputEnabled = inputEnabled)
    }
    var diagnostics by remember { mutableStateOf(false) }
    Column {
        DsDisclosureHeader(
            title = stringResource(R.string.agclio_capsule_hud_diagnostics),
            expanded = diagnostics,
            compact = true,
            minHeight = AgclioDesign.sizes.composerActionButton,
            onToggle = { if (inputEnabled) diagnostics = !diagnostics }
        )
        DsExpandableContent(diagnostics) {
            DsCompactRow(
                title = stringResource(R.string.agent_status_ui_server_logs),
                leading = { Icon(DsRoundedIcons.Server, null) },
                inputEnabled = inputEnabled,
                onClick = { dismiss(); state.onOpenLocalServerOutput() }
            )
        }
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
