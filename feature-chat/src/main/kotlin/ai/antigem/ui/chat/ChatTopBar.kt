@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.dsReadableForeground
import ai.antigem.ui.drawer.countNeedsYouSessions
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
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
    isPaseoChat: Boolean,
    paseoDraft: Boolean,
    boundPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    defaultPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    conversationDirectory: String,
    usesAppProject: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    agentEntries: List<ai.antigem.ui.agents.AgentStatusEntry>,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    isLocalToolsInstalled: Boolean,
    canNavigateBackConversation: Boolean,
    onClearConversationBackStack: () -> Unit,
    onNavigateBackConversation: () -> Unit,
    onOpenProjectPicker: () -> Unit,
    onOpenPaseoWorkspaceDialog: () -> Unit,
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
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage? = null,
    onOpenNativeReview: (() -> Unit)? = null,
    onOpenNativeTerminals: (() -> Unit)? = null,
    onOpenLocalServerOutput: () -> Unit,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = emptySet(),
    newChatAgent: ai.antigem.domain.model.AgentKind = ai.antigem.domain.model.AgentKind.AGY,
    onPickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = {},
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
        currentConv?.id?.takeIf { it.isNotBlank() && !it.startsWith("paseo-draft:") }?.let { id ->
            recentVisited = ArrayList((listOf(id) + recentVisited.filterNot { it == id }).take(20))
        }
    }
    val isDark = isAppInDarkTheme()
    val topControlBase = dsElevatedFloatingSurfaceColor()
    val topControlGlass = dsMaterialHasBackdrop()
    val topControlFill = if (topControlGlass) Color.Transparent else dsMaterialCardColor(topControlBase)
    val topControlBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.055f)
    )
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
            val displayedProjectName = if (isPaseoChat) {
                when {
                    !paseoDraft -> boundPaseoWorkspace?.displayName
                        ?: File(conversationDirectory.trimEnd('/')).name.ifBlank { workspaceLabel }
                    usesAppProject && conversationDirectory.isNotBlank() ->
                        File(conversationDirectory.trimEnd('/')).name.ifBlank { workspaceLabel }
                    else -> defaultPaseoWorkspace?.displayName
                        ?: if (usesAppProject) selectProjectLabel else stringResource(R.string.agclio_chat_shell_workspace_unset)
                }
            } else remember(currentConv?.workspaceUri, isChatStarted, currentConv?.cloudProjectId, currentConv?.agent, cloudProjects, cloudLabel, workspaceLabel, outsideLabel, selectProjectLabel) {
                val convUri = currentConv?.workspaceUri
                if (currentConv?.isCloud == true && currentConv.agent == ai.antigem.domain.model.AgentKind.CODEX) {
                    ai.antigem.data.agent.codex.CodexCloudWorkspace.labelFor(context, currentConv.cloudProjectId)
                } else if (currentConv?.isCloud == true) {
                    // an Antigravity cloud chat: its cloud project
                    ai.antigem.data.agent.agy.AgyCloud.projectName(currentConv?.cloudProjectId) ?: cloudLabel
                } else if (!convUri.isNullOrBlank()) {
                    val clean = convUri.removePrefix("file://").trimEnd('/')
                    File(clean).name.ifBlank { workspaceLabel }
                } else {
                    if (isChatStarted) outsideLabel else selectProjectLabel
                }
            }
            val showStatusDot = isLocalToolsInstalled || AuthPreferences.currentRemoteMode ||
                systemConnectionState.status != ai.antigem.data.remote.SystemStatus.OFFLINE
            var statusMenuOpen by remember { mutableStateOf(false) }

            remember(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
            val allAcpProviders by viewModel.acpProviders.collectAsState()
            val dshAcpProvider = remember(allAcpProviders) {
                allAcpProviders.firstOrNull {
                    it.enabled && !it.usesAgyAccount && nativeAgentForCustomAcp(it) == ai.antigem.domain.model.AgentKind.DSH
                }
            }
            val promotedAcpAgent = remember(currentConv?.acpProvider, allAcpProviders) {
                val id = currentConv?.acpProvider?.takeIf { it.isNotBlank() } ?: return@remember null
                allAcpProviders.firstOrNull { it.id == id }?.let(::nativeAgentForCustomAcp)
            }
            val activeAgent = when {
                promotedAcpAgent != null -> promotedAcpAgent
                isPaseoChat -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) ?: newChatAgent
                else -> currentConv?.agent ?: newChatAgent
            }
            val orderedAgents = remember(enabledAgents, dshAcpProvider) {
                listOf(
                    ai.antigem.domain.model.AgentKind.AGY,
                    ai.antigem.domain.model.AgentKind.OPENCODE,
                    ai.antigem.domain.model.AgentKind.CODEX,
                    ai.antigem.domain.model.AgentKind.CLAUDE,
                    ai.antigem.domain.model.AgentKind.DSH,
                ).filter {
                    it in enabledAgents || (it == ai.antigem.domain.model.AgentKind.DSH && dshAcpProvider != null)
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
                isPaseoChat && ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) == null -> "Paseo"
                else -> ai.antigem.domain.model.AgentNames.chat(activeAgent)
            }


            val handlePickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = { agent ->
                if (agent == ai.antigem.domain.model.AgentKind.DSH && agent !in enabledAgents && dshAcpProvider != null) {
                    if (dshAcpProvider.id != currentConv?.acpProvider) {
                        if (isChatStarted) {
                            onClearConversationBackStack()
                        }
                        viewModel.startNewAcpChat(dshAcpProvider)
                    }
                } else if (agent != activeAgent || isPaseoChat || activeCustomAcp != null || promotedAcpAgent != null) {
                    if (isChatStarted || activeCustomAcp != null || promotedAcpAgent != null) {
                        onClearConversationBackStack()
                    }
                    // One owner transition via the ViewModel, even for an empty DSH session.
                    onPickAgent(agent)
                }
            }
            val handlePickCustomAcp: (ai.antigem.data.agent.acp.AcpProvider) -> Unit = { provider ->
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
                            isPaseoChat = isPaseoChat,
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
                        contextHudState.isPaseoChat = isPaseoChat
                        contextHudState.paseoProvider = currentConv?.paseoProvider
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
            ) { openRecent ->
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
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 2.dp, y = (-2).dp)
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.warning),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (teamDotActiveCount > 9) "9+" else teamDotActiveCount.toString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }
                AnimatedContent(
                    targetState = showTopWorkspaceButton && workspacePicker != null,
                    transitionSpec = {
                        (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleIn(initialScale = 0.88f, animationSpec = AppMotion.Springs.snappy(reducedMotion))) togetherWith
                            (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                                scaleOut(targetScale = 0.88f, animationSpec = AppMotion.Springs.snappy(reducedMotion)))
                    },
                    contentAlignment = Alignment.Center,
                    label = "topbar_right_action_morph"
                ) { useTopWorkspace ->
                    if (useTopWorkspace && workspacePicker != null) {
                        val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                        val panelHeight = (configuration.screenHeightDp.dp * 0.55f).coerceAtMost(420.dp)
                        val panelWidth = (configuration.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 400.dp)
                        val activeLocalWsPath = currentConv
                            ?.takeIf { !it.isCloud && !it.paseo }
                            ?.workspaceUri
                            ?.removePrefix("file://")
                            ?.takeIf { it.startsWith("/") }
                            ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.takeIf { it.startsWith("/") }
                        ChatTopBarWorkspaceButton(
                            topControlBase = topControlBase,
                            topControlBorder = topControlBorder,
                            topControlShadow = topControlShadow,
                            showLocalRuntime = showLocalRuntime,
                            workspaceRuntimeId = workspaceRuntimeId,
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

/** Fit all enabled agents into the measured header. Keep natural widths when space permits. */
internal fun allocateAgentCapsuleWidths(available: Int, minimum: List<Int>, preferred: List<Int>): List<Int> {
    if (minimum.isEmpty()) return emptyList()
    require(minimum.size == preferred.size)
    val budget = available.coerceAtLeast(0)
    if (preferred.sum() <= budget) return preferred
    if (minimum.sum() > budget) {
        return List(minimum.size) { index -> budget / minimum.size + if (index < budget % minimum.size) 1 else 0 }
    }
    val extra = budget - minimum.sum()
    val room = preferred.zip(minimum) { p, m -> p - m }
    val totalRoom = room.sum()
    if (totalRoom <= 0) return minimum
    val allocated = minimum.mapIndexed { index, width -> width + (extra.toLong() * room[index] / totalRoom).toInt() }.toMutableList()
    var remaining = budget - allocated.sum()
    for (index in allocated.indices) {
        if (remaining == 0) break
        if (allocated[index] < preferred[index]) {
            allocated[index]++
            remaining--
        }
    }
    return allocated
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
    val acpSessions by viewModel.acpBackend.sessions.collectAsStateWithLifecycle()
    val openCodeConnected by viewModel.openCodeBackend.focusedEventStreamConnected.collectAsStateWithLifecycle()
    val openCodeChildren by viewModel.openCodeBackend.childInteractions.collectAsStateWithLifecycle()
    val dshConnected by viewModel.dshBackend.connected.collectAsStateWithLifecycle()
    val paseoConnected by viewModel.paseoBackend.connected.collectAsStateWithLifecycle()
    val connectedAcpIds = remember(acpSessions) {
        acpSessions.keys.filterTo(HashSet()) { id ->
            acpSessions[id]?.let { it.connected && !it.connecting } == true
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
    val needsYouCount = remember(
        conversations,
        activeRunStates,
        currentConversationId,
        connectedAcpIds,
        unavailableNativeAgents,
        paseoConnected,
        openCodeChildWaits,
    ) {
        countNeedsYouSessions(
            conversations = conversations,
            runStates = activeRunStates,
            excludeConversationId = currentConversationId,
            connectedAcpIds = connectedAcpIds,
            unavailableNativeAgents = unavailableNativeAgents,
            paseoConnected = paseoConnected,
            openCodeChildWaits = openCodeChildWaits,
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
        val badgeColor = AppColors.warning
        val badgeLabel = if (needsYouCount > 9) "9+" else needsYouCount.toString()
        Box(
            modifier = Modifier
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
            )
        }
    }
}

internal fun nativeAgentForCustomAcp(provider: ai.antigem.data.agent.acp.AcpProvider): ai.antigem.domain.model.AgentKind? {
    val registry = provider.registryId.orEmpty().trim().lowercase()
    val id = provider.id.trim().lowercase()
    val cmd = provider.command.firstOrNull()?.substringAfterLast('/')?.trim()?.lowercase().orEmpty()
    return when {
        registry == "deepseek-harness" || id == "dsh" || cmd == "dsh" ->
            ai.antigem.domain.model.AgentKind.DSH
        else -> null
    }
}
