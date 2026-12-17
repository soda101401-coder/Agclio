package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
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
    val isOpenCodeChat = state.isOpenCodeChat
    val isCodexChat = state.isCodexChat
    val isReadOnlyChat = state.isReadOnlyChat
    val showToolResults = state.showToolResults
    val fileLinkHandler = LocalFileLinkHandler.current
    val nativeChildren = if (currentConv?.acpProvider != null) {
        val id = currentConv.id
        val nativeChildrenFlow = remember(viewModel, id) {
            viewModel.activeAcp.map { session ->
                session?.takeIf { it.transcript.conversation.id == id }?.nativeChildren.orEmpty()
            }.distinctUntilChanged()
        }
        key(id) {
            nativeChildrenFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        }
    } else emptyList()
    return remember(
        viewModel,
        callbacks,
        beforeOpenChild,
        currentConv,
        conversations,
        isOpenCodeChat,
        isCodexChat,
        isReadOnlyChat,
        showToolResults,
        fileLinkHandler,
        nativeChildren
    ) {
        @Composable { record, tab ->
        val messageId = when (record) {
            is ChatFeedItem.AssistantBlock -> record.messageId
            is ChatFeedItem.Structured -> record.messageId
            else -> null
        }
        val recordLinks = messageId?.let { fileLinkHandler.forMessage?.invoke(it) } ?: fileLinkHandler
        CompositionLocalProvider(LocalFileLinkHandler provides recordLinks) {
        when (record) {
            is ChatFeedItem.AssistantThinking -> ThinkingAccordion(
                thoughtText = record.thoughtText, durationMs = record.durationMs, isStreaming = record.isStreaming
            )
            is ChatFeedItem.AssistantBlock -> CompositionLocalProvider(
                LocalWebViewSlot provides record.key,
                LocalChatVisualStyle provides null,
                LocalChatContentMuted provides true,
                LocalAgentQuoteHandler provides if (isReadOnlyChat) null else callbacks.onQuote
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
                        val acp = currentConv?.acpProvider != null
                        val child = nativeChildren.firstOrNull { it.sessionId == sb.childConversationId }
                        val live = child?.toActivity()
                        val openCodeChild = if (isOpenCodeChat && !acp)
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
                                resultSummary = if (showToolResults)
                                    live.resultSummary.ifBlank { sb.resultSummary } else sb.resultSummary)
                            else -> sb
                        }
                        ai.antigem.ui.components.SubagentActivityCard(
                            block = display,
                            onOpenChild = when {
                                isOpenCodeChat && !acp && currentConv != null ->
                                    { childId -> beforeOpenChild(); viewModel.openOpenCodeChild(currentConv.id, childId) }
                                isCodexChat && !acp -> { childId -> beforeOpenChild(); callbacks.onOpenCodexNativeChild(childId) }
                                !acp -> { childId -> beforeOpenChild(); viewModel.selectConversation(childId) }
                                child != null && !isReadOnlyChat -> { childId -> beforeOpenChild(); callbacks.onOpenAgyNativeChild(childId) }
                                else -> null
                            }
                        )
                    }
                    is ai.antigem.domain.model.StructuredBlock.FileDiff ->
                        if (tab == ExecutionDetailTab.DIFF) {
                            ai.antigem.ui.components.CompactFileDiffList(sb)
                        } else {
                            ai.antigem.ui.components.FileDiffCard(
                                sb,
                                initiallyExpanded = false,
                                showDiffPreview = tab != ExecutionDetailTab.STEPS
                            )
                        }
                    is ai.antigem.domain.model.StructuredBlock.ArtifactDelivery ->
                        ai.antigem.ui.components.ArtifactDeliveryCard(
                            block = sb,
                            onOpenUri = { recordLinks.onOpenFile(it) }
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
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        if (available.size > 1) {
            val planLabel = stringResource(R.string.agclio_execution_plan)
            val stepsLabel = stringResource(R.string.agclio_execution_steps)
            val diffLabel = stringResource(R.string.agclio_execution_changes)
            val logsLabel = stringResource(R.string.agclio_execution_logs)
            val agentsLabel = stringResource(R.string.agclio_execution_agents)
            val tabOptions = remember(available, planLabel, stepsLabel, diffLabel, logsLabel, agentsLabel) {
                available.map { item ->
                    DsSegmentOption(
                        value = item,
                        label = when (item) {
                            ExecutionDetailTab.PLAN -> planLabel
                            ExecutionDetailTab.STEPS -> stepsLabel
                            ExecutionDetailTab.DIFF -> diffLabel
                            ExecutionDetailTab.LOGS -> logsLabel
                            ExecutionDetailTab.AGENTS -> agentsLabel
                        }
                    )
                }
            }
            DsAdaptiveSlidingSelector(
                options = tabOptions,
                selected = tab,
                onSelect = { selected = it },
                style = DsSlidingSelectorStyle.HighContrast,
                size = DsSlidingSelectorSize.Compact,
                modifier = Modifier.padding(bottom = AgclioDesign.spacing.xxs)
            )
        }
        Box(if (bounded) Modifier.weight(1f, fill = false) else Modifier) {
            DsSegmentedContent(
                selected = tab,
                indexOf = { it.ordinal },
                modifier = Modifier.fillMaxWidth(),
                label = "execution_detail_tab"
            ) { currentTab ->
                if (currentTab == ExecutionDetailTab.PLAN) {
                    Column(
                        modifier = if (bounded) Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                            else Modifier.fillMaxWidth()
                    ) {
                        planContent?.invoke()
                    }
                } else {
                    val visible = remember(records, currentTab) {
                        val rawVisible = if (currentTab == ExecutionDetailTab.STEPS) records.filterNot { it.isTechnicalLogOnly() }
                            else records.filter { currentTab in it.executionDetailTabs() }
                        if (currentTab == ExecutionDetailTab.DIFF) mergeTurnFileDiffs(rawVisible) else rawVisible
                    }
                    if (visible.isEmpty()) {
                        Text(stringResource(R.string.agclio_execution_no_records),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (bounded && visible.size > 8) {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            items(visible, key = { it.key }, contentType = { it.contentType }) { record ->
                                renderRecord(record, currentTab)
                            }
                        }
                    } else if (bounded) {
                        Column(
                            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                        ) {
                            visible.forEach { record -> key(record.key) { renderRecord(record, currentTab) } }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            visible.forEach { record -> key(currentTab, record.key) { renderRecord(record, currentTab) } }
                        }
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
