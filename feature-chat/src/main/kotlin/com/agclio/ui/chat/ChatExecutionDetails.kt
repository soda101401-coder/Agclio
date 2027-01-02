package com.agclio.ui.chat

import com.agclio.domain.model.StructuredBlock
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.chatContentColors
import com.agclio.ui.components.*
import com.agclio.ui.designsystem.DsHairlineDivider
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun executionRecordRenderer(
    viewModel: ChatViewModel,
    state: ChatTimelineUiState,
    callbacks: ChatTimelineCallbacks
): @Composable (ChatFeedItem) -> Unit {
    val currentConv = state.currentConv
    val isOpenCodeChat = state.isOpenCodeChat
    val conversations = if (isOpenCodeChat && currentConv?.acpProvider == null) {
        viewModel.conversations.collectAsStateWithLifecycle().value
    } else emptyList()
    val isCodexChat = state.isCodexChat
    val isReadOnlyChat = state.isReadOnlyChat
    val showToolResults = state.showToolResults
    val fileLinkHandler = LocalFileLinkHandler.current
    return remember(
        viewModel,
        callbacks,
        currentConv,
        conversations,
        isOpenCodeChat,
        isCodexChat,
        isReadOnlyChat,
        showToolResults,
        fileLinkHandler
    ) {
        @Composable { record ->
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
                    onApproveTool = { tool -> viewModel.approveAndExecuteTerminalTool(tool, record.messageId) },
                    onRejectTool = { tool ->
                        if (tool.toolType == com.agclio.domain.model.ToolType.ASK_CHOICE)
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
                    is com.agclio.domain.model.StructuredBlock.PlanProgress ->
                        com.agclio.ui.components.PlanProgressCard(sb, animateProgress = false)
                    is com.agclio.domain.model.StructuredBlock.SubagentActivity -> {
                        val acp = currentConv?.acpProvider != null
                        val openCodeChild = if (isOpenCodeChat && !acp)
                            conversations.firstOrNull {
                                it.agent == com.agclio.domain.model.AgentKind.OPENCODE &&
                                    it.id == sb.childConversationId && it.parentConversationId == currentConv?.id
                            } else null
                        val display = if (openCodeChild?.isRunning == true) {
                            sb.copy(status = com.agclio.domain.model.ExecutionState.RUNNING)
                        } else sb
                        com.agclio.ui.components.SubagentActivityCard(
                            block = display,
                            onOpenChild = when {
                                isOpenCodeChat && !acp && currentConv != null ->
                                    { childId -> viewModel.openOpenCodeChild(currentConv.id, childId) }
                                isCodexChat && !acp -> { childId -> callbacks.onOpenCodexNativeChild(childId) }
                                !acp -> { childId -> viewModel.selectConversation(childId) }
                                else -> null
                            }
                        )
                    }
                    is com.agclio.domain.model.StructuredBlock.FileDiff ->
                        com.agclio.ui.components.CompactFileDiffList(sb)
                    is com.agclio.domain.model.StructuredBlock.ArtifactDelivery ->
                        ChatArtifactDelivery(viewModel, currentConv, record.messageId, sb, recordLinks)
                    is com.agclio.domain.model.StructuredBlock.CompactionEvent ->
                        com.agclio.ui.components.CompactionEventBanner(sb)
                    is com.agclio.domain.model.StructuredBlock.ModelSwitchEvent ->
                        com.agclio.ui.components.ModelSwitchBanner(sb)
                    is com.agclio.domain.model.StructuredBlock.RawEventFallback ->
                        com.agclio.ui.components.RawEventFallbackCard(sb)
                    else -> Unit
                }
            }
            else -> Unit
        }
        }
        }
    }
}

private enum class ExecutionGhostTab { STEPS, CHANGES }

internal data class OrderedExecutionRecord(
    val item: ChatFeedItem,
    val isChildOfParentTool: Boolean = false,
)

/**
 * Groups `SubagentActivity` records directly beneath their triggering parent `AgentTool`
 * record when `parentTaskId` matches a tool call present in the same execution trace.
 */
internal fun orderExecutionRecordsByParentTool(records: List<ChatFeedItem>): List<OrderedExecutionRecord> {
    if (records.size < 2) return records.map { OrderedExecutionRecord(it) }
    val toolIds = HashSet<String>()
    for (item in records) {
        val tool = (item as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.AgentTool ?: continue
        val id = tool.toolCall.id.trim()
        if (id.isNotEmpty()) toolIds.add(id)
    }
    if (toolIds.isEmpty()) return records.map { OrderedExecutionRecord(it) }

    val childrenByParent = LinkedHashMap<String, MutableList<ChatFeedItem>>()
    val attached = HashSet<String>()
    for (item in records) {
        val subagent = (item as? ChatFeedItem.Structured)?.block as? StructuredBlock.SubagentActivity ?: continue
        val parentId = subagent.parentTaskId?.trim()?.takeIf { it.isNotEmpty() && it in toolIds } ?: continue
        childrenByParent.getOrPut(parentId) { ArrayList() }.add(item)
        attached.add(item.key)
    }
    if (attached.isEmpty()) return records.map { OrderedExecutionRecord(it) }

    val ordered = ArrayList<OrderedExecutionRecord>(records.size)
    for (item in records) {
        if (item.key in attached) continue
        ordered.add(OrderedExecutionRecord(item, isChildOfParentTool = false))
        val tool = (item as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.AgentTool ?: continue
        val children = childrenByParent.remove(tool.toolCall.id.trim()) ?: continue
        for (child in children) {
            ordered.add(OrderedExecutionRecord(child, isChildOfParentTool = true))
        }
    }
    return ordered
}

@Composable
internal fun ExecutionRecordDetails(
    records: List<ChatFeedItem>,
    renderRecord: @Composable (ChatFeedItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val visibleRecords = remember(records) {
        records.filter { item ->
            val block = (item as? ChatFeedItem.Structured)?.block as? StructuredBlock.RawEventFallback
            block?.isVisibleInChat() != false
        }
    }
    val orderedSteps = remember(visibleRecords) {
        orderExecutionRecordsByParentTool(visibleRecords)
    }
    // CompletedTools.records have already passed the turn diff projection before folding.
    // The Changes tab filters the same immutable records; do not merge them a second time.
    val mergedDiffs = remember(visibleRecords) {
        visibleRecords.filter { item ->
            item is ChatFeedItem.Structured && item.block is StructuredBlock.FileDiff
        }
    }
    val hasChanges = mergedDiffs.isNotEmpty()
    var selectedTab by remember(hasChanges) { mutableStateOf(ExecutionGhostTab.STEPS) }
    val activeTab = if (hasChanges) selectedTab else ExecutionGhostTab.STEPS
    val visible = if (activeTab == ExecutionGhostTab.CHANGES) {
        mergedDiffs.map { OrderedExecutionRecord(it) }
    } else {
        orderedSteps
    }
    val diffEntries = remember(mergedDiffs) {
        mergedDiffs.filterIsInstance<ChatFeedItem.Structured>()
            .mapNotNull { it.block as? StructuredBlock.FileDiff }
            .flatMap { it.entries }
    }
    val totalAdded = remember(diffEntries) { diffEntries.sumOf { it.addedLines ?: 0 } }
    val totalRemoved = remember(diffEntries) { diffEntries.sumOf { it.removedLines ?: 0 } }
    val spacing = Arrangement.spacedBy(AgclioDesign.spacing.xs)
    var showAllRecords by remember(activeTab) { mutableStateOf(false) }
    val pageLimit = 24
    val displayed = if (showAllRecords || visible.size <= pageLimit) visible else visible.take(pageLimit)
    val remainingCount = (visible.size - displayed.size).coerceAtLeast(0)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = spacing
    ) {
        if (hasChanges) {
            ExecutionGhostTabBar(
                selected = activeTab,
                stepsCount = visibleRecords.size,
                changesFileCount = diffEntries.size,
                totalAdded = totalAdded,
                totalRemoved = totalRemoved,
                onSelect = { selectedTab = it }
            )
        }
        if (visible.isEmpty()) {
            Text(
                stringResource(R.string.agclio_execution_no_records),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val childRailColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
            displayed.forEach { entry ->
                key(activeTab, entry.item.key) {
                    if (entry.isChildOfParentTool) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp)
                                .drawBehind {
                                    val x = 1.dp.toPx()
                                    drawLine(
                                        color = childRailColor,
                                        start = Offset(x, 2.dp.toPx()),
                                        end = Offset(x, size.height - 2.dp.toPx()),
                                        strokeWidth = 1.dp.toPx()
                                    )
                                }
                                .padding(start = 8.dp)
                        ) {
                            renderRecord(entry.item)
                        }
                    } else {
                        renderRecord(entry.item)
                    }
                }
            }
            if (remainingCount > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .clickable { showAllRecords = true }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = stringResource(R.string.agclio_execution_show_more_records, remainingCount),
                        style = AgclioDesign.typography.rowSubtitle,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun ExecutionGhostTabBar(
    selected: ExecutionGhostTab,
    stepsCount: Int,
    changesFileCount: Int,
    totalAdded: Int,
    totalRemoved: Int,
    onSelect: (ExecutionGhostTab) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val stepsLabel = stringResource(R.string.agclio_execution_steps)
    val changesLabel = stringResource(R.string.agclio_execution_changes)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .padding(bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExecutionGhostTabItem(
                selected = selected == ExecutionGhostTab.STEPS,
                label = stepsLabel,
                count = stepsCount,
                added = 0,
                removed = 0,
                onClick = { onSelect(ExecutionGhostTab.STEPS) }
            )
            ExecutionGhostTabItem(
                selected = selected == ExecutionGhostTab.CHANGES,
                label = changesLabel,
                count = changesFileCount,
                added = totalAdded,
                removed = totalRemoved,
                addColor = contentColors.success,
                removeColor = contentColors.error,
                onClick = { onSelect(ExecutionGhostTab.CHANGES) }
            )
        }
        DsHairlineDivider(color = scheme.onSurface.copy(alpha = 0.08f))
    }
}

@Composable
private fun ExecutionGhostTabItem(
    selected: Boolean,
    label: String,
    count: Int,
    added: Int,
    removed: Int,
    addColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    removeColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val textColor = if (selected) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.72f)
    val interactionSource = remember { MutableInteractionSource() }

    Column(
        modifier = Modifier
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.Tab,
                interactionSource = interactionSource,
                indication = null
            )
            .padding(top = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = textColor,
                maxLines = 1
            )
            if (count > 0) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = textColor.copy(alpha = 0.75f),
                    maxLines = 1
                )
            }
            if (added > 0) {
                Text(
                    text = "+$added",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum"
                    ),
                    color = addColor,
                    maxLines = 1
                )
            }
            if (removed > 0) {
                Text(
                    text = "-$removed",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum"
                    ),
                    color = removeColor,
                    maxLines = 1
                )
            }
        }
        Box(
            modifier = Modifier
                .width(if (selected) 24.dp else 0.dp)
                .height(2.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(if (selected) scheme.onSurface else androidx.compose.ui.graphics.Color.Transparent)
        )
    }
}

