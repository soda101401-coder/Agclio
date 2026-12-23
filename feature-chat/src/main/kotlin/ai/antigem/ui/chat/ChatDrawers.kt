@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.theme.*
import ai.antigem.ui.drawer.ChatHistoryDrawer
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
    val historyContext = LocalContext.current
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    var nativeMoveReview by remember(openCodeBackend) {
        mutableStateOf<ai.antigem.data.agent.opencode.OpenCodeSessionFacade.NativeMoveReview?>(null)
    }
    var nativeMoveBusy by remember(openCodeBackend) { mutableStateOf(false) }
    nativeMoveReview?.let { review ->
        ai.antigem.ui.designsystem.DsConfirmDialog(
            title = stringResource(R.string.chat_history_open_code_move_title),
            message = stringResource(
                R.string.chat_history_open_code_move_message,
                review.title.ifBlank { review.id },
                review.source,
                review.destination
            ),
            confirmLabel = stringResource(R.string.chat_history_open_code_move_action),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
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
                                historyContext.getString(
                                    if (confirmed) R.string.chat_history_open_code_move_confirmed
                                    else R.string.chat_history_open_code_move_accepted
                                ),
                                ChatToastType.INFO
                            )
                        } catch (failure: Exception) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            AppToastHelper.showToast(
                                historyContext.getString(R.string.chat_history_open_code_move_unconfirmed, failure.message),
                                ChatToastType.ERROR
                            )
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
            val providerCapabilities by remember(viewModel) {
                viewModel.backendRegistry.capabilitiesByProvider()
            }.collectAsState(initial = emptyMap())
            ChatHistoryDrawer(
                modifier = navigationBarReporter,
                drawerState = drawerState,
                conversations = conversations,
                canForkAcp = { id -> id in acpForkSessions && viewModel.acpBackend.canFork(id) },
                providerCapabilities = providerCapabilities,
                currentProviderCapabilities = viewModel.backendRegistry::capabilitiesFor,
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
                onInlineApprove = { conv, onResult ->
                    val stepIndex = conv.waitingStepIndex
                    if (stepIndex == null) {
                        onResult(false)
                    } else {
                        scope.launch {
                            val hubUrl = viewModel.agyBackend.activeHubUrl(conv.id)
                            val result = ai.antigem.data.remote.services.AgyChatService.instance.handleCascadeUserInteraction(
                                cascadeId = conv.id,
                                stepIndex = stepIndex,
                                trajectoryId = conv.waitingTrajectoryId.orEmpty(),
                                allow = true,
                                interactionType = conv.waitingInteractionType ?: "permission",
                                hubUrl = hubUrl,
                            )
                            result.onFailure { err ->
                                if (err is kotlinx.coroutines.CancellationException) throw err
                                AppToastHelper.showToast(err.message ?: "审批失败", ChatToastType.ERROR)
                            }
                            onResult(result.isSuccess)
                        }
                    }
                },
                onInlineDeny = { conv, onResult ->
                    val stepIndex = conv.waitingStepIndex
                    if (stepIndex == null) {
                        onResult(false)
                    } else {
                        scope.launch {
                            val hubUrl = viewModel.agyBackend.activeHubUrl(conv.id)
                            val result = ai.antigem.data.remote.services.AgyChatService.instance.handleCascadeUserInteraction(
                                cascadeId = conv.id,
                                stepIndex = stepIndex,
                                trajectoryId = conv.waitingTrajectoryId.orEmpty(),
                                allow = false,
                                interactionType = conv.waitingInteractionType ?: "permission",
                                hubUrl = hubUrl,
                            )
                            result.onFailure { err ->
                                if (err is kotlinx.coroutines.CancellationException) throw err
                                AppToastHelper.showToast(err.message ?: "拒绝失败", ChatToastType.ERROR)
                            }
                            onResult(result.isSuccess)
                        }
                    }
                },
                onStopConversation = { id ->
                    val target = conversations.firstOrNull { it.id == id }
                    if (target == null || target.paseo || target.acpProvider != null || target.agent == AgentKind.AGY) {
                        viewModel.terminateInstance(id)
                    } else {
                        viewModel.stopConversationFromNotification(id)
                    }
                },
                onTogglePinConversation = { id, pinned ->
                    ai.antigem.data.preferences.PinnedChats.setPinned(id, pinned)
                    val target = conversations.firstOrNull { it.id == id }
                    if (target != null && target.agent == AgentKind.AGY && !target.paseo && target.acpProvider == null) {
                        viewModel.agyBackend.setPinned(id, pinned)
                    }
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
                                        AppToastHelper.showToast(
                                            failure.message ?: historyContext.getString(R.string.chat_history_open_code_move_review_failed),
                                            ChatToastType.ERROR
                                        )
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
