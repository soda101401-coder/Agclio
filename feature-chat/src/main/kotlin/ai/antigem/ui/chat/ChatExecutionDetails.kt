package ai.antigem.ui.chat

import ai.antigem.domain.model.StructuredBlock
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.components.*
import ai.antigem.ui.designsystem.DsHairlineDivider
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
        currentConv,
        conversations,
        isOpenCodeChat,
        isCodexChat,
        isReadOnlyChat,
        showToolResults,
        fileLinkHandler,
        nativeChildren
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
                                    { childId -> viewModel.openOpenCodeChild(currentConv.id, childId) }
                                isCodexChat && !acp -> { childId -> callbacks.onOpenCodexNativeChild(childId) }
                                !acp -> { childId -> viewModel.selectConversation(childId) }
                                child != null && !isReadOnlyChat -> { childId -> callbacks.onOpenAgyNativeChild(childId) }
                                else -> null
                            }
                        )
                    }
                    is ai.antigem.domain.model.StructuredBlock.FileDiff ->
                        ai.antigem.ui.components.CompactFileDiffList(sb)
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

private enum class ExecutionGhostTab { STEPS, CHANGES }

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
    val mergedDiffs = remember(visibleRecords) { mergeTurnFileDiffs(visibleRecords) }
    val hasChanges = mergedDiffs.isNotEmpty()
    var selectedTab by remember(hasChanges) { mutableStateOf(ExecutionGhostTab.STEPS) }
    val activeTab = if (hasChanges) selectedTab else ExecutionGhostTab.STEPS
    val visible = if (activeTab == ExecutionGhostTab.CHANGES) mergedDiffs else visibleRecords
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
            displayed.forEach { record ->
                key(activeTab, record.key) { renderRecord(record) }
            }
            if (remainingCount > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showAllRecords = true }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = "展开其余 $remainingCount 条记录",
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

private fun mergeTurnFileDiffs(records: List<ChatFeedItem>): List<ChatFeedItem> {
    val diffItems = records.mapNotNull { item ->
        val structured = item as? ChatFeedItem.Structured ?: return@mapNotNull null
        val diff = structured.block as? StructuredBlock.FileDiff ?: return@mapNotNull null
        structured to diff
    }
    if (diffItems.isEmpty()) return emptyList()
    if (diffItems.size == 1) return listOf(diffItems.single().first)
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
    val mergedBlock = StructuredBlock.FileDiff(
        id = "merged_diff_${firstBlock.id}",
        sequence = firstBlock.sequence,
        timestampMs = lastBlock.timestampMs,
        status = mergedStatus,
        entries = mergedEntries,
        summary = "本轮文件变更汇总（${mergedEntries.size} 个文件）"
    )
    return listOf(firstItem.copy(block = mergedBlock))
}
