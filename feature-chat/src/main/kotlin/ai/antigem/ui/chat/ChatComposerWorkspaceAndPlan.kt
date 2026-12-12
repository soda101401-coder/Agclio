@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.displayExecutionPlanTitle
import ai.antigem.ui.components.planRunStatusLabel
import ai.antigem.ui.designsystem.DsAnchoredPopupMotion
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun ChatComposerExecutionPlanSlot(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var processAnchor by remember { mutableStateOf<IntRect?>(null) }
    var processExpanded by remember(convId) { mutableStateOf(false) }
    val processTransition = remember { MutableTransitionState(false) }
    LaunchedEffect(processExpanded) { processTransition.targetState = processExpanded }
    BackHandler(enabled = processExpanded) { processExpanded = false }
    Box {
        ExecutionPlanCapsule(
            plan = latestPlan,
            expanded = processExpanded,
            modifier = Modifier.dsReportButtonAnchor { processAnchor = it },
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                processExpanded = !processExpanded
            }
        )
        val anchor = processAnchor
        if (anchor != null && (processExpanded || processTransition.currentState || !processTransition.isIdle)) {
            DsButtonAnchoredPopup(
                anchor = anchor,
                onDismissRequest = { processExpanded = false },
                horizontalAlignment = Alignment.End
            ) {
                DsAnchoredPopupMotion(
                    visibleState = processTransition,
                    origin = androidx.compose.ui.graphics.TransformOrigin(0.85f, 1f)
                ) {
                    ai.antigem.ui.designsystem.DsFloatingPopover(
                        modifier = Modifier
                            .widthIn(min = 280.dp, max = 356.dp)
                            .heightIn(max = 420.dp),
                        contentPadding = PaddingValues(AgclioDesign.spacing.sm),
                        cornerRadius = AgclioDesign.radii.popover,
                        backdrop = true
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            ai.antigem.ui.components.PlanProgressCard(
                                block = latestPlan,
                                initiallyExpanded = true,
                                showStatusCounts = false,
                                embedded = true
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatComposerWorkspaceControl(
    workspaceExpanded: Boolean,
    workspaceRuntimeTab: Boolean,
    workspaceAnchor: IntRect?,
    workspaceTransition: MutableTransitionState<Boolean>,
    showLocalRuntime: Boolean,
    workspaceRuntimeId: String?,
    bottomWorkspaceName: String,
    panelWidth: Dp,
    panelHeight: Dp,
    onExpandedChange: (Boolean) -> Unit,
    onRuntimeTabChange: (Boolean) -> Unit,
    onAnchorChange: (IntRect?) -> Unit,
    onOpenTerminal: () -> Unit,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val workspaceDotInteraction = remember { MutableInteractionSource() }
    val workspaceNameInteraction = remember { MutableInteractionSource() }
    val dotPressed by workspaceDotInteraction.collectIsPressedAsState()
    val namePressed by workspaceNameInteraction.collectIsPressedAsState()
    val capsulePressed = dotPressed || namePressed
    val reducedMotion = AgclioDesign.reducedMotion
    val capsuleOverlayAlpha by animateFloatAsState(
        targetValue = if (capsulePressed) AppMotion.Press.CAPSULE_HIGHLIGHT_ALPHA else 0f,
        animationSpec = AppMotion.standardTween(
            durationMs = if (capsulePressed) AppMotion.Durations.PRESS_HIGHLIGHT_IN else AppMotion.Durations.PRESS_HIGHLIGHT_OUT,
            reducedMotion = reducedMotion
        ),
        label = "workspace_capsule_highlight"
    )
    Box {
        val wsBase = if (workspaceExpanded) MaterialTheme.colorScheme.surfaceContainerHigh
            else MaterialTheme.colorScheme.surfaceVariant
        val wsShape = RoundedCornerShape(AgclioDesign.radii.pill)
        val wsGlass = dsMaterialHasBackdrop()
        Surface(
            modifier = Modifier
                .dsReportButtonAnchor { onAnchorChange(it) }
                .pressScaleFeedback(pressed = capsulePressed)
                .then(if (wsGlass) Modifier.dsMaterialBackdrop(wsShape, wsBase) else Modifier),
            shape = wsShape,
            color = if (wsGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(wsBase),
            border = BorderStroke(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            ),
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = capsuleOverlayAlpha)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showLocalRuntime) {
                    WorkspaceRuntimeDot(
                        runtimeId = workspaceRuntimeId,
                        interactionSource = workspaceDotInteraction
                    ) {
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                        onExpandedChange(!workspaceExpanded || !workspaceRuntimeTab)
                        onRuntimeTabChange(true)
                    }
                }
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .heightIn(min = 32.dp)
                        .clickable(
                            interactionSource = workspaceNameInteraction,
                            indication = null
                        ) {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onExpandedChange(!workspaceExpanded || workspaceRuntimeTab)
                            onRuntimeTabChange(false)
                        }
                        .padding(start = if (showLocalRuntime) 0.dp else 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        DsRoundedIcons.Folder,
                        bottomWorkspaceName,
                        Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        bottomWorkspaceName,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(
                        if (workspaceExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        val anchor = workspaceAnchor
        if (anchor != null && (workspaceExpanded || workspaceTransition.currentState || !workspaceTransition.isIdle)) {
            DsButtonAnchoredPopup(
                anchor = anchor,
                onDismissRequest = { onExpandedChange(false) },
                horizontalAlignment = Alignment.End
            ) {
                DsAnchoredPopupMotion(
                    visibleState = workspaceTransition,
                    origin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                ) {
                    ai.antigem.ui.designsystem.DsFloatingPopover(
                        modifier = Modifier
                            .width(panelWidth)
                            .heightIn(max = panelHeight),
                        contentPadding = PaddingValues(0.dp),
                        cornerRadius = AgclioDesign.radii.composer,
                        backdrop = true
                    ) {
                        if (showLocalRuntime) {
                            Column {
                                ai.antigem.ui.designsystem.DsSlidingSelector(
                                    options = listOf(
                                        ai.antigem.ui.designsystem.DsSegmentOption(
                                            false,
                                            stringResource(R.string.agy_cloud_ui_projects)
                                        ),
                                        ai.antigem.ui.designsystem.DsSegmentOption(
                                            true,
                                            stringResource(R.string.workspace_runtime_tab)
                                        )
                                    ),
                                    selected = workspaceRuntimeTab,
                                    onSelect = onRuntimeTabChange,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                                    equalWidth = true,
                                    size = ai.antigem.ui.designsystem.DsSlidingSelectorSize.Compact
                                )
                                Box(Modifier.weight(1f, fill = false)) {
                                    if (workspaceRuntimeTab) {
                                        WorkspaceRuntimePanel(workspaceRuntimeId) {
                                            onExpandedChange(false)
                                            onOpenTerminal()
                                        }
                                    } else {
                                        workspacePicker { onExpandedChange(false) }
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

/** Read-only projection inside the existing plan popup; no extra agent state store. */
@Composable
private fun ExecutionPlanAgentStatus(
    viewModel: ChatViewModel,
    conversation: Conversation,
    messages: List<ChatMessage>,
    snapshot: AgentRunSnapshot?,
    nativeConversations: List<Conversation>
) {
    val acpChildren = if (conversation.acpProvider != null) key(conversation.id) {
        val flow = remember(viewModel, conversation.id) {
            viewModel.activeAcp.map { session ->
                session?.takeIf { it.transcript.conversation.id == conversation.id }?.nativeChildren.orEmpty()
            }.distinctUntilChanged()
        }
        flow.collectAsStateWithLifecycle(initialValue = emptyList()).value
    } else emptyList()
    val children = remember(messages, acpChildren, nativeConversations) {
        val live = acpChildren.map { it.toActivity() } + nativeConversations.map { child ->
            StructuredBlock.SubagentActivity(
                id = child.id, childConversationId = child.id,
                status = when {
                    child.runPhase == AgentRunPhase.WAITING_APPROVAL -> ExecutionState.WAITING_APPROVAL
                    child.runPhase == AgentRunPhase.WAITING_INPUT -> ExecutionState.WAITING_INPUT
                    child.runPhase == AgentRunPhase.COMPLETED -> ExecutionState.SUCCESS
                    child.runPhase == AgentRunPhase.FAILED -> ExecutionState.FAILED
                    child.runPhase == AgentRunPhase.CANCELED -> ExecutionState.CANCELED
                    child.runPhase == AgentRunPhase.INTERRUPTED -> ExecutionState.TERMINATED
                    child.runPhase.isActive || child.isRunning -> ExecutionState.RUNNING
                    else -> ExecutionState.UNKNOWN
                },
                role = child.subagentRole.orEmpty().ifBlank { child.title },
                agentType = child.subagentTypeName.orEmpty(),
                resultSummary = child.runSummary.orEmpty()
            )
        }
        planSubagents(messages, live)
    }
    val agentName = conversation.acpProviderName?.takeIf(String::isNotBlank)
        ?: if (conversation.paseo) "Paseo" else when (conversation.agent) {
            AgentKind.AGY -> ai.antigem.domain.model.AgentNames.chat(AgentKind.AGY)
            AgentKind.CODEX -> "Codex"
            AgentKind.OPENCODE -> "OpenCode"
            AgentKind.CLAUDE -> "Claude Code"
            AgentKind.DSH -> ai.antigem.domain.model.AgentNames.chat(AgentKind.DSH)
        }
    val phase = snapshot?.phase
    val mainState = when (phase) {
        AgentRunPhase.WAITING_APPROVAL -> ExecutionState.WAITING_APPROVAL
        AgentRunPhase.WAITING_INPUT -> ExecutionState.WAITING_INPUT
        AgentRunPhase.COMPLETED -> ExecutionState.SUCCESS
        AgentRunPhase.FAILED -> ExecutionState.FAILED
        AgentRunPhase.CANCELED -> ExecutionState.CANCELED
        AgentRunPhase.INTERRUPTED -> ExecutionState.TERMINATED
        AgentRunPhase.QUEUED, AgentRunPhase.WAITING_MODEL -> ExecutionState.QUEUED
        null, AgentRunPhase.IDLE -> ExecutionState.UNKNOWN
        else -> ExecutionState.RUNNING
    }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.agclio_execution_plan_agent_status),
                style = AgclioDesign.typography.sectionTitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            snapshot?.takeIf { it.activeSubagentCountKnown == true && it.activeSubagentCount > 0 }?.activeSubagentCount?.let {
                Text(
                    pluralStringResource(R.plurals.agclio_execution_plan_active_agents, it, it),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        ai.antigem.ui.components.PlanAgentStatusRow(
            title = stringResource(R.string.agclio_execution_plan_main_agent, agentName),
            detail = snapshot?.targetObject.orEmpty(),
            status = mainState,
            statusLabel = planRunStatusLabel(snapshot),
            mainAgent = true
        )
        children.forEach { child ->
            ai.antigem.ui.components.PlanAgentStatusRow(
                title = child.role.ifBlank { child.agentType }.ifBlank { stringResource(R.string.agclio_execution_plan_subagent) },
                detail = child.taskPrompt.ifBlank { child.resultSummary },
                status = child.status
            )
        }
    }
}

@Composable
private fun ExecutionPlanCapsule(
    plan: StructuredBlock.PlanProgress,
    expanded: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val total = plan.steps.size
    val completed = plan.completedCount
    val stopped = plan.status in setOf(
        ExecutionState.FAILED,
        ExecutionState.REJECTED,
        ExecutionState.TERMINATED,
        ExecutionState.CANCELED
    )
    val runningStep = plan.steps.firstOrNull { it.executionState == ExecutionState.RUNNING }
        ?.takeUnless { stopped }
    val active = !stopped && (runningStep != null || (plan.status.isActive && (total == 0 || completed < total)))
    val allDone = (total > 0 && completed == total) || (total == 0 && plan.status == ExecutionState.SUCCESS)
    val failed = plan.status == ExecutionState.FAILED ||
        plan.steps.any { it.executionState == ExecutionState.FAILED }
    val statusTone = when {
        failed -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        allDone -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val activeStepText = runningStep?.text?.trim().orEmpty()
    val summary = when {
        total > 0 && activeStepText.isNotEmpty() -> "$completed/$total · $activeStepText"
        total > 0 -> stringResource(R.string.agclio_execution_plan_progress, completed, total)
        else -> displayExecutionPlanTitle(plan.title)
    }
    val dotColor = if (active) MaterialTheme.colorScheme.primary
        else ai.antigem.ui.designsystem.dsStatusContentColor(statusTone)
    val pulseAlpha = AppMotion.statusPulseAlpha(active = active)
    val interactionSource = remember { MutableInteractionSource() }
    val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val pillBase = if (expanded) MaterialTheme.colorScheme.surfaceContainerHigh
        else MaterialTheme.colorScheme.surfaceVariant
    val pillGlass = dsMaterialHasBackdrop()
    Surface(
        shape = pillShape,
        color = if (pillGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(pillBase),
        border = BorderStroke(
            AgclioDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        ),
        modifier = modifier
            .widthIn(max = 204.dp)
            .pressScaleFeedback(interactionSource)
            .then(if (pillGlass) Modifier.dsMaterialBackdrop(pillShape, pillBase) else Modifier)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .clickable(
                    interactionSource = interactionSource,
                    indication = androidx.compose.foundation.LocalIndication.current,
                    onClick = onClick
                )
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        dotColor.copy(alpha = pulseAlpha?.value ?: dotColor.alpha),
                        androidx.compose.foundation.shape.CircleShape
                    )
            )
            Text(
                text = summary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Icon(
                imageVector = if (expanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
