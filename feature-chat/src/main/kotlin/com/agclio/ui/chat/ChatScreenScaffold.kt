package com.agclio.ui.chat

import com.agclio.data.agent.codex.readSessionMcpStatus
import com.agclio.data.daemon.ProjectItem
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.TeamControlNode
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.agclio.data.preferences.ChatDisplayPrefs
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.StructuredBlock
import com.agclio.data.session.toProviderId
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import com.agclio.ui.designsystem.DsEdge
import com.agclio.ui.designsystem.DS_CHAT_TOP_EDGE_SOLID_FRACTION
import com.agclio.ui.designsystem.dsHeldImePadding
import com.agclio.ui.designsystem.dsHeldImeInsets
import com.agclio.ui.designsystem.LocalMaterialPageActive
import com.agclio.ui.designsystem.dsEdgeMaterial
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import com.agclio.ui.designsystem.dsMaterialSource
import com.agclio.ui.designsystem.dsScreenCanvasBackground
import com.agclio.core.resources.R
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsOverlayVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.zIndex
import kotlin.math.abs

private data class ChatTeamExecutionProjection(
    val parent: TeamControlNode? = null,
    val children: List<TeamControlNode> = emptyList(),
    val rows: List<StructuredBlock.SubagentActivity> = emptyList(),
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChatScreenScaffold(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
    canonicalMessages: List<ChatMessage>,
    hasFeedItems: Boolean,
    mode: ChatAgentMode,
    statuses: ChatAgentStatuses,
    dialogs: ChatScreenDialogState,
    scrollState: ChatListScrollState,
    draftState: ChatDraftState,
    linkHandlers: ChatLinkHandlers,
    timelineUiState: ChatTimelineUiState,
    timelineCallbacks: ChatTimelineCallbacks,
    composerUiState: ChatComposerUiState,
    composerCallbacks: ChatComposerCallbacks,
    cloudEnabled: Boolean,
    cloudProjects: List<com.agclio.data.session.AgyCloudProjectV2>,
    usedProjects: List<ProjectItem>,
    systemConnectionState: com.agclio.data.remote.SystemConnectionState,
    conversationError: String?,
    isLocalToolsInstalled: Boolean,
    isReadOnlyChat: Boolean,
    isActivelyRunning: Boolean,
    isVisible: Boolean,
    isBrowserSurfaceVisible: Boolean,
    isTopBarVisible: Boolean,
    contextNavStyle: com.agclio.data.preferences.ChatNavStyle,
    showTopContext: Boolean,
    capsuleLongPress: com.agclio.data.preferences.CapsuleLongPressAction,
    activeContextState: ContextWindowState,
    activeSessionUsage: SessionUsageSummary,
    activeReportedUsage: com.agclio.domain.model.ReportedTokenUsage?,
    newChatAgent: AgentKind,
    onOpenNativeReview: (() -> Unit)?,
    onOpenNativeTerminals: (() -> Unit)?,
    onOpenMcp: (() -> Unit)? = null,
    conversationBackStack: MutableList<String>,
    canNavigateBackConversation: Boolean,
    navigateBackConversation: () -> Unit,
    composerWidthPx: Int,
    onComposerWidthChanged: (Int) -> Unit,
    onDockedQuestionChanged: (String?) -> Unit,
    onOpenTeamDot: (() -> Unit)? = null,
    teamDotActiveCount: Int = 0,
) {
    val density = LocalDensity.current
    val drawerFullyOpen by remember(drawerState) {
        derivedStateOf { drawerState.currentValue == DrawerValue.Open && !drawerState.isAnimationRunning }
    }
    val petEnabled by ChatDisplayPrefs.chatPet.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    remember(context) { com.agclio.data.preferences.ChatNavStylePrefs.ensureInit(context) }
    val workspaceLayoutMode by com.agclio.data.preferences.ChatNavStylePrefs.workspaceLayoutMode.collectAsStateWithLifecycle()
    val showProjectCapsule = !isReadOnlyChat
    val isTopWorkspaceCard = workspaceLayoutMode == com.agclio.data.preferences.ChatWorkspaceLayoutMode.TOP_WORKSPACE_WITH_COMPOSER_CARD && !isReadOnlyChat
    val liveRunSnapshot = composerUiState.activeRunState.takeIf { !isReadOnlyChat && it.conversationId == currentConv?.id }
    val observedRustChrome by viewModel.focusedChatChrome.collectAsStateWithLifecycle()
    val focusedRustChrome = observedRustChrome.forSession(viewModel.chatSessionKeyFor(currentConv))
    val legacyTaskMessages = if (focusedRustChrome.hasCanonicalPlan && focusedRustChrome.hasCanonicalSubagents) emptyList() else messages
    val chromeDerived by produceState(
        initialValue = Pair<com.agclio.domain.model.StructuredBlock.PlanProgress?, List<com.agclio.domain.model.StructuredBlock.SubagentActivity>>(
            null,
            emptyList(),
        ),
        currentConv?.id,
        legacyTaskMessages,
        conversations,
        liveRunSnapshot,
        focusedRustChrome.hasCanonicalPlan,
        focusedRustChrome.canonicalPlan,
        focusedRustChrome.canonicalSubagents,
        focusedRustChrome.hasCanonicalSubagents,
        focusedRustChrome.canonicalSubagentIds,
        isReadOnlyChat,
    ) {
        if (isReadOnlyChat) {
            value = null to emptyList()
            return@produceState
        }
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val taskMessages = if (legacyTaskMessages.isEmpty()) emptyList() else chatChromeTaskMessages(currentConv?.id, legacyTaskMessages)
            val projectedPlan = if (focusedRustChrome.hasCanonicalPlan) focusedRustChrome.canonicalPlan
                else legacyActiveSessionPlan(taskMessages)
            val plan = mergeRunSnapshotPlan(projectedPlan, liveRunSnapshot)
            // Token updates do not change which child conversations belong to this chat.
            val hubChildren = hubSubagentConversations(currentConv?.id, conversations)
            val subagents = if (focusedRustChrome.hasCanonicalSubagents) {
                // Do not let host conversation records override the real native rows.
                // Independently running Hub children are a separate host-owned source.
                val canonical = focusedRustChrome.canonicalSubagents
                val nativeIds = focusedRustChrome.canonicalSubagentIds
                mergeHubSubagentConversations(canonical, hubChildren.filterNot { it.id in nativeIds })
            } else {
                val projected = legacyActiveSessionSubagents(taskMessages)
                val withHub = mergeHubSubagentConversations(projected, hubChildren)
                val withCanonical = mergeCanonicalSubagents(withHub, focusedRustChrome.canonicalSubagents)
                mergeRunSnapshotSubagents(withCanonical, liveRunSnapshot)
            }
            plan to subagents
        }
    }
    val latestPlan = chromeDerived.first
    // Team facts share the existing composer status entry with native subagents.
    val teamRuntimeId = currentConv?.let { viewModel.workspaceRuntimeId(it) }
    val teamExecutionFlow = remember(
        viewModel.teamRuntime,
        currentConv?.id,
        currentConv?.isCloud,
        currentConv?.agent,
        currentConv?.acpProvider,
        teamRuntimeId,
        isReadOnlyChat,
        context,
    ) {
        val conv = currentConv
        if (conv == null || conv.isCloud || isReadOnlyChat || teamRuntimeId == null) {
            kotlinx.coroutines.flow.flowOf(ChatTeamExecutionProjection())
        } else {
            val providerWire = conv.toProviderId().wire
            viewModel.teamRuntime.graphSnapshot.map { graph ->
                if (graph == null) return@map ChatTeamExecutionProjection()
                val parent = graph.nodes.filter { row ->
                    row.nativeOwner?.let { owner ->
                        owner.conversationId == conv.id &&
                            owner.provider == providerWire &&
                            owner.runtimeId == teamRuntimeId
                    } == true
                }?.maxByOrNull { it.updatedAtMs }
                if (parent == null) {
                    ChatTeamExecutionProjection()
                } else {
                    val children = graph.childExecutionNodes(parent)
                    val callerIds = children.mapTo(hashSetOf()) { it.sessionId }.apply { add(parent.sessionId) }
                    ChatTeamExecutionProjection(
                        parent = parent,
                        children = children,
                        rows = projectTeamExecutionRows(
                            children,
                            graph.attempts.filter {
                                it.rootSessionId == parent.rootSessionId &&
                                    it.bindingEpoch == parent.bindingEpoch &&
                                    it.parentSessionId in callerIds
                            },
                            graph.mailbox,
                            context::getString,
                        ),
                    )
                }
            }.distinctUntilChanged()
        }
    }
    // Retain the exact native nodes alongside their rendered rows; a room change
    // must not temporarily expose the previous conversation's action handles.
    val teamExecution by key(teamExecutionFlow) {
        teamExecutionFlow.collectAsStateWithLifecycle(initialValue = ChatTeamExecutionProjection())
    }
    val teamRows = teamExecution.rows
    val activeSubagents = remember(chromeDerived.second, teamRows, currentConv?.agent, currentConv?.acpProvider) {
        val teamChildIds = teamRows.mapNotNull { it.childConversationId }.toSet()
        chromeDerived.second.filterNot { it.childConversationId in teamChildIds }
            .map { if (currentConv?.agent != com.agclio.domain.model.AgentKind.CLAUDE || currentConv?.acpProvider != null) it.copy(canCancel = false) else it } + teamRows
    }
    val topBarShowLocalRuntime = showProjectCapsule && isTopWorkspaceCard && currentConv?.isCloud != true &&
        !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
    var topBarWorkspaceRuntimeId by remember(currentConv?.id, topBarShowLocalRuntime) { mutableStateOf<String?>(null) }
    LaunchedEffect(
        topBarShowLocalRuntime, currentConv?.id, currentConv?.agent, currentConv?.acpProvider,
        composerUiState.codexState, composerUiState.openCodeState, composerUiState.claudeState,
        composerUiState.dshRuntimeStatus, systemConnectionState
    ) {
        if (!topBarShowLocalRuntime) {
            topBarWorkspaceRuntimeId = null
        } else {
            topBarWorkspaceRuntimeId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (currentConv == null) com.agclio.data.local.RuntimeEnvironments.current(context).id
                else viewModel.workspaceRuntimeId(currentConv)
            }
        }
    }
    var expandedComposerContentHeight by remember { mutableIntStateOf(0) }
    var composerContentHeight by remember { mutableIntStateOf(0) }
    val ime = dsHeldImeInsets()
    val navigation = WindowInsets.navigationBars
    val dockInsets = remember(ime, navigation) { navigation.union(ime).only(WindowInsetsSides.Bottom) }
    val dockConsumedInsets = remember { MutableWindowInsets() }
    val unconsumedDockInsets = remember(dockInsets, dockConsumedInsets) {
        dockInsets.exclude(dockConsumedInsets)
    }
    val overlayHeader = hasFeedItems
    val isGestureSwipeNav = contextNavStyle == com.agclio.data.preferences.ChatNavStyle.GESTURE_SWIPE_CAPSULE
    val reduced = AgclioDesign.reducedMotion
    var topCapsuleDragPx by remember { mutableFloatStateOf(0f) }
    val localServerErrorFlow = remember {
        LocalServerManager.rustHostStatus.map { it is LocalServerStatus.Error }.distinctUntilChanged()
    }
    val loadSessionMcpStatus: suspend (String) -> com.agclio.data.agent.codex.CodexSessionMcpStatus? =
        remember(viewModel) {
            { threadId -> viewModel.readCodexSessionMcpStatus(threadId) }
        }
    val contextHudState = remember(currentConv?.id, newChatAgent, isTopBarVisible) { TopBarContextHudState() }
    androidx.compose.runtime.SideEffect {
        contextHudState.conversation = currentConv
        contextHudState.loadSessionMcpStatus = loadSessionMcpStatus
        contextHudState.isLocalServerErrorFlow = localServerErrorFlow
        contextHudState.onOpenMcp = onOpenMcp
        contextHudState.liveRunSnapshot = liveRunSnapshot
    }
    val smoothTopCapsuleDragPxState = animateFloatAsState(
        targetValue = if (isGestureSwipeNav) topCapsuleDragPx else 0f,
        animationSpec = AppMotion.Springs.snappy(topCapsuleDragPx != 0f || reduced),
        label = "chat_viewport_capsule_parallax"
    )
    val materialVisible = LocalMaterialPageActive.current ?: isVisible
    Box(
            modifier = Modifier
                .fillMaxSize()
                .dsScreenCanvasBackground(MaterialTheme.colorScheme.background)
        ) {
            Scaffold(
                snackbarHost = {},
                topBar = {
                    if (isTopBarVisible) {
                        Box {
                            if (overlayHeader) {
                                Box(
                                    Modifier
                                        .matchParentSize()
                                        .dsEdgeMaterial(
                                            base = MaterialTheme.colorScheme.background,
                                            edge = DsEdge.Top,
                                            backdrop = materialVisible,
                                            solidFraction = DS_CHAT_TOP_EDGE_SOLID_FRACTION,
                                            fadeFrostedBoundary = true,
                                        )
                                )
                            }
                            ChatTopBar(
                                viewModel = viewModel,
                                drawerState = drawerState,
                                currentConv = currentConv,
                                conversations = conversations,
                                messages = messages,
                                compact = contextCompact(
                                    currentConv, canonicalMessages, timelineUiState.effectiveSlashCommands,
                                    busy = isActivelyRunning || composerUiState.isBackgroundActive ||
                                        activeContextState.isCompacting || timelineUiState.attachments.isNotEmpty() ||
                                        viewModel.isUploadingAttachment.collectAsStateWithLifecycle().value,
                                    controls = composerUiState.routedControls,
                                    hubScope = if (mode.isAgy) viewModel.agyBackend.commandScope(
                                        timelineUiState.agyHubUrl, currentConv
                                    ) else null,
                                ),
                                cloudProjects = cloudProjects,
                                agentEntries = statuses.agentEntries,
                                systemConnectionState = systemConnectionState,
                                isLocalToolsInstalled = isLocalToolsInstalled,
                                canNavigateBackConversation = canNavigateBackConversation,
                                onClearConversationBackStack = { conversationBackStack.clear() },
                                onNavigateBackConversation = navigateBackConversation,
                                onOpenProjectPicker = { dialogs.showProjectPickerDialog = true },
                                onOpenChatTelemetry = {
                                    dialogs.telemetryFocusMessage = null
                                    dialogs.showSessionStats = true
                                },
                                sessionStatsOpen = dialogs.showSessionStats,
                                onDismissSessionStats = {
                                    dialogs.showSessionStats = false
                                    dialogs.telemetryFocusMessage = null
                                },
                                focusTelemetryMessage = dialogs.telemetryFocusMessage,
                                onViewRawPayload = timelineCallbacks.onShowRawPayload,
                                showTopContext = showTopContext,
                                longPressOpensModel = capsuleLongPress == com.agclio.data.preferences.CapsuleLongPressAction.MODEL && !isReadOnlyChat,
                                onOpenModelPicker = { dialogs.showModelSelector = true },
                                contextState = activeContextState,
                                sessionUsage = activeSessionUsage,
                                reportedUsage = activeReportedUsage,
                                onOpenNativeReview = onOpenNativeReview,
                                onOpenNativeTerminals = onOpenNativeTerminals,
                                onOpenLocalServerOutput = { dialogs.showLocalServerOutputDialog = true },
                                enabledAgents = statuses.enabledAgents,
                                newChatAgent = newChatAgent,
                                onPickAgent = viewModel::setNewChatAgent,
                                onOpenAcpSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.AGENTS) },
                                onCapsuleDragOffsetChange = { topCapsuleDragPx = it },
                                contextHudState = contextHudState,
                                showTopWorkspaceButton = isTopWorkspaceCard && showProjectCapsule,
                                showLocalRuntime = topBarShowLocalRuntime,
                                workspaceRuntimeId = topBarWorkspaceRuntimeId,
                                onOpenTerminal = composerCallbacks.onOpenTerminal,
                                onOpenTeamDot = onOpenTeamDot,
                                teamDotActiveCount = teamDotActiveCount,
                                workspacePicker = if (isTopWorkspaceCard && showProjectCapsule) {
                                    { close ->
                                        ChatWorkspacePicker(
                                            viewModel, currentConv, conversations, mode.isAgy, cloudEnabled,
                                            cloudProjects, usedProjects, close,
                                            onOpenWorkspaceFolderBrowser = { dialogs.showWorkspaceFolderBrowserDialog = true },
                                            onOpenGitClone = { dialogs.showGitCloneDialog = true },
                                            onOpenCloudCreate = { dialogs.showCloudCreate = true },
                                            onOpenCloudProjects = { dialogs.showCloudProjects = true },
                                            onOpenProjectInstructions = { dialogs.projectContextWorkspace = it },
                                            inline = true
                                        )
                                    }
                                } else null,
                            )
                        }
                    }
                },
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.displayCutout)
            ) { paddingValues ->
                val layoutDirection = LocalLayoutDirection.current
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = paddingValues.calculateStartPadding(layoutDirection),
                            end = paddingValues.calculateEndPadding(layoutDirection),
                            top = 0.dp,
                            bottom = paddingValues.calculateBottomPadding()
                        )
                ) {
                    // Reserve actual composer content plus the live, unconsumed keyboard/navigation
                    // edge. Only content is measured; keyboard geometry is shared directly in layout.
                    val capsuleVisible = scrollState.showWorkspaceCapsuleState
                    val overlayPadding = remember(density, capsuleVisible, unconsumedDockInsets) {
                        ChatDockPadding(bottom = {
                            val height = chatDockBottomPx(
                                composerContentHeight, expandedComposerContentHeight,
                                capsuleVisible.value, unconsumedDockInsets.getBottom(density)
                            )
                            with(density) { height.toDp() }
                        })
                    }
                    val hasSeparateWorkspaceRow = showProjectCapsule && composerUiState.navStyle.usesBottomWorkspace &&
                        !isReadOnlyChat && !isTopWorkspaceCard
                    val hasActiveExecutionPlan = latestPlan != null
                    val scrollButtonPadding = remember(density) {
                        ChatDockPadding(bottom = {
                            with(density) { (composerContentHeight.toDp() + 10.dp).coerceAtLeast(0.dp) }
                        })
                    }
                    val alignScrollButtonWithWorkspace = hasSeparateWorkspaceRow && !hasActiveExecutionPlan && !petEnabled
                    // The composer height already moves with its layout. Animate only changes in button alignment.
                    val scrollButtonWorkspaceFractionState = animateFloatAsState(
                        targetValue = if (alignScrollButtonWithWorkspace) 1f else 0f,
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
                        label = "scroll_to_bottom_offset"
                    )
                    val capsuleDragMaxPx = with(density) { 84.dp.toPx() }
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        val browserVisible = !isReadOnlyChat && isBrowserSurfaceVisible &&
                            dialogs.settingsRequest == null && !drawerFullyOpen
                        val browserKey = viewModel.chatSessionKeyFor(currentConv)
                        val browserRuntime = viewModel.designTarget()?.takeIf { it.key == browserKey }?.runtimeId
                        val browserOwnerMatches = remember(browserKey, browserRuntime, viewModel) {
                            { owner: com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner ->
                                browserKey != null && owner.profile == browserKey.profile && (
                                    (owner.provider == browserKey.provider.wire && owner.conversationId == browserKey.conversationId &&
                                        owner.runtimeId == browserRuntime) || viewModel.teamRuntime.ownsBrowserChild(
                                        browserKey.provider.wire, browserKey.conversationId, owner)
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .dsMaterialSource(materialVisible)
                        ) {
                            com.agclio.ui.designsystem.DsClearMaterialBackdrop {
                                ChatTimeline(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .graphicsLayer {
                                            val dragPx = smoothTopCapsuleDragPxState.value
                                            if (dragPx != 0f) {
                                                val dragFrac = (abs(dragPx) / capsuleDragMaxPx).coerceIn(0f, 1f)
                                                translationX = dragPx * 0.42f
                                                alpha = 1f - dragFrac * 0.22f
                                                val s = 1f - dragFrac * 0.015f
                                                scaleX = s
                                                scaleY = s
                                            }
                                        },
                                    viewModel = viewModel,
                                    listState = scrollState.listState,
                                    emptyScrollState = scrollState.emptyScrollState,
                                    inputState = draftState.inputState,
                                    state = timelineUiState,
                                    callbacks = timelineCallbacks,
                                    bottomOverlayPadding = overlayPadding,
                                    topOverlayPadding = paddingValues.calculateTopPadding(),
                                    previewRouteVisible = isVisible && materialVisible && !drawerFullyOpen &&
                                        dialogs.settingsRequest == null && !dialogs.showArtifactsDrawer,
                                    browserPreviewVisible = browserVisible,
                                    browserOwnerMatches = browserOwnerMatches,
                                    onPullUpNewChat = {
                                        conversationBackStack.clear()
                                        viewModel.startNewChat()
                                    }
                                )
                            }
                        }
                        val showScrollToBottom = scrollState.showScrollButton &&
                            !scrollState.isAtBottom &&
                            messages.isNotEmpty() &&
                            timelineUiState.feedItems.size > 2
                        DsOverlayVisibility(
                            visible = showScrollToBottom,
                            enter = fadeIn(
                                AppMotion.standardTween(AppMotion.Durations.FAST, reduced)
                            ) + scaleIn(
                                initialScale = 0.78f,
                                transformOrigin = TransformOrigin(0.5f, 1f),
                                animationSpec = AppMotion.Springs.snappy(reduced)
                            ) + slideInVertically(
                                animationSpec = AppMotion.Springs.snappy(reduced)
                            ) { it / 2 },
                            exit = fadeOut(
                                AppMotion.standardTween(AppMotion.Durations.FAST, reduced)
                            ) + scaleOut(
                                targetScale = 0.78f,
                                transformOrigin = TransformOrigin(0.5f, 1f),
                                animationSpec = AppMotion.Springs.snappy(reduced)
                            ) + slideOutVertically(
                                animationSpec = AppMotion.Springs.snappy(reduced)
                            ) { it / 2 },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .zIndex(2f)
                                .windowInsetsPadding(dockInsets)
                                .padding(end = 16.dp)
                                .padding(scrollButtonPadding)
                                .graphicsLayer {
                                    val composerPadding = composerContentHeight.toDp()
                                    val baseBottom = (composerPadding + 10.dp).coerceAtLeast(0.dp)
                                    val alignedBottom = (composerPadding - 38.dp).coerceAtLeast(12.dp)
                                    translationY = (baseBottom - alignedBottom).toPx() * scrollButtonWorkspaceFractionState.value
                                }
                        ) {
                            Box {
                                val runningLabel = if (isActivelyRunning) {
                                    stringResource(R.string.agclio_execution_state_running)
                                } else null
                                DsCircleIconButton(
                                    icon = DsRoundedIcons.ArrowDown,
                                    modifier = if (runningLabel == null) Modifier else Modifier.semantics {
                                        stateDescription = runningLabel
                                    },
                                    contentDescription = stringResource(R.string.chat_screen_jump_to_bottom),
                                    onClick = { timelineCallbacks.onResumeFollowTail() },
                                    size = 36.dp,
                                    iconSize = 18.dp,
                                    containerColor = dsElevatedFloatingSurfaceColor(),
                                    separatedSurface = true
                                )
                                if (isActivelyRunning) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(top = 1.dp, end = 1.dp)
                                            .size(8.dp)
                                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                                            .border(1.5.dp, MaterialTheme.colorScheme.background, CircleShape)
                                    )
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .zIndex(1f)
                                .onConsumedWindowInsetsChanged { dockConsumedInsets.insets = it }
                        ) {
                            if (hasFeedItems) {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .dsHeldImePadding()
                                        .dsEdgeMaterial(
                                            base = MaterialTheme.colorScheme.background,
                                            edge = DsEdge.Bottom,
                                            backdrop = materialVisible,
                                            solidFraction = 0.24f
                                        )
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .dsHeldImePadding()
                                    .onSizeChanged {
                                        // This callback is inside the inset padding, so an ordinary IME
                                        // animation does not change the measured content height.
                                        if (composerContentHeight == 0 || kotlin.math.abs(it.height - composerContentHeight) >= 4) {
                                            composerContentHeight = it.height
                                        }
                                        if (capsuleVisible.value &&
                                            (expandedComposerContentHeight == 0 || kotlin.math.abs(it.height - expandedComposerContentHeight) >= 4)
                                        ) {
                                            expandedComposerContentHeight = it.height
                                        }
                                    }
                            ) {
                                if (!isReadOnlyChat) {
                                    ChatRuntimeFailure(viewModel, currentConv,
                                        isVisible && dialogs.settingsRequest == null && !drawerFullyOpen)
                                    ChatBackgroundAction(viewModel, currentConv, composerUiState.activeRunState,
                                        isVisible && dialogs.settingsRequest == null && !drawerFullyOpen)

                                }
                                ChatComposerArea(
                                    viewModel = viewModel,
                                    inputState = draftState.inputState,
                                    chatInputFocusRequester = scrollState.chatInputFocusRequester,
                                    fileLinkHandler = linkHandlers.fileLinkHandler,
                                    state = composerUiState,
                                    callbacks = composerCallbacks,
                                    composerWidthPx = composerWidthPx,
                                    onComposerWidthChanged = onComposerWidthChanged,
                                    onAttachmentAnchorChanged = { dialogs.attachmentAnchor = it },
                                    onDockedQuestionChanged = onDockedQuestionChanged,
                                    workspaceCapsuleVisibleState = scrollState.showWorkspaceCapsuleState,
                                    latestPlan = latestPlan,
                                    activeSubagents = activeSubagents,
                                    teamParentNode = teamExecution.parent,
                                    teamChildNodes = teamExecution.children,
                                    retainTeamResults = teamRows.isNotEmpty(),
                                    onExpandComposer = scrollState.onExpandComposer,
                                    petEnabled = petEnabled,
                                    petVisible = isVisible && dialogs.settingsRequest == null && !drawerFullyOpen,
                                    workspacePicker = { close ->
                                        ChatWorkspacePicker(
                                            viewModel, currentConv, conversations, mode.isAgy, cloudEnabled,
                                            cloudProjects, usedProjects, close,
                                            onOpenWorkspaceFolderBrowser = { dialogs.showWorkspaceFolderBrowserDialog = true },
                                            onOpenGitClone = { dialogs.showGitCloneDialog = true },
                                            onOpenCloudCreate = { dialogs.showCloudCreate = true },
                                            onOpenCloudProjects = { dialogs.showCloudProjects = true },
                                            onOpenProjectInstructions = { dialogs.projectContextWorkspace = it },
                                            inline = true
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }
            com.agclio.ui.components.OwnedAgentBrowserTakeoverHost(
                visible = !isReadOnlyChat && isBrowserSurfaceVisible && dialogs.settingsRequest == null && !drawerFullyOpen,
                ownerMatches = { owner ->
                    val browserKey = viewModel.chatSessionKeyFor(currentConv)
                    val browserRuntime = viewModel.designTarget()?.takeIf { it.key == browserKey }?.runtimeId
                    browserKey != null && owner.profile == browserKey.profile && (
                        (owner.provider == browserKey.provider.wire && owner.conversationId == browserKey.conversationId &&
                            owner.runtimeId == browserRuntime) || viewModel.teamRuntime.ownsBrowserChild(
                            browserKey.provider.wire, browserKey.conversationId, owner)
                    )
                },
            )
            TopBarMorphingContextHudOverlay(
                state = contextHudState,
                modifier = Modifier.zIndex(10f),
            )
    }
}
