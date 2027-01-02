package com.agclio.ui.chat

import com.agclio.data.session.toProviderId

import com.agclio.data.session.blocksComposer

import com.agclio.core.voice.VoiceSessionPhase
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.preferences.ChatDisplayPrefs
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.LocalChatDisplayMode
import com.agclio.ui.components.LocalChatVisualStyle
import com.agclio.ui.components.LocalFileLinkHandler
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.agclio.ui.team.DotMessageNotifications
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    onNavigateToIde: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    onNavigateToVideo: (() -> Unit)? = null,
    isVisible: Boolean = true,
    isTopBarVisible: Boolean = isVisible,
    openRuntimeSettings: Boolean = false,
    onRuntimeSettingsOpened: () -> Unit = {},
    terminalDraftBinding: ChatTerminalDraftBinding? = null,
) {
    val context = LocalContext.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val newChatAgent by viewModel.newChatAgent.collectAsStateWithLifecycle()
    val backendControls by viewModel.activeControls.collectAsStateWithLifecycle()
    val ownerConnection by viewModel.ownerComposerConnection.collectAsStateWithLifecycle()
    val canonicalChat by viewModel.canonicalChatProjection.collectAsStateWithLifecycle()
    val canonicalMessages = canonicalChat.messages
    val artifacts by viewModel.artifacts.collectAsStateWithLifecycle()
    val attachments by viewModel.attachments.collectAsStateWithLifecycle()
    // Read the currently displayed native provider's StateFlows directly. A switched
    // flatMapLatest StateFlow may still carry the previous agent until its next emission.
    val mode = ChatAgentMode(currentConv, newChatAgent)
    val nativeModelBackend = mode.nativeAgent?.let(viewModel.backendRegistry::backendOf)
    val selectedModelId by key(nativeModelBackend) {
        (nativeModelBackend?.selectedModelId ?: viewModel.focusedSelectedModelId).collectAsStateWithLifecycle()
    }
    val availableModels by key(nativeModelBackend) {
        (if (mode.isOpenCode) viewModel.openCodeBackend.chatAvailableModels
        else nativeModelBackend?.availableModels ?: viewModel.availableModels).collectAsStateWithLifecycle()
    }
    val enabledModels by key(nativeModelBackend) {
        (when {
            mode.isAgy -> viewModel.agyEnabledModels
            mode.isOpenCode -> viewModel.openCodeBackend.chatAvailableModels
            else -> nativeModelBackend?.availableModels ?: viewModel.enabledModels
        }).collectAsStateWithLifecycle()
    }
    val isRefreshingModels by viewModel.isRefreshingModels.collectAsStateWithLifecycle()
    val rawQuotas by viewModel.quotas.collectAsStateWithLifecycle()
    val quotas = com.agclio.ui.designsystem.rememberDeferredDuringRouteMotion(rawQuotas)
    val conversationError by viewModel.conversationError.collectAsStateWithLifecycle()
    val isActivelyRunning by viewModel.isCurrentChatActivelyRunning.collectAsStateWithLifecycle()
    val isBackgroundActive by viewModel.isCurrentChatBackgroundActive.collectAsStateWithLifecycle()
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsStateWithLifecycle(initialValue = false)
    val agyHubUrl by viewModel.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val showModelQuota by viewModel.authPreferences.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by viewModel.authPreferences.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val canInspectRawPayload = com.agclio.data.preferences.AppBuildConfig.isDebug
    val defaultFoldMinimum by viewModel.authPreferences.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    remember(context) { com.agclio.data.preferences.ChatNavStylePrefs.ensureInit(context) }
    val contextNavStyle by com.agclio.data.preferences.ChatNavStylePrefs.style.collectAsStateWithLifecycle()
    val contextPosition by com.agclio.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val capsuleLongPress by com.agclio.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    val systemConnectionState by viewModel.systemConnectionState.collectAsStateWithLifecycle()
    val activeRunState = rememberFocusedChatRun(viewModel, currentConv)
    val rawActiveContextState by viewModel.activeContextState.collectAsStateWithLifecycle()
    val activeContextState = com.agclio.ui.designsystem.rememberDeferredDuringRouteMotion(rawActiveContextState)
    val rawActiveSessionUsage by viewModel.activeSessionUsage.collectAsStateWithLifecycle()
    val activeSessionUsage = com.agclio.ui.designsystem.rememberDeferredDuringRouteMotion(rawActiveSessionUsage)
    val rawActiveReportedUsage by viewModel.activeReportedUsage.collectAsStateWithLifecycle()
    val activeReportedUsage = com.agclio.ui.designsystem.rememberDeferredDuringRouteMotion(rawActiveReportedUsage)
    val chatDisplayPolicy by viewModel.chatDisplayPolicy.collectAsStateWithLifecycle()
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsStateWithLifecycle()
    val cloudProjects by com.agclio.data.session.RustBridgeControlStore.agyCloudProjects.collectAsStateWithLifecycle()
    val cloudEnabled by com.agclio.data.session.RustBridgeControlStore.agyCloudEnabled.collectAsStateWithLifecycle()
    val usedProjects by IdeDaemonManager.projects.collectAsStateWithLifecycle()
    val chatVisualStyle by ChatDisplayPrefs.visualStyle.collectAsStateWithLifecycle()

    val listedConversationId = remember(conversations, currentConv?.id) {
        currentConv?.id?.takeIf { id -> conversations.any { it.id == id } }
    }
    val isReadOnlyChat = currentConv?.readOnly == true
    val quotaSummary = if (mode.isAgy) viewModel.quotaSummary.collectAsStateWithLifecycle().value else null
    val showTopContext = showContextUsage &&
        contextPosition == com.agclio.data.preferences.ContextIndicatorPosition.TOP_CAPSULE &&
        contextNavStyle.usesBottomWorkspace

    val dialogs = rememberChatScreenDialogState(
        currentConv = currentConv, newChatAgent = newChatAgent, findConversation = viewModel::conversationFor,
    )
    LaunchedEffect(openRuntimeSettings, isVisible) {
        if (openRuntimeSettings && isVisible) {
            dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.SERVERS, returnToChat = true)
            onRuntimeSettingsOpened()
        }
    }
    var isInitialGracePeriod by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { delay(3500); isInitialGracePeriod = false }

    val busyDeliveryMode by viewModel.busyDeliveryMode.collectAsStateWithLifecycle()
    LaunchedEffect(dialogs.showSessionStats, currentConv?.id) {
        if (dialogs.showSessionStats && currentConv?.agent == AgentKind.CLAUDE &&
            currentConv?.acpProvider == null) {
            viewModel.refreshClaudeContextUsage()
        }
    }
    var dockedQuestionId by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var acpSessionSettingsTarget by remember(currentConv?.id, currentConv?.acpProvider) {
        mutableStateOf<AcpSessionSettingsTarget?>(null)
    }
    var composerWidthPx by remember { mutableIntStateOf(0) }

    ChatScreenGlobalEffects(
        viewModel = viewModel,
        drawerState = drawerState,
        isVisible = isVisible,
        systemCanSend = systemConnectionState.canSend,
        cloudEnabled = cloudEnabled,
        onOpenOpenCodeProviders = {
            dialogs.settingsRequest = ChatSettingsRequest(openCodePage = com.agclio.ui.opencode.OpenCodeSettingsPage.PROVIDERS)
        }
    )

    val statuses = rememberChatAgentStatuses(
        viewModel = viewModel,
        currentConv = currentConv,
        mode = mode,
        selectedModelId = selectedModelId,
        systemConnectionState = systemConnectionState,
        isInitialGracePeriod = isInitialGracePeriod,
        isVisible = isVisible,
        onOpenSettings = { request ->
            dialogs.settingsRequest = request.copy(returnToChat = true)
        },
        onShowClaudeLogin = { dialogs.showClaudeLogin = true },
        onResetNativeChildren = { dialogs.nativeChildrenConversation = null; dialogs.nativeLiveChildId = null },
    )

    val visibleRuntime = statuses.runtimeSelection.id
    val visibleAcpDraft = currentConv?.takeIf {
        isVisible && !openRuntimeSettings && dialogs.settingsRequest == null &&
            !AuthPreferences.isRemoteEndpoint() && !isReadOnlyChat && !it.isCloud &&
            it.acpProvider != null
    }?.id
    LaunchedEffect(viewModel, visibleAcpDraft, visibleRuntime) {
        val draftId = visibleAcpDraft ?: return@LaunchedEffect
        delay(300L)
        try {
            viewModel.prepareVisibleAcpDraft(draftId, visibleRuntime)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.d("ChatRuntime", "Selected ACP draft preparation did not complete", failure)
        }
    }
    val messages by viewModel.displayMessages.collectAsStateWithLifecycle()

    val teamDotPagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
    val draftState = rememberChatDraftState(viewModel, currentConv?.id, terminalDraftBinding) {
        teamDotPagerState.currentPage == 0 && teamDotPagerState.targetPage == 0
    }
    val composerQuote = rememberChatQuoteInsertion(draftState, currentConv?.id, isReadOnlyChat)
    ReceiveDiffReviewDraft(viewModel, currentConv?.id, isReadOnlyChat, draftState)
    val attachmentActions = rememberChatAttachmentActions(viewModel)
    val effectiveSlashCommands = rememberChatSlashCommands(
        mode, currentConv, agyHubUrl, viewModel,
    )

    val focusedModelNames by viewModel.focusedModelNames.collectAsStateWithLifecycle()
    val modelNameOf: (String) -> String = remember(mode.isClaude, focusedModelNames) {
        { id ->
            if (mode.isClaude) focusedModelNames[id]?.takeIf { it.isNotBlank() } ?: id.removePrefix("claude-")
            else focusedModelNames[id] ?: id
        }
    }
    val convKey = currentConv?.id ?: "empty"
    val firstPromptHandoff = currentConv?.firstPromptHandoff
    val shouldFoldTools = chatDisplayPolicy.mode != com.agclio.domain.model.ChatDisplayMode.DETAILED
    val foldMinimum = if (defaultFoldMinimum <= 0) 0 else defaultFoldMinimum
    var expandedToolRuns by remember(convKey) { mutableStateOf(emptySet<String>()) }
    val feedItems by rememberChatFeedItems(
        convKey, FeedInput(messages, selectedModelId, modelNameOf, chatDisplayPolicy, foldMinimum,
            planInComposer = currentConv != null && !isReadOnlyChat, firstPromptHandoff = firstPromptHandoff)
    )
    val scrollState = rememberChatListScrollState(convKey, feedItems, firstPromptHandoff?.draftId ?: convKey)
    val pendingRustRequests by viewModel.unifiedPendingRequests.collectAsStateWithLifecycle()
    val localStartup = rememberFocusedLocalStartup(viewModel, currentConv)
    val workingSnapshot = if (isReadOnlyChat) null else chatTailWorkingSnapshot(
        messages = messages,
        run = activeRunState.takeIf { it.conversationId == currentConv?.id }
            ?: com.agclio.domain.model.AgentRunSnapshot.IDLE,
        isActivelyRunning = isActivelyRunning,
        feedItems = feedItems,
        handoff = firstPromptHandoff,
        localStartup = localStartup,
        startupAgent = currentConv?.agent ?: activeRunState.agent,
        pendingNativeInteraction = pendingRustRequests?.takeIf { it.key == viewModel.chatSessionKeyFor(currentConv) }
            ?.items?.any { it.blocksComposer() } == true,
    )
    val currentModel = chatDisplayModel(
        mode, currentConv, selectedModelId,
        availableModels, enabledModels, statuses.codexModelsFailed, focusedModelNames,
        codexModelScope = if (mode.isCodex) {
            if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl
            else currentConv?.id?.let(viewModel::codexNativeRuntimeId) ?: statuses.runtimeSelection.id
        } else null,
    )
    val currentQuota = when {
        mode.isAcp -> null
        mode.isAgy -> quotas.firstOrNull { it.modelId == selectedModelId }
            ?: currentModel.takeIf {
                it.key.isNotBlank() && it.key.equals(selectedModelId, ignoreCase = true)
            }?.let { chosen -> quotas.firstOrNull { it.modelId == chosen.id } }
        else -> quotas.find { it.modelId == selectedModelId }
    }

    val conversationBackStack = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { it.toList() },
            restore = { mutableStateListOf<String>().apply { addAll(it) } }
        )
    ) { mutableStateListOf<String>() }
    val canNavigateBackConversation by remember(conversations) {
        derivedStateOf { conversationBackTargetIndex(conversationBackStack, conversations) >= 0 }
    }
    val navigateBackConversation: () -> Unit = {
        popConversationBackStack(conversationBackStack, conversations)?.let { previousId ->
            viewModel.selectConversation(previousId)
        }
    }
    BackHandler(enabled = isVisible && dialogs.showArtifactsDrawer) { dialogs.showArtifactsDrawer = false }
    BackHandler(enabled = isVisible && canNavigateBackConversation && !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !dialogs.showArtifactsDrawer) {
        navigateBackConversation()
    }

    val linkHandlers = rememberChatLinkHandlers(
        viewModel = viewModel,
        conversations = conversations,
        currentConv = currentConv,
        drawerState = drawerState,
        listState = scrollState.listState,
        feedSize = feedItems.size,
        conversationBackStack = conversationBackStack,
        onNavigateToIde = onNavigateToIde,
        onNavigateToFiles = onNavigateToFiles,
        onPreviewMarkdown = { dialogs.activeMarkdownDoc = it },
        onShowFileDetails = { dialogs.activeFileDetailsPath = it },
    )

    val commands = chatScreenCommandHandlers(
        viewModel = viewModel,
        currentConv = currentConv,
        mode = mode,
        statuses = statuses,
        dialogs = dialogs,
    )

    val conversationDirectory = currentConv?.workspaceUri.orEmpty().removePrefix("file://")
    val reviewConversationId = listedConversationId?.takeIf {
        mode.isAgy && !isReadOnlyChat && currentConv?.isCloud != true &&
            viewModel.agyBackend.rustBackend.ownsKnownSession(it)
    }
    val terminalConversationId = listedConversationId?.takeIf {
        mode.isAgy && !isReadOnlyChat && currentConv?.isCloud != true && systemConnectionState.isHubOnline
    }
    var nativeReviewOpen by remember(reviewConversationId) { mutableStateOf(false) }
    var nativeTerminalsOpen by remember(terminalConversationId, agyHubUrl) { mutableStateOf(false) }
    val canOpenCodexSessionActions = !isReadOnlyChat && mode.isCodex &&
        currentConv?.sessionId?.isNotBlank() == true && currentConv?.isCloud != true
    val openAgyBackgroundTerminals: (() -> Unit)? = terminalConversationId?.let { { nativeTerminalsOpen = true } }
    val openBackgroundTerminals: (() -> Unit)? = if (canOpenCodexSessionActions) {
        { commands.handleCodexCommand(com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.BACKGROUND_TERMINALS) }
    } else openAgyBackgroundTerminals

    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val materialPageActive = com.agclio.ui.designsystem.LocalMaterialPageActive.current ?: isVisible
    val baseModelAnchorOwnerActive = isVisible && materialPageActive && !isReadOnlyChat &&
        lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
        dialogs.settingsRequest == null && !dialogs.showArtifactsDrawer
    val modelAnchorOwnerActive by remember(baseModelAnchorOwnerActive, drawerState, teamDotPagerState) {
        derivedStateOf {
            baseModelAnchorOwnerActive &&
                drawerState.currentValue == DrawerValue.Closed && drawerState.targetValue == DrawerValue.Closed &&
                !drawerState.isAnimationRunning && teamDotPagerState.currentPage == 0 && teamDotPagerState.targetPage == 0
        }
    }
    // New owner means a new popup lifetime; no stale close callback can affect the next owner.
    val modelPopoverState = remember(draftState.activeConversationKey, currentConv?.agent ?: newChatAgent,
        currentConv?.acpProvider, visibleRuntime, modelAnchorOwnerActive) { mutableStateOf(false) }
    var showModelPopover by modelPopoverState
    val teamDotController = com.agclio.ui.team.rememberTeamDotController(
        viewModel = viewModel,
    )

    val dotRoomRequest by DotMessageNotifications.pendingRoom.collectAsStateWithLifecycle()
    LaunchedEffect(dotRoomRequest, isVisible, lifecycleState) {
        val room = dotRoomRequest ?: return@LaunchedEffect
        if (!isVisible || !lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@LaunchedEffect
        val store = teamDotController.convStore
        if (store.threads.value.none { it.id == room }) {
            DotMessageNotifications.consumeOpen(room)
            return@LaunchedEffect
        }
        // Warm only the requested room off the UI thread; room switching retains its existing behavior.
        withContext(Dispatchers.IO) { store.messagesOfThread(room) }
        if (DotMessageNotifications.pendingRoom.value != room) return@LaunchedEffect
        teamDotController.switchToRoom(room)
        if (store.activeThreadId.value == room) {
            dialogs.settingsRequest = null
            dialogs.showArtifactsDrawer = false
            acpSessionSettingsTarget = null
            nativeReviewOpen = false
            nativeTerminalsOpen = false
            if (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) drawerState.close()
            teamDotPagerState.animateScrollToPage(1)
        }
        DotMessageNotifications.consumeOpen(room)
    }
    com.agclio.ui.team.ObserveDotNotificationRoom(
        controller = teamDotController,
        visible = isVisible && materialPageActive &&
            lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            dialogs.settingsRequest == null && !dialogs.showArtifactsDrawer &&
            acpSessionSettingsTarget == null && !nativeReviewOpen && !nativeTerminalsOpen &&
            drawerState.currentValue == DrawerValue.Closed && drawerState.targetValue == DrawerValue.Closed &&
            teamDotPagerState.currentPage == 1 && teamDotPagerState.targetPage == 1,
    )

    val pendingVideoEditPrompt by com.agclio.ui.team.TeamDotVideoHandoff.pendingPrompt.collectAsStateWithLifecycle()
    LaunchedEffect(pendingVideoEditPrompt, isVisible) {
        if (!isVisible || pendingVideoEditPrompt == null) return@LaunchedEffect
        val prompt = com.agclio.ui.team.TeamDotVideoHandoff.consume() ?: return@LaunchedEffect
        teamDotPagerState.animateScrollToPage(1)
        teamDotController.openOrCreateVideoRoomAndSend(prompt.prompt, prompt.project)
    }
    val dotVoiceBridge = remember(teamDotController) {
        DotVoiceBridge(
            prepareCall = teamDotController::prepareVoiceCall,
            canSend = teamDotController::canDispatchVoiceTurn,
            dispatchTurn = teamDotController::dispatchVoiceTurn,
            interruptTurn = teamDotController::interruptVoiceTurn,
            finishCall = teamDotController::recordCallSummary,
            closeCall = teamDotController::closeVoiceCall,
        )
    }
    val voice = key(viewModel, currentConv?.agent ?: newChatAgent) {
        rememberChatVoiceBinding(
            viewModel, currentConv?.id, draftState,
            visible = isVisible && dialogs.settingsRequest == null && !dialogs.showArtifactsDrawer &&
                !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open,
            readOnly = isReadOnlyChat, messages = canonicalMessages,
            running = isActivelyRunning,
            onSubmitted = scrollState.onUserSentMessage,
            dotVoiceBridge = dotVoiceBridge,
            developmentInputActive = teamDotPagerState.currentPage == 0 && teamDotPagerState.targetPage == 0,
        )
    }
    BackHandler(
        enabled = isVisible && teamDotPagerState.currentPage == 1 &&
            dialogs.settingsRequest == null && !dialogs.showArtifactsDrawer &&
            voice.session.phase == VoiceSessionPhase.IDLE
    ) {
        scope.launch { teamDotPagerState.animateScrollToPage(0) }
    }
    val resolvedEngineStatus = statuses.engineStatus(mode)
    val timelineUiState = ChatTimelineUiState(
        currentConv = currentConv,
        isExistingConversation = listedConversationId != null && currentConv?.title != "New Chat",
        messages = messages,
        hasLocalAcpHistoryMessages = currentConv?.id?.let { it == canonicalChat.localAcpHistoryConversationId } == true,
        feedItems = feedItems,
        artifacts = artifacts,
        attachments = attachments,
        messageCheckpoints = messageCheckpoints,
        expandedToolRuns = expandedToolRuns,
        activeConversationKey = draftState.activeConversationKey,
        agyHubUrl = agyHubUrl,
        isAgyChat = mode.isAgy,
        isClaudeChat = mode.isClaude,
        isOpenCodeChat = mode.isOpenCode,
        isCodexChat = mode.isCodex,
        isDshChat = mode.isDsh,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        systemConnectionState = systemConnectionState,
        conversationError = conversationError,
        connectingAcp = mode.isAcp && backendControls?.conversationId == currentConv?.id &&
            backendControls?.connection == com.agclio.data.agent.AgentConnection.CONNECTING,
        engineStatus = resolvedEngineStatus,
        effectiveSlashCommands = effectiveSlashCommands,
        slashTrigger = draftState.slashTrigger,
        mentionTrigger = draftState.mentionTrigger,
        shouldAutoScrollState = scrollState.shouldAutoScrollState,
        isUserDraggingState = scrollState.isUserDraggingState,
        workingSnapshot = workingSnapshot,
        dockedQuestionId = dockedQuestionId,
        showToolResults = chatDisplayPolicy.showToolResults,
        backgroundTaskCount = activeRunState.takeIf { it.conversationId == currentConv?.id }?.backgroundTaskCount,
        backgroundTaskSummary = activeRunState.takeIf { it.conversationId == currentConv?.id }?.backgroundTaskSummary,
        speakingMessageId = voice.speakingId
    )
    val latestCurrentConvId by rememberUpdatedState(currentConv?.id)
    val latestIsCodex by rememberUpdatedState(mode.isCodex)
    val timelineCallbacks = remember(
        commands.handleClaudeCommand,
        commands.handleCodexCommand,
        canInspectRawPayload,
        dialogs,
        scrollState.onUserSentMessage,
        scrollState.onResumeFollowTail,
        scrollState.onPauseFollowTail,
        openBackgroundTerminals,
        composerQuote,
        voice.voiceEnabled,
        voice.toggleSpeech,
    ) {
        ChatTimelineCallbacks(
            handleClaudeCommand = commands.handleClaudeCommand,
            handleCodexCommand = commands.handleCodexCommand,
            onOpenLocalServerOutput = { dialogs.showLocalServerOutputDialog = true },
            onShowRawPayload = if (canInspectRawPayload) { { dialogs.showRawPayloadDialog = it } } else null,
            onOpenReplyTelemetry = { msg ->
                dialogs.telemetryFocusMessage = msg
                dialogs.showSessionStats = true
            },
            onPendingMessageAction = { dialogs.pendingMessageAction = it },
            onRestoreCheckpoint = { dialogs.restoreSheetFor = it },
            onOpenArtifactsDrawer = { dialogs.showArtifactsDrawer = true },
            onSetExpandedToolRuns = { expandedToolRuns = it },
            onUserSentMessage = scrollState.onUserSentMessage,
            onResumeFollowTail = scrollState.onResumeFollowTail,
            onPauseFollowTail = scrollState.onPauseFollowTail,
            onOpenBackgroundTasks = openBackgroundTerminals,
            onOpenCodexNativeChild = { childId ->
                if (latestIsCodex) {
                    dialogs.nativeLiveChildId = childId
                    dialogs.nativeChildrenConversation = latestCurrentConvId
                }
            },
            onQuote = { composerQuote.insert(it, false) },
            onSwipeQuote = { composerQuote.insert(it, true) },
            onToggleSpeak = if (voice.voiceEnabled) voice.toggleSpeech else { _, _ -> }
        )
    }
    val composerUiState = ChatComposerUiState(
        swipeQuote = composerQuote.preview,
        currentConv = currentConv,
        canWakeLocalCli = !AuthPreferences.isRemoteEndpoint() && currentConv?.isCloud != true &&
            (statuses.hasChosenAgents || currentConv?.acpProvider != null) && statuses.localRuntimeEntry == null && !(mode.isDsh && statuses.dshRemote),
        draftAgent = newChatAgent,
        routedControls = backendControls,
        ownerConnection = ownerConnection?.takeIf { (owner, _) ->
            currentConv?.let { it.id == owner.conversationId && it.toProviderId() == owner.provider } == true
        }?.second,
        conversationError = conversationError,
        messages = messages,
        attachments = attachments,
        cloudProjects = cloudProjects,
        claudePending = statuses.claudePending,
        openCodePending = statuses.openCodePending,
        claudeChatState = statuses.claudeChatState,
        claudeState = statuses.claudeState,
        openCodeState = statuses.openCodeChatState,
        codexState = statuses.codexEffectiveState,
        busyDeliveryMode = busyDeliveryMode,
        shouldFoldTools = shouldFoldTools,
        activeConversationKey = draftState.activeConversationKey,
        selectedModelId = selectedModelId,
        currentModel = currentModel,
        currentQuota = currentQuota,
        enabledModels = enabledModels,
        navStyle = contextNavStyle,
        systemConnectionState = if (mode.isAgy) statuses.agyHubConnection else systemConnectionState,
        isAgyChat = mode.isAgy,
        isClaudeChat = mode.isClaude,
        isOpenCodeChat = mode.isOpenCode,
        isCodexChat = mode.isCodex,
        isDshChat = mode.isDsh,
        setupEntry = statuses.ownerSetup ?: resolvedEngineStatus?.takeIf { it.requiresSetup || it == statuses.agentChoiceEntry },
        dshConnected = statuses.dshConnected,
        dshRuntimeStatus = statuses.dshRuntimeStatus,
        dshAccountState = statuses.dshAccountState,
        dshPendingApprovals = statuses.dshPendingApprovals,
        dshPendingQuestions = statuses.dshPendingQuestions,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isBackgroundActive = isBackgroundActive,
        serverRestarting = statuses.currentRestarting,
        agyNotInstalled = statuses.agyNotInstalled && mode.isAgy,
        activeRunState = activeRunState,
        activeContextState = activeContextState,
        isAttachmentMenuOpen = dialogs.showAttachmentSelector,
        isTeamMentionOpen = dialogs.showTeamMention,
        attachmentAnchorState = dialogs.attachmentAnchorState,
        attachmentMenuTrigger = dialogs.attachmentMenuTrigger,
        isModelPopoverOpen = modelAnchorOwnerActive && showModelPopover,
        isModelAnchorOwnerActive = modelAnchorOwnerActive,
        showModelQuota = showModelQuota,
        showContextUsage = showContextUsage && !showTopContext,
        contextAtComposerTop = contextPosition == com.agclio.data.preferences.ContextIndicatorPosition.COMPOSER_TOP,
        isDictating = voice.dictating,
        rustAuthStatus = statuses.focusedRustAuth,
        rustPreflightProvider = statuses.focusedRustPreflight,
    )
    fun openAcpSessionSettings(target: AcpSessionSettingsTarget) {
        val chat = viewModel.currentConversation.value ?: return
        if (!isVisible || isReadOnlyChat || chat.id != target.conversationId || chat.acpProvider != target.providerId) return
        if (resolveAcpSessionSettingsTarget(chat, viewModel.acpControls(chat.id)) == target) {
            acpSessionSettingsTarget = target
        }
    }
    val latestCurrentConv by rememberUpdatedState(currentConv)
    val latestChatDisplayPolicy by rememberUpdatedState(chatDisplayPolicy)
    val composerCallbacks = remember(
        statuses.openClaudeSetup,
        commands.handleClaudeCommand,
        commands.handleCodexCommand,
        statuses.openClaudeChatLogin,
        dialogs,
        viewModel,
        scrollState.onUserSentMessage,
        onNavigateToTerminal,
        voice.voiceEnabled,
        voice.toggleDictation,
        voice.recording,
        voice.startSession,
        composerQuote.update,
        modelPopoverState,
        modelAnchorOwnerActive,
    ) {
        ChatComposerCallbacks(
            openClaudeSetup = statuses.openClaudeSetup,
            handleClaudeCommand = commands.handleClaudeCommand,
            handleCodexCommand = commands.handleCodexCommand,
            showToast = { msg, type -> AppToastHelper.showToast(msg, type) },
            onOpenClaudeLogin = statuses.openClaudeChatLogin,
            onOpenCloudProjects = { dialogs.showCloudProjects = true },
            onOpenCloudPreview = { dialogs.showCloudPreview = true },
            onOpenCloudRunCommand = { viewModel.openChatCloudCommand(latestCurrentConv) },
            onOpenModelSelector = { dialogs.showModelSelector = true },
            onSetModelPopoverOpen = { showModelPopover = it && modelAnchorOwnerActive },
            onOpenAcpSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.AGENTS) },
            onOpenAttachmentSelector = {
                showModelPopover = false
                if (dialogs.showTeamMention) dialogs.showTeamMention = false
                else dialogs.showAttachmentSelector = !dialogs.showAttachmentSelector
            },
            onSetTeamMentionOpen = { open ->
                if (open) {
                    showModelPopover = false
                    dialogs.showAttachmentSelector = false
                }
                dialogs.showTeamMention = open
            },
            onOpenStopConfirm = { dialogs.showStopConfirmDialog = true },
            onSetExpandedToolRuns = { expandedToolRuns = it },
            onUserSentMessage = scrollState.onUserSentMessage,
            onOpenChatTelemetry = {
                dialogs.telemetryFocusMessage = null
                dialogs.showSessionStats = true
            },
            onOpenTerminal = onNavigateToTerminal,
            onOpenCodexGoal = { dialogs.showCodexGoal = true },
            onToggleDictation = if (voice.voiceEnabled) voice.toggleDictation else null,
            recording = voice.recording,
            onStartVoiceMode = if (voice.voiceEnabled) voice.startSession else null,
            onUpdateSwipeQuote = composerQuote.update,
        )
    }

    val drawerFullyOpen by remember(drawerState) {
        derivedStateOf { drawerState.currentValue == DrawerValue.Open && !drawerState.isAnimationRunning }
    }
    val chatMaterialVisible = com.agclio.ui.designsystem.LocalMaterialPageActive.current ?: isVisible
    val hasChatHostOverlay = nativeReviewOpen || nativeTerminalsOpen ||
        dialogs.projectContextWorkspace != null || dialogs.showProjectPickerDialog ||
        dialogs.showAccountsDialog || dialogs.showAttachmentSelector || dialogs.showTeamMention
    CompositionLocalProvider(
        LocalChatVisualStyle provides chatVisualStyle,
        LocalChatDisplayMode provides chatDisplayPolicy.mode,
        LocalFileLinkHandler provides linkHandlers.fileLinkHandler,
        androidx.compose.ui.platform.LocalUriHandler provides linkHandlers.safeUriHandler
    ) {
        com.agclio.ui.designsystem.DsMaterialHost(
            enabled = chatMaterialVisible && dialogs.settingsRequest == null && (!drawerFullyOpen || hasChatHostOverlay),
            useDeepChromaBackground = true
        ) {
        if (nativeReviewOpen && reviewConversationId != null) {
            AgyHubReviewDialog(reviewConversationId, viewModel.agyBackend.rustBackend) { nativeReviewOpen = false }
        }
        if (nativeTerminalsOpen && terminalConversationId != null) {
            AgyHubTerminalsSheet(terminalConversationId, viewModel.agyBackend.rustBackend) { nativeTerminalsOpen = false }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            ChatHistoryNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = isVisible && dialogs.settingsRequest == null && teamDotPagerState.currentPage == 0,
                drawerContent = {
                    ChatHistoryDrawerHost(
                        viewModel = viewModel,
                        drawerState = drawerState,
                        listState = scrollState.listState,
                        conversations = conversations,
                        enabledAgents = statuses.enabledAgents,
                        currentConv = currentConv,
                        systemConnectionState = systemConnectionState,
                        conversationError = conversationError,
                        isActivelyRunning = isActivelyRunning,
                        feedItems = feedItems,
                        onOpenSettings = { dialogs.settingsRequest = ChatSettingsRequest() },
                        onOpenAgentTeamSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.AGENT_TEAM) },
                        onOpenTeamDot = { scope.launch { teamDotPagerState.animateScrollToPage(1) } },
                        onOpenAccounts = { dialogs.showAccountsDialog = true },
                        onOpenProjects = {
                            dialogs.showProjectPickerDialog = true
                        },
                        onOpenProjectInstructions = { dialogs.projectContextWorkspace = it },
                        onNavigateToTerminal = onNavigateToTerminal,
                        onNavigateToFiles = onNavigateToFiles,
                        onNavigateToVideo = onNavigateToVideo,
                        isAtBottomState = scrollState.isAtBottomState,
                        onClearConversationBackStack = { conversationBackStack.clear() },
                        onRemoveConversationFromBackStack = { id -> conversationBackStack.removeAll { it.equals(id, ignoreCase = true) } },
                        isVisible = isVisible,
                        onPauseFollowTail = scrollState.onPauseFollowTail,
                    )
                }
            ) {
                val pagerScrollEnabled = isVisible && dialogs.settingsRequest == null &&
                    !dialogs.showArtifactsDrawer &&
                    !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open &&
                    voice.session.phase == VoiceSessionPhase.IDLE
                HorizontalPager(
                    state = teamDotPagerState,
                    modifier = Modifier.fillMaxSize().nestedScroll(
                        rememberHistoryPagerEdgeHandoff(teamDotPagerState, drawerState, pagerScrollEnabled)
                    ),
                    userScrollEnabled = pagerScrollEnabled,
                    beyondViewportPageCount = 0,
                ) { page ->
                    if (page == 0) {
                        Box(modifier = Modifier.fillMaxSize()) {
                ChatNativeOverlaysHost(
                    viewModel = viewModel,
                    currentConv = currentConv,
                    mode = mode,
                    statuses = statuses,
                    newChatAgent = newChatAgent,
                    conversationDirectory = conversationDirectory,
                    isActivelyRunning = isActivelyRunning,
                    showCodexBackgroundTerminals = dialogs.showCodexBackgroundTerminals,
                    onDismissCodexBackgroundTerminals = { dialogs.showCodexBackgroundTerminals = false },
                    showCodexGoal = dialogs.showCodexGoal,
                    onDismissCodexGoal = { dialogs.showCodexGoal = false },
                    nativeChildrenConversation = dialogs.nativeChildrenConversation,
                    nativeLiveChildId = dialogs.nativeLiveChildId,
                    onDismissNativeChildren = { dialogs.nativeChildrenConversation = null; dialogs.nativeLiveChildId = null },
                )
                PendingAgyLoginDialogsHost(
                    viewModel = viewModel,
                    onForwardLoginCallback = { url, cb -> viewModel.forwardLoginCallback(url, cb) }
                )
                ChatScreenScaffold(
                    viewModel = viewModel,
                    drawerState = drawerState,
                    currentConv = currentConv,
                    conversations = conversations,
                    messages = messages,
                    canonicalMessages = canonicalMessages,
                    hasFeedItems = feedItems.isNotEmpty(),
                    mode = mode,
                    statuses = statuses,
                    dialogs = dialogs,
                    scrollState = scrollState,
                    draftState = draftState,
                    linkHandlers = linkHandlers,
                    timelineUiState = timelineUiState,
                    timelineCallbacks = timelineCallbacks,
                    composerUiState = composerUiState,
                    composerCallbacks = composerCallbacks,
                    cloudEnabled = cloudEnabled,
                    cloudProjects = cloudProjects,
                    usedProjects = usedProjects,
                    systemConnectionState = systemConnectionState,
                    conversationError = conversationError,
                    isLocalToolsInstalled = isLocalToolsInstalled,
                    isReadOnlyChat = isReadOnlyChat,
                    isActivelyRunning = isActivelyRunning,
                    isVisible = isVisible,
                    isBrowserSurfaceVisible = isVisible && teamDotPagerState.currentPage == 0 && teamDotPagerState.targetPage == 0,
                    isTopBarVisible = isTopBarVisible,
                    contextNavStyle = contextNavStyle,
                    showTopContext = showTopContext,
                    capsuleLongPress = capsuleLongPress,
                    activeContextState = activeContextState,
                    activeSessionUsage = activeSessionUsage,
                    activeReportedUsage = activeReportedUsage,
                    newChatAgent = newChatAgent,
                    onOpenNativeReview = remember(reviewConversationId) { reviewConversationId?.let { { nativeReviewOpen = true } } },
                    onOpenNativeTerminals = openAgyBackgroundTerminals,
                    onOpenMcp = resolveOpenMcpAction(
                        isReadOnlyChat = isReadOnlyChat,
                        mode = mode,
                        commands = commands,
                        dialogs = dialogs,
                        currentConv = currentConv,
                        isAgyAcpChat = statuses.isAgyAcpChat,
                    ),
                    conversationBackStack = conversationBackStack,
                    canNavigateBackConversation = canNavigateBackConversation,
                    navigateBackConversation = navigateBackConversation,
                    composerWidthPx = composerWidthPx,
                    onComposerWidthChanged = { composerWidthPx = it },
                    onDockedQuestionChanged = { dockedQuestionId = it },
                )
                        }
                    } else {
                        CompositionLocalProvider(
                            com.agclio.ui.components.LocalMemoryNamespace provides com.agclio.data.memory.MemoryBridgeClient.DOT_NAMESPACE
                        ) {
                            com.agclio.ui.team.TeamDotScreen(
                                controller = teamDotController,
                                onBackToChat = { scope.launch { teamDotPagerState.animateScrollToPage(0) } },
                                onStartVoiceCall = if (voice.voiceEnabled && voice.session.phase == VoiceSessionPhase.IDLE) {
                                    { voice.startCascadedSession?.invoke() }
                                } else null,
                                onOpenVideoStudio = onNavigateToVideo,
                                dictation = voice.dotDictation,
                                isBrowserSurfaceVisible = isVisible && dialogs.settingsRequest == null &&
                                    teamDotPagerState.currentPage == 1 && teamDotPagerState.targetPage == 1,
                            )
                        }
                    }
                }
            }

            ChatBtwSideQuestionOverlayHost(
                viewModel = viewModel,
                currentConvId = currentConv?.id,
                visibleBase = teamDotPagerState.currentPage == 0 &&
                    isVisible && dialogs.settingsRequest == null &&
                    !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp).zIndex(5f),
            )

            ChatScreenDialogsHost(
                viewModel = viewModel,
                drawerState = drawerState,
                currentConv = currentConv,
                conversations = conversations,
                messages = messages,
                artifacts = artifacts,
                mode = mode,
                statuses = statuses,
                dialogs = dialogs,
                commands = commands,
                draftState = draftState,
                scrollState = scrollState,
                linkHandlers = linkHandlers,
                attachmentActions = attachmentActions,
                backendControls = backendControls,
                selectedModelId = selectedModelId,
                enabledModels = enabledModels,
                quotas = quotas,
                quotaSummary = quotaSummary,
                isRefreshingModels = isRefreshingModels,
                isVisible = isVisible,
                isReadOnlyChat = isReadOnlyChat,
                isActivelyRunning = isActivelyRunning,
                onOpenAcpSessionSettings = ::openAcpSessionSettings,
                canOpenCodexSessionActions = canOpenCodexSessionActions,
                onNavigateToVideo = onNavigateToVideo,
                onOpenNativeReview = remember(reviewConversationId) { reviewConversationId?.let { { nativeReviewOpen = true } } },
                onOpenBackgroundTerminals = openBackgroundTerminals,
                cloudEnabled = cloudEnabled,
                cloudProjects = cloudProjects,
                usedProjects = usedProjects,
                messageCheckpoints = messageCheckpoints,
                composerWidthPx = composerWidthPx,
                onNavigateToIde = onNavigateToIde,
                onNavigateToTerminal = onNavigateToTerminal,
                onAskAgentToSchedule = {
                    if (teamDotController.openSchedulingRoom()) {
                        dialogs.settingsRequest = null
                        scope.launch {
                            if (drawerState.isOpen) drawerState.close()
                            teamDotPagerState.animateScrollToPage(1)
                        }
                    }
                },
            )

            acpSessionSettingsTarget?.takeIf { isVisible && !isReadOnlyChat }?.let { target ->
                AcpSessionSettingsPage(
                    viewModel = viewModel,
                    conversation = currentConv,
                    controls = backendControls,
                    target = target,
                    onBack = { acpSessionSettingsTarget = null }
                )
            }

            ChatScreenVoiceHost(
                voice, teamDotController, teamDotPagerState.currentPage == 1,
                currentConv?.agent ?: newChatAgent,
            ) {
                dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.VOICE)
            }
        }
        }
    }
} // End of fun ChatScreen
