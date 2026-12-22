package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.core.voice.VoiceSessionPhase
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.ChatDisplayPrefs
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.LocalChatDisplayMode
import ai.antigem.ui.components.LocalChatVisualStyle
import ai.antigem.ui.components.LocalFileLinkHandler
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyListState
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    onNavigateToIde: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    isVisible: Boolean = true,
    isTopBarVisible: Boolean = isVisible
) {
    val context = LocalContext.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val newChatAgent by viewModel.newChatAgent.collectAsStateWithLifecycle()
    val backendControls by viewModel.activeControls.collectAsStateWithLifecycle()
    val routedMessages by viewModel.messages.collectAsStateWithLifecycle()
    val acpHistoryMessages = remember(viewModel, currentConv, routedMessages) {
        viewModel.focusedAcpHistoryMessages(currentConv, routedMessages)
    }
    val canonicalMessages = acpHistoryMessages ?: routedMessages
    val artifacts by viewModel.artifacts.collectAsStateWithLifecycle()
    val attachments by viewModel.attachments.collectAsStateWithLifecycle()
    val providerSelectedModelId by viewModel.selectedModelId.collectAsStateWithLifecycle()
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val enabledModels by viewModel.enabledModels.collectAsStateWithLifecycle()
    val isRefreshingModels by viewModel.isRefreshingModels.collectAsStateWithLifecycle()
    val quotas by viewModel.quotas.collectAsStateWithLifecycle()
    val conversationError by viewModel.conversationError.collectAsStateWithLifecycle()
    val isActivelyRunning by viewModel.isCurrentChatActivelyRunning.collectAsStateWithLifecycle()
    val isBackgroundActive by viewModel.isCurrentChatBackgroundActive.collectAsStateWithLifecycle()
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsStateWithLifecycle(initialValue = false)
    val agyHubUrl by viewModel.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val showModelQuota by viewModel.authPreferences.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by viewModel.authPreferences.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val canInspectRawPayload = ai.antigem.data.preferences.AppBuildConfig.isDebug
    val defaultFoldMinimum by viewModel.authPreferences.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    remember(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
    val contextNavStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsStateWithLifecycle()
    val contextPosition by ai.antigem.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val capsuleLongPress by ai.antigem.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    val systemConnectionState by viewModel.systemConnectionState.collectAsStateWithLifecycle()
    val activeRunSnapshots by viewModel.activeRunStates.collectAsStateWithLifecycle()
    val activeRunState = focusedChatRunSnapshot(currentConv, activeRunSnapshots)
    val activeContextState by viewModel.activeContextState.collectAsStateWithLifecycle()
    val activeSessionUsage by viewModel.activeSessionUsage.collectAsStateWithLifecycle()
    val activeReportedUsage by viewModel.activeReportedUsage.collectAsStateWithLifecycle()
    val chatDisplayPolicy by viewModel.chatDisplayPolicy.collectAsStateWithLifecycle()
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsStateWithLifecycle()
    val cloudProjects by ai.antigem.data.agent.agy.AgyCloud.projects.collectAsStateWithLifecycle()
    val cloudEnabled by ai.antigem.data.agent.agy.AgyCloud.enabled.collectAsStateWithLifecycle()
    val usedProjects by IdeDaemonManager.projects.collectAsStateWithLifecycle()
    val paseoWorkspaces by viewModel.paseoBackend.workspaces.collectAsStateWithLifecycle()
    val paseoProviders by viewModel.paseoBackend.providers.collectAsStateWithLifecycle()
    val paseoConfig by viewModel.paseoBackend.connectionConfig.collectAsStateWithLifecycle()
    val paseoConnected by viewModel.paseoBackend.connected.collectAsStateWithLifecycle()
    val chatVisualStyle by ChatDisplayPrefs.visualStyle.collectAsStateWithLifecycle()
    val activeSideQuestion by viewModel.agyBackend.activeSideQuestion.collectAsStateWithLifecycle()

    val mode = ChatAgentMode(currentConv, newChatAgent)
    val listedConversationId = remember(conversations, currentConv?.id) {
        currentConv?.id?.takeIf { id -> conversations.any { it.id == id } }
    }
    val isReadOnlyChat = currentConv?.readOnly == true
    val selectedModelId = if (mode.isPaseo) {
        if (currentConv?.id?.startsWith("paseo-draft:") == true) currentConv?.modelId.orEmpty()
        else viewModel.paseoBackend.sessionControls.collectAsStateWithLifecycle().value[currentConv?.id]?.model.orEmpty()
    } else providerSelectedModelId
    val quotaSummary = if (mode.isAgy) viewModel.quotaSummary.collectAsStateWithLifecycle().value else null
    val preferredModelName = if (mode.isAgy) viewModel.preferredModelName.collectAsStateWithLifecycle().value else viewModel.preferredModelName.value
    val showTopContext = showContextUsage &&
        contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE &&
        contextNavStyle.usesBottomWorkspace

    val dialogs = rememberChatScreenDialogState(
        currentConv = currentConv, newChatAgent = newChatAgent, findConversation = viewModel::conversationFor,
    )
    var isInitialGracePeriod by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { delay(3500); isInitialGracePeriod = false }

    var paseoTurnBehavior by remember(currentConv?.id) { mutableStateOf("steer") }
    LaunchedEffect(dialogs.showSessionStats, currentConv?.id) {
        if (dialogs.showSessionStats && currentConv?.agent == AgentKind.CLAUDE &&
            currentConv?.paseo != true && currentConv?.acpProvider == null) {
            viewModel.claudeBackend.refreshContextUsage()
        }
    }
    var dockedQuestionId by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var showModelPopover by remember(currentConv?.id) { mutableStateOf(false) }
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
            dialogs.settingsRequest = ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS)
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

    val paseoSubmissions = if (mode.isPaseo) {
        val submissions by viewModel.paseoBackend.submissions.collectAsStateWithLifecycle()
        val id = currentConv?.id
        remember(submissions, id) {
            submissions.filterValues { it.conversationId == id || (id != null && it.draftId == id) }
        }
    } else emptyMap()
    val deliveryBackend = currentConv?.takeUnless { isReadOnlyChat }?.let(viewModel.backendRegistry::messageDeliveryBackend)
    val localDelivery = rememberLocalDeliveryMessages(deliveryBackend, currentConv?.id)
    val sendActions = rememberMessageSendActions(deliveryBackend, currentConv?.id)
    val hasPaseoSubmissions = paseoSubmissions.isNotEmpty()
    val paseoNativeMessageIds = remember(canonicalMessages, hasPaseoSubmissions) {
        if (hasPaseoSubmissions) canonicalMessages.mapTo(HashSet()) { it.id } else emptySet()
    }
    val messages = remember(canonicalMessages, paseoSubmissions, localDelivery, currentConv?.id) {
        if (paseoSubmissions.isEmpty()) mergeLocalDeliveryMessages(canonicalMessages, localDelivery) else {
            val echoedIds = canonicalMessages.mapNotNullTo(HashSet()) { it.renderClientId }
            val userTexts = if (paseoSubmissions.values.any { it.initial })
                canonicalMessages.filter { it.role == MessageRole.USER }.mapTo(HashSet()) { it.content }
            else emptySet()
            canonicalMessages + paseoSubmissions.values
                .filter { it.id !in paseoNativeMessageIds && it.id !in echoedIds && (!it.initial || it.text !in userTexts) }
                .map { pending ->
                    ChatMessage(
                        id = pending.id, conversationId = currentConv?.id ?: pending.conversationId,
                        role = MessageRole.USER, content = pending.text,
                        createdAt = pending.createdAt, attachments = pending.attachments,
                        renderClientId = pending.id
                    )
                }
        }
    }
    val paseoPermission = if (mode.isPaseo) {
        key(currentConv?.id) {
            val id = currentConv?.id
            val focused = remember(viewModel, id) {
                viewModel.paseoBackend.permissions.map { permissions ->
                    permissions.values.firstOrNull { it.agentId == id }
                }.distinctUntilChanged()
            }
            focused.collectAsStateWithLifecycle(initialValue = null).value
        }
    } else null
    val paseoSelection = paseoConfig.selection
    val paseoChatUsage = if (mode.isPaseo) {
        val focusedUsage by viewModel.focusedPaseoUsage.collectAsStateWithLifecycle()
        focusedUsage?.takeIf { it.first == currentConv?.id }?.second
    } else null
    val paseoQuotaAgent = currentConv?.id?.takeIf { mode.isPaseo && !it.startsWith("paseo-draft:") }
    var paseoQuota by remember(paseoQuotaAgent, paseoConnected, selectedModelId) {
        mutableStateOf<ai.antigem.domain.model.ModelQuota?>(null)
    }
    LaunchedEffect(paseoQuotaAgent, paseoConnected, selectedModelId, isActivelyRunning) {
        val id = paseoQuotaAgent
        if (id != null && paseoConnected && !isActivelyRunning) {
            try {
                paseoQuota = viewModel.paseoBackend.loadChatQuota(id, selectedModelId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (cancelled is kotlinx.coroutines.TimeoutCancellationException) paseoQuota = null else throw cancelled
            } catch (_: Exception) {
                paseoQuota = null
            }
        }
    }

    val draftState = rememberChatDraftState(viewModel, currentConv?.id)
    val composerQuote = rememberChatQuoteInsertion(draftState, currentConv?.id, isReadOnlyChat)
    ReceiveDiffReviewDraft(viewModel, currentConv?.id, isReadOnlyChat, draftState)
    val attachmentActions = rememberChatAttachmentActions(viewModel)
    val effectiveSlashCommands = rememberChatSlashCommands(
        mode, currentConv, backendControls, listedConversationId, agyHubUrl,
        systemConnectionState.isHubOnline, paseoConnected, viewModel,
    )

    val claudeModelInfos = if (mode.isClaude) viewModel.claudeBackend.modelInfos.collectAsStateWithLifecycle().value else emptyList()
    val modelNameOf: (String) -> String = remember(mode.isClaude, claudeModelInfos, availableModels) {
        val names = mutableMapOf<String, String>()
        if (mode.isClaude) {
            claudeModelInfos.filter { it.value != "default" }.forEach { m -> m.resolvedModel?.let { names.putIfAbsent(it, m.displayName) } }
            claudeModelInfos.forEach { m -> names.putIfAbsent(m.value, m.displayName) }
        } else {
            availableModels.forEach { m -> names.putIfAbsent(m.id, m.displayName); names.putIfAbsent(m.key, m.displayName) }
        }
        { id -> if (mode.isClaude) names[id]?.takeIf { it.isNotBlank() } ?: id.removePrefix("claude-") else names[id] ?: id }
    }
    val convKey = currentConv?.id ?: "empty"
    val firstPromptHandoff = currentConv?.firstPromptHandoff
    val shouldFoldTools = chatDisplayPolicy.mode != ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val foldMinimum = if (defaultFoldMinimum <= 0) 0 else defaultFoldMinimum
    var expandedToolRuns by remember(convKey) { mutableStateOf(emptySet<String>()) }
    val feedItems by rememberChatFeedItems(
        convKey, FeedInput(messages, selectedModelId, modelNameOf, chatDisplayPolicy, foldMinimum,
            planInComposer = currentConv != null && !isReadOnlyChat, firstPromptHandoff = firstPromptHandoff)
    )
    val scrollState = rememberChatListScrollState(convKey, feedItems, firstPromptHandoff?.draftId ?: convKey)
    val workingSnapshot = if (isReadOnlyChat) null else chatTailWorkingSnapshot(
        messages = messages,
        run = activeRunState.takeIf { it.conversationId == currentConv?.id }
            ?: ai.antigem.domain.model.AgentRunSnapshot.IDLE,
        isActivelyRunning = isActivelyRunning,
        feedItems = feedItems,
        handoff = firstPromptHandoff,
        pendingNativeInteraction = (mode.isClaude && statuses.claudePending.isNotEmpty()) ||
            (mode.isOpenCode && statuses.openCodePending.isNotEmpty()) ||
            (mode.isCodex && statuses.codexPending.isNotEmpty()) ||
            (mode.isDsh && (statuses.dshPendingApprovals.isNotEmpty() || statuses.dshPendingQuestions.isNotEmpty())) ||
            (mode.isPaseo && paseoPermission != null),
    )
    val currentModel = chatDisplayModel(
        mode, currentConv, paseoSelection, paseoProviders, selectedModelId,
        availableModels, enabledModels, preferredModelName, isRefreshingModels,
        statuses.claudeModelsFailed, statuses.openCodeModelsFailed, statuses.codexModelsFailed,
        statuses.dshModelsFailed,
        codexModelScope = if (mode.isCodex) {
            if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl
            else currentConv?.id?.let(viewModel.codexBackend::nativeRuntimeId) ?: statuses.runtimeSelection.id
        } else null,
    )
    val agyAcpQuota = observeAgyAcpQuotaPresentation(
        viewModel, currentConv, backendControls, mode.isAcp && isVisible && showModelQuota,
    )
    val currentQuota = when {
        mode.isAcp -> agyAcpQuota?.ring
        mode.isPaseo -> paseoQuota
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
        isAtBottom = scrollState.isAtBottom,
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

    val paseoDraft = currentConv?.id?.startsWith("paseo-draft:") == true
    val boundPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == currentConv?.paseoWorkspaceId }
    val conversationDirectory = currentConv?.workspaceUri.orEmpty().removePrefix("file://")
    val usesAppProject = paseoDraft && paseoConfig.mode == PaseoConnectionMode.AUTO
    val defaultPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == paseoSelection.workspaceId }
    val reviewConversationId = listedConversationId?.takeIf {
        mode.isAgy && !isReadOnlyChat && currentConv?.isCloud != true && systemConnectionState.isHubOnline
    }
    var nativeReviewOpen by remember(reviewConversationId, agyHubUrl) { mutableStateOf(false) }
    var nativeTerminalsOpen by remember(reviewConversationId, agyHubUrl) { mutableStateOf(false) }
    val canOpenCodexSessionActions = !isReadOnlyChat && mode.isCodex &&
        currentConv?.sessionId?.isNotBlank() == true && currentConv?.isCloud != true
    val openAgyBackgroundTerminals: (() -> Unit)? = reviewConversationId?.let { { nativeTerminalsOpen = true } }
    val openBackgroundTerminals: (() -> Unit)? = if (canOpenCodexSessionActions) {
        { commands.handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.BACKGROUND_TERMINALS) }
    } else openAgyBackgroundTerminals

    val teamDotPagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
    val teamDotController = ai.antigem.ui.team.rememberTeamDotController(
        viewModel = viewModel,
    )
    val teamDotState by teamDotController.uiState.collectAsStateWithLifecycle()
    val dotVoiceBridge = remember(teamDotController) {
        DotVoiceBridge(
            canSend = teamDotController::canDispatchVoiceTurn,
            dispatchTurn = teamDotController::dispatchVoiceTurn,
            interruptTurn = teamDotController::interruptVoiceTurn,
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
            onCascadedCallEnded = teamDotController::recordCallSummary,
            dotVoiceBridge = dotVoiceBridge,
        )
    }
    BackHandler(
        enabled = isVisible && teamDotPagerState.currentPage == 1 &&
            dialogs.settingsRequest == null && !dialogs.showArtifactsDrawer &&
            voice.session.phase == VoiceSessionPhase.IDLE
    ) {
        scope.launch { teamDotPagerState.animateScrollToPage(0) }
    }
    val timelineUiState = ChatTimelineUiState(
        currentConv = currentConv,
        isExistingConversation = listedConversationId != null && currentConv?.title != "New Chat",
        messages = messages,
        canonicalMessageIds = paseoNativeMessageIds,
        hasLocalAcpHistoryMessages = acpHistoryMessages?.isNotEmpty() == true,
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
            backendControls?.connection == ai.antigem.data.agent.AgentConnection.CONNECTING,
        engineStatus = statuses.engineStatus(mode),
        paseoSubmissions = paseoSubmissions,
        effectiveSlashCommands = effectiveSlashCommands,
        slashTrigger = draftState.slashTrigger,
        mentionTrigger = draftState.mentionTrigger,
        isAtBottom = scrollState.isAtBottom,
        shouldAutoScroll = scrollState.shouldAutoScroll,
        isUserDragging = scrollState.isUserDragging,
        showScrollButton = scrollState.showScrollButton,
        workingSnapshot = workingSnapshot,
        dockedQuestionId = dockedQuestionId,
        showToolResults = chatDisplayPolicy.showToolResults,
        backgroundTaskCount = activeRunState.takeIf { it.conversationId == currentConv?.id }?.backgroundTaskCount,
        backgroundTaskSummary = activeRunState.takeIf { it.conversationId == currentConv?.id }?.backgroundTaskSummary,
        speakingMessageId = voice.speakingId
    )
    val latestCurrentConvId by rememberUpdatedState(currentConv?.id)
    val latestIsAcp by rememberUpdatedState(mode.isAcp)
    val latestIsCodex by rememberUpdatedState(mode.isCodex)
    val latestIsReadOnlyChat by rememberUpdatedState(isReadOnlyChat)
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
            onOpenAgyNativeChild = { childId ->
                if (latestIsAcp && !latestIsReadOnlyChat) {
                    dialogs.nativeLiveChildId = childId
                    dialogs.nativeChildrenConversation = latestCurrentConvId
                }
            },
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
        draftAgent = newChatAgent,
        routedControls = backendControls,
        messages = messages,
        attachments = attachments,
        cloudProjects = cloudProjects,
        claudePending = statuses.claudePending,
        openCodePending = statuses.openCodePending,
        codexPending = statuses.codexPending,
        claudeStartup = statuses.claudeStartup,
        claudeChatState = statuses.claudeChatState,
        claudeState = statuses.claudeState,
        openCodeState = statuses.openCodeChatState,
        codexState = statuses.codexEffectiveState,
        paseoConnected = paseoConnected,
        paseoPermission = paseoPermission,
        paseoProviders = paseoProviders,
        paseoSelection = paseoSelection,
        paseoChatUsage = paseoChatUsage,
        paseoTurnBehavior = paseoTurnBehavior,
        shouldFoldTools = shouldFoldTools,
        activeConversationKey = draftState.activeConversationKey,
        selectedModelId = selectedModelId,
        currentModel = currentModel,
        currentQuota = currentQuota,
        enabledModels = enabledModels,
        navStyle = contextNavStyle,
        systemConnectionState = systemConnectionState,
        isAgyChat = mode.isAgy,
        isClaudeChat = mode.isClaude,
        isOpenCodeChat = mode.isOpenCode,
        isCodexChat = mode.isCodex,
        isDshChat = mode.isDsh,
        setupEntry = statuses.ownerSetup ?: statuses.engineStatus(mode)?.takeIf { it.requiresSetup },
        dshConnected = statuses.dshConnected,
        dshRuntimeStatus = statuses.dshRuntimeStatus,
        dshAccountState = statuses.dshAccountState,
        dshPendingApprovals = statuses.dshPendingApprovals,
        dshPendingQuestions = statuses.dshPendingQuestions,
        isPaseoChat = mode.isPaseo,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isBackgroundActive = isBackgroundActive,
        serverRestarting = statuses.currentRestarting,
        agyNotInstalled = statuses.agyNotInstalled && mode.isAgy,
        activeRunState = activeRunState,
        activeContextState = activeContextState,
        isAttachmentMenuOpen = dialogs.showAttachmentSelector,
        attachmentMenuTrigger = dialogs.attachmentMenuTrigger,
        isModelPopoverOpen = showModelPopover,
        showModelQuota = showModelQuota,
        showContextUsage = showContextUsage && !showTopContext,
        contextAtComposerTop = contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_TOP,
        isDictating = voice.dictating
    )
    val retainBackgroundTurn = rememberChatBackgroundMenuAction(
        viewModel, currentConv, selectedModelId,
        visible = isVisible && !isReadOnlyChat && dialogs.settingsRequest == null && drawerState.isClosed,
        menuOpen = showModelPopover,
    )
    fun openAcpSessionSettings(target: AcpSessionSettingsTarget) {
        val chat = viewModel.currentConversation.value ?: return
        if (!isVisible || isReadOnlyChat || chat.id != target.conversationId || chat.acpProvider != target.providerId) return
        if (resolveAcpSessionSettingsTarget(chat, viewModel.acpBackend.controls(chat.id)) == target) {
            acpSessionSettingsTarget = target
        }
    }
    val latestCurrentConv by rememberUpdatedState(currentConv)
    val latestChatDisplayPolicy by rememberUpdatedState(chatDisplayPolicy)
    val latestOpenAcpSessionSettings by rememberUpdatedState(::openAcpSessionSettings)
    val composerCallbacks = remember(
        statuses.openClaudeSetup,
        commands.handleClaudeCommand,
        commands.handleCodexCommand,
        statuses.openClaudeChatLogin,
        dialogs,
        viewModel,
        retainBackgroundTurn,
        scrollState.onUserSentMessage,
        onNavigateToTerminal,
        voice.voiceEnabled,
        voice.toggleDictation,
        voice.startSession,
        composerQuote.update,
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
            onSetModelPopoverOpen = { showModelPopover = it },
            onRetainBackgroundTurn = retainBackgroundTurn,
            onOpenAcpSessionSettings = { target -> latestOpenAcpSessionSettings(target) },
            onOpenAcpSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGENTS) },
            onOpenAttachmentSelector = {
                showModelPopover = false
                dialogs.showAttachmentSelector = !dialogs.showAttachmentSelector
            },
            onOpenStopConfirm = { dialogs.showStopConfirmDialog = true },
            onSetPaseoDelegateParent = { dialogs.paseoDelegateParent = it },
            onSetPaseoFoldOverride = { fold ->
                viewModel.updateChatDisplayPolicy(latestChatDisplayPolicy.copy(mode = if (fold == false)
                    ai.antigem.domain.model.ChatDisplayMode.DETAILED else ai.antigem.domain.model.ChatDisplayMode.STANDARD))
                expandedToolRuns = emptySet()
            },
            onSetPaseoTurnBehavior = { paseoTurnBehavior = it },
            onSetExpandedToolRuns = { expandedToolRuns = it },
            onUserSentMessage = scrollState.onUserSentMessage,
            onOpenChatTelemetry = {
                dialogs.telemetryFocusMessage = null
                dialogs.showSessionStats = true
            },
            onOpenTerminal = onNavigateToTerminal,
            onOpenCodexGoal = { dialogs.showCodexGoal = true },
            onToggleDictation = if (voice.voiceEnabled) voice.toggleDictation else null,
            onStartVoiceMode = if (voice.voiceEnabled) voice.startSession else null,
            onUpdateSwipeQuote = composerQuote.update,
        )
    }

    val agentStepPending = !statuses.hasChosenAgents && (isLocalToolsInstalled || AuthPreferences.currentRemoteMode)

    CompositionLocalProvider(
        LocalChatVisualStyle provides chatVisualStyle,
        LocalChatDisplayMode provides chatDisplayPolicy.mode,
        ai.antigem.ui.components.LocalMessageSendActions provides sendActions,
        LocalFileLinkHandler provides linkHandlers.fileLinkHandler,
        androidx.compose.ui.platform.LocalUriHandler provides linkHandlers.safeUriHandler
    ) {
        if (nativeReviewOpen && reviewConversationId != null) {
            AgyHubReviewDialog(reviewConversationId) { nativeReviewOpen = false }
        }
        if (nativeTerminalsOpen && reviewConversationId != null) {
            AgyHubTerminalsSheet(reviewConversationId) { nativeTerminalsOpen = false }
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
                        onOpenPaseoSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.PASEO) },
                        onOpenAccounts = { dialogs.showAccountsDialog = true },
                        onOpenProjects = { dialogs.showProjectPickerDialog = true },
                        onOpenProjectInstructions = { dialogs.projectContextWorkspace = it },
                        onNavigateToTerminal = onNavigateToTerminal,
                        onNavigateToFiles = onNavigateToFiles,
                        isAtBottom = scrollState.isAtBottom,
                        onClearConversationBackStack = { conversationBackStack.clear() },
                        onRemoveConversationFromBackStack = { id -> conversationBackStack.removeAll { it.equals(id, ignoreCase = true) } },
                        isVisible = isVisible,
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
                ChatPaseoDialogsHost(
                    paseoBackend = viewModel.paseoBackend,
                    currentConv = currentConv,
                    isPaseoChat = mode.isPaseo,
                    paseoDraft = paseoDraft,
                    boundPaseoWorkspace = boundPaseoWorkspace,
                    conversationDirectory = conversationDirectory,
                    showWorkspaceDialog = dialogs.showPaseoWorkspaceDialog,
                    onDismissWorkspaceDialog = { dialogs.showPaseoWorkspaceDialog = false },
                    delegateParentId = dialogs.paseoDelegateParent,
                    onDismissDelegateDialog = { dialogs.paseoDelegateParent = null }
                )
                PendingAgyLoginDialogsHost(
                    agyBackend = viewModel.agyBackend,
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
                    paseoDraft = paseoDraft,
                    boundPaseoWorkspace = boundPaseoWorkspace,
                    defaultPaseoWorkspace = defaultPaseoWorkspace,
                    conversationDirectory = conversationDirectory,
                    usesAppProject = usesAppProject,
                    cloudEnabled = cloudEnabled,
                    cloudProjects = cloudProjects,
                    usedProjects = usedProjects,
                    systemConnectionState = systemConnectionState,
                    conversationError = conversationError,
                    isLocalToolsInstalled = isLocalToolsInstalled,
                    isReadOnlyChat = isReadOnlyChat,
                    isActivelyRunning = isActivelyRunning,
                    isVisible = isVisible,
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
                    onOpenMcp = when {
                        isReadOnlyChat || mode.isPaseo -> null
                        mode.isClaude -> { { commands.handleClaudeCommand(ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp) } }
                        mode.isCodex -> { { commands.handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MCP) } }
                        mode.isOpenCode -> { {
                            dialogs.settingsRequest = ChatSettingsRequest(
                                openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.MCP,
                                openCodeMcpConversation = currentConv
                            )
                        } }
                        mode.isDsh -> { {
                            dialogs.settingsRequest = ChatSettingsRequest(
                                dshPage = ai.antigem.ui.dsh.DshSettingsPage.MCP
                            )
                        } }
                        mode.isAgy || (statuses.isAgyAcpChat && !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) -> { {
                            commands.openAgyConfig(statuses.isAgyAcpChat, ai.antigem.ui.settings.SettingsSection.MCP)
                        } }
                        else -> null
                    },
                    conversationBackStack = conversationBackStack,
                    canNavigateBackConversation = canNavigateBackConversation,
                    navigateBackConversation = navigateBackConversation,
                    composerWidthPx = composerWidthPx,
                    onComposerWidthChanged = { composerWidthPx = it },
                    onDockedQuestionChanged = { dockedQuestionId = it },
                )
                        }
                    } else {
                        ai.antigem.ui.team.TeamDotScreen(
                            controller = teamDotController,
                            onBackToChat = { scope.launch { teamDotPagerState.animateScrollToPage(0) } },
                            onStartVoiceCall = if (voice.voiceEnabled && voice.session.phase == VoiceSessionPhase.IDLE) {
                                {
                                    if (teamDotController.prepareVoiceCall() != null) {
                                        voice.startCascadedSession?.invoke()
                                    }
                                }
                            } else null,
                        )
                    }
                }
            }

            ChatBtwSideQuestionCard(
                sideQuestion = activeSideQuestion,
                visible = teamDotPagerState.currentPage == 0 &&
                    activeSideQuestion?.parentConversationId == currentConv?.id &&
                    isVisible && dialogs.settingsRequest == null &&
                    !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open,
                onDismiss = viewModel.agyBackend::dismissSideQuestion,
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
                agyAcpQuotaGroupPicker = agyAcpQuota?.groupPicker,
                isRefreshingModels = isRefreshingModels,
                isVisible = isVisible,
                isReadOnlyChat = isReadOnlyChat,
                isActivelyRunning = isActivelyRunning,
                paseoConnected = paseoConnected,
                onOpenAcpSessionSettings = ::openAcpSessionSettings,
                canOpenCodexSessionActions = canOpenCodexSessionActions,
                onOpenNativeReview = remember(reviewConversationId) { reviewConversationId?.let { { nativeReviewOpen = true } } },
                onOpenBackgroundTerminals = openBackgroundTerminals,
                cloudEnabled = cloudEnabled,
                cloudProjects = cloudProjects,
                usedProjects = usedProjects,
                messageCheckpoints = messageCheckpoints,
                composerWidthPx = composerWidthPx,
                agentStepPending = agentStepPending,
                onNavigateToIde = onNavigateToIde,
                onNavigateToTerminal = onNavigateToTerminal,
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

            ChatVoiceOverlayHost(
                visible = voice.session.phase != VoiceSessionPhase.IDLE && !voice.minimized,
                state = voice.session,
                onToggleMute = voice.controller::toggleMute,
                onInterrupt = voice.controller::interrupt,
                onSubmit = voice.controller::submitTranscript,
                onEnd = voice.controller::stop,
                onRetry = voice.startSession,
                activeVoiceName = voice.activeVoiceName,
                availableVoices = voice.availableVoices,
                captionsVisible = voice.captionsVisible,
                onSelectVoice = voice.selectVoice,
                onToggleCaptions = voice.toggleCaptions,
                onToggleDiscussOnly = voice.toggleDiscussOnly,
                onMinimize = { voice.setMinimized(true) },
                onOpenVoiceSettings = {
                    dialogs.settingsRequest = ChatSettingsRequest(
                        section = ai.antigem.ui.settings.SettingsSection.VOICE
                    )
                },
                activeAgent = if (teamDotPagerState.currentPage == 1) {
                    teamDotState.coordinatorAgent
                } else {
                    currentConv?.agent ?: newChatAgent
                },
                callTitle = if (teamDotPagerState.currentPage == 1) {
                    teamDotState.coordinatorDisplayName.ifBlank { "Dot" }
                } else {
                    null
                },
                onSendTextInCall = voice.controller::submitTextTurn
            )

            VoiceModelSetupGuideDialog(
                visible = voice.needsVoiceModelSetup,
                onOpenVoiceSettings = {
                    voice.dismissVoiceModelGuide()
                    dialogs.settingsRequest = ChatSettingsRequest(
                        section = ai.antigem.ui.settings.SettingsSection.VOICE
                    )
                },
                onDismiss = voice.dismissVoiceModelGuide
            )

            if (voice.session.phase != VoiceSessionPhase.IDLE && voice.minimized) {
                MinimizedVoiceBar(
                    state = voice.session,
                    activeVoiceName = voice.activeVoiceName,
                    onExpand = { voice.setMinimized(false) },
                    onToggleMute = voice.controller::toggleMute,
                    onEnd = voice.controller::stop,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 56.dp, start = 16.dp, end = 16.dp)
                        .zIndex(29f)
                )
            }
        }
    }
} // End of fun ChatScreen

// Ignore unavailable history entries while preserving the empty-history loading fallback.
internal fun conversationBackTargetIndex(
    stack: List<String>,
    conversations: List<ai.antigem.domain.model.Conversation>,
): Int = if (conversations.isEmpty()) {
    stack.lastIndex
} else {
    stack.indexOfLast { id -> conversations.any { it.id.equals(id, ignoreCase = true) } }
}

internal fun popConversationBackStack(
    stack: MutableList<String>,
    conversations: List<ai.antigem.domain.model.Conversation>,
): String? {
    val index = conversationBackTargetIndex(stack, conversations)
    val target = stack.getOrNull(index)
    while (stack.size > index.coerceAtLeast(0)) stack.removeAt(stack.lastIndex)
    return target
}

internal fun saveVisibleConversationScroll(
    id: String?,
    hasFeedItems: Boolean,
    listState: LazyListState,
    isAtBottom: Boolean,
) {
    if (id.isNullOrBlank() || !hasFeedItems) return
    ConversationScrollCache.save(id, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
}

enum class MessageActionType { EDIT, RETRY }
data class PendingMessageAction(val type: MessageActionType, val message: ChatMessage)

/** A `/command` being typed (no space after it yet): where its `/` is, the text after it, and whether only blanks precede it. */
internal data class SlashTrigger(val index: Int, val query: String, val nothingBefore: Boolean)

internal fun findSlashTrigger(text: CharSequence): SlashTrigger? {
    val index = text.lastIndexOf('/')
    val isCommand = index == 0 || (index > 0 && text[index - 1].isWhitespace())
    return if (isCommand && !text.subSequence(index, text.length).contains(' ')) {
        SlashTrigger(index, text.subSequence(index + 1, text.length).toString(), text.subSequence(0, index).isBlank())
    } else null
}

/** An `@file` mention being typed (no space after it yet): where its `@` is and the text after it. */
internal data class MentionTrigger(val index: Int, val query: String)
