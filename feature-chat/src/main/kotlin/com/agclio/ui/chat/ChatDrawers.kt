@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.AppToastHelper
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.agclio.data.preferences.AuthPreferences
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.agclio.theme.*
import com.agclio.ui.drawer.ChatHistoryDrawer
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import com.agclio.domain.model.Conversation


/**
 * Chat history navigation drawer host.
 */
@Composable
internal fun ChatHistoryDrawerHost(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    listState: LazyListState,
    conversations: List<Conversation>,
    enabledAgents: Set<com.agclio.domain.model.AgentKind>,
    currentConv: Conversation?,
    systemConnectionState: com.agclio.data.remote.SystemConnectionState,
    conversationError: String?,
    isActivelyRunning: Boolean,
    feedItems: List<ChatFeedItem>,
    onOpenSettings: () -> Unit,
    onOpenAgentTeamSettings: (() -> Unit)? = null,
    onOpenTeamDot: (() -> Unit)? = null,
    onOpenAccounts: () -> Unit,
    onOpenProjects: () -> Unit = {},
    onOpenProjectInstructions: (String) -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    onNavigateToVideo: (() -> Unit)? = null,
    isAtBottomState: androidx.compose.runtime.State<Boolean>,
    onClearConversationBackStack: () -> Unit,
    onRemoveConversationFromBackStack: (String) -> Unit,
    isVisible: Boolean,
    onPauseFollowTail: () -> Unit,
) {
    val navigationBarReporter = rememberChatHistoryNavigationBarReporter(drawerState, isVisible)
    val isConversationsLoading by viewModel.isConversationsLoading.collectAsStateWithLifecycle()
    val groupChatsByWorkspace by viewModel.groupChatsByWorkspace.collectAsStateWithLifecycle()
    val showArchivedChats by viewModel.showArchivedChats.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val historyContext = LocalContext.current
    var nativeMoveReview by remember(viewModel) {
        mutableStateOf<com.agclio.data.agent.opencode.OpenCodeSessionFacade.NativeMoveReview?>(null)
    }
    var nativeMoveBusy by remember(viewModel) { mutableStateOf(false) }
    nativeMoveReview?.let { review ->
        com.agclio.ui.designsystem.DsConfirmDialog(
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
                            val confirmed = viewModel.confirmOpenCodeNativeMove(review).getOrThrow()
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
        saveVisibleConversationScroll(currentConv?.id, feedItems.isNotEmpty(), listState, isAtBottomState.value)
        onClearConversationBackStack()
    }

    var searchTarget by remember(viewModel) { mutableStateOf<HistoryMessageTarget?>(null) }
    HistoryMessageAnchorEffect(viewModel, searchTarget, currentConv, listState, feedItems,
        onPauseFollowTail, isVisible) { searchTarget = null }

    val runStates by viewModel.activeRunStates.collectAsStateWithLifecycle()
    val connectivity by viewModel.backendConnectivityState.collectAsStateWithLifecycle()
    val connectedAcpIds = connectivity.connectedAcpIds
    val unavailableNativeAgents = connectivity.unavailableNativeAgents
    val openCodeChildWaits = connectivity.openCodeChildWaits
    val enabledAcpProviders by viewModel.acpProviders.collectAsStateWithLifecycle()
    var handoffTarget by remember { mutableStateOf<Pair<Triple<String, String, String>, String?>?>(null) }
    var handoffBusy by remember { mutableStateOf(false) }
    var handoffPreview by remember { mutableStateOf<CrossEngineHandoffPreview?>(null) }
    var showUnifiedHistory by remember { mutableStateOf(false) }
    handoffTarget?.takeIf { handoffPreview == null }?.let { (source, sourceProvider) ->
        val (sourceId, sourceTitle, sourceAgentKey) = source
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
                            viewModel.prepareCrossEngineHandoff(
                                conversationId = sourceId,
                                title = sourceTitle,
                                sourceAgent = sourceAgentKey,
                                targetAgent = targetAgent,
                                targetAcpProvider = targetAcp,
                                sourceProvider = sourceProvider,
                            ).onSuccess { preview ->
                                handoffPreview = preview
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
    handoffPreview?.let { preview ->
        CrossEngineHandoffReview(
            preview = preview,
            onDismiss = { handoffPreview = null },
            onConfirm = {
                prepareHistoryNavigation()
                viewModel.confirmCrossEngineHandoff(preview).onSuccess {
                    handoffPreview = null
                    handoffTarget = null
                    showUnifiedHistory = false
                    scope.launch { drawerState.close() }
                    val targetName = preview.targetAcpProvider?.let { "ACP · ${it.name.ifBlank { it.id }}" } ?: agentKindDisplayName(preview.targetAgent)
                    AppToastHelper.showToast(historyContext.getString(R.string.thread_history_handoff_ready, targetName), ChatToastType.SUCCESS)
                }.onFailure { err ->
                    handoffPreview = null
                    AppToastHelper.showToast(err.message ?: historyContext.getString(R.string.thread_history_handoff_failed), ChatToastType.ERROR)
                }
            },
        )
    }
    if (showUnifiedHistory && handoffTarget == null && handoffPreview == null) {
        UnifiedHistoryBrowserDialog(
            onAttachReference = { summary ->
                scope.launch {
                    viewModel.attachThreadReference(summary).onSuccess {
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
                val native = summary.nativeKey
                handoffTarget = Triple(native?.conversationId ?: summary.id, summary.title, summary.primaryAgent) to
                    native?.provider?.wire
            },
            onDismiss = { showUnifiedHistory = false },
        )
    }
            val providerCapabilities by remember(viewModel) {
                viewModel.backendRegistry.capabilitiesByProvider()
            }.collectAsStateWithLifecycle(initialValue = emptyMap())
            ChatHistoryDrawer(
                modifier = navigationBarReporter,
                drawerState = drawerState,
                conversations = conversations,
                canForkAcp = { false },
                providerCapabilities = providerCapabilities,
                currentProviderCapabilities = viewModel.backendRegistry::capabilitiesFor,
                enabledAgents = enabledAgents,
                currentConversationId = currentConv?.id,
                currentRunConversation = currentConv?.takeUnless { viewModel.dotIsolatedRegistry.isIsolated(it) },
                runStates = runStates,
                connectedAcpIds = connectedAcpIds,
                unavailableNativeAgents = unavailableNativeAgents,
                openCodeChildWaits = openCodeChildWaits,
                isLoading = isConversationsLoading,
                systemConnectionState = systemConnectionState,
                errorMessage = conversationError,
                isStreaming = isActivelyRunning,
                groupByWorkspace = groupChatsByWorkspace,
                showArchived = showArchivedChats,
                onToggleShowArchived = { viewModel.setShowArchivedChats(it) },
                onRetry = { viewModel.retryConnections() },
                isOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
                onSelectConversation = { row ->
                    searchTarget = null
                    prepareHistoryNavigation()
                    viewModel.selectHistoryConversation(row)
                    scope.launch { drawerState.close() }
                },
                onSelectHistoryMessage = { row, messageId, historyScope ->
                    val key = viewModel.chatSessionKeyFor(row)
                    if (key != null && historyScope == com.agclio.data.history.UnifiedConversationStore.storageScope() &&
                        key.profile == historyScope.substringAfterLast(':') &&
                        viewModel.backendRegistry.rustBackendFor(row)?.currentRunHost()?.scope == historyScope &&
                        viewModel.conversations.value.any { viewModel.chatSessionKeyFor(it) == key && !it.hideFromConversationList && !it.isCloud } &&
                        !viewModel.dotIsolatedRegistry.isKnownDotConversation(row)) {
                        prepareHistoryNavigation()
                        // The clicked message supersedes the target's saved
                        // viewport. Avoid a competing omitted-anchor restore.
                        ConversationScrollCache.clear(row.id)
                        searchTarget = HistoryMessageTarget(key, messageId, historyScope, viewModel.chatSessionKeyFor(currentConv))
                        viewModel.selectHistoryConversation(row)
                    }
                },
                onNewChat = {
                    searchTarget = null
                    prepareHistoryNavigation()
                    viewModel.startNewChat()
                    scope.launch { drawerState.close() }
                },
                onDeleteConversation = { id ->
                    viewModel.deleteConversation(id) {
                        ConversationScrollCache.clear(id)
                        onRemoveConversationFromBackStack(id)
                    }
                },
                onForkConversation = { id ->
                    viewModel.forkConversation(id) { onClearConversationBackStack() }
                    scope.launch { drawerState.close() }
                },
                onHandoffConversation = { conv ->
                    val sourceKey = conv.acpProvider?.takeIf { it.isNotBlank() }?.let { "acp:$it" }
                        ?: conv.agent.name.lowercase()
                    handoffTarget = Triple(conv.id, conv.title, sourceKey) to com.agclio.data.history.UnifiedConversationStore.providerFor(conv)
                },
                onOpenUnifiedHistory = if (!AuthPreferences.isRemoteEndpoint()) {
                    { showUnifiedHistory = true }
                } else null,
                onInlineApprove = { conv, onResult ->
                    val stepIndex = conv.waitingStepIndex
                    if (stepIndex == null) {
                        onResult(false)
                    } else {
                        scope.launch {
                            val hubUrl = viewModel.activeAgyHubUrl(conv.id)
                            val result = com.agclio.data.remote.services.AgyChatService.instance.handleCascadeUserInteraction(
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
                            val hubUrl = viewModel.activeAgyHubUrl(conv.id)
                            val result = com.agclio.data.remote.services.AgyChatService.instance.handleCascadeUserInteraction(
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
                prepareStopConversation = viewModel::prepareHistoryStop,
                onTogglePinConversation = { id, pinned ->
                    conversations.firstOrNull { it.id == id }?.let { target ->
                        viewModel.setConversationPinned(target, pinned)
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
                onVideo = onNavigateToVideo?.let { openVideo ->
                    {
                        scope.launch { drawerState.close() }
                        openVideo()
                    }
                },
                onOpenSettings = {
                    onOpenSettings()
                    scope.launch { drawerState.close() }
                },
                onOpenAgentTeamSettings = onOpenAgentTeamSettings?.let { openAgentTeam ->
                    {
                        openAgentTeam()
                        scope.launch { drawerState.close() }
                    }
                },
                onOpenTeamDot = onOpenTeamDot?.let { openDot ->
                    {
                        scope.launch {
                            drawerState.close()
                            openDot()
                        }
                    }
                },
                agyEnabled = com.agclio.domain.model.AgentKind.AGY in enabledAgents,
                claudeActions = remember(viewModel) {
                    com.agclio.ui.drawer.ClaudeDrawerActions(
                        loadMessages = viewModel::loadConversationMessages,
                        rename = { id, title -> viewModel.renameConversation(id, title) },
                        archive = { id, archived -> viewModel.setConversationArchived(id, archived) },
                        restart = { id, onDone -> viewModel.restartClaudeChat(id, onDone) },
                        exportOpenCode = viewModel::exportOpenCodeNativeSession,
                        moveOpenCode = { id ->
                            if (!nativeMoveBusy && nativeMoveReview == null) {
                                nativeMoveBusy = true
                                scope.launch {
                                    try {
                                        nativeMoveReview = viewModel.prepareOpenCodeNativeMove(id).getOrThrow()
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
                                viewModel.markDshSessionUnread(id).onFailure { failure ->
                                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                                    AppToastHelper.showToast(failure.message ?: "无法标记为未读。", ChatToastType.ERROR)
                                }
                            }
                        }
                    )
                }
            )
}
