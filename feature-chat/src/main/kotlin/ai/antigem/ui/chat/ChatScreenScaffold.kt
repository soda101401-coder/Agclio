package ai.antigem.ui.chat

import ai.antigem.data.daemon.ProjectItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.dsEdgeMaterial
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsTopEdgeMaterial
import ai.antigem.ui.designsystem.rememberDsAmbientGlow
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChatScreenScaffold(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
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
    paseoDraft: Boolean,
    boundPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    defaultPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    conversationDirectory: String,
    usesAppProject: Boolean,
    cloudEnabled: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    usedProjects: List<ProjectItem>,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    conversationError: String?,
    isLocalToolsInstalled: Boolean,
    isReadOnlyChat: Boolean,
    isActivelyRunning: Boolean,
    isVisible: Boolean,
    isTopBarVisible: Boolean,
    contextNavStyle: ai.antigem.data.preferences.ChatNavStyle,
    showTopContext: Boolean,
    capsuleLongPress: ai.antigem.data.preferences.CapsuleLongPressAction,
    activeContextState: ContextWindowState,
    activeSessionUsage: SessionUsageSummary,
    activeReportedUsage: ai.antigem.domain.model.ReportedTokenUsage?,
    newChatAgent: AgentKind,
    onOpenNativeReview: (() -> Unit)?,
    onOpenNativeTerminals: (() -> Unit)?,
    conversationBackStack: MutableList<String>,
    saveCurrentScroll: () -> Unit,
    navigateBackConversation: () -> Unit,
    composerWidthPx: Int,
    onComposerWidthChanged: (Int) -> Unit,
    onDockedQuestionChanged: (String?) -> Unit,
    onTurnStatusChanged: (ai.antigem.domain.model.AgentRunSnapshot?) -> Unit,
) {
    val density = LocalDensity.current
    var bottomDockHeight by remember { mutableIntStateOf(0) }
    val overlayHeader = hasFeedItems && (!mode.isPaseo || conversationError.isNullOrBlank())
    val isGestureSwipeNav = contextNavStyle == ai.antigem.data.preferences.ChatNavStyle.GESTURE_SWIPE_CAPSULE
    val isDarkTheme = isAppInDarkTheme()
    val topBarActiveAgent = if (mode.isPaseo) {
        ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) ?: newChatAgent
    } else {
        currentConv?.agent ?: newChatAgent
    }
    val reduced = AgclioDesign.reducedMotion
    var topCapsuleDragPx by remember { mutableFloatStateOf(0f) }
    val smoothTopCapsuleDragPx by animateFloatAsState(
        targetValue = if (isGestureSwipeNav) topCapsuleDragPx else 0f,
        animationSpec = AppMotion.Springs.snappy(topCapsuleDragPx != 0f || reduced),
        label = "chat_viewport_capsule_parallax"
    )
    val topAmbientGlowColor by animateColorAsState(
        targetValue = agentAmbientGlowColor(topBarActiveAgent),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.SLOW, reduced),
        label = "chat_top_ambient_glow"
    )
    val topAmbientGlowGain by animateFloatAsState(
        targetValue = agentAmbientGlowGain(topBarActiveAgent),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.SLOW, reduced),
        label = "chat_top_ambient_glow_gain"
    )
    val ambientGlow = if (isGestureSwipeNav) {
        rememberDsAmbientGlow(
            animate = isVisible && (!overlayHeader || isActivelyRunning),
            running = isActivelyRunning
        )
    } else null
    DsMaterialHost {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            if (ambientGlow != null) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .align(Alignment.TopCenter)
                ) {
                    val cx = size.width * 0.5f + smoothTopCapsuleDragPx * 0.65f
                    ambientGlow.draw(
                        scope = this,
                        glowColor = topAmbientGlowColor,
                        lumaGain = topAmbientGlowGain,
                        isDarkTheme = isDarkTheme,
                        cx = cx,
                        glowHeightPx = size.height
                    )
                }
            }
            Scaffold(
                snackbarHost = {},
                topBar = {
                    if (isTopBarVisible) {
                        Box {
                            Box(Modifier.matchParentSize().dsTopEdgeMaterial(
                                base = if (isGestureSwipeNav && !overlayHeader) Color.Transparent else MaterialTheme.colorScheme.background,
                                backdrop = isVisible && overlayHeader
                            ))
                            if (ambientGlow != null && overlayHeader) {
                                Canvas(
                                    Modifier.matchParentSize()
                                ) {
                                    val cx = size.width * 0.5f + smoothTopCapsuleDragPx * 0.65f
                                    ambientGlow.draw(
                                        scope = this,
                                        glowColor = topAmbientGlowColor,
                                        lumaGain = topAmbientGlowGain,
                                        isDarkTheme = isDarkTheme,
                                        cx = cx,
                                        glowHeightPx = 320.dp.toPx(),
                                        fadeHeaderEdge = true
                                    )
                                }
                            }
                            ChatTopBar(
                                viewModel = viewModel,
                                drawerState = drawerState,
                                currentConv = currentConv,
                                conversations = conversations,
                                messages = messages,
                                isPaseoChat = mode.isPaseo,
                                paseoDraft = paseoDraft,
                                boundPaseoWorkspace = boundPaseoWorkspace,
                                defaultPaseoWorkspace = defaultPaseoWorkspace,
                                conversationDirectory = conversationDirectory,
                                usesAppProject = usesAppProject,
                                cloudProjects = cloudProjects,
                                agentEntries = statuses.agentEntries,
                                systemConnectionState = systemConnectionState,
                                isLocalToolsInstalled = isLocalToolsInstalled,
                                onSaveCurrentScroll = saveCurrentScroll,
                                conversationBackStack = conversationBackStack,
                                onClearConversationBackStack = { conversationBackStack.clear() },
                                onNavigateBackConversation = navigateBackConversation,
                                onOpenProjectPicker = { dialogs.showProjectPickerDialog = true },
                                onOpenPaseoWorkspaceDialog = { dialogs.showPaseoWorkspaceDialog = true },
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
                                longPressOpensModel = capsuleLongPress == ai.antigem.data.preferences.CapsuleLongPressAction.MODEL && !isReadOnlyChat,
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
                                onOpenAcpSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGENTS) },
                                onCapsuleDragOffsetChange = { topCapsuleDragPx = it }
                            )
                        }
                    }
                },
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.displayCutout)
            ) { paddingValues ->
                val layoutDirection = LocalLayoutDirection.current
                val hasPaseoError = mode.isPaseo && !conversationError.isNullOrBlank()
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = paddingValues.calculateStartPadding(layoutDirection),
                            end = paddingValues.calculateEndPadding(layoutDirection),
                            top = if (hasPaseoError) paddingValues.calculateTopPadding() else 0.dp,
                            bottom = paddingValues.calculateBottomPadding()
                        )
                ) {
                    if (mode.isPaseo && !conversationError.isNullOrBlank()) {
                        Text(conversationError.orEmpty(), modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    val overlayPadding = with(density) { bottomDockHeight.toDp() }
                    val capsuleDragFraction = (abs(smoothTopCapsuleDragPx) / with(density) { 84.dp.toPx() }).coerceIn(0f, 1f)
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        ChatTimeline(
                            modifier = Modifier
                                .matchParentSize()
                                .graphicsLayer {
                                    if (smoothTopCapsuleDragPx != 0f) {
                                        translationX = smoothTopCapsuleDragPx * 0.42f
                                        alpha = 1f - capsuleDragFraction * 0.22f
                                        val s = 1f - capsuleDragFraction * 0.015f
                                        scaleX = s
                                        scaleY = s
                                    }
                                }
                                .dsMaterialSource(isVisible),
                            viewModel = viewModel,
                            listState = scrollState.listState,
                            emptyScrollState = scrollState.emptyScrollState,
                            inputState = draftState.inputState,
                            state = timelineUiState,
                            callbacks = timelineCallbacks,
                            bottomOverlayPadding = overlayPadding,
                            topOverlayPadding = if (hasPaseoError) 0.dp else paddingValues.calculateTopPadding()
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .zIndex(1f)
                                .onSizeChanged { bottomDockHeight = it.height }
                        ) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .dsEdgeMaterial(
                                        base = MaterialTheme.colorScheme.background,
                                        edge = DsEdge.Bottom,
                                        backdrop = isVisible && hasFeedItems,
                                        solidFraction = 0.72f
                                    )
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .imePadding()
                            ) {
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
                                    onTurnStatusChanged = onTurnStatusChanged,
                                    workspacePicker = { close ->
                                        ChatWorkspacePicker(
                                            viewModel, currentConv, conversations, mode.isAgy, mode.isPaseo, cloudEnabled,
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
        }
    }
}
