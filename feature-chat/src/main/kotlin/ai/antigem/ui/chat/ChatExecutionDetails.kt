package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.*
import ai.antigem.ui.designsystem.*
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.background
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
    val nativeChildren = if (state.currentConv?.acpProvider != null) {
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
                        ai.antigem.ui.components.PlanProgressCard(sb, animateProgress = false)
                    is ai.antigem.domain.model.StructuredBlock.SubagentActivity -> {
                        val acp = state.currentConv?.acpProvider != null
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
    planContent: (@Composable () -> Unit)? = null
) {
    val hasPlan = planContent != null
    val available = remember(records, hasPlan) {
        buildList {
            if (hasPlan) add(ExecutionDetailTab.PLAN)
            if (records.isNotEmpty() || !hasPlan) {
                if (records.isEmpty() || records.any { !it.isTechnicalLogOnly() }) add(ExecutionDetailTab.STEPS)
                for (tab in listOf(ExecutionDetailTab.DIFF, ExecutionDetailTab.LOGS, ExecutionDetailTab.AGENTS)) {
                    if (records.any { tab in it.executionDetailTabs() }) add(tab)
                }
            }
        }
    }
    var selected by remember(hasPlan) {
        mutableStateOf(if (hasPlan) ExecutionDetailTab.PLAN else ExecutionDetailTab.STEPS)
    }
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
                            ExecutionDetailTab.PLAN -> R.string.agclio_execution_plan
                            ExecutionDetailTab.STEPS -> R.string.agclio_execution_steps
                            ExecutionDetailTab.DIFF -> R.string.agclio_execution_changes
                            ExecutionDetailTab.LOGS -> R.string.agclio_execution_logs
                            ExecutionDetailTab.AGENTS -> R.string.agclio_execution_agents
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
            if (tab == ExecutionDetailTab.PLAN) {
                Column(
                    modifier = if (bounded) Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        else Modifier.fillMaxWidth()
                ) {
                    planContent?.invoke()
                }
            } else {
                val rawVisible = if (tab == ExecutionDetailTab.STEPS) records.filterNot { it.isTechnicalLogOnly() }
                    else records.filter { tab in it.executionDetailTabs() }
                val visible = remember(tab, rawVisible) {
                    if (tab == ExecutionDetailTab.DIFF) mergeTurnFileDiffs(rawVisible) else rawVisible
                }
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

private fun mergeTurnFileDiffs(records: List<ChatFeedItem>): List<ChatFeedItem> {
    val diffItems = records.mapNotNull { item ->
        val structured = item as? ChatFeedItem.Structured ?: return@mapNotNull null
        val diff = structured.block as? ai.antigem.domain.model.StructuredBlock.FileDiff ?: return@mapNotNull null
        structured to diff
    }
    if (diffItems.size <= 1) return records
    val grouped = LinkedHashMap<String, MutableList<ai.antigem.domain.model.FileDiffEntry>>()
    diffItems.forEach { (_, diff) ->
        diff.entries.forEach { entry ->
            val key = entry.path.trim().ifBlank { "未命名文件" }
            grouped.getOrPut(key) { mutableListOf() }.add(entry)
        }
    }
    val mergedEntries = grouped.map { (path, list) ->
        val first = list.first()
        val last = list.last()
        val changeType = when {
            last.changeType == "delete" -> "delete"
            first.changeType == "add" -> "add"
            else -> last.changeType.ifBlank { first.changeType }
        }
        val anyAdded = list.any { it.addedLines != null }
        val anyRemoved = list.any { it.removedLines != null }
        val previews = list.map { it.diffPreview.trimEnd() }.filter { it.isNotBlank() }
        ai.antigem.domain.model.FileDiffEntry(
            path = path,
            changeType = changeType,
            addedLines = if (anyAdded) list.sumOf { it.addedLines ?: 0 } else null,
            removedLines = if (anyRemoved) list.sumOf { it.removedLines ?: 0 } else null,
            diffPreview = previews.joinToString("\n")
        )
    }
    val firstItem = diffItems.first().first
    val firstBlock = diffItems.first().second
    val lastBlock = diffItems.last().second
    val mergedStatus = when {
        diffItems.any { it.second.status.isActive } -> ai.antigem.domain.model.ExecutionState.RUNNING
        diffItems.any { it.second.status == ai.antigem.domain.model.ExecutionState.FAILED } -> ai.antigem.domain.model.ExecutionState.FAILED
        else -> lastBlock.status
    }
    val mergedBlock = ai.antigem.domain.model.StructuredBlock.FileDiff(
        id = "merged_diff_${firstBlock.id}",
        sequence = firstBlock.sequence,
        timestampMs = lastBlock.timestampMs,
        status = mergedStatus,
        entries = mergedEntries,
        summary = "本轮文件变更汇总（${mergedEntries.size} 个文件）"
    )
    val mergedRecord = firstItem.copy(block = mergedBlock)
    val others = records.filterNot { item ->
        item is ChatFeedItem.Structured && item.block is ai.antigem.domain.model.StructuredBlock.FileDiff
    }
    return listOf(mergedRecord) + others
}
