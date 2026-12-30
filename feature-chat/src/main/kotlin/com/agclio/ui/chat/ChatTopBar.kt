@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat


import com.agclio.core.resources.R
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.drawer.countNeedsYouSessions
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.togetherWith
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsWorkspaceTopBar
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import com.agclio.ui.designsystem.dsMaterialCardColor
import com.agclio.ui.designsystem.dsMaterialHasBackdrop
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.launch

/**
 * Chat top bar: drawer, Agent navigation, workspace selection, context usage and new chat.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatTopBar(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
    compact: ContextCompact?,
    cloudProjects: List<com.agclio.data.session.AgyCloudProjectV2>,
    agentEntries: List<com.agclio.ui.agents.AgentStatusEntry>,
    systemConnectionState: com.agclio.data.remote.SystemConnectionState,
    isLocalToolsInstalled: Boolean,
    canNavigateBackConversation: Boolean,
    onClearConversationBackStack: () -> Unit,
    onNavigateBackConversation: () -> Unit,
    onOpenProjectPicker: () -> Unit,
    onOpenChatTelemetry: () -> Unit,
    sessionStatsOpen: Boolean,
    onDismissSessionStats: () -> Unit,
    focusTelemetryMessage: ChatMessage? = null,
    onViewRawPayload: ((String) -> Unit)? = null,
    showTopContext: Boolean = false,
    longPressOpensModel: Boolean = false,
    onOpenModelPicker: () -> Unit = {},
    contextState: ContextWindowState = ContextWindowState.EMPTY,
    sessionUsage: SessionUsageSummary = SessionUsageSummary.EMPTY,
    reportedUsage: com.agclio.domain.model.ReportedTokenUsage? = null,
    onOpenNativeReview: (() -> Unit)? = null,
    onOpenNativeTerminals: (() -> Unit)? = null,
    onOpenLocalServerOutput: () -> Unit,
    enabledAgents: Set<com.agclio.domain.model.AgentKind> = emptySet(),
    newChatAgent: com.agclio.domain.model.AgentKind = com.agclio.domain.model.AgentKind.AGY,
    onPickAgent: (com.agclio.domain.model.AgentKind) -> Unit = {},
    onOpenAcpSettings: (() -> Unit)? = null,
    onCapsuleDragOffsetChange: (Float) -> Unit = {},
    contextHudState: TopBarContextHudState? = null,
    showTopWorkspaceButton: Boolean = false,
    showLocalRuntime: Boolean = false,
    workspaceRuntimeId: String? = null,
    onOpenTerminal: () -> Unit = {},
    workspacePicker: (@Composable (onDismiss: () -> Unit) -> Unit)? = null,
    onOpenTeamDot: (() -> Unit)? = null,
    teamDotActiveCount: Int = 0,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var recentVisited by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    LaunchedEffect(currentConv?.id) {
        currentConv?.id?.takeIf { it.isNotBlank() }?.let { id ->
            recentVisited = ArrayList((listOf(id) + recentVisited.filterNot { it == id }).take(20))
        }
    }
    val isDark = isAppInDarkTheme()
    val topControlBase = dsElevatedFloatingSurfaceColor()
    val topControlGlass = dsMaterialHasBackdrop()
    val topControlFill = if (topControlGlass) Color.Transparent else dsMaterialCardColor(topControlBase)
    val topControlBorder: BorderStroke? = null
    val topControlShadow = 0.dp
    val reducedMotion = AgclioDesign.reducedMotion
    var showAgentDropdown by remember { mutableStateOf(false) }
    var showWorkspaceDropdown by remember { mutableStateOf(false) }
    var centerCapsuleExpanded by remember { mutableStateOf(false) }
    val isCenterMenuExpanded = showAgentDropdown || showWorkspaceDropdown || centerCapsuleExpanded
    val menuSideAlpha by animateFloatAsState(
        targetValue = if (isCenterMenuExpanded) 0.54f else 1f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "topbar_side_chrome_alpha",
    )
    val menuSideScale by animateFloatAsState(
        targetValue = if (isCenterMenuExpanded) 0.94f else 1f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "topbar_side_chrome_scale",
    )
    // Do not recompose the top bar or republish session data on every pointer sample.
    fun androidx.compose.ui.graphics.GraphicsLayerScope.sideChrome(direction: Float) {
        val t = contextHudState?.pull?.progress ?: 0f
        alpha = menuSideAlpha * (1f - t * 2.2f).coerceIn(0f, 1f)
        if (!reducedMotion) {
            scaleX = menuSideScale * (1f - 0.28f * (t * 1.6f).coerceIn(0f, 1f))
            scaleY = scaleX
            translationX = direction * 14.dp.toPx() * t
        } else {
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
        }
    }
    DsWorkspaceTopBar(
        expandedHeight = 60.dp,
        title = {
            val defaultChatTitle = stringResource(R.string.main_ui_antigravity_chat)
            val newChatTitle = stringResource(R.string.main_ui_new_chat_title)
            val conversationTitle = stringResource(R.string.main_ui_conversation_title)
            val displayedChatTitle = remember(currentConv?.title, conversations, currentConv?.id, defaultChatTitle, newChatTitle, conversationTitle) {
                val fromList = conversations.firstOrNull { it.id == currentConv?.id }
                val listTitle = fromList?.title?.takeIf {
                    it.isNotBlank() && it != "New Chat" && it != "Conversation"
                }
                val activeTitle = currentConv?.title?.takeIf {
                    it.isNotBlank() && it != "New Chat" && it != "Conversation"
                }
                listTitle ?: activeTitle ?: when (val title = currentConv?.title?.takeIf { it.isNotBlank() }) {
                    "New Chat" -> newChatTitle
                    "Conversation" -> conversationTitle
                    else -> title ?: defaultChatTitle
                }
            }

            val isChatStarted = messages.isNotEmpty()
            val cloudLabel = stringResource(R.string.main_ui_cloud)
            val workspaceLabel = stringResource(R.string.main_ui_workspace)
            val outsideLabel = stringResource(R.string.main_ui_outside)
            val selectProjectLabel = stringResource(R.string.project_sidebar_select_project)
            val codexCloudCatalog = rememberCodexCloudCatalog(currentConv?.isCloud == true &&
                currentConv.agent == com.agclio.domain.model.AgentKind.CODEX)
            val localProject by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
            val displayedProjectName = remember(localProject, currentConv?.workspaceUri, isChatStarted, currentConv?.isCloud, currentConv?.cloudProjectId, currentConv?.agent, cloudProjects, cloudLabel, workspaceLabel, outsideLabel, selectProjectLabel, codexCloudCatalog) {
                val convUri = currentConv?.workspaceUri
                if (currentConv?.isCloud == true && currentConv.agent == com.agclio.domain.model.AgentKind.CODEX) {
                    com.agclio.data.agent.codex.CodexCloudWorkspace.labelFor(context, currentConv.cloudProjectId, codexCloudCatalog)
                } else if (currentConv?.isCloud == true) {
                    // an Antigravity cloud chat: its cloud project
                    com.agclio.data.session.RustBridgeControlStore.agyCloudProjectName(currentConv?.cloudProjectId) ?: cloudLabel
                } else if (!AuthPreferences.currentRemoteMode) {
                    localProject?.name ?: workspaceLabel
                } else if (!convUri.isNullOrBlank()) {
                    val clean = convUri.removePrefix("file://").trimEnd('/')
                    File(clean).name.ifBlank { workspaceLabel }
                } else {
                    if (isChatStarted) outsideLabel else selectProjectLabel
                }
            }
            val showStatusDot = isLocalToolsInstalled || AuthPreferences.currentRemoteMode ||
                systemConnectionState.status != com.agclio.data.remote.SystemStatus.OFFLINE
            var statusMenuOpen by remember { mutableStateOf(false) }

            remember(context) { com.agclio.data.preferences.ChatNavStylePrefs.ensureInit(context) }
            val allAcpProviders by viewModel.acpProviders.collectAsStateWithLifecycle()
            val dshAcpProvider = remember(allAcpProviders) {
                allAcpProviders.firstOrNull {
                    it.enabled && !it.usesAgyAccount && nativeAgentForCustomAcp(it) == com.agclio.domain.model.AgentKind.DSH
                }
            }
            val promotedAcpAgent = remember(currentConv?.acpProvider, allAcpProviders) {
                val id = currentConv?.acpProvider?.takeIf { it.isNotBlank() } ?: return@remember null
                allAcpProviders.firstOrNull { it.id == id }?.let(::nativeAgentForCustomAcp)
            }
            val activeAgent = when {
                promotedAcpAgent != null -> promotedAcpAgent
                else -> currentConv?.agent ?: newChatAgent
            }
            val orderedAgents = remember(enabledAgents, dshAcpProvider) {
                listOf(
                    com.agclio.domain.model.AgentKind.AGY,
                    com.agclio.domain.model.AgentKind.OPENCODE,
                    com.agclio.domain.model.AgentKind.CODEX,
                    com.agclio.domain.model.AgentKind.CLAUDE,
                    com.agclio.domain.model.AgentKind.DSH,
                ).filter {
                    it in enabledAgents || (it == com.agclio.domain.model.AgentKind.DSH && dshAcpProvider != null)
                }
            }
            val enabledCustomAcp = remember(allAcpProviders) {
                allAcpProviders.filter { it.enabled && !it.usesAgyAccount && nativeAgentForCustomAcp(it) == null }
            }
            val activeCustomAcp = remember(currentConv?.acpProvider, enabledCustomAcp) {
                val id = currentConv?.acpProvider?.takeIf { it.isNotBlank() } ?: return@remember null
                enabledCustomAcp.firstOrNull { it.id == id }
            }
            val activeAcpBrand = currentConv?.acpBrand(allAcpProviders)
            val activeKey = activeAgent.name
            val activeAgentLabel = when {
                activeAcpBrand != null -> activeAcpBrand.name
                else -> com.agclio.domain.model.AgentNames.chat(activeAgent)
            }

            val handlePickAgent: (com.agclio.domain.model.AgentKind) -> Unit = { agent ->
                if (agent == com.agclio.domain.model.AgentKind.DSH && agent !in enabledAgents && dshAcpProvider != null) {
                    if (dshAcpProvider.id != currentConv?.acpProvider) {
                        if (isChatStarted) {
                            onClearConversationBackStack()
                        }
                        viewModel.startNewAcpChat(dshAcpProvider)
                    }
                } else if (agent != activeAgent || activeCustomAcp != null || promotedAcpAgent != null) {
                    if (isChatStarted || activeCustomAcp != null || promotedAcpAgent != null) {
                        onClearConversationBackStack()
                    }
                    // One owner transition via the ViewModel, even for an empty DSH session.
                    onPickAgent(agent)
                }
            }
            val handlePickCustomAcp: (com.agclio.data.agent.acp.AcpProvider) -> Unit = { provider ->
                if (provider.id != activeCustomAcp?.id) {
                    if (isChatStarted) {
                        onClearConversationBackStack()
                    }
                    viewModel.startNewAcpChat(provider)
                }
            }

            // A stable shared anchor for every session-statistics entry and the unified gesture-swipe capsule.
            Box(
                Modifier.fillMaxWidth().graphicsLayer {
                    alpha = if ((contextHudState?.pull?.progress ?: 0f) > 0f) 0f else 1f
                },
                contentAlignment = Alignment.Center
            ) {
                ChatTopBarGestureSwipeCapsule(
                            currentConv = currentConv,
                            isDark = isDark,
                            orderedAgents = orderedAgents,
                            activeAgent = activeAgent,
                            activeAgentLabel = activeAgentLabel,
                            enabledCustomAcp = enabledCustomAcp,
                            activeCustomAcp = activeCustomAcp,
                            activeAcpBrand = activeAcpBrand,
                            showAgentDropdown = showAgentDropdown,
                            onShowAgentDropdownChange = { showAgentDropdown = it },
                            showStatusDot = showStatusDot,
                            onOpenStatusMenu = { statusMenuOpen = true },
                            showTopContext = showTopContext,
                            longPressOpensModel = longPressOpensModel,
                            contextState = contextState,
                            topControlBase = topControlBase,
                            topControlFill = topControlFill,
                            topControlBorder = topControlBorder,
                            topControlShadow = topControlShadow,
                            onPickAgent = handlePickAgent,
                            onPickCustomAcp = handlePickCustomAcp,
                            onOpenAcpSettings = onOpenAcpSettings,
                            onOpenChatTelemetry = onOpenChatTelemetry,
                            onDismissSessionStats = onDismissSessionStats,
                            onOpenModelPicker = onOpenModelPicker,
                            onCapsuleDragOffsetChange = onCapsuleDragOffsetChange,
                            contextHudState = contextHudState,
                            onPullDownContextHudStart = {
                                showAgentDropdown = false
                                showWorkspaceDropdown = false
                            },
                )
                val requestCompact: () -> Unit = {
                    if (compact?.enabled == true) viewModel.requestContextCompact(compact)
                }
                val activeModelId = contextState.modelId?.takeIf { it.isNotBlank() }
                    ?: currentConv?.modelId?.takeIf { it.isNotBlank() }
                if (contextHudState != null) {
                    val currentAgentStatus = agentEntries.firstOrNull { it.agent == activeAgent }
                    SideEffect {
                        contextHudState.agentLabel = activeAgentLabel
                        contextHudState.activeAgent = activeAgent
                        contextHudState.activeAcpBrand = activeAcpBrand
                        contextHudState.modelId = activeModelId
                        contextHudState.projectName = displayedProjectName
                        contextHudState.contextState = contextState
                        contextHudState.sessionUsage = sessionUsage
                        contextHudState.agentStatus = currentAgentStatus
                        contextHudState.canCompact = compact?.available == true
                        contextHudState.compactBusy = compact?.busy == true
                        contextHudState.onCompact = requestCompact
                        contextHudState.onOpenModelPicker = {
                            onDismissSessionStats()
                            onOpenModelPicker()
                        }
                        contextHudState.onOpenTelemetry = onOpenChatTelemetry
                        contextHudState.onOpenNativeReview = onOpenNativeReview
                        contextHudState.onOpenNativeTerminals = onOpenNativeTerminals
                        contextHudState.onOpenLocalServerOutput = onOpenLocalServerOutput
                    }
                }
                if (sessionStatsOpen) {
                    ChatTopBarSessionStatsSheet(
                        viewModel = viewModel,
                        currentConv = currentConv,
                        messages = messages,
                        compact = compact,
                        onCompact = requestCompact,
                        contextState = contextState,
                        sessionUsage = sessionUsage,
                        reportedUsage = reportedUsage,
                        focusTelemetryMessage = focusTelemetryMessage,
                        onViewRawPayload = onViewRawPayload,
                        onOpenNativeReview = onOpenNativeReview,
                        onOpenNativeTerminals = onOpenNativeTerminals,
                        onDismissSessionStats = onDismissSessionStats,
                    )
                }
            }
        },
        navigationIcon = {
            RecentConversationPopup(
                conversations = conversations,
                currentId = currentConv?.id,
                visitedIds = recentVisited,
                onSelect = { id ->
                    if (id != currentConv?.id) {
                        onClearConversationBackStack()
                        viewModel.selectConversation(id)
                    }
                }
            ) { openRecent, fluidButton ->
                Box(
                    modifier = Modifier
                        .padding(start = 12.dp, end = 6.dp)
                        .graphicsLayer { sideChrome(-1f) },
                ) {
                    DsCircleIconButton(
                        icon = if (canNavigateBackConversation) DsRoundedIcons.Back else DsRoundedIcons.Menu,
                        contentDescription = if (canNavigateBackConversation) {
                            stringResource(R.string.agent_approval_panel_back)
                        } else {
                            stringResource(R.string.chat_screen_open_drawer)
                        },
                        onClick = {
                            if (canNavigateBackConversation) onNavigateBackConversation()
                            else scope.launch { drawerState.open() }
                        },
                        containerColor = topControlBase,
                        border = topControlBorder,
                        shadowElevation = topControlShadow,
                        separatedSurface = true,
                        modifier = fluidButton,
                        onLongClick = openRecent,
                        longClickLabel = stringResource(R.string.agclio_gesture_recent)
                    )
                    NeedsYouDrawerBadge(
                        viewModel = viewModel,
                        conversations = conversations,
                        currentConversationId = currentConv?.id,
                        conversationBackStackEmpty = !canNavigateBackConversation,
                        drawerState = drawerState,
                        reducedMotion = reducedMotion,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 3.dp, y = (-2).dp),
                    )
                }
            }
        },
        actions = {
            Row(
                modifier = Modifier
                    .padding(end = 12.dp)
                    .graphicsLayer { sideChrome(1f) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (onOpenTeamDot != null) {
                    Box {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Hub,
                            contentDescription = stringResource(R.string.team_dot_open_cd),
                            onClick = onOpenTeamDot,
                            containerColor = topControlBase,
                            border = topControlBorder,
                            shadowElevation = topControlShadow,
                            separatedSurface = true,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                        if (teamDotActiveCount > 0) {
                            ChatTopBarCountBadge(
                                count = teamDotActiveCount,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 2.dp, y = (-2).dp),
                            )
                        }
                    }
                }
                AnimatedContent(
                    targetState = showTopWorkspaceButton && workspacePicker != null,
                    transitionSpec = {
                        AppMotion.Transitions.barItemPresenceEnter(reducedMotion) togetherWith
                            AppMotion.Transitions.barItemPresenceExit(reducedMotion)
                    },
                    contentAlignment = Alignment.Center,
                    label = "topbar_right_action_morph"
                ) { useTopWorkspace ->
                    if (useTopWorkspace && workspacePicker != null) {
                        val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                        val panelHeight = (configuration.screenHeightDp.dp * 0.55f).coerceAtMost(420.dp)
                        val panelWidth = (configuration.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 400.dp)
                        val activeLocalWsPath = if(currentConv?.isCloud == true || !AuthPreferences.currentRemoteMode) null else currentConv
                            ?.takeIf { !it.isCloud }
                            ?.workspaceUri
                            ?.removePrefix("file://")
                            ?.takeIf { it.startsWith("/") }
                            ?: com.agclio.data.daemon.IdeDaemonManager.activeProject.value?.path?.takeIf { it.startsWith("/") }
                        ChatTopBarWorkspaceButton(
                            topControlBase = topControlBase,
                            topControlBorder = topControlBorder,
                            topControlShadow = topControlShadow,
                            showLocalRuntime = showLocalRuntime && currentConv?.isCloud != true,
                            workspaceRuntimeId = workspaceRuntimeId,
                            cloudWorkspace = currentConv?.isCloud == true,
                            activeLocalWorkspacePath = activeLocalWsPath,
                            panelWidth = panelWidth,
                            panelHeight = panelHeight,
                            onOpenTerminal = onOpenTerminal,
                            onSelectWorktree = { path, name ->
                                viewModel.selectChatGitWorktree(currentConv, activeLocalWsPath.orEmpty(), path, name)
                            },
                            onOpenGitWorkbench = { path, worktrees -> viewModel.openChatGitWorkbench(currentConv, path, worktrees) },
                            workspacePicker = workspacePicker,
                        )
                    } else {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Add,
                            contentDescription = stringResource(R.string.chat_screen_new_chat),
                            onClick = {
                                onClearConversationBackStack()
                                viewModel.startNewChat()
                            },
                            containerColor = topControlBase,
                            border = topControlBorder,
                            shadowElevation = topControlShadow,
                            separatedSurface = true,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

            }
        },
        containerColor = Color.Transparent
    )
}

@Composable
private fun NeedsYouDrawerBadge(
    viewModel: ChatViewModel,
    conversations: List<Conversation>,
    currentConversationId: String?,
    conversationBackStackEmpty: Boolean,
    drawerState: DrawerState,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeRunStates by viewModel.activeRunStates.collectAsStateWithLifecycle()
    val connectivity by viewModel.backendConnectivityState.collectAsStateWithLifecycle()
    val needsYouCount = remember(
        conversations,
        activeRunStates,
        currentConversationId,
        connectivity,
    ) {
        countNeedsYouSessions(
            conversations = conversations,
            runStates = activeRunStates,
            excludeConversationId = currentConversationId,
            connectedAcpIds = connectivity.connectedAcpIds,
            unavailableNativeAgents = connectivity.unavailableNativeAgents,
            openCodeChildWaits = connectivity.openCodeChildWaits,
        )
    }
    val showNeedsYouBadge = needsYouCount > 0 &&
        conversationBackStackEmpty &&
        !drawerState.isOpen &&
        drawerState.targetValue != DrawerValue.Open

    AnimatedVisibility(
        visible = showNeedsYouBadge,
        enter = AppMotion.Transitions.badgePopEnter(reducedMotion),
        exit = AppMotion.Transitions.badgePopExit(reducedMotion),
        modifier = modifier,
    ) {
        ChatTopBarCountBadge(count = needsYouCount)
    }
}

@Composable
private fun ChatTopBarCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
) {
    val badgeColor = AppColors.warning
    val badgeLabel = if (count > 9) "9+" else count.toString()
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
            .background(badgeColor, CircleShape)
            .border(1.5.dp, MaterialTheme.colorScheme.background, CircleShape)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = badgeLabel,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = dsReadableForeground(badgeColor, Color.White),
            maxLines = 1,
            softWrap = false,
        )
    }
}

internal fun nativeAgentForCustomAcp(provider: com.agclio.data.agent.acp.AcpProvider): com.agclio.domain.model.AgentKind? {
    val registry = provider.registryId.orEmpty().trim().lowercase()
    val id = provider.id.trim().lowercase()
    val cmd = provider.command.firstOrNull()?.substringAfterLast('/')?.trim()?.lowercase().orEmpty()
    return when {
        registry == "deepseek-harness" || id == "dsh" || cmd == "dsh" ->
            com.agclio.domain.model.AgentKind.DSH
        else -> null
    }
}
