@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.animation.core.tween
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
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.drawer.ChatHistoryDrawer
import ai.antigem.ui.models.ModelSelectorBottomSheet
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.UserMessageBubble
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
import ai.antigem.domain.model.Conversation


/**
 * Chat history navigation drawer host.
 */
@Composable
internal fun ChatHistoryDrawerHost(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    listState: LazyListState,
    conversations: List<Conversation>,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    currentConv: Conversation?,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    conversationError: String?,
    isActivelyRunning: Boolean,
    feedItems: List<ChatFeedItem>,
    onOpenSettings: () -> Unit,
    onOpenPaseoSettings: () -> Unit,
    onOpenAccounts: () -> Unit,
    onOpenProjects: () -> Unit = {},
    onOpenProjectInstructions: (String) -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    isAtBottom: Boolean,
    onClearConversationBackStack: () -> Unit,
    onRemoveConversationFromBackStack: (String) -> Unit,
    isVisible: Boolean,
) {
    val navigationBarReporter = rememberChatHistoryNavigationBarReporter(drawerState, isVisible)
    val activeInstances by viewModel.activeInstances.collectAsStateWithLifecycle()
    val isConversationsLoading by viewModel.isConversationsLoading.collectAsStateWithLifecycle()
    val hasReceivedInitialSync by viewModel.hasReceivedInitialSync.collectAsStateWithLifecycle()
    val groupChatsByWorkspace by viewModel.groupChatsByWorkspace.collectAsStateWithLifecycle()
    val showArchivedChats by viewModel.showArchivedChats.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    var nativeMoveReview by remember(openCodeBackend) {
        mutableStateOf<ai.antigem.data.agent.opencode.OpenCodeChatBackend.NativeMoveReview?>(null)
    }
    var nativeMoveBusy by remember(openCodeBackend) { mutableStateOf(false) }
    nativeMoveReview?.let { review ->
        ai.antigem.ui.designsystem.DsConfirmDialog(
            title = "移动 OpenCode 会话",
            message = "会话：${review.title.ifBlank { review.id }}\n源目录：${review.source}\n目标目录：${review.destination}" +
                "\n由 OpenCode 在原生执行边界移动会话，源目录的项目文件和快照不会搬运。关联子会话由 OpenCode 尝试移动，需分别确认结果。",
            confirmLabel = "移动", dismissLabel = "取消",
            confirmEnabled = !nativeMoveBusy,
            onDismiss = { nativeMoveReview = null },
            onConfirm = {
                nativeMoveReview = null
                if (!nativeMoveBusy) {
                    nativeMoveBusy = true
                    scope.launch {
                        try {
                            val confirmed = openCodeBackend.confirmNativeMove(review).getOrThrow()
                            AppToastHelper.showToast(
                                if (confirmed) "根会话已移动，请检查关联子会话。" else "移动已接收，请检查历史和原生待处理任务。",
                                ChatToastType.INFO
                            )
                        } catch (failure: Exception) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            AppToastHelper.showToast("移动未确认：${failure.message}。请刷新历史，不会自动重试。", ChatToastType.ERROR)
                        } finally { nativeMoveBusy = false }
                    }
                }
            }
        )
    }
    fun prepareHistoryNavigation() {
        saveVisibleConversationScroll(currentConv?.id, feedItems.isNotEmpty(), listState, isAtBottom)
        onClearConversationBackStack()
    }

    val runStates by viewModel.activeRunStates.collectAsState()
    val paseoConfig by viewModel.paseoBackend.connectionConfig.collectAsState()
    val paseoAgents by viewModel.paseoBackend.conversations.collectAsState()
    val paseoConnected by viewModel.paseoBackend.connected.collectAsState()
    val paseoDirectoryReady by viewModel.paseoBackend.teamDirectoryReady.collectAsState()
    val paseoError by viewModel.paseoBackend.error.collectAsState()
    val acpForkSessions by viewModel.acpBackend.sessions.collectAsState()
    val openCodeConnected by viewModel.openCodeBackend.focusedEventStreamConnected.collectAsStateWithLifecycle()
    val openCodeChildren by viewModel.openCodeBackend.childInteractions.collectAsStateWithLifecycle()
    val dshConnected by viewModel.dshBackend.connected.collectAsStateWithLifecycle()
    val connectedAcpIds = remember(acpForkSessions) {
        acpForkSessions.keys.filterTo(HashSet()) { id ->
            acpForkSessions[id]?.let { it.connected && !it.connecting } == true
        }
    }
    val unavailableNativeAgents = remember(openCodeConnected, dshConnected) {
        buildSet {
            if (!openCodeConnected) add(AgentKind.OPENCODE)
            if (!dshConnected) add(AgentKind.DSH)
        }
    }
    val openCodeChildWaits = remember(openCodeConnected, openCodeChildren) {
        if (!openCodeConnected) emptyMap() else buildMap {
            for (child in openCodeChildren) {
                if (child.needsApproval) put(child.sessionId, AgentRunPhase.WAITING_APPROVAL)
                else if (child.needsInput) put(child.sessionId, AgentRunPhase.WAITING_INPUT)
            }
        }
    }
    val enabledAcpProviders by viewModel.acpProviders.collectAsStateWithLifecycle()
    var handoffTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    var handoffBusy by remember { mutableStateOf(false) }
    var showUnifiedHistory by remember { mutableStateOf(false) }
    val historyContext = LocalContext.current
    handoffTarget?.let { (sourceId, sourceTitle, sourceAgentKey) ->
        CrossEngineHandoffDialog(
            sourceTitle = sourceTitle,
            sourceAgentKey = sourceAgentKey,
            enabledAgents = enabledAgents,
            enabledAcpProviders = enabledAcpProviders.filter { it.enabled },
            busy = handoffBusy,
            onSelectTarget = { targetAgent, targetAcp ->
                if (!handoffBusy) {
                    handoffBusy = true
                    scope.launch {
                        try {
                            prepareHistoryNavigation()
                            viewModel.handoffConversationToEngine(
                                conversationId = sourceId,
                                title = sourceTitle,
                                sourceAgent = sourceAgentKey,
                                targetAgent = targetAgent,
                                targetAcpProvider = targetAcp,
                            ).onSuccess {
                                handoffTarget = null
                                showUnifiedHistory = false
                                drawerState.close()
                                val targetName = targetAcp?.let { "ACP · ${it.name.ifBlank { it.id }}" } ?: agentKindDisplayName(targetAgent)
                                AppToastHelper.showToast(historyContext.getString(R.string.thread_history_handoff_ready, targetName), ChatToastType.SUCCESS)
                            }.onFailure { err ->
                                AppToastHelper.showToast(err.message ?: historyContext.getString(R.string.thread_history_handoff_failed), ChatToastType.ERROR)
                            }
                        } finally {
                            handoffBusy = false
                        }
                    }
                }
            },
            onDismiss = { handoffTarget = null },
        )
    }
    if (showUnifiedHistory) {
        UnifiedHistoryBrowserDialog(
            onAttachReference = { summary ->
                scope.launch {
                    viewModel.attachThreadReference(
                        threadId = summary.id,
                        title = summary.title,
                        sourceAgent = summary.primaryAgent,
                    ).onSuccess {
                        showUnifiedHistory = false
                        drawerState.close()
                        AppToastHelper.showToast(historyContext.getString(R.string.thread_history_reference_attached,
                            summary.title.ifBlank { historyContext.getString(R.string.thread_history_fallback) }), ChatToastType.SUCCESS)
                    }.onFailure { err ->
                        AppToastHelper.showToast(err.message ?: historyContext.getString(R.string.thread_history_reference_failed), ChatToastType.ERROR)
                    }
                }
            },
            onRequestHandoff = { summary ->
                handoffTarget = Triple(summary.id, summary.title, summary.primaryAgent)
            },
            onDismiss = { showUnifiedHistory = false },
        )
    }
            ChatHistoryDrawer(
                modifier = navigationBarReporter,
                drawerState = drawerState,
                conversations = conversations,
                canForkAcp = { id -> id in acpForkSessions && viewModel.acpBackend.canFork(id) },
                paseoEnabled = paseoConfig.enabled,
                paseoAgents = paseoAgents,
                paseoConnected = paseoConnected,
                paseoDirectoryReady = paseoDirectoryReady,
                paseoError = paseoError,
                onRefreshTeams = viewModel.paseoBackend::refresh,
                onOpenPaseoSettings = { onOpenPaseoSettings(); scope.launch { drawerState.close() } },
                onNewTeamChat = {
                    val agent = enabledAgents.firstOrNull { ai.antigem.data.agent.paseo.teamProviderId(it) != null }
                    if (agent == null) onOpenPaseoSettings() else {
                        prepareHistoryNavigation()
                        viewModel.startNewChat(agent)
                    }
                    scope.launch { drawerState.close() }
                },
                enabledAgents = enabledAgents,
                currentConversationId = currentConv?.id,
                runStates = runStates,
                connectedAcpIds = connectedAcpIds,
                unavailableNativeAgents = unavailableNativeAgents,
                openCodeChildWaits = openCodeChildWaits,
                activeInstances = activeInstances,
                isLoading = isConversationsLoading,
                hasReceivedInitialSync = hasReceivedInitialSync,
                systemConnectionState = systemConnectionState,
                errorMessage = conversationError,
                isStreaming = isActivelyRunning,
                groupByWorkspace = groupChatsByWorkspace,
                showArchived = showArchivedChats,
                onToggleShowArchived = { viewModel.setShowArchivedChats(it) },
                onRetry = { viewModel.retryConnections() },
                isOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
                onSelectConversation = { id ->
                    prepareHistoryNavigation()
                    viewModel.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onNewChat = {
                    prepareHistoryNavigation()
                    viewModel.startNewChat()
                    scope.launch { drawerState.close() }
                },
                onDeleteConversation = { id ->
                    ConversationScrollCache.clear(id)
                    onRemoveConversationFromBackStack(id)
                    viewModel.deleteConversation(id)
                },
                onForkConversation = { id ->
                    onClearConversationBackStack()
                    viewModel.forkConversation(id)
                    scope.launch { drawerState.close() }
                },
                onHandoffConversation = { conv ->
                    val sourceKey = conv.acpProvider?.takeIf { it.isNotBlank() }?.let { "acp:$it" }
                        ?: conv.agent.name.lowercase()
                    handoffTarget = Triple(conv.id, conv.title, sourceKey)
                },
                onOpenUnifiedHistory = if (!AuthPreferences.isRemoteEndpoint()) {
                    { showUnifiedHistory = true }
                } else null,
                onTerminateInstance = { id ->
                    viewModel.terminateInstance(id)
                },
                onClose = { scope.launch { drawerState.close() } },
                onAccounts = { onOpenAccounts() },
                // The project picker is a modal over the drawer, not a chat navigation action.
                onProjects = onOpenProjects,
                onOpenProjectInstructions = { workspacePath ->
                    scope.launch { drawerState.close() }
                    onOpenProjectInstructions(workspacePath)
                },
                onTerminal = {
                    scope.launch { drawerState.close() }
                    onNavigateToTerminal()
                },
                onFiles = onNavigateToFiles?.let { openFiles ->
                    {
                        scope.launch { drawerState.close() }
                        openFiles()
                    }
                },
                onOpenSettings = {
                    onOpenSettings()
                    scope.launch { drawerState.close() }
                },
                agyEnabled = ai.antigem.domain.model.AgentKind.AGY in enabledAgents,
                claudeActions = remember(viewModel) {
                    ai.antigem.ui.drawer.ClaudeDrawerActions(
                        loadMessages = { id ->
                            val acp = viewModel.acpBackend.sessions.value[id]
                            if (acp != null) acp.transcript.messages
                            else if (viewModel.paseoBackend.conversations.value.any { it.id == id }) viewModel.loadPaseoMessages(id)
                            else if (viewModel.openCodeBackend.conversations.value.any { it.id == id }) viewModel.loadOpenCodeMessages(id)
                            else if (viewModel.codexBackend.conversations.value.any { it.id == id }) viewModel.loadCodexMessages(id)
                            else if (viewModel.dshBackend.conversations.value.any { it.id == id }) viewModel.loadDshMessages(id)
                            else viewModel.loadClaudeMessages(id)
                        },
                        rename = { id, title -> viewModel.renameConversation(id, title) },
                        archive = { id, archived -> viewModel.setConversationArchived(id, archived) },
                        restart = { id, onDone -> viewModel.claudeBackend.restartChat(id, onDone) },
                        exportOpenCode = viewModel.openCodeBackend::exportNativeSession,
                        moveOpenCode = { id ->
                            if (!nativeMoveBusy && nativeMoveReview == null) {
                                nativeMoveBusy = true
                                scope.launch {
                                    try {
                                        nativeMoveReview = openCodeBackend.prepareNativeMove(id).getOrThrow()
                                    } catch (failure: Exception) {
                                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                                        AppToastHelper.showToast(failure.message ?: "无法审阅会话移动。", ChatToastType.ERROR)
                                    } finally { nativeMoveBusy = false }
                                }
                            }
                        },
                        markUnread = { id ->
                            scope.launch {
                                viewModel.dshBackend.markSessionUnread(id).onFailure { failure ->
                                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                                    AppToastHelper.showToast(failure.message ?: "无法标记为未读。", ChatToastType.ERROR)
                                }
                            }
                        }
                    )
                }
            )
}
