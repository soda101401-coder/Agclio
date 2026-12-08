package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.*
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The same native record renderer is used in the conversation and the live inspector. */
@Composable
internal fun executionRecordRenderer(
    viewModel: ChatViewModel,
    state: ChatTimelineUiState,
    callbacks: ChatTimelineCallbacks,
    beforeOpenChild: () -> Unit = {}
): @Composable (ChatFeedItem, ExecutionDetailTab?) -> Unit {
    val currentConv = state.currentConv
    val conversations = state.conversations
    val fileLinkHandler = LocalFileLinkHandler.current
    val nativeChildren = if (state.currentConv?.acpProvider == "agy") {
        val id = state.currentConv.id
        val nativeChildrenFlow = remember(viewModel, id) {
            viewModel.activeAcp.map { session ->
                session?.takeIf { it.transcript.conversation.id == id }?.nativeChildren.orEmpty()
            }.distinctUntilChanged()
        }
        key(id) {
            nativeChildrenFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        }
    } else emptyList()
    return { record, tab ->
        when (record) {
            is ChatFeedItem.AssistantThinking -> ThinkingAccordion(
                thoughtText = record.thoughtText, durationMs = record.durationMs, isStreaming = record.isStreaming
            )
            is ChatFeedItem.AssistantBlock -> CompositionLocalProvider(
                LocalWebViewSlot provides record.key,
                LocalChatVisualStyle provides null,
                LocalChatContentMuted provides true,
                LocalAgentQuoteHandler provides if (state.isReadOnlyChat) null else callbacks.onQuote
            ) {
                MarkdownBlockView(
                    block = record.block,
                    toolDetailMode = when (tab) {
                        ExecutionDetailTab.STEPS -> ToolCallDetailMode.STEPS
                        ExecutionDetailTab.LOGS -> ToolCallDetailMode.LOGS
                        else -> ToolCallDetailMode.FULL
                    },
                    onApproveTool = { tool -> viewModel.approveAndExecuteTerminalTool(tool, record.messageId) },
                    onRejectTool = { tool ->
                        if (tool.toolType == ai.antigem.domain.model.ToolType.ASK_CHOICE)
                            viewModel.cancelUserChoices(tool, record.messageId)
                        else viewModel.rejectTerminalTool(tool, record.messageId)
                    },
                    onTerminateTool = { tool -> viewModel.terminateRunningTerminalTool(tool, record.messageId) },
                    onSubmitChoices = { tool, responses, payload -> viewModel.submitUserChoices(tool, record.messageId, responses, payload) },
                    onSkipChoices = { tool, responses -> viewModel.skipUserChoices(tool, record.messageId, responses) }
                )
            }
            is ChatFeedItem.Structured -> {
                when (val sb = record.block) {
                    is ai.antigem.domain.model.StructuredBlock.PlanProgress ->
                        ai.antigem.ui.components.PlanProgressCard(sb)
                    is ai.antigem.domain.model.StructuredBlock.SubagentActivity -> {
                        val acp = state.currentConv?.acpProvider == "agy"
                        val child = nativeChildren.firstOrNull { it.sessionId == sb.childConversationId }
                        val live = child?.toActivity()
                        val openCodeChild = if (state.isOpenCodeChat && !acp)
                            conversations.firstOrNull {
                                it.agent == ai.antigem.domain.model.AgentKind.OPENCODE &&
                                    it.id == sb.childConversationId && it.parentConversationId == currentConv?.id
                            } else null
                        val display = when {
                            openCodeChild?.isRunning == true -> sb.copy(
                                status = ai.antigem.domain.model.ExecutionState.RUNNING)
                            acp && !sb.status.isTerminal && live != null -> sb.copy(
                                status = live.status,
                                role = live.role.ifBlank { sb.role },
                                agentType = live.agentType.ifBlank { sb.agentType },
                                resultSummary = if (state.showToolResults)
                                    live.resultSummary.ifBlank { sb.resultSummary } else sb.resultSummary)
                            else -> sb
                        }
                        ai.antigem.ui.components.SubagentActivityCard(
                            block = display,
                            onOpenChild = when {
                                state.isOpenCodeChat && !acp && currentConv != null ->
                                    { childId -> beforeOpenChild(); viewModel.openOpenCodeChild(currentConv.id, childId) }
                                state.isCodexChat && !acp -> { childId -> beforeOpenChild(); callbacks.onOpenCodexNativeChild(childId) }
                                !acp -> { childId -> beforeOpenChild(); viewModel.selectConversation(childId) }
                                child != null && !state.isReadOnlyChat -> { childId -> beforeOpenChild(); callbacks.onOpenAgyNativeChild(childId) }
                                else -> null
                            }
                        )
                    }
                    is ai.antigem.domain.model.StructuredBlock.FileDiff ->
                        ai.antigem.ui.components.FileDiffCard(sb, initiallyExpanded = tab == ExecutionDetailTab.DIFF,
                            showDiffPreview = tab != ExecutionDetailTab.STEPS)
                    is ai.antigem.domain.model.StructuredBlock.ArtifactDelivery ->
                        ai.antigem.ui.components.ArtifactDeliveryCard(
                            block = sb,
                            onOpenUri = { fileLinkHandler.onOpenFile(it) }
                        )
                    is ai.antigem.domain.model.StructuredBlock.CompactionEvent ->
                        ai.antigem.ui.components.CompactionEventBanner(sb)
                    is ai.antigem.domain.model.StructuredBlock.ModelSwitchEvent ->
                        ai.antigem.ui.components.ModelSwitchBanner(sb)
                    is ai.antigem.domain.model.StructuredBlock.RawEventFallback ->
                        ai.antigem.ui.components.RawEventFallbackCard(sb)
                    else -> Unit
                }
            }
            else -> Unit
        }
    }
}

/** Tabs are derived from actual records; a single category needs no selector. */
@Composable
internal fun ExecutionRecordDetails(
    records: List<ChatFeedItem>,
    renderRecord: @Composable (ChatFeedItem, ExecutionDetailTab) -> Unit,
    modifier: Modifier = Modifier,
    bounded: Boolean = false,
    goalContent: (@Composable () -> Unit)? = null,
    planContent: (@Composable () -> Unit)? = null
) {
    val available = remember(records, goalContent != null, planContent != null) {
        buildList {
            if (records.isEmpty() || records.any { !it.isTechnicalLogOnly() }) add(ExecutionDetailTab.STEPS)
            for (tab in listOf(ExecutionDetailTab.DIFF, ExecutionDetailTab.LOGS, ExecutionDetailTab.AGENTS)) {
                if (records.any { tab in it.executionDetailTabs() }) add(tab)
            }
            if (goalContent != null) add(ExecutionDetailTab.GOAL)
            if (planContent != null) add(ExecutionDetailTab.PLAN)
        }
    }
    var selected by remember { mutableStateOf(ExecutionDetailTab.STEPS) }
    val tab = selected.takeIf { it in available } ?: available.first()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
        if (available.size > 1) {
            Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    available.forEach { item ->
                        val isSelected = item == tab
                        val label = stringResource(when (item) {
                            ExecutionDetailTab.STEPS -> R.string.agclio_execution_steps
                            ExecutionDetailTab.DIFF -> R.string.agclio_execution_changes
                            ExecutionDetailTab.LOGS -> R.string.agclio_execution_logs
                            ExecutionDetailTab.AGENTS -> R.string.agclio_execution_agents
                            ExecutionDetailTab.GOAL -> R.string.agclio_execution_goal
                            ExecutionDetailTab.PLAN -> R.string.agclio_execution_plan
                        })
                        Box(
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = AntiGemDesign.sizes.touchTarget,
                                    minHeight = AntiGemDesign.sizes.touchTarget
                                )
                                .selectable(selected = isSelected, role = Role.Tab) { selected = item },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 24.dp)
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                    .background(
                                        if (isSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.11f)
                                        else Color.Transparent
                                    )
                                    .padding(horizontal = 9.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                                    color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
                DsHairlineDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            }
        }
        Box(if (bounded) Modifier.weight(1f, fill = false) else Modifier) {
            if (tab == ExecutionDetailTab.GOAL) {
                goalContent?.invoke()
            } else if (tab == ExecutionDetailTab.PLAN) {
                Column(if (bounded) Modifier.verticalScroll(rememberScrollState()) else Modifier) { planContent?.invoke() }
            } else {
                val visible = if (tab == ExecutionDetailTab.STEPS) records.filterNot { it.isTechnicalLogOnly() }
                    else records.filter { tab in it.executionDetailTabs() }
                if (visible.isEmpty()) {
                    Text(stringResource(R.string.agclio_execution_no_records),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (bounded) {
                    key(tab) {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                            items(visible, key = { it.key }, contentType = { it.contentType }) { record ->
                                renderRecord(record, tab)
                            }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                        visible.forEach { record -> key(tab, record.key) { renderRecord(record, tab) } }
                    }
                }
            }
        }
    }
}

/** One live status entry. Details are anchored to the existing pill, not a separate run state. */
@Composable
internal fun ExecutionStatusPopover(
    snapshot: AgentRunSnapshot,
    viewModel: ChatViewModel,
    timelineState: ChatTimelineUiState,
    timelineCallbacks: ChatTimelineCallbacks,
    onOpenTelemetry: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    showGoal: Boolean = false,
    showNativePlan: Boolean = false
) {
    var anchor by remember(snapshot.conversationId) { mutableStateOf<IntRect?>(null) }
    var expanded by remember(snapshot.conversationId) { mutableStateOf(false) }
    val transition = remember(snapshot.conversationId) { MutableTransitionState(false) }
    LaunchedEffect(expanded) { transition.targetState = expanded }
    LaunchedEffect(snapshot.isActive) { if (!snapshot.isActive) expanded = false }
    Box(modifier) {
        TurnStatusPill(
            snapshot = snapshot,
            modifier = Modifier.then(if (compact) Modifier.widthIn(max = 172.dp).heightIn(min = 32.dp) else Modifier)
                .dsReportButtonAnchor { anchor = it },
            onClick = { if (snapshot.isActive) expanded = !expanded else onOpenTelemetry() },
            floatingBackdrop = true,
            compact = compact
        )
        val bounds = anchor
        if (bounds != null && (expanded || transition.currentState || !transition.isIdle)) {
            DsButtonAnchoredPopup(anchor = bounds, onDismissRequest = { expanded = false },
                horizontalAlignment = Alignment.End) {
                DsAnchoredPopupMotion(visibleState = transition,
                    origin = androidx.compose.ui.graphics.TransformOrigin(0.85f, 1f)) {
                    DsFloatingPopover(
                        modifier = Modifier.widthIn(min = 260.dp, max = 356.dp).heightIn(max = 420.dp),
                        contentPadding = PaddingValues(AntiGemDesign.spacing.sm),
                        cornerRadius = AntiGemDesign.radii.popover,
                        backdrop = true
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                            Text(snapshot.effectiveLabel, style = MaterialTheme.typography.titleSmall)
                            snapshot.targetObject?.takeIf { it.isNotBlank() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            snapshot.notice?.takeIf { it.isNotBlank() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            val records = remember(timelineState.feedItems) { currentExecutionRecords(timelineState.feedItems) }
                            val latestPlan = remember(timelineState.messages, showNativePlan) {
                                if (!showNativePlan) null else timelineState.messages.asReversed().firstNotNullOfOrNull { msg ->
                                    msg.structuredBlocks.asReversed()
                                        .filterIsInstance<ai.antigem.domain.model.StructuredBlock.PlanProgress>()
                                        .firstOrNull { it.steps.isNotEmpty() || it.markdownSummary.isNotBlank() }
                                }
                            }
                            val planOutsideCurrentRecords = latestPlan?.takeUnless { plan ->
                                records.any { it is ChatFeedItem.Structured && it.block.id == plan.id }
                            }
                            val renderRecord = executionRecordRenderer(viewModel, timelineState, timelineCallbacks) { expanded = false }
                            ExecutionRecordDetails(records, renderRecord, modifier = Modifier.weight(1f, fill = false), bounded = true,
                                    goalContent = if (showGoal && timelineState.currentConv != null) {
                                        { CodexGoalCardContent(viewModel.codexBackend, timelineState.currentConv.id) { expanded = false } }
                                    } else null,
                                    planContent = if (planOutsideCurrentRecords != null) {
                                        { PlanProgressCard(planOutsideCurrentRecords, initiallyExpanded = true) }
                                    } else null)
                            DsButton(text = stringResource(R.string.agclio_execution_details),
                                kind = DsButtonKind.TEXT, onClick = { expanded = false; onOpenTelemetry() })
                        }
                    }
                }
            }
        }
    }
}
