@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.theme.DsPopupTriggerState
import com.agclio.core.resources.R
import com.agclio.theme.isJellyPopupMotionEnabled
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.ModelQuota
import com.agclio.ui.opencode.rememberOpenCodeModelChoices
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatInputBar
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.FileLinkHandler
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.viewModelScope
import com.agclio.data.local.TeamControlNode
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Stable
internal data class ChatComposerUiState(
    val currentConv: Conversation?,
    val messages: List<ChatMessage>,
    val attachments: List<com.agclio.domain.model.ChatAttachment>,
    val cloudProjects: List<com.agclio.data.session.AgyCloudProjectV2>,
    val claudePending: List<com.agclio.data.agent.claude.ClaudeTranscript.PendingPermission>,
    val openCodePending: List<com.agclio.data.agent.opencode.OpenCodeTranscript.Permission>,
    val claudeChatState: com.agclio.data.agent.claude.ClaudeStatus,
    val claudeState: com.agclio.data.agent.claude.ClaudeStatus,
    val openCodeState: com.agclio.data.agent.opencode.OpenCodeState,
    val codexState: com.agclio.data.agent.codex.CodexState,
    val busyDeliveryMode: String = "followUp",
    val shouldFoldTools: Boolean,
    val activeConversationKey: String,
    val selectedModelId: String,
    val currentModel: AiModel,
    val currentQuota: ModelQuota?,
    val enabledModels: List<AiModel>,
    val navStyle: com.agclio.data.preferences.ChatNavStyle,
    val systemConnectionState: com.agclio.data.remote.SystemConnectionState,
    val isAgyChat: Boolean,
    val setupEntry: com.agclio.ui.agents.AgentStatusEntry? = null,
    val isClaudeChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isCodexChat: Boolean,
    val isDshChat: Boolean = false,
    val dshConnected: Boolean = false,
    val dshRuntimeStatus: com.agclio.data.local.DshLocalRuntime.Status = com.agclio.data.local.DshLocalRuntime.Status(),
    val dshAccountState: com.agclio.data.agent.dsh.DshAccountManager.State = com.agclio.data.agent.dsh.DshAccountManager.State(),
    val dshPendingApprovals: List<com.agclio.protocol.dsh.DshApprovalRequest> = emptyList(),
    val dshPendingQuestions: List<com.agclio.protocol.dsh.DshUserQuestionRequest> = emptyList(),
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val isBackgroundActive: Boolean,
    val serverRestarting: Boolean,
    val agyNotInstalled: Boolean,
    val activeRunState: com.agclio.domain.model.AgentRunSnapshot = com.agclio.domain.model.AgentRunSnapshot.IDLE,
    val activeContextState: com.agclio.domain.model.ContextWindowState = com.agclio.domain.model.ContextWindowState.EMPTY,
    val isAttachmentMenuOpen: Boolean = false,
    val isTeamMentionOpen: Boolean = false,
    val attachmentAnchorState: State<IntRect?>? = null,
    val attachmentMenuTrigger: DsPopupTriggerState? = null,
    val isModelPopoverOpen: Boolean = false,
    val isModelAnchorOwnerActive: Boolean = true,
    val showModelQuota: Boolean = true,
    val showContextUsage: Boolean = true,
    val contextAtComposerTop: Boolean = false,
    val draftAgent: AgentKind,
    val routedControls: com.agclio.data.agent.AgentChatControls?,
    val conversationError: String? = null,
    val isDictating: Boolean = false,
    val canWakeLocalCli: Boolean = false,
    val swipeQuote: com.agclio.ui.components.ChatComposerSwipeQuote? = null,
    val rustAuthStatus: com.agclio.data.session.ProviderAuthStatus? = null,
    val rustPreflightProvider: com.agclio.data.session.PreflightProviderStatus? = null,
    val ownerConnection: com.agclio.data.agent.AgentConnection? = null,
)

@Stable
internal data class ChatComposerCallbacks(
    val openClaudeSetup: () -> Unit,
    val handleClaudeCommand: (com.agclio.data.agent.claude.ClaudeAppCommand) -> Unit,
    val handleCodexCommand: (com.agclio.data.agent.codex.CodexSessionFacade.AppCommand) -> Unit,
    val showToast: (String, ChatToastType?) -> Unit,
    val onOpenClaudeLogin: () -> Unit,
    val onOpenCloudProjects: () -> Unit,
    val onOpenCloudPreview: () -> Unit,
    val onOpenCloudRunCommand: () -> Unit,
    val onOpenModelSelector: () -> Unit,
    val onSetModelPopoverOpen: (Boolean) -> Unit = {},
    val onOpenAcpSettings: () -> Unit = {},
    val onOpenAttachmentSelector: () -> Unit,
    val onSetTeamMentionOpen: (Boolean) -> Unit = {},
    val onOpenStopConfirm: () -> Unit,
    val onUpdateSwipeQuote: ((com.agclio.ui.components.ChatComposerSwipeQuote) -> Unit)? = null,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onOpenChatTelemetry: () -> Unit = {},
    val onOpenTerminal: () -> Unit = {},
    val onOpenCodexGoal: () -> Unit = {},
    val onToggleDictation: (() -> Unit)? = null,
    val recording: com.agclio.ui.components.VoiceRecordingControls? = null,
    val onStartVoiceMode: (() -> Unit)? = null
)

/**
 * Chat composer area: agent approval & question panels, agent-specific control strips,
 * turn status pill, and [ChatInputBar].
 * Subscribes directly to composer-only flows
 * ([ChatViewModel.isUploadingAttachment], [ChatViewModel.attachmentProgress]).
 */
@Composable
internal fun ChatComposerArea(
    viewModel: ChatViewModel,
    inputState: androidx.compose.foundation.text.input.TextFieldState,
    chatInputFocusRequester: FocusRequester,
    fileLinkHandler: FileLinkHandler,
    state: ChatComposerUiState,
    callbacks: ChatComposerCallbacks,
    composerWidthPx: Int,
    onComposerWidthChanged: (Int) -> Unit,
    onAttachmentAnchorChanged: (IntRect) -> Unit,
    onDockedQuestionChanged: (String?) -> Unit,
    workspaceCapsuleVisibleState: State<Boolean>,
    latestPlan: StructuredBlock.PlanProgress?,
    activeSubagents: List<StructuredBlock.SubagentActivity>,
    teamParentNode: TeamControlNode? = null,
    teamChildNodes: List<TeamControlNode> = emptyList(),
    retainTeamResults: Boolean = false,
    onExpandComposer: (() -> Unit)? = null,
    petEnabled: Boolean = false,
    petVisible: Boolean = false,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit
) {
    val context = LocalContext.current
    var workspaceExpanded by remember { mutableStateOf(false) }
    var workspaceTab by remember { mutableStateOf(WorkspacePopoverTab.PROJECTS) }
    val workspaceAnchorState = remember { mutableStateOf<IntRect?>(null) }
    val composerSpanState = remember { mutableStateOf(IntRange.EMPTY) }
    val modelAnchorState = remember { mutableStateOf<IntRect?>(null) }
    var quickModelOpen by remember(state.activeConversationKey, state.isModelAnchorOwnerActive) { mutableStateOf(false) }
    val quickDrag = remember(state.activeConversationKey, state.isModelAnchorOwnerActive) { QuickModelDragState() }
    val modelMenuTrigger = rememberDsPopupTriggerState()
    val animateQuickDragClose = isJellyPopupMotionEnabled()
    val workspaceTransition = remember { MutableTransitionState(false) }
    LaunchedEffect(workspaceExpanded) { workspaceTransition.targetState = workspaceExpanded }
    LaunchedEffect(state.activeConversationKey, state.isModelPopoverOpen, state.isAttachmentMenuOpen, state.isReadOnlyChat, state.isActivelyRunning) {
        workspaceExpanded = false
    }
    LaunchedEffect(state.activeConversationKey, state.isReadOnlyChat, state.isModelAnchorOwnerActive) {
        quickModelOpen = false
        quickDrag.clear()
        modelMenuTrigger.dragSelection.clearPreview()
    }
    LaunchedEffect(state.activeConversationKey, state.currentConv?.agent, state.isReadOnlyChat ) {
        if (state.isReadOnlyChat) return@LaunchedEffect
        snapshotFlow { inputState.text.isNotBlank() }
            .distinctUntilChanged()
            .collect { hasText ->
                if (!hasText) return@collect
                kotlinx.coroutines.delay(250L)
                if (inputState.text.isNotBlank()) {
                    viewModel.wakeActiveProviderForIntent(reason = "typing", onlyIfSleeping = true)
                }
            }
    }
    BackHandler(enabled = workspaceExpanded) { workspaceExpanded = false }

    val isUploadingAttachment by viewModel.isUploadingAttachment.collectAsStateWithLifecycle()
    val attachmentIds = remember(state.attachments) { state.attachments.mapTo(HashSet()) { it.id } }
    val attachmentProgress = if (attachmentIds.isEmpty()) emptyMap() else key(state.currentConv?.id, attachmentIds) {
        val focusedProgress = remember(viewModel, attachmentIds) {
            viewModel.attachmentProgress.map { progress -> progress.filterKeys { it in attachmentIds } }.distinctUntilChanged()
        }
        focusedProgress.collectAsStateWithLifecycle(initialValue = emptyMap()).value
    }

    val currentConv = state.currentConv
    val activeControls = state.routedControls?.takeIf { it.conversationId == currentConv?.id }
    val unifiedControls by viewModel.unifiedComposerControls.collectAsStateWithLifecycle()
    val liveComposerControls = activeControls ?: unifiedControls?.takeIf { it.conversationId == currentConv?.id }
    val rawQuickModelId = activeControls?.modelId?.takeIf { currentConv?.acpProvider != null } ?: state.selectedModelId
    val (quickModels, activeQuickModelId) = if (quickModelOpen && state.isOpenCodeChat &&
        currentConv?.acpProvider == null && !state.isReadOnlyChat
    ) {
        val speedBases by remember(viewModel) { viewModel.observeOpenCodeSpeedBaseIds() }
            .collectAsStateWithLifecycle(initialValue = emptyMap())
        rememberOpenCodeModelChoices(speedBases, state.enabledModels, rawQuickModelId)
    } else state.enabledModels to rawQuickModelId
    fun finishQuickModel(picked: QuickModelEntry?) {
        if (!quickModelOpen) return
        quickModelOpen = false
        quickDrag.clear()
        if (picked == null) return
        if (picked.isMore) {
            callbacks.onOpenModelSelector()
        } else {
            if (picked.id != activeQuickModelId) viewModel.selectModelForConversation(currentConv?.id, picked.id)
        }
    }
    val hasBackendControls = activeControls != null || currentConv?.acpProvider != null
    val messages = state.messages
    val attachments = state.attachments
    val observedChrome by viewModel.focusedChatChrome.collectAsStateWithLifecycle()
    val rustChrome = observedChrome.forSession(viewModel.chatSessionKeyFor(currentConv))
    val queuedMessages = rustChrome.queuedMessages
    val offlineSessionKey = viewModel.chatSessionKeyFor(currentConv)
    val offlineCandidate = viewModel.offlineQueueCandidate(currentConv)
    val offlineBackend = if (offlineCandidate != null && offlineSessionKey != null) key(offlineCandidate, offlineSessionKey) {
        val available by remember(offlineCandidate, offlineSessionKey) {
            offlineCandidate.observeOfflineQueueAvailable(offlineSessionKey)
        }.collectAsStateWithLifecycle(initialValue = false)
        offlineCandidate.takeIf { available }
    } else null
    val offlineRows = if(offlineBackend!=null && offlineSessionKey!=null)
        key(offlineBackend,offlineSessionKey) {
            val rows by offlineBackend.offlineOutbox.collectAsStateWithLifecycle()
            rows.filter { it.key==offlineSessionKey }
        } else emptyList()
    val offlineError = if(offlineBackend!=null && offlineSessionKey!=null)
        key(offlineBackend,offlineSessionKey) {
            val error by offlineBackend.offlineOutboxError.collectAsStateWithLifecycle()
            error
        } else null
    val outboxActions = rememberCoroutineScope()
    val localHostStatus by com.agclio.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val activeConversationKey = state.activeConversationKey
    val latestConversationKey by rememberUpdatedState(activeConversationKey)
    val latestStorageScope by rememberUpdatedState(viewModel.composerDraftScope(activeConversationKey))
    // If the process stopped after queue persistence but before draft transfer,
    // the queue row stays non-dispatchable. Resume only the exact editor intent.
    var outboxRefreshRevision by remember(offlineSessionKey) { mutableStateOf(0) }
    var offlineSubmissionInFlight by remember(offlineSessionKey,latestStorageScope) { mutableStateOf(false) }
    LaunchedEffect(offlineSubmissionInFlight) {
        if (!offlineSubmissionInFlight) return@LaunchedEffect
        kotlinx.coroutines.delay(8_000L)
        offlineSubmissionInFlight = false
        offlineBackend?.refreshOfflineOutbox()
    }
    LaunchedEffect(offlineBackend,offlineSessionKey,offlineRows,outboxRefreshRevision) {
        if(offlineRows.any{it.awaitingEditorTransfer}) offlineSubmissionInFlight=false
        val backend=offlineBackend ?: return@LaunchedEffect
        val scope=latestStorageScope
        offlineRows.filter{it.awaitingEditorTransfer}.forEach { row ->
            if(viewModel.chatSessionKeyFor(viewModel.currentConversation.value)!=row.key ||
                viewModel.composerDraftScope(row.key.conversationId)!=scope || !backend.canQueueOffline(row.key.conversationId)) return@LaunchedEffect
            val restored=viewModel.recoveredOfflineDraft(row.intentId,scope)
            if(viewModel.transferOfflineDraft(row.intentId,scope)) {
                if(restored!=null && latestStorageScope==scope && inputState.text.toString()==restored) {
                    viewModel.clearDraft(row.key.conversationId,scope)
                    inputState.clearText()
                }
                backend.acknowledgeOfflineEditorTransfer(row.intentId)
            }
        }
    }
    val systemConnectionState = state.systemConnectionState
    val isClaudeChat = state.isClaudeChat
    val isCodexChat = state.isCodexChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isActivelyRunning = state.isActivelyRunning
    val isBackgroundActive = state.isBackgroundActive
    // Cloud inference is selectable independently of local CLI connectivity.
    LaunchedEffect(isReadOnlyChat) {
        if (isReadOnlyChat) callbacks.onSetModelPopoverOpen(false)
    }

    val handleClaudeCommand = callbacks.handleClaudeCommand
    val handleCodexCommand = callbacks.handleCodexCommand
    val requestPhase = AgentComposerRequests(
        viewModel = viewModel,
        state = state,
        activeControls = activeControls,
        onDockedQuestionChanged = onDockedQuestionChanged,
    )

    ChatComposerAgentBanners(
        viewModel = viewModel,
        state = state,
        callbacks = callbacks,
        fileLinkHandler = fileLinkHandler,
        currentConv = currentConv,
        activeControls = activeControls,
        hasBackendControls = hasBackendControls,
    )

    // Workspace placement is a display preference; the picker and current conversation stay shared.
    remember(context) { com.agclio.data.preferences.ChatNavStylePrefs.ensureInit(context) }
    val workspaceLayoutMode by com.agclio.data.preferences.ChatNavStylePrefs.workspaceLayoutMode.collectAsStateWithLifecycle()
    val isTopWorkspaceCard = workspaceLayoutMode == com.agclio.data.preferences.ChatWorkspaceLayoutMode.TOP_WORKSPACE_WITH_COMPOSER_CARD
    val showBottomWorkspace = state.navStyle.usesBottomWorkspace && !isReadOnlyChat && !isTopWorkspaceCard
    val showLocalRuntime = showBottomWorkspace && currentConv?.isCloud != true &&
        !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
    var workspaceRuntimeId by remember(currentConv?.id, showLocalRuntime) { mutableStateOf<String?>(null) }
    LaunchedEffect(
        showLocalRuntime, currentConv?.id, currentConv?.agent, currentConv?.acpProvider,
        null, state.codexState, state.openCodeState, state.claudeState,
        state.dshRuntimeStatus, systemConnectionState, workspaceExpanded
    ) {
        if (!showLocalRuntime) {
            workspaceRuntimeId = null
            workspaceTab = WorkspacePopoverTab.PROJECTS
        } else {
            workspaceRuntimeId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (currentConv == null) com.agclio.data.local.RuntimeEnvironments.current(context).id
                else viewModel.workspaceRuntimeId(currentConv)
            }
        }
    }
    val visibleRunSnapshot = if (!isReadOnlyChat) {
        val conversationId = currentConv?.id
        val runSnapshot = state.activeRunState.takeIf { it.conversationId == conversationId }
        val fallbackPhase = when {
            requestPhase != null -> requestPhase
            isActivelyRunning || isBackgroundActive -> {
                val last = messages.lastOrNull()
                if (last?.role == MessageRole.ASSISTANT && last.isStreaming &&
                    !last.thoughtText.isNullOrEmpty() && last.content.isBlank()
                ) AgentRunPhase.THINKING else AgentRunPhase.GENERATING
            }
            else -> AgentRunPhase.IDLE
        }
        val rawSnapshot = runSnapshot?.takeUnless { it.phase == AgentRunPhase.IDLE }
            ?: AgentRunSnapshot(
                conversationId = conversationId.orEmpty(),
                agent = currentConv?.agent ?: AgentKind.AGY,
                phase = fallbackPhase,
            )
        val snapshot = applySlashCommandRunStatus(rawSnapshot, messages)
        var sawActive by remember(conversationId) { mutableStateOf(false) }
        var showTerminal by remember(conversationId) { mutableStateOf(false) }
        LaunchedEffect(conversationId, snapshot.phase) {
            showTerminal = snapshot.phase.isTerminal && sawActive
            sawActive = snapshot.isActive
            if (showTerminal) {
                delay(2_000L)
                showTerminal = false
            }
        }
        snapshot.takeIf {
            it.isActive || (it.phase.isTerminal && (sawActive || showTerminal))
        }
    } else null

    val workspaceLabel = stringResource(if (com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
        R.string.project_sidebar_select_project else R.string.main_ui_workspace)
    val cloudLabel = stringResource(R.string.main_ui_cloud)
    val codexCloudCatalog = rememberCodexCloudCatalog(currentConv?.isCloud == true && currentConv.agent == AgentKind.CODEX)
    val localProject by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val bottomWorkspaceName = when {
        currentConv?.isCloud == true && currentConv.agent == AgentKind.CODEX ->
            com.agclio.data.agent.codex.CodexCloudWorkspace.labelFor(context, currentConv.cloudProjectId, codexCloudCatalog)
        currentConv?.isCloud == true -> com.agclio.data.session.RustBridgeControlStore.agyCloudProjectName(currentConv.cloudProjectId) ?: cloudLabel
        !com.agclio.data.preferences.AuthPreferences.currentRemoteMode -> localProject?.name ?: workspaceLabel
        else -> currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { File(it).name } ?: workspaceLabel
    }
    val configuration = LocalConfiguration.current
    val panelHeight = (configuration.screenHeightDp.dp * 0.55f).coerceAtMost(420.dp)
    val panelWidth = (configuration.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 400.dp)

    val availability = resolveComposerAvailability(state, activeControls, hasBackendControls)
    val allowAcpConnectionWait = currentConv?.acpProvider != null && !isActivelyRunning && !state.serverRestarting &&
        activeControls?.connection == com.agclio.data.agent.AgentConnection.CONNECTING &&
        activeControls.approval == null

    val isPlanModeActive by viewModel.isFocusedPlanModeActive.collectAsStateWithLifecycle()
    val allQueuedMessages = queuedMessages
    val hasBlockingComposerOverlay = requestPhase != null ||
        allQueuedMessages.isNotEmpty() || offlineRows.isNotEmpty() || offlineError!=null ||
        !availability.isOnline ||
        !availability.isAuth
    val canUseLocalTeamMention = canUseChatTeamMention(state.currentConv, state.isReadOnlyChat,
        com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint())
    val mentionExpanded = state.isTeamMentionOpen && canUseLocalTeamMention
    LaunchedEffect(canUseLocalTeamMention) {
        if (!canUseLocalTeamMention) callbacks.onSetTeamMentionOpen(false)
    }
    var mentionProfiles by remember(state.activeConversationKey, teamParentNode?.sessionId) {
        mutableStateOf<List<com.agclio.data.agent.team.TeamMemberProfile>>(emptyList())
    }
    var selectedMentionTargets by remember(state.activeConversationKey) {
        mutableStateOf<List<com.agclio.data.agent.team.TeamMemberProfile>>(emptyList())
    }
    BackHandler(enabled = mentionExpanded) { callbacks.onSetTeamMentionOpen(false) }
    LaunchedEffect(state.activeConversationKey, state.isModelPopoverOpen, state.isAttachmentMenuOpen, state.isReadOnlyChat, state.isActivelyRunning, workspaceExpanded) {
        if (state.isModelPopoverOpen || state.isAttachmentMenuOpen || state.isReadOnlyChat || state.isActivelyRunning || workspaceExpanded) {
            callbacks.onSetTeamMentionOpen(false)
        }
    }
    val baseScrollCollapseAllowed = !hasBlockingComposerOverlay &&
        !workspaceExpanded &&
        !mentionExpanded &&
        selectedMentionTargets.isEmpty() &&
        !state.isModelPopoverOpen &&
        !state.isAttachmentMenuOpen &&
        !petEnabled
    val activeSubagentCount = maxOf(
        activeSubagents.count { it.status.isActive },
        visibleRunSnapshot?.activeSubagentCount ?: 0
    )
    val collapsedMetaParts = buildList {
        if (latestPlan != null && latestPlan.steps.isNotEmpty()) {
            add("${latestPlan.completedCount}/${latestPlan.steps.size}")
        }
        if (activeSubagentCount > 0) {
            add(stringResource(R.string.composer_scroll_pill_subagents, activeSubagentCount))
        }
        if (isPlanModeActive && size < 2) {
            add(stringResource(R.string.composer_scroll_pill_plan_mode))
        }
    }
    val canSendWhileRunning = liveComposerControls?.let {
        it.canSend && (it.canSteer || it.canQueue)
    } == true
    // A typed native side question is independent of the ordinary queue/steer
    // capability. Keep the existing button and regular send gating unchanged.
    val canCheckSideQuestion = currentConv != null &&
        currentConv.acpProvider == null &&
        (currentConv.agent == AgentKind.CODEX || currentConv.agent == AgentKind.CLAUDE) &&
        currentConv.id.isNotBlank() &&
        attachments.isEmpty() &&
        !state.isReadOnlyChat
    val sideQuestionWhileRunning by remember(inputState, canCheckSideQuestion) {
        derivedStateOf {
            canCheckSideQuestion && explicitSideQuestion(inputState.text.toString())?.isNotBlank() == true
        }
    }
    val effectiveDeliveryMode = when {
        !isActivelyRunning -> null
        liveComposerControls?.canSteer == true && liveComposerControls.canQueue -> state.busyDeliveryMode
        liveComposerControls?.canSteer == true -> "steer"
        liveComposerControls?.canQueue == true -> "followUp"
        else -> null
    }
    val collapsedStatusMeta = collapsedMetaParts.take(2).joinToString(" · ").ifBlank { null }

    val isInputBlank by remember(inputState) { derivedStateOf { inputState.text.isBlank() } }
    LaunchedEffect(mentionExpanded, teamParentNode?.sessionId, currentConv?.id, currentConv?.workingDirectory, currentConv?.workspaceUri, canUseLocalTeamMention) {
        if (!mentionExpanded || !canUseLocalTeamMention) return@LaunchedEffect
        val parentId = teamParentNode?.sessionId
        val conv = currentConv
        mentionProfiles = runCatching {
            if (parentId != null) viewModel.teamRuntime.forSession(parentId, null)
            else if (conv != null) viewModel.teamRuntime.previewLocalProfiles(conv)
            else emptyList()
        }.getOrDefault(emptyList())
    }
    val trailingAtTrigger by remember(inputState) {
        derivedStateOf {
            val t = inputState.text.toString()
            t.endsWith("@") && (t.length == 1 || t[t.length - 2].isWhitespace())
        }
    }
    LaunchedEffect(trailingAtTrigger, canUseLocalTeamMention) {
        if (trailingAtTrigger && canUseLocalTeamMention) {
            callbacks.onSetTeamMentionOpen(true)
        }
    }
    ChatComposerLiveStripsImeAware(
        viewModel = viewModel,
        state = state,
        baseCollapseLightStrips = baseScrollCollapseAllowed && isInputBlank && attachments.isEmpty() && !state.isDictating,
        workspaceCapsuleVisibleState = workspaceCapsuleVisibleState,
        onSelectPromptSuggestion = { suggestion ->
            inputState.edit { replace(0, length, suggestion) }
        },
        onSwitchModel = { callbacks.onSetModelPopoverOpen(true) },
    )

    if(!isReadOnlyChat && offlineBackend!=null) {
        OfflineOutboxCard(
            rows=offlineRows,error=offlineError,
            onRefresh={ outboxRefreshRevision++; offlineBackend.refreshOfflineOutbox() },
            onRetry={ row -> outboxActions.launch {
                if(viewModel.chatSessionKeyFor(viewModel.currentConversation.value)==row.key &&
                    !offlineBackend.retryOfflineIntent(row.intentId)) AppToastHelper.showToast(
                    context.getString(R.string.outbox_action_unavailable), ChatToastType.INFO)
            }},
            onCancel={ row -> outboxActions.launch {
                if(viewModel.chatSessionKeyFor(viewModel.currentConversation.value)==row.key &&
                    !offlineBackend.cancelOfflineIntent(row.intentId)) AppToastHelper.showToast(
                    context.getString(R.string.outbox_action_unavailable), ChatToastType.INFO)
            }},
        )
    }
    val executionStatus: (@Composable () -> Unit)? = if (
        currentConv != null && (retainTeamResults || hasChatExecutionStatus(latestPlan, activeSubagents))
    ) {
        {
            ChatComposerExecutionPlanSlot(
                convId = currentConv.id,
                latestPlan = latestPlan,
                subagents = activeSubagents,
                autoExpandOnAttention = isTopWorkspaceCard,
                retainTeamResults = retainTeamResults,
                onOpenChild = { childId -> viewModel.selectConversation(childId) },
                onApproveChild = if (!isReadOnlyChat && teamChildNodes.isNotEmpty()) {
                    { childId ->
                        val child = teamChildNodes.singleOrNull { it.nativeOwner?.conversationId == childId }
                        if (child != null) viewModel.viewModelScope.launch {
                            val confirmed = try {
                                viewModel.teamRuntime.respondChildApproval(child, allow = true)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) { false }
                            if (!confirmed) AppToastHelper.showToast(
                                context.getString(R.string.chat_local_team_approval_unconfirmed), ChatToastType.ERROR)
                        }
                    }
                } else null,
                onRejectChild = if (!isReadOnlyChat && teamChildNodes.isNotEmpty()) {
                    { childId ->
                        val child = teamChildNodes.singleOrNull { it.nativeOwner?.conversationId == childId }
                        if (child != null) viewModel.viewModelScope.launch {
                            val confirmed = try {
                                viewModel.teamRuntime.respondChildApproval(child, allow = false)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) { false }
                            if (!confirmed) AppToastHelper.showToast(
                                context.getString(R.string.chat_local_team_approval_unconfirmed), ChatToastType.ERROR)
                        }
                    }
                } else null,
                onRetryChild = if (!isReadOnlyChat && teamChildNodes.isNotEmpty()) {
                    { childId ->
                        val child = teamChildNodes.singleOrNull { it.nativeOwner?.conversationId == childId }
                        if (child != null) viewModel.viewModelScope.launch {
                            val confirmed = try {
                                viewModel.teamRuntime.retryChild(child.rootSessionId, child)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) { false }
                            if (!confirmed) AppToastHelper.showToast(
                                context.getString(R.string.chat_local_team_retry_unconfirmed), ChatToastType.ERROR)
                        }
                    }
                } else null,
                onStopChild = if (!isReadOnlyChat && (teamChildNodes.isNotEmpty() ||
                    (currentConv.agent == AgentKind.CLAUDE && currentConv.acpProvider == null))) {
                    { childId ->
                        val child = teamChildNodes.singleOrNull { it.nativeOwner?.conversationId == childId }
                        if (child != null) viewModel.viewModelScope.launch {
                            val confirmed = try {
                                viewModel.teamRuntime.cancelChild(child.rootSessionId, child.sessionId)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) { false }
                            if (!confirmed) AppToastHelper.showToast(
                                context.getString(R.string.chat_local_team_cancel_unconfirmed), ChatToastType.ERROR)
                        } else if (currentConv.agent == AgentKind.CLAUDE && currentConv.acpProvider == null) {
                            viewModel.stopClaudeBackgroundTask(currentConv.id, childId)
                        }
                    }
                } else null,
            )
        }
    } else null
    if (canUseLocalTeamMention) ChatComposerMentionPopup(
        anchorState = state.attachmentAnchorState,
        trigger = state.attachmentMenuTrigger,
        expanded = mentionExpanded,
        profiles = mentionProfiles,
        selectedIds = selectedMentionTargets.mapTo(hashSetOf()) { it.id },
        onExpandedChange = callbacks.onSetTeamMentionOpen,
        onSelectProfile = { profile ->
            selectedMentionTargets = if (selectedMentionTargets.any { it.id == profile.id }) {
                selectedMentionTargets.filterNot { it.id == profile.id }
            } else {
                selectedMentionTargets + profile
            }
            val raw = inputState.text.toString()
            if (raw.endsWith("@")) inputState.edit { replace(length - 1, length, "") }
        },
    )
    // Chat Input Bar with Bottom Model & Thinking Selector Pills (Claude Android Style)
    if (!isReadOnlyChat) ChatComposerImeVisibilityScope(
        workspaceCapsuleVisibleState = workspaceCapsuleVisibleState,
        forceWorkspaceCapsuleVisible = workspaceExpanded || !availability.isOnline || !availability.isAuth,
        baseScrollCollapseAllowed = baseScrollCollapseAllowed,
    ) { effectiveWorkspaceCapsuleVisible, effectiveScrollCollapseAllowed ->
    ChatInputBar(
        composerHeader = if (selectedMentionTargets.isNotEmpty()) {
            {
                ChatComposerMentionChipsRow(
                    selectedTargets = selectedMentionTargets,
                    onRemoveTarget = { id -> selectedMentionTargets = selectedMentionTargets.filterNot { it.id == id } },
                )
            }
        } else null,
        swipeQuote = state.swipeQuote,
        onUpdateSwipeQuote = callbacks.onUpdateSwipeQuote,
        onComposerWidthChanged = onComposerWidthChanged,
        onComposerBoundsChanged = { val next = it.left until it.right; if (composerSpanState.value != next) composerSpanState.value = next },
        onAttachmentAnchorChanged = onAttachmentAnchorChanged,
        onModelAnchorChanged = { bounds ->
            val validBounds = bounds.takeIf { it.width > 0 && it.height > 0 }
            modelAnchorState.value = validBounds
            if (validBounds == null) {
                callbacks.onSetModelPopoverOpen(false)
                quickModelOpen = false
                quickDrag.clear()
            }
        },
        onModelAnchorDetached = {
            modelAnchorState.value = null
            callbacks.onSetModelPopoverOpen(false)
            quickModelOpen = false
            quickDrag.clear()
        },
        onQuickModelDragStart = if (!state.isReadOnlyChat && state.isModelAnchorOwnerActive) {
            {
                callbacks.onSetModelPopoverOpen(false)
                workspaceExpanded = false
                quickDrag.begin()
                quickModelOpen = true
            }
        } else null,
        onQuickModelDragMove = { pos ->
            if (quickModelOpen) {
                quickDrag.move(pos)
                modelMenuTrigger.dragSelection.previewDrag(pos)
            }
        },
        onQuickModelDragEnd = { committed ->
            modelMenuTrigger.dragSelection.clearPreview()
            if (quickModelOpen) {
                when (val release = quickDrag.release(committed)) {
                    QuickModelRelease.KeepOpen -> Unit
                    is QuickModelRelease.Close -> if (animateQuickDragClose && modelAnchorState.value != null && composerWidthPx > 0) {
                        quickDrag.deferClose(release)
                    } else {
                        finishQuickModel(release.picked)
                    }
                }
            }
        },
        isAttachmentMenuOpen = state.isAttachmentMenuOpen || mentionExpanded,
        isModelMenuOpen = state.isModelPopoverOpen || quickModelOpen,
        attachmentMenuTrigger = state.attachmentMenuTrigger,
        modelMenuTrigger = modelMenuTrigger,
        contextState = if (state.showContextUsage) state.activeContextState else null,
        contextAtTop = state.contextAtComposerTop,
        onOpenContextDetails = { callbacks.onOpenChatTelemetry() },
        isOnline = availability.canSubmit || allowAcpConnectionWait || offlineBackend!=null,
        isAuth = availability.isAuth,
        offlineMessage = availability.offlineMessage(context),
        onAuthBlockedAction = state.setupEntry?.action?.onClick ?: when {
            isClaudeChat -> callbacks.onOpenClaudeLogin
            currentConv?.acpProvider != null -> callbacks.onOpenAcpSettings
            state.isAgyChat -> { { viewModel.loginToAgyHub() } }
            else -> null
        },
        onOfflineBlockedAction = viewModel::reconnectChatByUser,
        selectedModel = state.currentModel,
        quota = if (state.showModelQuota) state.currentQuota else null,
        showModelSelector = true,
        workspaceCapsuleVisible = effectiveWorkspaceCapsuleVisible,
        scrollCollapseComposer = effectiveScrollCollapseAllowed,
        collapsedStatusPhase = visibleRunSnapshot?.phase,
        collapsedStatusMeta = collapsedStatusMeta,
        onExpandComposer = onExpandComposer,
        workspaceStatusOverhang = petEnabled,
        workspaceStatus = if (petEnabled) {
            {
                CompanionAndPlan(hasWorkspace = showBottomWorkspace, status = executionStatus) {
                    key(activeConversationKey) {
                        CrimsonIris(visibleRunSnapshot?.phase ?: AgentRunPhase.IDLE, petVisible)
                    }
                }
            }
        } else executionStatus,
        workspaceAction = if (showBottomWorkspace) {
            {
                val activeLocalWsPath = workspaceGitTargetPath(
                    com.agclio.data.preferences.AuthPreferences.currentRemoteMode, state.currentConv?.isCloud == true,
                    localProject?.path, state.currentConv?.workspaceUri,
                )
                ChatComposerWorkspaceControl(
                    workspaceExpanded = workspaceExpanded,
                    workspaceTab = workspaceTab,
                    workspaceAnchorState = workspaceAnchorState,
                    workspaceTransition = workspaceTransition,
                    showLocalRuntime = showLocalRuntime && state.currentConv?.isCloud != true,
                    workspaceRuntimeId = workspaceRuntimeId,
                    cloudWorkspace = state.currentConv?.isCloud == true,
                    bottomWorkspaceName = bottomWorkspaceName,
                    activeLocalWorkspacePath = activeLocalWsPath,
                    panelWidth = panelWidth,
                    panelHeight = panelHeight,
                    onExpandedChange = { workspaceExpanded = it },
                    onTabChange = { workspaceTab = it },
                    onAnchorChange = { workspaceAnchorState.value = it },
                    onOpenTerminal = callbacks.onOpenTerminal,
                    onSelectWorktree = { path, name ->
                        viewModel.selectChatGitWorktree(state.currentConv, activeLocalWsPath.orEmpty(), path, name)
                    },
                    onOpenGitWorkbench = { path, worktrees -> viewModel.openChatGitWorkbench(state.currentConv, path, worktrees) },
                    workspacePicker = workspacePicker,
                )
            }
        } else null,
        allowQueueWhileStreaming = canSendWhileRunning || sideQuestionWhileRunning,
        textFieldState = inputState,
        onOpenModelSelector = { callbacks.onSetModelPopoverOpen(true) },
        isStreaming = isActivelyRunning,
        isBackgroundActive = isBackgroundActive,
        onSendMessage = { text ->
            if(offlineSubmissionInFlight || offlineRows.any{it.awaitingEditorTransfer}) {
                offlineBackend?.refreshOfflineOutbox()
                AppToastHelper.showToast(context.getString(R.string.outbox_transfer_pending),ChatToastType.INFO)
                return@ChatInputBar
            }
            val queueLocal = offlineBackend!=null && availability.isAuth &&
                !text.trimStart().startsWith("/") && !state.isDictating && effectiveDeliveryMode!="steer" &&
                (localHostStatus !is com.agclio.data.local.LocalServerStatus.Running ||
                    !availability.isOnline || offlineRows.any{it.phase!=com.agclio.data.session.OutboxPhase.ACCEPTED})
            val sideQuestion = explicitSideQuestion(text) != null
            if (isActivelyRunning && !canSendWhileRunning && !(sideQuestion && sideQuestionWhileRunning)) {
                AppToastHelper.showToast(
                    if (attachments.isNotEmpty()) context.getString(R.string.composer_busy_attachments)
                    else context.getString(R.string.composer_busy_reply),
                    ChatToastType.INFO
                )
                return@ChatInputBar
            }
            workspaceExpanded = false
            val appCmd = if (!sideQuestion && isClaudeChat && attachments.isEmpty()) viewModel.claudeAppCommand(text) else null
            val codexCmd = if (!sideQuestion && isCodexChat && attachments.isEmpty()) viewModel.codexAppCommand(text) else null
            if (codexCmd != null) {
                val ok = runCatching { handleCodexCommand(codexCmd) }
                    .onFailure { err ->
                        AppToastHelper.showToast(
                            err.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.composer_command_failed),
                            ChatToastType.ERROR
                        )
                    }.isSuccess
                if (ok) {
                    viewModel.clearDraft(activeConversationKey)
                    inputState.clearText()
                }
                return@ChatInputBar
            }
            if (isClaudeChat && attachments.any { a ->
                    a.isAudio || a.mimeType?.startsWith("audio/") == true || a.mimeType?.startsWith("video/") == true
                }) {
                // Validation failed: preserve user's draft in inputState
                AppToastHelper.showToast(
                    context.getString(R.string.main_ui_claude_can_t_read_audio_or_video),
                    ChatToastType.ERROR
                )
                return@ChatInputBar
            }
            var outgoingText = text
            if (selectedMentionTargets.isNotEmpty()) {
                val targets = selectedMentionTargets
                val prompt = text.trim()
                if (teamParentNode != null && attachments.isEmpty() && prompt.isNotBlank()) {
                    val callerSessionId = teamParentNode.sessionId
                    val worktree = teamParentNode.worktreePath
                    val handoff = buildMentionHandoffContext(viewModel.messages.value)
                    val taskTitle = buildMentionTaskTitle(prompt)
                    selectedMentionTargets = emptyList()
                    callbacks.onSetTeamMentionOpen(false)
                    inputState.clearText()
                    viewModel.viewModelScope.launch {
                        var dispatched = 0
                        for (target in targets) {
                            val res = try {
                                viewModel.teamRuntime.dispatchDirectMention(
                                    callerSessionId = callerSessionId,
                                    profileId = target.id,
                                    prompt = prompt,
                                    worktreePath = worktree,
                                    handoffContext = handoff,
                                    title = taskTitle,
                                )
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                com.agclio.data.agent.team.TeamToolResult(false, e.message.orEmpty())
                            }
                            if (res.ok) dispatched++
                            else AppToastHelper.showToast(
                                context.getString(R.string.chat_local_team_mention_dispatch_failed, target.displayName.ifBlank { target.id }),
                                ChatToastType.ERROR,
                            )
                        }
                        if (dispatched > 0) {
                            AppToastHelper.showToast(
                                context.getString(R.string.chat_local_team_mention_dispatched, dispatched),
                                ChatToastType.INFO,
                            )
                        } else {
                            if (inputState.text.isBlank()) {
                                inputState.edit { replace(0, length, prompt) }
                            }
                            if (selectedMentionTargets.isEmpty()) {
                                selectedMentionTargets = targets
                            }
                        }
                    }
                    return@ChatInputBar
                }
                if (prompt.isNotBlank() || attachments.isNotEmpty()) {
                    outgoingText = buildMentionDelegationMessage(targets, prompt)
                    selectedMentionTargets = emptyList()
                    callbacks.onSetTeamMentionOpen(false)
                }
            }
            val originKey = activeConversationKey
            val originStorageScope = latestStorageScope
            // The bar trims the wire payload. Compare against the exact editor snapshot,
            // not a second trim that could swallow edits made while uploads are pending.
            val submittedDraft = inputState.text.toString()
            if (appCmd != null) {
                val ok = runCatching { handleClaudeCommand(appCmd) }
                    .onFailure { err ->
                        AppToastHelper.showToast(
                            err.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.composer_command_failed),
                            ChatToastType.ERROR
                        )
                    }.isSuccess
                if (ok) {
                    viewModel.clearDraft(originKey, originStorageScope)
                    if (latestConversationKey == originKey && latestStorageScope == originStorageScope && inputState.text.toString() == submittedDraft) {
                        inputState.clearText()
                    }
                }
                return@ChatInputBar
            }
            val canOptimisticClear = !queueLocal && currentConv?.acpProvider == null && !isUploadingAttachment &&
                (attachments.isEmpty() || !isReadOnlyChat)
            fun originFocused() = latestConversationKey == originKey && latestStorageScope == originStorageScope
            fun editorDraft() = androidx.compose.ui.text.input.TextFieldValue(inputState.text.toString(), inputState.selection)
            fun showRecoveredDraft(draft: androidx.compose.ui.text.input.TextFieldValue) = inputState.edit {
                replace(0, length, draft.text)
                selection = draft.selection
            }

            if (queueLocal) offlineSubmissionInFlight = true
            viewModel.sendMessage(
                content = outgoingText,
                originalEditorText = submittedDraft,
                requestOfflineQueue = queueLocal,
                onSubmissionStored = {
                    if (canOptimisticClear) {
                        callbacks.onUserSentMessage()
                        inputState.clearText()
                        // Invalidate older composer writes at handoff, not when a provider-specific send result arrives.
                        viewModel.settleOptimisticDraft(originStorageScope, editorDraft())
                    }
                },
                deliveryMode = effectiveDeliveryMode,
                onUndelivered = { failedId, failedText ->
                    val failedScope = if (failedId == originKey) originStorageScope else viewModel.composerDraftScope(failedId)
                    val visible = latestConversationKey == failedId && latestStorageScope == failedScope &&
                        (!allowAcpConnectionWait || viewModel.currentConversation.value?.id == failedId)
                    val recovered = viewModel.restoreFailedDraft(failedId, failedText, if (visible) editorDraft() else null, failedScope)
                    if (visible) showRecoveredDraft(recovered)
                },
                onOutcome = outcome@{ result ->
                    if (result == SendMessageResult.QUEUED_FOR_CONNECTION || result == SendMessageResult.QUEUED_FOR_UPLOAD) return@outcome
                    if (queueLocal) offlineSubmissionInFlight = false
                    if (result == SendMessageResult.SUBMITTED || result == SendMessageResult.UNCONFIRMED) {
                        if (canOptimisticClear) return@outcome
                        val visible = originFocused()
                        if (visible) callbacks.onUserSentMessage()
                        if (viewModel.finishSubmittedDraft(originKey, submittedDraft, if (visible) editorDraft() else null, originStorageScope) &&
                            originFocused()
                        ) inputState.clearText()
                    } else if (canOptimisticClear && originFocused() && inputState.text.isEmpty()) {
                        showRecoveredDraft(viewModel.restoreFailedDraft(originKey, submittedDraft, null, originStorageScope))
                    }
                },
            )
        },
        onStopStreaming = { callbacks.onOpenStopConfirm() },
        attachments = attachments,
        isUploadingAttachment = isUploadingAttachment,
        attachmentProgress = attachmentProgress,
        onRemoveAttachment = { viewModel.removeAttachment(it) },
        onAttachClick = { callbacks.onOpenAttachmentSelector() },
        focusRequester = chatInputFocusRequester,
        queuedMessages = allQueuedMessages,
        onResumeQueued = currentConv?.takeIf { rustChrome.canResumeDshQueue && !isReadOnlyChat }?.let { conv ->
            { viewModel.dshBackend.resumeQueue(conv.id) }
        },
        onSendQueuedNow = { viewModel.sendQueuedNow(currentConv?.id, it) },
        onDeleteQueued = { viewModel.deleteQueued(currentConv?.id, it) },
        onRecallQueued = { msg ->
            val recalled = com.agclio.data.remote.PromptExpansion.collapse(msg.text).trim()
            if (msg.canDelete && recalled.isNotEmpty()) {
                viewModel.deleteQueued(currentConv?.id, msg.id)
                val existing = inputState.text.toString()
                val merged = if (existing.isBlank()) recalled else "$existing\n$recalled"
                inputState.edit {
                    replace(0, length, merged)
                    selection = androidx.compose.ui.text.TextRange(merged.length)
                }
                runCatching { chatInputFocusRequester.requestFocus() }
            }
        },
        isDictating = state.isDictating,
        onToggleDictation = callbacks.onToggleDictation,
        recording = callbacks.recording,
        onStartVoiceMode = callbacks.onStartVoiceMode.takeIf { availability.canSubmit }
    )
    }

    ChatComposerModelControls(
        viewModel = viewModel,
        inputState = inputState,
        state = state,
        callbacks = callbacks,
        composerSpanState = composerSpanState,
        activeModelAnchorState = modelAnchorState,
        modelMenuTrigger = modelMenuTrigger,
        activeControls = activeControls,
        unifiedControls = unifiedControls,
        hasBackendControls = hasBackendControls,
        isUploadingAttachment = isUploadingAttachment,
    )

    ChatComposerQuickModelPopoverHost(
        viewModel = viewModel,
        state = state,
        currentConv = currentConv,
        activeControls = activeControls,
        composerWidthPx = composerWidthPx,
        quickModelOpen = state.isModelAnchorOwnerActive && quickModelOpen,
        quickModels = quickModels,
        activeQuickModelId = activeQuickModelId,
        quickAnchorState = modelAnchorState,
        quickDrag = quickDrag,
        onFinishQuickModel = ::finishQuickModel,
        modelMenuTrigger = modelMenuTrigger,
    )
}

@Composable
private fun ChatComposerLiveStripsImeAware(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    baseCollapseLightStrips: Boolean,
    workspaceCapsuleVisibleState: State<Boolean>,
    onSelectPromptSuggestion: (String) -> Unit,
    onSwitchModel: () -> Unit,
) {
    val collapseLightStrips = baseCollapseLightStrips &&
        !workspaceCapsuleVisibleState.value &&
        !WindowInsets.isImeVisible
    ChatComposerLiveStrips(
        viewModel = viewModel,
        state = state,
        collapseLightStrips = collapseLightStrips,
        onSelectPromptSuggestion = onSelectPromptSuggestion,
        onSwitchModel = onSwitchModel,
    )
}

@Composable
private fun ChatComposerImeVisibilityScope(
    workspaceCapsuleVisibleState: State<Boolean>,
    forceWorkspaceCapsuleVisible: Boolean,
    baseScrollCollapseAllowed: Boolean,
    content: @Composable (workspaceCapsuleVisible: Boolean, scrollCollapseComposer: Boolean) -> Unit,
) {
    val capsuleVisible = workspaceCapsuleVisibleState.value
    val imeVisible = WindowInsets.isImeVisible
    val effectiveCapsuleVisible = capsuleVisible || forceWorkspaceCapsuleVisible || imeVisible
    val effectiveScrollCollapse = baseScrollCollapseAllowed && !capsuleVisible && !imeVisible
    content(effectiveCapsuleVisible, effectiveScrollCollapse)
}
