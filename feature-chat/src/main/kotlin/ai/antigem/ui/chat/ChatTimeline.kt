@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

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
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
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
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.ChatTelemetryDialog
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.RawPayloadDialog
import ai.antigem.ui.components.TerminalInspectorDialog
import ai.antigem.ui.components.LocalTerminalDialog
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.settings.LocalToolsInstallDialog
import ai.antigem.data.local.LocalEnvironmentManager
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
import ai.antigem.ui.components.ConnectionStatusBadge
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
    val enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    val newChatAgent: ai.antigem.domain.model.AgentKind,
    val isFreshNewChat: Boolean,
    val isAgyChat: Boolean,
    val isClaudeChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isCodexChat: Boolean,
    val isPaseoChat: Boolean,
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val isInitialGracePeriod: Boolean,
    val isDevModeEnabled: Boolean,
    val isServerOnline: Boolean?,
    val isNetworkConnected: Boolean,
    val serverRestarting: Boolean,
    val agyNotInstalled: Boolean,
    val systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    val conversationError: String?,
    val agentEntries: List<ai.antigem.ui.agents.AgentStatusEntry>,
    val agyEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val openCodeEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val codexEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val claudeChatState: ai.antigem.data.agent.claude.ClaudeStatus,
    val claudeStatusError: String?,
    val openCodeState: ai.antigem.data.agent.opencode.OpenCodeState,
    val codexState: ai.antigem.data.agent.codex.CodexState,
    val paseoSubmissions: Map<String, PaseoSubmission>,
    val effectiveSlashCommands: List<SlashCommandItem>,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
    val isAtBottom: Boolean,
    val isAtTop: Boolean,
    val showScrollButton: Boolean,
    val showWorkingRow: Boolean,
    val isForeground: Boolean,
    val scrollDirection: ScrollDirection
)

@Stable
internal class ChatTimelineCallbacks(
    val pickAgent: (ai.antigem.domain.model.AgentKind) -> Unit,
    val openClaudeSetup: () -> Unit,
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit,
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit,
    val onOpenLocalServerOutput: () -> Unit,
    val onOpenClaudeLogin: () -> Unit,
    val onShowRawPayload: (String?) -> Unit,
    val onPendingMessageAction: (PendingMessageAction?) -> Unit,
    val onRestoreCheckpoint: (Pair<ChatMessage, CheckpointSummary>?) -> Unit,
    val onOpenArtifactsDrawer: () -> Unit,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onHideScrollButton: () -> Unit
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
    callbacks: ChatTimelineCallbacks
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend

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
    val enabledAgents = state.enabledAgents
    val newChatAgent = state.newChatAgent
    val isFreshNewChat = state.isFreshNewChat
    val isAgyChat = state.isAgyChat
    val isClaudeChat = state.isClaudeChat
    val isOpenCodeChat = state.isOpenCodeChat
    val isCodexChat = state.isCodexChat
    val isPaseoChat = state.isPaseoChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isActivelyRunning = state.isActivelyRunning
    val isLoadingConversation by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val isInitialGracePeriod = state.isInitialGracePeriod
    val isDevModeEnabled = state.isDevModeEnabled
    val isServerOnline = state.isServerOnline
    val isNetworkConnected = state.isNetworkConnected
    val serverRestarting = state.serverRestarting
    val agyNotInstalled = state.agyNotInstalled
    val systemConnectionState = state.systemConnectionState
    val conversationError = state.conversationError
    val agentEntries = state.agentEntries
    val agyEntry = state.agyEntry
    val openCodeEntry = state.openCodeEntry
    val codexEntry = state.codexEntry
    val claudeChatState = state.claudeChatState
    val claudeStatusError = state.claudeStatusError
    val openCodeState = state.openCodeState
    val codexState = state.codexState
    val paseoSubmissions = state.paseoSubmissions
    val effectiveSlashCommands = state.effectiveSlashCommands
    val slashTrigger = state.slashTrigger
    val mentionTrigger = state.mentionTrigger
    val isAtBottom = state.isAtBottom
    val isAtTop = state.isAtTop
    val showScrollButton = state.showScrollButton
    val showWorkingRow = state.showWorkingRow
    val reducedMotion = ai.antigem.theme.LocalReducedMotion.current
    val scrollDirection = state.scrollDirection

    val pickAgent = callbacks.pickAgent
    val openClaudeSetup = callbacks.openClaudeSetup
    val handleClaudeCommand = callbacks.handleClaudeCommand
    val handleCodexCommand = callbacks.handleCodexCommand
                Box(
                    modifier = modifier
                ) {
                    val sysStatus = systemConnectionState.status
                    val isServerInitializing = sysStatus == ai.antigem.data.remote.SystemStatus.STARTING || sysStatus == ai.antigem.data.remote.SystemStatus.ACQUIRING_CSRF || (sysStatus == ai.antigem.data.remote.SystemStatus.OFFLINE && isInitialGracePeriod)
                    val isServerStopped = sysStatus == ai.antigem.data.remote.SystemStatus.OFFLINE && !isInitialGracePeriod
                    val isExistingConversation = currentConv != null && currentConv?.title != "New Chat" &&
                        conversations.any { it.id == currentConv?.id }
                    // agy missing: the hub's "agy is not installed" error is also this chat's error, and an existing chat
                    // never finishes loading. Both step aside for the empty view's "not installed" card with Install.
                    val agyMissingHere = isAgyChat && agyNotInstalled
                    val isExistingChat = messages.isEmpty() && isExistingConversation && isLoadingConversation && !agyMissingHere
                    Log.d("CHAT_OPEN_DEBUG", "🖥️ [ChatScreen Render] convId=${currentConv?.id}, title='${currentConv?.title}', isLoading=$isLoadingConversation, isExisting=$isExistingChat, msgCount=${messages.size}, error=$conversationError, isServerStopped=$isServerStopped")

                    if (isAgyChat && isServerStopped && messages.isEmpty()) {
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
                                // Subtle centered AntiGem brand watermark + muted wordmark (Grok-inspired minimalism)
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.padding(bottom = 26.dp)
                                ) {
                                    ai.antigem.ui.components.AgentBrandLogo(
                                        agent = ai.antigem.domain.model.AgentKind.AGY,
                                        size = 44.dp,
                                        tone = ai.antigem.ui.components.BrandLogoTone.AdaptiveMonochrome,
                                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                                        contentDescription = "AntiGem"
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text(
                                        text = "AntiGem",
                                        fontSize = 23.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = (-0.4).sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                                        textAlign = TextAlign.Center
                                    )
                                }

                                if (isFreshNewChat) {
                                    ai.antigem.ui.components.AgentPicker(
                                        selected = currentConv?.agent ?: newChatAgent,
                                        onSelect = pickAgent,
                                        modifier = Modifier.padding(bottom = 24.dp),
                                        agents = enabledAgents,
                                        statusColors = agentEntries.associate { it.agent to it.color }
                                    )
                                }
                                ai.antigem.ui.components.ServerStoppedPromptCard()
                            }
                        }
                    } else if (isAgyChat && isServerInitializing && messages.isEmpty()) {
                        if (isFreshNewChat && enabledAgents.size > 1) {
                            // a new chat keeps its agent picker while Antigravity starts (Claude can be picked and used
                            // meanwhile); before, the whole view was replaced and the picker vanished until the hub was up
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
                                    ai.antigem.ui.components.AgentPicker(
                                        selected = currentConv?.agent ?: newChatAgent,
                                        onSelect = pickAgent,
                                        modifier = Modifier.padding(bottom = 20.dp),
                                        agents = enabledAgents,
                                        statusColors = agentEntries.associate { it.agent to it.color }
                                    )
                                    ai.antigem.ui.components.EngineWarmingUpView()
                                }
                            }
                        } else {
                            ai.antigem.ui.components.EngineWarmingUpView()
                        }
                    } else if (!conversationError.isNullOrBlank() && messages.isEmpty() && (isExistingConversation || currentConv != null) && !agyMissingHere) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.CloudOff,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.chat_screen_unable_to_load_chat),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            SelectionContainer {
                                Text(
                                    text = conversationError ?: stringResource(R.string.chat_screen_failed_to_load_conversation_messages),
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.9f),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 16.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(
                                onClick = {
                                    val convId = currentConv?.id
                                    if (!convId.isNullOrBlank()) {
                                        viewModel.selectConversation(convId)
                                    } else {
                                        viewModel.retryConnections()
                                    }
                                },
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.chat_screen_retry), fontSize = 13.5.sp)
                            }
                        }
                    } else if (isExistingChat) {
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
                                // Subtle centered AntiGem brand watermark + muted wordmark (Grok-inspired minimalism)
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.padding(bottom = 26.dp)
                                ) {
                                    ai.antigem.ui.components.AgentBrandLogo(
                                        agent = ai.antigem.domain.model.AgentKind.AGY,
                                        size = 44.dp,
                                        tone = ai.antigem.ui.components.BrandLogoTone.AdaptiveMonochrome,
                                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                                        contentDescription = "AntiGem"
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text(
                                        text = "AntiGem",
                                        fontSize = 23.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = (-0.4).sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                                        textAlign = TextAlign.Center
                                    )
                                }

                                if (!isNetworkConnected) {
                                    ai.antigem.ui.components.NewChatOfflinePromptCard(
                                        modifier = Modifier.padding(bottom = 20.dp)
                                    )
                                }

                                if (isClaudeChat && claudeChatState != ai.antigem.data.agent.claude.ClaudeStatus.READY) {
                                    ai.antigem.ui.claude.ClaudeStatusPrompt(
                                        state = claudeChatState,
                                        error = claudeStatusError,
                                        onSignIn = { callbacks.onOpenClaudeLogin() },
                                        onSetup = openClaudeSetup,
                                        onRestartServer = { ai.antigem.data.local.LocalServerManager.restartServer(context) },
                                        onRetry = { viewModel.claudeAccount.refreshStatus() },
                                        onServerLogs = { callbacks.onOpenLocalServerOutput() },
                                        serverStarting = serverRestarting
                                    )
                                } else if (isOpenCodeChat && openCodeState != ai.antigem.data.agent.opencode.OpenCodeState.READY) {
                                    ai.antigem.ui.agents.AgentSetupPrompt(
                                        agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                                        title = when (openCodeState) {
                                            ai.antigem.data.agent.opencode.OpenCodeState.CHECKING -> stringResource(R.string.main_ui_starting_opencode)
                                            ai.antigem.data.agent.opencode.OpenCodeState.NOT_INSTALLED -> stringResource(R.string.main_ui_opencode_is_not_installed)
                                            else -> stringResource(R.string.main_ui_opencode_is_unavailable)
                                        },
                                        message = if (openCodeState == ai.antigem.data.agent.opencode.OpenCodeState.CHECKING)
                                            stringResource(R.string.main_ui_waiting_for_the_server_to_come_up)
                                        else openCodeEntry?.detail ?: openCodeEntry?.label ?: openCodeState.label,
                                        statusColor = openCodeEntry?.color,
                                        actionLabel = openCodeEntry?.action?.label,
                                        onAction = { openCodeEntry?.action?.onClick?.invoke() },
                                        secondaryLabel = if (openCodeState == ai.antigem.data.agent.opencode.OpenCodeState.CHECKING) null else stringResource(R.string.agent_status_ui_server_logs),
                                        onSecondary = { callbacks.onOpenLocalServerOutput() }
                                    )
                                } else if (isCodexChat && codexState != ai.antigem.data.agent.codex.CodexState.READY) {
                                    ai.antigem.ui.agents.AgentSetupPrompt(
                                        agent = ai.antigem.domain.model.AgentKind.CODEX,
                                        title = when (codexState) {
                                            ai.antigem.data.agent.codex.CodexState.CHECKING -> stringResource(R.string.main_ui_starting_codex)
                                            ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED -> stringResource(R.string.main_ui_codex_is_not_installed)
                                            ai.antigem.data.agent.codex.CodexState.SIGNED_OUT -> stringResource(R.string.main_ui_sign_in_to_codex)
                                            else -> stringResource(R.string.main_ui_codex_is_unavailable)
                                        },
                                        message = if (codexState == ai.antigem.data.agent.codex.CodexState.CHECKING)
                                            stringResource(R.string.main_ui_waiting_for_the_server_to_come_up)
                                        else codexEntry?.detail ?: codexEntry?.label ?: codexState.label,
                                        statusColor = codexEntry?.color,
                                        actionLabel = codexEntry?.action?.label,
                                        onAction = { codexEntry?.action?.onClick?.invoke() },
                                        secondaryLabel = if (codexState == ai.antigem.data.agent.codex.CodexState.CHECKING) null else stringResource(R.string.agent_status_ui_server_logs),
                                        onSecondary = { callbacks.onOpenLocalServerOutput() }
                                    )
                                } else if (isAgyChat && agyNotInstalled) {
                                    ai.antigem.ui.agents.AgentSetupPrompt(
                                        agent = ai.antigem.domain.model.AgentKind.AGY,
                                        title = stringResource(R.string.upgrade_201_chat_antigravity_not_installed_title),
                                        message = agyEntry?.detail ?: stringResource(R.string.upgrade_201_chat_antigravity_not_installed_yet),
                                        statusColor = agyEntry?.color,
                                        actionLabel = agyEntry?.action?.label,
                                        onAction = { agyEntry?.action?.onClick?.invoke() },
                                        secondaryLabel = stringResource(R.string.agent_status_ui_server_logs),
                                        onSecondary = { callbacks.onOpenLocalServerOutput() }
                                    )
                                } else when (if (isPaseoChat || isClaudeChat || isOpenCodeChat || isCodexChat) null else systemConnectionState.status) {
                                    ai.antigem.data.remote.SystemStatus.CHECKING_AUTH -> {
                                        ai.antigem.ui.components.NewChatCheckingAuthPromptCard()
                                    }
                                    ai.antigem.data.remote.SystemStatus.UNAUTHENTICATED -> {
                                        if (isNetworkConnected) {
                                            ai.antigem.ui.components.NewChatSignInPromptCard(
                                                onSignInClick = { viewModel.loginToAgyHub(force = true) }
                                            )
                                        }
                                    }
                                    else -> {
                                        Text(
                                            text = stringResource(R.string.chat_screen_how_can_i_help_you_today),
                                            fontSize = 22.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = stringResource(R.string.chat_screen_ask_a_question_brainstorm_ideas_or_start),
                                            fontSize = 14.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                            textAlign = TextAlign.Center
                                        )
                                    }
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

                        CompositionLocalProvider(
                            androidx.compose.ui.platform.LocalDensity provides customDensity,
                            ai.antigem.ui.components.LocalQuestionPanelActive provides true,
                            ai.antigem.ui.components.LocalChatWebViewCache provides chatWebViewCache
                        ) {
                                // iOS-style vertical bounce at the top and bottom (also for a short chat that cannot scroll);
                                // only this list: code blocks and other sideways scrollers keep Android's own edge effect
                                val chatBounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize().then(chatBounce.modifier),
                                    contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp),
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
                                        is ChatFeedItem.Divider -> ai.antigem.ui.components.WaveDivider(label = feedItem.label)
                                        is ChatFeedItem.User -> {
                                            val msgIndex = messages.indexOfFirst { it.id == feedItem.message.id }
                                            val willDeleteOutput = msgIndex < messages.lastIndex
                                            val submission = paseoSubmissions[feedItem.message.id]
                                                ?.takeIf { pending -> canonicalMessages.none { it.id == pending.id } }
                                            UserMessageBubble(
                                                message = feedItem.message,
                                                isLastUserMessage = true,
                                                isDevModeEnabled = isDevModeEnabled,
                                                canEdit = !isReadOnlyChat && submission == null,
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
                                                    .padding(horizontal = 16.dp, vertical = 2.dp)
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
                                                    .padding(horizontal = 16.dp, vertical = 3.dp)
                                            ) {
                                                ai.antigem.ui.components.TurnExecutionSummaryCard(
                                                    summaryText = "",
                                                    stepCount = feedItem.count,
                                                    categoryCounts = feedItem.categoryCounts,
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
                                                    .padding(horizontal = 16.dp, vertical = 3.dp)
                                            ) {
                                                when (val sb = feedItem.block) {
                                                    is ai.antigem.domain.model.StructuredBlock.PlanProgress ->
                                                        ai.antigem.ui.components.PlanProgressCard(sb)
                                                    is ai.antigem.domain.model.StructuredBlock.SubagentActivity ->
                                                        ai.antigem.ui.components.SubagentActivityCard(
                                                            block = sb,
                                                            onOpenChild = { childId -> viewModel.selectConversation(childId) }
                                                        )
                                                    is ai.antigem.domain.model.StructuredBlock.FileDiff ->
                                                        ai.antigem.ui.components.FileDiffCard(sb)
                                                    is ai.antigem.domain.model.StructuredBlock.ArtifactDelivery ->
                                                        ai.antigem.ui.components.ArtifactDeliveryCard(
                                                            block = sb,
                                                            onOpenUri = { callbacks.onOpenArtifactsDrawer() }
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
                                                    .padding(horizontal = 16.dp, vertical = 2.dp)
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
                                                    if (selectable) SelectionContainer { blockView() } else blockView()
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
                                                modifier = Modifier.animateItem(fadeInSpec = AppMotion.standardTween(reducedMotion = reducedMotion), placementSpec = null, fadeOutSpec = null),
                                                canRetry = !isReadOnlyChat,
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
                                                showWaitingIndicator = state.isForeground && !showWorkingRow,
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
                                                canRetry = !isReadOnlyChat,
                                                onShowArtifacts = { callbacks.onOpenArtifactsDrawer() },
                                                artifactsCount = artifacts.size
                                            )
                                        }
                                        }
                                    }

                                    if (showWorkingRow) {
                                        item(key = "working_spinner", contentType = "working_spinner") {
                                            ai.antigem.ui.components.AgentWorkingSpinner(
                                                color = if (isClaudeChat) ai.antigem.ui.components.ClaudeAccent else if (isOpenCodeChat) ai.antigem.ui.components.OpenCodeAccent else if (isCodexChat) ai.antigem.ui.components.CodexAccent else ai.antigem.ui.components.AgyAccent,
                                                compacting = isClaudeChat && claudeCompacting,
                                                // leaves in the frame the reply's footer arrives, which fades in in its place
                                                modifier = Modifier.animateItem(fadeInSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion), placementSpec = null, fadeOutSpec = null)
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

                    // Floating Scroll Up / Scroll Down Button (Instant Movement)
                    val showUpArrow = showScrollButton && scrollDirection == ScrollDirection.UP && !isAtTop
                    val showDownArrow = showScrollButton && scrollDirection == ScrollDirection.DOWN && !isAtBottom
                    val isVisible = (showUpArrow || showDownArrow) && messages.isNotEmpty() && feedItems.size > 2
                                            
                    androidx.compose.animation.AnimatedVisibility(
                        visible = isVisible,
                        enter = AppMotion.Transitions.modalEnter(reducedMotion),
                        exit = AppMotion.Transitions.modalExit(reducedMotion),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 12.dp)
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
                                    imageVector = if (showUpArrow) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                    contentDescription = if (showUpArrow) stringResource(R.string.chat_screen_jump_to_top) else stringResource(R.string.chat_screen_jump_to_bottom),
                                    tint = AppColors.primary,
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
                    var lastSlashRefresh by remember { mutableStateOf(0L) }
                    LaunchedEffect(isSlashActive) {
                        if (!isSlashActive) return@LaunchedEffect
                        val now = System.currentTimeMillis()
                        if (now - lastSlashRefresh < 10_000) return@LaunchedEffect
                        lastSlashRefresh = now
                        when {
                            isClaudeChat -> claudeBackend.refreshInfoForChat()
                            isCodexChat -> codexBackend.refreshSkills()
                            isOpenCodeChat -> openCodeBackend.refreshSlashCommands()
                            systemConnectionState.isHubOnline -> SlashCommandsCache.refresh(agyHubUrl)
                        }
                    }

                    // `/plu:` browses custom AntiGem plugins and their skills; custom commands join the normal list
                    val customCommands = ai.antigem.data.remote.CustomSlashCommands.commands.toList()
                    val installedPlugins = ai.antigem.ui.browser.BrowserExtensionManager.instance.extensions.toList()
                    val slashSuggestions = remember(slashQuery, effectiveSlashCommands, isSlashActive, customCommands, installedPlugins) {
                        if (!isSlashActive) emptyList()
                        else if (slashQuery.startsWith("plu:", ignoreCase = true)) ai.antigem.data.remote.PromptExpansion.pluginSuggestions(slashQuery.substring(4))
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
                                            imageVector = if (file.isDir) Icons.Default.Folder else Icons.Default.Description,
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
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
                        border = BorderStroke(1.dp, AppColors.primary.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 2.dp,
                                color = AppColors.primary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = bridgeStatusMessage ?: "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                // Disconnection / Reconnecting Inline Banner (Compact, non-intrusive with Reconnect action)
                AnimatedVisibility(
                    visible = isAgyChat && (isServerOnline == false || isReconnecting) && messages.isNotEmpty(),
                    enter = AppMotion.Transitions.expand(reducedMotion),
                    exit = AppMotion.Transitions.collapse(reducedMotion)
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 3.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = if (isReconnecting) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f) else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, if (isReconnecting) MaterialTheme.colorScheme.outline.copy(alpha = 0.2f) else MaterialTheme.colorScheme.error.copy(alpha = 0.25f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f, fill = false)
                            ) {
                                if (isReconnecting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .background(MaterialTheme.colorScheme.error, CircleShape)
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (isReconnecting) stringResource(R.string.chat_screen_connecting_to_antigravity) else stringResource(R.string.chat_screen_antigravity_disconnected),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isReconnecting) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!isReconnecting) {
                                TextButton(
                                    onClick = { viewModel.retryConnections() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.chat_screen_reconnect),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }

}
