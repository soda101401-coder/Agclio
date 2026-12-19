package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.LocalServerManager
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.data.preferences.AppBuildConfig
import androidx.compose.runtime.collectAsState
import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexSessionMcpServer
import ai.antigem.data.agent.codex.CodexSessionMcpStatus
import ai.antigem.data.agent.codex.readSessionMcpStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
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
import ai.antigem.ui.designsystem.DsKeyValueRow
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import ai.antigem.ui.designsystem.DsHairlineDivider

internal class TopBarContextHudState {
    val pull = HudPull()
    var conversation by mutableStateOf<Conversation?>(null)
    var codexBackend by mutableStateOf<CodexChatBackend?>(null)
    var agentLabel by mutableStateOf("")
    var activeAgent by mutableStateOf(AgentKind.AGY)
    var activeAcpBrand by mutableStateOf<ChatAcpBrand?>(null)
    var isPaseoChat by mutableStateOf(false)
    var paseoProvider by mutableStateOf<String?>(null)
    var modelId by mutableStateOf<String?>(null)
    var projectName by mutableStateOf("")
    var contextState by mutableStateOf(ContextWindowState.EMPTY)
    var sessionUsage by mutableStateOf(SessionUsageSummary.EMPTY)
    var agentStatus by mutableStateOf<AgentStatusEntry?>(null)
    var liveRunSnapshot by mutableStateOf<AgentRunSnapshot?>(null)
    var canCompact by mutableStateOf(false)
    var compactBusy by mutableStateOf(false)
    var onCompact: () -> Unit = {}
    var onOpenModelPicker: () -> Unit = {}
    var onOpenTelemetry: () -> Unit = {}
    var onOpenMcp by mutableStateOf<(() -> Unit)?>(null)
    var onOpenNativeReview by mutableStateOf<(() -> Unit)?>(null)
    var onOpenNativeTerminals by mutableStateOf<(() -> Unit)?>(null)
    var onOpenLocalServerOutput: () -> Unit = {}
}

private fun hudBodyAlpha(progress: Float): Float =
    ((progress - 0.16f) / 0.50f).coerceIn(0f, 1f)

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
    val duoShader = rememberDuoFoldShader()
    val dismiss = remember(pull, reduced, scope) {
        { pull.finish(scope, open = false, reduced = reduced) }
    }
    BackHandler(onBack = dismiss)

    val spacing = AgclioDesign.spacing
    val corner = AgclioDesign.radii.popover
    val elevation = AgclioDesign.elevation.modal
    val base = dsElevatedFloatingSurfaceColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val surfaceColor = if (fixedDark) {
        base.copy(alpha = 1f)
    } else {
        val minReadableAlpha = if (dark) 0.93f else 0.97f
        val tinted = dsMaterialCardColor(base)
        tinted.copy(alpha = tinted.alpha.coerceAtLeast(minReadableAlpha))
    }
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(
        alpha = if (dark) 0.28f else 0.36f
    )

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
            Column(
                Modifier.fillMaxWidth()
                    .topBarPullDownContextHud(enabled = true, hudState = state, fromPanel = true)
            ) {
                // 1. Anchored Top Header Half: morphs from top-bar capsule -> full HUD header
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            pull.applyHeaderMorph(this, corner.toPx(), reduced)
                            shadowElevation = elevation.toPx() * 0.45f * pull.progress
                        },
                    shape = RoundedCornerShape(topStart = corner, topEnd = corner),
                    color = surfaceColor,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    border = BorderStroke(0.5.dp, borderColor),
                ) {
                    Box(Modifier.padding(horizontal = spacing.lg)) {
                        HudHeader(state)
                    }
                }

                // 2. Lower 3D Hinged Half: iPhone Duo fold (3D rotationX + single-pass AGSL progressive blur & glass shadow)
                val scroll = rememberScrollState()
                val input = if (pull.interactive) Modifier else Modifier.clearAndSetSemantics {}
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .graphicsLayer {
                            pull.applyDuoFoldLower(
                                layer = this,
                                endRadius = corner.toPx(),
                                reduced = reduced,
                                isDark = dark,
                                shader = duoShader,
                            )
                            shadowElevation = elevation.toPx() * pull.progress
                        },
                    shape = RoundedCornerShape(bottomStart = corner, bottomEnd = corner),
                    color = surfaceColor,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    border = BorderStroke(0.5.dp, borderColor),
                ) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = spacing.lg)) {
                        DsHairlineDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.30f),
                        )
                        Column(
                            input.weight(1f, fill = false).fillMaxWidth()
                                .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.md)
                        ) {
                            HudContext(state, dismiss)
                            if (state.onOpenMcp != null || state.conversation.hasCodexMcpSessionSummary()) {
                                DsHairlineDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
                                )
                                HudMcpSection(state, dismiss)
                            }
                            HudActions(state, dismiss)
                        }
                        Box(
                            Modifier.align(Alignment.CenterHorizontally)
                                .padding(vertical = spacing.sm)
                                .graphicsLayer { alpha = hudBodyAlpha(pull.progress) }
                                .size(32.dp, 4.dp)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled),
                                    CircleShape
                                )
                        )
                    }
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
                    val headerProgress = (pull.progress * 2.15f).coerceIn(0f, 1f)
                    val remaining = 1f - headerProgress
                    val dx = ((pull.panel.width - size.width) / 2f - inset.toPx()).coerceAtLeast(0f)
                    translationX = (if (rtl) -dx else dx) * remaining
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                val customAcp = state.activeAcpBrand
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
        val openElsewhere = state.liveRunSnapshot?.openElsewhere == true
        val mark = Modifier.widthIn(max = 148.dp).graphicsLayer { alpha = hudBodyAlpha(pull.progress) }
        if (openElsewhere || status != null || !model.isNullOrBlank()) {
            Box(mark, contentAlignment = Alignment.CenterEnd) {
                when {
                    openElsewhere -> DsStatusPill("其他客户端已打开", dotColor = AppColors.warning)
                    status != null -> DsStatusPill(status.label, dotColor = status.color)
                    else -> DsStatusPill(model.orEmpty())
                }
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
    val creditsSummary = state.liveRunSnapshot?.consumedCreditsSummary?.trim()?.takeIf { it.isNotBlank() }
    val effectiveUsage = if (usage.quotaDeltaLabel.isNullOrBlank() && creditsSummary != null) {
        usage.copy(quotaDeltaLabel = creditsSummary)
    } else {
        usage
    }
    if (effectiveUsage.hasAnyData) {
        HudUsage(effectiveUsage)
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

/**
 * Independent Session MCP runtime status module.
 * Collapsed to a compact 1-line summary by default so vertical pull-down tracking stays light;
 * tapping expands server-level runtime statuses in-place.
 */
@Composable
private fun HudMcpSection(state: TopBarContextHudState, dismiss: () -> Unit) {
    val inputEnabled = state.pull.interactive
    val conv = state.conversation
    val backend = state.codexBackend
    val hasLiveCodex = conv.hasCodexMcpSessionSummary() && backend != null
    val threadId = if (hasLiveCodex) conv?.id else null
    val openMcp = state.onOpenMcp

    var refreshSeq by remember(threadId) { mutableIntStateOf(0) }
    var loading by remember(threadId) { mutableStateOf(hasLiveCodex) }
    var snapshot by remember(threadId) { mutableStateOf<CodexSessionMcpStatus?>(null) }
    var expanded by remember(threadId) { mutableStateOf(false) }

    LaunchedEffect(threadId, state.pull.mounted, refreshSeq) {
        if (threadId == null || backend == null) {
            loading = false
            snapshot = null
            return@LaunchedEffect
        }
        loading = true
        snapshot = backend.readSessionMcpStatus(threadId)
        loading = false
    }

    val cardBg = MaterialTheme.colorScheme.surfaceVariant.copy(
        alpha = if (isAppInDarkTheme()) 0.32f else 0.45f
    )
    val cardBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = cardBg,
        border = BorderStroke(0.5.dp, cardBorder),
    ) {
        Column(Modifier.fillMaxWidth()) {
            // Compact 1-line header (tap toggles expansion when live session status is supported, otherwise opens MCP settings)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = inputEnabled, role = Role.Button) {
                        if (hasLiveCodex) {
                            expanded = !expanded
                        } else if (openMcp != null) {
                            dismiss()
                            openMcp()
                        }
                    }
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Mcp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = stringResource(R.string.chat_mcp_session_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        !hasLiveCodex -> stringResource(R.string.chat_mcp_session_open_settings_hint)
                        loading -> stringResource(R.string.chat_mcp_session_loading)
                        snapshot == null -> stringResource(R.string.chat_mcp_session_unreported_short)
                        snapshot!!.servers.isEmpty() -> stringResource(R.string.chat_mcp_session_empty_detail)
                        else -> {
                            val totalTools = snapshot!!.servers.sumOf { it.toolCount ?: 0 }
                            val names = snapshot!!.servers
                                .filter { it.runtimeStatus == "connected" }
                                .ifEmpty { snapshot!!.servers }
                                .take(2)
                                .joinToString("、") { it.name }
                            if (totalTools > 0) {
                                "${stringResource(R.string.chat_mcp_session_tools_count, totalTools)} · $names"
                            } else {
                                names
                            }
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (hasLiveCodex) {
                    val snap = snapshot
                    val pillLabel: String
                    val pillDot: Color
                    when {
                        loading -> {
                            pillLabel = "…"
                            pillDot = MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        snap == null -> {
                            pillLabel = stringResource(R.string.chat_mcp_session_unreported_short)
                            pillDot = MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        snap.failed > 0 -> {
                            pillLabel = stringResource(R.string.chat_mcp_session_mixed_badge, snap.connected, snap.failed)
                            pillDot = AppColors.danger
                        }
                        snap.connected > 0 -> {
                            pillLabel = stringResource(R.string.chat_mcp_session_connected_badge, snap.connected)
                            pillDot = AppColors.success
                        }
                        else -> {
                            pillLabel = stringResource(R.string.chat_mcp_session_empty_badge)
                            pillDot = MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    }
                    DsStatusPill(label = pillLabel, dotColor = pillDot)
                }

                if (openMcp != null) {
                    Text(
                        text = stringResource(R.string.chat_mcp_session_manage_short),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(enabled = inputEnabled, role = Role.Button) {
                                dismiss()
                                openMcp()
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }

            if (hasLiveCodex) {
                DsExpandableContent(expanded) {
                    Column(Modifier.fillMaxWidth()) {
                        DsHairlineDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                        )
                        val snap = snapshot
                        when {
                            loading -> {
                                Text(
                                    text = stringResource(R.string.chat_mcp_session_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(AgclioDesign.spacing.md),
                                )
                            }
                            snap == null -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                                ) {
                                    Text(
                                        text = stringResource(R.string.chat_mcp_session_unreported),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    DsButton(
                                        text = stringResource(R.string.chat_mcp_session_refresh),
                                        inputEnabled = inputEnabled,
                                        size = DsButtonSize.COMPACT,
                                        onClick = { refreshSeq++ },
                                    )
                                }
                            }
                            snap.servers.isEmpty() -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                                ) {
                                    Text(
                                        text = stringResource(R.string.chat_mcp_session_empty_detail),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    DsButton(
                                        text = stringResource(R.string.chat_mcp_session_refresh),
                                        inputEnabled = inputEnabled,
                                        size = DsButtonSize.COMPACT,
                                        onClick = { refreshSeq++ },
                                    )
                                }
                            }
                            else -> {
                                snap.servers.forEachIndexed { idx, server ->
                                    HudMcpServerRow(server, AppColors.success)
                                    if (idx < snap.servers.lastIndex) {
                                        DsHairlineDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.18f),
                                            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = AgclioDesign.spacing.md, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    DsButton(
                                        text = stringResource(R.string.chat_mcp_session_refresh),
                                        inputEnabled = inputEnabled,
                                        size = DsButtonSize.COMPACT,
                                        leadingIcon = DsRoundedIcons.Refresh,
                                        onClick = { refreshSeq++ },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HudMcpServerRow(server: CodexSessionMcpServer, okColor: Color) {
    val (dotColor, statusText, statusColor) = when (server.runtimeStatus) {
        "connected" -> Triple(
            okColor,
            server.toolCount?.takeIf { it > 0 }?.let { stringResource(R.string.chat_mcp_session_tools_count, it) }
                ?: stringResource(R.string.chat_mcp_session_status_connected),
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        "failed" -> Triple(
            MaterialTheme.colorScheme.error,
            stringResource(R.string.chat_mcp_session_status_failed),
            MaterialTheme.colorScheme.error,
        )
        "disabled" -> Triple(
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
            stringResource(R.string.chat_mcp_session_status_disabled),
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        else -> Triple(
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
            stringResource(R.string.chat_mcp_session_status_unreported),
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(dotColor, CircleShape)
        )
        Text(
            text = server.name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall,
            color = statusColor,
            maxLines = 1,
        )
    }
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
        cost != null -> {
            val prefix = if (usage.source == ai.antigem.domain.model.MetricSource.ESTIMATED) "≈" else ""
            prefix + ai.antigem.ui.components.formatTelemetryCost(cost, usage.costCurrency)
        }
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
    val hasPrimaryActions = review != null || terminals != null
    val localServerStatus by LocalServerManager.status.collectAsState()
    val phase = state.liveRunSnapshot?.phase
    val showServerLogs = AppBuildConfig.isDebug || state.agentStatus?.color == AppColors.danger ||
        phase == AgentRunPhase.FAILED || phase == AgentRunPhase.INTERRUPTED ||
        localServerStatus is LocalServerStatus.Error
    if (!hasPrimaryActions && !showServerLogs) return
    DsHairlineDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f))
    if (hasPrimaryActions) {
        val actions = buildList<DsAction> {
            if (review != null) {
                val baseDiff = stringResource(R.string.agclio_capsule_hud_diff)
                val liveDiffCount = state.liveRunSnapshot?.liveDiffFileCount ?: 0
                val diffLabel = if (liveDiffCount > 0) "$baseDiff ($liveDiffCount)" else baseDiff
                add(DsAction(diffLabel, { dismiss(); review() }, leadingIcon = DsRoundedIcons.Diff))
            }
            if (terminals != null) add(DsAction(stringResource(R.string.agclio_capsule_hud_terminal),
                { dismiss(); terminals() }, leadingIcon = DsRoundedIcons.Terminal))
        }
        DsActionGroup(actions, size = DsButtonSize.COMPACT, inputEnabled = inputEnabled)
    }
    if (showServerLogs) {
        if (hasPrimaryActions) {
            DsHairlineDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.22f))
        }
        DsCompactRow(
            title = stringResource(R.string.agent_status_ui_server_logs),
            leading = { Icon(DsRoundedIcons.Server, null) },
            inputEnabled = inputEnabled,
            onClick = { dismiss(); state.onOpenLocalServerOutput() }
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
