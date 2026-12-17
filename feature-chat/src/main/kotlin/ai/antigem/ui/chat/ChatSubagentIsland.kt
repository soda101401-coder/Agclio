@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.AppColors
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.PlanProgressCard
import ai.antigem.ui.components.SubagentActivityCard
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

internal enum class SubagentIslandPhase { IDLE, RUNNING, WAITING, DONE }

internal fun resolveSubagentIslandPhase(
    subagents: List<StructuredBlock.SubagentActivity>
): SubagentIslandPhase {
    if (subagents.isEmpty()) return SubagentIslandPhase.IDLE
    if (subagents.any { it.status == ExecutionState.WAITING_APPROVAL || it.status == ExecutionState.WAITING_INPUT }) {
        return SubagentIslandPhase.WAITING
    }
    if (subagents.any { it.status.isActive }) {
        return SubagentIslandPhase.RUNNING
    }
    return SubagentIslandPhase.DONE
}

private fun formatElapsedSeconds(totalSeconds: Long): String {
    val safe = totalSeconds.coerceAtLeast(0L)
    val mins = safe / 60L
    val secs = safe % 60L
    return "%d:%02d".format(mins, secs)
}

@Composable
private fun MiniWaveformBars(
    color: Color,
    modifier: Modifier = Modifier
) {
    val phase = AppMotion.repeatingPhase(
        active = true,
        durationMs = AppMotion.Durations.SUBAGENT_WAVE_CYCLE,
        label = "island_waveform"
    )
    Canvas(modifier.size(width = 10.dp, height = 12.dp)) {
        val progress = phase?.value
        val width = 2.dp.toPx()
        val gap = 2.dp.toPx()
        for (index in 0..2) {
            val amplitude = progress?.let { 1f - kotlin.math.abs(((it + index / 3f) % 1f) * 2f - 1f) }
            val height = if (amplitude != null) (4f + 8f * amplitude).dp.toPx()
                else (when (index) { 0 -> 6; 1 -> 11; else -> 8 }).dp.toPx()
            drawRoundRect(
                color = color,
                topLeft = Offset(index * (width + gap), (size.height - height) / 2),
                size = Size(width, height),
                cornerRadius = CornerRadius(width / 2)
            )
        }
    }
}

/**
 * Scheme 1: Minimalist Prism-glass Dynamic Island pill replacing the center capsule when
 * subagents are running, waiting for approval, or just completed (auto-collapses after 2s).
 * Built on [DsTopBarCapsuleSurface] + [dsCollapseRebound] + [AppMotion.Springs.snappy] so
 * material, elevation, press scale, and morphing stay 100% synced with the rest of Agclio.
 */
@Composable
internal fun ChatTopBarSubagentIsland(
    agentLabel: String,
    projectName: String,
    subagents: List<StructuredBlock.SubagentActivity>,
    topControlBase: Color,
    topControlFill: Color,
    topControlBorder: BorderStroke,
    topControlShadow: Dp = 0.dp,
    onOpenChild: ((String) -> Unit)? = null,
    onExpandedChange: (Boolean) -> Unit = {},
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val phase = resolveSubagentIslandPhase(subagents)
    var expanded by remember { mutableStateOf(false) }
    val startMs = remember(subagents) {
        subagents.asSequence().map { it.timestampMs }.filter { it > 0L }.minOrNull()
            ?: System.currentTimeMillis()
    }
    var nowMs by remember(startMs, phase) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startMs, phase) {
        if (phase == SubagentIslandPhase.RUNNING || phase == SubagentIslandPhase.WAITING) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    val elapsedSec = remember(subagents, startMs, nowMs, phase) {
        val reportedMaxMs = subagents.mapNotNull { it.durationMs }.maxOrNull() ?: 0L
        val liveMs = if (phase == SubagentIslandPhase.RUNNING || phase == SubagentIslandPhase.WAITING) {
            (nowMs - startMs).coerceAtLeast(0L)
        } else {
            reportedMaxMs.takeIf { it > 0L } ?: (nowMs - startMs).coerceAtLeast(0L)
        }
        liveMs / 1000L
    }

    val activeCount = subagents.count { it.status.isActive }
    val waitingCount = subagents.count {
        it.status == ExecutionState.WAITING_APPROVAL || it.status == ExecutionState.WAITING_INPUT
    }
    val scheme = MaterialTheme.colorScheme
    val targetAccentColor = when (phase) {
        SubagentIslandPhase.WAITING -> AppColors.warning
        SubagentIslandPhase.DONE -> AppColors.success
        else -> scheme.primary
    }
    val accentColor by animateColorAsState(
        targetValue = targetAccentColor,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.NORMAL, reducedMotion),
        label = "island_accent_color"
    )
    val waitingPulse = AppMotion.statusPulseAlpha(active = phase == SubagentIslandPhase.WAITING)
    val animatedBorder = if (phase == SubagentIslandPhase.WAITING) {
        BorderStroke(1.dp, accentColor.copy(alpha = 0.45f))
    } else {
        topControlBorder
    }
    val glass = dsMaterialHasBackdrop()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    Box(contentAlignment = Alignment.Center) {
        DsTopBarCapsuleSurface(
            color = topControlFill,
            border = animatedBorder,
            shadowElevation = topControlShadow,
            backdropBase = topControlBase,
            modifier = Modifier
                .dsCollapseRebound(expanded = expanded)
                .then(if (!glass) Modifier.pressScaleFeedback(pressed = pressed) else Modifier)
                .animateContentSize(animationSpec = AppMotion.Springs.snappy(reducedMotion))
        ) {
            AnimatedContent(
                targetState = phase,
                transitionSpec = {
                    (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                        slideInVertically(AppMotion.Springs.snappy(reducedMotion)) { it / 4 }) togetherWith
                        (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                            slideOutVertically(AppMotion.Springs.snappy(reducedMotion)) { -it / 4 }) using
                        SizeTransform(clip = false) { _, _ -> AppMotion.Springs.snappy(reducedMotion) }
                },
                contentAlignment = Alignment.Center,
                label = "island_phase_content"
            ) { currentPhase ->
                Row(
                    modifier = Modifier
                        .height(38.dp)
                        .clip(CircleShape)
                        .clickable(interactionSource = interaction, indication = null) {
                            expanded = !expanded
                            if (expanded) onExpandedChange(true)
                        }
                        .padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    when (currentPhase) {
                        SubagentIslandPhase.RUNNING -> {
                            DsActivityIndicator(
                                color = scheme.primary,
                                diameter = 14.dp,
                                delayMillis = 0
                            )
                            Text(
                                text = (activeCount.coerceAtLeast(1)).toString(),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface,
                                maxLines = 1
                            )
                            MiniWaveformBars(color = scheme.onSurfaceVariant.copy(alpha = 0.8f))
                            Text(
                                text = formatElapsedSeconds(elapsedSec),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        SubagentIslandPhase.WAITING -> {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .graphicsLayer { alpha = waitingPulse?.value ?: 1f }
                                    .clip(CircleShape)
                                    .background(accentColor)
                            )
                            Text(
                                text = stringResource(R.string.agclio_status_waiting_count, waitingCount.coerceAtLeast(1)),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = accentColor,
                                maxLines = 1
                            )
                        }
                        SubagentIslandPhase.DONE -> {
                            Icon(
                                imageVector = DsRoundedIcons.Check,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.agclio_subagent_done),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                                maxLines = 1
                            )
                            Text(
                                text = formatElapsedSeconds(elapsedSec),
                                fontSize = 12.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        SubagentIslandPhase.IDLE -> {
                            Text(
                                text = agentLabel,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            belowAnchor = true,
            maxMenuWidth = 356.dp,
            scrollContent = false,
            onClosed = { onExpandedChange(false) }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (phase == SubagentIslandPhase.WAITING) {
                                stringResource(R.string.agclio_subagent_waiting_title)
                            } else {
                                stringResource(R.string.agclio_subagent_sheet_title)
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface
                        )
                        Text(
                            text = listOfNotNull(
                                agentLabel.takeIf { it.isNotBlank() },
                                projectName.takeIf { it.isNotBlank() },
                                stringResource(R.string.agclio_subagent_count_fmt, subagents.size)
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = formatElapsedSeconds(elapsedSec),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (phase == SubagentIslandPhase.WAITING) accentColor else scheme.onSurfaceVariant
                    )
                }
                DsHairlineDivider()
                subagents.forEach { block ->
                    SubagentActivityCard(
                        block = block,
                        onOpenChild = onOpenChild?.let { open ->
                            { childId ->
                                expanded = false
                                open(childId)
                            }
                        }
                    )
                }
            }
        }
    }
}

private enum class AttachedStatusTab { PLAN, AGENTS }
private enum class AttachedStatusBadge { WAITING, RUNNING, DONE }

/**
 * Scheme 2: Seamless attached expandable header rendered inside the top of the composer’s
 * rounded surface for active Plan and/or deduplicated Subagents. Uses [DsExpandableContent]
 * both for overall appearance/disappearance and for body expand/collapse.
 */
@Composable
internal fun ChatComposerAttachedStatusCard(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
) {
    val hasContent = latestPlan != null || subagents.isNotEmpty()
    val reducedMotion = AgclioDesign.reducedMotion
    var expanded by remember(convId) { mutableStateOf(false) }
    LaunchedEffect(hasContent) {
        if (!hasContent) expanded = false
    }

    DsExpandableContent(expanded = hasContent) {
        val hasBoth = latestPlan != null && subagents.isNotEmpty()
        val defaultTab = remember(latestPlan != null, subagents.isNotEmpty()) {
            when {
                subagents.any { it.status == ExecutionState.WAITING_APPROVAL || it.status == ExecutionState.WAITING_INPUT } -> AttachedStatusTab.AGENTS
                subagents.any { it.status.isActive } -> AttachedStatusTab.AGENTS
                latestPlan != null -> AttachedStatusTab.PLAN
                else -> AttachedStatusTab.AGENTS
            }
        }
        var selectedTab by remember(convId, defaultTab) { mutableStateOf(defaultTab) }
        val chevronRotation by animateFloatAsState(
            targetValue = if (expanded) 180f else 0f,
            animationSpec = AppMotion.Springs.snappy(reducedMotion),
            label = "attached_status_chevron"
        )
        val scheme = MaterialTheme.colorScheme
        val waitingCount = subagents.count {
            it.status == ExecutionState.WAITING_APPROVAL || it.status == ExecutionState.WAITING_INPUT
        }
        val runningCount = subagents.count { it.status.isActive }
        val badgeState = when {
            waitingCount > 0 -> AttachedStatusBadge.WAITING
            runningCount > 0 -> AttachedStatusBadge.RUNNING
            else -> AttachedStatusBadge.DONE
        }
        val waitingPulse = AppMotion.statusPulseAlpha(active = badgeState == AttachedStatusBadge.WAITING)
        val isDark = isAppInDarkTheme()
        val targetHeaderTint = when (badgeState) {
            AttachedStatusBadge.WAITING -> AppColors.warning.copy(alpha = if (isDark) 0.14f else 0.08f)
            AttachedStatusBadge.RUNNING -> scheme.primary.copy(alpha = if (isDark) 0.10f else 0.055f)
            AttachedStatusBadge.DONE -> scheme.surfaceVariant.copy(alpha = if (isDark) 0.35f else 0.45f)
        }
        val headerTint by animateColorAsState(
            targetValue = targetHeaderTint,
            animationSpec = AppMotion.standardTween(AppMotion.Durations.NORMAL, reducedMotion),
            label = "attached_status_tint"
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(headerTint)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnimatedContent(
                    targetState = badgeState,
                    transitionSpec = {
                        (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleIn(initialScale = 0.78f, animationSpec = AppMotion.Springs.snappy(reducedMotion))) togetherWith
                            (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                                scaleOut(targetScale = 0.78f, animationSpec = AppMotion.Springs.snappy(reducedMotion)))
                    },
                    contentAlignment = Alignment.Center,
                    label = "attached_status_badge"
                ) { badge ->
                    when (badge) {
                        AttachedStatusBadge.WAITING -> Box(
                            Modifier
                                .size(7.dp)
                                .graphicsLayer { alpha = waitingPulse?.value ?: 1f }
                                .clip(CircleShape)
                                .background(AppColors.warning)
                        )
                        AttachedStatusBadge.RUNNING -> DsActivityIndicator(
                            color = scheme.primary,
                            diameter = 13.dp,
                            delayMillis = 0
                        )
                        AttachedStatusBadge.DONE -> Icon(
                            imageVector = DsRoundedIcons.Check,
                            contentDescription = null,
                            tint = AppColors.success,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                val summaryText = buildList {
                    if (latestPlan != null) {
                        val total = latestPlan.steps.size
                        val done = latestPlan.completedCount
                        val planLabel = stringResource(R.string.agclio_plan_tab)
                        add(if (total > 0) "$planLabel $done/$total" else planLabel)
                    }
                    if (subagents.isNotEmpty()) {
                        add(
                            if (waitingCount > 0) {
                                stringResource(R.string.agclio_status_waiting_count, waitingCount)
                            } else {
                                "${stringResource(R.string.agclio_subagent_tab)} ${subagents.size}"
                            }
                        )
                    }
                }.joinToString(" · ")
                Text(
                    text = summaryText,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (waitingCount > 0) AppColors.warning else scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(
                        if (expanded) R.string.agclio_status_collapse else R.string.agclio_status_expand
                    ),
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1
                )
                Icon(
                    imageVector = DsRoundedIcons.Up,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(14.dp)
                        .graphicsLayer { rotationZ = chevronRotation }
                )
            }

            DsExpandableContent(expanded = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (hasBoth) {
                        val planLabel = stringResource(R.string.agclio_plan_tab)
                        val agentLabel = stringResource(R.string.agclio_subagent_tab)
                        val options = remember(planLabel, agentLabel) {
                            listOf(
                                DsSegmentOption(AttachedStatusTab.PLAN, planLabel),
                                DsSegmentOption(AttachedStatusTab.AGENTS, agentLabel),
                            )
                        }
                        DsAdaptiveSlidingSelector(
                            options = options,
                            selected = selectedTab,
                            onSelect = { selectedTab = it },
                            modifier = Modifier.fillMaxWidth(),
                            style = DsSlidingSelectorStyle.HighContrast,
                            size = DsSlidingSelectorSize.Compact
                        )
                        DsSegmentedContent(
                            selected = selectedTab,
                            indexOf = { if (it == AttachedStatusTab.PLAN) 0 else 1 },
                            modifier = Modifier.fillMaxWidth(),
                            label = "composer_attached_status_tab"
                        ) { tab ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 260.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                when (tab) {
                                    AttachedStatusTab.PLAN -> if (latestPlan != null) {
                                        PlanProgressCard(
                                            block = latestPlan,
                                            initiallyExpanded = true,
                                            showStatusCounts = false,
                                            embedded = true
                                        )
                                    }
                                    AttachedStatusTab.AGENTS -> subagents.forEach { block ->
                                        SubagentActivityCard(block = block, onOpenChild = onOpenChild)
                                    }
                                }
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (latestPlan != null) {
                                PlanProgressCard(
                                    block = latestPlan,
                                    initiallyExpanded = true,
                                    showStatusCounts = false,
                                    embedded = true
                                )
                            }
                            subagents.forEach { block ->
                                SubagentActivityCard(block = block, onOpenChild = onOpenChild)
                            }
                        }
                    }
                }
            }
            DsHairlineDivider()
        }
    }
}

/**
 * Scheme 2: Top-right circular Workspace switcher button replacing `+`, reusing the existing
 * 3-tab Projects / Git / Runtime popover anchored downward from the top bar with [dsCollapseRebound].
 */
@Composable
internal fun ChatTopBarWorkspaceButton(
    topControlBase: Color,
    topControlBorder: BorderStroke,
    topControlShadow: Dp,
    showLocalRuntime: Boolean,
    workspaceRuntimeId: String?,
    activeLocalWorkspacePath: String?,
    panelWidth: Dp,
    panelHeight: Dp,
    onOpenTerminal: () -> Unit,
    onSelectWorktree: ((path: String, name: String) -> Unit)? = null,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var expanded by remember { mutableStateOf(false) }
    val showGitTab = showLocalRuntime && !activeLocalWorkspacePath.isNullOrBlank()
    var activeTab by remember(showLocalRuntime, showGitTab) { mutableStateOf(WorkspacePopoverTab.PROJECTS) }
    val reducedMotion = AgclioDesign.reducedMotion
    val gitPreview = if (showGitTab) {
        rememberWorkspaceGitPreview(
            workspacePath = activeLocalWorkspacePath.orEmpty(),
            expanded = expanded,
            delayMs = AppMotion.Durations.resolve(240, reducedMotion).toLong(),
            isGitTabSelected = { activeTab == WorkspacePopoverTab.GIT },
        )
    } else null

    Box {
        DsCircleIconButton(
            icon = DsRoundedIcons.Folder,
            contentDescription = stringResource(R.string.agclio_workspace_button_desc),
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                expanded = !expanded
            },
            modifier = Modifier
                .dsCollapseRebound(expanded = expanded),
            containerColor = topControlBase,
            border = topControlBorder,
            shadowElevation = topControlShadow,
            separatedSurface = true,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
        AnimatedVisibility(
            visible = showLocalRuntime,
            enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                scaleIn(initialScale = 0.6f, animationSpec = AppMotion.Springs.snappy(reducedMotion)),
            exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                scaleOut(targetScale = 0.6f, animationSpec = AppMotion.Springs.snappy(reducedMotion)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 6.dp, end = 6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(AppColors.success)
            )
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            belowAnchor = true,
            maxMenuWidth = panelWidth,
            scrollContent = false
        ) {
            Box(Modifier.fillMaxWidth().heightIn(max = panelHeight)) {
                if (showLocalRuntime) {
                    val projectsLabel = stringResource(R.string.agy_cloud_ui_projects)
                    val runtimeLabel = stringResource(R.string.workspace_tab_runtime)
                    val tabs = remember(showGitTab, projectsLabel, runtimeLabel) {
                        buildList {
                            add(DsSegmentOption(WorkspacePopoverTab.PROJECTS, projectsLabel))
                            if (showGitTab) {
                                add(DsSegmentOption(WorkspacePopoverTab.GIT, "Git"))
                            }
                            add(DsSegmentOption(WorkspacePopoverTab.RUNTIME, runtimeLabel))
                        }
                    }
                    Column {
                        DsAdaptiveSlidingSelector(
                            options = tabs,
                            selected = activeTab,
                            onSelect = { activeTab = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                            style = DsSlidingSelectorStyle.HighContrast,
                            size = DsSlidingSelectorSize.Compact
                        )
                        Box(Modifier.weight(1f, fill = false)) {
                            DsSegmentedContent(
                                selected = activeTab,
                                indexOf = { tab -> tabs.indexOfFirst { it.value == tab }.coerceAtLeast(0) },
                                modifier = Modifier.fillMaxWidth(),
                                label = "topbar_workspace_panel_tab"
                            ) { currentTab ->
                                when (currentTab) {
                                    WorkspacePopoverTab.RUNTIME -> {
                                        WorkspaceRuntimePanel(workspaceRuntimeId) {
                                            expanded = false
                                            onOpenTerminal()
                                        }
                                    }
                                    WorkspacePopoverTab.GIT -> {
                                        val gitPath = activeLocalWorkspacePath.orEmpty()
                                        WorkspaceGitTabPanel(
                                            preview = gitPreview,
                                            onSelectWorktree = { path, name ->
                                                expanded = false
                                                onSelectWorktree?.invoke(path, name)
                                            },
                                            onOpenWorkbench = { openWorktrees ->
                                                expanded = false
                                                ChatGitWorkbenchState.openWorktrees = openWorktrees
                                                ChatGitWorkbenchState.activePath = gitPath
                                            },
                                        )
                                    }
                                    WorkspacePopoverTab.PROJECTS -> {
                                        workspacePicker { expanded = false }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    workspacePicker { expanded = false }
                }
            }
        }
    }
}
