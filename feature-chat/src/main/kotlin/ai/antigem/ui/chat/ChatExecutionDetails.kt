package ai.antigem.ui.chat

import ai.antigem.domain.model.StructuredBlock
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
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
    val spacing = Arrangement.spacedBy(AgclioDesign.spacing.xs)
    when {
        visibleRecords.isEmpty() -> Text(
            stringResource(R.string.agclio_execution_no_records),
            modifier = modifier,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        visibleRecords.size > 8 -> LazyColumn(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = spacing
        ) {
            items(visibleRecords, key = { it.key }, contentType = { it.contentType }) { renderRecord(it) }
        }
        else -> Column(
            modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = spacing
        ) {
            visibleRecords.forEach { record -> key(record.key) { renderRecord(record) } }
        }
    }
}
