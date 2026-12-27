@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.core.resources.R
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.agentLabelShimmer
import ai.antigem.ui.components.displayExecutionPlanTitle
import ai.antigem.ui.designsystem.DsAnchoredPopupMotion
import ai.antigem.ui.designsystem.DsBlockScanIndicator
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.dsFluidPopupTrigger
import ai.antigem.ui.designsystem.rememberDsFluidPopupTrigger
import ai.antigem.theme.isJellyPopupMotionEnabled
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsFloatingSurfaceChrome
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun hasLiveComposerExecutionStatus(
    plan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>
): Boolean {
    if (subagents.any { it.isWaiting() || it.status.isActive }) return true
    if (plan == null) return false
    val stopped = plan.status in setOf(
        ExecutionState.FAILED,
        ExecutionState.REJECTED,
        ExecutionState.TERMINATED,
        ExecutionState.CANCELED
    )
    if (stopped) return false
    val runningStep = plan.steps.any { it.executionState == ExecutionState.RUNNING }
    val total = plan.steps.size
    val completed = plan.completedCount
    return runningStep || (plan.status.isActive && (total == 0 || completed < total))
}

@Composable
internal fun ChatComposerExecutionPlanSlot(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity> = emptyList(),
    autoExpandOnAttention: Boolean = false,
    onOpenChild: ((String) -> Unit)? = null,
) {
    if (!hasLiveComposerExecutionStatus(latestPlan, subagents)) return
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var processAnchor by remember { mutableStateOf<IntRect?>(null) }
    var processExpanded by remember(convId, autoExpandOnAttention) { mutableStateOf(false) }
    val processTransition = remember(convId, autoExpandOnAttention) { MutableTransitionState(false) }
    val processTrigger = rememberDsFluidPopupTrigger()
    val fluid = isJellyPopupMotionEnabled()
    val waitingCount = if (autoExpandOnAttention) subagents.count { it.isWaiting() } else 0
    LaunchedEffect(convId, waitingCount) {
        if (waitingCount > 0) processExpanded = true
    }
    LaunchedEffect(processExpanded, processTransition) { processTransition.targetState = processExpanded }
    BackHandler(enabled = processExpanded) { processExpanded = false }
    Box {
        ExecutionPlanCapsule(
            plan = latestPlan,
            subagents = subagents,
            expanded = processExpanded,
            modifier = Modifier
                .dsReportButtonAnchor { processAnchor = it }
                .dsFluidPopupTrigger(processTrigger, fluid),
            onClick = {
                if (imeInsets.getBottom(density) > 0) {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                }
                processExpanded = !processExpanded
            }
        )
        val anchor = processAnchor
        if (anchor != null && (processExpanded || processTransition.currentState || !processTransition.isIdle || processTrigger.retainsPopup)) {
            DsButtonAnchoredPopup(
                anchor = anchor,
                onDismissRequest = { processExpanded = false },
                horizontalAlignment = Alignment.End,
                fluidTrigger = processTrigger,
                fluidExpanded = processExpanded,
                fluidRadius = AgclioDesign.radii.cardGroup,
            ) {
                DsAnchoredPopupMotion(visibleState = processTransition) {
                    ai.antigem.ui.designsystem.DsFloatingPopover(
                        modifier = Modifier
                            .widthIn(min = 280.dp, max = 356.dp)
                            .heightIn(max = 360.dp),
                        contentPadding = PaddingValues(10.dp),
                        cornerRadius = AgclioDesign.radii.cardGroup,
                        backdrop = false,
                        opaque = true
                    ) {
                        UnifiedExecutionStatusBody(
                            convId = convId,
                            latestPlan = latestPlan,
                            subagents = subagents,
                            onOpenChild = onOpenChild?.let { callback ->
                                { childId ->
                                    processExpanded = false
                                    callback(childId)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

internal enum class WorkspacePopoverTab { PROJECTS, GIT, RUNTIME }

@Composable
internal fun ChatComposerWorkspaceControl(
    workspaceExpanded: Boolean,
    workspaceTab: WorkspacePopoverTab,
    workspaceAnchor: IntRect?,
    workspaceTransition: MutableTransitionState<Boolean>,
    showLocalRuntime: Boolean,
    workspaceRuntimeId: String?,
    bottomWorkspaceName: String,
    activeLocalWorkspacePath: String? = null,
    panelWidth: Dp,
    panelHeight: Dp,
    onExpandedChange: (Boolean) -> Unit,
    onTabChange: (WorkspacePopoverTab) -> Unit,
    onAnchorChange: (IntRect?) -> Unit,
    onOpenTerminal: () -> Unit,
    onSelectWorktree: ((path: String, name: String) -> Unit)? = null,
    onOpenGitWorkbench: (path: String, openWorktrees: Boolean) -> Unit,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit,
    cloudWorkspace: Boolean = false,
) {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var dotBounds by remember { mutableStateOf<IntRect?>(null) }
    var nameBounds by remember { mutableStateOf<IntRect?>(null) }
    var openedFromDot by remember { mutableStateOf(false) }
    val workspaceTrigger = rememberDsFluidPopupTrigger()
    val fluidAnimation = isJellyPopupMotionEnabled()
    val showGitTab = !activeLocalWorkspacePath.isNullOrBlank() && ((showLocalRuntime && workspaceRuntimeId != null) || (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() && ai.antigem.data.local.RustPublicServices.hasSharedBridgeCapability("workspace-worktrees-v1")))
    val activeTab = if ((workspaceTab == WorkspacePopoverTab.GIT && !showGitTab) ||
        (workspaceTab == WorkspacePopoverTab.RUNTIME && !showLocalRuntime)) {
        WorkspacePopoverTab.PROJECTS
    } else {
        workspaceTab
    }
    LaunchedEffect(workspaceTab, activeTab) {
        if (activeTab != workspaceTab) onTabChange(activeTab)
    }
    val workspaceDotInteraction = remember { MutableInteractionSource() }
    val workspaceNameInteraction = remember { MutableInteractionSource() }
    val dotPressed by workspaceDotInteraction.collectIsPressedAsState()
    val namePressed by workspaceNameInteraction.collectIsPressedAsState()
    val capsulePressed = dotPressed || namePressed
    val isDark = ai.antigem.theme.isAppInDarkTheme()
    val reducedMotion = AgclioDesign.reducedMotion
    val gitPreview = if (showGitTab) {
        rememberWorkspaceGitPreview(
            workspacePath = activeLocalWorkspacePath.orEmpty(),
            runtimeId = workspaceRuntimeId,
            expanded = workspaceExpanded,
        )
    } else null
    val capsuleOverlayAlphaState = animateFloatAsState(
        targetValue = if (capsulePressed) AppMotion.Press.CAPSULE_HIGHLIGHT_ALPHA else 0f,
        animationSpec = AppMotion.standardTween(
            durationMs = if (capsulePressed) AppMotion.Durations.PRESS_HIGHLIGHT_IN else AppMotion.Durations.PRESS_HIGHLIGHT_OUT,
            reducedMotion = reducedMotion
        ),
        label = "workspace_capsule_highlight"
    )
    val capsuleOverlayTint = ai.antigem.ui.designsystem.dsPressHighlightFill()
    fun dismissIme() {
        if (imeInsets.getBottom(density) > 0) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    fun openRuntime() {
        openedFromDot = true
        dismissIme()
        onExpandedChange(!workspaceExpanded || activeTab != WorkspacePopoverTab.RUNTIME)
        onTabChange(WorkspacePopoverTab.RUNTIME)
    }
    fun openProjects() {
        dismissIme()
        openedFromDot = false
        onExpandedChange(!workspaceExpanded || activeTab == WorkspacePopoverTab.RUNTIME)
        if (activeTab == WorkspacePopoverTab.RUNTIME) onTabChange(WorkspacePopoverTab.PROJECTS)
    }
    fun IntRect?.hits(position: IntOffset): Boolean =
        this != null && position.x in left until right && position.y in top until bottom
    Box {
        val wsBase = dsElevatedFloatingSurfaceColor()
        val wsShape = CircleShape
        val wsGlass = dsMaterialHasBackdrop()
        val wsLiquidGlass = wsGlass && ai.antigem.theme.ThemeManager.glassMaterialStyle == ai.antigem.theme.GlassMaterialStyle.LIQUID_GLASS
        Surface(
            modifier = Modifier
                .dsReportButtonAnchor { onAnchorChange(it) }
                .dsFluidPopupTrigger(workspaceTrigger, enabled = fluidAnimation)
                .dsElasticPress(enabled = !wsLiquidGlass, highlightShape = wsShape)
                .dsFloatingSurfaceChrome(
                    shape = wsShape,
                    isDark = isDark,
                    backdropBase = wsBase,
                    pressedScale = 1.05f,
                ),
            shape = wsShape,
            color = if (wsGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(wsBase),
            border = null,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .drawBehind {
                        val alpha = capsuleOverlayAlphaState.value
                        if (alpha > 0.001f) {
                            drawRect(capsuleOverlayTint.copy(alpha = alpha))
                        }
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showLocalRuntime) {
                    WorkspaceRuntimeDot(
                        runtimeId = workspaceRuntimeId,
                        interactionSource = workspaceDotInteraction,
                        modifier = Modifier
                            .dsReportButtonAnchor { dotBounds = it }
                    ) { openRuntime() }
                }
                val reducedMotion = AgclioDesign.reducedMotion
                val chevronRotation = AppMotion.disclosureRotation(workspaceExpanded)
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .dsReportButtonAnchor { nameBounds = it }
                        .heightIn(min = 32.dp)
                        .animateContentSize(animationSpec = AppMotion.Springs.snappy(reducedMotion))
                        .clickable(
                            interactionSource = workspaceNameInteraction,
                            indication = null
                        ) { openProjects() }
                        .padding(start = if (showLocalRuntime) 0.dp else 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (cloudWorkspace) DsRoundedIcons.Cloud else DsRoundedIcons.Folder,
                        bottomWorkspaceName,
                        Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                    DsRollingText(
                        text = bottomWorkspaceName,
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(
                        DsRoundedIcons.Down,
                        contentDescription = null,
                        modifier = Modifier
                            .size(12.dp)
                            .graphicsLayer { rotationZ = chevronRotation.value },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        val anchor = workspaceAnchor
        if (anchor != null && (workspaceExpanded || workspaceTransition.currentState || !workspaceTransition.isIdle || workspaceTrigger.retainsPopup)) {
            DsButtonAnchoredPopup(
                anchor = anchor,
                waitForFirstPlacement = true,
                onDismissRequest = { onExpandedChange(false) },
                horizontalAlignment = Alignment.Start,
                motionAnchor = anchor,
                fluidTrigger = workspaceTrigger,
                fluidExpanded = workspaceExpanded,
                onFluidTriggerTap = { pointer ->
                    when {
                        showLocalRuntime && dotBounds.hits(pointer) -> { openRuntime(); true }
                        nameBounds.hits(pointer) -> { openProjects(); true }
                        else -> false
                    }
                },
                fluidRadius = AgclioDesign.radii.composer,
            ) {
                DsAnchoredPopupMotion(visibleState = workspaceTransition) {
                    ai.antigem.ui.designsystem.DsFloatingPopover(
                        modifier = Modifier
                            .width(panelWidth)
                            .heightIn(max = panelHeight),
                        contentPadding = PaddingValues(0.dp),
                        cornerRadius = AgclioDesign.radii.composer,
                        backdrop = true
                    ) {
                        if (showLocalRuntime || showGitTab) {
                            val projectsLabel = stringResource(R.string.agy_cloud_ui_projects)
                            val runtimeLabel = stringResource(R.string.workspace_tab_runtime)
                            val tabs = remember(showLocalRuntime, showGitTab, projectsLabel, runtimeLabel) {
                                buildList {
                                    add(ai.antigem.ui.designsystem.DsSegmentOption(WorkspacePopoverTab.PROJECTS, projectsLabel))
                                    if (showGitTab) {
                                        add(ai.antigem.ui.designsystem.DsSegmentOption(WorkspacePopoverTab.GIT, "Git"))
                                    }
                                    if (showLocalRuntime) add(ai.antigem.ui.designsystem.DsSegmentOption(WorkspacePopoverTab.RUNTIME, runtimeLabel))
                                }
                            }
                            Column {
                                ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
                                    options = tabs,
                                    selected = activeTab,
                                    onSelect = onTabChange,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                                    size = ai.antigem.ui.designsystem.DsSlidingSelectorSize.Compact
                                )
                                Box(Modifier.weight(1f, fill = false)) {
                                    DsSegmentedContent(
                                        selected = activeTab,
                                        indexOf = { tab -> tabs.indexOfFirst { it.value == tab }.coerceAtLeast(0) },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = "workspace_panel_tab"
                                    ) { currentTab ->
                                        when (currentTab) {
                                            WorkspacePopoverTab.RUNTIME -> {
                                                WorkspaceRuntimePanel(workspaceRuntimeId) {
                                                    onExpandedChange(false)
                                                    onOpenTerminal()
                                                }
                                            }
                                            WorkspacePopoverTab.GIT -> {
                                                val gitPath = activeLocalWorkspacePath.orEmpty()
                                                WorkspaceGitTabPanel(
                                                    preview = gitPreview,
                                                    onSelectWorktree = { path, name ->
                                                        onExpandedChange(false)
                                                        onSelectWorktree?.invoke(path, name)
                                                    },
                                                    onOpenWorkbench = { openWorktrees ->
                                                        onExpandedChange(false)
                                                        onOpenGitWorkbench(gitPath, openWorktrees)
                                                    },
                                                )
                                            }
                                            WorkspacePopoverTab.PROJECTS -> {
                                                workspacePicker { onExpandedChange(false) }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            workspacePicker { onExpandedChange(false) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExecutionPlanCapsule(
    plan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity> = emptyList(),
    expanded: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val total = plan?.steps?.size ?: 0
    val completed = plan?.completedCount ?: 0
    val stopped = plan != null && plan.status in setOf(
        ExecutionState.FAILED,
        ExecutionState.REJECTED,
        ExecutionState.TERMINATED,
        ExecutionState.CANCELED
    )
    val runningStep = plan?.steps?.firstOrNull { it.executionState == ExecutionState.RUNNING }
        ?.takeUnless { stopped }
    val waitingCount = subagents.count {
        it.status == ExecutionState.WAITING_APPROVAL || it.status == ExecutionState.WAITING_INPUT
    }
    val runningSubCount = subagents.count {
        it.status.isActive && it.status != ExecutionState.WAITING_APPROVAL && it.status != ExecutionState.WAITING_INPUT
    }
    val planActive = plan != null && !stopped && (runningStep != null || (plan.status.isActive && (total == 0 || completed < total)))
    val active = waitingCount > 0 || runningSubCount > 0 || planActive
    val failed = (plan != null && (plan.status == ExecutionState.FAILED || plan.steps.any { it.executionState == ExecutionState.FAILED })) ||
        subagents.any { it.status == ExecutionState.FAILED }
    val allDone = !active && !failed
    val statusTone = when {
        waitingCount > 0 || failed -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        allDone -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val summary = when {
        waitingCount > 0 -> stringResource(R.string.agclio_status_waiting_count, waitingCount)
        plan != null && total > 0 && runningSubCount > 0 -> "$completed/$total · +$runningSubCount"
        plan != null && total > 0 -> "$completed/$total"
        plan != null -> displayExecutionPlanTitle(plan.title)
        runningSubCount > 0 -> stringResource(R.string.agclio_subagent_count_fmt, runningSubCount)
        else -> stringResource(R.string.agclio_subagent_count_fmt, subagents.size)
    }
    val contentColors = chatContentColors()
    val iconTint = when {
        waitingCount > 0 -> ai.antigem.theme.AppColors.warning
        active -> if (runningSubCount > 0 && runningStep == null) contentColors.collaboration else contentColors.activity
        else -> ai.antigem.ui.designsystem.dsStatusContentColor(statusTone)
    }
    val interactionSource = remember { MutableInteractionSource() }
    val pillBorder = if (waitingCount > 0) {
        BorderStroke(AgclioDesign.borders.hairline, ai.antigem.theme.AppColors.warning.copy(alpha = 0.44f))
    } else null
    DsSolidFloatingSurface(
        shape = CircleShape,
        border = pillBorder,
        modifier = modifier
            .widthIn(max = 204.dp)
            .pressScaleFeedback(interactionSource)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 34.dp)
                .clickable(
                    interactionSource = interactionSource,
                    indication = androidx.compose.foundation.LocalIndication.current,
                    onClick = onClick
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)
        ) {
            when {
                waitingCount > 0 -> Icon(
                    imageVector = DsRoundedIcons.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = iconTint
                )
                active -> DsBlockScanIndicator(
                    color = iconTint,
                    blockCount = 3,
                    blockWidth = 3.dp,
                    blockHeight = 8.dp,
                    blockSpacing = 2.dp,
                    lift = 1.5.dp,
                    cornerRadius = 1.2.dp,
                    delayMillis = 0
                )
                allDone -> Icon(
                    imageVector = DsRoundedIcons.Check,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = iconTint
                )
                else -> Icon(
                    imageVector = DsRoundedIcons.List,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = iconTint
                )
            }
            val summaryColor = if (waitingCount > 0) ai.antigem.theme.AppColors.warning else MaterialTheme.colorScheme.onSurface
            Text(
                text = summary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = summaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .agentLabelShimmer(active = active && waitingCount == 0, color = summaryColor)
            )
            Icon(
                imageVector = if (expanded) DsRoundedIcons.Down else DsRoundedIcons.Up,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
