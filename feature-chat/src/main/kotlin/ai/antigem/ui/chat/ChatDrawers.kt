@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.cloud.cloudProjectsSection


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
    activeInstances: List<ai.antigem.data.remote.AgyActiveInstance>,
    isConversationsLoading: Boolean,
    hasReceivedInitialSync: Boolean,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    conversationError: String?,
    isActivelyRunning: Boolean,
    groupChatsByWorkspace: Boolean,
    showArchivedChats: Boolean,
    feedItems: List<ChatFeedItem>,
    onOpenSettings: () -> Unit,
    onOpenPaseoSettings: () -> Unit,
    onOpenAccounts: () -> Unit,
    onOpenProjects: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    isAtBottom: Boolean,
    onClearConversationBackStack: () -> Unit,
    onRemoveConversationFromBackStack: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    val importContext = LocalContext.current
    var nativeImportReview by remember(openCodeBackend) {
        mutableStateOf<ai.antigem.data.agent.opencode.OpenCodeChatBackend.NativeImportReview?>(null)
    }
    var nativeImportBusy by remember(openCodeBackend) { mutableStateOf(false) }
    val nativeImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !nativeImportBusy) {
            nativeImportBusy = true
            scope.launch {
                try {
                    val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val limit = 16 * 1024 * 1024
                        val stream = importContext.contentResolver.openInputStream(uri) ?: error("无法打开归档文件。")
                        stream.use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= limit) { "归档超过 16 MiB 上限。" }
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray().toString(Charsets.UTF_8)
                        }
                    }
                    nativeImportReview = openCodeBackend.prepareNativeImport(text).getOrThrow()
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    AppToastHelper.showToast(failure.message ?: "无法读取 OpenCode 归档。", ChatToastType.ERROR)
                } finally { nativeImportBusy = false }
            }
        }
    }
    nativeImportReview?.let { review ->
        ai.antigem.ui.designsystem.DsConfirmDialog(
            title = "导入 OpenCode 原生会话",
            message = "目标项目：${review.directory}\n会话：${review.title.ifBlank { review.id }}\n消息记录：${review.messageCount}" +
                (review.parentId?.let { "\n需要先导入父会话：$it" } ?: "") +
                (if (review.carriesPermissions) "\n归档含会话权限配置，仅导入可信来源。" else "") +
                "\n脱敏文本无法还原，工作区文件及快照不随会话恢复。已有同 ID 会话不会覆盖。",
            confirmLabel = "导入", dismissLabel = "取消",
            confirmEnabled = !nativeImportBusy,
            onDismiss = { nativeImportReview = null },
            onConfirm = {
                nativeImportReview = null
                if (!nativeImportBusy) {
                    nativeImportBusy = true
                    scope.launch {
                        try {
                            openCodeBackend.confirmNativeImport(review).getOrThrow()
                            AppToastHelper.showToast("原生会话已导入，正在刷新历史。", ChatToastType.SUCCESS)
                        } catch (failure: Exception) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            AppToastHelper.showToast("导入未确认：${failure.message}。请检查历史，不会自动重试。", ChatToastType.ERROR)
                        } finally { nativeImportBusy = false }
                    }
                }
            }
        )
    }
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
    val runStates by viewModel.activeRunStates.collectAsState()
    val paseoAgents by viewModel.paseoBackend.conversations.collectAsState()
    val paseoConnected by viewModel.paseoBackend.connected.collectAsState()
    val paseoDirectoryReady by viewModel.paseoBackend.teamDirectoryReady.collectAsState()
    val paseoError by viewModel.paseoBackend.error.collectAsState()
    val acpForkSessions by viewModel.acpBackend.sessions.collectAsState()
            ChatHistoryDrawer(
                drawerState = drawerState,
                conversations = conversations,
                onImportOpenCode = if (!nativeImportBusy && nativeImportReview == null &&
                    ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents) {
                    { nativeImportPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                } else null,
                canForkAcp = { id -> id in acpForkSessions && viewModel.acpBackend.canFork(id) },
                paseoAgents = paseoAgents,
                paseoConnected = paseoConnected,
                paseoDirectoryReady = paseoDirectoryReady,
                paseoError = paseoError,
                onRefreshTeams = viewModel.paseoBackend::refresh,
                onOpenPaseoSettings = { onOpenPaseoSettings(); scope.launch { drawerState.close() } },
                onNewTeamChat = {
                    val agent = enabledAgents.firstOrNull { ai.antigem.data.agent.paseo.teamProviderId(it) != null }
                    if (agent == null) onOpenPaseoSettings() else {
                        val currentId = currentConv?.id
                        if (!currentId.isNullOrBlank() && feedItems.isNotEmpty()) {
                            ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                        }
                        onClearConversationBackStack()
                        viewModel.startNewChat(agent)
                    }
                    scope.launch { drawerState.close() }
                },
                enabledAgents = enabledAgents,
                currentConversationId = currentConv?.id,
                runStates = runStates,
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
                    Log.d("CHAT_OPEN_DEBUG", "🎯 [ChatScreen] User selected conversation: id=$id")
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && feedItems.isNotEmpty()) {
                        ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                    }
                    onClearConversationBackStack()
                    viewModel.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onNewChat = {
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && feedItems.isNotEmpty()) {
                        ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                    }
                    onClearConversationBackStack()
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
                onTerminateInstance = { id ->
                    viewModel.terminateInstance(id)
                },
                onSearchQueryChange = { query ->
                    viewModel.searchConversations(query)
                },
                onClose = { scope.launch { drawerState.close() } },
                onAccounts = { onOpenAccounts() },
                // The project picker is a modal over the drawer, not a chat navigation action.
                onProjects = onOpenProjects,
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
                            if (viewModel.siwcProvider.owns(id)) viewModel.siwcProvider.loadMessages(id)
                            else if (acp != null) acp.transcript.messages
                            else if (viewModel.paseoBackend.conversations.value.any { it.id == id }) viewModel.loadPaseoMessages(id)
                            else if (viewModel.openCodeBackend.conversations.value.any { it.id == id }) viewModel.loadOpenCodeMessages(id)
                            else if (viewModel.codexBackend.conversations.value.any { it.id == id }) viewModel.loadCodexMessages(id)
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
                        }
                    )
                }
            )
}
