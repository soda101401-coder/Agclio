@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsLabeledDivider

import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import ai.antigem.theme.AppMotion
import ai.antigem.data.agent.paseo.PaseoConnectionMode

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.*
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AppIconImage
import ai.antigem.ui.agents.AgentSetupPrompt
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.rounded.LightMode
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.data.daemon.FileNode
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.theme.*
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.RawPayloadDialog
import ai.antigem.ui.components.LocalTerminalDialog
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.settings.LocalToolsInstallDialog
import ai.antigem.ui.drawer.ChatHistoryDrawer
import ai.antigem.ui.models.ModelSelectorBottomSheet
import ai.antigem.ui.models.ThinkingSelectorBottomSheet
import ai.antigem.ui.settings.SettingsDialog
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.AssistantMessageFooter
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.FileDetailsDialog
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.components.SharedChatViewerModal
import ai.antigem.ui.components.SharedChatLoadingDialog
import ai.antigem.ui.components.ProjectPickerDialog
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import ai.antigem.ui.drawer.ArtifactsDrawerContent
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import androidx.compose.foundation.ScrollState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.data.checkpoint.CheckpointSummary
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.SlashCommandsCache
import ai.antigem.data.agent.paseo.PaseoSubmission
import ai.antigem.ui.cloud.cloudProjectsSection


@Stable
internal data class ChatTimelineUiState(
    val currentConv: Conversation?,
    val conversations: List<Conversation>,
    val messages: List<ChatMessage>,
    val canonicalMessages: List<ChatMessage>,
    val feedItems: List<ChatFeedItem>,
    val artifacts: List<ArtifactSnapshot>,
    val attachments: List<ai.antigem.domain.model.ChatAttachment>,
    val messageCheckpoints: Map<String, CheckpointSummary>,
    val expandedToolRuns: Set<String>,
    val activeConversationKey: String,
    val activeChatProject: ai.antigem.data.daemon.ProjectItem?,
    val agyHubUrl: String,
    val isAgyChat: Boolean,
    val isClaudeChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isCodexChat: Boolean,
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val isDevModeEnabled: Boolean,
    val isServerOnline: Boolean?,
    val isNetworkConnected: Boolean,
    val systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    val conversationError: String?,
    val connectingAcp: Boolean,
    val engineStatus: ai.antigem.ui.agents.AgentStatusEntry?,
    val paseoSubmissions: Map<String, PaseoSubmission>,
    val effectiveSlashCommands: List<SlashCommandItem>,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
    val isAtBottom: Boolean,
    val isAtTop: Boolean,
    val showScrollButton: Boolean,
    val showWorkingRow: Boolean,
    val scrollDirection: ScrollDirection,
    val backgroundTaskCount: Int? = null
)

@Stable
internal class ChatTimelineCallbacks(
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit,
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit,
    val onOpenLocalServerOutput: () -> Unit,
    val onShowRawPayload: (String?) -> Unit,
    val onPendingMessageAction: (PendingMessageAction?) -> Unit,
    val onRestoreCheckpoint: (Pair<ChatMessage, CheckpointSummary>?) -> Unit,
    val onOpenArtifactsDrawer: () -> Unit,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onHideScrollButton: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onQuote: (String) -> Unit,
    val onOpenAgyNativeChild: (String) -> Unit = {},
    val onOpenBackgroundTasks: (() -> Unit)? = null
)

/**
 * Chat message timeline, empty/welcome state, connection/agent banners, and scroll-to-bottom control.
 * Subscribes directly to timeline-only flows ([ChatViewModel.claudeBackend].isCompacting,
 * [ChatViewModel.bridgeStatusMessage], [ChatViewModel.isReconnecting],
 * [ChatViewModel.summarizingModelName], [ChatViewModel.pendingQueuedUserMessage],
 * [ChatViewModel.chatFontScale]) so [ChatScreen] does not capture them.
 */
@Composable
internal fun ChatTimeline(
    modifier: Modifier,
    viewModel: ChatViewModel,
    listState: LazyListState,
    emptyScrollState: ScrollState,
    inputState: androidx.compose.foundation.text.input.TextFieldState,
    state: ChatTimelineUiState,
    callbacks: ChatTimelineCallbacks,
    bottomOverlayPadding: androidx.compose.ui.unit.Dp = 0.dp
) {
    val context = LocalContext.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    val nativeAcp by viewModel.activeAcp.collectAsState()

    val claudeCompacting by claudeBackend.isCompacting.collectAsState()
    val bridgeStatusMessage by viewModel.bridgeStatusMessage.collectAsState()
    val isReconnecting by viewModel.isReconnecting.collectAsState()
    val summarizingModelName by viewModel.summarizingModelName.collectAsState()
    val pendingQueuedUserMessage by viewModel.pendingQueuedUserMessage.collectAsState()
    val chatFontScale by viewModel.chatFontScale.collectAsState(initial = 1.0f)

    val currentConv = state.currentConv
    val conversations = state.conversations
    val messages = state.messages
    val canonicalMessages = state.canonicalMessages
    val feedItems = state.feedItems
    val artifacts = state.artifacts
    val attachments = state.attachments
    val messageCheckpoints = state.messageCheckpoints
    val expandedToolRuns = state.expandedToolRuns
    val activeConversationKey = state.activeConversationKey
    val activeChatProject = state.activeChatProject
    val agyHubUrl = state.agyHubUrl
    val isAgyChat = state.isAgyChat
    val isClaudeChat = state.isClaudeChat
    val isOpenCodeChat = state.isOpenCodeChat
    val isCodexChat = state.isCodexChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isActivelyRunning = state.isActivelyRunning
    val isLoadingConversation by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val isDevModeEnabled = state.isDevModeEnabled
    val isServerOnline = state.isServerOnline
    val isNetworkConnected = state.isNetworkConnected
    val systemConnectionState = state.systemConnectionState
    val conversationError = state.conversationError
    val paseoSubmissions = state.paseoSubmissions
    val effectiveSlashCommands = state.effectiveSlashCommands
    val slashTrigger = state.slashTrigger
    val mentionTrigger = state.mentionTrigger
    val isAtBottom = state.isAtBottom
    val isAtTop = state.isAtTop
    val showScrollButton = state.showScrollButton
    val showWorkingRow = state.showWorkingRow
    // The existing fold projection keeps expanded children directly after their header.
    val groupedStepKeys = remember(feedItems) {
        buildSet {
            feedItems.forEachIndexed { index, item ->
                if (item is ChatFeedItem.CompletedTools && item.expanded) {
                    for (childIndex in index + 1 until minOf(feedItems.size, index + 1 + item.count)) {
                        add(feedItems[childIndex].key)
                    }
                }
            }
        }
    }
    // Do not add another running row when the active execution group's star is already visible.
    val hasActiveExecutionGroup = remember(feedItems) {
        feedItems.asReversed().asSequence().takeWhile { it !is ChatFeedItem.User }
            .any { it is ChatFeedItem.CompletedTools && it.isRunning }
    }
    val reducedMotion = ai.antigem.theme.LocalReducedMotion.current
    val scrollDirection = state.scrollDirection

    val handleClaudeCommand = callbacks.handleClaudeCommand
    val handleCodexCommand = callbacks.handleCodexCommand
                Box(
                    modifier = modifier
                ) {
                    val isExistingConversation = currentConv != null && currentConv.title != "New Chat" &&
                        conversations.any { it.id == currentConv.id }
                    val engineStatus = state.engineStatus?.takeUnless { it.isReady }
                    val isExistingChat = isExistingConversation && isLoadingConversation

                    val loadError = conversationError?.takeIf { it.isNotBlank() && currentConv != null }

                    if (engineStatus == null && loadError == null && messages.isEmpty() && isExistingChat) {
                        ai.antigem.ui.components.ConversationLoadingSkeleton()
                    } else if (messages.isEmpty()) {
                        BoxWithConstraints(
                            modifier = Modifier.fillMaxSize()
                        ) {
                            val minHeight = maxHeight
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(emptyScrollState)
                                    .heightIn(min = minHeight)
                                    .padding(horizontal = 24.dp, vertical = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                AppIconImage(
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                )
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    text = stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(AntiGemDesign.spacing.lg))

                                if (!isNetworkConnected) {
                                    ai.antigem.ui.components.NewChatOfflinePromptCard(
                                        modifier = Modifier.padding(bottom = 20.dp)
                                    )
                                }

                                if (engineStatus != null) {
                                    AgentSetupPrompt(
                                        entry = engineStatus,
                                        onServerLogs = callbacks.onOpenLocalServerOutput
                                    )
                                }
                                if (loadError != null && engineStatus?.pending != true) {
                                    SelectionContainer {
                                        DsEmptyState(
                                            icon = DsRoundedIcons.Disconnected,
                                            title = stringResource(R.string.chat_screen_unable_to_load_chat),
                                            subtitle = loadError.takeUnless { it == engineStatus?.detail },
                                            actionLabel = stringResource(R.string.chat_screen_retry_loading),
                                            onAction = {
                                                val id = currentConv?.id
                                                if (id.isNullOrBlank()) viewModel.retryConnections()
                                                else viewModel.selectConversation(id)
                                            }
                                        )
                                    }
                                } else if (engineStatus == null && state.connectingAcp) {
                                    DsEmptyState(
                                        icon = DsRoundedIcons.Refresh,
                                        title = stringResource(R.string.notification_connecting)
                                    )
                                } else if (engineStatus == null) {
                                    Text(
                                        text = stringResource(R.string.chat_screen_how_can_i_help_you_today),
                                        style = MaterialTheme.typography.titleLarge,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = stringResource(R.string.chat_screen_ask_a_question_brainstorm_ideas_or_start),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    } else {
                        val currentDensity = androidx.compose.ui.platform.LocalDensity.current
                        val customDensity = remember(currentDensity, chatFontScale) {
                            androidx.compose.ui.unit.Density(
                                density = currentDensity.density,
                                fontScale = currentDensity.fontScale * chatFontScale
                            )
                        }

                        // web views of this chat's blocks stay alive while the chat is open; all destroyed when it is left
                        val chatWebViewCache = remember(currentConv?.id) { ai.antigem.ui.components.ChatWebViewCache(context) }
                        DisposableEffect(chatWebViewCache) { onDispose { chatWebViewCache.close() } }

                        val inlineAccent by ai.antigem.data.preferences.ChatDisplayPrefs.inlineAccent.collectAsState()
                        val inlineAccentColor = Color(inlineAccent.argb(isAppInDarkTheme()))
                        CompositionLocalProvider(
                            ai.antigem.ui.components.LocalChatInlineAccent provides inlineAccentColor,
                            androidx.compose.ui.platform.LocalDensity provides customDensity,
                            ai.antigem.ui.components.LocalQuestionPanelActive provides true,
                            ai.antigem.ui.components.LocalChatWebViewCache provides chatWebViewCache,
                            ai.antigem.ui.components.LocalAgentQuoteHandler provides if (isReadOnlyChat) null else callbacks.onQuote
                        ) {
                                // iOS-style vertical bounce at the top and bottom (also for a short chat that cannot scroll);
                                // only this list: code blocks and other sideways scrollers keep Android's own edge effect
                                val chatBounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize().then(chatBounce.modifier),
                                    contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp + bottomOverlayPadding),
                                    userScrollEnabled = chatBounce.userScrollEnabled,
                                    overscrollEffect = chatBounce.overscrollEffect
                                ) {
                                    items(
                                        items = feedItems,
                                        key = { it.key },
                                        contentType = { it.contentType }
                                    ) { feedItem ->
                                        when (feedItem) {
                                        is ChatFeedItem.Summary -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                            ) {
                                                if (feedItem.message.isStreaming) {
                                                    LiveSummarizingCard(
                                                        modelName = summarizingModelName,
                                                        pendingQueuedMessage = pendingQueuedUserMessage
                                                    )
                                                } else {
                                                    ActiveContextSummaryCard(
                                                        summaryText = feedItem.message.content,
                                                        onEditSummary = { viewModel.updateSummaryMessage(feedItem.message.id, it) },
                                                        onDeleteSummary = { viewModel.deleteSummaryMessage(feedItem.message.id) }
                                                    )
                                                }
                                            }
                                        }
                                        is ChatFeedItem.Divider -> DsLabeledDivider(label = feedItem.label)
                                        is ChatFeedItem.User -> {
                                            val msgIndex = messages.indexOfFirst { it.id == feedItem.message.id }
                                            val willDeleteOutput = msgIndex < messages.lastIndex
                                            val submission = paseoSubmissions[feedItem.message.id]
                                                ?.takeIf { pending -> canonicalMessages.none { it.id == pending.id } }
                                            UserMessageBubble(
                                                message = feedItem.message,
                                                isLastUserMessage = true,
                                                isDevModeEnabled = isDevModeEnabled,
                                                canEdit = !isReadOnlyChat && state.currentConv?.siwcAccountId == null && submission == null,
                                                onEdit = { targetMsg ->
                                                    if (willDeleteOutput) {
                                                        callbacks.onPendingMessageAction(PendingMessageAction(MessageActionType.EDIT, targetMsg))
                                                    } else {
                                                        viewModel.revertAndEditLastUserMessage(targetMsg) { restoredText ->
                                                            inputState.setTextAndPlaceCursorAtEnd(restoredText)
                                                        }
                                                    }
                                                },
                                                onViewRawPayload = { payloadJson ->
                                                    callbacks.onShowRawPayload(payloadJson)
                                                },
                                                checkpoint = messageCheckpoints[feedItem.message.id],
                                                onRestoreCheckpoint = { msg ->
                                                    messageCheckpoints[msg.id]?.let { callbacks.onRestoreCheckpoint(msg to it) }
                                                }
                                            )
                                            if (submission != null) {
                                                PaseoSubmissionStatus(submission, canRestore = inputState.text.isEmpty()) {
                                                    inputState.setTextAndPlaceCursorAtEnd(submission.text)
                                                    submission.attachments.forEach(viewModel::addAttachment)
                                                    viewModel.paseoBackend.dismissSubmission(submission.id)
                                                }
                                            }
                                        }
                                        is ChatFeedItem.AssistantThinking -> {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = if (feedItem.key in groupedStepKeys) 24.dp else 16.dp, end = 16.dp)
                                            ) {
                                                ThinkingAccordion(
                                                    thoughtText = feedItem.thoughtText,
                                                    durationMs = feedItem.durationMs,
                                                    isStreaming = feedItem.isStreaming
                                                )
                                            }
                                        }
                                        is ChatFeedItem.CompletedTools -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 0.dp)
                                            ) {
                                                ai.antigem.ui.components.TurnExecutionSummaryCard(
                                                    summaryText = "",
                                                    stepCount = feedItem.count,
                                                    categoryCounts = feedItem.categoryCounts,
                                                    thinkingCount = feedItem.thinkingCount,
                                                    noticeCount = feedItem.noticeCount,
                                                    expanded = feedItem.expanded,
                                                    isRunning = feedItem.isRunning,
                                                    onToggle = {
                                                        callbacks.onSetExpandedToolRuns(
                                                            if (feedItem.expanded) expandedToolRuns - feedItem.firstBlockKey
                                                            else expandedToolRuns + feedItem.firstBlockKey
                                                        )
                                                    }
                                                )
                                            }
                                        }
                                        is ChatFeedItem.Structured -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = if (feedItem.key in groupedStepKeys) 24.dp else 16.dp, end = 16.dp, top = if (feedItem.key in groupedStepKeys) 0.dp else 3.dp, bottom = if (feedItem.key in groupedStepKeys) 0.dp else 3.dp)
                                            ) {
                                                when (val sb = feedItem.block) {
                                                    is ai.antigem.domain.model.StructuredBlock.PlanProgress ->
                                                        ai.antigem.ui.components.PlanProgressCard(sb)
                                                    is ai.antigem.domain.model.StructuredBlock.SubagentActivity -> {
                                                        val acp = state.currentConv?.acpProvider == "agy"
                                                        val child = nativeAcp?.takeIf { it.transcript.conversation.id == state.currentConv?.id }
                                                            ?.nativeChildren?.firstOrNull { it.sessionId == sb.childConversationId }
                                                        val live = child?.toActivity()
                                                        val display = if (!acp) sb else sb.copy(
                                                            status = live?.status ?: ai.antigem.domain.model.ExecutionState.UNKNOWN,
                                                            role = live?.role ?: sb.role,
                                                            agentType = live?.agentType ?: "实时活动未知",
                                                            resultSummary = live?.resultSummary ?: sb.resultSummary)
                                                        ai.antigem.ui.components.SubagentActivityCard(
                                                            block = display,
                                                            onOpenChild = when {
                                                                !acp -> { childId -> viewModel.selectConversation(childId) }
                                                                child != null && !state.isReadOnlyChat -> callbacks.onOpenAgyNativeChild
                                                                else -> null
                                                            }
                                                        )
                                                    }
                                                    is ai.antigem.domain.model.StructuredBlock.FileDiff ->
                                                        ai.antigem.ui.components.FileDiffCard(sb)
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
                                        }
                                        is ChatFeedItem.AssistantBlock -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = if (feedItem.key in groupedStepKeys) 24.dp else 16.dp, end = 16.dp, top = if (feedItem.block is MarkdownBlock.AgentTool || feedItem.block is MarkdownBlock.AgentThought) 0.dp else 2.dp, bottom = if (feedItem.block is MarkdownBlock.AgentTool || feedItem.block is MarkdownBlock.AgentThought) 0.dp else 2.dp)
                                            ) {
                                                val isTool = feedItem.block is MarkdownBlock.AgentTool
                                                val blockView: @Composable () -> Unit = {
                                                    MarkdownBlockView(
                                                        block = feedItem.block,
                                                        onApproveTool = if (isTool) { { toolCall -> viewModel.approveAndExecuteTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onRejectTool = if (isTool) { { toolCall -> if (toolCall.toolType == ToolType.ASK_CHOICE) viewModel.cancelUserChoices(toolCall, feedItem.messageId) else viewModel.rejectTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onTerminateTool = if (isTool) { { toolCall -> viewModel.terminateRunningTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onSubmitChoices = if (isTool) { { toolCall, responses, summaryPayload -> viewModel.submitUserChoices(toolCall, feedItem.messageId, responses, summaryPayload) } } else null,
                                                        onSkipChoices = if (isTool) { { toolCall, responses -> viewModel.skipUserChoices(toolCall, feedItem.messageId, responses) } } else null
                                                    )
                                                }
                                                // Text is selectable per block: each list item has its own selection container, so a
                                                // selection never outlives the item when it scrolls away (one container spanning many
                                                // items crashed). Interactive blocks (tool cards, web views, media) keep their own gestures.
                                                val selectable = when (feedItem.block) {
                                                    is MarkdownBlock.Paragraph, is MarkdownBlock.Header, is MarkdownBlock.Bullet,
                                                    is MarkdownBlock.Numbered, is MarkdownBlock.Task, is MarkdownBlock.Blockquote,
                                                    is MarkdownBlock.Alert, is MarkdownBlock.Table -> true
                                                    else -> false
                                                }
                                                CompositionLocalProvider(ai.antigem.ui.components.LocalWebViewSlot provides feedItem.key) {
                                                    val quote = when (val block = feedItem.block) {
                                                        is MarkdownBlock.Paragraph -> block.text
                                                        is MarkdownBlock.Header -> block.text
                                                        is MarkdownBlock.Bullet -> block.text
                                                        is MarkdownBlock.Numbered -> block.text
                                                        is MarkdownBlock.Blockquote -> block.text
                                                        else -> null
                                                    }
                                                    if (!isReadOnlyChat && !quote.isNullOrBlank()) {
                                                        SwipeQuoteContent(quote, callbacks.onQuote) {
                                                            SelectionContainer { blockView() }
                                                        }
                                                    } else if (selectable) SelectionContainer { blockView() } else blockView()
                                                }
                                            }
                                        }
                                        // with the working animation on, the working row below replaces these dots
                                        // progress shows in the working row under the reply (the working animation is always on)
                                        is ChatFeedItem.AssistantTyping -> Unit
                                        is ChatFeedItem.AssistantFooter -> {
                                            AssistantMessageFooter(
                                                message = feedItem.message,
                                                // fades in where the working row fades out (no pop-in at the end of a turn)
                                                modifier = Modifier.animateItem(fadeInSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion), placementSpec = null, fadeOutSpec = null),
                                                canRetry = !isReadOnlyChat && state.currentConv?.siwcAccountId == null,
                                                onRetry = { targetMsg ->
                                                    viewModel.retryMessage(targetMsg.id)
                                                    callbacks.onUserSentMessage()
                                                },
                                                onViewRawPayload = { payloadJson ->
                                                    callbacks.onShowRawPayload(payloadJson)
                                                },
                                                onShowArtifacts = { callbacks.onOpenArtifactsDrawer() },
                                                artifactsCount = artifacts.size
                                            )
                                        }
                                        is ChatFeedItem.StreamingMessage -> {
                                            MessageBubble(
                                                message = feedItem.message,
                                                onApproveTool = { toolCall, msgId ->
                                                    viewModel.approveAndExecuteTerminalTool(toolCall, msgId)
                                                },
                                                onRejectTool = { toolCall, msgId ->
                                                    if (toolCall.toolType == ToolType.ASK_CHOICE) {
                                                        viewModel.cancelUserChoices(toolCall, msgId)
                                                    } else {
                                                        viewModel.rejectTerminalTool(toolCall, msgId)
                                                    }
                                                },
                                                onTerminateTool = { toolCall, msgId ->
                                                    viewModel.terminateRunningTerminalTool(toolCall, msgId)
                                                },
                                                onSubmitChoices = { toolCall, msgId, responses, summaryPayload ->
                                                    viewModel.submitUserChoices(toolCall, msgId, responses, summaryPayload)
                                                },
                                                onSkipChoices = { toolCall, msgId, responses ->
                                                    viewModel.skipUserChoices(toolCall, msgId, responses)
                                                },
                                                summarizingModelName = summarizingModelName,
                                                pendingQueuedUserMessage = pendingQueuedUserMessage,
                                                onShowArtifacts = { callbacks.onOpenArtifactsDrawer() },
                                                artifactsCount = artifacts.size
                                            )
                                        }
                                        }
                                    }

                                    if (showWorkingRow && !hasActiveExecutionGroup) {
                                        item(key = "working_spinner", contentType = "working_spinner") {
                                            ai.antigem.ui.components.AgentWorkingSpinner(
                                                compacting = isClaudeChat && claudeCompacting,
                                                // leaves in the frame the reply's footer arrives, which fades in in its place
                                                modifier = Modifier.animateItem(fadeInSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion), placementSpec = null, fadeOutSpec = null)
                                            )
                                        }
                                    }

                                    val backgroundCount = state.backgroundTaskCount
                                    if (backgroundCount != null && backgroundCount > 0) {
                                        item(key = "background_task_status", contentType = "background_task_status") {
                                            ai.antigem.ui.designsystem.DsCompactRow(
                                                title = "后台任务 · $backgroundCount",
                                                subtitle = if (callbacks.onOpenBackgroundTasks != null) "查看运行记录" else null,
                                                onClick = { callbacks.onOpenBackgroundTasks?.invoke() },
                                                enabled = callbacks.onOpenBackgroundTasks != null,
                                                leading = { Icon(DsRoundedIcons.Clock, null, modifier = Modifier.size(DsRoundedIcons.messageSize)) },
                                                trailing = if (callbacks.onOpenBackgroundTasks != null) {
                                                    { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) }
                                                } else null,
                                                modifier = Modifier.padding(horizontal = 16.dp)
                                            )
                                        }
                                    }

                                    // Bottom spacer to ensure scrolling reaches comfortably above the input box
                                    item(key = "bottom_anchor") {
                                        Spacer(modifier = Modifier.height(8.dp))
                                    }
                                }
                        }
                    }

                    if (messages.isNotEmpty()) {
                        MessageAnchorScrubber(
                            feedItems = feedItems, listState = listState,
                            onJump = { key ->
                                val index = feedItems.indexOfFirst { it.key == key }
                                if (index >= 0) {
                                    callbacks.onPauseFollowTail()
                                    scope.launch { listState.scrollToItem(index) }
                                }
                            },
                            modifier = Modifier.align(Alignment.CenterEnd)
                        )
                    }

                    // Floating Scroll Up / Scroll Down Button (Instant Movement)
                    val showUpArrow = showScrollButton && scrollDirection == ScrollDirection.UP && !isAtTop
                    val showDownArrow = showScrollButton && scrollDirection == ScrollDirection.DOWN && !isAtBottom
                    val isVisible = (showUpArrow || showDownArrow) && messages.isNotEmpty() && feedItems.size > 2
                                            
                    androidx.compose.animation.AnimatedVisibility(
                        visible = isVisible,
                        enter = AppMotion.Transitions.modalEnter(reducedMotion),
                        exit = AppMotion.Transitions.modalExit(reducedMotion),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp + bottomOverlayPadding)
                    ) {
                        Surface(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .clickable {
                                    callbacks.onHideScrollButton()
                                    scope.launch {
                                        if (showUpArrow) {
                                            listState.scrollToItem(0)
                                        } else {
                                            listState.scrollToItem(feedItems.size)
                                        }
                                    }
                                },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 6.dp,
                            shadowElevation = 6.dp,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.fillMaxSize()
                            ) {
                                Icon(
                                    imageVector = if (showUpArrow) DsRoundedIcons.ArrowUp else DsRoundedIcons.ArrowDown,
                                    contentDescription = if (showUpArrow) stringResource(R.string.chat_screen_jump_to_top) else stringResource(R.string.chat_screen_jump_to_bottom),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    }

                    // Floating Slash Commands & Skills Autocomplete Suggestions
                    val slash = slashTrigger
                    val slashIndex = slash?.index ?: -1
                    val isSlashActive = slash != null
                    val slashQuery = slash?.query ?: ""

                    // opening the "/" menu reads the agent's skills again (at most every 10 s), so ones added meanwhile show
                    var lastSlashRefresh by remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.cloudProjectId) { mutableStateOf(0L) }
                    LaunchedEffect(isSlashActive, currentConv?.id, currentConv?.workspaceUri, currentConv?.cloudProjectId) {
                        if (!isSlashActive) return@LaunchedEffect
                        val now = System.currentTimeMillis()
                        if (now - lastSlashRefresh < 10_000) return@LaunchedEffect
                        lastSlashRefresh = now
                        when {
                            isClaudeChat -> claudeBackend.refreshInfoForChat()
                            isCodexChat -> codexBackend.refreshSkills()
                            isOpenCodeChat -> openCodeBackend.refreshSlashCommands()
                            isAgyChat && systemConnectionState.isHubOnline -> SlashCommandsCache.refresh(agyHubUrl,
                                scope = SlashCommandsCache.Scope(
                                    agyHubUrl,
                                    currentConv?.id.orEmpty().takeIf {
                                        currentConv?.title != "New Chat" && conversations.any { conv -> conv.id == it }
                                    }.orEmpty(),
                                    currentConv?.workspaceUri.orEmpty().let {
                                        if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
                                    },
                                    currentConv?.cloudProjectId.orEmpty()
                                ))
                        }
                    }

                    val customCommands = ai.antigem.data.remote.CustomSlashCommands.commands.toList()
                    val slashSuggestions = remember(slashQuery, effectiveSlashCommands, isSlashActive, customCommands) {
                        if (!isSlashActive) emptyList()
                        else {
                            (ai.antigem.data.remote.PromptExpansion.baseSlashItems() + effectiveSlashCommands).filter { item ->
                                slashQuery.isBlank() ||
                                item.name.contains(slashQuery, ignoreCase = true) ||
                                item.command.removePrefix("/").contains(slashQuery, ignoreCase = true) ||
                                item.description.contains(slashQuery, ignoreCase = true)
                            }
                        }
                    }

                    // a Claude command that needs no argument runs on tap (when nothing else is typed and no turn runs)
                    val slashRunsOnTap: (SlashCommandItem) -> Boolean = { item ->
                        (isClaudeChat || (isCodexChat && item.type == "command")) && item.type != "app" && item.type != "plugin" && item.type != "custom" && item.argumentHint.isBlank() &&
                            (slash == null || slash.nothingBefore) && !isActivelyRunning && attachments.isEmpty()
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = slashSuggestions.isNotEmpty(),
                        enter = AppMotion.Transitions.expand(reducedMotion),
                        exit = AppMotion.Transitions.collapse(reducedMotion),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        SlashCommandOverlay(
                            items = slashSuggestions,
                            query = slashQuery,
                            runsOnTap = slashRunsOnTap,
                            onPick = { item ->
                                val before = inputState.text.substring(0, slashIndex)
                                val appCmd = if (isClaudeChat && item.type == "app") claudeBackend.appCommand(item.command) else null
                                val codexCmd = if (isCodexChat && item.type == "app") codexBackend.appCommand(item.command) else null
                                when {
                                    codexCmd != null -> {
                                        inputState.setTextAndPlaceCursorAtEnd(before)
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        handleCodexCommand(codexCmd)
                                    }
                                    appCmd != null -> {
                                        inputState.setTextAndPlaceCursorAtEnd(before)
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        handleClaudeCommand(appCmd)
                                    }
                                    slashRunsOnTap(item) -> {
                                        // e.g. /compact: Claude Code runs a command sent as a message
                                        val originKey = activeConversationKey
                                        viewModel.sendMessage(item.command) { result ->
                                            if (result == SendMessageResult.SUBMITTED) {
                                                callbacks.onUserSentMessage()
                                                viewModel.clearDraft(originKey)
                                                inputState.clearText()
                                                focusManager.clearFocus(force = true)
                                                keyboardController?.hide()
                                            }
                                        }
                                    }
                                    else -> {
                                        // "/plu:" and "/plu:<plugin>:" keep the picker open for the next level
                                        val newText = if (item.command.endsWith(":")) "$before${item.command}" else "$before${item.command} "
                                        inputState.setTextAndPlaceCursorAtEnd(newText)
                                    }
                                }
                            }
                        )
                    }

                    // Floating File Autocomplete Suggestions when user types @
                    val mention = mentionTrigger
                    val atIndex = mention?.index ?: -1
                    val isAtMentioning = mention != null
                    val atQuery = mention?.query ?: ""

                    // Nothing is loaded before an @mention: the bridge searches the project's files and folders by name
                    // (by path when the text has a "/") once something is typed. A new keystroke (or removing the @,
                    // sending, leaving) cancels the running search.
                    val mentionProjectPath = activeChatProject?.path
                    var fileSuggestions by remember { mutableStateOf<List<ai.antigem.data.files.ExplorerEntry>>(emptyList()) }
                    LaunchedEffect(isAtMentioning, atQuery, mentionProjectPath) {
                        if (!isAtMentioning || atQuery.isBlank() || mentionProjectPath.isNullOrBlank()) {
                            fileSuggestions = emptyList()
                            return@LaunchedEffect
                        }
                        delay(250) // wait for a pause in typing
                        fileSuggestions = ai.antigem.data.files.FileExplorerApi.searchFileNames(mentionProjectPath, atQuery, filesOnly = false)
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = fileSuggestions.isNotEmpty(),
                        enter = AppMotion.Transitions.expand(reducedMotion),
                        exit = AppMotion.Transitions.collapse(reducedMotion),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                            shadowElevation = 8.dp,
                            tonalElevation = 6.dp
                        ) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .padding(vertical = 4.dp)
                            ) {
                                items(fileSuggestions, key = { file -> file.path }) { file ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val newText = inputState.text.substring(0, atIndex) + "@${file.path} "
                                                inputState.setTextAndPlaceCursorAtEnd(newText)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (file.isDir) DsRoundedIcons.Folder else DsRoundedIcons.File,
                                            contentDescription = null,
                                            tint = AppColors.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = file.name,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = file.path,
                                            fontSize = 11.sp,
                                            color = Color.Gray,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Dynamic Bridge / Project / Model Initialization Banner
                AnimatedVisibility(
                    visible = isAgyChat && !bridgeStatusMessage.isNullOrBlank(),
                    enter = AppMotion.Transitions.expand(reducedMotion),
                    exit = AppMotion.Transitions.collapse(reducedMotion)
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 3.dp),
                        shape = RoundedCornerShape(AntiGemDesign.radii.md),
                        color = dsSoftSelectedFill(),
                        border = BorderStroke(
                            AntiGemDesign.borders.hairline,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                        )
                    ) {
                        DsLoadingRow(
                            label = bridgeStatusMessage ?: "",
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                        )
                    }
                }

                // Disconnection / Reconnecting Inline Banner (Compact, non-intrusive with Reconnect action)
                AnimatedVisibility(
                    visible = isAgyChat && (isServerOnline == false || isReconnecting) && messages.isNotEmpty(),
                    enter = AppMotion.Transitions.expand(reducedMotion),
                    exit = AppMotion.Transitions.collapse(reducedMotion)
                ) {
                    DsHintBanner(
                        text = if (isReconnecting) stringResource(R.string.chat_screen_connecting_to_antigravity) else stringResource(R.string.chat_screen_antigravity_disconnected),
                        icon = if (isReconnecting) DsRoundedIcons.Refresh else DsRoundedIcons.Disconnected,
                        tone = if (isReconnecting) DsStatusTone.NEUTRAL else DsStatusTone.DANGER,
                        actionLabel = if (!isReconnecting) stringResource(R.string.chat_screen_reconnect) else null,
                        onAction = if (!isReconnecting) { { viewModel.retryConnections() } } else null,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp)
                    )
                }

}
